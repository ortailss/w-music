package ru.wmusic.watch;

import android.content.Context;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Hardened embedded Wi-Fi music transfer HTTP server for uploading local MP3/M4A/WAV/OGG/FLAC
 * from ANY device (iPhone Safari, Android Chrome, Windows/macOS/Linux browser) — zero companion app needed!
 *
 * Security:
 * - Random 8-char one-time session token required on every endpoint (constant-time compare)
 * - Private LAN client IP check only
 * - 50 MB max file size, audio extension allowlist, strict path traversal protection
 * - Bounded 2-thread pool + 20s socket timeouts
 */
public final class LocalUploadServer {
    public interface Listener {
        void onFilesChanged(String lastAction);
    }

    private final Context ctx;
    private final TrackStore store;
    private final SubsonicApi subsonic;
    private final SoundCloudApi soundCloud;
    private final JellyfinApi jellyfin;
    private final YouTubeMusicApi ytMusic;
    private final Listener listener;
    private ServerSocket serverSocket;
    private ExecutorService workers;
    private Thread acceptThread;
    private volatile boolean running = false;
    private volatile long lastActivityMs = 0L;
    private String sessionToken = "";
    private String accessUrl = "";
    private String boundIp = "";
    private int port = 8090;
    private static final long IDLE_TIMEOUT_MS = 10L * 60_000L; // Auto-stop after 10 min idle

    public LocalUploadServer(Context ctx, TrackStore store, SubsonicApi subsonic, SoundCloudApi soundCloud,
                             JellyfinApi jellyfin, YouTubeMusicApi ytMusic, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.store = store;
        this.subsonic = subsonic;
        this.soundCloud = soundCloud;
        this.jellyfin = jellyfin;
        this.ytMusic = ytMusic;
        this.listener = listener;
    }

    public synchronized String start(String section) throws IOException {
        if (running) return accessUrl;
        String ip = findWifiIpv4(ctx);
        if (ip == null) {
            throw new IOException("Подключите часы к Wi-Fi");
        }
        boundIp = ip;
        sessionToken = randomToken(16);
        try {
            serverSocket = new ServerSocket(8090);
        } catch (IOException e) {
            serverSocket = new ServerSocket(0);
        }
        port = serverSocket.getLocalPort();
        String tabParam = (section != null && !section.isEmpty()) ? ("&tab=" + section) : "";
        accessUrl = "http://" + ip + ":" + port + "/?t=" + sessionToken + tabParam;
        running = true;
        lastActivityMs = System.currentTimeMillis();
        serverSocket.setSoTimeout(30_000); // Wake every 30s to check 10-min idle auto-stop
        workers = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(8));
        acceptThread = new Thread(this::acceptLoop, "WMusicUploadAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        DiagLog.i("UPLOAD_SRV", "started port=" + port + " ip=" + ip + " tab=" + section);
        return accessUrl;
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Throwable ignored) {}
            serverSocket = null;
        }
        if (workers != null) {
            workers.shutdownNow();
            workers = null;
        }
        DiagLog.i("UPLOAD_SRV", "stopped");
    }

    public String getAccessUrl() {
        return accessUrl;
    }

    public String getShortDisplayUrl() {
        return (boundIp != null && !boundIp.isEmpty() ? boundIp : "?") + ":" + port;
    }

    private void acceptLoop() {
        while (running) {
            try {
                if (System.currentTimeMillis() - lastActivityMs > IDLE_TIMEOUT_MS) {
                    DiagLog.i("UPLOAD_SRV", "idle 10m -> auto-stopping");
                    stop();
                    break;
                }
                final Socket s;
                try {
                    s = serverSocket.accept();
                } catch (java.net.SocketTimeoutException ste) {
                    continue;
                }
                if (!running) {
                    s.close();
                    break;
                }
                lastActivityMs = System.currentTimeMillis();
                InetAddress remote = s.getInetAddress();
                if (remote == null || !isAllowedLocalClient(remote)) {
                    DiagLog.w("UPLOAD_SRV", "rejected client=" + (remote != null ? remote.getHostAddress() : "null"));
                    s.close();
                    continue;
                }
                ExecutorService pool = workers;
                if (pool != null) {
                    try {
                        pool.execute(() -> handleClient(s));
                    } catch (RejectedExecutionException ree) {
                        s.close();
                    }
                } else {
                    s.close();
                }
            } catch (IOException e) {
                if (running) DiagLog.w("UPLOAD_SRV", "accept err: " + e.getMessage());
                break;
            }
        }
    }

    private void handleClient(Socket s) {
        try {
            s.setSoTimeout(25_000);
            BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 32768);
            OutputStream out = s.getOutputStream();

            String reqLine = readLine(in);
            if (reqLine == null || reqLine.isEmpty()) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.US);
            String fullPath = parts[1];

            Map<String, String> headers = new LinkedHashMap<>();
            String line;
            int headerCount = 0;
            while ((line = readLine(in)) != null && !line.isEmpty() && headerCount++ < 64) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.US),
                            line.substring(colon + 1).trim());
                }
            }

            String path = fullPath;
            Map<String, String> query = new LinkedHashMap<>();
            int qIdx = fullPath.indexOf('?');
            if (qIdx >= 0) {
                path = fullPath.substring(0, qIdx);
                parseQuery(fullPath.substring(qIdx + 1), query);
            }

            // Defense against DNS rebinding: Host header required for HTTP/1.1 and must match watch IP:port
            String httpVer = parts.length >= 3 ? parts[2].toUpperCase(Locale.US) : "";
            String hostHdr = headers.get("host");
            if ((hostHdr == null && "HTTP/1.1".equals(httpVer))
                    || (hostHdr != null && !isAllowedHostHeader(hostHdr))) {
                sendText(out, 403, "Forbidden", "text/plain; charset=utf-8", "Forbidden Host");
                return;
            }
            // Defense against cross-origin POST/CSRF
            if ("POST".equals(method)) {
                String origin = headers.get("origin");
                if (origin != null && !isAllowedOrigin(origin)) {
                    sendText(out, 403, "Forbidden", "text/plain; charset=utf-8", "Forbidden Origin");
                    return;
                }
            }

            String tok = headers.get("x-upload-token");
            if (tok == null) tok = query.get("t");
            if (!constantTimeEquals(sessionToken, tok)) {
                sendText(out, 403, "Forbidden", "text/plain; charset=utf-8", "Неверный токен. Отсканируйте QR с экрана часов.");
                return;
            }

            if ("GET".equals(method) && "/".equals(path)) {
                String activeTab = query.get("tab");
                sendText(out, 200, "OK", "text/html; charset=utf-8", buildWebUiHtml(sessionToken, activeTab));
            } else if ("GET".equals(method) && "/api/list".equals(path)) {
                JSONArray arr = new JSONArray();
                for (TrackStore.LocalFileEntry e : store.getLocalFileEntries()) {
                    JSONObject o = new JSONObject();
                    o.put("name", e.name);
                    o.put("playlist", e.playlist);
                    o.put("bytes", e.file.length());
                    arr.put(o);
                }
                JSONArray pls = new JSONArray();
                for (String p : store.getLocalPlaylists()) pls.put(p);
                JSONObject res = new JSONObject();
                res.put("files", arr);
                res.put("playlists", pls);
                res.put("freeMb", store.getFreeSpaceBytes() / (1024 * 1024));
                sendText(out, 200, "OK", "application/json; charset=utf-8", res.toString());
            } else if ("POST".equals(method) && "/api/upload".equals(path)) {
                long len = parseLong(headers.get("content-length"), -1);
                if (len <= 0 || len > TrackStore.MAX_LOCAL_UPLOAD_BYTES) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", "Размер файла должен быть от 1 КБ до 50 МБ");
                    return;
                }
                String rawName = query.get("name");
                if (rawName == null || rawName.isEmpty()) rawName = "track.mp3";
                String rawPl = query.get("playlist");
                try {
                    File saved = store.saveLocalUploadedFile(rawPl, rawName, new BoundedInputStream(in, len), len);
                    String label = (rawPl != null && !rawPl.trim().isEmpty())
                            ? (TrackStore.sanitizeFolderName(rawPl) + "/" + saved.getName())
                            : saved.getName();
                    if (listener != null) listener.onFilesChanged("Загружен: " + label);
                    sendText(out, 200, "OK", "application/json; charset=utf-8", "{\"ok\":true}");
                } catch (Throwable t) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", String.valueOf(t.getMessage()));
                }
            } else if ("POST".equals(method) && "/api/delete".equals(path)) {
                String rawName = query.get("name");
                String rawPl = query.get("playlist");
                boolean ok = (rawPl != null && !rawPl.isEmpty())
                        ? store.deleteLocalFile(rawPl, rawName)
                        : store.deleteLocalFileByName(rawName);
                if (ok && listener != null) listener.onFilesChanged("Удалён: " + rawName);
                sendText(out, ok ? 200 : 404, ok ? "OK" : "Not Found", "application/json; charset=utf-8",
                        "{\"ok\":" + ok + "}");
            } else if ("POST".equals(method) && "/api/delete_playlist".equals(path)) {
                String rawPl = query.get("playlist");
                int n = store.deleteLocalPlaylist(rawPl);
                if (n > 0 && listener != null) listener.onFilesChanged("Удалена папка: " + rawPl + " (" + n + ")");
                sendText(out, n > 0 ? 200 : 404, n > 0 ? "OK" : "Not Found", "application/json; charset=utf-8",
                        "{\"ok\":" + (n > 0) + ",\"deleted\":" + n + "}");
            } else if ("POST".equals(method) && "/api/subsonic".equals(path)) {
                long len = parseLong(headers.get("content-length"), -1);
                if (len <= 0 || len > 8192) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid payload");
                    return;
                }
                String body = readBodyString(new BoundedInputStream(in, len));
                try {
                    JSONObject j = new JSONObject(body);
                    String ver = subsonic.pingAndSave(j.optString("url"), j.optString("user"), j.optString("pass"));
                    if (listener != null) listener.onFilesChanged("Navidrome OK (" + ver + ")");
                    JSONObject okJson = new JSONObject();
                    okJson.put("ok", true);
                    okJson.put("version", ver);
                    sendText(out, 200, "OK", "application/json; charset=utf-8", okJson.toString());
                } catch (Throwable t) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", String.valueOf(t.getMessage()));
                }
            } else if ("POST".equals(method) && "/api/soundcloud".equals(path)) {
                long len = parseLong(headers.get("content-length"), -1);
                if (len <= 0 || len > 4096) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid payload");
                    return;
                }
                String body = readBodyString(new BoundedInputStream(in, len));
                try {
                    JSONObject j = new JSONObject(body);
                    String uname = soundCloud.connectProfile(j.optString("profile"));
                    if (listener != null) listener.onFilesChanged("SoundCloud: " + uname);
                    JSONObject okJson = new JSONObject();
                    okJson.put("ok", true);
                    okJson.put("user", uname);
                    sendText(out, 200, "OK", "application/json; charset=utf-8", okJson.toString());
                } catch (Throwable t) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", String.valueOf(t.getMessage()));
                }
            } else if ("POST".equals(method) && "/api/jellyfin".equals(path)) {
                long len = parseLong(headers.get("content-length"), -1);
                if (len <= 0 || len > 8192) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid payload");
                    return;
                }
                String body = readBodyString(new BoundedInputStream(in, len));
                try {
                    JSONObject j = new JSONObject(body);
                    String uname = jellyfin.loginByName(j.optString("url"), j.optString("user"), j.optString("pass"));
                    if (listener != null) listener.onFilesChanged("Jellyfin: " + uname);
                    JSONObject okJson = new JSONObject();
                    okJson.put("ok", true);
                    okJson.put("user", uname);
                    sendText(out, 200, "OK", "application/json; charset=utf-8", okJson.toString());
                } catch (Throwable t) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", String.valueOf(t.getMessage()));
                }
            } else if ("POST".equals(method) && "/api/jellyfin_qc_start".equals(path)) {
                long len = parseLong(headers.get("content-length"), -1);
                if (len <= 0 || len > 4096) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid payload");
                    return;
                }
                String body = readBodyString(new BoundedInputStream(in, len));
                try {
                    JSONObject j = new JSONObject(body);
                    JellyfinApi.QuickConnectSession qc = jellyfin.startQuickConnect(j.optString("url"));
                    JSONObject okJson = new JSONObject();
                    okJson.put("ok", true);
                    okJson.put("code", qc.code);
                    okJson.put("secret", qc.secret);
                    okJson.put("url", qc.serverUrl);
                    sendText(out, 200, "OK", "application/json; charset=utf-8", okJson.toString());
                } catch (Throwable t) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", String.valueOf(t.getMessage()));
                }
            } else if ("POST".equals(method) && "/api/jellyfin_qc_poll".equals(path)) {
                long len = parseLong(headers.get("content-length"), -1);
                if (len <= 0 || len > 4096) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid payload");
                    return;
                }
                String body = readBodyString(new BoundedInputStream(in, len));
                try {
                    JSONObject j = new JSONObject(body);
                    String uname = jellyfin.pollQuickConnect(j.optString("url"), j.optString("secret"));
                    JSONObject okJson = new JSONObject();
                    okJson.put("ok", true);
                    okJson.put("done", uname != null);
                    if (uname != null) {
                        okJson.put("user", uname);
                        if (listener != null) listener.onFilesChanged("Jellyfin: " + uname);
                    }
                    sendText(out, 200, "OK", "application/json; charset=utf-8", okJson.toString());
                } catch (Throwable t) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", String.valueOf(t.getMessage()));
                }
            } else if ("POST".equals(method) && "/api/ytmusic".equals(path)) {
                long len = parseLong(headers.get("content-length"), -1);
                if (len <= 0 || len > 4096) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid payload");
                    return;
                }
                String body = readBodyString(new BoundedInputStream(in, len));
                try {
                    JSONObject j = new JSONObject(body);
                    String title = ytMusic.addPlaylistOrQuery(j.optString("input"));
                    if (listener != null) listener.onFilesChanged("YouTube Music: " + title);
                    JSONObject okJson = new JSONObject();
                    okJson.put("ok", true);
                    okJson.put("title", title);
                    sendText(out, 200, "OK", "application/json; charset=utf-8", okJson.toString());
                } catch (Throwable t) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", String.valueOf(t.getMessage()));
                }
            } else if ("POST".equals(method) && "/api/ytmusic_cookie".equals(path)) {
                long len = parseLong(headers.get("content-length"), -1);
                if (len <= 0 || len > 16384) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid payload");
                    return;
                }
                String body = readBodyString(new BoundedInputStream(in, len));
                try {
                    JSONObject j = new JSONObject(body);
                    String account = ytMusic.connectCookie(j.optString("cookie"));
                    if (listener != null) listener.onFilesChanged("YT Music: " + account);
                    JSONObject okJson = new JSONObject();
                    okJson.put("ok", true);
                    okJson.put("user", account);
                    sendText(out, 200, "OK", "application/json; charset=utf-8", okJson.toString());
                } catch (Throwable t) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", String.valueOf(t.getMessage()));
                }
            } else {
                sendText(out, 404, "Not Found", "text/plain; charset=utf-8", "Not Found");
            }
        } catch (Throwable ignored) {
        } finally {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private static void sendText(OutputStream out, int code, String reason, String ctype, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + ctype + "\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "X-Content-Type-Options: nosniff\r\n"
                + "X-Frame-Options: DENY\r\n"
                + "Content-Security-Policy: default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; frame-ancestors 'none'\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        int count = 0;
        while ((b = in.read()) != -1 && count++ < 4096) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        if (b == -1 && baos.size() == 0) return null;
        return baos.toString("UTF-8");
    }

    private static void parseQuery(String qs, Map<String, String> out) {
        for (String pair : qs.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                try {
                    String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                    out.put(k, v);
                } catch (Throwable ignored) {}
            }
        }
    }

    private static long parseLong(String s, long def) {
        try { return s != null ? Long.parseLong(s.trim()) : def; } catch (Throwable t) { return def; }
    }

    private boolean isAllowedHostHeader(String hostHdr) {
        String h = hostHdr.trim().toLowerCase(Locale.US);
        String ipPort = (boundIp + ":" + port).toLowerCase(Locale.US);
        return h.equals(ipPort)
                || h.equals(boundIp.toLowerCase(Locale.US))
                || h.equals("127.0.0.1:" + port)
                || h.equals("localhost:" + port);
    }

    private boolean isAllowedOrigin(String origin) {
        String o = origin.trim().toLowerCase(Locale.US);
        return o.equals(("http://" + boundIp + ":" + port).toLowerCase(Locale.US))
                || o.equals("http://127.0.0.1:" + port)
                || o.equals("http://localhost:" + port);
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String randomToken(int len) {
        String chars = "abcdefghjkmnpqrstuvwxyz23456789";
        SecureRandom sr = new SecureRandom();
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) sb.append(chars.charAt(sr.nextInt(chars.length())));
        return sb.toString();
    }

    private static boolean isAllowedLocalClient(InetAddress addr) {
        if (addr.isSiteLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()) return true;
        byte[] b = addr.getAddress();
        if (b == null) return false;
        // Handle IPv4 and IPv6-mapped IPv4 (::ffff:192.168.x.x)
        int offset = (b.length == 16 && b[10] == (byte) 0xFF && b[11] == (byte) 0xFF) ? 12 : 0;
        if (b.length - offset == 4) {
            int b0 = b[offset] & 0xFF;
            int b1 = b[offset + 1] & 0xFF;
            if (b0 == 10 || b0 == 127) return true;
            if (b0 == 192 && b1 == 168) return true;
            if (b0 == 172 && b1 >= 16 && b1 <= 31) return true;
            if (b0 == 100 && (b1 & 0xC0) == 64) return true; // CGNAT / Tailscale
        }
        return false;
    }

    /**
     * Resolves the watch's REAL Wi-Fi IPv4 (wlan0), avoiding Huawei's internal BT-PAN / bridge interfaces (192.168.167.x).
     */
    public static String findWifiIpv4(Context ctx) {
        // 1) Primary: Android WifiManager connection IP (always wlan0!)
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo wi = wm.getConnectionInfo();
                if (wi != null) {
                    int ipInt = wi.getIpAddress();
                    if (ipInt != 0) {
                        String ip = (ipInt & 0xFF) + "." + ((ipInt >>> 8) & 0xFF) + "."
                                + ((ipInt >>> 16) & 0xFF) + "." + ((ipInt >>> 24) & 0xFF);
                        if (!ip.startsWith("0.") && !ip.startsWith("127.")) {
                            return ip;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        // 2) Fallback: scan NetworkInterfaces, strictly preferring wlan* / wifi* over bt-pan/rndis/rmnet
        String fallbackIp = null;
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            while (nics != null && nics.hasMoreElements()) {
                NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback()) continue;
                String name = nic.getName() == null ? "" : nic.getName().toLowerCase(Locale.US);
                Enumeration<InetAddress> addrs = nic.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        if (name.startsWith("wlan") || name.startsWith("wifi") || name.startsWith("eth")) {
                            return a.getHostAddress();
                        }
                        if (fallbackIp == null && !name.contains("bt") && !name.contains("rndis") && !name.contains("rmnet")) {
                            fallbackIp = a.getHostAddress();
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return fallbackIp;
    }

    private static final class BoundedInputStream extends InputStream {
        private final InputStream delegate;
        private long remaining;
        BoundedInputStream(InputStream delegate, long maxBytes) {
            this.delegate = delegate;
            this.remaining = maxBytes;
        }
        @Override public int read() throws IOException {
            if (remaining <= 0) return -1;
            int r = delegate.read();
            if (r >= 0) remaining--;
            return r;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int toRead = (int) Math.min(len, remaining);
            int r = delegate.read(b, off, toRead);
            if (r > 0) remaining -= r;
            return r;
        }
    }

    private static String readBodyString(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
        byte[] buf = new byte[1024];
        int r;
        while ((r = in.read(buf)) != -1) baos.write(buf, 0, r);
        return baos.toString("UTF-8");
    }

    private static String buildWebUiHtml(String token, String activeTab) {
        String tab = (activeTab == null || activeTab.isEmpty()) ? "upload" : activeTab;
        String watchSetting = L10n.getSettingCode();
        String watchEff = L10n.getEffectiveLang();
        boolean showSub = "subsonic".equals(tab);
        boolean showSc = "soundcloud".equals(tab);
        boolean showJf = "jellyfin".equals(tab);
        boolean showYt = "ytmusic".equals(tab);
        boolean showUp = !showSub && !showSc && !showJf && !showYt;
        String upCls = showUp ? "card active" : "card sec";
        String ytCls = showYt ? "card active" : "card sec";
        String jfCls = showJf ? "card active" : "card sec";
        String subCls = showSub ? "card active" : "card sec";
        String scCls = showSc ? "card active" : "card sec";
        int upOrd = showUp ? 0 : 2;
        int ytOrd = showYt ? 0 : 4;
        int jfOrd = showJf ? 0 : 6;
        int subOrd = showSub ? 0 : 8;
        int scOrd = showSc ? 0 : 10;
        return "<!doctype html><html><head><meta charset='utf-8'/>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'/>"
                + "<title>W-Music • Watch Companion</title>"
                + "<style>"
                + "body{margin:0;font-family:-apple-system,BlinkMacSystemFont,Segoe UI,Roboto,sans-serif;background:#070a0f;color:#f0f5fa;padding:18px 16px 40px;max-width:560px;margin:0 auto}"
                + ".top{display:flex;align-items:center;justify-content:space-between;gap:10px;margin-bottom:16px;flex-wrap:wrap}"
                + ".lbar{display:flex;gap:2px;background:#111824;border:1px solid #1f2a3a;border-radius:10px;padding:3px}"
                + ".lbtn{background:transparent;color:#96a8bf;border:none;border-radius:7px;padding:4px 7px;font-size:11px;font-weight:700;cursor:pointer}"
                + ".lbtn.on{background:#102b1f;color:#2ee58c}"
                + ".stack{display:flex;flex-direction:column}"
                + "h1{font-size:20px;margin:0;color:#2ee58c}h2{font-size:16px;margin:0 0 8px}p{color:#96a8bf;margin:0 0 12px;font-size:13px}"
                + ".card{background:#111824;border:1px solid #1f2a3a;border-radius:18px;padding:18px;margin-bottom:0}"
                + ".card.active{border:1.5px solid #2ee58c;box-shadow:0 0 0 1px #2ee58c2a,0 14px 36px rgba(0,0,0,.48)}"
                + ".card.sec{background:#0c111b;border-color:#202c3e;margin-bottom:18px}"
                + ".sep{display:flex;align-items:center;gap:12px;margin:30px 0 24px;color:#7e93ad;font-size:11.5px;font-weight:700;letter-spacing:.06em;text-transform:uppercase}"
                + ".sep:before,.sep:after{content:'';flex:1;height:1px;background:linear-gradient(90deg,transparent,#2a3a50,transparent)}"
                + ".drop{border:2px dashed #2ee58c66;border-radius:14px;padding:22px 12px;text-align:center;background:#0c111a;cursor:pointer}"
                + ".drop.over{background:#102b1f;border-color:#2ee58c}"
                + "input[type=text],input[type=password],input[type=url],textarea{width:100%;box-sizing:border-box;padding:10px 12px;border-radius:10px;border:1px solid #28364a;background:#070a0f;color:#fff;margin-bottom:8px;font-size:14px;font-family:inherit}"
                + ".sub-sep{height:1px;background:#202c3e;margin:14px 0 12px}"
                + ".hint{font-size:12.5px;color:#9eb3cc;margin:0 0 8px;line-height:1.45}"
                + ".guide{background:#090e16;border:1px solid #202d40;border-radius:12px;padding:10px 12px;margin:0 0 10px}"
                + ".guide summary{cursor:pointer;font-size:13px;font-weight:700;color:#ff6b81;user-select:none}"
                + ".guide ol{margin:8px 0 2px;padding-left:18px;font-size:12.5px;color:#c7d5e5;line-height:1.55}"
                + ".guide li{margin:4px 0}"
                + ".guide code{background:#152030;color:#2ee58c;padding:1px 5px;border-radius:5px;font-size:12px}"
                + ".btn{display:inline-block;background:#2ee58c;color:#070a0f;font-weight:700;border:none;border-radius:12px;padding:10px 15px;font-size:13.5px;cursor:pointer}"
                + ".btn.sec{background:#1b2535;color:#f0f5fa;border:1px solid #2b3a50}"
                + ".btn-row{display:flex;gap:8px;justify-content:center;flex-wrap:wrap;margin-top:10px}"
                + ".btn-row-l{display:flex;gap:8px;flex-wrap:wrap;margin-top:4px}"
                + ".chips{display:flex;flex-wrap:wrap;gap:6px;margin:0 0 10px}"
                + ".chip{background:#162030;color:#b8c7da;border:1px solid #27364c;border-radius:999px;padding:4px 10px;font-size:12px;cursor:pointer}"
                + ".chip.on{background:#102b1f;color:#2ee58c;border-color:#2ee58c}"
                + ".grp{margin-top:12px}.grp-hd{display:flex;align-items:center;justify-content:space-between;margin:8px 0 4px;font-size:13px;font-weight:700;color:#2ee58c}"
                + ".st{margin:10px 0 0;font-size:13px;color:#ffcc00;min-height:18px}"
                + ".qc-code{font-size:26px;font-weight:800;letter-spacing:4px;color:#00c2ff;margin:8px 0 2px}"
                + ".bar{height:8px;background:#1f2a3a;border-radius:99px;overflow:hidden;margin:8px 0;display:none}.bar>div{height:100%;background:#2ee58c;width:0%}"
                + ".item{display:flex;align-items:center;justify-content:space-between;background:#0c111a;padding:10px 12px;border-radius:12px;margin:6px 0;gap:10px}"
                + ".name{font-size:13px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.meta{font-size:12px;color:#96a8bf}"
                + ".del{background:#5c1e26;color:#ff9aa2;border:none;border-radius:8px;padding:6px 10px;cursor:pointer;font-size:12px}"
                + "</style></head><body>"
                + "<div class='top'><h1>W-Music • Wi-Fi</h1>"
                + "<div class='lbar'>"
                + "<button type='button' class='lbtn' data-l='ru' onclick='setL(\"ru\")'>RU</button>"
                + "<button type='button' class='lbtn' data-l='en' onclick='setL(\"en\")'>EN</button>"
                + "<button type='button' class='lbtn' data-l='zh' onclick='setL(\"zh\")'>中文</button>"
                + "<button type='button' class='lbtn' data-l='es' onclick='setL(\"es\")'>ES</button>"
                + "<button type='button' class='lbtn' data-l='de' onclick='setL(\"de\")'>DE</button>"
                + "</div></div><div class='stack'>"
                + "<div class='" + upCls + "' style='order:" + upOrd + "'><h2 data-i='up_h'></h2>"
                + "<p data-i='up_p'></p>"
                + "<input type='text' id='plName' data-ph='pl_ph'/>"
                + "<div id='plChips' class='chips'></div>"
                + "<div class='drop' id='drop'><div data-i='drop'></div>"
                + "<input type='file' id='pick' multiple accept='.mp3,.m4a,.aac,.wav,.ogg,.flac,audio/*' style='display:none'/>"
                + "<input type='file' id='pickDir' webkitdirectory directory multiple style='display:none'/>"
                + "<div class='btn-row'>"
                + "<button class='btn' onclick='document.getElementById(\"pick\").click()' data-i='btn_files'></button>"
                + "<button class='btn sec' onclick='document.getElementById(\"pickDir\").click()' data-i='btn_dir'></button>"
                + "</div></div>"
                + "<div id='status' class='st'></div><div class='bar' id='bar'><div id='fill'></div></div>"
                + "<div id='free' class='meta' style='margin-bottom:6px'></div><div id='list'></div></div>"
                + "<div class='sep' style='order:1'><span data-i='other'></span></div>"
                + "<div class='" + ytCls + "' style='order:" + ytOrd + "'><h2 data-i='yt_h'></h2>"
                + "<p data-i='yt_p'></p>"
                + "<input type='text' id='ytIn' data-ph='yt_ph'/>"
                + "<button class='btn' onclick='saveYT()' data-i='yt_btn'></button><div id='ytSt' class='st'></div>"
                + "<div class='sub-sep'></div>"
                + "<h2 style='font-size:14.5px' data-i='yt_ck_h'></h2>"
                + "<p class='hint' data-i='yt_ck_p'></p>"
                + "<details class='guide' open><summary data-i='yt_g_sum'></summary><ol>"
                + "<li data-i='yt_g1'></li><li data-i='yt_g2'></li><li data-i='yt_g3'></li><li data-i='yt_g4'></li><li data-i='yt_g5'></li>"
                + "</ol></details>"
                + "<textarea id='ytCk' rows='3' data-ph='yt_ck_ph'></textarea>"
                + "<button class='btn sec' onclick='saveYTCookie()' data-i='yt_ck_btn'></button><div id='ytCkSt' class='st'></div></div>"
                + "<div class='" + jfCls + "' style='order:" + jfOrd + "'><h2 data-i='jf_h'></h2>"
                + "<p data-i='jf_p'></p>"
                + "<input type='url' id='jfUrl' placeholder='https://jellyfin.example.com'/>"
                + "<input type='text' id='jfUser' data-ph='user_ph'/>"
                + "<input type='password' id='jfPass' data-ph='pass_ph'/>"
                + "<div class='btn-row-l'>"
                + "<button class='btn' onclick='saveJF()' data-i='jf_btn'></button>"
                + "<button class='btn sec' onclick='startJFQC()' data-i='jf_qc'></button>"
                + "</div><div id='jfQcCode' class='qc-code'></div><div id='jfSt' class='st'></div></div>"
                + "<div class='" + subCls + "' style='order:" + subOrd + "'><h2 data-i='sub_h'></h2>"
                + "<p data-i='sub_p'></p>"
                + "<input type='url' id='subUrl' placeholder='https://music.example.com'/>"
                + "<input type='text' id='subUser' data-ph='user_ph'/>"
                + "<input type='password' id='subPass' data-ph='pass_ph'/>"
                + "<button class='btn' onclick='saveSubsonic()' data-i='sub_btn'></button><div id='subSt' class='st'></div></div>"
                + "<div class='" + scCls + "' style='order:" + scOrd + "'><h2 data-i='sc_h'></h2>"
                + "<p data-i='sc_p'></p>"
                + "<input type='text' id='scProf' placeholder='https://soundcloud.com/username'/>"
                + "<button class='btn' onclick='saveSC()' data-i='sc_btn'></button><div id='scSt' class='st'></div></div>"
                + "</div><script>"
                + "const T='" + token + "';const H={'X-Upload-Token':T};"
                + "const W_SET='" + watchSetting + "',W_EFF='" + watchEff + "';"
                + "const AUDIO_RE=/\\.(mp3|m4a|aac|wav|ogg|flac)$/i;"
                + "const I={"
                + "ru:{up_h:'🎵 Загрузка музыки и папок',up_p:'Перетащите папку с музыкой (ПК) или введите название плейлиста и выберите файлы (iPhone / Android / ПК):',pl_ph:'Название плейлиста / папки (необязательно)',drop:'Перетащите аудиофайлы или целые папки сюда',btn_files:'Выбрать файлы',btn_dir:'📁 Выбрать папку',other:'Другие разделы',yt_h:'▶ Добавить в YouTube Music',yt_p:'Вставьте ссылку на публичный плейлист YouTube / YouTube Music или название исполнителя / микса:',yt_ph:'https://music.youtube.com/playlist?list=... или Daft Punk',yt_btn:'Добавить на часы',yt_ck_h:'🔑 Вход в аккаунт YouTube Music (опционально)',yt_ck_p:'Откроет ваши «Понравившиеся», личные/приватные плейлисты и кнопку ❤️ в плеере (работает без пароля Google):',yt_g_sum:'Пошаговая инструкция (30 секунд на компьютере)',yt_g1:'Откройте на компьютере сайт music.youtube.com и войдите в свой аккаунт Google.',yt_g2:'Нажмите клавишу F12 (на Mac: Cmd + Option + I) и сверху выберите вкладку Network (или «Сеть»).',yt_g3:'Нажмите F5 (обновить страницу), а в строке поиска/фильтра сверху напишите слово: browse',yt_g4:'Кликните правой кнопкой по любой строке browse → Copy («Копировать») → Copy as cURL (подойдёт bash, cmd или fetch).',yt_g5:'Вставьте всё скопированное в поле ниже и нажмите «Войти» — часы сами вырежут нужный ключ.',yt_ck_ph:'Вставьте сюда скопированный Copy as cURL (или Cookie)...',yt_ck_btn:'Войти в YouTube Music',jf_h:'🪼 Подключить Jellyfin',jf_p:'Укажите адрес сервера Jellyfin. Можно войти по Quick Connect (без пароля) или по логину:',jf_btn:'Войти по паролю',jf_qc:'Quick Connect (код)',jf_qc_wait:'Подтвердите этот код в приложении Jellyfin...',sub_h:'🌐 Подключить Navidrome / Subsonic',sub_p:'Укажите адрес сервера OpenSubsonic / Navidrome / Airsonic и данные входа:',user_ph:'Логин',pass_ph:'Пароль',sub_btn:'Подключить Navidrome',sc_h:'☁️ Подключить SoundCloud',sc_p:'Вставьте ссылку на профиль SoundCloud или ник (например soundcloud.com/name):',sc_btn:'Подключить SoundCloud',free:'Свободно',files:'Файлов',def:'Своя музыка',del:'Удалить',del_dir:'Удалить папку',no_audio:'Нет подходящих аудиофайлов (MP3, M4A, AAC, WAV, OGG, FLAC)',up_ing:'Загрузка',done:'Готово! Загружено:',err:'Ошибка',chk:'Проверка...',ok:'✓ Подключено! Смотрите на часы.'},"
                + "en:{up_h:'🎵 Upload Music & Folders',up_p:'Drop a whole music folder (PC) or enter a playlist name & pick files (iPhone / Android / PC):',pl_ph:'Playlist / folder name (optional)',drop:'Drop audio files or whole folders here',btn_files:'Choose files',btn_dir:'📁 Choose folder',other:'Other tools',yt_h:'▶ Add to YouTube Music',yt_p:'Paste a public YouTube / YouTube Music playlist URL or an artist / mix query:',yt_ph:'https://music.youtube.com/playlist?list=... or Daft Punk',yt_btn:'Add to Watch',yt_ck_h:'🔑 Sign in to YouTube Music (optional)',yt_ck_p:'Unlocks your Liked Music, private library playlists & ❤️ button on the watch (no Google password needed):',yt_g_sum:'Step-by-step guide (30 seconds on PC)',yt_g1:'Open music.youtube.com in your computer browser (signed in to your Google account).',yt_g2:'Press F12 (Mac: Cmd + Option + I) and switch to the Network tab at the top.',yt_g3:'Press F5 to reload the page, then type browse into the Filter box at the top left.',yt_g4:'Right-click any browse row → Copy → Copy as cURL (bash, cmd, or fetch all work).',yt_g5:'Paste everything into the box below and tap Sign in — W-Music extracts the token automatically.',yt_ck_ph:'Paste Copy as cURL (or Cookie header) here...',yt_ck_btn:'Sign in to YouTube Music',jf_h:'🪼 Connect Jellyfin',jf_p:'Enter your Jellyfin server URL. Sign in passwordless with Quick Connect or username/password:',jf_btn:'Sign in',jf_qc:'Quick Connect (code)',jf_qc_wait:'Approve this code in your Jellyfin app or web dashboard...',sub_h:'🌐 Connect Navidrome / Subsonic',sub_p:'Enter your OpenSubsonic / Navidrome / Airsonic server URL and credentials:',user_ph:'Username',pass_ph:'Password',sub_btn:'Connect Navidrome',sc_h:'☁️ Connect SoundCloud',sc_p:'Paste your SoundCloud profile link or username (e.g. soundcloud.com/name):',sc_btn:'Connect SoundCloud',free:'Free',files:'Files',def:'Default',del:'Delete',del_dir:'Delete folder',no_audio:'No supported audio files (MP3, M4A, AAC, WAV, OGG, FLAC)',up_ing:'Uploading',done:'Done! Uploaded:',err:'Error',chk:'Checking...',ok:'✓ Connected! Check your watch.'},"
                + "zh:{up_h:'🎵 上传音乐与文件夹',up_p:'拖入整个音乐文件夹（电脑），或输入歌单名并选择文件（iPhone / Android / 电脑）：',pl_ph:'歌单 / 文件夹名称（可选）',drop:'将音频文件或整个文件夹拖放到此处',btn_files:'选择文件',btn_dir:'📁 选择文件夹',other:'其他功能',yt_h:'▶ 添加 YouTube Music 歌单',yt_p:'粘贴公开的 YouTube / YouTube Music 歌单链接，或输入歌手 / 电台关键词：',yt_ph:'https://music.youtube.com/playlist?list=... 或 Daft Punk',yt_btn:'添加到手表',yt_ck_h:'🔑 登录 YouTube Music 账号（可选）',yt_ck_p:'解锁「喜欢的音乐」、私人歌单与手表点赞 ❤️（无需输入 Google 密码）：',yt_g_sum:'分步教程（电脑上约 30 秒）',yt_g1:'在电脑浏览器打开 music.youtube.com 并登录 Google 账号。',yt_g2:'按 F12（Mac 按 Cmd + Option + I），点击顶部的 Network（网络）选项卡。',yt_g3:'按 F5 刷新页面，然后在上方筛选框中输入：browse',yt_g4:'右键点击任意一条 browse 请求 → Copy（复制）→ Copy as cURL（bash / cmd / fetch 均可）。',yt_g5:'将复制的内容粘贴到下方输入框并点击登录，手表会自动提取凭证。',yt_ck_ph:'粘贴 Copy as cURL（或 Cookie）...',yt_ck_btn:'登录 YouTube Music',jf_h:'🪼 连接 Jellyfin',jf_p:'输入 Jellyfin 服务器地址，支持 Quick Connect 无密码授权或账号密码登录：',jf_btn:'密码登录',jf_qc:'Quick Connect 授权码',jf_qc_wait:'请在 Jellyfin 客户端或网页端确认此代码...',sub_h:'🌐 连接 Navidrome / Subsonic',sub_p:'输入自建 OpenSubsonic / Navidrome / Airsonic 服务器地址与账号：',user_ph:'用户名',pass_ph:'密码',sub_btn:'连接 Navidrome',sc_h:'☁️ 连接 SoundCloud',sc_p:'粘贴 SoundCloud 主页链接或用户名（如 soundcloud.com/name）：',sc_btn:'连接 SoundCloud',free:'可用空间',files:'文件数',def:'默认列表',del:'删除',del_dir:'删除文件夹',no_audio:'未找到支持的音频文件 (MP3, M4A, AAC, WAV, OGG, FLAC)',up_ing:'正在上传',done:'完成！已上传：',err:'错误',chk:'正在检查...',ok:'✓ 已连接！请查看手表。'},"
                + "es:{up_h:'🎵 Subir música y carpetas',up_p:'Arrastra una carpeta de música (PC) o escribe el nombre de la lista y elige archivos (iPhone / Android / PC):',pl_ph:'Nombre de lista / carpeta (opcional)',drop:'Suelta archivos de audio o carpetas enteras aquí',btn_files:'Elegir archivos',btn_dir:'📁 Elegir carpeta',other:'Otras opciones',yt_h:'▶ Añadir a YouTube Music',yt_p:'Pega un enlace de lista pública de YouTube / YouTube Music o un artista / mix:',yt_ph:'https://music.youtube.com/playlist?list=... o Daft Punk',yt_btn:'Añadir al reloj',yt_ck_h:'🔑 Iniciar sesión en YouTube Music (opcional)',yt_ck_p:'Desbloquea Me gusta, listas privadas y el botón ❤️ en el reloj (sin contraseña de Google):',yt_g_sum:'Guía paso a paso (30 segundos en PC)',yt_g1:'Abre music.youtube.com en el navegador de tu PC (con tu cuenta de Google iniciada).',yt_g2:'Pulsa F12 (Mac: Cmd + Option + I) y abre la pestaña Network (Red).',yt_g3:'Pulsa F5 para recargar y escribe browse en el filtro de búsqueda arriba.',yt_g4:'Haz clic derecho en cualquier fila browse → Copy (Copiar) → Copy as cURL (bash, cmd o fetch).',yt_g5:'Pega todo en el cuadro de abajo y pulsa Entrar — W-Music extrae la clave solo.',yt_ck_ph:'Pega aquí Copy as cURL (o Cookie)...',yt_ck_btn:'Entrar en YouTube Music',jf_h:'🪼 Conectar Jellyfin',jf_p:'Introduce tu servidor Jellyfin. Inicia sesión sin contraseña con Quick Connect o usuario:',jf_btn:'Conectar Jellyfin',jf_qc:'Quick Connect (código)',jf_qc_wait:'Aprueba este código en tu app de Jellyfin...',sub_h:'🌐 Conectar Navidrome / Subsonic',sub_p:'Introduce la URL de tu servidor OpenSubsonic / Navidrome / Airsonic y tus datos:',user_ph:'Usuario',pass_ph:'Contraseña',sub_btn:'Conectar Navidrome',sc_h:'☁️ Conectar SoundCloud',sc_p:'Pega tu perfil o usuario de SoundCloud (ej. soundcloud.com/name):',sc_btn:'Conectar SoundCloud',free:'Libre',files:'Archivos',def:'Mi música',del:'Borrar',del_dir:'Borrar carpeta',no_audio:'Sin archivos de audio compatibles (MP3, M4A, AAC, WAV, OGG, FLAC)',up_ing:'Subiendo',done:'¡Listo! Subidos:',err:'Error',chk:'Comprobando...',ok:'✓ ¡Conectado! Mira tu reloj.'},"
                + "de:{up_h:'🎵 Musik & Ordner hochladen',up_p:'Ziehe einen Musikordner hierher (PC) oder gib einen Playlist-Namen ein und wähle Dateien (iPhone / Android / PC):',pl_ph:'Playlist- / Ordnername (optional)',drop:'Audiodateien oder ganze Ordner hier ablegen',btn_files:'Dateien wählen',btn_dir:'📁 Ordner wählen',other:'Weitere Dienste',yt_h:'▶ Zu YouTube Music hinzufügen',yt_p:'Öffentlichen YouTube / YouTube Music Playlist-Link oder Künstler / Mix eingeben:',yt_ph:'https://music.youtube.com/playlist?list=... oder Daft Punk',yt_btn:'Auf Uhr speichern',yt_ck_h:'🔑 Bei YouTube Music anmelden (optional)',yt_ck_p:'Schaltet Gefällt mir, private Playlists & ❤️ auf der Uhr frei (ohne Google-Passwort):',yt_g_sum:'Schritt-für-Schritt-Anleitung (30 Sek. am PC)',yt_g1:'Öffne music.youtube.com im PC-Browser (in deinem Google-Konto angemeldet).',yt_g2:'Drücke F12 (Mac: Cmd + Option + I) und wechsle oben zum Tab Network (Netzwerk).',yt_g3:'Drücke F5 zum Neuladen und tippe oben links ins Filterfeld: browse',yt_g4:'Rechtsklick auf eine browse-Zeile → Copy (Kopieren) → Copy as cURL (bash, cmd oder fetch).',yt_g5:'Alles unten einfügen und auf Anmelden klicken — W-Music liest den Schlüssel automatisch aus.',yt_ck_ph:'Hier Copy as cURL (oder Cookie) einfügen...',yt_ck_btn:'Bei YouTube Music anmelden',jf_h:'🪼 Jellyfin verbinden',jf_p:'Jellyfin-Server-URL eingeben. Passwortlos via Quick Connect oder Benutzer/Passwort anmelden:',jf_btn:'Anmelden',jf_qc:'Quick Connect (Code)',jf_qc_wait:'Bestätige diesen Code in deiner Jellyfin-App...',sub_h:'🌐 Navidrome / Subsonic verbinden',sub_p:'OpenSubsonic / Navidrome / Airsonic Server-URL und Zugangsdaten eingeben:',user_ph:'Benutzername',pass_ph:'Passwort',sub_btn:'Navidrome verbinden',sc_h:'☁️ SoundCloud verbinden',sc_p:'SoundCloud-Profillink oder Benutzernamen eingeben (z.B. soundcloud.com/name):',sc_btn:'SoundCloud verbinden',free:'Frei',files:'Dateien',def:'Standard',del:'Löschen',del_dir:'Ordner löschen',no_audio:'Keine unterstützten Audiodateien (MP3, M4A, AAC, WAV, OGG, FLAC)',up_ing:'Lade hoch',done:'Fertig! Hochgeladen:',err:'Fehler',chk:'Prüfe...',ok:'✓ Verbunden! Schau auf deine Uhr.'}"
                + "};"
                + "let L='en';let lastData=null;let qcTimer=null;"
                + "function tr(k){return (I[L]&&I[L][k])||I.en[k]||k;}"
                + "function setL(c){L=I[c]?c:'en';document.documentElement.lang=L;"
                + "document.querySelectorAll('[data-i]').forEach(e=>e.textContent=tr(e.getAttribute('data-i')));"
                + "document.querySelectorAll('[data-ph]').forEach(e=>e.placeholder=tr(e.getAttribute('data-ph')));"
                + "document.querySelectorAll('.lbtn').forEach(b=>b.classList.toggle('on',b.getAttribute('data-l')===L));"
                + "if(lastData)renderList(lastData);}"
                + "const st=document.getElementById('status'),bar=document.getElementById('bar'),fill=document.getElementById('fill'),plIn=document.getElementById('plName');"
                + "function renderList(j){lastData=j;"
                + "document.getElementById('free').textContent=tr('free')+': '+j.freeMb+' MB • '+tr('files')+': '+j.files.length;"
                + "const chips=document.getElementById('plChips');chips.textContent='';"
                + "(j.playlists||[]).forEach(p=>{const c=document.createElement('button');c.type='button';c.className='chip'+(plIn.value.trim()===p?' on':'');"
                + "c.textContent='📁 '+p;c.onclick=()=>{plIn.value=p;chips.querySelectorAll('.chip').forEach(x=>x.classList.toggle('on',x===c));};chips.appendChild(c);});"
                + "const el=document.getElementById('list');el.textContent='';"
                + "const groups=new Map();j.files.forEach(f=>{const k=f.playlist||'';if(!groups.has(k))groups.set(k,[]);groups.get(k).push(f);});"
                + "groups.forEach((arr,pl)=>{const g=document.createElement('div');g.className='grp';"
                + "const hd=document.createElement('div');hd.className='grp-hd';"
                + "const lbl=document.createElement('span');lbl.textContent=pl?('📁 '+pl+' ('+arr.length+')'):('🎵 '+tr('def')+' ('+arr.length+')');hd.appendChild(lbl);"
                + "if(pl){const db=document.createElement('button');db.className='del';db.textContent=tr('del_dir');"
                + "db.onclick=async()=>{await fetch('/api/delete_playlist?playlist='+encodeURIComponent(pl),{method:'POST',headers:H});refresh();};hd.appendChild(db);}"
                + "g.appendChild(hd);"
                + "arr.forEach(f=>{const d=document.createElement('div');d.className='item';"
                + "const left=document.createElement('div');left.style.minWidth='0';"
                + "const n=document.createElement('div');n.className='name';n.textContent=f.name;"
                + "const m=document.createElement('div');m.className='meta';m.textContent=(f.bytes/1048576).toFixed(1)+' MB';"
                + "left.appendChild(n);left.appendChild(m);"
                + "const b=document.createElement('button');b.className='del';b.textContent=tr('del');"
                + "b.onclick=async()=>{await fetch('/api/delete?playlist='+encodeURIComponent(f.playlist||'')+'&name='+encodeURIComponent(f.name),{method:'POST',headers:H});refresh();};"
                + "d.appendChild(left);d.appendChild(b);g.appendChild(d);});el.appendChild(g);});}"
                + "async function refresh(){const r=await fetch('/api/list',{headers:H});renderList(await r.json());}"
                + "async function uploadEntries(items){const list=items.filter(x=>AUDIO_RE.test(x.file.name));"
                + "if(!list.length){st.textContent=tr('no_audio');return;}"
                + "bar.style.display='block';let ok=0;const fallbackPl=plIn.value.trim();"
                + "for(let i=0;i<list.length;i++){const it=list[i];const pl=it.playlist||fallbackPl;"
                + "st.textContent=tr('up_ing')+' '+(i+1)+'/'+list.length+(pl?' ['+pl+']':'')+': '+it.file.name;"
                + "fill.style.width=Math.round((i/list.length)*100)+'%';"
                + "const q='?name='+encodeURIComponent(it.file.name)+(pl?'&playlist='+encodeURIComponent(pl):'');"
                + "const r=await fetch('/api/upload'+q,{method:'POST',headers:H,body:it.file});"
                + "if(r.ok)ok++;else st.textContent=tr('err')+' ('+it.file.name+'): '+await r.text();}"
                + "fill.style.width='100%';st.textContent=tr('done')+' '+ok+'/'+list.length;setTimeout(()=>bar.style.display='none',1200);refresh();}"
                + "function fromFileList(files,useRelDir){const out=[];for(const f of files){let pl='';"
                + "if(useRelDir&&f.webkitRelativePath){const seg=f.webkitRelativePath.split('/');if(seg.length>1)pl=seg[0];}"
                + "out.push({file:f,playlist:pl});}return out;}"
                + "async function readEntry(entry,rootPl,out){if(entry.isFile){const f=await new Promise((res,rej)=>entry.file(res,rej));out.push({file:f,playlist:rootPl});}"
                + "else if(entry.isDirectory){const pl=rootPl||entry.name;const rd=entry.createReader();"
                + "while(true){const batch=await new Promise((res,rej)=>rd.readEntries(res,rej));if(!batch.length)break;"
                + "for(const ch of batch)await readEntry(ch,pl,out);}}}"
                + "async function saveYT(){const o=document.getElementById('ytSt');o.textContent=tr('chk');"
                + "const r=await fetch('/api/ytmusic',{method:'POST',headers:H,body:JSON.stringify({input:ytIn.value})});"
                + "if(r.ok){const j=await r.json();o.textContent=tr('ok')+' ('+(j.title||'')+')';ytIn.value='';}else o.textContent=tr('err')+': '+await r.text();}"
                + "async function saveYTCookie(){const o=document.getElementById('ytCkSt');o.textContent=tr('chk');"
                + "const r=await fetch('/api/ytmusic_cookie',{method:'POST',headers:H,body:JSON.stringify({cookie:ytCk.value})});"
                + "if(r.ok){const j=await r.json();o.textContent=tr('ok')+' ('+(j.user||'')+')';ytCk.value='';}else o.textContent=tr('err')+': '+await r.text();}"
                + "async function saveJF(){if(qcTimer){clearInterval(qcTimer);qcTimer=null;}document.getElementById('jfQcCode').textContent='';"
                + "const o=document.getElementById('jfSt');o.textContent=tr('chk');"
                + "const r=await fetch('/api/jellyfin',{method:'POST',headers:H,body:JSON.stringify({url:jfUrl.value,user:jfUser.value,pass:jfPass.value})});"
                + "o.textContent=r.ok?tr('ok'):tr('err')+': '+await r.text();}"
                + "async function startJFQC(){if(qcTimer){clearInterval(qcTimer);qcTimer=null;}"
                + "const o=document.getElementById('jfSt'),cd=document.getElementById('jfQcCode');cd.textContent='';o.textContent=tr('chk');"
                + "const r=await fetch('/api/jellyfin_qc_start',{method:'POST',headers:H,body:JSON.stringify({url:jfUrl.value})});"
                + "if(!r.ok){o.textContent=tr('err')+': '+await r.text();return;}"
                + "const j=await r.json();cd.textContent=j.code;o.textContent=tr('jf_qc_wait');"
                + "let tries=0;qcTimer=setInterval(async()=>{if(++tries>60){clearInterval(qcTimer);qcTimer=null;return;}"
                + "const pr=await fetch('/api/jellyfin_qc_poll',{method:'POST',headers:H,body:JSON.stringify({url:j.url,secret:j.secret})});"
                + "if(pr.ok){const pj=await pr.json();if(pj.done){clearInterval(qcTimer);qcTimer=null;cd.textContent='';o.textContent=tr('ok');}}},3000);}"
                + "async function saveSubsonic(){const o=document.getElementById('subSt');o.textContent=tr('chk');"
                + "const r=await fetch('/api/subsonic',{method:'POST',headers:H,body:JSON.stringify({url:subUrl.value,user:subUser.value,pass:subPass.value})});"
                + "o.textContent=r.ok?tr('ok'):tr('err')+': '+await r.text();}"
                + "async function saveSC(){const o=document.getElementById('scSt');o.textContent=tr('chk');"
                + "const r=await fetch('/api/soundcloud',{method:'POST',headers:H,body:JSON.stringify({profile:scProf.value})});"
                + "o.textContent=r.ok?tr('ok'):tr('err')+': '+await r.text();}"
                + "document.getElementById('pick').onchange=e=>{uploadEntries(fromFileList(e.target.files,false));e.target.value='';};"
                + "document.getElementById('pickDir').onchange=e=>{uploadEntries(fromFileList(e.target.files,true));e.target.value='';};"
                + "const drop=document.getElementById('drop');"
                + "drop.ondragover=e=>{e.preventDefault();drop.classList.add('over');};"
                + "drop.ondragleave=()=>drop.classList.remove('over');"
                + "drop.ondrop=async e=>{e.preventDefault();drop.classList.remove('over');"
                + "const dtItems=e.dataTransfer&&e.dataTransfer.items;"
                + "if(dtItems&&dtItems.length&&dtItems[0].webkitGetAsEntry){const out=[];"
                + "for(const it of dtItems){const en=it.webkitGetAsEntry();if(en)await readEntry(en,'',out);}uploadEntries(out);}"
                + "else if(e.dataTransfer&&e.dataTransfer.files){uploadEntries(fromFileList(e.dataTransfer.files,false));}};"
                + "const navL=(navigator.language||'').slice(0,2).toLowerCase();"
                + "setL(W_SET!=='auto'&&I[W_SET]?W_SET:(I[navL]?navL:(I[W_EFF]?W_EFF:'en')));"
                + "refresh();"
                + "</script></body></html>";
    }
}
