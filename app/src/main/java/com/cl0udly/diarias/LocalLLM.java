package com.cl0udly.diarias;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import net.ladenthin.llama.LlamaModel;
import net.ladenthin.llama.parameters.InferenceParameters;
import net.ladenthin.llama.parameters.ModelParameters;
import net.ladenthin.llama.value.ChatMessage;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class LocalLLM {

    private static final String MODEL_NAME = "functiongemma-270m-it-Q6_K.gguf";
    private static final String MODEL_URL = "https://huggingface.co/unsloth/functiongemma-270m-it-GGUF/resolve/main/functiongemma-270m-it-Q6_K.gguf";
    private static final String MODEL_SHA256 = "e6a7d0c529941737f2567a4e60e09e44905a789091b8f37f4b52bfad6a789d77";
    private static final long MODEL_SIZE = 282987744L;

    private final Context context;
    private final WebView web;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService infer = Executors.newSingleThreadExecutor();
    private final Object loadLock = new Object();

    private volatile LlamaModel model;
    private volatile boolean downloading;
    private volatile boolean loading;
    private volatile boolean loaded;
    private volatile int progress;
    private volatile String lastError = "";

    public LocalLLM(Context context, WebView web) {
        this.context = context.getApplicationContext();
        this.web = web;
    }

    private File modelFile() {
        return new File(new File(context.getFilesDir(), "models"), MODEL_NAME);
    }

    private boolean installed() {
        File f = modelFile();
        return f.isFile() && f.length() == MODEL_SIZE;
    }

    @JavascriptInterface
    public String status() {
        try {
            JSONObject o = new JSONObject();
            o.put("installed", installed());
            o.put("downloading", downloading);
            o.put("loading", loading);
            o.put("loaded", loaded);
            o.put("progress", progress);
            o.put("error", lastError);
            o.put("name", "FunctionGemma 270M");
            o.put("size", MODEL_SIZE);
            return o.toString();
        } catch (Exception e) {
            return "{\"installed\":false,\"error\":\"status\"}";
        }
    }

    @JavascriptInterface
    public void download() {
        if (downloading || loading) return;
        if (installed()) {
            lastError = "";
            emitStatus();
            return;
        }
        downloading = true;
        progress = 0;
        lastError = "";
        emitStatus();
        io.execute(new Runnable() {
            @Override
            public void run() {
                File target = modelFile();
                File part = new File(target.getParentFile(), MODEL_NAME + ".part");
                HttpURLConnection conn = null;
                try {
                    File dir = target.getParentFile();
                    if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
                        throw new IOException("Sem espaço para criar a pasta do modelo.");
                    }
                    if (part.exists() && !part.delete()) {
                        throw new IOException("Não foi possível limpar o download anterior.");
                    }
                    conn = (HttpURLConnection) new URL(MODEL_URL).openConnection();
                    conn.setConnectTimeout(20000);
                    conn.setReadTimeout(30000);
                    conn.setInstanceFollowRedirects(true);
                    conn.setRequestProperty("User-Agent", "Diarias/1.9 (Android)");
                    conn.setRequestProperty("Accept", "application/octet-stream");
                    int code = conn.getResponseCode();
                    if (code < 200 || code >= 300) {
                        throw new IOException("HTTP " + code);
                    }
                    long total = conn.getContentLengthLong();
                    if (total <= 0) total = MODEL_SIZE;
                    long read = 0;
                    int lastPct = -1;
                    byte[] buf = new byte[65536];
                    try (InputStream in = conn.getInputStream();
                         FileOutputStream out = new FileOutputStream(part)) {
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            read += n;
                            int pct = (int) Math.min(100, (read * 100L) / total);
                            if (pct != lastPct && (pct % 2 == 0 || pct == 100)) {
                                lastPct = pct;
                                progress = pct;
                                emitStatus();
                            }
                        }
                    }
                    if (read != MODEL_SIZE) {
                        throw new IOException("Tamanho inesperado do modelo.");
                    }
                    String sha = sha256(part);
                    if (!MODEL_SHA256.equalsIgnoreCase(sha)) {
                        throw new IOException("Arquivo do modelo corrompido.");
                    }
                    if (target.exists() && !target.delete()) {
                        throw new IOException("Não foi possível substituir o modelo.");
                    }
                    if (!part.renameTo(target)) {
                        throw new IOException("Não foi possível salvar o modelo.");
                    }
                    progress = 100;
                    lastError = "";
                } catch (Throwable t) {
                    lastError = t.getMessage() == null ? "Falha no download." : t.getMessage();
                    if (part.exists()) part.delete();
                } finally {
                    if (conn != null) conn.disconnect();
                    downloading = false;
                    emitStatus();
                }
            }
        });
    }

    @JavascriptInterface
    public void ask(final String id, final String text, final String systemPrompt, final String toolsJson) {
        final String clean = text == null ? "" : text.trim();
        if (clean.isEmpty()) {
            emitAsk(id, false, "Pergunta vazia.", null, clean);
            return;
        }
        if (downloading) {
            emitAsk(id, false, "O modelo ainda está baixando.", null, clean);
            return;
        }
        infer.execute(new Runnable() {
            @Override
            public void run() {
                long started = System.currentTimeMillis();
                try {
                    LlamaModel m = ensureLoaded();
                    List<ChatMessage> messages = new ArrayList<>();
                    messages.add(new ChatMessage("developer", systemPrompt == null ? "" : systemPrompt));
                    messages.add(new ChatMessage("user", clean));
                    InferenceParameters params = new InferenceParameters("")
                            .withMessages(messages)
                            .withToolsJson(toolsJson == null || toolsJson.trim().isEmpty() ? "[]" : toolsJson)
                            .withNPredict(160)
                            .withTemperature(0.1f)
                            .withTopK(10)
                            .withTopP(0.9f)
                            .withRepeatPenalty(1.05f)
                            .withStopStrings("<end_function_call>");
                    String raw = m.chatCompleteText(params);
                    emitAsk(id, true, null, raw, clean, System.currentTimeMillis() - started);
                } catch (Throwable t) {
                    loaded = false;
                    lastError = friendlyError(t);
                    emitStatus();
                    emitAsk(id, false, lastError, null, clean);
                }
            }
        });
    }

    @JavascriptInterface
    public void remove() {
        infer.execute(new Runnable() {
            @Override
            public void run() {
                synchronized (loadLock) {
                    closeModel();
                    File f = modelFile();
                    if (f.exists()) f.delete();
                    File part = new File(f.getParentFile(), MODEL_NAME + ".part");
                    if (part.exists()) part.delete();
                    progress = 0;
                    lastError = "";
                    emitStatus();
                }
            }
        });
    }

    @JavascriptInterface
    public void unload() {
        infer.execute(new Runnable() {
            @Override
            public void run() {
                synchronized (loadLock) {
                    closeModel();
                    emitStatus();
                }
            }
        });
    }

    private LlamaModel ensureLoaded() throws Exception {
        synchronized (loadLock) {
            if (model != null) return model;
            if (!installed()) throw new IOException("Baixe o modelo local primeiro.");
            loading = true;
            lastError = "";
            emitStatus();
            try {
                int threads = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
                ModelParameters mp = new ModelParameters()
                        .setModel(modelFile().getAbsolutePath())
                        .setCtxSize(2048)
                        .setThreads(threads)
                        .setThreadsBatch(threads)
                        .setBatchSize(256)
                        .setGpuLayers(0)
                        .setSeed(42L)
                        .setTemp(0.1f)
                        .setTopK(10)
                        .setTopP(0.9f)
                        .enableJinja();
                model = new LlamaModel(mp);
                loaded = true;
                return model;
            } finally {
                loading = false;
                emitStatus();
            }
        }
    }

    private void closeModel() {
        if (model != null) {
            try { model.close(); } catch (Throwable ignored) {}
            model = null;
        }
        loaded = false;
    }

    private void emitStatus() {
        post("window.onLLMStatus&&window.onLLMStatus(" + JSONObject.quote(status()) + ")");
    }

    private void emitAsk(String id, boolean ok, String error, String raw, String text) {
        emitAsk(id, ok, error, raw, text, 0);
    }

    private void emitAsk(String id, boolean ok, String error, String raw, String text, long ms) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id == null ? "" : id);
            o.put("ok", ok);
            if (error != null) o.put("error", error);
            if (raw != null) o.put("raw", raw);
            o.put("text", text == null ? "" : text);
            o.put("ms", ms);
            post("window.onLLMAsk&&window.onLLMAsk(" + JSONObject.quote(o.toString()) + ")");
        } catch (Exception ignored) {
        }
    }

    private void post(final String js) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (web != null) {
                    try { web.evaluateJavascript(js, null); } catch (Throwable ignored) {}
                }
            }
        });
    }

    private static String friendlyError(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.trim().isEmpty()) return "Falha ao carregar o modelo.";
        if (m.length() > 140) m = m.substring(0, 140);
        return m;
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[65536];
        try (InputStream in = new java.io.FileInputStream(f)) {
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    public void shutdown() {
        infer.execute(new Runnable() {
            @Override
            public void run() {
                synchronized (loadLock) { closeModel(); }
            }
        });
        infer.shutdown();
        io.shutdown();
        main.removeCallbacksAndMessages(null);
    }
}
