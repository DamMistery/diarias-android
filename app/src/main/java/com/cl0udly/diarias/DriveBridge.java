package com.cl0udly.diarias;

import android.accounts.Account;
import android.app.Activity;
import android.content.Intent;
import android.content.IntentSender;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import com.google.android.gms.auth.api.identity.AuthorizationClient;
import com.google.android.gms.auth.api.identity.AuthorizationRequest;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.common.api.Scope;
import com.google.android.gms.tasks.Task;
import com.google.api.client.extensions.android.http.AndroidHttp;
import com.google.api.client.googleapis.extensions.android.gms.auth.GoogleAccountCredential;
import com.google.api.client.googleapis.json.GoogleJsonResponseException;
import com.google.api.client.http.AbstractInputStreamContent;
import com.google.api.client.http.ByteArrayContent;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.services.drive.Drive;
import com.google.api.services.drive.DriveScopes;
import com.google.api.services.drive.model.File;
import com.google.api.services.drive.model.FileList;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class DriveBridge {

    public static final String BACKUP_NAME = "minhas-financas-backup.diarias";
    public static final String BACKUP_MIME = "application/vnd.diarias.backup";
    private static final int MAX_BYTES = 8000000;

    public interface Host {
        Activity activity();
        WebView webView();
    }

    private final Host host;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private volatile Drive drive;
    private volatile Account account;

    public DriveBridge(Host host) {
        this.host = host;
    }

    // ---------- JS API (window.AndroidDrive) ----------

    @JavascriptInterface
    public void status() {
        io.execute(new Runnable() {
            @Override public void run() {
                driveStatus(false, null, null);
                if (account != null) {
                    driveStatus(true, account.name, null);
                }
            }
        });
    }

    @JavascriptInterface
    public void connect() {
        authorize(false);
    }

    @JavascriptInterface
    public void backup(final String content) {
        io.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (drive == null) {
                        driveBackupDone(false, "Conecte o Google Drive primeiro.");
                        return;
                    }
                    byte[] bytes = content == null ? new byte[0]
                            : content.getBytes(StandardCharsets.UTF_8);
                    if (bytes.length > MAX_BYTES) {
                        driveBackupDone(false, "Backup grande demais.");
                        return;
                    }
                    String id = findBackupId();
                    File meta = new File();
                    meta.setName(BACKUP_NAME);
                    meta.setMimeType(BACKUP_MIME);
                    AbstractInputStreamContent body =
                            new ByteArrayContent(BACKUP_MIME, bytes);
                    if (id != null) {
                        drive.files().update(id, meta, body).execute();
                    } else {
                        meta.setParents(Collections.singletonList("appDataFolder"));
                        drive.files().create(meta, body)
                                .setFields("id")
                                .execute();
                    }
                    driveBackupDone(true, null);
                } catch (Exception e) {
                    driveBackupDone(false, friendly(e));
                }
            }
        });
    }

    @JavascriptInterface
    public void restore() {
        io.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (drive == null) {
                        driveRestoreDone(false, null, "Conecte o Google Drive primeiro.");
                        return;
                    }
                    String id = findBackupId();
                    if (id == null) {
                        driveRestoreDone(true, null, null);
                        return;
                    }
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    drive.files().get(id).executeMediaAndDownloadTo(out);
                    byte[] bytes = out.toByteArray();
                    if (bytes.length > MAX_BYTES) {
                        driveRestoreDone(false, null, "Backup do Drive inválido.");
                        return;
                    }
                    driveRestoreDone(true, new String(bytes, StandardCharsets.UTF_8), null);
                } catch (Exception e) {
                    driveRestoreDone(false, null, friendly(e));
                }
            }
        });
    }

    @JavascriptInterface
    public void disconnect() {
        drive = null;
        account = null;
        driveStatus(false, null, null);
    }

    // ---------- auth ----------

    private void authorize(final boolean silent) {
        final Activity act = host.activity();
        if (act == null) return;
        List<Scope> scopes = new ArrayList<>();
        scopes.add(new Scope(DriveScopes.DRIVE_APPDATA));
        scopes.add(new Scope("https://www.googleapis.com/auth/userinfo.email"));
        AuthorizationClient client = Identity.getAuthorizationClient(act);
        AuthorizationRequest.Builder builder = AuthorizationRequest.builder()
                .setRequestedScopes(scopes);
        // offline access não usado (token via AuthorizationClient)
        client.authorize(builder.build())
                .addOnSuccessListener(result -> {
                    if (result.hasResolution()) {
                        try {
                            if (act instanceof MainActivity) {
                                ((MainActivity) act).startAuthorization(result.getPendingIntent());
                            }
                        } catch (Exception ignored) {
                        }
                    } else if (result.getAccessToken() != null) {
                        onAuthorized(result.getAccessToken());
                    }
                })
                .addOnFailureListener(e -> {
                    if (!silent) driveStatus(false, null, friendly(e));
                });
    }

    public void onAuthorized(final String token) {
        io.execute(new Runnable() {
            @Override public void run() {
                try {
                    String email = fetchEmail(token);
                    account = new Account(email == null ? "conta" : email, "com.google");
                    GoogleAccountCredential cred = GoogleAccountCredential.usingOAuth2(
                            host.activity(),
                            Collections.singleton(DriveScopes.DRIVE_APPDATA));
                    cred.setAccessToken(token);
                    drive = new Drive.Builder(
                            AndroidHttp.newCompatibleTransport(),
                            GsonFactory.getDefaultInstance(),
                            cred)
                            .setApplicationName("Minhas finanças")
                            .build();
                    driveStatus(true, account.name, null);
                } catch (Exception e) {
                    driveStatus(false, null, friendly(e));
                }
            }
        });
    }

    private String fetchEmail(String token) {
        java.net.HttpURLConnection conn = null;
        try {
            java.net.URL url = new java.net.URL("https://www.googleapis.com/oauth2/v3/userinfo");
            conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            java.io.InputStream in = conn.getInputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            JSONObject o = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
            String email = o.optString("email", null);
            return (email == null || email.isEmpty()) ? null : email;
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ---------- drive ops ----------

    private String findBackupId() throws IOException {
        FileList list = drive.files().list()
                .setSpaces("appDataFolder")
                .setQ("name = '" + BACKUP_NAME.replace("'", "\\'") + "' and trashed = false")
                .setFields("files(id,name,modifiedTime)")
                .setPageSize(10)
                .execute();
        File best = null;
        if (list.getFiles() != null) {
            for (File f : list.getFiles()) {
                if (best == null
                        || (f.getModifiedTime() != null && best.getModifiedTime() != null
                            && f.getModifiedTime().getValue() > best.getModifiedTime().getValue())) {
                    best = f;
                }
            }
        }
        return best == null ? null : best.getId();
    }

    // ---------- callbacks p/ JS ----------

    private void post(final String js) {
        final WebView w = host.webView();
        if (w == null) return;
        w.post(new Runnable() {
            @Override public void run() {
                try { w.evaluateJavascript(js, null); } catch (Exception ignored) {}
            }
        });
    }

    private static String q(String s) {
        return JSONObject.quote(s == null ? "" : s);
    }

    private void driveStatus(boolean ok, String acct, String err) {
        String payload = "{\"ok\":" + ok
                + ",\"account\":" + q(acct)
                + ",\"error\":" + q(err) + "}";
        post("window.onDriveStatus&&window.onDriveStatus(" + q(payload) + ")");
    }

    private void driveBackupDone(boolean ok, String err) {
        String payload = "{\"ok\":" + ok + ",\"error\":" + q(err) + "}";
        post("window.onDriveBackupDone&&window.onDriveBackupDone(" + q(payload) + ")");
    }

    private void driveRestoreDone(boolean ok, String content, String err) {
        String payload = "{\"ok\":" + ok
                + ",\"content\":" + (content == null ? "null" : q(content))
                + ",\"error\":" + q(err) + "}";
        post("window.onDriveRestoreDone&&window.onDriveRestoreDone(" + q(payload) + ")");
    }

    private static String friendly(Exception e) {
        if (e instanceof GoogleJsonResponseException) {
            GoogleJsonResponseException g = (GoogleJsonResponseException) e;
            return "Drive recusou (" + g.getStatusCode() + ").";
        }
        String m = e.getMessage();
        if (m == null || m.trim().isEmpty()) return "Falha no Google Drive.";
        return m.length() > 140 ? m.substring(0, 140) : m;
    }

    public boolean onAuthResult(Intent data) {
        try {
            AuthorizationClient client = Identity.getAuthorizationClient(host.activity());
            // Resultado processado via callback do AuthorizationClient no MainActivity.
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    public void shutdown() {
        io.shutdownNow();
    }
}
