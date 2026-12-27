package ru.wmusic.watch;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight SoundCloud public API v2 client (no GMS, no DRM on progressive MP3 streams).
 * Dynamically discovers public client_id from soundcloud.com JS assets and resolves user profiles/playlists/likes.
 */
public final class SoundCloudApi {
    private static final String PREFS = "wmusic_soundcloud";
    private static final String KEY_PROFILE_URL = "profile_url";
    private static final String KEY_USER_ID = "user_id";
    private static final String KEY_USERNAME = "username";
    private static final String KEY_CLIENT_ID = "client_id";

    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0.0.0 Safari/537.36";
    private static final long MAX_TRACK_BYTES = 80L * 1024 * 1024;
    private static final int MAX_HTTP_TEXT_BYTES = 4 * 1024 * 1024;
    private static final Pattern JS_ASSET_RE = Pattern.compile("src=\"(https://a-v2\\.sndcdn\\.com/assets/[^\"]+\\.js)\"");
    private static final Pattern CLIENT_ID_RE = Pattern.compile("client_id\\s*[:=]\\s*\"([A-Za-z0-9]{24,40})\"");

    private final SharedPreferences sp;

    public SoundCloudApi(Context ctx) {
        this.sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public boolean isConfigured() {
        return !getUserId().isEmpty();
    }

    public String getUserId() { return sp.getString(KEY_USER_ID, ""); }
    public String getUsername() { return sp.getString(KEY_USERNAME, ""); }
    public String getProfileUrl() { return sp.getString(KEY_PROFILE_URL, ""); }

    public void clearConfig() {
        sp.edit().clear().apply();
    }

    public String connectProfile(String rawInput) throws Exception {
        String url = rawInput == null ? "" : rawInput.trim();
        if (url.isEmpty()) throw new IllegalArgumentException("Empty SoundCloud profile");
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            if (url.startsWith("soundcloud.com")) url = "https://" + url;
            else url = "https://soundcloud.com/" + url.replaceFirst("^@", "");
        }
        String cid = ensureClientId(false);
        JSONObject resolved = apiGet("https://api-v2.soundcloud.com/resolve?url=" + enc(url) + "&client_id=" + enc(cid));
        String kind = resolved.optString("kind", "");
        String uid;
        String uname;
        if ("user".equals(kind)) {
            uid = String.valueOf(resolved.getLong("id"));
            uname = resolved.optString("username", url);
        } else if (resolved.has("user")) {
            JSONObject u = resolved.getJSONObject("user");
            uid = String.valueOf(u.getLong("id"));
            uname = u.optString("username", url);
        } else {
            throw new Exception("Unsupported SoundCloud link (" + kind + ")");
        }
        sp.edit()
                .putString(KEY_PROFILE_URL, url)
                .putString(KEY_USER_ID, uid)
                .putString(KEY_USERNAME, uname)
                .apply();
        DiagLog.i("SC", "connected user=" + uname + " id=" + uid);
        return uname;
    }

    public List<Track.Playlist> fetchPlaylists() throws Exception {
        List<Track.Playlist> out = new ArrayList<>();
        out.add(new Track.Playlist("__sc_likes__", L10n.t("sc_likes"), -1, true));
        out.add(new Track.Playlist("__sc_tracks__", L10n.t("sc_tracks"), -1, false));
        String cid = ensureClientId(false);
        JSONObject res = apiGet("https://api-v2.soundcloud.com/users/" + getUserId() + "/playlists?limit=30&client_id=" + enc(cid));
        JSONArray col = res.optJSONArray("collection");
        if (col != null) {
            for (int i = 0; i < col.length(); i++) {
                JSONObject p = col.optJSONObject(i);
                if (p == null) continue;
                out.add(new Track.Playlist(
                        String.valueOf(p.optLong("id", 0)),
                        p.optString("title", "Playlist"),
                        p.optInt("track_count", 0),
                        false));
            }
        }
        return out;
    }

    public List<Track> fetchPlaylistTracks(String kind, String title) throws Exception {
        String cid = ensureClientId(false);
        List<Track> out = new ArrayList<>();
        if ("__sc_likes__".equals(kind)) {
            JSONObject res = apiGet("https://api-v2.soundcloud.com/users/" + getUserId() + "/likes?limit=50&client_id=" + enc(cid));
            JSONArray col = res.optJSONArray("collection");
            if (col != null) {
                for (int i = 0; i < col.length(); i++) {
                    JSONObject item = col.optJSONObject(i);
                    JSONObject tr = item != null ? item.optJSONObject("track") : null;
                    if (tr != null) addTrackIfPlayable(tr, title, out);
                }
            }
            return out;
        }
        if ("__sc_tracks__".equals(kind)) {
            JSONObject res = apiGet("https://api-v2.soundcloud.com/users/" + getUserId() + "/tracks?limit=50&client_id=" + enc(cid));
            JSONArray col = res.optJSONArray("collection");
            if (col != null) {
                for (int i = 0; i < col.length(); i++) {
                    addTrackIfPlayable(col.optJSONObject(i), title, out);
                }
            }
            return out;
        }
        JSONObject pl = apiGet("https://api-v2.soundcloud.com/playlists/" + kind + "?client_id=" + enc(cid));
        JSONArray tracks = pl.optJSONArray("tracks");
        if (tracks != null) {
            List<String> stubIds = new ArrayList<>();
            for (int i = 0; i < tracks.length(); i++) {
                JSONObject tr = tracks.optJSONObject(i);
                if (tr == null) continue;
                if (tr.has("media")) addTrackIfPlayable(tr, title, out);
                else if (tr.has("id")) stubIds.add(String.valueOf(tr.optLong("id")));
            }
            if (!stubIds.isEmpty()) {
                int end = Math.min(40, stubIds.size());
                StringBuilder ids = new StringBuilder();
                for (int i = 0; i < end; i++) {
                    if (i > 0) ids.append(',');
                    ids.append(stubIds.get(i));
                }
                JSONArray hydrated = new JSONArray(httpGet("https://api-v2.soundcloud.com/tracks?ids=" + ids + "&client_id=" + enc(cid)));
                for (int i = 0; i < hydrated.length(); i++) {
                    addTrackIfPlayable(hydrated.optJSONObject(i), title, out);
                }
            }
        }
        return out;
    }

    public boolean downloadTrackToFile(Track track, File destFile, YandexMusicApi.DownloadControl ctrl) throws Exception {
        if (ctrl != null && ctrl.isAborted()) return false;
        String cid = ensureClientId(false);
        String transcodingUrl = track.extraRef;
        if (transcodingUrl == null || transcodingUrl.isEmpty()) {
            JSONObject tr = apiGet("https://api-v2.soundcloud.com/tracks/" + track.id + "?client_id=" + enc(cid));
            transcodingUrl = findProgressiveUrl(tr);
        }
        if (transcodingUrl == null || transcodingUrl.isEmpty()) {
            throw new Exception("No progressive MP3 stream for track " + track.id);
        }
        URL tUrl = new URL(transcodingUrl);
        if (!"https".equalsIgnoreCase(tUrl.getProtocol())
                || !isTrustedSoundCloudHost(tUrl.getHost())) {
            throw new SecurityException("Untrusted SoundCloud transcoding URL");
        }
        String sep = transcodingUrl.contains("?") ? "&" : "?";
        JSONObject streamMeta = apiGet(transcodingUrl + sep + "client_id=" + enc(cid));
        String directUrl = streamMeta.optString("url", "");
        if (directUrl.isEmpty()) throw new Exception("Empty SoundCloud stream URL");
        URL dUrl = new URL(directUrl);
        if (!"https".equalsIgnoreCase(dUrl.getProtocol())) {
            throw new SecurityException("Non-HTTPS SoundCloud stream blocked");
        }

        File tmp = new File(destFile.getParentFile(), destFile.getName() + "." + System.nanoTime() + ".tmp");
        HttpURLConnection c = (HttpURLConnection) dUrl.openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(25_000);
        c.setRequestProperty("User-Agent", UA);
        int code = c.getResponseCode();
        if (code < 200 || code >= 300) {
            c.disconnect();
            throw new Exception("SC Download HTTP " + code);
        }
        long total = c.getContentLengthLong();
        if (total > MAX_TRACK_BYTES) {
            c.disconnect();
            throw new Exception("Track exceeds 80 MB limit");
        }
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
                read += r;
                if (read > MAX_TRACK_BYTES) {
                    try { c.disconnect(); } catch (Throwable ignored) {}
                    throw new Exception("Track exceeds 80 MB limit");
                }
                fos.write(buf, 0, r);
                if (ctrl != null && ctrl.shouldYield()) {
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
            throw new Exception("Rename failed");
        }
        return true;
    }

    private static void addTrackIfPlayable(JSONObject tr, String plTitle, List<Track> out) {
        if (tr == null) return;
        String prog = findProgressiveUrl(tr);
        if (prog == null) return;
        JSONObject user = tr.optJSONObject("user");
        out.add(new Track(
                "sc_" + tr.optLong("id", 0),
                tr.optString("title", "Track"),
                user != null ? user.optString("username", "SoundCloud") : "SoundCloud",
                tr.optLong("duration", 0L),
                Track.SOURCE_SOUNDCLOUD,
                null,
                plTitle,
                prog));
    }

    private static String findProgressiveUrl(JSONObject tr) {
        JSONObject media = tr.optJSONObject("media");
        JSONArray trans = media != null ? media.optJSONArray("transcodings") : null;
        if (trans == null) return null;
        for (int i = 0; i < trans.length(); i++) {
            JSONObject t = trans.optJSONObject(i);
            if (t == null) continue;
            JSONObject fmt = t.optJSONObject("format");
            if (fmt != null && "progressive".equals(fmt.optString("protocol"))) {
                return t.optString("url", null);
            }
        }
        return null;
    }

    private synchronized String ensureClientId(boolean forceRefresh) throws Exception {
        if (!forceRefresh) {
            String cached = sp.getString(KEY_CLIENT_ID, "");
            if (!cached.isEmpty()) return cached;
        }
        String html = httpGet("https://soundcloud.com/");
        Matcher m = JS_ASSET_RE.matcher(html);
        List<String> scripts = new ArrayList<>();
        while (m.find()) scripts.add(m.group(1));
        // Scan from the last bundle backwards (client_id lives in one of the last app chunks)
        for (int i = scripts.size() - 1; i >= Math.max(0, scripts.size() - 8); i--) {
            try {
                String js = httpGet(scripts.get(i));
                Matcher cm = CLIENT_ID_RE.matcher(js);
                if (cm.find()) {
                    String cid = cm.group(1);
                    sp.edit().putString(KEY_CLIENT_ID, cid).apply();
                    DiagLog.i("SC", "discovered public client_id len=" + cid.length());
                    return cid;
                }
            } catch (Throwable ignored) {}
        }
        throw new Exception("SoundCloud client_id not found");
    }

    private JSONObject apiGet(String urlStr) throws Exception {
        try {
            return new JSONObject(httpGet(urlStr));
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().contains("401")) {
                String oldCid = sp.getString(KEY_CLIENT_ID, "");
                String newCid = ensureClientId(true);
                if (!oldCid.isEmpty() && urlStr.contains(oldCid)) {
                    return new JSONObject(httpGet(urlStr.replace(oldCid, newCid)));
                }
            }
            throw e;
        }
    }

    private static String httpGet(String urlStr) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(15_000);
        c.setRequestProperty("User-Agent", UA);
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        if (is != null) {
            byte[] buf = new byte[8192];
            int r;
            int totalRead = 0;
            while ((r = is.read(buf)) != -1) {
                totalRead += r;
                if (totalRead > MAX_HTTP_TEXT_BYTES) {
                    is.close();
                    c.disconnect();
                    throw new Exception("SC response too large");
                }
                baos.write(buf, 0, r);
            }
            is.close();
        }
        c.disconnect();
        if (code < 200 || code >= 300) throw new Exception("SC HTTP " + code);
        return baos.toString("UTF-8");
    }

    public static boolean isTrustedSoundCloudHost(String host) {
        if (host == null) return false;
        String h = host.trim().toLowerCase(java.util.Locale.US);
        return "soundcloud.com".equals(h) || h.endsWith(".soundcloud.com");
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s == null ? "" : s, "UTF-8");
    }
}
