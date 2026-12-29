package ru.wmusic.watch;

import java.io.File;
import java.io.FileOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * JVM security & hardening test suite for W-Music core classes.
 */
public final class SecurityTest {
    private static int passed = 0;

    private static void check(String name, boolean cond) {
        if (!cond) throw new AssertionError("FAIL: " + name);
        passed++;
    }

    private static byte[] hexToBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        String apkPath = args.length > 0 ? args[0] : "W-music.apk";
        String certHex = args.length > 1 ? args[1] : "b77b76743135991a6ab9c9980e1bc5b925089f0016d2532675b927784055444e";

        // 1. Filename sanitization & path traversal defense
        check("sanitize strips unix traversal", "passwd".equals(TrackStore.sanitizeFilename("../../etc/passwd")));
        check("sanitize strips windows traversal", "cmd.exe".equals(TrackStore.sanitizeFilename("..\\..\\Windows\\cmd.exe")));
        check("sanitize strips leading dots", "secret.mp3".equals(TrackStore.sanitizeFilename("...secret.mp3")));
        check("sanitize strips null/ctrl bytes", !TrackStore.sanitizeFilename("a\u0000b\rc\nd.mp3").contains("\u0000"));
        check("sanitize caps length <= 100", TrackStore.sanitizeFilename("a".repeat(250) + ".mp3").length() <= 100);
        check("allowlist audio accepts mp3/flac", TrackStore.isAllowedAudioFilename("Song.MP3") && TrackStore.isAllowedAudioFilename("HiRes.flac"));
        check("allowlist audio blocks html/apk/sh", !TrackStore.isAllowedAudioFilename("evil.html")
                && !TrackStore.isAllowedAudioFilename("evil.apk")
                && !TrackStore.isAllowedAudioFilename("evil.mp3.sh"));

        // 2. Folder (playlist) sanitization defense
        check("folder rejects dotdot", "".equals(TrackStore.sanitizeFolderName("..")));
        check("folder rejects dot", "".equals(TrackStore.sanitizeFolderName(".")));
        check("folder rejects traversal prefix", "".equals(TrackStore.sanitizeFolderName("../../etc")));
        check("folder rejects windows traversal", "".equals(TrackStore.sanitizeFolderName("..\\..\\Windows")));
        check("folder keeps top folder only", "Бег 2026".equals(TrackStore.sanitizeFolderName("Бег 2026/disc1/sub")));
        check("folder strips leading slash", "Rock".equals(TrackStore.sanitizeFolderName("/Rock/sub")));
        check("folder caps length <= 64", TrackStore.sanitizeFolderName("x".repeat(150)).length() == 64);

        // 3. SoundCloud host allowlist (regression for suffix confusion bug)
        check("SC allows api-v2.soundcloud.com", SoundCloudApi.isTrustedSoundCloudHost("api-v2.soundcloud.com"));
        check("SC allows soundcloud.com", SoundCloudApi.isTrustedSoundCloudHost("soundcloud.com"));
        check("SC blocks evilsoundcloud.com", !SoundCloudApi.isTrustedSoundCloudHost("evilsoundcloud.com"));
        check("SC blocks soundcloud.com.evil.org", !SoundCloudApi.isTrustedSoundCloudHost("soundcloud.com.evil.org"));
        check("SC blocks null/empty", !SoundCloudApi.isTrustedSoundCloudHost(null) && !SoundCloudApi.isTrustedSoundCloudHost(""));

        // 4. UpdateManager release tag validation
        check("tag allows v1.3.0", UpdateManager.isValidReleaseTag("v1.3.0"));
        check("tag allows 1.3.0-beta1", UpdateManager.isValidReleaseTag("1.3.0-beta1"));
        check("tag blocks path traversal", !UpdateManager.isValidReleaseTag("../v1.3.0"));
        check("tag blocks query injection", !UpdateManager.isValidReleaseTag("v1.3.0?foo=bar"));
        check("tag blocks fragment", !UpdateManager.isValidReleaseTag("v1.3.0#x"));
        check("tag blocks slash", !UpdateManager.isValidReleaseTag("v1.3.0/evil"));

        // 5. Subsonic salted MD5 token determinism
        check("subsonic md5 vector", "26719a1196d2a940705a59634eb18eab".equals(
                SubsonicApi.computeSubsonicToken("sesame", "c19b2d")));

        // 5b. YouTube Music host allowlist, videoId/playlistId & duration validation
        check("YTM allows googlevideo subdomain", YouTubeMusicApi.isTrustedYouTubeAudioHost("rr3---sn-abc.googlevideo.com"));
        check("YTM allows music.youtube.com", YouTubeMusicApi.isTrustedYouTubeAudioHost("music.youtube.com"));
        check("YTM blocks evilgooglevideo.com", !YouTubeMusicApi.isTrustedYouTubeAudioHost("evilgooglevideo.com"));
        check("YTM blocks googlevideo.com.evil.org", !YouTubeMusicApi.isTrustedYouTubeAudioHost("googlevideo.com.evil.org"));
        check("YTM blocks null/empty host", !YouTubeMusicApi.isTrustedYouTubeAudioHost(null) && !YouTubeMusicApi.isTrustedYouTubeAudioHost(""));
        check("YTM accepts valid 11-char videoId", YouTubeMusicApi.isSafeVideoId("4D7u5KF7SP8"));
        check("YTM blocks bad/traversal videoId", !YouTubeMusicApi.isSafeVideoId("../etc/pass") && !YouTubeMusicApi.isSafeVideoId("short"));
        check("YTM extracts playlist ID from URL", "PL4fGSI1pDJn6PdL-nb0NaA0lAwyzsJ9XX".equals(
                YouTubeMusicApi.extractPlaylistId("https://music.youtube.com/playlist?list=PL4fGSI1pDJn6PdL-nb0NaA0lAwyzsJ9XX&si=abc")));
        check("YTM rejects injection playlist ID", !YouTubeMusicApi.isSafePlaylistId("PL123&evil=1"));
        check("YTM parses duration", YouTubeMusicApi.parseDurationMs("3:45") == 225_000L && YouTubeMusicApi.parseDurationMs("1:02:03") == 3_723_000L);
        check("YTM normalizes raw & Cookie: header", "SAPISID=abc/123; SID=xyz".equals(
                YouTubeMusicApi.normalizeCookieInput("Cookie: SAPISID=abc/123; SID=xyz")));
        check("YTM extracts cookie from Copy as cURL (bash)", "SAPISID=tok1; HSID=2".equals(
                YouTubeMusicApi.normalizeCookieInput("curl 'https://music.youtube.com/youtubei/v1/browse' -H 'cookie: SAPISID=tok1; HSID=2' --compressed")));
        check("YTM extracts cookie from Copy as cURL (Windows cmd)", "SAPISID=tok2; HSID=3".equals(
                YouTubeMusicApi.normalizeCookieInput("curl ^\"https://music.youtube.com/youtubei/v1/browse^\" ^ -H ^\"cookie: SAPISID=tok2; HSID=3^\"")));
        check("YTM extracts cookie from Copy as fetch", "SAPISID=tok3; SID=4".equals(
                YouTubeMusicApi.normalizeCookieInput("fetch(\"https://music.youtube.com/...\", {\"headers\": {\"cookie\": \"SAPISID=tok3; SID=4\"}})")));
        check("YTM extracts SAPISID / 3PAPISID", "abc/123".equals(YouTubeMusicApi.extractSapisid("SID=1; SAPISID=abc/123; HSID=2"))
                && "fb/999".equals(YouTubeMusicApi.extractSapisid("SID=1; __Secure-3PAPISID=fb/999")));
        boolean crlfBlocked = false;
        try { YouTubeMusicApi.normalizeCookieInput("SAPISID=abc\r\nX-Evil: 1"); } catch (SecurityException expected) { crlfBlocked = true; }
        check("YTM blocks CRLF header injection in cookie", crlfBlocked);
        String sh = YouTubeMusicApi.computeSapisidHash(1700000000L, "test_sapisid", "https://music.youtube.com");
        check("YTM SAPISIDHASH format valid", sh.startsWith("SAPISIDHASH 1700000000_") && sh.length() == "SAPISIDHASH 1700000000_".length() + 40);
        byte[] id3Sample = new byte[]{'I','D','3', 3, 0, 0, 0, 0, 0, 4, 1, 2, 3, 4, (byte)0xFF, (byte)0xF1};
        check("YTM id3PrefixLength strips ID3v2 header", YouTubeMusicApi.id3PrefixLength(id3Sample) == 14);
        check("YTM id3PrefixLength ignores raw ADTS", YouTubeMusicApi.id3PrefixLength(new byte[]{(byte)0xFF, (byte)0xF1, 0, 0, 0, 0, 0, 0, 0, 0}) == 0);

        // 5c. Jellyfin URL & itemId validation
        check("JF normalizes https URL", "https://jf.example.com".equals(JellyfinApi.normalizeAndValidateServerUrl("jf.example.com/")));
        check("JF accepts LAN http URL", "http://192.168.1.50:8096".equals(JellyfinApi.normalizeAndValidateServerUrl("http://192.168.1.50:8096/")));
        for (String badJf : new String[]{"file:///etc/passwd", "javascript:alert(1)", "https://user:pass@jf.example.com", "https://jf.example.com\r\nX-Inject: 1"}) {
            boolean blocked = false;
            try { JellyfinApi.normalizeAndValidateServerUrl(badJf); } catch (Exception expected) { blocked = true; }
            check("JF blocks unsafe URL: " + badJf, blocked);
        }
        check("JF accepts hex itemId", JellyfinApi.isSafeItemId("a1b2c3d4e5f67890"));
        check("JF blocks traversal itemId", !JellyfinApi.isSafeItemId("../admin") && !JellyfinApi.isSafeItemId("id?foo=bar"));

        // 5d. WatchUi source theme colors null-safety & 6 distinct accents
        check("WatchUi null accent fallback", WatchUi.sourceAccent(null) == 0xFF2EE58C);
        java.util.Set<Integer> accents = new java.util.HashSet<>();
        for (String s : new String[]{Track.SOURCE_YANDEX, Track.SOURCE_YTMUSIC, Track.SOURCE_JELLYFIN, Track.SOURCE_SUBSONIC, Track.SOURCE_SOUNDCLOUD, Track.SOURCE_LOCAL}) {
            accents.add(WatchUi.sourceAccent(s));
        }
        check("WatchUi 6 distinct source accents", accents.size() == 6);
        check("WatchUi aura color has alpha", ((WatchUi.sourceAuraColor(Track.SOURCE_YTMUSIC) >>> 24) & 0xFF) > 0
                && ((WatchUi.sourceAuraColor(Track.SOURCE_JELLYFIN) >>> 24) & 0xFF) > 0);

        // 6. APK v2/v3 cert pinning (positive + negative cases)
        File realApk = new File(apkPath);
        byte[] realSha = hexToBytes(certHex);
        UpdateManager.verifyApkV2V3CertPin(realApk, realSha);
        passed++;

        boolean rejectedWrongCert = false;
        try {
            UpdateManager.verifyApkV2V3CertPin(realApk, new byte[32]);
        } catch (SecurityException expected) {
            rejectedWrongCert = true;
        }
        check("cert pin rejects wrong sha256", rejectedWrongCert);

        // Plain ZIP without APK Signing Block must be rejected
        File fakeZip = File.createTempFile("wmusic_fake_", ".apk");
        try {
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(fakeZip))) {
                zos.putNextEntry(new ZipEntry("AndroidManifest.xml"));
                zos.write("fake".getBytes());
                zos.closeEntry();
            }
            boolean rejectedUnsigned = false;
            try {
                UpdateManager.verifyApkV2V3CertPin(fakeZip, realSha);
            } catch (SecurityException expected) {
                rejectedUnsigned = true;
            }
            check("cert pin rejects unsigned ZIP", rejectedUnsigned);
        } finally {
            fakeZip.delete();
        }

        // Truncated/garbage file must be rejected
        File garbage = File.createTempFile("wmusic_garbage_", ".apk");
        try {
            try (FileOutputStream fos = new FileOutputStream(garbage)) {
                fos.write("not an apk at all".getBytes());
            }
            boolean rejectedGarbage = false;
            try {
                UpdateManager.verifyApkV2V3CertPin(garbage, realSha);
            } catch (Exception expected) {
                rejectedGarbage = true;
            }
            check("cert pin rejects garbage file", rejectedGarbage);
        } finally {
            garbage.delete();
        }

        System.out.println("JAVA SECURITY TESTS PASSED: " + passed + "/" + passed);
    }
}
