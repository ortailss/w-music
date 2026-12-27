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

    public LocalUploadServer(Context ctx, TrackStore store, SubsonicApi subsonic, SoundCloudApi soundCloud, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.store = store;
        this.subsonic = subsonic;
        this.soundCloud = soundCloud;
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

            // Defense against DNS rebinding: Host header must match watch IP:port (or loopback)
            String hostHdr = headers.get("host");
            if (hostHdr != null && !isAllowedHostHeader(hostHdr)) {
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
        boolean showSub = "subsonic".equals(tab);
        boolean showSc = "soundcloud".equals(tab);
        boolean showUp = !showSub && !showSc;
        String upCls = showUp ? "card active" : "card sec";
        String subCls = showSub ? "card active" : "card sec";
        String scCls = showSc ? "card active" : "card sec";
        String upOrder = showUp ? "order:0" : "order:4";
        String subOrder = showSub ? "order:0" : "order:2";
        String scOrder = showSc ? "order:0" : (showSub ? "order:2" : "order:4");
        return "<!doctype html><html><head><meta charset='utf-8'/>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'/>"
                + "<title>W-music • Watch Companion</title>"
                + "<style>"
                + "body{margin:0;font-family:-apple-system,BlinkMacSystemFont,Segoe UI,Roboto,sans-serif;background:#070a0f;color:#f0f5fa;padding:20px 16px 40px;max-width:560px;margin:0 auto}"
                + ".stack{display:flex;flex-direction:column}"
                + "h1{font-size:21px;margin:0 0 16px;color:#2ee58c}h2{font-size:16px;margin:0 0 8px}p{color:#96a8bf;margin:0 0 12px;font-size:13px}"
                + ".card{background:#111824;border:1px solid #1f2a3a;border-radius:18px;padding:18px;margin-bottom:0}"
                + ".card.active{border:1.5px solid #2ee58c;box-shadow:0 0 0 1px #2ee58c2a,0 14px 36px rgba(0,0,0,.48)}"
                + ".card.sec{background:#0c111b;border-color:#202c3e}"
                + ".sep{display:flex;align-items:center;gap:12px;margin:30px 0 24px;color:#7e93ad;font-size:11.5px;font-weight:700;letter-spacing:.06em;text-transform:uppercase}"
                + ".sep:before,.sep:after{content:'';flex:1;height:1px;background:linear-gradient(90deg,transparent,#2a3a50,transparent)}"
                + ".sep-sm{display:flex;align-items:center;margin:22px 0}"
                + ".sep-sm:before{content:'';flex:1;height:1px;background:linear-gradient(90deg,transparent,#223044,transparent)}"
                + ".drop{border:2px dashed #2ee58c66;border-radius:14px;padding:22px 12px;text-align:center;background:#0c111a;cursor:pointer}"
                + ".drop.over{background:#102b1f;border-color:#2ee58c}"
                + "input[type=text],input[type=password],input[type=url]{width:100%;box-sizing:border-box;padding:10px 12px;border-radius:10px;border:1px solid #28364a;background:#070a0f;color:#fff;margin-bottom:8px;font-size:14px}"
                + ".btn{display:inline-block;background:#2ee58c;color:#070a0f;font-weight:700;border:none;border-radius:12px;padding:10px 15px;font-size:13.5px;cursor:pointer}"
                + ".btn.sec{background:#1b2535;color:#f0f5fa;border:1px solid #2b3a50}"
                + ".btn-row{display:flex;gap:8px;justify-content:center;flex-wrap:wrap;margin-top:10px}"
                + ".chips{display:flex;flex-wrap:wrap;gap:6px;margin:0 0 10px}"
                + ".chip{background:#162030;color:#b8c7da;border:1px solid #27364c;border-radius:999px;padding:4px 10px;font-size:12px;cursor:pointer}"
                + ".chip.on{background:#102b1f;color:#2ee58c;border-color:#2ee58c}"
                + ".grp{margin-top:12px}.grp-hd{display:flex;align-items:center;justify-content:space-between;margin:8px 0 4px;font-size:13px;font-weight:700;color:#2ee58c}"
                + ".st{margin:10px 0;font-size:13px;color:#ffcc00;min-height:18px}"
                + ".bar{height:8px;background:#1f2a3a;border-radius:99px;overflow:hidden;margin:8px 0;display:none}.bar>div{height:100%;background:#2ee58c;width:0%}"
                + ".item{display:flex;align-items:center;justify-content:space-between;background:#0c111a;padding:10px 12px;border-radius:12px;margin:6px 0;gap:10px}"
                + ".name{font-size:13px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.meta{font-size:12px;color:#96a8bf}"
                + ".del{background:#5c1e26;color:#ff9aa2;border:none;border-radius:8px;padding:6px 10px;cursor:pointer;font-size:12px}"
                + "</style></head><body>"
                + "<h1>W-music • Wi-Fi Companion</h1><div class='stack'>"
                + "<div class='" + upCls + "' style='" + upOrder + "'><h2>🎵 Upload Music &amp; Folders (Playlists)</h2>"
                + "<p>Drop a whole music folder (PC) or type a playlist name &amp; pick files (iPhone / Android / PC):</p>"
                + "<input type='text' id='plName' placeholder='Playlist / folder name (optional — leave empty for default)'/>"
                + "<div id='plChips' class='chips'></div>"
                + "<div class='drop' id='drop'><div>Drop audio files or whole folders here</div>"
                + "<input type='file' id='pick' multiple accept='.mp3,.m4a,.aac,.wav,.ogg,.flac,audio/*' style='display:none'/>"
                + "<input type='file' id='pickDir' webkitdirectory directory multiple style='display:none'/>"
                + "<div class='btn-row'>"
                + "<button class='btn' onclick='document.getElementById(\"pick\").click()'>Choose files</button>"
                + "<button class='btn sec' onclick='document.getElementById(\"pickDir\").click()'>📁 Choose folder</button>"
                + "</div></div>"
                + "<div id='status' class='st'></div><div class='bar' id='bar'><div id='fill'></div></div>"
                + "<div id='free' class='meta' style='margin-bottom:6px'></div><div id='list'></div></div>"
                + "<div class='sep' style='order:1'><span>Other tools / Другие разделы</span></div>"
                + "<div class='sep-sm' style='order:3'></div>"
                + "<div class='" + subCls + "' style='" + subOrder + "'><h2>🌐 Connect Navidrome / Subsonic</h2>"
                + "<p>Enter your OpenSubsonic / Navidrome / Airsonic server URL and credentials:</p>"
                + "<input type='url' id='subUrl' placeholder='https://music.example.com'/>"
                + "<input type='text' id='subUser' placeholder='Username'/>"
                + "<input type='password' id='subPass' placeholder='Password'/>"
                + "<button class='btn' onclick='saveSubsonic()'>Connect Navidrome</button><div id='subSt' class='st'></div></div>"
                + "<div class='" + scCls + "' style='" + scOrder + "'><h2>☁️ Connect SoundCloud</h2>"
                + "<p>Paste your SoundCloud profile link or username (e.g. soundcloud.com/yourname):</p>"
                + "<input type='text' id='scProf' placeholder='https://soundcloud.com/username'/>"
                + "<button class='btn' onclick='saveSC()'>Connect SoundCloud</button><div id='scSt' class='st'></div></div>"
                + "</div><script>"
                + "const T='" + token + "';const H={'X-Upload-Token':T};"
                + "const AUDIO_RE=/\\.(mp3|m4a|aac|wav|ogg|flac)$/i;"
                + "const st=document.getElementById('status'),bar=document.getElementById('bar'),fill=document.getElementById('fill'),plIn=document.getElementById('plName');"
                + "async function refresh(){const r=await fetch('/api/list',{headers:H});const j=await r.json();"
                + "document.getElementById('free').textContent='Free: '+j.freeMb+' MB • Files: '+j.files.length;"
                + "const chips=document.getElementById('plChips');chips.textContent='';"
                + "(j.playlists||[]).forEach(p=>{const c=document.createElement('button');c.type='button';c.className='chip'+(plIn.value.trim()===p?' on':'');"
                + "c.textContent='📁 '+p;c.onclick=()=>{plIn.value=p;chips.querySelectorAll('.chip').forEach(x=>x.classList.toggle('on',x===c));};chips.appendChild(c);});"
                + "const el=document.getElementById('list');el.textContent='';"
                + "const groups=new Map();j.files.forEach(f=>{const k=f.playlist||'';if(!groups.has(k))groups.set(k,[]);groups.get(k).push(f);});"
                + "groups.forEach((arr,pl)=>{const g=document.createElement('div');g.className='grp';"
                + "const hd=document.createElement('div');hd.className='grp-hd';"
                + "const lbl=document.createElement('span');lbl.textContent=pl?('📁 '+pl+' ('+arr.length+')'):('🎵 Default ('+arr.length+')');hd.appendChild(lbl);"
                + "if(pl){const db=document.createElement('button');db.className='del';db.textContent='Delete folder';"
                + "db.onclick=async()=>{await fetch('/api/delete_playlist?playlist='+encodeURIComponent(pl),{method:'POST',headers:H});refresh();};hd.appendChild(db);}"
                + "g.appendChild(hd);"
                + "arr.forEach(f=>{const d=document.createElement('div');d.className='item';"
                + "const left=document.createElement('div');left.style.minWidth='0';"
                + "const n=document.createElement('div');n.className='name';n.textContent=f.name;"
                + "const m=document.createElement('div');m.className='meta';m.textContent=(f.bytes/1048576).toFixed(1)+' MB';"
                + "left.appendChild(n);left.appendChild(m);"
                + "const b=document.createElement('button');b.className='del';b.textContent='Delete';"
                + "b.onclick=async()=>{await fetch('/api/delete?playlist='+encodeURIComponent(f.playlist||'')+'&name='+encodeURIComponent(f.name),{method:'POST',headers:H});refresh();};"
                + "d.appendChild(left);d.appendChild(b);g.appendChild(d);});el.appendChild(g);});}"
                + "async function uploadEntries(items){const list=items.filter(x=>AUDIO_RE.test(x.file.name));"
                + "if(!list.length){st.textContent='No supported audio files (MP3, M4A, AAC, WAV, OGG, FLAC)';return;}"
                + "bar.style.display='block';let ok=0;const fallbackPl=plIn.value.trim();"
                + "for(let i=0;i<list.length;i++){const it=list[i];const pl=it.playlist||fallbackPl;"
                + "st.textContent='Uploading '+(i+1)+'/'+list.length+(pl?' ['+pl+']':'')+': '+it.file.name;"
                + "fill.style.width=Math.round((i/list.length)*100)+'%';"
                + "const q='?name='+encodeURIComponent(it.file.name)+(pl?'&playlist='+encodeURIComponent(pl):'');"
                + "const r=await fetch('/api/upload'+q,{method:'POST',headers:H,body:it.file});"
                + "if(r.ok)ok++;else st.textContent='Error ('+it.file.name+'): '+await r.text();}"
                + "fill.style.width='100%';st.textContent='Done! Uploaded: '+ok+'/'+list.length;setTimeout(()=>bar.style.display='none',1200);refresh();}"
                + "function fromFileList(files,useRelDir){const out=[];for(const f of files){let pl='';"
                + "if(useRelDir&&f.webkitRelativePath){const seg=f.webkitRelativePath.split('/');if(seg.length>1)pl=seg[0];}"
                + "out.push({file:f,playlist:pl});}return out;}"
                + "async function readEntry(entry,rootPl,out){if(entry.isFile){const f=await new Promise((res,rej)=>entry.file(res,rej));out.push({file:f,playlist:rootPl});}"
                + "else if(entry.isDirectory){const pl=rootPl||entry.name;const rd=entry.createReader();"
                + "while(true){const batch=await new Promise((res,rej)=>rd.readEntries(res,rej));if(!batch.length)break;"
                + "for(const ch of batch)await readEntry(ch,pl,out);}}}"
                + "async function saveSubsonic(){const o=document.getElementById('subSt');o.textContent='Checking...';"
                + "const r=await fetch('/api/subsonic',{method:'POST',headers:H,body:JSON.stringify({url:subUrl.value,user:subUser.value,pass:subPass.value})});"
                + "o.textContent=r.ok?'✓ Connected! Check your watch.':'Error: '+await r.text();}"
                + "async function saveSC(){const o=document.getElementById('scSt');o.textContent='Checking...';"
                + "const r=await fetch('/api/soundcloud',{method:'POST',headers:H,body:JSON.stringify({profile:scProf.value})});"
                + "o.textContent=r.ok?'✓ Connected! Check your watch.':'Error: '+await r.text();}"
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
                + "refresh();"
                + "</script></body></html>";
    }
}
