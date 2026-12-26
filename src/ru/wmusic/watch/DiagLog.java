package ru.wmusic.watch;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Structured local file logger + automatic HTTP uploader to the dev log collector.
 * Never logs raw OAuth tokens or session cookies.
 */
public final class DiagLog {
    private static final String TAG = "WMusic";
    private static final String PREFS = "wmusic_diag";
    private static final String KEY_DEVICE_ID = "device_id";
    private static final String KEY_UPLOAD_URL = "upload_url";
    private static final String KEY_AUTO_UPLOAD = "auto_upload_enabled";
    private static final long MAX_LOG_BYTES = 128 * 1024;

    // Optional custom log collector URL (empty by default in public builds for privacy)
    public static final String DEFAULT_LAN_URL = "";
    public static final String DEFAULT_TS_URL = "";

    private static final Object LOCK = new Object();
    private static final ExecutorService UPLOAD_EXEC = Executors.newSingleThreadExecutor();
    private static volatile Context appCtx;
    private static volatile String deviceId = "unknown";
    private static volatile long lastAutoUploadMs = 0L;
    private static volatile String lastUploadStatus = "ещё не отправлялись";

    private DiagLog() {}

    public static void init(Context ctx) {
        if (appCtx != null) return;
        appCtx = ctx.getApplicationContext();
        SharedPreferences sp = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String id = sp.getString(KEY_DEVICE_ID, null);
        if (id == null || id.isEmpty()) {
            id = UUID.randomUUID().toString().substring(0, 8);
            sp.edit().putString(KEY_DEVICE_ID, id).apply();
        }
        deviceId = id;
        i("APP", "init model=" + Build.MODEL
                + " brand=" + Build.BRAND
                + " sdk=" + Build.VERSION.SDK_INT
                + " rel=" + Build.VERSION.RELEASE
                + " devId=" + deviceId);
    }

    public static String getDeviceId() {
        return deviceId;
    }

    public static String getLastUploadStatus() {
        return lastUploadStatus;
    }

    public static void setCustomUploadUrl(String url) {
        if (appCtx == null) return;
        appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_UPLOAD_URL, url == null ? "" : url.trim()).apply();
    }

    public static void i(String cat, String msg) {
        append("I", cat, msg);
    }

    public static void w(String cat, String msg) {
        append("W", cat, msg);
    }

    public static void e(String cat, String msg, Throwable t) {
        String extra = t == null ? "" : (" | " + t.getClass().getSimpleName() + ": " + t.getMessage());
        append("E", cat, msg + extra);
    }

    private static void append(String level, String cat, String msg) {
        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
        long upSec = SystemClock.elapsedRealtime() / 1000L;
        String line = ts + " [+" + upSec + "s] " + level + "/" + cat + ": " + sanitize(msg) + "\n";
        if ("E".equals(level)) {
            Log.e(TAG, line);
        } else if ("W".equals(level)) {
            Log.w(TAG, line);
        } else {
            Log.i(TAG, line);
        }
        Context ctx = appCtx;
        if (ctx == null) return;
        synchronized (LOCK) {
            try {
                File f = getLogFile(ctx);
                if (f.exists() && f.length() > MAX_LOG_BYTES) {
                    trimLogFile(f);
                }
                try (FileOutputStream fos = new FileOutputStream(f, true)) {
                    fos.write(line.getBytes(StandardCharsets.UTF_8));
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static String sanitize(String s) {
        if (s == null) return "";
        return s.replace('\n', ' ').replace('\r', ' ');
    }

    private static File getLogFile(Context ctx) {
        return new File(ctx.getFilesDir(), "wmusic_diag.log");
    }

    private static void trimLogFile(File f) {
        try {
            byte[] all = readBytes(f);
            int keep = Math.min(all.length, (int) (MAX_LOG_BYTES / 2));
            try (FileOutputStream fos = new FileOutputStream(f, false)) {
                fos.write(all, all.length - keep, keep);
            }
        } catch (Throwable ignored) {
        }
    }

    private static byte[] readBytes(File f) throws Exception {
        byte[] buf = new byte[(int) f.length()];
        try (FileInputStream fis = new FileInputStream(f)) {
            int off = 0;
            while (off < buf.length) {
                int r = fis.read(buf, off, buf.length - off);
                if (r <= 0) break;
                off += r;
            }
        }
        return buf;
    }

    public static String readTail(int maxLines) {
        Context ctx = appCtx;
        if (ctx == null) return "";
        synchronized (LOCK) {
            File f = getLogFile(ctx);
            if (!f.exists()) return "(логов пока нет)";
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                java.util.ArrayDeque<String> q = new java.util.ArrayDeque<>(maxLines);
                String line;
                while ((line = br.readLine()) != null) {
                    if (q.size() == maxLines) q.pollFirst();
                    q.addLast(line);
                }
                StringBuilder sb = new StringBuilder();
                for (String l : q) sb.append(l).append('\n');
                return sb.toString();
            } catch (Throwable t) {
                return "read err: " + t.getMessage();
            }
        }
    }

    public static boolean isAutoUploadEnabled() {
        if (appCtx == null) return false;
        return appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_UPLOAD, false);
    }

    public static void setAutoUploadEnabled(boolean enabled) {
        if (appCtx == null) return;
        appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_AUTO_UPLOAD, enabled).apply();
    }

    public static void scheduleAutoUpload(boolean urgent) {
        if (!isAutoUploadEnabled()) return; // Privacy-first: OFF by default in release builds
        if (!isWifiConnected()) return;
        long now = SystemClock.elapsedRealtime();
        long minGap = urgent ? 60_000L : 300_000L;
        if (now - lastAutoUploadMs < minGap) return;
        lastAutoUploadMs = now;
        uploadNow(null);
    }

    private static boolean isWifiConnected() {
        Context ctx = appCtx;
        if (ctx == null) return false;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Throwable t) {
            return false;
        }
    }

    public interface UploadCallback {
        void onDone(boolean ok, String detail);
    }

    public static void uploadNow(final UploadCallback cb) {
        final Context ctx = appCtx;
        if (ctx == null) {
            if (cb != null) cb.onDone(false, "not init");
            return;
        }
        UPLOAD_EXEC.execute(() -> {
            byte[] payload;
            synchronized (LOCK) {
                File f = getLogFile(ctx);
                if (!f.exists() || f.length() == 0) {
                    lastUploadStatus = "пусто";
                    if (cb != null) cb.onDone(true, "пусто");
                    return;
                }
                try {
                    payload = readBytes(f);
                } catch (Throwable t) {
                    if (cb != null) cb.onDone(false, t.getMessage());
                    return;
                }
            }
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String custom = sp.getString(KEY_UPLOAD_URL, "");
            if (custom == null || custom.trim().isEmpty()) {
                lastUploadStatus = "URL не задан";
                if (cb != null) cb.onDone(false, lastUploadStatus);
                return;
            }
            String[] urls = new String[]{custom.trim()};

            String lastErr = "нет сети";
            for (String target : urls) {
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(target).openConnection();
                    c.setRequestMethod("POST");
                    c.setConnectTimeout(4000);
                    c.setReadTimeout(6000);
                    c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
                    c.setRequestProperty("X-Device-Id", deviceId);
                    c.setRequestProperty("X-Device-Model", Build.MODEL + " (API " + Build.VERSION.SDK_INT + ")");
                    try (OutputStream os = c.getOutputStream()) {
                        os.write(payload);
                    }
                    int code = c.getResponseCode();
                    c.disconnect();
                    if (code >= 200 && code < 300) {
                        String tStr = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
                        lastUploadStatus = "OK " + tStr + " (" + (payload.length / 1024) + " КБ)";
                        if (cb != null) cb.onDone(true, lastUploadStatus);
                        return;
                    }
                    lastErr = "HTTP " + code;
                } catch (Throwable t) {
                    lastErr = t.getClass().getSimpleName();
                }
            }
            lastUploadStatus = "ошибка: " + lastErr;
            if (cb != null) cb.onDone(false, lastErr);
        });
    }
}
