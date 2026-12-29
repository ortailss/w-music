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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

/**
 * OpenSubsonic / Subsonic / Navidrome / Airsonic / Gonic client (API v1.16.1).
 * Uses salted MD5 token auth (never sends plaintext password in query strings).
 * Zero DRM, 100% open standard, works worldwide without GMS.
 */
public final class SubsonicApi {
    private static final String PREFS = "wmusic_subsonic";
    private static final String KEY_URL = "server_url";
    private static final String KEY_USER = "username";
    private static final String KEY_PASS = "password";
    private static final long MAX_TRACK_BYTES = 100L * 1024 * 1024;

    private final SharedPreferences sp;

    public SubsonicApi(Context ctx) {
        this.sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public boolean isConfigured() {
        return !getServerUrl().isEmpty() && !getUsername().isEmpty() && !getPassword().isEmpty();
    }

    public String getServerUrl() { return sp.getString(KEY_URL, ""); }
    public String getUsername() { return sp.getString(KEY_USER, ""); }
    private String getPassword() { return sp.getString(KEY_PASS, ""); }

    public void saveConfig(String serverUrl, String user, String pass) {
        String clean = serverUrl == null ? "" : serverUrl.trim();
        while (clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
        sp.edit()
                .putString(KEY_URL, clean)
                .putString(KEY_USER, user == null ? "" : user.trim())
                .putString(KEY_PASS, pass == null ? "" : pass)
                .apply();
    }

    public void clearConfig() {
        sp.edit().clear().apply();
    }

    public String pingAndSave(String serverUrl, String user, String pass) throws Exception {
        String clean = serverUrl == null ? "" : serverUrl.trim();
        while (clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
        if (clean.isEmpty()) throw new IllegalArgumentException("Empty server URL");
        if (!clean.contains("://")) {
            clean = "https://" + clean;
        }
        URL parsed = new URL(clean);
        String proto = parsed.getProtocol();
        if (!"http".equalsIgnoreCase(proto) && !"https".equalsIgnoreCase(proto)) {
            throw new SecurityException("Only http:// or https:// servers allowed");
        }
        if (parsed.getHost() == null || parsed.getHost().isEmpty()) {
            throw new IllegalArgumentException("Invalid server host");
        }
        if (parsed.getUserInfo() != null) {
            throw new SecurityException("Do not embed credentials in server URL");
        }
        JSONObject res = callWithCreds(clean, user == null ? "" : user.trim(), pass == null ? "" : pass, "ping", "");
        String ver = res.optString("serverVersion", res.optString("version", "OK"));
        saveConfig(clean, user, pass);
        DiagLog.i("SUBSONIC", "ping OK host=" + parsed.getHost() + " ver=" + ver);
        return ver;
    }

    public List<Track.Playlist> fetchPlaylists() throws Exception {
        List<Track.Playlist> out = new ArrayList<>();
        out.add(new Track.Playlist("__starred__", "★ Starred / Избранное", -1, true));
        JSONObject res = call("getPlaylists", "");
        JSONObject plsObj = res.optJSONObject("playlists");
        JSONArray arr = plsObj != null ? plsObj.optJSONArray("playlist") : null;
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject p = arr.getJSONObject(i);
                out.add(new Track.Playlist(
                        p.optString("id", ""),
                        p.optString("name", "Playlist"),
                        p.optInt("songCount", 0),
                        false));
            }
        }
        return out;
    }

    public List<Track> fetchPlaylistTracks(String kind, String title) throws Exception {
        List<Track> out = new ArrayList<>();
        if ("__starred__".equals(kind)) {
            JSONObject res = call("getStarred2", "");
            JSONObject st = res.optJSONObject("starred2");
            JSONArray songs = st != null ? st.optJSONArray("song") : null;
            parseSongs(songs, title, out);
            return out;
        }
        JSONObject res = call("getPlaylist", "&id=" + enc(kind));
        JSONObject pl = res.optJSONObject("playlist");
        JSONArray entries = pl != null ? pl.optJSONArray("entry") : null;
        parseSongs(entries, title, out);
        return out;
    }

    public List<Track> fetchRandomSongs(int count) throws Exception {
        List<Track> out = new ArrayList<>();
        JSONObject res = call("getRandomSongs", "&size=" + Math.max(10, Math.min(100, count)));
        JSONObject rs = res.optJSONObject("randomSongs");
        JSONArray songs = rs != null ? rs.optJSONArray("song") : null;
        parseSongs(songs, "Navidrome Mix", out);
        return out;
    }

    public void starTrack(String songId, boolean star) throws Exception {
        call(star ? "star" : "unstar", "&id=" + enc(songId));
    }

    public boolean downloadTrackToFile(Track track, File destFile, int targetKbps,
                                       YandexMusicApi.DownloadControl ctrl) throws Exception {
        if (ctrl != null && ctrl.isAborted()) return false;
        String extra = "&id=" + enc(track.id) + "&format=mp3&maxBitRate=" + (targetKbps > 0 ? targetKbps : 192);
        String urlStr = buildAuthUrl(getServerUrl(), getUsername(), getPassword(), "stream", extra);

        File tmp = new File(destFile.getParentFile(), destFile.getName() + "." + System.nanoTime() + ".tmp");
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(25_000);
        int code = c.getResponseCode();
        if (code < 200 || code >= 300) {
            c.disconnect();
            throw new Exception("Subsonic HTTP " + code);
        }
        long total = c.getContentLengthLong();
        if (total > MAX_TRACK_BYTES) {
            c.disconnect();
            throw new Exception("Track exceeds 100 MB limit");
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
                    throw new Exception("Track exceeds 100 MB limit");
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

    private static void parseSongs(JSONArray arr, String plTitle, List<Track> out) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject s = arr.optJSONObject(i);
            if (s == null) continue;
            String id = s.optString("id", "");
            if (id.isEmpty()) continue;
            out.add(new Track(
                    id,
                    s.optString("title", "Untitled"),
                    s.optString("artist", ""),
                    s.optLong("duration", 0L) * 1000L,
                    Track.SOURCE_SUBSONIC,
                    null,
                    plTitle));
        }
    }

    private JSONObject call(String endpoint, String extraParams) throws Exception {
        return callWithCreds(getServerUrl(), getUsername(), getPassword(), endpoint, extraParams);
    }

    private JSONObject callWithCreds(String baseUrl, String user, String pass,
                                     String endpoint, String extraParams) throws Exception {
        String urlStr = buildAuthUrl(baseUrl, user, pass, endpoint, extraParams);
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(15_000);
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String body = readAll(is);
        c.disconnect();
        if (code < 200 || code >= 300) throw new Exception("Subsonic HTTP " + code);
        JSONObject root = new JSONObject(body).getJSONObject("subsonic-response");
        if (!"ok".equals(root.optString("status"))) {
            JSONObject err = root.optJSONObject("error");
            throw new Exception(err != null ? err.optString("message", "Auth failed") : "Subsonic error");
        }
        return root;
    }

    public static String computeSubsonicToken(String password, String salt) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] d = md.digest((password + salt).getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(32);
        for (byte b : d) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    private static String buildAuthUrl(String baseUrl, String user, String pass,
                                       String endpoint, String extraParams) throws Exception {
        String salt = randomHex(8);
        String token = computeSubsonicToken(pass, salt);
        return baseUrl + "/rest/" + endpoint + ".view"
                + "?u=" + enc(user)
                + "&t=" + token
                + "&s=" + salt
                + "&v=1.16.1&c=W-Music&f=json"
                + (extraParams == null ? "" : extraParams);
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte v : b) sb.append(String.format("%02x", v & 0xFF));
        return sb.toString();
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s == null ? "" : s, "UTF-8");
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
