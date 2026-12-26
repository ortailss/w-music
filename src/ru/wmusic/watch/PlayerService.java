package ru.wmusic.watch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.BatteryManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground audio playback service hardened for Huawei Watch 3 (HarmonyOS) & Wear OS:
 * - ForegroundService (mediaPlayback) + Notification.MediaStyle
 * - MediaSession (Bluetooth headset AVRCP buttons + system media controls)
 * - AudioFocusRequest + ACTION_AUDIO_BECOMING_NOISY auto-pause
 * - PARTIAL_WAKE_LOCK + WifiLock while active
 * - 30-second diagnostic heartbeat + screen ON/OFF tracking for HarmonyOS background testing
 */
public final class PlayerService extends Service {
    public static final String ACTION_PLAY = "ru.wmusic.watch.ACTION_PLAY";
    public static final String ACTION_PAUSE = "ru.wmusic.watch.ACTION_PAUSE";
    public static final String ACTION_TOGGLE = "ru.wmusic.watch.ACTION_TOGGLE";
    public static final String ACTION_NEXT = "ru.wmusic.watch.ACTION_NEXT";
    public static final String ACTION_PREV = "ru.wmusic.watch.ACTION_PREV";

    private static final String CHANNEL_ID = "wmusic_playback";
    private static final int NOTIF_ID = 101;
    private static final long HEARTBEAT_MS = 120_000L;
    private static final long IDLE_RELEASE_MS = 180_000L; // Release MediaPlayer after 3 min paused
    private static final String PREF_STATE = "wmusic_player_state";
    private static final String KEY_LAST_TRACK_ID = "last_track_id";
    private static final String KEY_LAST_POS_MS = "last_pos_ms";

    public interface StateListener {
        void onPlayerStateChanged();
    }

    public final class LocalBinder extends Binder {
        public PlayerService getService() {
            return PlayerService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExec = Executors.newCachedThreadPool();
    private final ExecutorService precacheExec = Executors.newSingleThreadExecutor();
    private static final long STREAM_CACHE_MAX_BYTES = 35L * 1024 * 1024; // ~7-9 tracks LRU
    private volatile int playGeneration = 0;

    private MediaPlayer mp;
    private MediaSession mediaSession;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private PowerManager.WakeLock transitionLock;

    private YandexAuth auth;
    private YandexMusicApi api;
    private TrackStore store;

    private final List<Track> queue = new ArrayList<>();
    private int currentIndex = -1;
    private boolean loopSingle = false;
    private int targetKbps = 192;
    private boolean diagHeartbeatEnabled = false; // OFF by default for max battery life
    private int pendingSeekMs = 0;
    private volatile boolean isPreparing = false;
    private volatile boolean isPrepared = false;
    private volatile boolean isPlaying = false;
    private volatile boolean isOfflineCurrent = false;
    private volatile String statusText = "";
    private volatile boolean screenOn = true;
    private volatile long playStartUptimeMs = 0L;
    private StateListener listener;

    private final Runnable idleReleaseTask = () -> {
        if (!isPlaying && !isPreparing && mp != null) {
            int pos = getPositionMs();
            saveLastTrackState(getCurrentTrack(), pos);
            pendingSeekMs = pos;
            releasePlayer();
            abandonAudioFocus();
            DiagLog.i("PLAYER", "Idle 3m paused -> released MediaPlayer to save battery (saved pos=" + (pos / 1000) + "s)");
        }
    };

    private final Runnable heartbeatTask = new Runnable() {
        @Override
        public void run() {
            if (diagHeartbeatEnabled && (isPlaying || isPreparing)) {
                int posSec = getPositionMs() / 1000;
                int durSec = getDurationMs() / 1000;
                long aliveSec = (android.os.SystemClock.elapsedRealtime() - playStartUptimeMs) / 1000L;
                Track cur = getCurrentTrack();
                DiagLog.i("HEARTBEAT", "alive=" + aliveSec + "s playing=" + isPlaying
                        + " screen=" + (screenOn ? "ON" : "OFF")
                        + " offline=" + isOfflineCurrent
                        + " pos=" + posSec + "/" + durSec + "s"
                        + " bat=" + getBatteryPct() + "%"
                        + " track=" + (cur != null ? cur.id : "none"));
                mainHandler.postDelayed(this, HEARTBEAT_MS);
            }
        }
    };

    private final BroadcastReceiver sysReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String act = intent.getAction();
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(act)) {
                DiagLog.i("AUDIO", "ACTION_AUDIO_BECOMING_NOISY -> pausing playback");
                pause();
            } else if (Intent.ACTION_SCREEN_OFF.equals(act)) {
                screenOn = false;
                DiagLog.i("SYS", "SCREEN_OFF playing=" + isPlaying + " bat=" + getBatteryPct() + "%");
            } else if (Intent.ACTION_SCREEN_ON.equals(act)) {
                screenOn = true;
                DiagLog.i("SYS", "SCREEN_ON playing=" + isPlaying + " bat=" + getBatteryPct() + "%");
            }
        }
    };

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        DiagLog.i("AUDIO", "AudioFocusChange=" + change);
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            pause();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK && mp != null) {
            try { mp.setVolume(0.25f, 0.25f); } catch (Throwable ignored) {}
        } else if (change == AudioManager.AUDIOFOCUS_GAIN && mp != null) {
            try { mp.setVolume(1.0f, 1.0f); } catch (Throwable ignored) {}
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        DiagLog.init(this);
        DiagLog.i("SVC", "PlayerService onCreate");
        auth = new YandexAuth(this);
        api = new YandexMusicApi(auth);
        store = TrackStore.getInstance(this);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            screenOn = pm.isInteractive();
            // Short lock held ONLY for a few seconds during track switch; MediaPlayer manages playback lock itself
            transitionLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wmusic:transition");
            transitionLock.setReferenceCounted(false);
        }

        createNotificationChannel();
        initMediaSession();

        IntentFilter f = new IntentFilter();
        f.addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(sysReceiver, f);
    }

    private void createNotificationChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "W-music Воспроизведение", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
        }
    }

    private void initMediaSession() {
        mediaSession = new MediaSession(this, "WMusicSession");
        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        // Register manifest MediaButtonReceiver so BT headphones wake the frozen app on Play!
        Intent btnIntent = new Intent(Intent.ACTION_MEDIA_BUTTON);
        btnIntent.setComponent(new ComponentName(this, MediaButtonReceiver.class));
        PendingIntent btnPi = PendingIntent.getBroadcast(
                this, 0, btnIntent, PendingIntent.FLAG_UPDATE_CURRENT);
        mediaSession.setMediaButtonReceiver(btnPi);
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() {
                DiagLog.i("SESSION", "MediaSession onPlay");
                resume();
            }
            @Override public void onPause() {
                DiagLog.i("SESSION", "MediaSession onPause");
                pause();
            }
            @Override public void onSkipToNext() {
                DiagLog.i("SESSION", "MediaSession onSkipToNext");
                next();
            }
            @Override public void onSkipToPrevious() {
                DiagLog.i("SESSION", "MediaSession onSkipToPrevious");
                prev();
            }
            @Override public void onStop() {
                DiagLog.i("SESSION", "MediaSession onStop");
                stopPlayback();
            }
        });
        mediaSession.setActive(true);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String act = intent.getAction();
            if (ACTION_PLAY.equals(act)) {
                resume();
            } else if (ACTION_PAUSE.equals(act)) {
                pause();
            } else if (ACTION_TOGGLE.equals(act)) {
                togglePlayPause();
            } else if (ACTION_NEXT.equals(act)) {
                next();
            } else if (ACTION_PREV.equals(act)) {
                prev();
            }
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    public void setListener(StateListener l) {
        this.listener = l;
    }

    public void setTargetKbps(int kbps) {
        this.targetKbps = kbps;
    }

    public int getTargetKbps() {
        return targetKbps;
    }

    public void setDiagHeartbeatEnabled(boolean enabled) {
        this.diagHeartbeatEnabled = enabled;
        mainHandler.removeCallbacks(heartbeatTask);
        if (enabled && isPlaying) {
            mainHandler.postDelayed(heartbeatTask, HEARTBEAT_MS);
        }
    }

    public boolean isDiagHeartbeatEnabled() {
        return diagHeartbeatEnabled;
    }

    public Track getCurrentTrack() {
        if (currentIndex >= 0 && currentIndex < queue.size()) {
            return queue.get(currentIndex);
        }
        return null;
    }

    public boolean isPlaying() { return isPlaying; }
    public boolean isPreparing() { return isPreparing; }
    public boolean isOfflineCurrent() { return isOfflineCurrent; }
    public String getStatusText() { return statusText; }

    public int getPositionMs() {
        if (!isPrepared || mp == null) return 0;
        try { return mp.getCurrentPosition(); } catch (Throwable t) { return 0; }
    }

    public int getDurationMs() {
        if (!isPrepared || mp == null) return 0;
        try { return mp.getDuration(); } catch (Throwable t) { return 0; }
    }

    public void playQueue(List<Track> tracks, int startIndex, boolean loop) {
        if (tracks == null || tracks.isEmpty()) return;
        queue.clear();
        queue.addAll(tracks);
        currentIndex = Math.max(0, Math.min(startIndex, queue.size() - 1));
        loopSingle = loop;
        pendingSeekMs = 0;
        playStartUptimeMs = android.os.SystemClock.elapsedRealtime();
        startCurrent();
    }

    private void startCurrent() {
        mainHandler.removeCallbacks(idleReleaseTask);
        Track track = getCurrentTrack();
        if (track == null) return;
        saveLastTrackState(track, pendingSeekMs);

        // Promote to ForegroundService immediately
        Intent selfIntent = new Intent(this, PlayerService.class);
        startForegroundService(selfIntent);
        enterForeground(track, "Загрузка...");

        isPreparing = true;
        isPrepared = false;
        isPlaying = false;
        final int gen = ++playGeneration;
        statusText = "Подготовка...";
        acquireTransitionLock();
        notifyUi();

        final Track target = track;
        // 1) Offline downloaded file -> instant start, zero Wi-Fi!
        String local = target.localPath;
        if (local == null || !new File(local).exists()) {
            local = store.getLocalPath(target.id);
        }
        if (local != null && new File(local).exists()) {
            startMediaPlayer(target, local, true, false, gen);
            return;
        }

        // 2) Already pre-cached in stream_cache -> instant start (~50ms), zero Wi-Fi!
        String cached = store.getCachedPath(target.id);
        if (cached != null) {
            startMediaPlayer(target, cached, false, true, gen);
            return;
        }

        // 3) Online track: abortable burst-download to stream_cache with live % progress
        //    (rapid Next taps abort stale downloads in ~50ms instead of queueing them!)
        ioExec.execute(() -> {
            try {
                if (gen != playGeneration) return;
                File cacheFile = store.getCacheFileForId(target.id);
                boolean completed = api.downloadTrackToFile(target, cacheFile, targetKbps,
                        new YandexMusicApi.DownloadControl() {
                            @Override public boolean isAborted() {
                                return gen != playGeneration;
                            }
                            @Override public void onProgress(int percent) {
                                if (gen == playGeneration) {
                                    statusText = "Загрузка " + percent + "%";
                                    notifyUi();
                                }
                            }
                        });
                if (!completed || gen != playGeneration) return;
                store.trimStreamCache(STREAM_CACHE_MAX_BYTES);
                mainHandler.post(() -> startMediaPlayer(target, cacheFile.getAbsolutePath(), false, true, gen));
            } catch (Throwable t) {
                if (gen != playGeneration) return;
                DiagLog.e("PLAYER", "online fetch failed track=" + target.id, t);
                mainHandler.post(() -> {
                    if (gen != playGeneration) return;
                    isPreparing = false;
                    releaseTransitionLock();
                    statusText = "Ошибка: " + t.getMessage();
                    notifyUi();
                });
            }
        });
    }

    private void scheduleNextTrackPrecache(final int gen) {
        if (loopSingle || queue.size() <= 1) return;
        // Pre-cache up to 2 upcoming tracks so tapping Next once or twice is instant (~50ms)!
        final List<Track> upcoming = new ArrayList<>(2);
        int maxLookahead = Math.min(2, queue.size() - 1);
        for (int step = 1; step <= maxLookahead; step++) {
            Track nt = queue.get((currentIndex + step) % queue.size());
            if (nt != null && Track.SOURCE_YANDEX.equals(nt.source)
                    && store.getLocalPath(nt.id) == null
                    && store.getCachedPath(nt.id) == null) {
                upcoming.add(nt);
            }
        }
        if (upcoming.isEmpty()) return;

        // Wait 1.5s after playback starts so Bluetooth A2DP stabilizes, then pre-cache upcoming tracks
        mainHandler.postDelayed(() -> {
            if (gen != playGeneration || !isPlaying) return;
            precacheExec.execute(() -> {
                for (Track nextTrack : upcoming) {
                    if (gen != playGeneration) return;
                    if (store.getLocalPath(nextTrack.id) != null || store.getCachedPath(nextTrack.id) != null) continue;
                    try {
                        File dest = store.getCacheFileForId(nextTrack.id);
                        boolean ok = api.downloadTrackToFile(nextTrack, dest, targetKbps,
                                new YandexMusicApi.DownloadControl() {
                                    @Override public boolean isAborted() { return gen != playGeneration; }
                                    @Override public void onProgress(int percent) {}
                                });
                        if (ok) {
                            store.trimStreamCache(STREAM_CACHE_MAX_BYTES);
                            DiagLog.i("CACHE", "pre-cached upcoming track=" + nextTrack.id);
                        }
                    } catch (Throwable t) {
                        DiagLog.w("CACHE", "pre-cache skipped track=" + nextTrack.id + ": " + t.getMessage());
                    }
                }
            });
        }, 1500L);
    }

    private void startMediaPlayer(Track track, String dataSource, boolean offline, boolean fromCache, final int gen) {
        if (gen != playGeneration) return;
        releasePlayer();
        if (!requestAudioFocus()) {
            DiagLog.w("AUDIO", "AudioFocus denied");
        }
        isOfflineCurrent = offline;

        try {
            mp = new MediaPlayer();
            mp.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            mp.setLooping(loopSingle);
            mp.setDataSource(dataSource);
            mp.setOnPreparedListener(player -> {
                if (gen != playGeneration) return;
                isPreparing = false;
                isPrepared = true;
                isPlaying = true;
                statusText = offline ? "Офлайн" : (fromCache ? "Онлайн (кэш)" : "Онлайн");
                if (pendingSeekMs > 0 && pendingSeekMs < player.getDuration() - 1000) {
                    try { player.seekTo(pendingSeekMs); } catch (Throwable ignored) {}
                }
                pendingSeekMs = 0;
                player.start();
                releaseTransitionLock();
                DiagLog.i("PLAYER", "STARTED track=" + track.id + " offline=" + offline
                        + " cache=" + fromCache + " dur=" + (player.getDuration() / 1000)
                        + "s bat=" + getBatteryPct() + "%");
                updateMediaSession(track, PlaybackState.STATE_PLAYING);
                enterForeground(track, track.artist);
                mainHandler.removeCallbacks(heartbeatTask);
                if (diagHeartbeatEnabled) {
                    mainHandler.postDelayed(heartbeatTask, HEARTBEAT_MS);
                }
                if (!offline) {
                    scheduleNextTrackPrecache(gen);
                }
                notifyUi();
            });
            mp.setOnCompletionListener(player -> {
                DiagLog.i("PLAYER", "COMPLETED track=" + track.id);
                if (!loopSingle) {
                    next();
                }
            });
            mp.setOnErrorListener((player, what, extra) -> {
                DiagLog.w("PLAYER", "MediaPlayer ERROR what=" + what + " extra=" + extra + " track=" + track.id);
                isPreparing = false;
                isPrepared = false;
                isPlaying = false;
                releaseTransitionLock();
                statusText = "Ошибка плеера (" + what + "/" + extra + ")";
                notifyUi();
                return true;
            });
            mp.prepareAsync();
        } catch (Throwable t) {
            DiagLog.e("PLAYER", "startMediaPlayer failed", t);
            isPreparing = false;
            isPrepared = false;
            isPlaying = false;
            releaseTransitionLock();
            statusText = "Ошибка запуска";
            notifyUi();
        }
    }

    public void togglePlayPause() {
        if (isPlaying) pause();
        else resume();
    }

    public void pause() {
        if (mp != null && isPlaying) {
            int pos = getPositionMs();
            try { mp.pause(); } catch (Throwable ignored) {}
            isPlaying = false;
            statusText = "Пауза";
            mainHandler.removeCallbacks(heartbeatTask);
            saveLastTrackState(getCurrentTrack(), pos);
            // Release MediaPlayer after 3 min paused so native audio pipeline sleeps completely
            mainHandler.removeCallbacks(idleReleaseTask);
            mainHandler.postDelayed(idleReleaseTask, IDLE_RELEASE_MS);
            Track cur = getCurrentTrack();
            if (cur != null) {
                updateMediaSession(cur, PlaybackState.STATE_PAUSED);
                enterForeground(cur, "Пауза");
            }
            DiagLog.i("PLAYER", "PAUSED pos=" + (pos / 1000) + "s bat=" + getBatteryPct() + "%");
            notifyUi();
        }
    }

    public void resume() {
        mainHandler.removeCallbacks(idleReleaseTask);
        if (mp != null && isPrepared && !isPlaying && !isPreparing) {
            requestAudioFocus();
            try { mp.start(); } catch (Throwable ignored) {}
            isPlaying = true;
            statusText = isOfflineCurrent ? "Офлайн" : "Онлайн";
            Track cur = getCurrentTrack();
            if (cur != null) {
                updateMediaSession(cur, PlaybackState.STATE_PLAYING);
                enterForeground(cur, cur.artist);
            }
            mainHandler.removeCallbacks(heartbeatTask);
            if (diagHeartbeatEnabled) {
                mainHandler.postDelayed(heartbeatTask, HEARTBEAT_MS);
            }
            DiagLog.i("PLAYER", "RESUMED pos=" + (getPositionMs() / 1000) + "s bat=" + getBatteryPct() + "%");
            notifyUi();
        } else if (!isPreparing) {
            if (queue.isEmpty()) {
                restoreOfflineQueueIfPossible();
            }
            if (!queue.isEmpty()) {
                startCurrent();
            }
        }
    }

    private void saveLastTrackState(Track t, int posMs) {
        if (t == null) return;
        getSharedPreferences(PREF_STATE, MODE_PRIVATE).edit()
                .putString(KEY_LAST_TRACK_ID, t.id)
                .putInt(KEY_LAST_POS_MS, Math.max(0, posMs))
                .apply();
    }

    private void restoreOfflineQueueIfPossible() {
        List<Track> offline = store.getAllOfflineTracks();
        if (offline.isEmpty()) return;
        SharedPreferences sp = getSharedPreferences(PREF_STATE, MODE_PRIVATE);
        String lastId = sp.getString(KEY_LAST_TRACK_ID, "");
        int lastPos = sp.getInt(KEY_LAST_POS_MS, 0);
        int idx = 0;
        for (int i = 0; i < offline.size(); i++) {
            if (offline.get(i).id.equals(lastId)) {
                idx = i;
                break;
            }
        }
        queue.clear();
        queue.addAll(offline);
        currentIndex = idx;
        pendingSeekMs = lastPos;
        loopSingle = false;
        DiagLog.i("PLAYER", "Restored offline queue size=" + queue.size() + " idx=" + idx + " pos=" + (lastPos / 1000) + "s");
    }

    public void next() {
        if (queue.isEmpty()) return;
        currentIndex = (currentIndex + 1) % queue.size();
        startCurrent();
    }

    public void prev() {
        if (queue.isEmpty()) return;
        if (getPositionMs() > 4000 && mp != null) {
            try { mp.seekTo(0); } catch (Throwable ignored) {}
            return;
        }
        currentIndex = (currentIndex - 1 + queue.size()) % queue.size();
        startCurrent();
    }

    public void stopPlayback() {
        releasePlayer();
        releaseTransitionLock();
        abandonAudioFocus();
        isPlaying = false;
        isPreparing = false;
        statusText = "Остановлено";
        mainHandler.removeCallbacks(heartbeatTask);
        stopForeground(true);
        notifyUi();
    }

    public void adjustVolume(int delta) {
        if (audioManager == null) return;
        audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                delta > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER, 0);
    }

    public int getVolumePercent() {
        if (audioManager == null) return 50;
        int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        int max = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        return (cur * 100) / max;
    }

    private boolean requestAudioFocus() {
        if (audioManager == null) return true;
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(focusListener)
                .build();
        return audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    private void abandonAudioFocus() {
        if (audioManager != null && focusRequest != null) {
            try { audioManager.abandonAudioFocusRequest(focusRequest); } catch (Throwable ignored) {}
        }
    }

    private void acquireTransitionLock() {
        if (transitionLock != null && !transitionLock.isHeld()) {
            transitionLock.acquire(10_000L); // Auto-releases after 10s max
        }
    }

    private void releaseTransitionLock() {
        if (transitionLock != null && transitionLock.isHeld()) {
            try { transitionLock.release(); } catch (Throwable ignored) {}
        }
    }

    private void updateMediaSession(Track track, int state) {
        if (mediaSession == null) return;
        mediaSession.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, track.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, track.artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, getDurationMs())
                .build());
        mediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_STOP)
                .setState(state, getPositionMs(), isPlaying ? 1.0f : 0.0f)
                .build());
    }

    private void enterForeground(Track track, String subtitle) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT);
        Notification notif = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(track.title)
                .setContentText(subtitle)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentIntent(pi)
                .setOngoing(true)
                .setStyle(new Notification.MediaStyle().setMediaSession(mediaSession.getSessionToken()))
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    private int getBatteryPct() {
        try {
            BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
            return bm != null ? bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    private void releasePlayer() {
        isPrepared = false;
        if (mp != null) {
            try { mp.stop(); } catch (Throwable ignored) {}
            try { mp.release(); } catch (Throwable ignored) {}
            mp = null;
        }
    }

    private void notifyUi() {
        mainHandler.post(() -> {
            if (listener != null) listener.onPlayerStateChanged();
        });
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        DiagLog.w("SVC", "onTaskRemoved playing=" + isPlaying);
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        DiagLog.w("SVC", "PlayerService onDestroy playing=" + isPlaying);
        mainHandler.removeCallbacks(heartbeatTask);
        mainHandler.removeCallbacks(idleReleaseTask);
        try { unregisterReceiver(sysReceiver); } catch (Throwable ignored) {}
        releasePlayer();
        releaseTransitionLock();
        abandonAudioFocus();
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
        }
        super.onDestroy();
    }
}
