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
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Official Jellyfin REST API client (zero DRM, zero GMS, open self-hosted standard).
 * Supports both Quick Connect (6-digit code, passwordless) and username/password login.
 * Never persists plaintext passwords — stores only the issued Jellyfin AccessToken.
 * Sends credentials via Authorization header (never leaks tokens in URL query strings).
 */
public final class JellyfinApi {
    private static final String PREFS = "wmusic_jellyfin";
    private static final String KEY_URL = "server_url";
    private static final String KEY_TOKEN = "access_token";
    private static final String KEY_USER_ID = "user_id";
    private static final String KEY_USERNAME = "username";
    private static final String KEY_DEVICE_ID = "device_id";

    private static final long MAX_TRACK_BYTES = 100L * 1024 * 1024;
    private static final int MAX_HTTP_TEXT_BYTES = 4 * 1024 * 1024;
    private static final Pattern SAFE_ID_RE = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    public static final class QuickConnectSession {
        public final String serverUrl;
        public final String code;
        public final String secret;

        public QuickConnectSession(String serverUrl, String code, String secret) {
            this.serverUrl = serverUrl;
            this.code = code;
            this.secret = secret;
        }
    }

    private final SharedPreferences sp;

    public JellyfinApi(Context ctx) {
        this.sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public boolean isConfigured() {
        return !getServerUrl().isEmpty() && !getAccessToken().isEmpty() && !getUserId().isEmpty();
    }

    public String getServerUrl() { return sp.getString(KEY_URL, ""); }
    public String getUsername() { return sp.getString(KEY_USERNAME, ""); }
    public String getUserId() { return sp.getString(KEY_USER_ID, ""); }
    private String getAccessToken() { return sp.getString(KEY_TOKEN, ""); }

    public synchronized String getDeviceId() {
        String id = sp.getString(KEY_DEVICE_ID, "");
        if (id.isEmpty()) {
            byte[] b = new byte[16];
            new SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder(32);
            for (byte v : b) sb.append(String.format(Locale.US, "%02x", v & 0xFF));
            id = "wmusic-" + sb;
            sp.edit().putString(KEY_DEVICE_ID, id).apply();
        }
        return id;
    }

    public void clearConfig() {
        String devId = getDeviceId();
        sp.edit().clear().putString(KEY_DEVICE_ID, devId).apply();
    }

    public static String normalizeAndValidateServerUrl(String serverUrl) throws Exception {
        String clean = serverUrl == null ? "" : serverUrl.trim();
        while (clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
        if (clean.isEmpty()) throw new IllegalArgumentException("Empty Jellyfin server URL");
        if (clean.indexOf('\r') >= 0 || clean.indexOf('\n') >= 0) {
            throw new SecurityException("Invalid characters in URL");
        }
        if (!clean.contains("://")) {
            clean = "https://" + clean;
        }
        URL parsed = new URL(clean);
        String proto = parsed.getProtocol();
        if (!"http".equalsIgnoreCase(proto) && !"https".equalsIgnoreCase(proto)) {
            throw new SecurityException("Only http:// or https:// Jellyfin servers allowed");
        }
        if (parsed.getHost() == null || parsed.getHost().isEmpty()) {
            throw new IllegalArgumentException("Invalid Jellyfin host");
        }
        if (parsed.getUserInfo() != null) {
            throw new SecurityException("Do not embed credentials in server URL");
        }
        return clean;
    }

    public static boolean isSafeItemId(String id) {
        return id != null && SAFE_ID_RE.matcher(id).matches();
    }

    /**
     * Authenticates with username + password, saves ONLY AccessToken + UserId (never saves password).
     */
    public String loginByName(String serverUrl, String username, String password) throws Exception {
        String clean = normalizeAndValidateServerUrl(serverUrl);
        String user = username == null ? "" : username.trim();
        if (user.isEmpty()) throw new IllegalArgumentException("Username required");
        JSONObject payload = new JSONObject();
        payload.put("Username", user);
        payload.put("Pw", password == null ? "" : password);

        JSONObject res = httpJson("POST", clean + "/Users/AuthenticateByName", payload.toString(), null);
        return saveAuthResponse(clean, res, user);
    }

    /**
     * Starts a passwordless Jellyfin Quick Connect session (returns 6-digit code + secret).
     */
    public QuickConnectSession startQuickConnect(String serverUrl) throws Exception {
        String clean = normalizeAndValidateServerUrl(serverUrl);
        JSONObject res = httpJson("POST", clean + "/QuickConnect/Initiate", "", null);
        String code = res.optString("Code", "");
        String secret = res.optString("Secret", "");
        if (code.isEmpty() || secret.isEmpty()) {
            throw new Exception("Quick Connect is disabled on this Jellyfin server");
        }
        return new QuickConnectSession(clean, code, secret);
    }

    /**
     * Polls a Quick Connect session. Returns username when approved and saved, or null if still waiting.
     */
    public String pollQuickConnect(String serverUrl, String secret) throws Exception {
        String clean = normalizeAndValidateServerUrl(serverUrl);
        if (secret == null || secret.trim().isEmpty()) throw new IllegalArgumentException("Empty secret");
        JSONObject check = httpJson("GET",
                clean + "/QuickConnect/Connect?secret=" + enc(secret.trim()), null, null);
        if (!check.optBoolean("Authenticated", false)) {
            return null;
        }
        JSONObject payload = new JSONObject();
        payload.put("Secret", secret.trim());
        JSONObject authRes = httpJson("POST", clean + "/Users/AuthenticateWithQuickConnect", payload.toString(), null);
        return saveAuthResponse(clean, authRes, "Jellyfin");
    }

    private String saveAuthResponse(String cleanUrl, JSONObject res, String fallbackUser) throws Exception {
        String token = res.optString("AccessToken", "");
        JSONObject u = res.optJSONObject("User");
        String uid = u != null ? u.optString("Id", "") : "";
        String uname = u != null ? u.optString("Name", fallbackUser) : fallbackUser;
        if (token.isEmpty() || uid.isEmpty()) {
            throw new Exception("Jellyfin auth response missing token/userId");
        }
        sp.edit()
                .putString(KEY_URL, cleanUrl)
                .putString(KEY_TOKEN, token)
                .putString(KEY_USER_ID, uid)
                .putString(KEY_USERNAME, uname)
                .apply();
        DiagLog.i("JELLYFIN", "authenticated user=" + uname);
        return uname;
    }

    public List<Track.Playlist> fetchPlaylists() throws Exception {
        List<Track.Playlist> out = new ArrayList<>();
        out.add(new Track.Playlist("__jf_favorites__", L10n.t("jf_favorites"), -1, true));
        out.add(new Track.Playlist("__jf_recent__", L10n.t("jf_recent"), -1, false));
        String url = getServerUrl() + "/Users/" + enc(getUserId())
                + "/Items?IncludeItemTypes=Playlist&Recursive=true&SortBy=SortName&SortOrder=Ascending&Fields=ChildCount";
        JSONObject res = httpJson("GET", url, null, getAccessToken());
        JSONArray items = res.optJSONArray("Items");
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject p = items.optJSONObject(i);
                if (p == null) continue;
                String id = p.optString("Id", "");
                if (!isSafeItemId(id)) continue;
                int cnt = p.optInt("ChildCount", -1);
                out.add(new Track.Playlist(id, p.optString("Name", "Playlist"), cnt, false));
            }
        }
        return out;
    }

    public List<Track> fetchPlaylistTracks(String kind, String title) throws Exception {
        String url;
        if ("__jf_favorites__".equals(kind)) {
            url = getServerUrl() + "/Users/" + enc(getUserId())
                    + "/Items?IncludeItemTypes=Audio&Recursive=true&Filters=IsFavorite&Limit=250&SortBy=SortName&SortOrder=Ascending";
        } else if ("__jf_recent__".equals(kind)) {
            url = getServerUrl() + "/Users/" + enc(getUserId())
                    + "/Items?IncludeItemTypes=Audio&Recursive=true&Limit=100&SortBy=DateCreated&SortOrder=Descending";
        } else {
            if (!isSafeItemId(kind)) throw new SecurityException("Invalid Jellyfin playlist ID");
            url = getServerUrl() + "/Playlists/" + enc(kind) + "/Items?UserId=" + enc(getUserId()) + "&Limit=300";
        }
        JSONObject res = httpJson("GET", url, null, getAccessToken());
        List<Track> out = new ArrayList<>();
        parseAudioItems(res.optJSONArray("Items"), title, out);
        return out;
    }

    public List<Track> fetchRandomMix(int count) throws Exception {
        int lim = Math.max(10, Math.min(80, count));
        String url = getServerUrl() + "/Users/" + enc(getUserId())
                + "/Items?IncludeItemTypes=Audio&Recursive=true&SortBy=Random&Limit=" + lim;
        JSONObject res = httpJson("GET", url, null, getAccessToken());
        List<Track> out = new ArrayList<>();
        parseAudioItems(res.optJSONArray("Items"), "Jellyfin Mix", out);
        return out;
    }

    public void setFavorite(String itemId, boolean favorite) throws Exception {
        String rawId = stripPrefix(itemId);
        if (!isSafeItemId(rawId)) throw new SecurityException("Invalid Jellyfin item ID");
        String url = getServerUrl() + "/Users/" + enc(getUserId()) + "/FavoriteItems/" + enc(rawId);
        httpJson(favorite ? "POST" : "DELETE", url, favorite ? "" : null, getAccessToken());
    }

    public boolean downloadTrackToFile(Track track, File destFile, int targetKbps,
                                       YandexMusicApi.DownloadControl ctrl) throws Exception {
        if (ctrl != null && ctrl.isAborted()) return false;
        String rawId = stripPrefix(track.id);
        if (!isSafeItemId(rawId)) throw new SecurityException("Invalid Jellyfin track ID");
        int bps = (targetKbps > 0 ? targetKbps : 192) * 1000;
        String urlStr = getServerUrl() + "/Audio/" + enc(rawId) + "/universal"
                + "?UserId=" + enc(getUserId())
                + "&DeviceId=" + enc(getDeviceId())
                + "&MaxStreamingBitrate=" + bps
                + "&Container=mp3,m4a,aac"
                + "&AudioCodec=mp3"
                + "&TranscodingContainer=mp3"
                + "&TranscodingProtocol=http";

        File tmp = new File(destFile.getParentFile(), destFile.getName() + "." + System.nanoTime() + ".tmp");
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(25_000);
        c.setRequestProperty("Authorization", buildAuthHeader(getAccessToken()));
        int code = c.getResponseCode();
        if (code < 200 || code >= 300) {
            c.disconnect();
            throw new Exception("Jellyfin HTTP " + code);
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

    private static String stripPrefix(String id) {
        if (id == null) return "";
        return id.startsWith("jf_") ? id.substring(3) : id;
    }

    private static void parseAudioItems(JSONArray arr, String plTitle, List<Track> out) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item == null) continue;
            String id = item.optString("Id", "");
            if (!isSafeItemId(id)) continue;
            String title = item.optString("Name", "Untitled");
            String artist = "";
            JSONArray artists = item.optJSONArray("Artists");
            if (artists != null && artists.length() > 0) {
                StringBuilder sb = new StringBuilder();
                for (int j = 0; j < Math.min(3, artists.length()); j++) {
                    if (j > 0) sb.append(", ");
                    sb.append(artists.optString(j, ""));
                }
                artist = sb.toString();
            }
            if (artist.isEmpty()) artist = item.optString("AlbumArtist", "Jellyfin");
            long durMs = item.optLong("RunTimeTicks", 0L) / 10_000L;
            out.add(new Track("jf_" + id, title, artist, durMs, Track.SOURCE_JELLYFIN, null, plTitle));
        }
    }

    private String buildAuthHeader(String token) {
        StringBuilder sb = new StringBuilder();
        sb.append("MediaBrowser Client=\"W-Music\", Device=\"Smartwatch\", DeviceId=\"")
                .append(getDeviceId())
                .append("\", Version=\"2.1.0\"");
        if (token != null && !token.isEmpty()) {
            sb.append(", Token=\"").append(token.replace("\"", "").replace("\r", "").replace("\n", "")).append("\"");
        }
        return sb.toString();
    }

    private JSONObject httpJson(String method, String urlStr, String jsonBody, String token) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(10_000);
        c.setReadTimeout(15_000);
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("Authorization", buildAuthHeader(token));
        if (jsonBody != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] b = jsonBody.getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(b.length);
            try (OutputStream os = c.getOutputStream()) {
                os.write(b);
            }
        }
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
                    throw new Exception("Jellyfin response too large");
                }
                baos.write(buf, 0, r);
            }
            is.close();
        }
        c.disconnect();
        String resp = baos.toString("UTF-8");
        if (code < 200 || code >= 300) {
            throw new Exception("Jellyfin HTTP " + code);
        }
        return resp.trim().isEmpty() ? new JSONObject() : new JSONObject(resp);
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s == null ? "" : s, "UTF-8");
    }
}
