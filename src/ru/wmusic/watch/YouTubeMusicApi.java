package ru.wmusic.watch;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight YouTube Music InnerTube API client (zero GMS, zero DRM, works out of the box!).
 * - Anonymous Charts, Top 100 & Radio Mixes work immediately with zero login.
 * - Users can also add any public YouTube / YouTube Music playlist URLs or search mixes via Wi-Fi QR.
 * - Direct M4A (AAC, itag 140/139) audio stream extraction via InnerTube IOS client profile.
 * - Strict HTTPS host pinning on googlevideo.com / youtube.com + strict videoId/playlistId validation.
 */
public final class YouTubeMusicApi {
    private static final String PREFS = "wmusic_ytmusic";
    private static final String KEY_SAVED_PLS = "saved_playlists_json";
    private static final String KEY_COOKIE = "auth_cookie";
    private static final String KEY_ACCOUNT = "account_name";

    private static final String YTM_ORIGIN = "https://music.youtube.com";
    private static final String WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36";
    private static final String VISIONOS_UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15";
    private static final String VISIONOS_CLIENT_VER = "1.02";
    private static final String WEB_CLIENT_VER = "1.20250101.01.00";

    private static final long MAX_TRACK_BYTES = 80L * 1024 * 1024;
    private static final int MAX_HTTP_TEXT_BYTES = 5 * 1024 * 1024;
    private static final int MAX_COOKIE_LEN = 12288;
    private static final long VISITOR_TTL_MS = 25L * 60_000L;
    private static final Pattern VIDEO_ID_RE = Pattern.compile("^[A-Za-z0-9_-]{11}$");
    private static final Pattern PLAYLIST_ID_RE = Pattern.compile("^[A-Za-z0-9_-]{2,80}$");
    private static final Pattern URL_LIST_PARAM_RE = Pattern.compile("[?&]list=([A-Za-z0-9_-]{6,80})");
    private static final Pattern CURL_COOKIE_RE = Pattern.compile("(?i)(?:-H\\s+\\^?['\"]cookie:\\s*|-b\\s+\\^?['\"])([^'\"\\r\\n]+?)(?:\\^?['\"])");
    private static final Pattern JSON_COOKIE_RE = Pattern.compile("(?i)[\"']cookie[\"']\\s*[:=]\\s*[\"']([^'\"\\r\\n]+)[\"']");
    private static final Pattern VISITOR_DATA_RE = Pattern.compile("\"(Cg[A-Za-z0-9_%-]{15,})\"");
    private static final Pattern HLS_URI_RE = Pattern.compile("URI=\"([^\"]+)\"");

    private final SharedPreferences sp;
    private volatile String cachedVisitorData = "";
    private volatile long cachedVisitorAtMs = 0L;

    public YouTubeMusicApi(Context ctx) {
        this.sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** YouTube Music works immediately even without signing in! */
    public boolean isConfigured() {
        return true;
    }

    public boolean isLoggedIn() {
        String c = sp.getString(KEY_COOKIE, "");
        return !c.isEmpty() && !extractSapisid(c).isEmpty();
    }

    public String getAccountName() {
        return sp.getString(KEY_ACCOUNT, "");
    }

    public void logout() {
        sp.edit().remove(KEY_COOKIE).remove(KEY_ACCOUNT).apply();
    }

    /**
     * Optional browser cookie login (SAPISIDHASH) pasted from PC DevTools (raw cookie, "Cookie: ..." line, or Copy as cURL).
     * Verifies session against music.youtube.com/youtubei/v1/account/account_menu and saves cookie in private SharedPreferences.
     */
    public String connectCookie(String rawInput) throws Exception {
        String cookie = normalizeCookieInput(rawInput);
        String sapisid = extractSapisid(cookie);
        if (sapisid.isEmpty()) {
            throw new IllegalArgumentException("Cookie must contain SAPISID or __Secure-3PAPISID from music.youtube.com");
        }
        JSONObject body = new JSONObject();
        body.put("context", buildWebContext());
        JSONObject res = ytMusicPostWithCookie("account/account_menu", body, cookie);
        String account = extractActiveAccountName(res);
        if (account.isEmpty()) {
            throw new Exception("Cookie expired or not signed in to music.youtube.com");
        }
        sp.edit()
                .putString(KEY_COOKIE, cookie)
                .putString(KEY_ACCOUNT, account)
                .apply();
        DiagLog.i("YTM", "signed in account=" + account);
        return account;
    }

    public void likeTrack(String trackId, boolean like) throws Exception {
        if (!isLoggedIn()) throw new IllegalStateException("Not signed in to YouTube Music");
        String vid = stripPrefix(trackId);
        if (!isSafeVideoId(vid)) throw new SecurityException("Invalid videoId");
        JSONObject target = new JSONObject();
        target.put("videoId", vid);
        JSONObject body = new JSONObject();
        body.put("context", buildWebContext());
        body.put("target", target);
        ytMusicPost(like ? "like/like" : "like/removelike", body);
    }

    public int getSavedCount() {
        return loadSavedEntries().size();
    }

    public void clearSavedPlaylists() {
        sp.edit().remove(KEY_SAVED_PLS).apply();
    }

    /**
     * Adds either a YouTube / YouTube Music playlist URL (or playlist ID) OR a search/artist mix query.
     * Returns display title of the added playlist/mix.
     */
    public String addPlaylistOrQuery(String rawInput) throws Exception {
        String s = rawInput == null ? "" : rawInput.trim();
        if (s.isEmpty()) throw new IllegalArgumentException("Empty YouTube Music link or query");
        if (s.length() > 300) throw new IllegalArgumentException("Input too long");

        String listId = extractPlaylistId(s);
        String kind;
        String title;
        int count;

        if (listId != null) {
            if (!isSafePlaylistId(listId)) throw new SecurityException("Invalid YouTube playlist ID");
            JSONObject browse = ytMusicPost("browse", buildBrowseBody("VL" + listId));
            title = extractBrowseTitle(browse);
            if (title.isEmpty()) title = "YT Playlist";
            List<Track> sample = parseBrowseTracks(browse, title);
            if (sample.isEmpty()) throw new Exception("Playlist is empty or private");
            kind = "ytpl:" + listId;
            count = sample.size();
        } else {
            // Treat as search / artist mix query
            List<Track> sample = searchSongs(s, 15);
            if (sample.isEmpty()) throw new Exception("No songs found for: " + s);
            kind = "ytq:" + s;
            title = "YT: " + s;
            count = sample.size();
        }

        List<SavedEntry> entries = loadSavedEntries();
        for (int i = entries.size() - 1; i >= 0; i--) {
            if (entries.get(i).kind.equals(kind)) entries.remove(i);
        }
        entries.add(0, new SavedEntry(kind, title, count));
        while (entries.size() > 25) entries.remove(entries.size() - 1);
        saveEntries(entries);
        DiagLog.i("YTM", "added entry kind=" + kind + " title=" + title + " tracks=" + count);
        return title;
    }

    public List<Track.Playlist> fetchPlaylists() throws Exception {
        List<Track.Playlist> out = new ArrayList<>();
        Set<String> seenKinds = new LinkedHashSet<>();

        // 1) Authenticated library: Liked Music + personal playlists!
        if (isLoggedIn()) {
            out.add(new Track.Playlist("ytpl:LM", L10n.t("ytm_likes"), -1, true));
            seenKinds.add("ytpl:LM");
            try {
                JSONObject lib = ytMusicPost("browse", buildBrowseBody("FEmusic_liked_playlists"));
                Map<String, String> found = new LinkedHashMap<>();
                collectTwoRowPlaylists(lib, found);
                for (Map.Entry<String, String> e : found.entrySet()) {
                    String bid = e.getKey();
                    if (bid.startsWith("VL")) {
                        String plId = bid.substring(2);
                        String kind = "ytpl:" + plId;
                        if (isSafePlaylistId(plId) && seenKinds.add(kind)) {
                            out.add(new Track.Playlist(kind, e.getValue(), -1, false));
                        }
                    }
                }
            } catch (Throwable t) {
                DiagLog.w("YTM", "library browse err: " + t.getMessage());
            }
        }

        // 2) User's saved YouTube Music playlists / custom mixes (added via QR)
        for (SavedEntry e : loadSavedEntries()) {
            if (seenKinds.add(e.kind)) {
                out.add(new Track.Playlist(e.kind, e.title, e.count, false));
            }
        }

        // 3) Live global/regional charts from YouTube Music (works anonymously too!)
        try {
            JSONObject charts = ytMusicPost("browse", buildBrowseBody("FEmusic_charts"));
            Map<String, String> found = new LinkedHashMap<>();
            collectTwoRowPlaylists(charts, found);
            int added = 0;
            for (Map.Entry<String, String> e : found.entrySet()) {
                String bid = e.getKey();
                if (bid.startsWith("VL")) {
                    String plId = bid.substring(2);
                    String kind = "ytpl:" + plId;
                    if (isSafePlaylistId(plId) && seenKinds.add(kind)) {
                        out.add(new Track.Playlist(kind, e.getValue(), -1, !isLoggedIn() && added == 0));
                        if (++added >= 8) break;
                    }
                }
            }
        } catch (Throwable t) {
            DiagLog.w("YTM", "charts browse fallback: " + t.getMessage());
        }
        if (out.isEmpty()) {
            out.add(new Track.Playlist("ytq:Top Hits", "Top Hits", -1, true));
            out.add(new Track.Playlist("ytq:Workout Running Music", "Workout Mix", -1, false));
            out.add(new Track.Playlist("ytq:Lo-Fi Chill Beats", "Lo-Fi Beats", -1, false));
        }
        return out;
    }

    public List<Track> fetchPlaylistTracks(String kind, String title) throws Exception {
        if (kind == null) return new ArrayList<>();
        if (kind.startsWith("ytpl:")) {
            String plId = kind.substring(5);
            if (!isSafePlaylistId(plId)) throw new SecurityException("Invalid playlist ID");
            JSONObject res = ytMusicPost("browse", buildBrowseBody("VL" + plId));
            return parseBrowseTracks(res, title);
        }
        if (kind.startsWith("ytq:")) {
            String q = kind.substring(4);
            List<Track> tracks = searchSongs(q, 25);
            if (!tracks.isEmpty()) {
                // Expand into a 35-track radio mix seeded by the top match!
                try {
                    List<Track> radio = fetchRadioMix(stripPrefix(tracks.get(0).id), title);
                    if (radio.size() > tracks.size()) return radio;
                } catch (Throwable ignored) {}
            }
            return tracks;
        }
        return fetchQuickMix();
    }

    /**
     * 1-tap "YT Mix" for the Home screen: launches a fresh Radio Mix from user's top saved playlist
     * or live YouTube Music Trending Charts!
     */
    public List<Track> fetchQuickMix() throws Exception {
        if (isLoggedIn()) {
            try {
                List<Track> liked = fetchPlaylistTracks("ytpl:LM", L10n.t("ytm_likes"));
                if (!liked.isEmpty()) {
                    Track seed = liked.get(new java.util.Random().nextInt(Math.min(15, liked.size())));
                    List<Track> radio = fetchRadioMix(stripPrefix(seed.id), "YT Mix");
                    if (!radio.isEmpty()) return radio;
                    return liked;
                }
            } catch (Throwable ignored) {}
        }
        List<SavedEntry> saved = loadSavedEntries();
        if (!saved.isEmpty()) {
            List<Track> t = fetchPlaylistTracks(saved.get(0).kind, saved.get(0).title);
            if (!t.isEmpty()) return t;
        }
        List<Track.Playlist> pls = fetchPlaylists();
        for (Track.Playlist p : pls) {
            List<Track> t = fetchPlaylistTracks(p.kind, p.title);
            if (!t.isEmpty()) {
                // Return chart tracks directly, or expand first video into radio mix if small
                if (t.size() >= 10) return t;
                List<Track> radio = fetchRadioMix(stripPrefix(t.get(0).id), "YT Mix");
                return radio.isEmpty() ? t : radio;
            }
        }
        return searchSongs("Top Hits Music", 25);
    }

    public List<Track> fetchRadioMix(String videoId, String plTitle) throws Exception {
        if (!isSafeVideoId(videoId)) throw new SecurityException("Invalid videoId");
        JSONObject body = new JSONObject();
        body.put("context", buildWebContext());
        body.put("videoId", videoId);
        body.put("playlistId", "RDAMVM" + videoId);
        body.put("enablePersistentPlaylistPanel", true);
        body.put("isAudioOnly", true);

        JSONObject res = ytMusicPost("next", body);
        List<Track> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        collectRadioPanelTracks(res, plTitle, seen, out);
        return out;
    }

    public List<Track> searchSongs(String query, int maxCount) throws Exception {
        JSONObject body = new JSONObject();
        body.put("context", buildWebContext());
        body.put("query", query);
        body.put("params", "EgWKAQIIAWoMEAMQBBAJEAoQBRAV"); // Songs filter
        JSONObject res = ytMusicPost("search", body);
        List<Track> all = parseBrowseTracks(res, "YT: " + query);
        if (all.size() > maxCount) return new ArrayList<>(all.subList(0, maxCount));
        return all;
    }

    public Map<String, String> getStreamHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", VISIONOS_UA);
        return h;
    }

    /**
     * Resolves a direct HLS audio playlist URL (.m3u8, 128 kbps AAC itag 234 or 48 kbps itag 233)
     * via VISIONOS 1.02 + sw.js_data visitorData (no poToken, no JS challenge, no 1 MB 403 cutoff).
     * Passed directly to Android MediaPlayer for ~1.5s online playback start!
     */
    public String resolveHlsAudioPlaylistUrl(String trackId, int targetKbps) throws Exception {
        String videoId = stripPrefix(trackId);
        if (!isSafeVideoId(videoId)) throw new SecurityException("Invalid YouTube videoId");

        String masterUrl = resolveVisionOsHlsMaster(videoId);
        String master = httpGetValidatedText(masterUrl);
        String preferItag = (targetKbps > 0 && targetKbps <= 96) ? "/itag/233/" : "/itag/234/";
        String chosen = null;
        String fallback = null;
        for (String line : master.split("\\r?\\n")) {
            if (line.contains("TYPE=AUDIO") && line.contains("URI=")) {
                Matcher m = HLS_URI_RE.matcher(line);
                if (m.find()) {
                    String u = m.group(1);
                    if (u.contains(preferItag)) {
                        chosen = u;
                        break;
                    }
                    fallback = u;
                }
            }
        }
        String result = chosen != null ? chosen : fallback;
        if (result == null || result.isEmpty()) {
            throw new Exception("No HLS audio stream in manifest");
        }
        validateTrustedHttpsUrl(result);
        return result;
    }

    /**
     * Downloads a full YouTube Music track offline as a pure ADTS AAC file by fetching VISIONOS HLS
     * audio segments in parallel (4 worker threads) and stripping per-segment ID3 timestamp headers.
     */
    public boolean downloadTrackToFile(Track track, File destFile, int targetKbps,
                                       YandexMusicApi.DownloadControl ctrl) throws Exception {
        if (ctrl != null && ctrl.isAborted()) return false;
        String audioPlUrl = resolveHlsAudioPlaylistUrl(track.id, targetKbps);
        String playlist = httpGetValidatedText(audioPlUrl);

        List<String> segUrls = new ArrayList<>();
        for (String line : playlist.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("https://")) {
                validateTrustedHttpsUrl(trimmed);
                segUrls.add(trimmed);
            }
        }
        if (segUrls.isEmpty()) throw new Exception("Empty HLS audio segment list");
        if (segUrls.size() > 600) throw new Exception("Track too long (>600 HLS segments)");

        File tmp = new File(destFile.getParentFile(), destFile.getName() + "." + System.nanoTime() + ".tmp");
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            int total = segUrls.size();
            long written = 0L;
            int lastPct = -1;
            int batchSize = 4;
            for (int base = 0; base < total; base += batchSize) {
                if (ctrl != null && ctrl.isAborted()) {
                    tmp.delete();
                    return false;
                }
                int end = Math.min(total, base + batchSize);
                List<Future<byte[]>> futs = new ArrayList<>(end - base);
                for (int i = base; i < end; i++) {
                    final String segUrl = segUrls.get(i);
                    futs.add(pool.submit((Callable<byte[]>) () -> httpGetValidatedBytes(segUrl)));
                }
                for (Future<byte[]> f : futs) {
                    if (ctrl != null && ctrl.isAborted()) {
                        tmp.delete();
                        return false;
                    }
                    byte[] raw = f.get();
                    int off = id3PrefixLength(raw);
                    int len = raw.length - off;
                    if (len > 0) {
                        written += len;
                        if (written > MAX_TRACK_BYTES) {
                            throw new Exception("Track exceeds 80 MB limit");
                        }
                        fos.write(raw, off, len);
                    }
                }
                if (ctrl != null && ctrl.shouldYield()) {
                    try { Thread.sleep(120L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }
                if (ctrl != null) {
                    int pct = Math.min(100, (end * 100) / total);
                    if (pct >= lastPct + 10 || pct == 100) {
                        lastPct = pct;
                        ctrl.onProgress(pct);
                    }
                }
            }
            if (written < 1024L) throw new Exception("Downloaded YouTube audio is empty");
        } catch (Throwable t) {
            tmp.delete();
            throw t;
        } finally {
            pool.shutdownNow();
        }
        if (ctrl != null && ctrl.isAborted()) {
            tmp.delete();
            return false;
        }
        if (!tmp.renameTo(destFile)) {
            tmp.delete();
            throw new Exception("Rename failed");
        }
        return true;
    }

    private synchronized String ensureVisitorData(boolean forceRefresh) throws Exception {
        long now = System.currentTimeMillis();
        if (!forceRefresh && !cachedVisitorData.isEmpty() && (now - cachedVisitorAtMs) < VISITOR_TTL_MS) {
            return cachedVisitorData;
        }
        HttpURLConnection c = (HttpURLConnection) new URL("https://www.youtube.com/sw.js_data").openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(12_000);
        c.setRequestProperty("User-Agent", VISIONOS_UA);
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        if (is != null) {
            byte[] buf = new byte[8192];
            int r;
            int total = 0;
            while ((r = is.read(buf)) != -1 && total < 512 * 1024) {
                baos.write(buf, 0, r);
                total += r;
            }
            is.close();
        }
        c.disconnect();
        if (code < 200 || code >= 300) throw new Exception("YouTube sw.js_data HTTP " + code);
        Matcher m = VISITOR_DATA_RE.matcher(baos.toString("UTF-8"));
        if (!m.find()) throw new Exception("YouTube visitorData not found");
        cachedVisitorData = m.group(1);
        cachedVisitorAtMs = now;
        return cachedVisitorData;
    }

    private String resolveVisionOsHlsMaster(String videoId) throws Exception {
        String vd = ensureVisitorData(false);
        JSONObject res = postVisionOsPlayer(videoId, vd);
        JSONObject ps = res.optJSONObject("playabilityStatus");
        String status = ps != null ? ps.optString("status", "") : "";
        if (!"OK".equals(status)) {
            // Retry once with freshly fetched visitorData
            vd = ensureVisitorData(true);
            res = postVisionOsPlayer(videoId, vd);
            ps = res.optJSONObject("playabilityStatus");
            status = ps != null ? ps.optString("status", "") : "";
        }
        if (!"OK".equals(status)) {
            String reason = ps != null ? ps.optString("reason", status) : "Unavailable";
            throw new Exception("YouTube: " + reason);
        }
        JSONObject sd = res.optJSONObject("streamingData");
        String hls = sd != null ? sd.optString("hlsManifestUrl", "") : "";
        if (hls.isEmpty()) throw new Exception("No HLS manifest returned");
        validateTrustedHttpsUrl(hls);
        return hls;
    }

    private JSONObject postVisionOsPlayer(String videoId, String visitorData) throws Exception {
        JSONObject client = new JSONObject();
        client.put("clientName", "VISIONOS");
        client.put("clientVersion", VISIONOS_CLIENT_VER);
        client.put("deviceMake", "Apple");
        client.put("deviceModel", "RealityDevice17,1");
        client.put("userAgent", VISIONOS_UA);
        client.put("osName", "visionOS");
        client.put("osVersion", "26.5.23O471");
        client.put("hl", "en");
        client.put("visitorData", visitorData);
        JSONObject ctx = new JSONObject();
        ctx.put("client", client);
        JSONObject body = new JSONObject();
        body.put("context", ctx);
        body.put("videoId", videoId);
        body.put("contentCheckOk", true);
        body.put("racyCheckOk", true);

        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://www.youtube.com/youtubei/v1/player?prettyPrint=false").openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(10_000);
        c.setReadTimeout(15_000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setRequestProperty("User-Agent", VISIONOS_UA);
        c.setRequestProperty("X-YouTube-Client-Name", "101");
        c.setRequestProperty("X-YouTube-Client-Version", VISIONOS_CLIENT_VER);
        c.setRequestProperty("X-Goog-Visitor-Id", visitorData);
        c.setRequestProperty("Origin", "https://www.youtube.com");
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(payload.length);
        try (OutputStream os = c.getOutputStream()) {
            os.write(payload);
        }
        return readJsonResponse(c, "YTM Player");
    }

    private void validateTrustedHttpsUrl(String urlStr) throws Exception {
        URL u = new URL(urlStr);
        if (!"https".equalsIgnoreCase(u.getProtocol()) || !isTrustedYouTubeAudioHost(u.getHost())) {
            throw new SecurityException("Untrusted YouTube stream URL");
        }
    }

    private String httpGetValidatedText(String urlStr) throws Exception {
        return new String(httpGetValidatedBytes(urlStr), StandardCharsets.UTF_8);
    }

    private byte[] httpGetValidatedBytes(String urlStr) throws Exception {
        URL cur = new URL(urlStr);
        validateTrustedHttpsUrl(urlStr);
        for (int hop = 0; hop < 4; hop++) {
            HttpURLConnection c = (HttpURLConnection) cur.openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(10_000);
            c.setReadTimeout(20_000);
            c.setRequestProperty("User-Agent", VISIONOS_UA);
            int code = c.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.isEmpty()) throw new Exception("Empty redirect");
                URL next = new URL(cur, loc);
                if (!"https".equalsIgnoreCase(next.getProtocol()) || !isTrustedYouTubeAudioHost(next.getHost())) {
                    throw new SecurityException("Untrusted YouTube redirect host");
                }
                cur = next;
                continue;
            }
            if (code < 200 || code >= 300) {
                c.disconnect();
                throw new Exception("YTM Stream HTTP " + code);
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(32768);
            try (InputStream is = c.getInputStream()) {
                byte[] buf = new byte[16384];
                int r;
                int total = 0;
                while ((r = is.read(buf)) != -1) {
                    total += r;
                    if (total > MAX_HTTP_TEXT_BYTES) {
                        throw new Exception("YTM segment too large");
                    }
                    baos.write(buf, 0, r);
                }
            } finally {
                c.disconnect();
            }
            return baos.toByteArray();
        }
        throw new Exception("Too many YouTube redirects");
    }

    /** Returns byte offset past a leading ID3v2 tag (e.g. HLS AAC timestamp header), or 0 if none. */
    public static int id3PrefixLength(byte[] data) {
        if (data == null || data.length < 10) return 0;
        if (data[0] != 'I' || data[1] != 'D' || data[2] != '3') return 0;
        int sz = ((data[6] & 0x7F) << 21) | ((data[7] & 0x7F) << 14)
                | ((data[8] & 0x7F) << 7) | (data[9] & 0x7F);
        int end = 10 + sz;
        return (end > 0 && end <= data.length) ? end : 0;
    }

    // ==================== PARSERS & HELPERS ====================

    private JSONObject buildWebContext() throws Exception {
        JSONObject client = new JSONObject();
        client.put("clientName", "WEB_REMIX");
        client.put("clientVersion", WEB_CLIENT_VER);
        client.put("hl", effectiveHl());
        client.put("gl", effectiveGl());
        JSONObject ctx = new JSONObject();
        ctx.put("client", client);
        return ctx;
    }

    private JSONObject buildBrowseBody(String browseId) throws Exception {
        JSONObject body = new JSONObject();
        body.put("context", buildWebContext());
        body.put("browseId", browseId);
        return body;
    }

    private JSONObject ytMusicPost(String endpoint, JSONObject body) throws Exception {
        return ytMusicPostWithCookie(endpoint, body, sp.getString(KEY_COOKIE, ""));
    }

    private JSONObject ytMusicPostWithCookie(String endpoint, JSONObject body, String cookie) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(
                YTM_ORIGIN + "/youtubei/v1/" + endpoint + "?prettyPrint=false").openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(10_000);
        c.setReadTimeout(15_000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setRequestProperty("User-Agent", WEB_UA);
        c.setRequestProperty("Origin", YTM_ORIGIN);
        c.setRequestProperty("Referer", YTM_ORIGIN + "/");
        if (cookie != null && !cookie.isEmpty()) {
            String sapisid = extractSapisid(cookie);
            if (!sapisid.isEmpty()) {
                long ts = System.currentTimeMillis() / 1000L;
                c.setRequestProperty("Cookie", cookie);
                c.setRequestProperty("Authorization", computeSapisidHash(ts, sapisid, YTM_ORIGIN));
                c.setRequestProperty("X-Origin", YTM_ORIGIN);
                c.setRequestProperty("X-Goog-AuthUser", "0");
            }
        }
        byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(b.length);
        try (OutputStream os = c.getOutputStream()) {
            os.write(b);
        }
        return readJsonResponse(c, "YTM " + endpoint);
    }

    public static String normalizeCookieInput(String raw) {
        if (raw == null) throw new IllegalArgumentException("Empty cookie");
        String s = raw.trim();
        if (s.isEmpty()) throw new IllegalArgumentException("Empty cookie");
        boolean isCmdCurl = s.contains("^\"");
        // Support pasting full "Copy as cURL" (bash or Windows cmd), "Copy as fetch", or "Copy as PowerShell"
        Matcher cm = CURL_COOKIE_RE.matcher(s);
        if (cm.find()) {
            s = cm.group(1).trim();
            if (isCmdCurl) {
                s = s.replace("^^", "\u0001").replace("^", "").replace("\u0001", "^");
            }
        } else {
            Matcher jm = JSON_COOKIE_RE.matcher(s);
            if (jm.find()) {
                s = jm.group(1).trim();
            } else if (s.regionMatches(true, 0, "cookie:", 0, 7)) {
                s = s.substring(7).trim();
            }
        }
        if (s.length() > MAX_COOKIE_LEN) {
            throw new IllegalArgumentException("Cookie too long");
        }
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                throw new SecurityException("Invalid control character in cookie");
            }
        }
        return s;
    }

    public static String extractSapisid(String cookie) {
        if (cookie == null || cookie.isEmpty()) return "";
        String fallback = "";
        for (String part : cookie.split(";")) {
            String p = part.trim();
            int eq = p.indexOf('=');
            if (eq <= 0) continue;
            String k = p.substring(0, eq).trim();
            String v = p.substring(eq + 1).trim();
            if ("SAPISID".equals(k) && !v.isEmpty()) return v;
            if ("__Secure-3PAPISID".equals(k) && !v.isEmpty()) fallback = v;
        }
        return fallback;
    }

    public static String computeSapisidHash(long timestampSec, String sapisid, String origin) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        String input = timestampSec + " " + sapisid + " " + origin;
        byte[] d = md.digest(input.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(40);
        for (byte b : d) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        return "SAPISIDHASH " + timestampSec + "_" + sb;
    }

    private static String extractActiveAccountName(JSONObject root) {
        String[] holder = {""};
        findActiveAccountName(root, holder);
        return holder[0];
    }

    private static void findActiveAccountName(Object node, String[] holder) {
        if (!holder[0].isEmpty() || node == null) return;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONObject hdr = obj.optJSONObject("activeAccountHeaderRenderer");
            if (hdr != null) {
                String name = readRunsText(hdr.optJSONObject("accountName"));
                if (name.isEmpty()) name = readRunsText(hdr.optJSONObject("channelHandle"));
                holder[0] = name.isEmpty() ? "YouTube Account" : name;
                return;
            }
            JSONArray names = obj.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    findActiveAccountName(obj.opt(names.optString(i)), holder);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                findActiveAccountName(arr.opt(i), holder);
            }
        }
    }

    private static JSONObject readJsonResponse(HttpURLConnection c, String label) throws Exception {
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        if (is != null) {
            byte[] buf = new byte[8192];
            int r;
            int total = 0;
            while ((r = is.read(buf)) != -1) {
                total += r;
                if (total > MAX_HTTP_TEXT_BYTES) {
                    is.close();
                    c.disconnect();
                    throw new Exception(label + " response too large");
                }
                baos.write(buf, 0, r);
            }
            is.close();
        }
        c.disconnect();
        if (code < 200 || code >= 300) throw new Exception(label + " HTTP " + code);
        return new JSONObject(baos.toString("UTF-8"));
    }

    private static List<Track> parseBrowseTracks(JSONObject root, String plTitle) {
        List<Track> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        collectResponsiveItems(root, plTitle, seen, out);
        return out;
    }

    private static void collectResponsiveItems(Object node, String plTitle, Set<String> seen, List<Track> out) {
        if (out.size() >= 100 || node == null) return;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONObject item = obj.optJSONObject("musicResponsiveListItemRenderer");
            if (item != null) {
                Track t = parseResponsiveTrack(item, plTitle);
                if (t != null && seen.add(t.id)) out.add(t);
                return;
            }
            JSONArray names = obj.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    collectResponsiveItems(obj.opt(names.optString(i)), plTitle, seen, out);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                collectResponsiveItems(arr.opt(i), plTitle, seen, out);
            }
        }
    }

    private static Track parseResponsiveTrack(JSONObject item, String plTitle) {
        String vid = "";
        JSONObject pid = item.optJSONObject("playlistItemData");
        if (pid != null) vid = pid.optString("videoId", "");
        if (!isSafeVideoId(vid)) {
            vid = findFirstVideoId(item.optJSONObject("overlay"));
        }
        if (!isSafeVideoId(vid)) {
            vid = findFirstVideoId(item.optJSONArray("flexColumns"));
        }
        if (!isSafeVideoId(vid)) return null;

        JSONArray flex = item.optJSONArray("flexColumns");
        String title = flex != null && flex.length() > 0 ? readFlexText(flex.optJSONObject(0)) : "";
        String artist = flex != null && flex.length() > 1 ? readFlexArtist(flex.optJSONObject(1)) : "";
        if (title.isEmpty()) return null;

        long durMs = 0L;
        JSONArray fixed = item.optJSONArray("fixedColumns");
        if (fixed != null && fixed.length() > 0) {
            JSONObject fc = fixed.optJSONObject(0);
            JSONObject r = fc != null ? fc.optJSONObject("musicResponsiveListItemFixedColumnRenderer") : null;
            if (r != null) durMs = parseDurationMs(readRunsText(r.optJSONObject("text")));
        }
        return new Track("yt_" + vid, title, artist.isEmpty() ? "YouTube Music" : artist,
                durMs, Track.SOURCE_YTMUSIC, null, plTitle);
    }

    private static void collectRadioPanelTracks(Object node, String plTitle, Set<String> seen, List<Track> out) {
        if (out.size() >= 60 || node == null) return;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONObject item = obj.optJSONObject("playlistPanelVideoRenderer");
            if (item != null) {
                String vid = item.optString("videoId", "");
                if (isSafeVideoId(vid)) {
                    String title = readRunsText(item.optJSONObject("title"));
                    String artist = readFirstRunText(item.optJSONObject("longBylineText"));
                    if (artist.isEmpty()) artist = readFirstRunText(item.optJSONObject("shortBylineText"));
                    long durMs = parseDurationMs(readRunsText(item.optJSONObject("lengthText")));
                    if (!title.isEmpty() && seen.add("yt_" + vid)) {
                        out.add(new Track("yt_" + vid, title, artist.isEmpty() ? "YouTube Music" : artist,
                                durMs, Track.SOURCE_YTMUSIC, null, plTitle));
                    }
                }
                return;
            }
            JSONArray names = obj.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    collectRadioPanelTracks(obj.opt(names.optString(i)), plTitle, seen, out);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                collectRadioPanelTracks(arr.opt(i), plTitle, seen, out);
            }
        }
    }

    private static void collectTwoRowPlaylists(Object node, Map<String, String> out) {
        if (out.size() >= 16 || node == null) return;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONObject row = obj.optJSONObject("musicTwoRowItemRenderer");
            if (row != null) {
                String title = readRunsText(row.optJSONObject("title"));
                JSONObject nav = row.optJSONObject("navigationEndpoint");
                JSONObject be = nav != null ? nav.optJSONObject("browseEndpoint") : null;
                String bid = be != null ? be.optString("browseId", "") : "";
                if (!title.isEmpty() && bid.startsWith("VL") && !out.containsKey(bid)) {
                    out.put(bid, title);
                }
                return;
            }
            JSONArray names = obj.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    collectTwoRowPlaylists(obj.opt(names.optString(i)), out);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                collectTwoRowPlaylists(arr.opt(i), out);
            }
        }
    }

    private static String extractBrowseTitle(JSONObject root) {
        JSONObject hdr = root.optJSONObject("header");
        if (hdr != null) {
            JSONObject d = hdr.optJSONObject("musicDetailHeaderRenderer");
            if (d != null) return readRunsText(d.optJSONObject("title"));
            JSONObject e = hdr.optJSONObject("musicEditablePlaylistDetailHeaderRenderer");
            if (e != null) {
                JSONObject h2 = e.optJSONObject("header");
                JSONObject r2 = h2 != null ? h2.optJSONObject("musicDetailHeaderRenderer") : null;
                if (r2 != null) return readRunsText(r2.optJSONObject("title"));
            }
        }
        String[] holder = {""};
        findResponsiveHeaderTitle(root, holder);
        return holder[0];
    }

    private static void findResponsiveHeaderTitle(Object node, String[] holder) {
        if (!holder[0].isEmpty() || node == null) return;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONObject r = obj.optJSONObject("musicResponsiveHeaderRenderer");
            if (r != null) {
                holder[0] = readRunsText(r.optJSONObject("title"));
                return;
            }
            JSONArray names = obj.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    findResponsiveHeaderTitle(obj.opt(names.optString(i)), holder);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                findResponsiveHeaderTitle(arr.opt(i), holder);
            }
        }
    }

    private static String readFlexText(JSONObject flexCol) {
        if (flexCol == null) return "";
        JSONObject r = flexCol.optJSONObject("musicResponsiveListItemFlexColumnRenderer");
        return r != null ? readRunsText(r.optJSONObject("text")) : "";
    }

    private static String readFlexArtist(JSONObject flexCol) {
        if (flexCol == null) return "";
        JSONObject r = flexCol.optJSONObject("musicResponsiveListItemFlexColumnRenderer");
        JSONObject txt = r != null ? r.optJSONObject("text") : null;
        JSONArray runs = txt != null ? txt.optJSONArray("runs") : null;
        if (runs == null || runs.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < runs.length(); i++) {
            JSONObject run = runs.optJSONObject(i);
            if (run == null) continue;
            String t = run.optString("text", "");
            if (" • ".equals(t) || " · ".equals(t)) {
                if (sb.length() > 0) break; // Stop before album/views/duration metadata
                continue;
            }
            if ("Song".equalsIgnoreCase(t) || "Video".equalsIgnoreCase(t)) continue;
            sb.append(t);
        }
        return sb.toString().trim();
    }

    private static String readRunsText(JSONObject textObj) {
        if (textObj == null) return "";
        JSONArray runs = textObj.optJSONArray("runs");
        if (runs == null) return textObj.optString("simpleText", "");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < runs.length(); i++) {
            JSONObject r = runs.optJSONObject(i);
            if (r != null) sb.append(r.optString("text", ""));
        }
        return sb.toString().trim();
    }

    private static String readFirstRunText(JSONObject textObj) {
        if (textObj == null) return "";
        JSONArray runs = textObj.optJSONArray("runs");
        if (runs == null || runs.length() == 0) return "";
        JSONObject r = runs.optJSONObject(0);
        return r != null ? r.optString("text", "").trim() : "";
    }

    private static String findFirstVideoId(Object node) {
        if (node == null) return "";
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            String v = obj.optString("videoId", "");
            if (isSafeVideoId(v)) return v;
            JSONArray names = obj.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    String found = findFirstVideoId(obj.opt(names.optString(i)));
                    if (!found.isEmpty()) return found;
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                String found = findFirstVideoId(arr.opt(i));
                if (!found.isEmpty()) return found;
            }
        }
        return "";
    }

    public static long parseDurationMs(String s) {
        if (s == null || s.trim().isEmpty()) return 0L;
        String[] parts = s.trim().split(":");
        try {
            long sec = 0L;
            for (String p : parts) sec = sec * 60L + Long.parseLong(p.trim());
            return sec * 1000L;
        } catch (Throwable t) {
            return 0L;
        }
    }

    public static String extractPlaylistId(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        Matcher m = URL_LIST_PARAM_RE.matcher(s);
        if (m.find()) return m.group(1);
        if ((s.startsWith("PL") || s.startsWith("OLAK5uy_") || s.startsWith("RDCLAK5uy_"))
                && isSafePlaylistId(s)) {
            return s;
        }
        return null;
    }

    public static boolean isSafeVideoId(String id) {
        return id != null && VIDEO_ID_RE.matcher(id).matches();
    }

    public static boolean isSafePlaylistId(String id) {
        return id != null && PLAYLIST_ID_RE.matcher(id).matches();
    }

    public static boolean isTrustedYouTubeAudioHost(String host) {
        if (host == null) return false;
        String h = host.trim().toLowerCase(Locale.US);
        return "googlevideo.com".equals(h) || h.endsWith(".googlevideo.com")
                || "youtube.com".equals(h) || h.endsWith(".youtube.com");
    }

    private static String stripPrefix(String id) {
        if (id == null) return "";
        return id.startsWith("yt_") ? id.substring(3) : id;
    }

    private static String effectiveHl() {
        String l = L10n.getEffectiveLang();
        return (l == null || l.isEmpty()) ? "en" : l;
    }

    private static String effectiveGl() {
        String l = L10n.getEffectiveLang();
        if ("ru".equals(l)) return "RU";
        if ("de".equals(l)) return "DE";
        if ("es".equals(l)) return "ES";
        return "US";
    }

    private static final class SavedEntry {
        final String kind;
        final String title;
        final int count;
        SavedEntry(String kind, String title, int count) {
            this.kind = kind;
            this.title = title;
            this.count = count;
        }
    }

    private List<SavedEntry> loadSavedEntries() {
        List<SavedEntry> out = new ArrayList<>();
        String raw = sp.getString(KEY_SAVED_PLS, "");
        if (raw.isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String k = o.optString("k", "");
                String t = o.optString("t", "");
                int c = o.optInt("c", -1);
                if (!k.isEmpty() && !t.isEmpty()) out.add(new SavedEntry(k, t, c));
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private void saveEntries(List<SavedEntry> entries) {
        try {
            JSONArray arr = new JSONArray();
            for (SavedEntry e : entries) {
                JSONObject o = new JSONObject();
                o.put("k", e.kind);
                o.put("t", e.title);
                o.put("c", e.count);
                arr.put(o);
            }
            sp.edit().putString(KEY_SAVED_PLS, arr.toString()).apply();
        } catch (Throwable ignored) {}
    }
}
