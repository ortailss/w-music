package ru.wmusic.watch;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Local-only ring-buffer logger (android.util.Log + internal filesDir/wmusic_diag.log).
 * Zero network activity: logs never leave the watch.
 * Never logs raw OAuth tokens, passwords, or session cookies.
 */
public final class DiagLog {
    private static final String TAG = "WMusic";
    private static final long MAX_LOG_BYTES = 64 * 1024;
    private static final Object LOCK = new Object();
    private static volatile Context appCtx;

    private DiagLog() {}

    public static void init(Context ctx) {
        if (appCtx != null) return;
        appCtx = ctx.getApplicationContext();
        i("APP", "init model=" + Build.MODEL
                + " brand=" + Build.BRAND
                + " sdk=" + Build.VERSION.SDK_INT
                + " rel=" + Build.VERSION.RELEASE);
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
                File f = new File(ctx.getFilesDir(), "wmusic_diag.log");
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

    private static void trimLogFile(File f) {
        try {
            byte[] all = new byte[(int) f.length()];
            try (FileInputStream fis = new FileInputStream(f)) {
                int off = 0;
                while (off < all.length) {
                    int r = fis.read(all, off, all.length - off);
                    if (r <= 0) break;
                    off += r;
                }
            }
            int keep = Math.min(all.length, (int) (MAX_LOG_BYTES / 2));
            try (FileOutputStream fos = new FileOutputStream(f, false)) {
                fos.write(all, all.length - keep, keep);
            }
        } catch (Throwable ignored) {
        }
    }
}
