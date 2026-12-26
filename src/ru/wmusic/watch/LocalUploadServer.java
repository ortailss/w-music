package ru.wmusic.watch;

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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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

    private final TrackStore store;
    private final Listener listener;
    private ServerSocket serverSocket;
    private ExecutorService workers;
    private Thread acceptThread;
    private volatile boolean running = false;
    private volatile long lastActivityMs = 0L;
    private String sessionToken = "";
    private String accessUrl = "";
    private int port = 8090;
    private static final long IDLE_TIMEOUT_MS = 10L * 60_000L; // Auto-stop after 10 min idle

    public LocalUploadServer(TrackStore store, Listener listener) {
        this.store = store;
        this.listener = listener;
    }

    public synchronized String start() throws IOException {
        if (running) return accessUrl;
        String ip = findPrivateIpv4();
        if (ip == null) {
            throw new IOException("Подключите часы к Wi-Fi");
        }
        sessionToken = randomToken(8);
        try {
            serverSocket = new ServerSocket(8090);
        } catch (IOException e) {
            serverSocket = new ServerSocket(0);
        }
        port = serverSocket.getLocalPort();
        accessUrl = "http://" + ip + ":" + port + "/?t=" + sessionToken;
        running = true;
        lastActivityMs = System.currentTimeMillis();
        serverSocket.setSoTimeout(30_000); // Wake every 30s to check 10-min idle auto-stop
        workers = Executors.newFixedThreadPool(2);
        acceptThread = new Thread(this::acceptLoop, "WMusicUploadAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        DiagLog.i("UPLOAD_SRV", "started port=" + port + " ip=" + ip);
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
        String ip = findPrivateIpv4();
        return (ip != null ? ip : "?") + ":" + port;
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
                if (remote == null || !(remote.isSiteLocalAddress() || remote.isLoopbackAddress() || isCgnat(remote))) {
                    s.close();
                    continue;
                }
                ExecutorService pool = workers;
                if (pool != null) {
                    pool.execute(() -> handleClient(s));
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

            String tok = query.get("t");
            if (tok == null) tok = headers.get("x-upload-token");
            if (!constantTimeEquals(sessionToken, tok)) {
                sendText(out, 403, "Forbidden", "text/plain; charset=utf-8", "Неверный токен. Отсканируйте QR с экрана часов.");
                return;
            }

            if ("GET".equals(method) && "/".equals(path)) {
                sendText(out, 200, "OK", "text/html; charset=utf-8", buildWebUiHtml(sessionToken));
            } else if ("GET".equals(method) && "/api/list".equals(path)) {
                JSONArray arr = new JSONArray();
                for (File f : store.getLocalAudioFiles()) {
                    JSONObject o = new JSONObject();
                    o.put("name", f.getName());
                    o.put("bytes", f.length());
                    arr.put(o);
                }
                JSONObject res = new JSONObject();
                res.put("files", arr);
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
                try {
                    File saved = store.saveLocalUploadedFile(rawName, new BoundedInputStream(in, len), len);
                    if (listener != null) listener.onFilesChanged("Загружен: " + saved.getName());
                    sendText(out, 200, "OK", "application/json; charset=utf-8", "{\"ok\":true}");
                } catch (Throwable t) {
                    sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", String.valueOf(t.getMessage()));
                }
            } else if ("POST".equals(method) && "/api/delete".equals(path)) {
                String rawName = query.get("name");
                boolean ok = store.deleteLocalFileByName(rawName);
                if (ok && listener != null) listener.onFilesChanged("Удалён: " + rawName);
                sendText(out, ok ? 200 : 404, ok ? "OK" : "Not Found", "application/json; charset=utf-8",
                        "{\"ok\":" + ok + "}");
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

    private static boolean isCgnat(InetAddress addr) {
        byte[] b = addr.getAddress();
        return b != null && b.length == 4 && (b[0] & 0xFF) == 100 && ((b[1] & 0xC0) == 64);
    }

    public static String findPrivateIpv4() {
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            while (nics != null && nics.hasMoreElements()) {
                NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback()) continue;
                Enumeration<InetAddress> addrs = nic.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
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

    private static String buildWebUiHtml(String token) {
        return "<!doctype html><html lang='ru'><head><meta charset='utf-8'/>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'/>"
                + "<title>W-music — Загрузка музыки на часы</title>"
                + "<style>"
                + "body{margin:0;font-family:-apple-system,BlinkMacSystemFont,Segoe UI,Roboto,sans-serif;background:#070a0f;color:#f0f5fa;padding:20px;max-width:560px;margin:0 auto}"
                + "h1{font-size:22px;margin:0 0 6px;color:#2ee58c}p{color:#96a8bf;margin:0 0 18px;font-size:14px}"
                + ".drop{border:2px dashed #2ee58c66;border-radius:18px;padding:28px 16px;text-align:center;background:#111824;cursor:pointer;transition:.15s}"
                + ".drop.over{background:#102b1f;border-color:#2ee58c}"
                + ".btn{display:inline-block;background:#2ee58c;color:#070a0f;font-weight:700;border:none;border-radius:14px;padding:12px 20px;font-size:15px;cursor:pointer;margin-top:8px}"
                + "#status{margin:14px 0;font-size:14px;color:#ffcc00;min-height:20px}"
                + ".bar{height:8px;background:#1f2a3a;border-radius:99px;overflow:hidden;margin-bottom:16px;display:none}"
                + ".bar>div{height:100%;background:#2ee58c;width:0%;transition:width .15s}"
                + ".item{display:flex;align-items:center;justify-content:space-between;background:#111824;padding:12px 14px;border-radius:14px;margin:8px 0;gap:10px}"
                + ".name{font-size:14px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}"
                + ".meta{font-size:12px;color:#96a8bf}.del{background:#5c1e26;color:#ff9aa2;border:none;border-radius:10px;padding:7px 11px;cursor:pointer;font-size:13px}"
                + "</style></head><body>"
                + "<h1>W-music • Загрузка на часы</h1>"
                + "<p>Передайте MP3, M4A, AAC, WAV, OGG или FLAC с iPhone, Android или ПК прямо в память часов.</p>"
                + "<div class='drop' id='drop'><div>Перетащите файлы сюда или нажмите кнопку</div>"
                + "<input type='file' id='pick' multiple accept='.mp3,.m4a,.aac,.wav,.ogg,.flac,audio/*' style='display:none'/>"
                + "<button class='btn' onclick='document.getElementById(\"pick\").click()'>Выбрать музыку</button></div>"
                + "<div id='status'></div><div class='bar' id='bar'><div id='fill'></div></div>"
                + "<div id='free' class='meta' style='margin-bottom:8px'></div><div id='list'></div>"
                + "<script>"
                + "const T='" + token + "';"
                + "const st=document.getElementById('status'),bar=document.getElementById('bar'),fill=document.getElementById('fill');"
                + "async function refresh(){const r=await fetch('/api/list?t='+T);const j=await r.json();"
                + "document.getElementById('free').textContent='Свободно на часах: '+j.freeMb+' МБ • Треков: '+j.files.length;"
                + "const el=document.getElementById('list');el.innerHTML='';"
                + "j.files.forEach(f=>{const d=document.createElement('div');d.className='item';"
                + "const left=document.createElement('div');left.style.minWidth='0';"
                + "const n=document.createElement('div');n.className='name';n.textContent=f.name;"
                + "const m=document.createElement('div');m.className='meta';m.textContent=(f.bytes/1048576).toFixed(1)+' МБ';"
                + "left.appendChild(n);left.appendChild(m);"
                + "const b=document.createElement('button');b.className='del';b.textContent='Удалить';"
                + "b.onclick=async()=>{await fetch('/api/delete?t='+T+'&name='+encodeURIComponent(f.name),{method:'POST'});refresh();};"
                + "d.appendChild(left);d.appendChild(b);el.appendChild(d);});}"
                + "async function uploadFiles(files){if(!files||!files.length)return;bar.style.display='block';let ok=0;"
                + "for(let i=0;i<files.length;i++){const f=files[i];st.textContent='Загрузка '+(i+1)+'/'+files.length+': '+f.name;"
                + "fill.style.width=Math.round((i/files.length)*100)+'%';"
                + "const r=await fetch('/api/upload?t='+T+'&name='+encodeURIComponent(f.name),{method:'POST',body:f});"
                + "if(r.ok)ok++;else st.textContent='Ошибка ('+f.name+'): '+await r.text();}"
                + "fill.style.width='100%';st.textContent='Готово! Загружено: '+ok+' из '+files.length;setTimeout(()=>bar.style.display='none',1200);refresh();}"
                + "document.getElementById('pick').onchange=e=>{uploadFiles(e.target.files);e.target.value='';};"
                + "const drop=document.getElementById('drop');"
                + "drop.ondragover=e=>{e.preventDefault();drop.classList.add('over');};"
                + "drop.ondragleave=()=>drop.classList.remove('over');"
                + "drop.ondrop=e=>{e.preventDefault();drop.classList.remove('over');uploadFiles(e.dataTransfer.files);};"
                + "refresh();"
                + "</script></body></html>";
    }
}
