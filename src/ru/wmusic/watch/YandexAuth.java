package ru.wmusic.watch;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Yandex authentication supporting two watch-friendly QR flows:
 * 1) Primary: Yandex Passport Magic QR (opens Yandex Go / Yandex Music / any Yandex app on phone -> 1-tap Confirm!)
 * 2) Fallback: Yandex OAuth Device Flow (ya.ru/device?user_code=...)
 */
public final class YandexAuth {
    private static final String PREFS = "wmusic_auth";
    private static final String KEY_MUSIC_TOKEN = "music_token";
    private static final String KEY_X_TOKEN = "x_token";
    private static final String KEY_UID = "uid";
    private static final String KEY_LOGIN = "login";
    private static final String KEY_HAS_PLUS = "has_plus";

    // Public Yandex Music & Passport mobile client credentials (from open-source yandex-music-api / YandexStation)
    private static final String MUSIC_CLIENT_ID = "23cabbbdc6cd418abb4b39c32c41195d";
    private static final String MUSIC_CLIENT_SECRET = "53bc75238f0c4d08a118e51fe9203300";
    private static final String XTOKEN_CLIENT_ID = "c0ebe342af7d48fbbbfcf2d2eedb8f9e";
    private static final String XTOKEN_CLIENT_SECRET = "ad0a908f0aa341a182a37ecd75bc319e";

    private static final String BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";

    private static final Pattern CSRF_RE1 = Pattern.compile("__CSRF__\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern CSRF_RE2 = Pattern.compile("([a-f0-9]{40}:\\d{10,})");

    private final SharedPreferences sp;

    public YandexAuth(Context ctx) {
        this.sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public boolean isLoggedIn() {
        String t = getMusicToken();
        return t != null && !t.isEmpty();
    }

    public String getMusicToken() {
        return sp.getString(KEY_MUSIC_TOKEN, "");
    }

    public String getUid() {
        return sp.getString(KEY_UID, "");
    }

    public String getLogin() {
        return sp.getString(KEY_LOGIN, "");
    }

    public boolean hasPlus() {
        return sp.getBoolean(KEY_HAS_PLUS, false);
    }

    public void saveSession(String musicToken, String xToken, String uid, String login, boolean hasPlus) {
        sp.edit()
                .putString(KEY_MUSIC_TOKEN, musicToken == null ? "" : musicToken)
                .putString(KEY_X_TOKEN, xToken == null ? "" : xToken)
                .putString(KEY_UID, uid == null ? "" : uid)
                .putString(KEY_LOGIN, login == null ? "" : login)
                .putBoolean(KEY_HAS_PLUS, hasPlus)
                .apply();
    }

    public void updateAccountInfo(String uid, String login, boolean hasPlus) {
        sp.edit()
                .putString(KEY_UID, uid == null ? "" : uid)
                .putString(KEY_LOGIN, login == null ? "" : login)
                .putBoolean(KEY_HAS_PLUS, hasPlus)
                .apply();
    }

    public void logout() {
        sp.edit().clear().apply();
        DiagLog.i("AUTH", "logged out");
    }

    // ==================== 1. YANDEX PASSPORT MAGIC QR ====================

    public static final class PassportQrSession {
        public final String qrUrl;
        final String csrfHeader;
        final String authJsonStr;
        final Map<String, String> cookies;

        PassportQrSession(String qrUrl, String csrfHeader, String authJsonStr, Map<String, String> cookies) {
            this.qrUrl = qrUrl;
            this.csrfHeader = csrfHeader;
            this.authJsonStr = authJsonStr;
            this.cookies = cookies;
        }
    }

    public PassportQrSession startPassportQr() throws Exception {
        DiagLog.i("AUTH", "startPassportQr: fetching pwl-yandex");
        Map<String, String> cookies = new LinkedHashMap<>();

        HttpResp r0 = httpRequest("GET", "https://passport.yandex.ru/pwl-yandex",
                null, null, null, cookies);
        if (r0.code < 200 || r0.code >= 300) {
            throw new Exception("pwl-yandex HTTP " + r0.code);
        }
        String csrf = extractCsrf(r0.body);
        if (csrf == null) {
            throw new Exception("Не найден CSRF на passport.yandex.ru");
        }
        DiagLog.i("AUTH", "startPassportQr: csrf ok, cookies=" + cookies.size());

        Map<String, String> hdrs = new LinkedHashMap<>();
        hdrs.put("X-CSRF-Token", csrf);

        // Step 2: password/submit -> creates track_id & inner csrf_token
        HttpResp r1 = httpRequest("POST",
                "https://passport.yandex.ru/pwl-yandex/api/passport/auth/password/submit",
                "application/json",
                "{\"retpath\":\"https://passport.yandex.ru/\"}",
                hdrs, cookies);
        if (r1.code < 200 || r1.code >= 300) {
            throw new Exception("password/submit HTTP " + r1.code);
        }
        JSONObject j1 = new JSONObject(r1.body);
        String trackId = j1.optString("track_id", "");
        if (trackId.isEmpty()) {
            throw new Exception("submit: нет track_id");
        }

        // Step 3: magic/code -> creates QR link (passport.yandex.ru/am/push/qrsecure?...)
        String form = "location_id=0&magic_track_id=" + enc(trackId) + "&track_id=";
        HttpResp r2 = httpRequest("POST",
                "https://passport.yandex.ru/pwl-yandex/api/passport/auth/magic/code",
                "application/x-www-form-urlencoded",
                form, hdrs, cookies);
        if (r2.code < 200 || r2.code >= 300) {
            throw new Exception("magic/code HTTP " + r2.code);
        }
        JSONObject j2 = new JSONObject(r2.body);
        String link = j2.optString("link", "");
        if (link.isEmpty()) {
            throw new Exception("magic/code: нет ссылки QR");
        }
        DiagLog.i("AUTH", "startPassportQr: QR ready len=" + link.length()
                + " prefix=" + link.substring(0, Math.min(48, link.length())));
        return new PassportQrSession(link, csrf, r1.body, cookies);
    }

    /**
     * Polls Magic QR status once.
     * Returns null if still waiting; returns musicToken when user confirmed login on phone.
     */
    public String pollPassportQr(PassportQrSession session) throws Exception {
        Map<String, String> hdrs = new LinkedHashMap<>();
        hdrs.put("X-CSRF-Token", session.csrfHeader);

        HttpResp r = httpRequest("POST",
                "https://passport.yandex.ru/pwl-yandex/api/passport/auth/magic/code/status",
                "application/json",
                session.authJsonStr,
                hdrs, session.cookies);
        if (r.code < 200 || r.code >= 300) {
            throw new Exception("magic/status HTTP " + r.code);
        }
        JSONObject j = new JSONObject(r.body);
        String state = j.optString("state", "");
        if (!"otp_auth_finished".equals(state)) {
            if ("expired".equals(state) || "error".equals(state)) {
                throw new Exception("QR устарел (" + state + ")");
            }
            return null;
        }
        String finishedTrackId = j.optString("trackId", "");
        DiagLog.i("AUTH", "pollPassportQr: otp_auth_finished! getting session");

        // Step 5: get_session -> sets Session_id / sessionid2 cookies
        HttpResp rs = httpRequest("POST",
                "https://passport.yandex.ru/pwl-yandex/api/passport/sessions/get_session",
                "application/x-www-form-urlencoded",
                "track_id=" + enc(finishedTrackId),
                hdrs, session.cookies);
        if (rs.code < 200 || rs.code >= 300) {
            throw new Exception("get_session HTTP " + rs.code);
        }
        DiagLog.i("AUTH", "pollPassportQr: session cookies=" + session.cookies.size()
                + " hasSessionId=" + session.cookies.containsKey("Session_id"));

        // Step 6: cookies -> x-token
        String cookieHeader = buildCookieHeader(session.cookies);
        Map<String, String> xHdrs = new LinkedHashMap<>();
        xHdrs.put("Ya-Client-Host", "passport.yandex.ru");
        xHdrs.put("Ya-Client-Cookie", cookieHeader);
        String xForm = "client_id=" + enc(XTOKEN_CLIENT_ID) + "&client_secret=" + enc(XTOKEN_CLIENT_SECRET);
        HttpResp rx = httpRequest("POST",
                "https://mobileproxy.passport.yandex.net/1/bundle/oauth/token_by_sessionid",
                "application/x-www-form-urlencoded",
                xForm, xHdrs, null);
        JSONObject jx = new JSONObject(rx.body);
        String xToken = jx.optString("access_token", "");
        if (xToken.isEmpty()) {
            DiagLog.w("AUTH", "token_by_sessionid failed code=" + rx.code + " keys=" + jx.names());
            throw new Exception("Не удалось получить x-token (" + jx.optString("status", "HTTP " + rx.code) + ")");
        }
        DiagLog.i("AUTH", "pollPassportQr: x_token ok len=" + xToken.length());

        // Step 7: x-token -> Yandex Music OAuth token
        String mForm = "client_id=" + enc(MUSIC_CLIENT_ID)
                + "&client_secret=" + enc(MUSIC_CLIENT_SECRET)
                + "&grant_type=x-token"
                + "&access_token=" + enc(xToken);
        HttpResp rm = httpRequest("POST",
                "https://oauth.mobile.yandex.net/1/token",
                "application/x-www-form-urlencoded",
                mForm, null, null);
        JSONObject jm = new JSONObject(rm.body);
        String musicToken = jm.optString("access_token", "");
        if (musicToken.isEmpty()) {
            DiagLog.w("AUTH", "oauth/token exchange failed code=" + rm.code + " err=" + jm.optString("error"));
            throw new Exception("Обмен на токен Музыки не удался: " + jm.optString("error", "HTTP " + rm.code));
        }
        DiagLog.i("AUTH", "pollPassportQr: music_token ok len=" + musicToken.length());
        saveSession(musicToken, xToken, "", "", false);
        return musicToken;
    }

    // ==================== 2. FALLBACK: OAUTH DEVICE CODE ====================

    public static final class DeviceCodeSession {
        public final String deviceCode;
        public final String userCode;
        public final String qrUrl;
        public final int intervalSec;

        DeviceCodeSession(String deviceCode, String userCode, String qrUrl, int intervalSec) {
            this.deviceCode = deviceCode;
            this.userCode = userCode;
            this.qrUrl = qrUrl;
            this.intervalSec = intervalSec;
        }
    }

    public DeviceCodeSession startDeviceCode() throws Exception {
        String devId = "wmusic-" + UUID.randomUUID().toString().substring(0, 12);
        String form = "client_id=" + enc(MUSIC_CLIENT_ID)
                + "&device_id=" + enc(devId)
                + "&device_name=" + enc("W-music Watch");
        HttpResp r = httpRequest("POST", "https://oauth.yandex.ru/device/code",
                "application/x-www-form-urlencoded", form, null, null);
        if (r.code < 200 || r.code >= 300) {
            throw new Exception("device/code HTTP " + r.code);
        }
        JSONObject j = new JSONObject(r.body);
        String dc = j.getString("device_code");
        String uc = j.getString("user_code");
        String verUrl = j.optString("verification_url", "https://ya.ru/device");
        int interval = Math.max(3, j.optInt("interval", 5));
        String qrUrl = verUrl + "?user_code=" + uc;
        DiagLog.i("AUTH", "startDeviceCode: userCode=" + uc + " interval=" + interval);
        return new DeviceCodeSession(dc, uc, qrUrl, interval);
    }

    public String pollDeviceCode(DeviceCodeSession session) throws Exception {
        String form = "grant_type=device_code"
                + "&code=" + enc(session.deviceCode)
                + "&client_id=" + enc(MUSIC_CLIENT_ID)
                + "&client_secret=" + enc(MUSIC_CLIENT_SECRET);
        HttpResp r = httpRequest("POST", "https://oauth.yandex.ru/token",
                "application/x-www-form-urlencoded", form, null, null);
        JSONObject j = new JSONObject(r.body);
        String token = j.optString("access_token", "");
        if (!token.isEmpty()) {
            DiagLog.i("AUTH", "pollDeviceCode: music_token ok len=" + token.length());
            saveSession(token, "", "", "", false);
            return token;
        }
        String err = j.optString("error", "");
        if ("authorization_pending".equals(err) || "slow_down".equals(err)) {
            return null;
        }
        throw new Exception("Device auth: " + err);
    }

    // ==================== HTTP HELPERS ====================

    private static String extractCsrf(String html) {
        Matcher m1 = CSRF_RE1.matcher(html);
        if (m1.find()) return m1.group(1);
        Matcher m2 = CSRF_RE2.matcher(html);
        if (m2.find()) return m2.group(1);
        return null;
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8");
    }

    private static String buildCookieHeader(Map<String, String> cookies) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : cookies.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    private static final class HttpResp {
        final int code;
        final String body;
        HttpResp(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private static HttpResp httpRequest(String method, String urlStr, String contentType,
                                        String body, Map<String, String> extraHeaders,
                                        Map<String, String> cookies) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(10_000);
        c.setReadTimeout(12_000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", BROWSER_UA);
        c.setRequestProperty("Accept-Language", "ru-RU,ru;q=0.9");
        if (cookies != null && !cookies.isEmpty()) {
            c.setRequestProperty("Cookie", buildCookieHeader(cookies));
        }
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                c.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        if (body != null) {
            if (contentType != null) c.setRequestProperty("Content-Type", contentType);
            c.setDoOutput(true);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = c.getOutputStream()) {
                os.write(bytes);
            }
        }
        int code = c.getResponseCode();
        if (cookies != null) {
            Map<String, List<String>> hdrFields = c.getHeaderFields();
            if (hdrFields != null) {
                for (Map.Entry<String, List<String>> e : hdrFields.entrySet()) {
                    if (e.getKey() != null && e.getKey().equalsIgnoreCase("Set-Cookie") && e.getValue() != null) {
                        for (String sc : e.getValue()) {
                            int semi = sc.indexOf(';');
                            String pair = semi > 0 ? sc.substring(0, semi) : sc;
                            int eq = pair.indexOf('=');
                            if (eq > 0) {
                                String k = pair.substring(0, eq).trim();
                                String v = pair.substring(eq + 1).trim();
                                if (!v.isEmpty()) cookies.put(k, v);
                            }
                        }
                    }
                }
            }
        }
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String respBody = readAll(is);
        c.disconnect();
        return new HttpResp(code, respBody);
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
