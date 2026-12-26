package ru.wmusic.watch;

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
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight pure-Java Yandex Music API client (api.music.yandex.net).
 */
public final class YandexMusicApi {
    private static final String BASE = "https://api.music.yandex.net";
    private static final String SIGN_SALT = "XGRlBW9FXlekgbPrRHuSiA";
    private static final String YM_CLIENT = "YandexMusicAndroid/24023621";

    private final YandexAuth auth;

    public YandexMusicApi(YandexAuth auth) {
        this.auth = auth;
    }

    public static final class AccountInfo {
        public final String uid;
        public final String login;
        public final boolean hasPlus;
        AccountInfo(String uid, String login, boolean hasPlus) {
            this.uid = uid;
            this.login = login;
            this.hasPlus = hasPlus;
        }
    }

    public AccountInfo fetchAccountStatus() throws Exception {
        JSONObject root = apiGet("/account/status");
        JSONObject res = root.getJSONObject("result");
        JSONObject acc = res.getJSONObject("account");
        String uid = String.valueOf(acc.getLong("uid"));
        String login = acc.optString("login", acc.optString("displayName", "user"));
        JSONObject plus = res.optJSONObject("plus");
        boolean hasPlus = plus != null && plus.optBoolean("hasPlus", false);
        auth.updateAccountInfo(uid, login, hasPlus);
        DiagLog.i("API", "account/status ok uid=" + uid + " login=" + login + " plus=" + hasPlus);
        return new AccountInfo(uid, login, hasPlus);
    }

    public List<Track.Playlist> fetchPlaylists() throws Exception {
        String uid = ensureUid();
        List<Track.Playlist> out = new ArrayList<>();
        out.add(new Track.Playlist("likes", "Мне нравится", -1, true));

        JSONObject root = apiGet("/users/" + uid + "/playlists/list");
        JSONArray arr = root.optJSONArray("result");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject p = arr.getJSONObject(i);
                String kind = String.valueOf(p.optLong("kind", 0));
                String title = p.optString("title", "Плейлист");
                int cnt = p.optInt("trackCount", 0);
                out.add(new Track.Playlist(kind, title, cnt, false));
            }
        }
        DiagLog.i("API", "playlists/list count=" + out.size());
        return out;
    }

    public java.util.Set<String> fetchLikedTrackIds() throws Exception {
        String uid = ensureUid();
        JSONObject root = apiGet("/users/" + uid + "/likes/tracks");
        JSONObject lib = root.getJSONObject("result").getJSONObject("library");
        JSONArray arr = lib.optJSONArray("tracks");
        java.util.Set<String> out = new java.util.HashSet<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String id = arr.getJSONObject(i).optString("id", "");
                if (!id.isEmpty()) out.add(id);
            }
        }
        DiagLog.i("API", "likedIds count=" + out.size());
        return out;
    }

    public List<Track> fetchLikesTracks(int limit) throws Exception {
        String uid = ensureUid();
        JSONObject root = apiGet("/users/" + uid + "/likes/tracks");
        JSONObject lib = root.getJSONObject("result").getJSONObject("library");
        JSONArray arr = lib.optJSONArray("tracks");
        List<String> ids = new ArrayList<>();
        if (arr != null) {
            int max = Math.min(arr.length(), limit);
            for (int i = 0; i < max; i++) {
                JSONObject item = arr.getJSONObject(i);
                String id = item.optString("id", "");
                if (!id.isEmpty()) ids.add(id);
            }
        }
        List<Track> tracks = fetchTracksByIds(ids, "Мне нравится");
        DiagLog.i("API", "likes/tracks fetched=" + tracks.size());
        return tracks;
    }

    public List<Track> fetchPlaylistTracks(String kind, String title, int limit) throws Exception {
        String uid = ensureUid();
        JSONObject root = apiGet("/users/" + uid + "/playlists/" + kind);
        JSONObject res = root.getJSONObject("result");
        JSONArray arr = res.optJSONArray("tracks");
        List<Track> tracks = new ArrayList<>();
        List<String> missingIds = new ArrayList<>();
        if (arr != null) {
            int max = Math.min(arr.length(), limit);
            for (int i = 0; i < max; i++) {
                JSONObject item = arr.getJSONObject(i);
                JSONObject tObj = item.optJSONObject("track");
                if (tObj != null) {
                    tracks.add(parseTrack(tObj, title));
                } else {
                    String id = item.optString("id", "");
                    if (!id.isEmpty()) missingIds.add(id);
                }
            }
        }
        if (tracks.isEmpty() && !missingIds.isEmpty()) {
            tracks.addAll(fetchTracksByIds(missingIds, title));
        }
        DiagLog.i("API", "playlist kind=" + kind + " fetched=" + tracks.size());
        return tracks;
    }

    public static final class WaveBatch {
        public final String sessionId;
        public final String batchId;
        public final String seed;
        public final List<Track> tracks;
        WaveBatch(String sessionId, String batchId, String seed, List<Track> tracks) {
            this.sessionId = sessionId;
            this.batchId = batchId;
            this.seed = seed;
            this.tracks = tracks;
        }
    }

    public WaveBatch startMyWave(String seed, String moodSeed) throws Exception {
        String effectiveSeed = (seed == null || seed.isEmpty()) ? "user:onyourwave" : seed;
        JSONObject payload = new JSONObject();
        JSONArray seeds = new JSONArray();
        seeds.put(effectiveSeed);
        if (moodSeed != null && !moodSeed.isEmpty()) {
            seeds.put(moodSeed);
        }
        payload.put("seeds", seeds);
        payload.put("includeTracksInResponse", true);

        JSONObject root;
        try {
            root = apiPostJson("/rotor/session/new", payload.toString());
        } catch (Throwable t) {
            if (moodSeed != null && !moodSeed.isEmpty()) {
                // Fallback to base user:onyourwave if Yandex changed a mood seed name
                JSONObject fallback = new JSONObject();
                JSONArray fbSeeds = new JSONArray();
                fbSeeds.put(effectiveSeed);
                fallback.put("seeds", fbSeeds);
                fallback.put("includeTracksInResponse", true);
                root = apiPostJson("/rotor/session/new", fallback.toString());
            } else {
                throw t;
            }
        }
        return parseWaveBatch(root, effectiveSeed);
    }

    public WaveBatch fetchNextWaveTracks(String sessionId, List<String> recentTrackIds, String fallbackSeed) throws Exception {
        if (sessionId != null && !sessionId.isEmpty()) {
            try {
                JSONObject payload = new JSONObject();
                JSONArray q = new JSONArray();
                if (recentTrackIds != null) {
                    int start = Math.max(0, recentTrackIds.size() - 20);
                    for (int i = start; i < recentTrackIds.size(); i++) q.put(recentTrackIds.get(i));
                }
                payload.put("queue", q);
                JSONObject root = apiPostJson("/rotor/session/" + sessionId + "/tracks", payload.toString());
                WaveBatch b = parseWaveBatch(root, fallbackSeed);
                if (!b.tracks.isEmpty()) return b;
            } catch (Throwable t) {
                DiagLog.w("WAVE", "session/tracks fallback to new: " + t.getMessage());
            }
        }
        return startMyWave(fallbackSeed, null);
    }

    public void sendWaveFeedback(String sessionId, String batchId, String type, String trackId, int totalPlayedSec) {
        if (sessionId == null || sessionId.isEmpty()) return;
        try {
            JSONObject ev = new JSONObject();
            ev.put("type", type);
            ev.put("timestamp", new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
                    .format(new java.util.Date()));
            if (trackId != null && !trackId.isEmpty()) ev.put("trackId", trackId);
            if (totalPlayedSec >= 0) ev.put("totalPlayedSeconds", totalPlayedSec);

            JSONObject payload = new JSONObject();
            payload.put("event", ev);
            if (batchId != null && !batchId.isEmpty()) payload.put("batchId", batchId);
            apiPostJson("/rotor/session/" + sessionId + "/feedback", payload.toString());
        } catch (Throwable t) {
            DiagLog.w("WAVE", "feedback err type=" + type + ": " + t.getMessage());
        }
    }

    private static WaveBatch parseWaveBatch(JSONObject root, String seed) throws Exception {
        JSONObject res = root.getJSONObject("result");
        String sessionId = res.optString("radioSessionId", "");
        String batchId = res.optString("batchId", "");
        JSONArray seq = res.optJSONArray("sequence");
        List<Track> tracks = new ArrayList<>();
        if (seq != null) {
            for (int i = 0; i < seq.length(); i++) {
                JSONObject entry = seq.getJSONObject(i);
                JSONObject tObj = entry.optJSONObject("track");
                if (tObj != null) tracks.add(parseTrack(tObj, "Моя волна"));
            }
        }
        DiagLog.i("API", "rotor batch seed=" + seed + " tracks=" + tracks.size());
        return new WaveBatch(sessionId, batchId, seed, tracks);
    }

    public void likeTrack(String trackId, boolean like) throws Exception {
        String uid = ensureUid();
        String path = like
                ? "/users/" + uid + "/likes/tracks/add-multiple"
                : "/users/" + uid + "/likes/tracks/remove";
        apiPostForm(path, "track-ids=" + trackId);
        DiagLog.i("API", (like ? "liked " : "unliked ") + trackId);
    }

    public void dislikeTrack(String trackId) throws Exception {
        String uid = ensureUid();
        apiPostForm("/users/" + uid + "/dislikes/tracks/add-multiple", "track-ids=" + trackId);
        DiagLog.i("API", "disliked " + trackId);
    }

    public String resolveDirectMp3Url(String trackId, int targetKbps) throws Exception {
        JSONObject root = apiGet("/tracks/" + trackId + "/download-info");
        JSONArray list = root.getJSONArray("result");
        String bestUrl = null;
        int bestBitrate = -1;
        int targetMax = targetKbps > 0 ? targetKbps : 192;

        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.getJSONObject(i);
            String codec = item.optString("codec", "");
            int br = item.optInt("bitrateInKbps", 0);
            String dlUrl = item.optString("downloadInfoUrl", "");
            if (dlUrl.isEmpty()) continue;
            if (!"mp3".equalsIgnoreCase(codec) && bestUrl != null) continue;
            boolean better = (bestUrl == null)
                    || ("mp3".equalsIgnoreCase(codec) && br <= targetMax && br > bestBitrate)
                    || ("mp3".equalsIgnoreCase(codec) && bestBitrate > targetMax && br < bestBitrate);
            if (better) {
                bestUrl = dlUrl;
                bestBitrate = br;
            }
        }
        if (bestUrl == null) throw new Exception("Нет доступных потоков для трека " + trackId);

        String xml = httpGetRaw(bestUrl, false);
        String host = xmlTag(xml, "host");
        String path = xmlTag(xml, "path");
        String ts = xmlTag(xml, "ts");
        String s = xmlTag(xml, "s");
        if (host == null || path == null || ts == null || s == null) {
            throw new Exception("Некорректный XML download-info");
        }
        String pathNoSlash = path.startsWith("/") ? path.substring(1) : path;
        String sign = md5Hex(SIGN_SALT + pathNoSlash + s);
        String direct = "https://" + host + "/get-mp3/" + sign + "/" + ts + path;
        DiagLog.i("API", "resolveDirectMp3Url track=" + trackId + " br=" + bestBitrate + "kbps");
        return direct;
    }

    public interface DownloadControl {
        boolean isAborted();
        void onProgress(int percent);
        default boolean shouldYield() { return false; }
    }

    public void downloadTrackToFile(Track track, File destFile, int targetKbps) throws Exception {
        downloadTrackToFile(track, destFile, targetKbps, null);
    }

    public boolean downloadTrackToFile(Track track, File destFile, int targetKbps, DownloadControl ctrl) throws Exception {
        if (ctrl != null && ctrl.isAborted()) return false;
        String directUrl = resolveDirectMp3Url(track.id, targetKbps);
        if (ctrl != null && ctrl.isAborted()) return false;

        File tmp = new File(destFile.getParentFile(), destFile.getName() + "." + System.nanoTime() + ".tmp");
        HttpURLConnection c = (HttpURLConnection) new URL(directUrl).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(20_000);
        c.setRequestProperty("User-Agent", YM_CLIENT);
        int code = c.getResponseCode();
        if (code < 200 || code >= 300) {
            c.disconnect();
            throw new Exception("Download HTTP " + code);
        }
        long total = c.getContentLengthLong();
        long read = 0L;
        int lastPct = -1;
        try (InputStream is = c.getInputStream(); FileOutputStream fos = new FileOutputStream(tmp)) {
            byte[] buf = new byte[32768];
            int r;
            while ((r = is.read(buf)) != -1) {
                if (ctrl != null && ctrl.isAborted()) {
                    try { c.disconnect(); } catch (Throwable ignored) {}
                    tmp.delete();
                    return false;
                }
                fos.write(buf, 0, r);
                read += r;
                if (ctrl != null && ctrl.shouldYield()) {
                    // Gently yield Wi-Fi bandwidth while user is actively waiting for a track to start playing
                    try { Thread.sleep(120L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }
                if (ctrl != null && total > 0) {
                    int pct = (int) Math.min(100L, (read * 100L) / total);
                    if (pct >= lastPct + 12 || pct == 100) {
                        lastPct = pct;
                        ctrl.onProgress(pct);
                    }
                }
            }
        } catch (Throwable t) {
            tmp.delete();
            throw t;
        } finally {
            c.disconnect();
        }
        if (ctrl != null && ctrl.isAborted()) {
            tmp.delete();
            return false;
        }
        if (!tmp.renameTo(destFile)) {
            tmp.delete();
            throw new Exception("Rename failed for " + destFile.getName());
        }
        DiagLog.i("DL", "downloaded track=" + track.id + " bytes=" + destFile.length());
        return true;
    }

    private List<Track> fetchTracksByIds(List<String> ids, String playlistTitle) throws Exception {
        List<Track> out = new ArrayList<>();
        if (ids.isEmpty()) return out;
        // Batch in chunks of 100 so full playlists/likes (up to 500 tracks) load reliably
        for (int start = 0; start < ids.size(); start += 100) {
            int end = Math.min(ids.size(), start + 100);
            StringBuilder sb = new StringBuilder("track-ids=");
            for (int i = start; i < end; i++) {
                if (i > start) sb.append(',');
                sb.append(ids.get(i));
            }
            JSONObject root = apiPostForm("/tracks", sb.toString());
            JSONArray arr = root.optJSONArray("result");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    out.add(parseTrack(arr.getJSONObject(i), playlistTitle));
                }
            }
        }
        return out;
    }

    private static Track parseTrack(JSONObject o, String playlistTitle) {
        String id = String.valueOf(o.opt("id"));
        String title = o.optString("title", "Без названия");
        long dur = o.optLong("durationMs", 0L);
        StringBuilder artist = new StringBuilder();
        JSONArray artists = o.optJSONArray("artists");
        if (artists != null) {
            for (int i = 0; i < artists.length(); i++) {
                JSONObject aObj = artists.optJSONObject(i);
                String n = aObj != null ? aObj.optString("name", "") : "";
                if (!n.isEmpty()) {
                    if (artist.length() > 0) artist.append(", ");
                    artist.append(n);
                }
            }
        }
        return new Track(id, title, artist.toString(), dur, Track.SOURCE_YANDEX, null, playlistTitle);
    }

    private String ensureUid() throws Exception {
        String uid = auth.getUid();
        if (uid == null || uid.isEmpty()) {
            uid = fetchAccountStatus().uid;
        }
        return uid;
    }

    private JSONObject apiGet(String path) throws Exception {
        String body = httpGetRaw(BASE + path, true);
        return new JSONObject(body);
    }

    private String httpGetRaw(String fullUrl, boolean withAuth) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(fullUrl).openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(10_000);
        c.setReadTimeout(15_000);
        c.setRequestProperty("X-Yandex-Music-Client", YM_CLIENT);
        c.setRequestProperty("Accept", "application/json");
        if (withAuth) {
            // Capitalized "OAuth" is required for >128kbps quality
            c.setRequestProperty("Authorization", "OAuth " + auth.getMusicToken());
        }
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String body = readAll(is);
        c.disconnect();
        if (code < 200 || code >= 300) {
            throw new Exception("API GET " + code + " (" + fullUrl + ")");
        }
        return body;
    }

    private JSONObject apiPostJson(String path, String json) throws Exception {
        return apiPost(path, "application/json", json);
    }

    private JSONObject apiPostForm(String path, String form) throws Exception {
        return apiPost(path, "application/x-www-form-urlencoded", form);
    }

    private JSONObject apiPost(String path, String contentType, String payload) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(BASE + path).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(10_000);
        c.setReadTimeout(15_000);
        c.setDoOutput(true);
        c.setRequestProperty("Authorization", "OAuth " + auth.getMusicToken());
        c.setRequestProperty("X-Yandex-Music-Client", YM_CLIENT);
        c.setRequestProperty("Content-Type", contentType);
        try (OutputStream os = c.getOutputStream()) {
            os.write(payload.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String body = readAll(is);
        c.disconnect();
        if (code < 200 || code >= 300) {
            throw new Exception("API POST " + code + " (" + path + ")");
        }
        return new JSONObject(body);
    }

    private static String xmlTag(String xml, String tag) {
        Matcher m = Pattern.compile("<" + tag + ">([^<]+)</" + tag + ">").matcher(xml);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String md5Hex(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte b : d) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString();
    }

    private static String readAll(InputStream is) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int r;
        while ((r = is.read(buf)) != -1) baos.write(buf, 0, r);
        is.close();
        return baos.toString("UTF-8");
    }
}
