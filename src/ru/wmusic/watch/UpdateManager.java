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
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * In-app self-updater for W-Music directly from GitHub Releases.
 * - Zero API rate limits: resolves latest release tag via github.com/releases/latest 302 redirect.
 * - Security: HTTPS host allowlist + APK signing certificate SHA-256 pinning against installed app + anti-downgrade.
 * - Works on both Huawei Watch 3/4 (via LocalAdbClient 127.0.0.1:5555) and Wear OS (via PackageInstaller).
 */
public final class UpdateManager {
    private static final String REPO = "ortailss/w-music";
    private static final String LATEST_URL = "https://github.com/" + REPO + "/releases/latest";
    private static final long MAX_APK_BYTES = 25L * 1024 * 1024;
    private static final Pattern SAFE_TAG_RE = Pattern.compile("^v?[0-9]+\\.[0-9]+\\.[0-9]+([.-][A-Za-z0-9]{1,16})?$");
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
        c.setRequestProperty("User-Agent", "W-Music/" + curVer);
        int code = c.getResponseCode();
        String loc = c.getHeaderField("Location");
        c.disconnect();

        if ((code == 301 || code == 302) && loc != null && loc.contains("/releases/tag/")) {
            String tag = loc.substring(loc.lastIndexOf('/') + 1).trim();
            if (!SAFE_TAG_RE.matcher(tag).matches()) {
                throw new SecurityException("Invalid release tag: " + tag);
            }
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
            conn.setRequestProperty("User-Agent", "W-Music-Updater/1.2");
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
        if (expectedSha == null) {
            throw new SecurityException("Cannot read installed signing certificate");
        }
        byte[] actualSha = firstCertSha256(archive);
        if (actualSha != null) {
            if (!MessageDigest.isEqual(expectedSha, actualSha)) {
                throw new SecurityException("APK signing certificate mismatch!");
            }
            return;
        }
        // Android 9/10 EMUI/HarmonyOS bug: getPackageArchiveInfo often returns null signingInfo for v2/v3-only APKs.
        // Fall back to direct APK Signing Block v2/v3 certificate pinning; pm install then verifies full APK cryptographically.
        verifyApkV2V3CertPin(apkFile, expectedSha);
    }

    public static void verifyApkV2V3CertPin(File apkFile, byte[] expectedSha256) throws Exception {
        byte[] block;
        try (RandomAccessFile raf = new RandomAccessFile(apkFile, "r")) {
            long size = raf.length();
            int tailLen = (int) Math.min(size, 65557L);
            byte[] tail = new byte[tailLen];
            raf.seek(size - tailLen);
            raf.readFully(tail);
            int eocd = -1;
            for (int i = tailLen - 22; i >= 0; i--) {
                if (tail[i] == 0x50 && tail[i + 1] == 0x4b && tail[i + 2] == 0x05 && tail[i + 3] == 0x06) {
                    int clen = (tail[i + 20] & 0xff) | ((tail[i + 21] & 0xff) << 8);
                    if (i + 22 + clen == tailLen) { eocd = i; break; }
                }
            }
            if (eocd < 0) throw new SecurityException("ZIP EOCD not found");
            long cdOffset = ByteBuffer.wrap(tail, eocd + 16, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xffffffffL;
            if (cdOffset < 32 || cdOffset > size) throw new SecurityException("Bad Central Directory offset");

            byte[] footer = new byte[24];
            raf.seek(cdOffset - 24);
            raf.readFully(footer);
            if (!"APK Sig Block 42".equals(new String(footer, 8, 16, StandardCharsets.US_ASCII))) {
                throw new SecurityException("Missing APK Sig Block v2/v3");
            }
            long blockSize = ByteBuffer.wrap(footer, 0, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
            if (blockSize < 24 || blockSize > 4L * 1024L * 1024L || cdOffset - blockSize - 8 < 0) {
                throw new SecurityException("Invalid APK Sig Block size");
            }
            block = new byte[(int) (blockSize + 8)];
            raf.seek(cdOffset - blockSize - 8);
            raf.readFully(block);
            long headSize = ByteBuffer.wrap(block, 0, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
            if (headSize != blockSize) throw new SecurityException("Corrupted APK Sig Block");
        }

        ByteBuffer bb = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        int pos = 8;
        int end = block.length - 24;
        boolean matchedScheme = false;
        while (pos + 12 <= end) {
            long pairLenL = bb.getLong(pos);
            pos += 8;
            if (pairLenL < 4 || pos + pairLenL > end) break;
            int pairLen = (int) pairLenL;
            int id = bb.getInt(pos);
            int valOff = pos + 4;
            int valEnd = pos + pairLen;
            pos = valEnd;
            if (id != 0x7109871a && id != 0xf05368c0) continue;
            if (valOff + 4 > valEnd) continue;
            int signersLen = bb.getInt(valOff);
            int sp = valOff + 4;
            int sEnd = Math.min(valEnd, sp + signersLen);
            int signerCount = 0;
            boolean schemeAllMatch = true;
            while (sp + 4 <= sEnd) {
                int signerLen = bb.getInt(sp);
                sp += 4;
                if (signerLen < 4 || sp + signerLen > sEnd) { schemeAllMatch = false; break; }
                int signerEnd = sp + signerLen;
                int sdLen = bb.getInt(sp);
                int sdp = sp + 4;
                sp = signerEnd;
                if (sdLen < 8 || sdp + sdLen > signerEnd) { schemeAllMatch = false; break; }
                int sdEnd = sdp + sdLen;
                int digestsLen = bb.getInt(sdp);
                int cp = sdp + 4 + digestsLen;
                if (digestsLen < 0 || cp + 4 > sdEnd) { schemeAllMatch = false; break; }
                int certsLen = bb.getInt(cp);
                cp += 4;
                int cEnd = Math.min(sdEnd, cp + certsLen);
                if (cp + 4 > cEnd) { schemeAllMatch = false; break; }
                int certLen = bb.getInt(cp);
                cp += 4;
                if (certLen <= 0 || cp + certLen > cEnd) { schemeAllMatch = false; break; }
                // Require the primary (first) signer certificate to match our pinned SHA-256
                md.reset();
                md.update(block, cp, certLen);
                if (!MessageDigest.isEqual(expectedSha256, md.digest())) {
                    schemeAllMatch = false;
                    break;
                }
                signerCount++;
            }
            if (signerCount == 1 && schemeAllMatch) {
                matchedScheme = true;
            } else if (signerCount > 0 && !schemeAllMatch) {
                throw new SecurityException("APK signing certificate mismatch!");
            }
        }
        if (!matchedScheme) {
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
        byte[] rnd = new byte[6];
        new SecureRandom().nextBytes(rnd);
        StringBuilder hex = new StringBuilder(12);
        for (byte b : rnd) hex.append(String.format(Locale.US, "%02x", b & 0xff));
        String remotePath = "/data/local/tmp/wmusic_upd_" + hex + ".apk";
        try (LocalAdbClient adb = LocalAdbClient.connectLocal(ctx, cb::onStatus)) {
            try {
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
                if (out == null || !out.contains("Success")) {
                    throw new Exception("pm install failed: " + out);
                }
                cb.onStatus("✓ Updated!");
            } finally {
                try { adb.shell("rm -f '" + remotePath + "'"); } catch (Throwable ignored) {}
            }
        }
    }

    public static boolean isValidReleaseTag(String tag) {
        return tag != null && SAFE_TAG_RE.matcher(tag).matches();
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
