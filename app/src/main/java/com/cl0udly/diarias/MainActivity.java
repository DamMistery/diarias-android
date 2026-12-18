package com.cl0udly.diarias;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.content.IntentSender;
import android.widget.Toast;

import com.google.android.gms.auth.api.identity.AuthorizationClient;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.common.api.ApiException;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {

    private static final int REQ_CREATE_BACKUP = 4101;
    private static final int REQ_OPEN_BACKUP = 4102;
    private static final int REQ_AUTHORIZE = 4103;
    private static final String BACKUP_MIME = "application/vnd.diarias.backup";
    private static final int MAX_BACKUP_BYTES = 8000000;

    private WebView web;
    private DriveBridge driveBridge;
    private AuthorizationClient authClient;
    private String pendingContent;
    private String pendingImport;
    private boolean pageReady;
    private boolean systemDark;
    private ValueCallback<Uri[]> pendingOpen;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(false);
        s.setAllowFileAccess(true);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        systemDark = isSystemDark(getResources().getConfiguration());
        web.setBackgroundColor(systemDark ? 0xFF0B1220 : 0xFFEEF4FB);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                return !url.startsWith("file:///android_asset/");
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                deliverAndroidTheme();
                deliverPendingBackup();
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (pendingOpen != null) {
                    pendingOpen.onReceiveValue(null);
                }
                pendingOpen = callback;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES,
                        new String[]{BACKUP_MIME, "application/json", "text/plain", "application/octet-stream"});
                try {
                    startActivityForResult(Intent.createChooser(intent, "Escolher backup"), REQ_OPEN_BACKUP);
                    return true;
                } catch (Exception e) {
                    pendingOpen = null;
                    return false;
                }
            }
        });
        web.addJavascriptInterface(new BackupBridge(), "AndroidApp");
        driveBridge = new DriveBridge(new DriveBridge.Host() {
            @Override public android.app.Activity activity() { return MainActivity.this; }
            @Override public WebView webView() { return web; }
        });
        authClient = Identity.getAuthorizationClient(this);
        web.addJavascriptInterface(driveBridge, "AndroidDrive");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
        handleViewIntent(getIntent());
    }

    public class BackupBridge {
        @JavascriptInterface
        public void saveBackup(final String filename, final String content) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType(BACKUP_MIME);
                    intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{BACKUP_MIME});
                    intent.putExtra(Intent.EXTRA_TITLE, filename);
                    pendingContent = content;
                    try {
                        startActivityForResult(intent, REQ_CREATE_BACKUP);
                    } catch (Exception e) {
                        pendingContent = null;
                        Toast.makeText(MainActivity.this, "Não foi possível salvar o backup.", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }

        @JavascriptInterface
        public String takePendingBackup() {
            String text = pendingImport;
            pendingImport = null;
            return text;
        }

        @JavascriptInterface
        public void setChromeColor(final String statusHex, final String navHex) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        int status = Color.parseColor(statusHex);
                        int nav = Color.parseColor(navHex);
                        getWindow().setStatusBarColor(status);
                        getWindow().setNavigationBarColor(nav);
                        View decor = getWindow().getDecorView();
                        int flags = decor.getSystemUiVisibility();
                        if (luminance(status) > 0.6) {
                            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                        } else {
                            flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                        }
                        if (android.os.Build.VERSION.SDK_INT >= 26) {
                            if (luminance(nav) > 0.6) {
                                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                            } else {
                                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                            }
                        }
                        decor.setSystemUiVisibility(flags);
                        if (web != null) {
                            web.setBackgroundColor(nav);
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
        }
    }

    private void handleViewIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction()) || intent.getData() == null) return;
        if (!looksLikeBackup(intent)) return;
        String text = readBackup(intent.getData());
        if (text == null) {
            Toast.makeText(this, "Não foi possível abrir esse backup.", Toast.LENGTH_SHORT).show();
            return;
        }
        pendingImport = text;
        deliverPendingBackup();
    }

    private boolean looksLikeBackup(Intent intent) {
        Uri data = intent.getData();
        if (data == null) return false;
        if (BACKUP_MIME.equals(intent.getType())) return true;
        try (android.database.Cursor c = getContentResolver().query(data,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null) {
                    String lower = name.toLowerCase(java.util.Locale.ROOT);
                    if (lower.endsWith(".diarias")) return true;
                    if (lower.contains(".")) return false;
                }
            }
        } catch (Exception ignored) {
        }
        if ("file".equals(data.getScheme())) {
            String path = data.getPath();
            return path != null && path.toLowerCase(java.util.Locale.ROOT).endsWith(".diarias");
        }
        return true;
    }

    private static boolean isSystemDark(Configuration config) {
        return (config.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean dark = isSystemDark(newConfig);
        if (dark != systemDark) {
            systemDark = dark;
            if (web != null) {
                web.setBackgroundColor(dark ? 0xFF0B1220 : 0xFFEEF4FB);
            }
        }
        deliverAndroidTheme();
    }

    private void deliverAndroidTheme() {
        if (!pageReady || web == null) return;
        web.evaluateJavascript("window.onAndroidTheme&&window.onAndroidTheme(" + (systemDark ? "true" : "false") + ")", null);
    }

    private void deliverPendingBackup() {
        if (!pageReady || web == null || pendingImport == null) return;
        web.evaluateJavascript("window.receiveBackupFile&&window.receiveBackupFile()", null);
    }

    private String readBackup(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_BACKUP_BYTES) return null;
                out.write(buf, 0, n);
            }
            return out.toString("UTF-8");
        } catch (Exception e) {
            return null;
        }
    }

    private static double luminance(int color) {
        return (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255.0;
    }

    public void startAuthorization(android.app.PendingIntent pendingIntent) {
        if (pendingIntent == null) return;
        try {
            startIntentSenderForResult(pendingIntent.getIntentSender(), REQ_AUTHORIZE, null, 0, 0, 0);
        } catch (IntentSender.SendIntentException ignored) {
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == REQ_AUTHORIZE) {
            try {
                AuthorizationResult result = authClient.getAuthorizationResultFromIntent(data);
                if (result != null && result.getAccessToken() != null && driveBridge != null) {
                    driveBridge.onAuthorized(result.getAccessToken());
                }
            } catch (ApiException | RuntimeException ignored) {
            }
            return;
        }
        if (requestCode == REQ_CREATE_BACKUP) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null && pendingContent != null) {
                Uri uri = data.getData();
                try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                    if (out != null) {
                        out.write(pendingContent.getBytes(StandardCharsets.UTF_8));
                        Toast.makeText(this, "Backup salvo.", Toast.LENGTH_SHORT).show();
                    }
                } catch (Exception e) {
                    Toast.makeText(this, "Falha ao salvar o backup.", Toast.LENGTH_SHORT).show();
                }
            }
            pendingContent = null;
        } else if (requestCode == REQ_OPEN_BACKUP) {
            if (pendingOpen != null) {
                Uri[] result = null;
                if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                    result = new Uri[]{data.getData()};
                }
                pendingOpen.onReceiveValue(result);
                pendingOpen = null;
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        pageReady = true;
        deliverAndroidTheme();
        handleViewIntent(intent);
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        if (driveBridge != null) {
            driveBridge.shutdown();
            driveBridge = null;
        }
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
