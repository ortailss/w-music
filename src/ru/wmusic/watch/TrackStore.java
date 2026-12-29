package ru.wmusic.watch;

import android.content.Context;
import android.os.Environment;
import android.os.StatFs;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Offline-first track & storage manager (Singleton).
 * Handles:
 * - Downloaded Yandex tracks grouped by playlist (filesDir/offline)
 * - Direct local MP3/M4A/WAV/OGG/FLAC uploads from iPhone/Android/PC (filesDir/local_music)
 * - Temporary Race-to-Idle LRU stream cache (cacheDir/stream_cache)
 */
public final class TrackStore {
    public static final String BUILTIN_TEST_ID = "builtin_bg_test_wav";
    public static final String GROUP_LOCAL = "Своя музыка";
    public static final String LOCAL_FOLDER_PREFIX = "📁 ";
    public static final String GROUP_WAVE_OFFLINE = "Волна в дорогу";
    public static final long MAX_LOCAL_UPLOAD_BYTES = 50L * 1024 * 1024;

    public static final class LocalFileEntry {
        public final String playlist; // empty string = root local_music ("Своя музыка")
        public final String name;
        public final File file;

        LocalFileEntry(String playlist, String name, File file) {
            this.playlist = playlist == null ? "" : playlist;
            this.name = name;
            this.file = file;
        }
    }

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

    public static final class OfflineGroup {
        public final String title;
        public final List<Track> tracks;
        public final long totalBytes;
        public final boolean isLocal;

        OfflineGroup(String title, List<Track> tracks, long totalBytes, boolean isLocal) {
            this.title = title;
            this.tracks = tracks;
            this.totalBytes = totalBytes;
            this.isLocal = isLocal;
        }
    }

    private final Context ctx;
    private final File offlineDir;
    private final File localDir;
    private final File cacheDir;
    private final File indexFile;
    private final Map<String, Track> index = new LinkedHashMap<>();

    public TrackStore(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.offlineDir = new File(this.ctx.getFilesDir(), "offline");
        this.localDir = new File(this.ctx.getFilesDir(), "local_music");
        this.cacheDir = new File(this.ctx.getCacheDir(), "stream_cache");
        this.indexFile = new File(this.ctx.getFilesDir(), "offline_index.json");
        if (!offlineDir.exists()) offlineDir.mkdirs();
        if (!localDir.exists()) localDir.mkdirs();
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
        String group = (playlistTitle == null || playlistTitle.trim().isEmpty()) ? "Треки" : playlistTitle.trim();
        Track saved = track.withLocalPath(file.getAbsolutePath(), group);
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

    public synchronized int deleteOfflineGroup(String groupTitle) {
        int count = 0;
        if (GROUP_LOCAL.equals(groupTitle)) {
            for (LocalFileEntry e : getLocalFileEntries()) {
                if (e.playlist.isEmpty() && e.file.delete()) count++;
            }
            DiagLog.i("STORE", "deleteLocalGroup deleted=" + count);
            return count;
        }
        if (groupTitle != null && groupTitle.startsWith(LOCAL_FOLDER_PREFIX)) {
            String plName = groupTitle.substring(LOCAL_FOLDER_PREFIX.length());
            return deleteLocalPlaylist(plName);
        }
        for (Track t : new ArrayList<>(index.values())) {
            if (BUILTIN_TEST_ID.equals(t.id)) continue;
            String g = (t.playlistTitle == null || t.playlistTitle.isEmpty()) ? "Треки" : t.playlistTitle;
            if (g.equals(groupTitle)) {
                if (t.localPath != null) {
                    File f = new File(t.localPath);
                    if (f.exists() && f.delete()) count++;
                }
                index.remove(t.id);
            }
        }
        saveIndex();
        DiagLog.i("STORE", "deleteOfflineGroup group=" + groupTitle + " deleted=" + count);
        return count;
    }

    public synchronized List<OfflineGroup> getOfflineGroups() {
        Map<String, List<Track>> grouped = new LinkedHashMap<>();
        Map<String, Long> sizes = new LinkedHashMap<>();

        for (Track t : index.values()) {
            if (BUILTIN_TEST_ID.equals(t.id) || t.localPath == null) continue;
            File f = new File(t.localPath);
            if (!f.exists()) continue;
            String g = (t.playlistTitle == null || t.playlistTitle.isEmpty()) ? "Треки" : t.playlistTitle;
            List<Track> list = grouped.get(g);
            if (list == null) {
                list = new ArrayList<>();
                grouped.put(g, list);
                sizes.put(g, 0L);
            }
            list.add(t);
            sizes.put(g, sizes.get(g) + f.length());
        }

        List<OfflineGroup> out = new ArrayList<>();
        // Local uploaded folders (each folder is its own playlist) + root "Своя музыка"
        Map<String, List<Track>> localGrouped = new LinkedHashMap<>();
        Map<String, Long> localSizes = new LinkedHashMap<>();
        for (Track lt : getLocalTracks()) {
            String g = (lt.playlistTitle == null || lt.playlistTitle.isEmpty()) ? GROUP_LOCAL : lt.playlistTitle;
            List<Track> list = localGrouped.get(g);
            if (list == null) {
                list = new ArrayList<>();
                localGrouped.put(g, list);
                localSizes.put(g, 0L);
            }
            list.add(lt);
            if (lt.localPath != null) {
                localSizes.put(g, localSizes.get(g) + new File(lt.localPath).length());
            }
        }
        for (Map.Entry<String, List<Track>> e : localGrouped.entrySet()) {
            out.add(new OfflineGroup(e.getKey(), e.getValue(), localSizes.get(e.getKey()), true));
        }
        for (Map.Entry<String, List<Track>> e : grouped.entrySet()) {
            out.add(new OfflineGroup(e.getKey(), e.getValue(), sizes.get(e.getKey()), false));
        }
        return out;
    }

    public synchronized List<Track> getAllOfflineTracks() {
        List<Track> list = new ArrayList<>();
        for (Track t : index.values()) {
            if (!BUILTIN_TEST_ID.equals(t.id) && t.localPath != null && new File(t.localPath).exists()) {
                list.add(t);
            }
        }
        list.addAll(getLocalTracks());
        return list;
    }

    // ==================== LOCAL UPLOADED MUSIC (iPhone / Android / PC) ====================

    public static boolean isAllowedAudioFilename(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".mp3") || lower.endsWith(".m4a") || lower.endsWith(".wav")
                || lower.endsWith(".ogg") || lower.endsWith(".flac") || lower.endsWith(".aac");
    }

    public static String sanitizeFilename(String raw) {
        if (raw == null) return "track.mp3";
        // Strip any path segments (defense against path traversal)
        String base = raw.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) base = base.substring(slash + 1);
        base = base.replaceAll("[\\p{Cntrl}/\\\\:*?\"<>|]", "_").trim();
        while (base.startsWith(".")) base = base.substring(1);
        if (base.isEmpty()) base = "track.mp3";
        if (base.length() > 100) {
            int dot = base.lastIndexOf('.');
            String ext = dot > 0 ? base.substring(dot) : ".mp3";
            base = base.substring(0, Math.min(90, base.length())) + ext;
        }
        return base;
    }

    public static String sanitizeFolderName(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\\', '/').trim();
        // Take only the top folder segment (1-level playlist folders only)
        while (s.startsWith("/")) s = s.substring(1);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        s = s.trim();
        if (s.equals(".") || s.equals("..")) return "";
        s = s.replace("..", "_");
        s = s.replaceAll("[\\p{Cntrl}/\\\\:*?\"<>|]", "_").trim();
        while (s.startsWith(".")) s = s.substring(1).trim();
        if (s.length() > 64) s = s.substring(0, 64).trim();
        return s;
    }

    public synchronized File saveLocalUploadedFile(String rawFilename, InputStream in, long expectedLen) throws Exception {
        return saveLocalUploadedFile("", rawFilename, in, expectedLen);
    }

    public synchronized File saveLocalUploadedFile(String rawPlaylist, String rawFilename, InputStream in, long expectedLen) throws Exception {
        String safe = sanitizeFilename(rawFilename);
        if (!isAllowedAudioFilename(safe)) {
            throw new IllegalArgumentException("Поддерживаются только MP3, M4A, AAC, WAV, OGG, FLAC");
        }
        if (expectedLen > MAX_LOCAL_UPLOAD_BYTES) {
            throw new IllegalArgumentException("Файл больше 50 МБ");
        }
        long free = getFreeSpaceBytes();
        if (free < Math.max(20L * 1024 * 1024, expectedLen + 10L * 1024 * 1024)) {
            throw new IllegalStateException("Недостаточно памяти на часах");
        }
        String safePl = sanitizeFolderName(rawPlaylist);
        String rootCanon = localDir.getCanonicalPath() + File.separator;
        File targetDir = localDir;
        if (!safePl.isEmpty()) {
            targetDir = new File(localDir, safePl);
            String subCanon = targetDir.getCanonicalPath();
            if (!subCanon.startsWith(rootCanon)) {
                throw new SecurityException("Invalid playlist folder");
            }
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                throw new IllegalStateException("Не удалось создать папку плейлиста");
            }
        }
        File dest = new File(targetDir, safe);
        // Verify canonical containment inside targetDir (and localDir)
        String dirCanon = targetDir.getCanonicalPath() + File.separator;
        if (!dest.getCanonicalPath().startsWith(dirCanon)) {
            throw new SecurityException("Invalid destination path");
        }
        File tmp = new File(targetDir, ".upload_" + System.nanoTime() + ".tmp");
        long written = 0L;
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            byte[] buf = new byte[32768];
            int r;
            while ((r = in.read(buf)) != -1) {
                written += r;
                if (written > MAX_LOCAL_UPLOAD_BYTES) {
                    throw new IllegalArgumentException("Превышен лимит 50 МБ");
                }
                fos.write(buf, 0, r);
            }
        } catch (Throwable t) {
            tmp.delete();
            throw t;
        }
        if (written < 1024) {
            tmp.delete();
            throw new IllegalArgumentException("Файл пустой или повреждён");
        }
        if (dest.exists()) dest.delete();
        if (!tmp.renameTo(dest)) {
            tmp.delete();
            throw new IllegalStateException("Не удалось сохранить файл");
        }
        DiagLog.i("LOCAL", "uploaded pl=" + safePl + " file=" + safe + " bytes=" + written);
        return dest;
    }

    public synchronized boolean deleteLocalFile(String rawPlaylist, String rawName) {
        try {
            String safePl = sanitizeFolderName(rawPlaylist);
            String safe = sanitizeFilename(rawName);
            String rootCanon = localDir.getCanonicalPath() + File.separator;
            File targetDir = safePl.isEmpty() ? localDir : new File(localDir, safePl);
            if (!safePl.isEmpty() && !targetDir.getCanonicalPath().startsWith(rootCanon)) return false;
            File target = new File(targetDir, safe);
            String dirCanon = targetDir.getCanonicalPath() + File.separator;
            if (!target.getCanonicalPath().startsWith(dirCanon)) return false;
            boolean ok = target.isFile() && target.delete();
            if (ok && !safePl.isEmpty()) cleanupIfEmptyLocalSubdir(targetDir);
            return ok;
        } catch (Throwable t) {
            return false;
        }
    }

    public synchronized boolean deleteLocalFileByName(String rawRelName) {
        if (rawRelName == null || rawRelName.isEmpty()) return false;
        int slash = rawRelName.indexOf('/');
        if (slash > 0) {
            return deleteLocalFile(rawRelName.substring(0, slash), rawRelName.substring(slash + 1));
        }
        return deleteLocalFile("", rawRelName);
    }

    public synchronized boolean deleteLocalFileByPath(String absPath) {
        if (absPath == null || absPath.isEmpty()) return false;
        try {
            File f = new File(absPath);
            String fCanon = f.getCanonicalPath();
            String localCanon = localDir.getCanonicalPath() + File.separator;
            File extMusic = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "W-music");
            String extCanon = extMusic.getCanonicalPath() + File.separator;
            if (!fCanon.startsWith(localCanon) && !fCanon.startsWith(extCanon)) {
                return false;
            }
            boolean ok = f.isFile() && f.delete();
            if (ok) cleanupIfEmptyLocalSubdir(f.getParentFile());
            return ok;
        } catch (Throwable t) {
            return false;
        }
    }

    public synchronized int deleteLocalPlaylist(String rawPlaylist) {
        int count = 0;
        try {
            String safePl = sanitizeFolderName(rawPlaylist);
            if (safePl.isEmpty()) return 0;
            File dir = new File(localDir, safePl);
            String rootCanon = localDir.getCanonicalPath() + File.separator;
            if (!dir.getCanonicalPath().startsWith(rootCanon) || !dir.isDirectory()) return 0;
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.isFile() && f.delete()) count++;
                }
            }
            dir.delete();
            DiagLog.i("LOCAL", "deleteLocalPlaylist pl=" + safePl + " deleted=" + count);
        } catch (Throwable ignored) {}
        return count;
    }

    private void cleanupIfEmptyLocalSubdir(File dir) {
        try {
            if (dir == null || !dir.isDirectory()) return;
            String rootCanon = localDir.getCanonicalPath() + File.separator;
            if (!dir.getCanonicalPath().startsWith(rootCanon)) return;
            File[] rem = dir.listFiles();
            if (rem == null || rem.length == 0) dir.delete();
        } catch (Throwable ignored) {}
    }

    public synchronized List<String> getLocalPlaylists() {
        List<String> out = new ArrayList<>();
        File[] children = localDir.listFiles();
        if (children != null) {
            Arrays.sort(children, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            for (File d : children) {
                if (d.isDirectory() && !d.getName().startsWith(".")) {
                    File[] files = d.listFiles();
                    boolean hasAudio = false;
                    if (files != null) {
                        for (File f : files) {
                            if (f.isFile() && !f.getName().startsWith(".") && isAllowedAudioFilename(f.getName())) {
                                hasAudio = true;
                                break;
                            }
                        }
                    }
                    if (hasAudio) out.add(d.getName());
                }
            }
        }
        return out;
    }

    public synchronized List<LocalFileEntry> getLocalFileEntries() {
        List<LocalFileEntry> out = new ArrayList<>();
        // 1) Playlist subfolders first (sorted by folder name, tracks sorted alphabetically inside each folder)
        File[] children = localDir.listFiles();
        if (children != null) {
            Arrays.sort(children, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            for (File d : children) {
                if (d.isDirectory() && !d.getName().startsWith(".")) {
                    List<File> subFiles = new ArrayList<>();
                    collectAudioFiles(d, subFiles);
                    subFiles.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
                    for (File f : subFiles) {
                        out.add(new LocalFileEntry(d.getName(), f.getName(), f));
                    }
                }
            }
        }
        // 2) Root local_music + external W-music files (newest first)
        List<File> rootFiles = new ArrayList<>();
        collectAudioFiles(localDir, rootFiles);
        File extMusic = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "W-music");
        collectAudioFiles(extMusic, rootFiles);
        rootFiles.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (File f : rootFiles) {
            out.add(new LocalFileEntry("", f.getName(), f));
        }
        return out;
    }

    public synchronized List<File> getLocalAudioFiles() {
        List<File> out = new ArrayList<>();
        for (LocalFileEntry e : getLocalFileEntries()) out.add(e.file);
        return out;
    }

    private static void collectAudioFiles(File dir, List<File> out) {
        if (dir == null || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isFile() && !f.getName().startsWith(".") && isAllowedAudioFilename(f.getName())) {
                out.add(f);
            }
        }
    }

    public synchronized List<Track> getLocalTracks() {
        List<Track> list = new ArrayList<>();
        for (LocalFileEntry e : getLocalFileEntries()) {
            String name = e.name;
            int dot = name.lastIndexOf('.');
            String title = dot > 0 ? name.substring(0, dot) : name;
            boolean inFolder = !e.playlist.isEmpty();
            String id = inFolder ? ("local:" + e.playlist + "/" + name) : ("local:" + name);
            String artist = inFolder ? e.playlist : "Локальный файл";
            String group = inFolder ? (LOCAL_FOLDER_PREFIX + e.playlist) : GROUP_LOCAL;
            list.add(new Track(id, title, artist, 0L,
                    Track.SOURCE_LOCAL, e.file.getAbsolutePath(), group));
        }
        return list;
    }

    // ==================== STREAM LRU CACHE ====================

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
        Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (File f : files) {
            if (total <= maxBytes) break;
            long len = f.length();
            if (f.delete()) total -= len;
        }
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
        return dirSize(offlineDir) + dirSize(localDir);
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

    public synchronized Track ensureBuiltInTestTrack() {
        File wav = new File(offlineDir, BUILTIN_TEST_ID + ".wav");
        if (!wav.exists() || wav.length() < 10000) {
            try {
                generateAmbientTestWav(wav, 20);
            } catch (Throwable t) {
                DiagLog.e("STORE", "generateAmbientTestWav failed", t);
            }
        }
        return new Track(BUILTIN_TEST_ID, "Тест фона (Ambient)", "W-Music Diagnostic",
                20_000L, Track.SOURCE_LOCAL, wav.getAbsolutePath(), "Тест");
    }

    private static void generateAmbientTestWav(File outFile, int seconds) throws Exception {
        int sampleRate = 22050;
        int numSamples = sampleRate * seconds;
        int dataSize = numSamples * 2;
        try (FileOutputStream fos = new FileOutputStream(outFile)) {
            byte[] header = new byte[44];
            writeStr(header, 0, "RIFF");
            writeIntLE(header, 4, 36 + dataSize);
            writeStr(header, 8, "WAVE");
            writeStr(header, 12, "fmt ");
            writeIntLE(header, 16, 16);
            writeShortLE(header, 20, 1);
            writeShortLE(header, 22, 1);
            writeIntLE(header, 24, sampleRate);
            writeIntLE(header, 28, sampleRate * 2);
            writeShortLE(header, 32, 2);
            writeShortLE(header, 34, 16);
            writeStr(header, 36, "data");
            writeIntLE(header, 40, dataSize);
            fos.write(header);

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
                double[] freqs = chords[((int) (t / 5.0)) % chords.length];
                double beatEnv = 0.7 + 0.3 * Math.sin(2.0 * Math.PI * 0.5 * t);
                double fade = (i < 2205) ? (i / 2205.0) : (i > numSamples - 2205 ? (numSamples - i) / 2205.0 : 1.0);
                double val = 0.0;
                for (double f : freqs) val += Math.sin(2.0 * Math.PI * f * t);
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
        for (File f : files) total += f.isDirectory() ? dirSize(f) : f.length();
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
