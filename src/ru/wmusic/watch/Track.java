package ru.wmusic.watch;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Unified track model supporting Yandex Music, YouTube Music, Jellyfin, Subsonic/Navidrome, SoundCloud, and local files.
 */
public final class Track {
    public static final String SOURCE_YANDEX = "yandex";
    public static final String SOURCE_YTMUSIC = "ytmusic";
    public static final String SOURCE_JELLYFIN = "jellyfin";
    public static final String SOURCE_SUBSONIC = "subsonic";
    public static final String SOURCE_SOUNDCLOUD = "soundcloud";
    public static final String SOURCE_LOCAL = "local";

    public final String id;
    public final String title;
    public final String artist;
    public final long durationMs;
    public final String source;
    public final String localPath;      // non-null if local file or downloaded offline
    public final String playlistTitle;  // grouping for offline tab
    public final String extraRef;       // optional provider-specific stream ref (e.g. SoundCloud transcoding URL)

    public Track(String id, String title, String artist, long durationMs,
                 String source, String localPath, String playlistTitle) {
        this(id, title, artist, durationMs, source, localPath, playlistTitle, "");
    }

    public Track(String id, String title, String artist, long durationMs,
                 String source, String localPath, String playlistTitle, String extraRef) {
        this.id = id;
        this.title = title == null || title.isEmpty() ? "Untitled" : title;
        this.artist = artist == null || artist.isEmpty() ? "Unknown" : artist;
        this.durationMs = Math.max(0L, durationMs);
        this.source = source == null ? SOURCE_YANDEX : source;
        this.localPath = localPath;
        this.playlistTitle = playlistTitle == null ? "" : playlistTitle;
        this.extraRef = extraRef == null ? "" : extraRef;
    }

    public Track withLocalPath(String path, String plTitle) {
        return new Track(id, title, artist, durationMs, source, path,
                plTitle != null && !plTitle.isEmpty() ? plTitle : playlistTitle, extraRef);
    }

    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("title", title);
        o.put("artist", artist);
        o.put("durationMs", durationMs);
        o.put("source", source);
        if (localPath != null) o.put("localPath", localPath);
        if (playlistTitle != null) o.put("playlistTitle", playlistTitle);
        if (extraRef != null && !extraRef.isEmpty()) o.put("extraRef", extraRef);
        return o;
    }

    public static Track fromJson(JSONObject o) {
        return new Track(
                o.optString("id", ""),
                o.optString("title", "Untitled"),
                o.optString("artist", ""),
                o.optLong("durationMs", 0L),
                o.optString("source", SOURCE_YANDEX),
                o.has("localPath") ? o.optString("localPath", null) : null,
                o.optString("playlistTitle", ""),
                o.optString("extraRef", "")
        );
    }

    public static final class Playlist {
        public final String kind;
        public final String title;
        public final int trackCount;
        public final boolean isLikes;

        public Playlist(String kind, String title, int trackCount, boolean isLikes) {
            this.kind = kind;
            this.title = title;
            this.trackCount = trackCount;
            this.isLikes = isLikes;
        }
    }
}
