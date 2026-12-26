package ru.wmusic.watch;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * W-music v1.0 Watch UI — purpose-built for round 466x466 AMOLED screens (Huawei Watch 3/4 & Wear OS).
 * - Offline-first grouped playlists + full ForegroundService background downloads
 * - My Wave with mood presets, infinite playback & finger-drag wheel count picker for offline Wave
 * - Wi-Fi QR local music uploader (iPhone, Android, Windows, macOS, Linux)
 * - Circular bezel progress arc, unified vector icons, rotary crown volume & scroll, swipe-back
 */
public final class MainActivity extends Activity implements PlayerService.StateListener {

    private enum Screen { HOME, SERVICES, OFFLINE, OFFLINE_GROUP, PLAYLISTS, TRACKS, WAVE, WIFI_UPLOAD, PLAYER, QR_AUTH, STORAGE }

    private static final String PREF_PROVIDER = "wmusic_provider";
    private static final String KEY_ACTIVE_SVC = "active_service"; // yandex / subsonic / soundcloud / offline

    private static final int C_BG = 0xFF000000;
    private static final int C_CARD = 0xFF1A1D24;
    private static final int C_ACCENT = 0xFF2EE58C;
    private static final int C_ACCENT_DARK = 0xFF103826;
    private static final int C_YELLOW = 0xFFFFCC00;
    private static final int C_TEXT = 0xFFFFFFFF;
    private static final int C_MUTED = 0xFFD0DAE8; // Crisp high-contrast silver for small AMOLED watch text
    private static final int C_DANGER = 0xFF5C1E26;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService netExec = Executors.newCachedThreadPool();

    private YandexAuth auth;
    private YandexMusicApi api;
    private SubsonicApi subsonic;
    private SoundCloudApi soundCloud;
    private TrackStore store;
    private PlayerService player;
    private boolean bound = false;
    private String activeService = Track.SOURCE_YANDEX;

    private FrameLayout root;
    private Screen currentScreen = Screen.HOME;
    private final List<Screen> backStack = new ArrayList<>();

    // Cached UI state
    private List<Track.Playlist> cachedPlaylists = new ArrayList<>();
    private List<Track> currentTrackList = new ArrayList<>();
    private String currentListTitle = "";
    private TrackStore.OfflineGroup currentOfflineGroup = null;
    private int targetKbps = 192; // 128 / 192 / 320

    // Wave offline count wheel state (5..100, step 5)
    private int waveOfflineCount = 20;
    private String selectedWaveMoodSeed = null;
    private String selectedWaveMoodLabel = "Обычная";

    // Local Wi-Fi companion server
    private LocalUploadServer uploadServer;
    private TextView uploadStatusView;
    private String wifiCompanionMode = "upload"; // upload / subsonic / soundcloud

    // QR polling state
    private volatile boolean qrCancelled = false;
    private boolean qrDeviceMode = false;

    // Watch left-to-right swipe-back gesture state
    private float swipeDownX = 0f;
    private float swipeDownY = 0f;
    private boolean swipeTracking = false;
    private boolean swipeTriggered = false;

    // Smooth crown volume accumulator & live player views (no screen rebuild!)
    private float crownVolAccum = 0f;
    private String renderedPlayerTrackId = null;
    private final Set<String> likedTrackIds = Collections.synchronizedSet(new HashSet<>());
    private boolean likesSynced = false;
    private UpdateManager.CheckResult cachedUpdate = null;
    private int pendingStorageScrollY = -1;

    private ArcProgressView playerArcView;
    private TextView playerTitleView;
    private TextView playerArtistView;
    private TextView playerStatusTimeView;
    private VectorIconBtn playerPlayBtn;
    private LinearLayout playerActionsRow;
    private VectorIconBtn playerDislikeBtn;
    private VectorIconBtn playerDownloadBtn;
    private VectorIconBtn playerLikeBtn;
    private TextView playerVolView;
    private TextView playerModeChip;

    // Live download banner reference on HOME/TRACKS/WAVE so we update in-place without scrolling to top
    private TextView liveDownloadSubView;

    private final Runnable playerTicker = new Runnable() {
        @Override
        public void run() {
            if (currentScreen == Screen.PLAYER && player != null) {
                updatePlayerLiveViews();
                ui.postDelayed(this, 1000L);
            }
        }
    };

    private final ServiceConnection svcConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            player = ((PlayerService.LocalBinder) service).getService();
            player.setListener(MainActivity.this);
            player.setTargetKbps(targetKbps);
            bound = true;
            if (currentScreen == Screen.HOME || currentScreen == Screen.PLAYER) {
                render();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
            player = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        L10n.init(this);
        DiagLog.init(this);
        DiagLog.i("UI", "MainActivity onCreate v1.1.0");

        auth = new YandexAuth(this);
        api = new YandexMusicApi(auth);
        subsonic = new SubsonicApi(this);
        soundCloud = new SoundCloudApi(this);
        store = TrackStore.getInstance(this);
        activeService = getSharedPreferences(PREF_PROVIDER, MODE_PRIVATE)
                .getString(KEY_ACTIVE_SVC, Track.SOURCE_YANDEX);

        root = new FrameLayout(this);
        root.setBackgroundColor(C_BG);
        setContentView(root);

        bindService(new Intent(this, PlayerService.class), svcConn, Context.BIND_AUTO_CREATE);

        if (auth.isLoggedIn()) {
            syncLikedIdsInBackground();
        }
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (currentScreen == Screen.PLAYER) {
            ui.removeCallbacks(playerTicker);
            ui.post(playerTicker);
        }
        DiagLog.scheduleAutoUpload(false);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(playerTicker);
    }

    @Override
    protected void onDestroy() {
        qrCancelled = true;
        stopUploadServer();
        ui.removeCallbacks(playerTicker);
        if (bound) {
            if (player != null) player.setListener(null);
            unbindService(svcConn);
            bound = false;
        }
        super.onDestroy();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (ev != null) {
            int act = ev.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                swipeDownX = ev.getX();
                swipeDownY = ev.getY();
                swipeTracking = true;
                swipeTriggered = false;
            } else if (act == MotionEvent.ACTION_MOVE && swipeTracking && !swipeTriggered) {
                float dx = ev.getX() - swipeDownX;
                float dy = Math.abs(ev.getY() - swipeDownY);
                if (dy > dp(24) && dy > dx) {
                    swipeTracking = false;
                } else if (dx > dp(46) && dx > dy * 1.6f) {
                    swipeTriggered = true;
                    swipeTracking = false;
                    MotionEvent cancel = MotionEvent.obtain(ev);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    super.dispatchTouchEvent(cancel);
                    cancel.recycle();
                    onBackPressed();
                    return true;
                }
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                boolean consumed = swipeTriggered;
                swipeTracking = false;
                swipeTriggered = false;
                if (consumed) return true;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public void onBackPressed() {
        qrCancelled = true;
        stopUploadServer();
        restoreNormalScreen();
        if (!backStack.isEmpty()) {
            currentScreen = backStack.remove(backStack.size() - 1);
            render();
        } else if (currentScreen != Screen.HOME) {
            currentScreen = Screen.HOME;
            render();
        } else {
            moveTaskToBack(true);
        }
    }

    @Override
    public void onPlayerStateChanged() {
        if (currentScreen == Screen.PLAYER) {
            Track cur = player != null ? player.getCurrentTrack() : null;
            String id = cur != null ? cur.id : "";
            if (renderedPlayerTrackId == null) {
                render();
            } else {
                if (!id.equals(renderedPlayerTrackId) && cur != null) {
                    renderedPlayerTrackId = id;
                    if (playerTitleView != null) playerTitleView.setText(cur.title);
                    if (playerArtistView != null) playerArtistView.setText(cur.artist);
                    updatePlayerActionButtons(cur);
                }
                updatePlayerLiveViews();
            }
        } else if (liveDownloadSubView != null && player != null && player.isBatchDownloading()) {
            liveDownloadSubView.setText(player.getBatchStatusText());
        } else if (currentScreen == Screen.HOME) {
            render();
        }
    }

    private void navigateTo(Screen next) {
        qrCancelled = true;
        if (currentScreen == Screen.WIFI_UPLOAD && next != Screen.WIFI_UPLOAD) {
            stopUploadServer();
        }
        restoreNormalScreen();
        if (currentScreen != next) {
            backStack.add(currentScreen);
            currentScreen = next;
        }
        render();
    }

    private void render() {
        ui.removeCallbacks(playerTicker);
        liveDownloadSubView = null;
        root.removeAllViews();
        switch (currentScreen) {
            case HOME: renderHome(); break;
            case SERVICES: renderServices(); break;
            case OFFLINE: renderOffline(); break;
            case OFFLINE_GROUP: renderOfflineGroup(); break;
            case PLAYLISTS: renderPlaylists(); break;
            case TRACKS: renderTracks(); break;
            case WAVE: renderWave(); break;
            case WIFI_UPLOAD: renderWifiUpload(); break;
            case PLAYER: renderPlayer(); break;
            case QR_AUTH: renderQrAuth(); break;
            case STORAGE: renderStorage(); break;
        }
    }

    private void syncLikedIdsInBackground() {
        if (likesSynced || !auth.isLoggedIn()) return;
        netExec.execute(() -> {
            try {
                Set<String> ids = api.fetchLikedTrackIds();
                likedTrackIds.clear();
                likedTrackIds.addAll(ids);
                likesSynced = true;
                ui.post(() -> {
                    if (currentScreen == Screen.PLAYER && player != null) {
                        updatePlayerActionButtons(player.getCurrentTrack());
                    }
                });
            } catch (Throwable t) {
                DiagLog.w("API", "syncLikedIds skipped: " + t.getMessage());
            }
        });
    }

    // ==================== 1. HOME (OFFLINE-FIRST) ====================

    private void renderHome() {
        ScrollView sv = makeRoundScroll();
        LinearLayout col = makeCol();
        sv.addView(col);

        col.addView(makeHeader("W-music"));

        if (player != null && player.getCurrentTrack() != null) {
            Track cur = player.getCurrentTrack();
            String icon = player.isPlaying() ? "▶ " : "⏸ ";
            col.addView(makePill(icon + cur.title,
                    cur.artist + " • " + player.getStatusText(),
                    C_ACCENT_DARK, C_ACCENT, v -> navigateTo(Screen.PLAYER)));
        }

        if (player != null && player.isBatchDownloading()) {
            LinearLayout dlBanner = (LinearLayout) makePill(L10n.t("downloading_tap"),
                    player.getBatchStatusText(), 0xFF1F2A38, C_YELLOW, v -> {
                        if (player != null) player.cancelBatchDownload();
                    });
            liveDownloadSubView = (TextView) dlBanner.getChildAt(1);
            col.addView(dlBanner);
        }

        // 1) OFFLINE FIRST!
        List<TrackStore.OfflineGroup> groups = store.getOfflineGroups();
        int totalOff = 0;
        for (TrackStore.OfflineGroup g : groups) totalOff += g.tracks.size();
        long offMb = store.getOfflineBytes() / (1024 * 1024);
        col.addView(makePill("📥 " + L10n.t("downloaded"),
                L10n.tf("tracks_mb_offline", totalOff, offMb),
                C_ACCENT_DARK, C_TEXT, v -> navigateTo(Screen.OFFLINE)));

        // 2) Active streaming service controls
        if (Track.SOURCE_YANDEX.equals(activeService)) {
            if (auth.isLoggedIn()) {
                String sub = auth.getLogin().isEmpty() ? L10n.t("likes_and_pls") : auth.getLogin();
                col.addView(makePill("🎵 " + L10n.t("playlists"), sub, C_CARD, C_TEXT, v -> openPlaylists()));
                col.addView(makePill("🌊 " + L10n.t("my_wave"), L10n.t("wave_sub"), C_CARD, C_YELLOW, v -> navigateTo(Screen.WAVE)));
            } else {
                col.addView(makePill("🔐 " + L10n.t("login_qr"), L10n.t("login_yandex_sub"), 0xFF2B240D, C_YELLOW, v -> {
                    qrDeviceMode = false;
                    navigateTo(Screen.QR_AUTH);
                }));
            }
        } else if (Track.SOURCE_SUBSONIC.equals(activeService)) {
            if (subsonic.isConfigured()) {
                col.addView(makePill("🎵 " + L10n.t("playlists"), subsonic.getUsername() + " • Navidrome", C_CARD, C_TEXT, v -> openPlaylists()));
                col.addView(makePill(L10n.t("random_mix"), "Subsonic / Navidrome", C_CARD, C_YELLOW, v -> launchSubsonicRandom()));
            } else {
                col.addView(makePill("🌐 Navidrome / Subsonic", L10n.t("connect_via_qr"), 0xFF2B240D, C_YELLOW, v -> {
                    wifiCompanionMode = "subsonic";
                    navigateTo(Screen.WIFI_UPLOAD);
                }));
            }
        } else if (Track.SOURCE_SOUNDCLOUD.equals(activeService)) {
            if (soundCloud.isConfigured()) {
                col.addView(makePill("☁ " + L10n.t("playlists"), soundCloud.getUsername() + " • SoundCloud", C_CARD, C_TEXT, v -> openPlaylists()));
            } else {
                col.addView(makePill("☁ SoundCloud", L10n.t("connect_via_qr"), 0xFF2B240D, C_YELLOW, v -> {
                    wifiCompanionMode = "soundcloud";
                    navigateTo(Screen.WIFI_UPLOAD);
                }));
            }
        }

        // 3) Upload own MP3 / Wi-Fi Companion
        col.addView(makePill("📲 " + L10n.t("upload_mp3"), L10n.t("upload_mp3_sub"),
                C_CARD, C_TEXT, v -> {
                    wifiCompanionMode = "upload";
                    navigateTo(Screen.WIFI_UPLOAD);
                }));

        // 4) Switch music service
        col.addView(makePill("⇄ " + L10n.t("services"), activeServiceLabel(),
                C_CARD, C_TEXT, v -> navigateTo(Screen.SERVICES)));

        // 5) Memory, language & settings
        long freeMb = store.getFreeSpaceBytes() / (1024 * 1024);
        col.addView(makePill("⚙ " + L10n.t("settings"),
                L10n.tf("free_mb", freeMb) + " • " + L10n.getCurrentLabel(),
                C_CARD, C_MUTED, v -> navigateTo(Screen.STORAGE)));

        root.addView(sv);
        enableCrownScroll(sv);
    }

    private String activeServiceLabel() {
        if (Track.SOURCE_SUBSONIC.equals(activeService)) return L10n.t("svc_subsonic");
        if (Track.SOURCE_SOUNDCLOUD.equals(activeService)) return L10n.t("svc_soundcloud");
        if (Track.SOURCE_LOCAL.equals(activeService)) return L10n.t("svc_offline");
        return L10n.t("svc_yandex");
    }

    private void setActiveService(String svc) {
        activeService = svc;
        cachedPlaylists = new ArrayList<>();
        getSharedPreferences(PREF_PROVIDER, MODE_PRIVATE).edit().putString(KEY_ACTIVE_SVC, svc).apply();
    }

    private void renderServices() {
        ScrollView sv = makeRoundScroll();
        LinearLayout col = makeCol();
        sv.addView(col);

        col.addView(makeHeader(L10n.t("svc_choose")));
        String[][] svcs = {
                {Track.SOURCE_YANDEX, "🎵 " + L10n.t("svc_yandex"), auth.isLoggedIn() ? ("✓ " + auth.getLogin()) : L10n.t("login_qr")},
                {Track.SOURCE_SUBSONIC, "🌐 " + L10n.t("svc_subsonic"), subsonic.isConfigured() ? ("✓ " + subsonic.getUsername()) : L10n.t("connect_via_qr")},
                {Track.SOURCE_SOUNDCLOUD, "☁ " + L10n.t("svc_soundcloud"), soundCloud.isConfigured() ? ("✓ " + soundCloud.getUsername()) : L10n.t("connect_via_qr")},
                {Track.SOURCE_LOCAL, "📁 " + L10n.t("svc_offline"), L10n.t("upload_mp3_sub")}
        };
        for (final String[] s : svcs) {
            boolean cur = s[0].equals(activeService);
            col.addView(makePill(s[1], s[2], cur ? C_ACCENT_DARK : C_CARD, cur ? C_ACCENT : C_TEXT, v -> {
                setActiveService(s[0]);
                toast(s[1]);
                onBackPressed();
            }));
        }
        col.addView(makeSmallBtn(L10n.t("back"), C_CARD, v -> onBackPressed()));
        root.addView(sv);
        enableCrownScroll(sv);
    }

    private void launchSubsonicRandom() {
        toast("Navidrome Mix...");
        netExec.execute(() -> {
            try {
                List<Track> tracks = subsonic.fetchRandomSongs(30);
                if (tracks.isEmpty()) throw new Exception("No songs returned");
                ui.post(() -> {
                    if (player != null) {
                        player.playQueue(tracks, 0, false);
                        navigateTo(Screen.PLAYER);
                    }
                });
            } catch (Throwable t) {
                DiagLog.e("SUBSONIC", "random mix failed", t);
                ui.post(() -> toast("Error: " + t.getMessage()));
            }
        });
    }

    // ==================== 2. OFFLINE (GROUPED BY PLAYLIST) ====================

    private void renderOffline() {
        ScrollView sv = makeRoundScroll();
        LinearLayout col = makeCol();
        sv.addView(col);

        col.addView(makeHeader("Скачанное"));
        List<TrackStore.OfflineGroup> groups = store.getOfflineGroups();
        List<Track> all = store.getAllOfflineTracks();

        if (all.isEmpty()) {
            col.addView(makeMutedNote("Пока пусто.\nСкачайте плейлист, «Волну в дорогу» или закиньте свои MP3 по Wi-Fi."));
            col.addView(makePill("📲 Закинуть свои MP3", "С iPhone / Android / ПК",
                    C_ACCENT_DARK, C_ACCENT, v -> navigateTo(Screen.WIFI_UPLOAD)));
        } else {
            col.addView(makePill("▶ Играть всё (" + all.size() + ")",
                    "Все офлайн-треки подряд",
                    C_ACCENT_DARK, C_ACCENT, v -> {
                        if (player != null) {
                            player.setShuffleEnabled(false);
                            player.playQueue(all, 0, false);
                            navigateTo(Screen.PLAYER);
                        }
                    }));
            col.addView(makeSmallBtn("🔀 Перемешать всё", C_CARD, v -> {
                if (player != null) {
                    player.setShuffleEnabled(true);
                    player.playQueue(all, new java.util.Random().nextInt(all.size()), false);
                    navigateTo(Screen.PLAYER);
                }
            }));

            for (final TrackStore.OfflineGroup g : groups) {
                long mb = Math.max(1L, g.totalBytes / (1024 * 1024));
                String icon = g.isLocal ? "📁 " : (TrackStore.GROUP_WAVE_OFFLINE.equals(g.title) ? "🌊 " : "♫ ");
                col.addView(makePill(icon + g.title,
                        g.tracks.size() + " треков • " + mb + " МБ",
                        C_CARD, C_TEXT, v -> {
                            currentOfflineGroup = g;
                            navigateTo(Screen.OFFLINE_GROUP);
                        }));
            }
        }
        col.addView(makeSmallBtn("← Назад", C_CARD, v -> onBackPressed()));
        root.addView(sv);
        enableCrownScroll(sv);
    }

    private void renderOfflineGroup() {
        if (currentOfflineGroup == null) {
            onBackPressed();
            return;
        }
        // Refresh group from store in case tracks were deleted
        TrackStore.OfflineGroup fresh = null;
        for (TrackStore.OfflineGroup g : store.getOfflineGroups()) {
            if (g.title.equals(currentOfflineGroup.title)) {
                fresh = g;
                break;
            }
        }
        if (fresh == null || fresh.tracks.isEmpty()) {
            onBackPressed();
            return;
        }
        currentOfflineGroup = fresh;
        final List<Track> tracks = fresh.tracks;
        final String title = fresh.title;

        ScrollView sv = makeRoundScroll();
        LinearLayout col = makeCol();
        sv.addView(col);

        col.addView(makeHeader(title));
        col.addView(makePill("▶ Играть (" + tracks.size() + ")",
                "Полностью без интернета",
                C_ACCENT_DARK, C_ACCENT, v -> {
                    if (player != null) {
                        player.setShuffleEnabled(false);
                        player.playQueue(tracks, 0, false);
                        navigateTo(Screen.PLAYER);
                    }
                }));
        col.addView(makeSmallBtn("🔀 Перемешать", C_CARD, v -> {
            if (player != null) {
                player.setShuffleEnabled(true);
                player.playQueue(tracks, new java.util.Random().nextInt(tracks.size()), false);
                navigateTo(Screen.PLAYER);
            }
        }));

        for (int i = 0; i < tracks.size(); i++) {
            final int idx = i;
            Track t = tracks.get(i);
            col.addView(makePill(t.title, t.artist, C_CARD, C_TEXT, v -> {
                if (player != null) {
                    player.playQueue(tracks, idx, false);
                    navigateTo(Screen.PLAYER);
                }
            }));
        }

        col.addView(makeSmallBtn("🗑 Удалить плейлист из памяти", C_DANGER, v -> {
            int n = store.deleteOfflineGroup(title);
            toast("Удалено треков: " + n);
            onBackPressed();
        }));
        col.addView(makeSmallBtn("← Назад", C_CARD, v -> onBackPressed()));
        root.addView(sv);
        enableCrownScroll(sv);
    }

    // ==================== 3. PLAYLISTS & TRACKS ====================

    private void openPlaylists() {
        navigateTo(Screen.PLAYLISTS);
        if (cachedPlaylists.isEmpty()) reloadPlaylists();
    }

    private void reloadPlaylists() {
        netExec.execute(() -> {
            try {
                if (Track.SOURCE_SUBSONIC.equals(activeService)) {
                    cachedPlaylists = subsonic.fetchPlaylists();
                } else if (Track.SOURCE_SOUNDCLOUD.equals(activeService)) {
                    cachedPlaylists = soundCloud.fetchPlaylists();
                } else {
                    if (auth.getUid().isEmpty()) api.fetchAccountStatus();
                    cachedPlaylists = api.fetchPlaylists();
                }
                ui.post(() -> { if (currentScreen == Screen.PLAYLISTS) render(); });
            } catch (Throwable t) {
                DiagLog.e("UI", "reloadPlaylists failed", t);
                ui.post(() -> toast("Error: " + t.getMessage()));
            }
        });
    }

    private void renderPlaylists() {
        ScrollView sv = makeRoundScroll();
        LinearLayout col = makeCol();
        sv.addView(col);

        col.addView(makeHeader("Плейлисты"));
        if (cachedPlaylists.isEmpty()) {
            col.addView(makeSpinnerRow("Загрузка плейлистов..."));
        } else {
            for (Track.Playlist p : cachedPlaylists) {
                String sub = p.trackCount >= 0 ? (p.trackCount + " треков") : "Коллекция";
                col.addView(makePill((p.isLikes ? "♥ " : "♫ ") + p.title, sub, C_CARD, C_TEXT,
                        v -> openPlaylistTracks(p)));
            }
        }
        col.addView(makeSmallBtn("↻ Обновить", C_CARD, v -> {
            cachedPlaylists = new ArrayList<>();
            render();
            reloadPlaylists();
        }));
        col.addView(makeSmallBtn("← Назад", C_CARD, v -> onBackPressed()));
        root.addView(sv);
        enableCrownScroll(sv);
    }

    private void openPlaylistTracks(Track.Playlist p) {
        currentListTitle = p.title;
        currentTrackList = new ArrayList<>();
        navigateTo(Screen.TRACKS);
        netExec.execute(() -> {
            try {
                List<Track> list;
                if (Track.SOURCE_SUBSONIC.equals(activeService)) {
                    list = subsonic.fetchPlaylistTracks(p.kind, p.title);
                } else if (Track.SOURCE_SOUNDCLOUD.equals(activeService)) {
                    list = soundCloud.fetchPlaylistTracks(p.kind, p.title);
                } else {
                    list = p.isLikes
                            ? api.fetchLikesTracks(500)
                            : api.fetchPlaylistTracks(p.kind, p.title, 500);
                }
                currentTrackList = list;
                ui.post(() -> { if (currentScreen == Screen.TRACKS) render(); });
            } catch (Throwable t) {
                DiagLog.e("UI", "openPlaylistTracks failed", t);
                ui.post(() -> toast("Error: " + t.getMessage()));
            }
        });
    }

    private void renderTracks() {
        ScrollView sv = makeRoundScroll();
        LinearLayout col = makeCol();
        sv.addView(col);

        col.addView(makeHeader(currentListTitle));
        if (currentTrackList.isEmpty()) {
            col.addView(makeSpinnerRow("Загрузка треков..."));
        } else {
            boolean busy = player != null && player.isBatchDownloading();
            if (busy) {
                LinearLayout dlPill = (LinearLayout) makePill("✕ Отменить скачивание",
                        player.getBatchStatusText(), C_DANGER, C_YELLOW, v -> {
                            if (player != null) player.cancelBatchDownload();
                        });
                liveDownloadSubView = (TextView) dlPill.getChildAt(1);
                col.addView(dlPill);
            } else {
                long estMb = Math.max(1L, (currentTrackList.size() * (targetKbps == 128 ? 3L : (targetKbps == 320 ? 7L : 4L))));
                col.addView(makePill("⬇ Скачать весь (" + currentTrackList.size() + ")",
                        "MP3 " + targetKbps + " kbps • ~" + estMb + " МБ (в фоне)",
                        C_ACCENT_DARK, C_ACCENT, v -> {
                            if (player != null) {
                                player.startBatchDownload(currentTrackList, currentListTitle);
                                toast("Скачивание запущено в фоне");
                                render();
                            }
                        }));
            }

            col.addView(makeSmallBtn("🔀 Перемешать плейлист", C_CARD, v -> {
                if (player != null) {
                    player.setShuffleEnabled(true);
                    player.playQueue(currentTrackList, new java.util.Random().nextInt(currentTrackList.size()), false);
                    navigateTo(Screen.PLAYER);
                }
            }));

            for (int i = 0; i < currentTrackList.size(); i++) {
                final int idx = i;
                Track t = currentTrackList.get(i);
                boolean dl = store.isDownloaded(t.id);
                col.addView(makePill((dl ? "✓ " : "") + t.title, t.artist, C_CARD, C_TEXT, v -> {
                    if (player != null) {
                        player.setShuffleEnabled(false);
                        player.playQueue(currentTrackList, idx, false);
                        navigateTo(Screen.PLAYER);
                    }
                }));
            }
        }
        col.addView(makeSmallBtn("← Назад", C_CARD, v -> onBackPressed()));
        root.addView(sv);
        enableCrownScroll(sv);
    }

    // ==================== 4. MY WAVE + OFFLINE COUNT WHEEL ====================

    private void renderWave() {
        final ScrollView sv = makeRoundScroll();
        LinearLayout col = makeCol();
        sv.addView(col);

        col.addView(makeHeader("Моя волна"));

        // Mood presets
        final String[][] moods = {
                {"🌊 Обычная", null},
                {"🏃 Бодрое / Бег", "setting:moodEnergy:active"},
                {"✨ Весёлое", "setting:moodEnergy:fun"},
                {"🌙 Спокойное", "setting:moodEnergy:calm"},
                {"🌧 Грустное", "setting:moodEnergy:sad"}
        };

        for (final String[] m : moods) {
            boolean active = (selectedWaveMoodSeed == null && m[1] == null)
                    || (selectedWaveMoodSeed != null && selectedWaveMoodSeed.equals(m[1]));
            col.addView(makePill(m[0], active ? "Выбрано • нажмите для запуска" : "Запустить поток",
                    active ? C_ACCENT_DARK : C_CARD, active ? C_ACCENT : C_TEXT, v -> {
                        selectedWaveMoodLabel = m[0];
                        selectedWaveMoodSeed = m[1];
                        launchMyWave(m[1]);
                    }));
        }

        // ---- "Волна в дорогу" with finger-drag vertical wheel picker! ----
        col.addView(makeMutedNote("— Волна в дорогу (офлайн) —"));

        LinearLayout wheelCard = new LinearLayout(this);
        wheelCard.setOrientation(LinearLayout.VERTICAL);
        wheelCard.setGravity(Gravity.CENTER);
        GradientDrawable wbg = new GradientDrawable();
        wbg.setColor(0xFF131B24);
        wbg.setCornerRadius(dp(18));
        wbg.setStroke(dp(1), 0x442EE58C);
        wheelCard.setBackground(wbg);
        wheelCard.setPadding(dp(12), dp(8), dp(12), dp(10));
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wlp.setMargins(0, dp(4), 0, dp(6));
        wheelCard.setLayoutParams(wlp);

        TextView hintTv = new TextView(this);
        hintTv.setText("▲  проведите вверх/вниз  ▼");
        hintTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        hintTv.setTextColor(C_MUTED);
        hintTv.setGravity(Gravity.CENTER);
        wheelCard.addView(hintTv);

        final TextView numTv = new TextView(this);
        numTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
        numTv.setTypeface(null, Typeface.BOLD);
        numTv.setTextColor(C_ACCENT);
        numTv.setGravity(Gravity.CENTER);
        numTv.setPadding(dp(16), dp(2), dp(16), dp(2));
        wheelCard.addView(numTv);

        final TextView estTv = new TextView(this);
        estTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        estTv.setTextColor(C_MUTED);
        estTv.setGravity(Gravity.CENTER);
        wheelCard.addView(estTv);

        final Runnable updateWheelLabels = () -> {
            numTv.setText(String.valueOf(waveOfflineCount));
            int mbPerTrack = targetKbps == 128 ? 3 : (targetKbps == 320 ? 7 : 4);
            estTv.setText(waveOfflineCount + " треков • ~" + (waveOfflineCount * mbPerTrack) + " МБ");
        };
        updateWheelLabels.run();

        // Vertical finger-drag wheel right on the card!
        final float[] dragAnchorY = {0f};
        wheelCard.setOnTouchListener((v, ev) -> {
            int act = ev.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                dragAnchorY[0] = ev.getY();
                v.getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            } else if (act == MotionEvent.ACTION_MOVE) {
                float dy = ev.getY() - dragAnchorY[0];
                int stepPx = dp(18);
                if (Math.abs(dy) >= stepPx) {
                    int steps = (int) (-dy / stepPx); // drag UP = increase, drag DOWN = decrease
                    dragAnchorY[0] = ev.getY();
                    int next = Math.max(5, Math.min(100, waveOfflineCount + steps * 5));
                    if (next != waveOfflineCount) {
                        waveOfflineCount = next;
                        updateWheelLabels.run();
                    }
                }
                return true;
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                v.getParent().requestDisallowInterceptTouchEvent(false);
                // Short tap on upper half = +5, lower half = -5
                if (act == MotionEvent.ACTION_UP && Math.abs(ev.getY() - dragAnchorY[0]) < dp(8)) {
                    int delta = (ev.getY() < v.getHeight() * 0.5f) ? 5 : -5;
                    waveOfflineCount = Math.max(5, Math.min(100, waveOfflineCount + delta));
                    updateWheelLabels.run();
                }
                return true;
            }
            return false;
        });
        col.addView(wheelCard);

        boolean busy = player != null && player.isBatchDownloading();
        if (busy) {
            LinearLayout dlPill = (LinearLayout) makePill("✕ Отменить скачивание",
                    player.getBatchStatusText(), C_DANGER, C_YELLOW, v -> {
                        if (player != null) player.cancelBatchDownload();
                    });
            liveDownloadSubView = (TextView) dlPill.getChildAt(1);
            col.addView(dlPill);
        } else {
            col.addView(makePill("⬇ Скачать Волну в дорогу",
                    selectedWaveMoodLabel + " • " + targetKbps + " kbps",
                    C_ACCENT_DARK, C_ACCENT, v -> {
                        if (player != null) {
                            player.startWaveOfflineDownload(waveOfflineCount, selectedWaveMoodSeed);
                            toast("Качаем " + waveOfflineCount + " треков Волны...");
                            render();
                        }
                    }));
        }

        col.addView(makeSmallBtn("← Назад", C_CARD, v -> onBackPressed()));
        root.addView(sv);
        enableCrownScroll(sv);
    }

    private void launchMyWave(String moodSeed) {
        toast("Запуск Моей волны...");
        netExec.execute(() -> {
            try {
                YandexMusicApi.WaveBatch batch = api.startMyWave("user:onyourwave", moodSeed);
                if (batch.tracks.isEmpty()) throw new Exception("Волна вернула 0 треков");
                ui.post(() -> {
                    if (player != null) {
                        player.playWaveBatch(batch);
                        navigateTo(Screen.PLAYER);
                    }
                });
            } catch (Throwable t) {
                DiagLog.e("WAVE", "startMyWave failed", t);
                ui.post(() -> toast("Волна: " + t.getMessage()));
            }
        });
    }

    // ==================== 5. WI-FI LOCAL MUSIC UPLOAD (iPhone / Android / PC) ====================

    private void renderWifiUpload() {
        boostScreenForQr();
        stopUploadServer();

        ScrollView sv = makeRoundScroll();
        LinearLayout col = makeCol();
        col.setPadding(dp(18), dp(16), dp(18), dp(40));
        sv.addView(col);

        String hdrText = "subsonic".equals(wifiCompanionMode) ? "Navidrome QR"
                : ("soundcloud".equals(wifiCompanionMode) ? "SoundCloud QR" : L10n.t("wifi_upload_hdr"));
        col.addView(makeHeader(hdrText));

        int qrPx = dp(126);
        final ImageView qrImg = new ImageView(this);
        qrImg.setBackgroundColor(Color.WHITE);
        qrImg.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(qrPx, qrPx);
        qlp.gravity = Gravity.CENTER_HORIZONTAL;
        qlp.setMargins(0, dp(2), 0, dp(4));
        col.addView(qrImg, qlp);

        uploadStatusView = new TextView(this);
        uploadStatusView.setText("Запуск Wi-Fi сервера...");
        uploadStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        uploadStatusView.setTextColor(C_YELLOW);
        uploadStatusView.setGravity(Gravity.CENTER);
        uploadStatusView.setPadding(dp(4), 0, dp(4), dp(4));
        col.addView(uploadStatusView);

        col.addView(makeMutedNote("Отсканируйте с iPhone / Android или откройте адрес в браузере ПК (один Wi-Fi)"));
        col.addView(makeSmallBtn("✕ Остановить и выйти", C_CARD, v -> onBackPressed()));

        root.addView(sv);
        enableCrownScroll(sv);

        final String mode = wifiCompanionMode;
        netExec.execute(() -> {
            try {
                LocalUploadServer srv = new LocalUploadServer(this, store, subsonic, soundCloud, lastAction -> ui.post(() -> {
                    if (uploadStatusView != null) uploadStatusView.setText(lastAction);
                    toast(lastAction);
                }));
                String url = srv.start(mode);
                uploadServer = srv;
                Bitmap bmp = QrEncoder.renderBitmap(url, 320);
                ui.post(() -> {
                    qrImg.setImageBitmap(bmp);
                    if (uploadStatusView != null) {
                        uploadStatusView.setText("Отсканируйте QR\n" + srv.getShortDisplayUrl());
                    }
                });
            } catch (Throwable t) {
                DiagLog.e("UPLOAD_SRV", "start failed", t);
                ui.post(() -> {
                    if (uploadStatusView != null) uploadStatusView.setText("Ошибка: " + t.getMessage());
                });
            }
        });
    }

    private void stopUploadServer() {
        LocalUploadServer s = uploadServer;
        uploadServer = null;
        if (s != null) {
            netExec.execute(s::stop);
        }
    }

    // ==================== 6. PLAYER SCREEN (WITH CIRCULAR BEZEL ARC) ====================

    private void renderPlayer() {
        Track cur = player != null ? player.getCurrentTrack() : null;
        renderedPlayerTrackId = cur != null ? cur.id : "";
        crownVolAccum = 0f;

        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(C_BG);

        // Perimeter circular progress arc around the 466x466 round watch bezel
        playerArcView = new ArcProgressView(this);
        frame.addView(playerArcView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(18), dp(11), dp(18), dp(14));

        // Row 1: Compact status + time ("● ОФЛАЙН • 1:12/3:19")
        playerStatusTimeView = new TextView(this);
        playerStatusTimeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        playerStatusTimeView.setTextColor(C_ACCENT);
        playerStatusTimeView.setGravity(Gravity.CENTER);
        playerStatusTimeView.setSingleLine(true);
        col.addView(playerStatusTimeView);

        // Row 2 & 3: Title & Artist
        playerTitleView = new TextView(this);
        playerTitleView.setText(cur != null ? cur.title : "Нет трека");
        playerTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        playerTitleView.setTypeface(null, Typeface.BOLD);
        playerTitleView.setTextColor(C_TEXT);
        playerTitleView.setSingleLine(true);
        playerTitleView.setEllipsize(TextUtils.TruncateAt.END);
        playerTitleView.setGravity(Gravity.CENTER);
        playerTitleView.setPadding(dp(12), dp(1), dp(12), 0);
        col.addView(playerTitleView);

        playerArtistView = new TextView(this);
        playerArtistView.setText(cur != null ? cur.artist : "");
        playerArtistView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        playerArtistView.setTextColor(C_MUTED);
        playerArtistView.setSingleLine(true);
        playerArtistView.setEllipsize(TextUtils.TruncateAt.END);
        playerArtistView.setGravity(Gravity.CENTER);
        playerArtistView.setPadding(dp(16), 0, dp(16), dp(4));
        col.addView(playerArtistView);

        // Row 4: Main transport [Prev 42dp] [Play/Pause 54dp] [Next 42dp]
        LinearLayout ctrl = new LinearLayout(this);
        ctrl.setOrientation(LinearLayout.HORIZONTAL);
        ctrl.setGravity(Gravity.CENTER);

        VectorIconBtn prevBtn = new VectorIconBtn(this, IconType.PREV, C_CARD, C_TEXT, v -> {
            if (player != null) player.prev();
        });
        playerPlayBtn = new VectorIconBtn(this, IconType.PLAY, C_ACCENT, C_BG, v -> {
            if (player != null) player.togglePlayPause();
        });
        VectorIconBtn nextBtn = new VectorIconBtn(this, IconType.NEXT, C_CARD, C_TEXT, v -> {
            if (player != null) player.next();
        });

        LinearLayout.LayoutParams mpMid = new LinearLayout.LayoutParams(dp(54), dp(54));
        mpMid.setMargins(dp(14), 0, dp(14), 0);
        ctrl.addView(prevBtn, new LinearLayout.LayoutParams(dp(42), dp(42)));
        ctrl.addView(playerPlayBtn, mpMid);
        ctrl.addView(nextBtn, new LinearLayout.LayoutParams(dp(42), dp(42)));
        col.addView(ctrl);

        // Row 5: Track actions
        playerActionsRow = new LinearLayout(this);
        playerActionsRow.setOrientation(LinearLayout.HORIZONTAL);
        playerActionsRow.setGravity(Gravity.CENTER);
        playerActionsRow.setPadding(0, dp(5), 0, 0);

        playerDislikeBtn = new VectorIconBtn(this, IconType.DISLIKE, C_CARD, C_MUTED, v -> {
            Track active = player != null ? player.getCurrentTrack() : null;
            if (active == null || !Track.SOURCE_YANDEX.equals(active.source) || !auth.isLoggedIn()) return;
            likedTrackIds.remove(active.id);
            toast("Dislike");
            if (player != null) player.next();
            netExec.execute(() -> {
                try { api.dislikeTrack(active.id); } catch (Throwable t) { DiagLog.e("API", "dislike err", t); }
            });
        });

        playerDownloadBtn = new VectorIconBtn(this, IconType.DOWNLOAD, C_CARD, C_ACCENT, v -> onToggleTrackDownload());
        playerLikeBtn = new VectorIconBtn(this, IconType.HEART_OUTLINE, C_CARD, C_YELLOW, v -> onToggleTrackLike());

        LinearLayout.LayoutParams actMid = new LinearLayout.LayoutParams(dp(34), dp(34));
        actMid.setMargins(dp(12), 0, dp(12), 0);
        playerActionsRow.addView(playerDislikeBtn, new LinearLayout.LayoutParams(dp(34), dp(34)));
        playerActionsRow.addView(playerDownloadBtn, actMid);
        playerActionsRow.addView(playerLikeBtn, new LinearLayout.LayoutParams(dp(34), dp(34)));
        col.addView(playerActionsRow);

        // Row 6: Compact volume + repeat/shuffle chip [ - ]  65%  [ + ]
        LinearLayout volRow = new LinearLayout(this);
        volRow.setOrientation(LinearLayout.HORIZONTAL);
        volRow.setGravity(Gravity.CENTER);
        volRow.setPadding(0, dp(4), 0, 0);

        VectorIconBtn volDown = new VectorIconBtn(this, IconType.MINUS, C_CARD, C_TEXT, v -> stepVolume(-1));
        playerVolView = new TextView(this);
        playerVolView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        playerVolView.setTypeface(null, Typeface.BOLD);
        playerVolView.setTextColor(C_MUTED);
        playerVolView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams volTxtLp = new LinearLayout.LayoutParams(dp(42), ViewGroup.LayoutParams.WRAP_CONTENT);
        volTxtLp.setMargins(dp(5), 0, dp(5), 0);
        VectorIconBtn volUp = new VectorIconBtn(this, IconType.PLUS, C_CARD, C_TEXT, v -> stepVolume(1));

        volRow.addView(volDown, new LinearLayout.LayoutParams(dp(26), dp(26)));
        volRow.addView(playerVolView, volTxtLp);
        volRow.addView(volUp, new LinearLayout.LayoutParams(dp(26), dp(26)));
        col.addView(volRow);

        // Crisp readable repeat/shuffle chip lifted well clear of the lower bezel
        playerModeChip = new TextView(this);
        playerModeChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        playerModeChip.setTextColor(C_MUTED);
        playerModeChip.setGravity(Gravity.CENTER);
        playerModeChip.setPadding(dp(8), dp(2), dp(8), dp(4));
        playerModeChip.setOnClickListener(v -> {
            if (player != null) {
                player.cycleRepeatMode();
                updatePlayerLiveViews();
            }
        });
        col.addView(playerModeChip);

        frame.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Crown volume control (fixed direction)
        col.setFocusable(true);
        col.setFocusableInTouchMode(true);
        col.requestFocus();
        col.setOnGenericMotionListener((v, ev) -> {
            if (ev.getAction() == MotionEvent.ACTION_SCROLL
                    && (ev.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER) || ev.isFromSource(InputDevice.SOURCE_MOUSE))) {
                float delta = -ev.getAxisValue(MotionEvent.AXIS_SCROLL);
                crownVolAccum += delta;
                if (crownVolAccum >= 0.8f) {
                    crownVolAccum = 0f;
                    stepVolume(1);
                } else if (crownVolAccum <= -0.8f) {
                    crownVolAccum = 0f;
                    stepVolume(-1);
                }
                return true;
            }
            return false;
        });

        root.addView(frame);
        updatePlayerActionButtons(cur);
        updatePlayerLiveViews();
        ui.post(playerTicker);
    }

    private void updatePlayerActionButtons(Track cur) {
        if (playerActionsRow == null) return;
        if (cur == null) {
            playerActionsRow.setVisibility(View.GONE);
            return;
        }
        playerActionsRow.setVisibility(View.VISIBLE);

        boolean isLocal = Track.SOURCE_LOCAL.equals(cur.source);
        boolean isYandex = Track.SOURCE_YANDEX.equals(cur.source) && auth.isLoggedIn();
        boolean isSubsonic = Track.SOURCE_SUBSONIC.equals(cur.source) && subsonic.isConfigured();

        // Local tracks: hide Like & Dislike, keep ONLY Delete (trash) button!
        if (playerDislikeBtn != null) {
            playerDislikeBtn.setVisibility(isYandex ? View.VISIBLE : View.GONE);
        }
        boolean dl = isLocal || store.isDownloaded(cur.id);
        if (playerDownloadBtn != null) {
            playerDownloadBtn.setVisibility(View.VISIBLE);
            playerDownloadBtn.setIconType(dl ? IconType.TRASH : IconType.DOWNLOAD);
            playerDownloadBtn.setColors(dl ? C_DANGER : C_CARD, dl ? 0xFFFF7A85 : C_ACCENT);
        }
        if (playerLikeBtn != null) {
            playerLikeBtn.setVisibility((isYandex || isSubsonic) ? View.VISIBLE : View.GONE);
            boolean liked = likedTrackIds.contains(cur.id);
            playerLikeBtn.setIconType(liked ? IconType.HEART : IconType.HEART_OUTLINE);
            playerLikeBtn.setColors(liked ? 0xFF3A3110 : C_CARD, C_YELLOW);
        }
    }

    private void onToggleTrackDownload() {
        final Track active = player != null ? player.getCurrentTrack() : null;
        if (active == null) return;
        if (Track.SOURCE_LOCAL.equals(active.source)) {
            boolean deleted = false;
            if (active.localPath != null) {
                File f = new File(active.localPath);
                if (f.exists()) deleted = f.delete();
            }
            if (!deleted && active.id != null && active.id.startsWith("local:")) {
                deleted = store.deleteLocalFileByName(active.id.substring(6));
            }
            toast(deleted ? "Файл удалён" : "Не удалось удалить");
            if (deleted && player != null) {
                player.next();
            }
            return;
        }
        if (store.isDownloaded(active.id)) {
            store.deleteOfflineTrack(active.id);
            toast("Deleted");
            updatePlayerActionButtons(active);
            return;
        }
        if (store.promoteCacheToOffline(active, active.playlistTitle)) {
            toast("Saved offline!");
            updatePlayerActionButtons(active);
            return;
        }
        toast("Downloading...");
        netExec.execute(() -> {
            try {
                File dest = store.getOfflineFileForId(active.id);
                if (player != null) {
                    player.downloadAnyTrackToFile(active, dest, targetKbps, null);
                } else {
                    api.downloadTrackToFile(active, dest, targetKbps);
                }
                store.registerDownloaded(active, dest, active.playlistTitle);
                ui.post(() -> {
                    toast("Saved offline!");
                    updatePlayerActionButtons(player != null ? player.getCurrentTrack() : active);
                });
            } catch (Throwable t) {
                DiagLog.e("DL", "single download err", t);
                ui.post(() -> toast("Download error"));
            }
        });
    }

    private void onToggleTrackLike() {
        final Track active = player != null ? player.getCurrentTrack() : null;
        if (active == null) return;
        final boolean nowLiked = !likedTrackIds.contains(active.id);
        if (nowLiked) likedTrackIds.add(active.id);
        else likedTrackIds.remove(active.id);
        updatePlayerActionButtons(active);
        netExec.execute(() -> {
            try {
                if (Track.SOURCE_SUBSONIC.equals(active.source)) {
                    subsonic.starTrack(active.id, nowLiked);
                } else if (Track.SOURCE_YANDEX.equals(active.source) && auth.isLoggedIn()) {
                    api.likeTrack(active.id, nowLiked);
                }
                ui.post(() -> toast(nowLiked ? "♥" : "♡"));
            } catch (Throwable t) {
                ui.post(() -> toast("Error"));
            }
        });
    }

    private void stepVolume(int dir) {
        if (player == null) return;
        player.adjustVolume(dir);
        if (playerVolView != null) {
            playerVolView.setText(player.getVolumePercent() + "%");
            ui.postDelayed(() -> {
                if (currentScreen == Screen.PLAYER && player != null && playerVolView != null) {
                    playerVolView.setText(player.getVolumePercent() + "%");
                }
            }, 160L);
        }
    }

    private void updatePlayerLiveViews() {
        if (player == null) return;
        if (playerPlayBtn != null) {
            playerPlayBtn.setIconType(player.isPlaying() ? IconType.PAUSE : IconType.PLAY);
        }
        int pos = player.getPositionMs();
        int dur = player.getDurationMs();
        if (playerStatusTimeView != null) {
            String src = player.isOfflineCurrent() ? "ОФЛАЙН" : player.getStatusText().toUpperCase(Locale.ROOT);
            playerStatusTimeView.setText("● " + src + " • " + fmtTime(pos) + "/" + fmtTime(dur));
        }
        if (playerArcView != null) {
            float prog = (dur > 0) ? Math.max(0f, Math.min(1f, (float) pos / (float) dur)) : 0f;
            playerArcView.setProgress(prog);
        }
        if (playerVolView != null) {
            playerVolView.setText(player.getVolumePercent() + "%");
        }
        if (playerModeChip != null) {
            int rm = player.getRepeatMode();
            String rep = (rm == PlayerService.REPEAT_ONE) ? "Повтор 1"
                    : (rm == PlayerService.REPEAT_ALL ? "Повтор все" : "Без повтора");
            String sh = player.isShuffleEnabled() ? " • Shuffle" : "";
            playerModeChip.setText(rep + sh);
        }
    }

    // ==================== 7. QR AUTH SCREEN ====================

    private void renderQrAuth() {
        qrCancelled = false;
        boostScreenForQr();

        ScrollView sv = makeRoundScroll();
        LinearLayout col = makeCol();
        col.setPadding(dp(20), dp(18), dp(20), dp(40));
        sv.addView(col);

        TextView hdr = makeHeader(qrDeviceMode ? "Код ya.ru/device" : "Вход по QR");
        hdr.setPadding(0, 0, 0, dp(4));
        col.addView(hdr);

        int qrPx = dp(132);
        FrameLayout qrBox = new FrameLayout(this);
        qrBox.setBackgroundColor(Color.WHITE);
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(qrPx, qrPx);
        qrLp.gravity = Gravity.CENTER_HORIZONTAL;
        qrLp.setMargins(0, dp(2), 0, dp(5));

        final ImageView qrImg = new ImageView(this);
        qrImg.setScaleType(ImageView.ScaleType.FIT_CENTER);
        qrBox.addView(qrImg, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final LinearLayout qrLoader = new LinearLayout(this);
        qrLoader.setOrientation(LinearLayout.VERTICAL);
        qrLoader.setGravity(Gravity.CENTER);
        ProgressBar pb = new ProgressBar(this);
        qrLoader.addView(pb, new LinearLayout.LayoutParams(dp(28), dp(28)));
        TextView genTv = new TextView(this);
        genTv.setText("Идёт генерация...");
        genTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        genTv.setTextColor(Color.BLACK);
        genTv.setGravity(Gravity.CENTER);
        genTv.setPadding(dp(6), dp(6), dp(6), 0);
        qrLoader.addView(genTv);
        qrBox.addView(qrLoader, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        col.addView(qrBox, qrLp);

        final TextView statusTv = new TextView(this);
        statusTv.setText("Подключение к Яндексу...");
        statusTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        statusTv.setTextColor(C_YELLOW);
        statusTv.setGravity(Gravity.CENTER);
        statusTv.setPadding(dp(4), 0, dp(4), dp(6));
        col.addView(statusTv);

        col.addView(makeSmallBtn(qrDeviceMode ? "⇄ Паспорт QR (Яндекс Go)" : "⇄ Резерв: ya.ru/device",
                C_CARD, v -> {
                    qrCancelled = true;
                    qrDeviceMode = !qrDeviceMode;
                    render();
                }));
        col.addView(makeSmallBtn("↻ Обновить QR", C_CARD, v -> {
            qrCancelled = true;
            render();
        }));
        col.addView(makeSmallBtn("← Отмена", C_CARD, v -> onBackPressed()));

        root.addView(sv);
        enableCrownScroll(sv);

        final boolean useDevice = qrDeviceMode;
        netExec.execute(() -> runQrFlow(useDevice, qrImg, qrLoader, statusTv));
    }

    private void runQrFlow(boolean useDevice, ImageView qrImg, View qrLoader, TextView statusTv) {
        try {
            if (!useDevice) {
                YandexAuth.PassportQrSession s = auth.startPassportQr();
                Bitmap bmp = QrEncoder.renderBitmap(s.qrUrl, 360);
                ui.post(() -> {
                    qrLoader.setVisibility(View.GONE);
                    qrImg.setImageBitmap(bmp);
                    statusTv.setText("Отсканируйте камерой");
                });
                long deadline = System.currentTimeMillis() + 180_000L;
                while (!qrCancelled && System.currentTimeMillis() < deadline) {
                    Thread.sleep(2500L);
                    if (qrCancelled) return;
                    String token = auth.pollPassportQr(s);
                    if (token != null) {
                        onAuthSuccess(statusTv);
                        return;
                    }
                }
                if (!qrCancelled) ui.post(() -> statusTv.setText("QR устарел — нажмите «Обновить»"));
            } else {
                YandexAuth.DeviceCodeSession s = auth.startDeviceCode();
                Bitmap bmp = QrEncoder.renderBitmap(s.qrUrl, 360);
                ui.post(() -> {
                    qrLoader.setVisibility(View.GONE);
                    qrImg.setImageBitmap(bmp);
                    statusTv.setText("Отсканируйте камерой • Код: " + s.userCode);
                });
                long deadline = System.currentTimeMillis() + 280_000L;
                while (!qrCancelled && System.currentTimeMillis() < deadline) {
                    Thread.sleep(s.intervalSec * 1000L);
                    if (qrCancelled) return;
                    String token = auth.pollDeviceCode(s);
                    if (token != null) {
                        onAuthSuccess(statusTv);
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            DiagLog.e("AUTH", "QR flow failed deviceMode=" + useDevice, t);
            ui.post(() -> {
                qrLoader.setVisibility(View.GONE);
                statusTv.setText("Ошибка: " + t.getMessage());
            });
        }
    }

    private void onAuthSuccess(TextView statusTv) {
        ui.post(() -> statusTv.setText("Вход выполнен! Проверка аккаунта..."));
        try {
            YandexMusicApi.AccountInfo acc = api.fetchAccountStatus();
            likesSynced = false;
            syncLikedIdsInBackground();
            DiagLog.i("AUTH", "LOGIN COMPLETE uid=" + acc.uid + " plus=" + acc.hasPlus);
            ui.post(() -> {
                restoreNormalScreen();
                toast("Привет, " + acc.login + (acc.hasPlus ? " (Плюс)" : "") + "!");
                cachedPlaylists = new ArrayList<>();
                backStack.clear();
                currentScreen = Screen.HOME;
                render();
            });
        } catch (Throwable t) {
            DiagLog.e("AUTH", "account/status after login failed", t);
            ui.post(() -> statusTv.setText("Токен получен, но API: " + t.getMessage()));
        }
    }

    private void boostScreenForQr() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = 0.9f;
        getWindow().setAttributes(lp);
    }

    private void restoreNormalScreen() {
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
    }

    // ==================== 8. STORAGE & SETTINGS (IN-PLACE TOGGLES) ====================

    private void renderStorage() {
        final ScrollView sv = makeRoundScroll();
        LinearLayout col = makeCol();
        sv.addView(col);

        col.addView(makeHeader(L10n.t("settings")));

        final TextView memNote = makeMutedNote("");
        final Runnable refreshMemNote = () -> {
            long freeMb = store.getFreeSpaceBytes() / (1024 * 1024);
            long offMb = store.getOfflineBytes() / (1024 * 1024);
            long cacheMb = store.getCacheBytes() / (1024 * 1024);
            memNote.setText(L10n.tf("free_mb", freeMb) + "\nOffline: " + offMb + " MB • Cache: " + cacheMb + " MB");
        };
        refreshMemNote.run();
        col.addView(memNote);

        // Prominent in-app self-update button right at the top of Settings!
        final boolean hasNew = cachedUpdate != null && cachedUpdate.updateAvailable;
        final LinearLayout updPill = (LinearLayout) makePill(
                hasNew ? L10n.tf("upd_avail", cachedUpdate.latestTag) : L10n.t("upd_check"),
                "W-music v1.2.5 • GitHub Releases",
                hasNew ? C_ACCENT_DARK : C_CARD, hasNew ? C_ACCENT : C_TEXT, null);
        final TextView updTitleTv = (TextView) updPill.getChildAt(0);
        final TextView updSubTv = (TextView) updPill.getChildAt(1);
        updPill.setOnClickListener(v -> {
            if (cachedUpdate != null && cachedUpdate.updateAvailable) {
                final String url = cachedUpdate.apkUrl;
                updTitleTv.setText(L10n.t("upd_downloading"));
                netExec.execute(() -> {
                    try {
                        UpdateManager.downloadVerifyAndInstall(this, url,
                                msg -> ui.post(() -> updSubTv.setText(msg)));
                    } catch (Throwable t) {
                        DiagLog.e("UPD", "install failed", t);
                        ui.post(() -> {
                            updTitleTv.setText(L10n.t("upd_check"));
                            updSubTv.setText("Err: " + t.getMessage());
                        });
                    }
                });
            } else {
                updSubTv.setText(L10n.t("upd_checking"));
                netExec.execute(() -> {
                    try {
                        UpdateManager.CheckResult r = UpdateManager.checkLatest(this);
                        cachedUpdate = r;
                        ui.post(() -> {
                            if (r.updateAvailable) {
                                updTitleTv.setText(L10n.tf("upd_avail", r.latestTag));
                                updTitleTv.setTextColor(C_ACCENT);
                                updSubTv.setText("Tap to install (" + r.currentVersion + " → " + r.latestTag + ")");
                            } else {
                                updSubTv.setText(L10n.tf("upd_latest", r.currentVersion));
                            }
                        });
                    } catch (Throwable t) {
                        DiagLog.e("UPD", "check failed", t);
                        ui.post(() -> updSubTv.setText("Err: " + t.getMessage()));
                    }
                });
            }
        });
        col.addView(updPill);

        // Instant in-app Language Switcher (Auto / RU / EN / ZH / ES / DE) — keeps scroll position!
        col.addView(makePill(L10n.tf("language", L10n.getCurrentLabel()),
                "Auto / Русский / English / 中文 / Español / Deutsch", C_ACCENT_DARK, C_ACCENT, v -> {
                    pendingStorageScrollY = sv.getScrollY();
                    L10n.cycleLanguage();
                    render();
                }));

        final LinearLayout qualPill = (LinearLayout) makePill(L10n.tf("quality", targetKbps),
                "128 / 192 / 320 kbps", C_CARD, C_TEXT, null);
        final TextView qualTitleTv = (TextView) qualPill.getChildAt(0);
        qualPill.setOnClickListener(v -> {
            targetKbps = (targetKbps == 192) ? 320 : (targetKbps == 320 ? 128 : 192);
            if (player != null) player.setTargetKbps(targetKbps);
            qualTitleTv.setText(L10n.tf("quality", targetKbps));
        });
        col.addView(qualPill);

        col.addView(makeSmallBtn(L10n.t("clear_cache"), C_CARD, v -> {
            long freed = store.clearCache();
            toast("Cache -" + (freed / 1024) + " KB");
            refreshMemNote.run();
        }));

        col.addView(makeSmallBtn(L10n.t("delete_all_dl"), C_DANGER, v -> {
            int n = store.deleteAllOffline();
            toast("-" + n);
            refreshMemNote.run();
        }));

        // Optional diagnostics (OFF by default in v1.0 for privacy & battery)
        boolean autoUp = DiagLog.isAutoUploadEnabled();
        final LinearLayout upPill = (LinearLayout) makePill("📡 Автовыгрузка логов: " + (autoUp ? "ВКЛ" : "ВЫКЛ"),
                "Выкл по умолчанию (приватность)", C_CARD, autoUp ? C_YELLOW : C_MUTED, null);
        final TextView upTitleTv = (TextView) upPill.getChildAt(0);
        upPill.setOnClickListener(v -> {
            boolean next = !DiagLog.isAutoUploadEnabled();
            DiagLog.setAutoUploadEnabled(next);
            upTitleTv.setText("📡 Автовыгрузка логов: " + (next ? "ВКЛ" : "ВЫКЛ"));
            upTitleTv.setTextColor(next ? C_YELLOW : C_MUTED);
        });
        col.addView(upPill);

        boolean hbOn = player != null && player.isDiagHeartbeatEnabled();
        final LinearLayout hbPill = (LinearLayout) makePill("🩺 Heartbeat-логи: " + (hbOn ? "ВКЛ" : "ВЫКЛ"),
                hbOn ? "Пишет лог каждые 2 мин" : "Отключено ради батареи",
                C_CARD, hbOn ? C_YELLOW : C_MUTED, null);
        final TextView hbTitleTv = (TextView) hbPill.getChildAt(0);
        final TextView hbSubTv = (TextView) hbPill.getChildAt(1);
        hbPill.setOnClickListener(v -> {
            if (player != null) {
                boolean next = !player.isDiagHeartbeatEnabled();
                player.setDiagHeartbeatEnabled(next);
                hbTitleTv.setText("🩺 Heartbeat-логи: " + (next ? "ВКЛ" : "ВЫКЛ"));
                hbTitleTv.setTextColor(next ? C_YELLOW : C_MUTED);
                hbSubTv.setText(next ? "Пишет лог каждые 2 мин" : "Отключено ради батареи");
            }
        });
        col.addView(hbPill);

        col.addView(makeSmallBtn("📤 Отправить логи (dev)", C_CARD, v -> {
            toast("Отправка логов...");
            DiagLog.uploadNow((ok, detail) -> ui.post(() -> toast(ok ? "Отправлено: " + detail : "Ошибка: " + detail)));
        }));

        if (auth.isLoggedIn()) {
            col.addView(makeSmallBtn("🚪 Выйти (" + auth.getLogin() + ")", C_DANGER, v -> {
                auth.logout();
                likedTrackIds.clear();
                likesSynced = false;
                cachedPlaylists = new ArrayList<>();
                toast("Вышли из аккаунта");
                render();
            }));
        } else {
            col.addView(makeSmallBtn("🔐 Войти по QR", C_ACCENT_DARK, v -> {
                qrDeviceMode = false;
                navigateTo(Screen.QR_AUTH);
            }));
        }

        col.addView(makeMutedNote("W-music v1.2.5"));
        col.addView(makeSmallBtn(L10n.t("back"), C_CARD, v -> onBackPressed()));
        root.addView(sv);
        enableCrownScroll(sv);
        if (pendingStorageScrollY >= 0) {
            final int restoreY = pendingStorageScrollY;
            pendingStorageScrollY = -1;
            sv.post(() -> sv.scrollTo(0, restoreY));
        }
    }

    // ==================== UI BUILDERS & VECTOR VIEWS ====================

    private ScrollView makeRoundScroll() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(C_BG);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        return sv;
    }

    private LinearLayout makeCol() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(34), dp(20), dp(46));
        return col;
    }

    private void enableCrownScroll(ScrollView sv) {
        sv.setFocusable(true);
        sv.setFocusableInTouchMode(true);
        sv.requestFocus();
        sv.setOnGenericMotionListener((v, ev) -> {
            if (ev.getAction() == MotionEvent.ACTION_SCROLL
                    && (ev.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER) || ev.isFromSource(InputDevice.SOURCE_MOUSE))) {
                float delta = -ev.getAxisValue(MotionEvent.AXIS_SCROLL) * dp(48);
                sv.smoothScrollBy(0, Math.round(delta));
                return true;
            }
            return false;
        });
    }

    private TextView makeHeader(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(C_TEXT);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(0, 0, 0, dp(8));
        return tv;
    }

    private View makePill(String title, String subtitle, int bgColor, int titleColor, View.OnClickListener click) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(18));
        box.setBackground(bg);
        box.setPadding(dp(14), dp(10), dp(14), dp(10));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(4));
        box.setLayoutParams(lp);

        TextView t1 = new TextView(this);
        t1.setText(title);
        t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t1.setTypeface(null, Typeface.BOLD);
        t1.setTextColor(titleColor);
        t1.setSingleLine(true);
        t1.setEllipsize(TextUtils.TruncateAt.END);
        box.addView(t1);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView t2 = new TextView(this);
            t2.setText(subtitle);
            t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            t2.setTextColor(C_MUTED);
            t2.setSingleLine(true);
            t2.setEllipsize(TextUtils.TruncateAt.END);
            box.addView(t2);
        }
        if (click != null) box.setOnClickListener(click);
        return box;
    }

    private TextView makeSmallBtn(String text, int bgColor, View.OnClickListener click) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTextColor(C_TEXT);
        tv.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(16));
        tv.setBackground(bg);
        tv.setPadding(dp(12), dp(9), dp(12), dp(9));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(5), 0, dp(4));
        tv.setLayoutParams(lp);
        tv.setOnClickListener(click);
        return tv;
    }

    private TextView makeMutedNote(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTextColor(C_MUTED);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(6), dp(4), dp(6), dp(6));
        return tv;
    }

    private View makeSpinnerRow(String text) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(Gravity.CENTER);
        row.setPadding(0, dp(12), 0, dp(12));
        ProgressBar pb = new ProgressBar(this);
        row.addView(pb, new LinearLayout.LayoutParams(dp(28), dp(28)));
        row.addView(makeMutedNote(text));
        return row;
    }

    /**
     * Circular track progress arc drawn around the perimeter of a round watch screen.
     */
    private static final class ArcProgressView extends View {
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint progPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF oval = new RectF();
        private float progress = 0f;

        ArcProgressView(Context ctx) {
            super(ctx);
            float stroke = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 3f, ctx.getResources().getDisplayMetrics());
            trackPaint.setStyle(Paint.Style.STROKE);
            trackPaint.setStrokeWidth(stroke);
            trackPaint.setColor(0xFF17221E);
            progPaint.setStyle(Paint.Style.STROKE);
            progPaint.setStrokeWidth(stroke);
            progPaint.setStrokeCap(Paint.Cap.ROUND);
            progPaint.setColor(C_ACCENT);
        }

        void setProgress(float p) {
            if (Math.abs(p - progress) > 0.003f) {
                progress = p;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            float pad = progPaint.getStrokeWidth() * 0.8f;
            float size = Math.min(getWidth(), getHeight());
            float dx = (getWidth() - size) * 0.5f;
            float dy = (getHeight() - size) * 0.5f;
            oval.set(dx + pad, dy + pad, dx + size - pad, dy + size - pad);
            c.drawArc(oval, 0f, 360f, false, trackPaint);
            if (progress > 0.001f) {
                c.drawArc(oval, -90f, 360f * progress, false, progPaint);
            }
        }
    }

    private enum IconType { PLAY, PAUSE, PREV, NEXT, MINUS, PLUS, HEART, HEART_OUTLINE, DISLIKE, DOWNLOAD, TRASH }

    private static final class VectorIconBtn extends View {
        private IconType type;
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rect = new RectF();

        VectorIconBtn(Context ctx, IconType type, int bgColor, int fgColor, OnClickListener click) {
            super(ctx);
            this.type = type;
            bgPaint.setStyle(Paint.Style.FILL);
            bgPaint.setColor(bgColor);
            fgPaint.setStyle(Paint.Style.FILL);
            fgPaint.setColor(fgColor);
            fgPaint.setStrokeCap(Paint.Cap.ROUND);
            fgPaint.setStrokeJoin(Paint.Join.ROUND);
            setClickable(true);
            setOnClickListener(click);
        }

        void setIconType(IconType t) {
            if (this.type != t) {
                this.type = t;
                invalidate();
            }
        }

        void setColors(int bgColor, int fgColor) {
            bgPaint.setColor(bgColor);
            fgPaint.setColor(fgColor);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float cx = w * 0.5f, cy = h * 0.5f, r = Math.min(w, h) * 0.5f;
            c.drawCircle(cx, cy, r, bgPaint);

            float s = r * 0.44f;
            fgPaint.setStyle(Paint.Style.FILL);
            path.reset();

            switch (type) {
                case PLAY: {
                    float ox = s * 0.14f;
                    path.moveTo(cx - s * 0.65f + ox, cy - s * 0.92f);
                    path.lineTo(cx + s * 0.92f + ox, cy);
                    path.lineTo(cx - s * 0.65f + ox, cy + s * 0.92f);
                    path.close();
                    c.drawPath(path, fgPaint);
                    break;
                }
                case PAUSE: {
                    float bw = s * 0.46f, gap = s * 0.24f, rad = bw * 0.35f;
                    rect.set(cx - gap - bw, cy - s * 0.88f, cx - gap, cy + s * 0.88f);
                    c.drawRoundRect(rect, rad, rad, fgPaint);
                    rect.set(cx + gap, cy - s * 0.88f, cx + gap + bw, cy + s * 0.88f);
                    c.drawRoundRect(rect, rad, rad, fgPaint);
                    break;
                }
                case PREV: {
                    float barW = s * 0.28f;
                    rect.set(cx - s * 0.82f, cy - s * 0.72f, cx - s * 0.82f + barW, cy + s * 0.72f);
                    c.drawRoundRect(rect, barW * 0.4f, barW * 0.4f, fgPaint);
                    path.moveTo(cx + s * 0.80f, cy - s * 0.72f);
                    path.lineTo(cx - s * 0.36f, cy);
                    path.lineTo(cx + s * 0.80f, cy + s * 0.72f);
                    path.close();
                    c.drawPath(path, fgPaint);
                    break;
                }
                case NEXT: {
                    float barW = s * 0.28f;
                    rect.set(cx + s * 0.82f - barW, cy - s * 0.72f, cx + s * 0.82f, cy + s * 0.72f);
                    c.drawRoundRect(rect, barW * 0.4f, barW * 0.4f, fgPaint);
                    path.moveTo(cx - s * 0.80f, cy - s * 0.72f);
                    path.lineTo(cx + s * 0.36f, cy);
                    path.lineTo(cx - s * 0.80f, cy + s * 0.72f);
                    path.close();
                    c.drawPath(path, fgPaint);
                    break;
                }
                case MINUS: {
                    fgPaint.setStyle(Paint.Style.STROKE);
                    fgPaint.setStrokeWidth(s * 0.36f);
                    c.drawLine(cx - s * 0.72f, cy, cx + s * 0.72f, cy, fgPaint);
                    break;
                }
                case PLUS: {
                    fgPaint.setStyle(Paint.Style.STROKE);
                    fgPaint.setStrokeWidth(s * 0.36f);
                    c.drawLine(cx - s * 0.72f, cy, cx + s * 0.72f, cy, fgPaint);
                    c.drawLine(cx, cy - s * 0.72f, cx, cy + s * 0.72f, fgPaint);
                    break;
                }
                case HEART:
                case HEART_OUTLINE: {
                    float hs = s * 0.92f;
                    path.moveTo(cx, cy + hs * 0.78f);
                    path.cubicTo(cx - hs * 1.15f, cy + hs * 0.05f, cx - hs * 1.05f, cy - hs * 0.92f, cx, cy - hs * 0.30f);
                    path.cubicTo(cx + hs * 1.05f, cy - hs * 0.92f, cx + hs * 1.15f, cy + hs * 0.05f, cx, cy + hs * 0.78f);
                    path.close();
                    if (type == IconType.HEART_OUTLINE) {
                        fgPaint.setStyle(Paint.Style.STROKE);
                        fgPaint.setStrokeWidth(s * 0.24f);
                    }
                    c.drawPath(path, fgPaint);
                    break;
                }
                case DISLIKE: {
                    fgPaint.setStyle(Paint.Style.STROKE);
                    fgPaint.setStrokeWidth(s * 0.22f);
                    rect.set(cx + s * 0.42f, cy - s * 0.62f, cx + s * 0.85f, cy + s * 0.14f);
                    c.drawRoundRect(rect, s * 0.10f, s * 0.10f, fgPaint);
                    path.moveTo(cx + s * 0.40f, cy - s * 0.56f);
                    path.lineTo(cx - s * 0.38f, cy - s * 0.56f);
                    path.lineTo(cx - s * 0.78f, cy + s * 0.10f);
                    path.lineTo(cx - s * 0.15f, cy + s * 0.14f);
                    path.lineTo(cx - s * 0.22f, cy + s * 0.78f);
                    path.lineTo(cx + s * 0.10f, cy + s * 0.74f);
                    path.lineTo(cx + s * 0.40f, cy + s * 0.14f);
                    c.drawPath(path, fgPaint);
                    break;
                }
                case DOWNLOAD: {
                    fgPaint.setStyle(Paint.Style.STROKE);
                    fgPaint.setStrokeWidth(s * 0.26f);
                    c.drawLine(cx, cy - s * 0.78f, cx, cy + s * 0.36f, fgPaint);
                    path.moveTo(cx - s * 0.52f, cy - s * 0.08f);
                    path.lineTo(cx, cy + s * 0.44f);
                    path.lineTo(cx + s * 0.52f, cy - s * 0.08f);
                    c.drawPath(path, fgPaint);
                    c.drawLine(cx - s * 0.68f, cy + s * 0.76f, cx + s * 0.68f, cy + s * 0.76f, fgPaint);
                    break;
                }
                case TRASH: {
                    fgPaint.setStyle(Paint.Style.STROKE);
                    fgPaint.setStrokeWidth(s * 0.22f);
                    c.drawLine(cx - s * 0.72f, cy - s * 0.52f, cx + s * 0.72f, cy - s * 0.52f, fgPaint);
                    c.drawLine(cx - s * 0.26f, cy - s * 0.78f, cx + s * 0.26f, cy - s * 0.78f, fgPaint);
                    rect.set(cx - s * 0.50f, cy - s * 0.48f, cx + s * 0.50f, cy + s * 0.78f);
                    c.drawRoundRect(rect, s * 0.16f, s * 0.16f, fgPaint);
                    c.drawLine(cx - s * 0.16f, cy - s * 0.16f, cx - s * 0.16f, cy + s * 0.46f, fgPaint);
                    c.drawLine(cx + s * 0.16f, cy - s * 0.16f, cx + s * 0.16f, cy + s * 0.46f, fgPaint);
                    break;
                }
            }
        }
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private static String fmtTime(int ms) {
        int sec = Math.max(0, ms / 1000);
        return String.format(Locale.US, "%d:%02d", sec / 60, sec % 60);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
