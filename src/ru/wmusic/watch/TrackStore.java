package ru.wmusic.watch;

import android.content.Context;
import android.os.Environment;
import android.os.StatFs;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Offline-first track and storage manager.
 * Manages downloaded Yandex Music tracks, temporary streaming cache, and future local MP3s.
 */
public final class TrackStore {
    public static final String BUILTIN_TEST_ID = "builtin_bg_test_wav";

    private static volatile TrackStore instance;

    public static TrackStore getInstance(Context ctx) {
        if (instance == null) {
            synchronized (TrackStore.class) {
                if (instance == null) {
                    instance = new TrackStore(ctx);
                }
            }
        }
        return instance;
    }

    private final Context ctx;
    private final File offlineDir;
    private final File cacheDir;
    private final File indexFile;
    private final Map<String, Track> index = new LinkedHashMap<>();

    public TrackStore(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.offlineDir = new File(this.ctx.getFilesDir(), "offline");
        this.cacheDir = new File(this.ctx.getCacheDir(), "stream_cache");
        this.indexFile = new File(this.ctx.getFilesDir(), "offline_index.json");
        if (!offlineDir.exists()) offlineDir.mkdirs();
        if (!cacheDir.exists()) cacheDir.mkdirs();
        loadIndex();
    }

    public synchronized void loadIndex() {
        index.clear();
        if (!indexFile.exists()) return;
        try {
            byte[] buf = new byte[(int) indexFile.length()];
            try (FileInputStream fis = new FileInputStream(indexFile)) {
                int off = 0;
                while (off < buf.length) {
                    int r = fis.read(buf, off, buf.length - off);
                    if (r <= 0) break;
                    off += r;
                }
            }
            JSONArray arr = new JSONArray(new String(buf, StandardCharsets.UTF_8));
            for (int i = 0; i < arr.length(); i++) {
                Track t = Track.fromJson(arr.getJSONObject(i));
                if (t.localPath != null && new File(t.localPath).exists()) {
                    index.put(t.id, t);
                }
            }
        } catch (Throwable t) {
            DiagLog.e("STORE", "loadIndex failed", t);
        }
    }

    private synchronized void saveIndex() {
        try {
            JSONArray arr = new JSONArray();
            for (Track t : index.values()) {
                arr.put(t.toJson());
            }
            File tmp = new File(ctx.getFilesDir(), "offline_index.json.tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            }
            tmp.renameTo(indexFile);
        } catch (Throwable t) {
            DiagLog.e("STORE", "saveIndex failed", t);
        }
    }

    public synchronized File getOfflineFileForId(String trackId) {
        String safe = trackId.replaceAll("[^A-Za-z0-9_.-]", "_");
        return new File(offlineDir, safe + ".mp3");
    }

    public synchronized boolean isDownloaded(String trackId) {
        Track t = index.get(trackId);
        return t != null && t.localPath != null && new File(t.localPath).exists();
    }

    public synchronized String getLocalPath(String trackId) {
        Track t = index.get(trackId);
        if (t != null && t.localPath != null && new File(t.localPath).exists()) {
            return t.localPath;
        }
        return null;
    }

    public synchronized void registerDownloaded(Track track, File file, String playlistTitle) {
        Track saved = track.withLocalPath(file.getAbsolutePath(), playlistTitle);
        index.put(saved.id, saved);
        saveIndex();
    }

    public synchronized boolean deleteOfflineTrack(String trackId) {
        Track t = index.remove(trackId);
        boolean deleted = false;
        if (t != null && t.localPath != null) {
            File f = new File(t.localPath);
            if (f.exists()) deleted = f.delete();
        }
        File def = getOfflineFileForId(trackId);
        if (def.exists()) deleted = def.delete() || deleted;
        saveIndex();
        DiagLog.i("STORE", "deleteOfflineTrack id=" + trackId + " deleted=" + deleted);
        return deleted;
    }

    // ---- Stream LRU cache (speeds up online track switching & prevents 2.4GHz Wi-Fi/BT drops) ----

    public File getCacheFileForId(String trackId) {
        String safe = trackId.replaceAll("[^A-Za-z0-9_.-]", "_");
        return new File(cacheDir, safe + ".mp3");
    }

    public synchronized String getCachedPath(String trackId) {
        File f = getCacheFileForId(trackId);
        if (f.exists() && f.length() > 16_384) {
            f.setLastModified(System.currentTimeMillis());
            return f.getAbsolutePath();
        }
        return null;
    }

    public synchronized boolean promoteCacheToOffline(Track track, String playlistTitle) {
        File cached = getCacheFileForId(track.id);
        if (!cached.exists() || cached.length() <= 16_384) return false;
        File dest = getOfflineFileForId(track.id);
        if (dest.exists()) dest.delete();
        if (cached.renameTo(dest)) {
            registerDownloaded(track, dest, playlistTitle);
            DiagLog.i("STORE", "promoteCacheToOffline instant track=" + track.id);
            return true;
        }
        return false;
    }

    public synchronized void trimStreamCache(long maxBytes) {
        File[] files = cacheDir.listFiles();
        if (files == null || files.length == 0) return;
        long total = 0L;
        for (File f : files) total += f.length();
        if (total <= maxBytes) return;
        java.util.Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (File f : files) {
            if (total <= maxBytes) break;
            long len = f.length();
            if (f.delete()) total -= len;
        }
    }

    public synchronized List<Track> getAllOfflineTracks() {
        List<Track> list = new ArrayList<>();
        for (Track t : index.values()) {
            if (!BUILTIN_TEST_ID.equals(t.id) && t.localPath != null && new File(t.localPath).exists()) {
                list.add(t);
            }
        }
        // Also scan local Music/W-music folder if present (future companion / manual MP3 drop)
        File extMusic = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "W-music");
        if (extMusic.isDirectory()) {
            File[] files = extMusic.listFiles();
            if (files != null) {
                for (File f : files) {
                    String n = f.getName().toLowerCase();
                    if (f.isFile() && (n.endsWith(".mp3") || n.endsWith(".m4a") || n.endsWith(".wav") || n.endsWith(".ogg"))) {
                        String id = "local:" + f.getName();
                        if (!index.containsKey(id)) {
                            list.add(new Track(id, f.getName(), "Локальный файл", 0L,
                                    Track.SOURCE_LOCAL, f.getAbsolutePath(), "Локальные"));
                        }
                    }
                }
            }
        }
        return list;
    }

    public synchronized int deleteAllOffline() {
        int count = 0;
        for (Track t : new ArrayList<>(index.values())) {
            if (BUILTIN_TEST_ID.equals(t.id)) continue;
            if (t.localPath != null) {
                File f = new File(t.localPath);
                if (f.exists() && f.delete()) count++;
            }
            index.remove(t.id);
        }
        File[] rem = offlineDir.listFiles();
        if (rem != null) {
            for (File f : rem) {
                if (!f.getName().contains(BUILTIN_TEST_ID) && f.delete()) count++;
            }
        }
        saveIndex();
        DiagLog.i("STORE", "deleteAllOffline deleted=" + count);
        return count;
    }

    public synchronized long clearCache() {
        long freed = deleteDirContents(cacheDir);
        DiagLog.i("STORE", "clearCache freedBytes=" + freed);
        return freed;
    }

    public long getOfflineBytes() {
        return dirSize(offlineDir);
    }

    public long getCacheBytes() {
        return dirSize(cacheDir);
    }

    public long getFreeSpaceBytes() {
        try {
            StatFs sf = new StatFs(ctx.getFilesDir().getAbsolutePath());
            return sf.getAvailableBytes();
        } catch (Throwable t) {
            return 0L;
        }
    }

    /**
     * Generates a gentle 20-second stereo ambient chord loop WAV file for testing
     * background playback with screen off on Huawei Watch 3 before/without Yandex login.
     */
    public synchronized Track ensureBuiltInTestTrack() {
        File wav = new File(offlineDir, BUILTIN_TEST_ID + ".wav");
        if (!wav.exists() || wav.length() < 10000) {
            try {
                generateAmbientTestWav(wav, 20);
                DiagLog.i("STORE", "generated built-in test WAV bytes=" + wav.length());
            } catch (Throwable t) {
                DiagLog.e("STORE", "generateAmbientTestWav failed", t);
            }
        }
        return new Track(BUILTIN_TEST_ID, "Тест фона (Ambient Loop)", "W-music Diagnostic",
                20_000L, Track.SOURCE_LOCAL, wav.getAbsolutePath(), "Тест");
    }

    private static void generateAmbientTestWav(File outFile, int seconds) throws Exception {
        int sampleRate = 22050;
        int numSamples = sampleRate * seconds;
        int dataSize = numSamples * 2; // 16-bit mono
        try (FileOutputStream fos = new FileOutputStream(outFile)) {
            byte[] header = new byte[44];
            writeStr(header, 0, "RIFF");
            writeIntLE(header, 4, 36 + dataSize);
            writeStr(header, 8, "WAVE");
            writeStr(header, 12, "fmt ");
            writeIntLE(header, 16, 16);
            writeShortLE(header, 20, 1); // PCM
            writeShortLE(header, 22, 1); // mono
            writeIntLE(header, 24, sampleRate);
            writeIntLE(header, 28, sampleRate * 2);
            writeShortLE(header, 32, 2);
            writeShortLE(header, 34, 16);
            writeStr(header, 36, "data");
            writeIntLE(header, 40, dataSize);
            fos.write(header);

            // Gentle chord progression (Am -> F -> C -> G) every 5s so user clearly hears audio alive
            double[][] chords = {
                    {220.0, 261.63, 329.63},
                    {174.61, 220.0, 261.63},
                    {261.63, 329.63, 392.0},
                    {196.0, 246.94, 293.66}
            };
            byte[] chunk = new byte[4096];
            int cPos = 0;
            for (int i = 0; i < numSamples; i++) {
                double t = (double) i / sampleRate;
                int chordIdx = ((int) (t / 5.0)) % chords.length;
                double[] freqs = chords[chordIdx];
                double beatEnv = 0.7 + 0.3 * Math.sin(2.0 * Math.PI * 0.5 * t);
                double fade = 1.0;
                if (i < 2205) fade = i / 2205.0;
                else if (i > numSamples - 2205) fade = (numSamples - i) / 2205.0;
                double val = 0.0;
                for (double f : freqs) {
                    val += Math.sin(2.0 * Math.PI * f * t);
                }
                short s = (short) (val / freqs.length * 9000.0 * beatEnv * fade);
                chunk[cPos++] = (byte) (s & 0xFF);
                chunk[cPos++] = (byte) ((s >>> 8) & 0xFF);
                if (cPos == chunk.length) {
                    fos.write(chunk, 0, cPos);
                    cPos = 0;
                }
            }
            if (cPos > 0) fos.write(chunk, 0, cPos);
        }
    }

    private static void writeStr(byte[] b, int off, String s) {
        for (int i = 0; i < s.length(); i++) b[off + i] = (byte) s.charAt(i);
    }

    private static void writeIntLE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void writeShortLE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static long dirSize(File dir) {
        if (dir == null || !dir.exists()) return 0L;
        long total = 0L;
        File[] files = dir.listFiles();
        if (files == null) return 0L;
        for (File f : files) {
            total += f.isDirectory() ? dirSize(f) : f.length();
        }
        return total;
    }

    private static long deleteDirContents(File dir) {
        if (dir == null || !dir.exists()) return 0L;
        long freed = 0L;
        File[] files = dir.listFiles();
        if (files == null) return 0L;
        for (File f : files) {
            if (f.isDirectory()) {
                freed += deleteDirContents(f);
                f.delete();
            } else {
                long len = f.length();
                if (f.delete()) freed += len;
            }
        }
        return freed;
    }
}
