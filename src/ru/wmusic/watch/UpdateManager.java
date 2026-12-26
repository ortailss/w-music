package ru.wmusic.watch;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * In-app self-updater for W-music directly from GitHub Releases.
 * - Zero API rate limits: resolves latest release tag via github.com/releases/latest 302 redirect.
 * - Security: HTTPS host allowlist + APK signing certificate SHA-256 pinning against installed app + anti-downgrade.
 * - Works on both Huawei Watch 3/4 (via LocalAdbClient 127.0.0.1:5555) and Wear OS (via PackageInstaller).
 */
public final class UpdateManager {
    private static final String REPO = "ortailss/w-music";
    private static final String LATEST_URL = "https://github.com/" + REPO + "/releases/latest";
    private static final long MAX_APK_BYTES = 25L * 1024 * 1024;
    private static final Set<String> ALLOWED_HOSTS = new HashSet<>(Arrays.asList(
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com"
    ));

    public static final class CheckResult {
        public final String currentVersion;
        public final String latestTag;
        public final String apkUrl;
        public final boolean updateAvailable;

        CheckResult(String currentVersion, String latestTag, String apkUrl, boolean updateAvailable) {
            this.currentVersion = currentVersion;
            this.latestTag = latestTag;
            this.apkUrl = apkUrl;
            this.updateAvailable = updateAvailable;
        }
    }

    public interface StatusCallback {
        void onStatus(String message);
    }

    private UpdateManager() {}

    public static CheckResult checkLatest(Context ctx) throws Exception {
        PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
        String curVer = pi.versionName == null ? "0.0.0" : pi.versionName;

        HttpURLConnection c = (HttpURLConnection) new URL(LATEST_URL).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(10_000);
        c.setReadTimeout(10_000);
        c.setRequestProperty("User-Agent", "W-music/" + curVer);
        int code = c.getResponseCode();
        String loc = c.getHeaderField("Location");
        c.disconnect();

        if ((code == 301 || code == 302) && loc != null && loc.contains("/releases/tag/")) {
            String tag = loc.substring(loc.lastIndexOf('/') + 1).trim();
            String cleanLatest = tag.startsWith("v") ? tag.substring(1) : tag;
            String apkUrl = "https://github.com/" + REPO + "/releases/download/" + tag + "/W-music.apk";
            boolean newer = compareVersions(cleanLatest, curVer) > 0;
            DiagLog.i("UPD", "check cur=" + curVer + " latest=" + tag + " newer=" + newer);
            return new CheckResult(curVer, tag, apkUrl, newer);
        }
        throw new Exception("GitHub redirect HTTP " + code);
    }

    public static void downloadVerifyAndInstall(Context ctx, String apkUrl, StatusCallback cb) throws Exception {
        boolean useLocalAdb = LocalAdbClient.isLocalAdbAvailable();
        if (!useLocalAdb && !hasSystemInstallUi(ctx)) {
            cb.onStatus(L10n.t("upd_enable_adb"));
            return;
        }

        File localApk = new File(ctx.getCacheDir(), "wmusic_update.apk");
        try {
            cb.onStatus(L10n.t("upd_downloading"));
            downloadApkWithAllowlist(apkUrl, localApk);

            cb.onStatus(L10n.t("upd_verifying"));
            verifyApkMatchesInstalledCert(ctx, localApk);

            if (useLocalAdb) {
                installViaLocalAdb(ctx, localApk, cb);
            } else {
                installViaPackageInstaller(ctx, localApk, cb);
            }
        } finally {
            try { localApk.delete(); } catch (Throwable ignored) {}
        }
    }

    private static void downloadApkWithAllowlist(String startUrl, File dest) throws Exception {
        String current = startUrl;
        HttpURLConnection conn = null;
        for (int hops = 0; hops < 6; hops++) {
            URL u = new URL(current);
            if (!"https".equalsIgnoreCase(u.getProtocol())
                    || u.getHost() == null
                    || !ALLOWED_HOSTS.contains(u.getHost().toLowerCase(Locale.US))) {
                throw new SecurityException("Blocked untrusted host: " + u.getHost());
            }
            conn = (HttpURLConnection) u.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(12_000);
            conn.setReadTimeout(25_000);
            conn.setRequestProperty("User-Agent", "W-music-Updater/1.2");
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) throw new Exception("Empty redirect");
                current = new URL(u, loc).toString();
                continue;
            }
            if (code != 200) {
                conn.disconnect();
                throw new Exception("Download HTTP " + code);
            }
            long total = conn.getContentLengthLong();
            if (total > MAX_APK_BYTES) {
                conn.disconnect();
                throw new Exception("APK too large");
            }
            long written = 0L;
            boolean checkedMagic = false;
            try (InputStream is = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(dest)) {
                byte[] buf = new byte[32768];
                int r;
                while ((r = is.read(buf)) != -1) {
                    if (!checkedMagic) {
                        if (r < 4 || buf[0] != 'P' || buf[1] != 'K' || buf[2] != 3 || buf[3] != 4) {
                            throw new Exception("Not a valid APK archive");
                        }
                        checkedMagic = true;
                    }
                    written += r;
                    if (written > MAX_APK_BYTES) throw new Exception("APK exceeds size limit");
                    fos.write(buf, 0, r);
                }
            } finally {
                conn.disconnect();
            }
            if (!checkedMagic) throw new Exception("Empty APK response");
            return;
        }
        throw new Exception("Too many redirects");
    }

    @SuppressWarnings("deprecation")
    private static void verifyApkMatchesInstalledCert(Context ctx, File apkFile) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        String pkg = ctx.getPackageName();
        int sigFlag = Build.VERSION.SDK_INT >= 28
                ? PackageManager.GET_SIGNING_CERTIFICATES
                : PackageManager.GET_SIGNATURES;

        PackageInfo installed = pm.getPackageInfo(pkg, sigFlag);
        PackageInfo archive = pm.getPackageArchiveInfo(apkFile.getAbsolutePath(), sigFlag);
        if (archive == null) throw new SecurityException("Cannot parse APK");
        if (!pkg.equals(archive.packageName)) {
            throw new SecurityException("Package mismatch: " + archive.packageName);
        }
        long curCode = Build.VERSION.SDK_INT >= 28 ? installed.getLongVersionCode() : installed.versionCode;
        long newCode = Build.VERSION.SDK_INT >= 28 ? archive.getLongVersionCode() : archive.versionCode;
        if (newCode < curCode) {
            throw new SecurityException("Downgrade blocked (" + newCode + " < " + curCode + ")");
        }

        byte[] expectedSha = firstCertSha256(installed);
        byte[] actualSha = firstCertSha256(archive);
        if (expectedSha == null || actualSha == null || !MessageDigest.isEqual(expectedSha, actualSha)) {
            throw new SecurityException("APK signing certificate mismatch!");
        }
    }

    @SuppressWarnings("deprecation")
    private static byte[] firstCertSha256(PackageInfo pi) throws Exception {
        Signature[] sigs = null;
        if (Build.VERSION.SDK_INT >= 28 && pi.signingInfo != null) {
            sigs = pi.signingInfo.getApkContentsSigners();
        }
        if ((sigs == null || sigs.length == 0) && pi.signatures != null) {
            sigs = pi.signatures;
        }
        if (sigs == null || sigs.length == 0) return null;
        return MessageDigest.getInstance("SHA-256").digest(sigs[0].toByteArray());
    }

    private static boolean hasSystemInstallUi(Context ctx) {
        Intent i = new Intent("android.content.pm.action.CONFIRM_INSTALL");
        i.setPackage("com.android.packageinstaller");
        if (ctx.getPackageManager().resolveActivity(i, 0) != null) return true;
        return ctx.getPackageManager().resolveActivity(new Intent("android.content.pm.action.CONFIRM_INSTALL"), 0) != null;
    }

    private static void installViaPackageInstaller(Context ctx, File apkFile, StatusCallback cb) throws Exception {
        long total = apkFile.length();
        PackageInstaller installer = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        if (total > 0) params.setSize(total);

        int sessionId = installer.createSession(params);
        PackageInstaller.Session session = installer.openSession(sessionId);
        try (InputStream in = new FileInputStream(apkFile);
             OutputStream out = session.openWrite("wmusic.apk", 0, total > 0 ? total : -1)) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            session.fsync(out);
        } catch (Throwable t) {
            try { session.abandon(); } catch (Throwable ignored) {}
            throw t;
        }
        Intent recv = new Intent(ctx, InstallResultReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? 0x02000000 : 0);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, sessionId, recv, flags);
        session.commit(pi.getIntentSender());
        session.close();
        cb.onStatus(L10n.t("upd_confirm"));
    }

    private static void installViaLocalAdb(Context ctx, File apkFile, StatusCallback cb) throws Exception {
        cb.onStatus(L10n.t("upd_adb_connect"));
        String remotePath = "/data/local/tmp/wmusic_upd.apk";
        try (LocalAdbClient adb = LocalAdbClient.connectLocal(ctx, cb::onStatus)) {
            try (InputStream in = new FileInputStream(apkFile)) {
                adb.pushStream(remotePath, in, apkFile.length(), MAX_APK_BYTES, (loaded, tot) -> {});
            }
            cb.onStatus(L10n.t("upd_installing"));
            String out = adb.shell("pm install -r '" + remotePath + "'");
            if (out == null || !out.contains("Success")) {
                try {
                    adb.shell("pm disable-user --user 0 com.android.packageinstaller");
                    out = adb.shell("pm install -r '" + remotePath + "'");
                } finally {
                    try { adb.shell("pm enable com.android.packageinstaller"); } catch (Throwable ignored) {}
                }
            }
            try { adb.shell("rm -f '" + remotePath + "'"); } catch (Throwable ignored) {}
            if (out == null || !out.contains("Success")) {
                throw new Exception("pm install failed: " + out);
            }
            cb.onStatus("✓ Updated!");
        }
    }

    private static int compareVersions(String a, String b) {
        String[] pa = a.split("[^0-9]+");
        String[] pb = b.split("[^0-9]+");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int va = (i < pa.length && !pa[i].isEmpty()) ? Integer.parseInt(pa[i]) : 0;
            int vb = (i < pb.length && !pb[i].isEmpty()) ? Integer.parseInt(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }
}
