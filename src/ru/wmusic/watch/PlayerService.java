package ru.wmusic.watch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.wifi.WifiManager;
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
    private static final String CHANNEL_ID = "wmusic_playback";
    private static final int NOTIF_ID = 101;
    private static final long HEARTBEAT_MS = 30_000L;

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
    private final ExecutorService ioExec = Executors.newSingleThreadExecutor();

    private MediaPlayer mp;
    private MediaSession mediaSession;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    private YandexAuth auth;
    private YandexMusicApi api;
    private TrackStore store;

    private final List<Track> queue = new ArrayList<>();
    private int currentIndex = -1;
    private boolean loopSingle = false;
    private boolean prefer320 = false;
    private volatile boolean isPreparing = false;
    private volatile boolean isPlaying = false;
    private volatile boolean isOfflineCurrent = false;
    private volatile String statusText = "";
    private volatile boolean screenOn = true;
    private volatile long playStartUptimeMs = 0L;
    private StateListener listener;

    private final Runnable heartbeatTask = new Runnable() {
        @Override
        public void run() {
            if (isPlaying || isPreparing) {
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
                DiagLog.scheduleAutoUpload(false);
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
                DiagLog.scheduleAutoUpload(false);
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
        store = new TrackStore(this);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            screenOn = pm.isInteractive();
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wmusic:playback");
            wakeLock.setReferenceCounted(false);
        }
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm != null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "wmusic:stream");
            wifiLock.setReferenceCounted(false);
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
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    public void setListener(StateListener l) {
        this.listener = l;
    }

    public void setPrefer320(boolean prefer320) {
        this.prefer320 = prefer320;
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
        try { return mp != null ? mp.getCurrentPosition() : 0; } catch (Throwable t) { return 0; }
    }

    public int getDurationMs() {
        try { return mp != null ? mp.getDuration() : 0; } catch (Throwable t) { return 0; }
    }

    public void playQueue(List<Track> tracks, int startIndex, boolean loop) {
        if (tracks == null || tracks.isEmpty()) return;
        queue.clear();
        queue.addAll(tracks);
        currentIndex = Math.max(0, Math.min(startIndex, queue.size() - 1));
        loopSingle = loop;
        playStartUptimeMs = android.os.SystemClock.elapsedRealtime();
        startCurrent();
    }

    private void startCurrent() {
        Track track = getCurrentTrack();
        if (track == null) return;

        // Promote to ForegroundService immediately
        Intent selfIntent = new Intent(this, PlayerService.class);
        startForegroundService(selfIntent);
        enterForeground(track, "Загрузка...");

        isPreparing = true;
        isPlaying = false;
        statusText = "Подготовка...";
        acquireLocks(true);
        notifyUi();

        final Track target = track;
        ioExec.execute(() -> {
            try {
                // Prefer local offline copy if present!
                String local = target.localPath;
                if (local == null || !new File(local).exists()) {
                    local = store.getLocalPath(target.id);
                }
                final String dataSource;
                final boolean offline;
                if (local != null && new File(local).exists()) {
                    dataSource = local;
                    offline = true;
                } else {
                    dataSource = api.resolveDirectMp3Url(target.id, prefer320);
                    offline = false;
                }

                mainHandler.post(() -> startMediaPlayer(target, dataSource, offline));
            } catch (Throwable t) {
                DiagLog.e("PLAYER", "resolve failed track=" + target.id, t);
                mainHandler.post(() -> {
                    isPreparing = false;
                    statusText = "Ошибка: " + t.getMessage();
                    notifyUi();
                });
            }
        });
    }

    private void startMediaPlayer(Track track, String dataSource, boolean offline) {
        releasePlayer();
        if (!requestAudioFocus()) {
            DiagLog.w("AUDIO", "AudioFocus denied");
        }
        isOfflineCurrent = offline;
        if (offline && wifiLock != null && wifiLock.isHeld()) {
            wifiLock.release(); // Save battery when playing offline!
        }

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
                isPreparing = false;
                isPlaying = true;
                statusText = offline ? "Офлайн" : "Онлайн";
                player.start();
                DiagLog.i("PLAYER", "STARTED track=" + track.id + " offline=" + offline
                        + " dur=" + (player.getDuration() / 1000) + "s");
                updateMediaSession(track, PlaybackState.STATE_PLAYING);
                enterForeground(track, track.artist);
                mainHandler.removeCallbacks(heartbeatTask);
                mainHandler.postDelayed(heartbeatTask, HEARTBEAT_MS);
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
                isPlaying = false;
                statusText = "Ошибка плеера (" + what + "/" + extra + ")";
                DiagLog.scheduleAutoUpload(true);
                notifyUi();
                return true;
            });
            mp.prepareAsync();
        } catch (Throwable t) {
            DiagLog.e("PLAYER", "startMediaPlayer failed", t);
            isPreparing = false;
            isPlaying = false;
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
            try { mp.pause(); } catch (Throwable ignored) {}
            isPlaying = false;
            statusText = "Пауза";
            mainHandler.removeCallbacks(heartbeatTask);
            Track cur = getCurrentTrack();
            if (cur != null) {
                updateMediaSession(cur, PlaybackState.STATE_PAUSED);
                enterForeground(cur, "Пауза");
            }
            DiagLog.i("PLAYER", "PAUSED pos=" + (getPositionMs() / 1000) + "s");
            notifyUi();
        }
    }

    public void resume() {
        if (mp != null && !isPlaying && !isPreparing) {
            requestAudioFocus();
            acquireLocks(!isOfflineCurrent);
            try { mp.start(); } catch (Throwable ignored) {}
            isPlaying = true;
            statusText = isOfflineCurrent ? "Офлайн" : "Онлайн";
            Track cur = getCurrentTrack();
            if (cur != null) {
                updateMediaSession(cur, PlaybackState.STATE_PLAYING);
                enterForeground(cur, cur.artist);
            }
            mainHandler.removeCallbacks(heartbeatTask);
            mainHandler.postDelayed(heartbeatTask, HEARTBEAT_MS);
            DiagLog.i("PLAYER", "RESUMED pos=" + (getPositionMs() / 1000) + "s");
            notifyUi();
        } else if (mp == null && !queue.isEmpty()) {
            startCurrent();
        }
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
        releaseLocks();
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
        notifyUi();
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

    private void acquireLocks(boolean needWifi) {
        if (wakeLock != null && !wakeLock.isHeld()) {
            wakeLock.acquire(4 * 60 * 60 * 1000L);
        }
        if (needWifi && wifiLock != null && !wifiLock.isHeld()) {
            wifiLock.acquire();
        }
    }

    private void releaseLocks() {
        if (wakeLock != null && wakeLock.isHeld()) {
            try { wakeLock.release(); } catch (Throwable ignored) {}
        }
        if (wifiLock != null && wifiLock.isHeld()) {
            try { wifiLock.release(); } catch (Throwable ignored) {}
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
        DiagLog.scheduleAutoUpload(true);
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        DiagLog.w("SVC", "PlayerService onDestroy playing=" + isPlaying);
        DiagLog.uploadNow(null);
        mainHandler.removeCallbacks(heartbeatTask);
        try { unregisterReceiver(sysReceiver); } catch (Throwable ignored) {}
        releasePlayer();
        releaseLocks();
        abandonAudioFocus();
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
        }
        super.onDestroy();
    }
}
