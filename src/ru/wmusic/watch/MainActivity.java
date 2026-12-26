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
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * W-music Watch UI — purpose-built for round 466x466 AMOLED screens (Huawei Watch 3/4 & Wear OS).
 * Offline-first: Downloaded music & playlists at the top, Passport Magic QR login, Player & Diagnostics.
 */
public final class MainActivity extends Activity implements PlayerService.StateListener {

    private enum Screen { HOME, OFFLINE, PLAYLISTS, TRACKS, PLAYER, QR_AUTH, STORAGE }

    private static final int C_BG = 0xFF000000;
    private static final int C_CARD = 0xFF1A1D24;
    private static final int C_ACCENT = 0xFF2EE58C;
    private static final int C_ACCENT_DARK = 0xFF103826;
    private static final int C_YELLOW = 0xFFFFCC00;
    private static final int C_TEXT = 0xFFFFFFFF;
    private static final int C_MUTED = 0xFF98A2B3;
    private static final int C_DANGER = 0xFF5C1E26;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService netExec = Executors.newCachedThreadPool();

    private YandexAuth auth;
    private YandexMusicApi api;
    private TrackStore store;
    private PlayerService player;
    private boolean bound = false;

    private FrameLayout root;
    private Screen currentScreen = Screen.HOME;
    private final List<Screen> backStack = new ArrayList<>();

    // Cached UI state
    private List<Track.Playlist> cachedPlaylists = new ArrayList<>();
    private List<Track> currentTrackList = new ArrayList<>();
    private String currentListTitle = "";
    private int targetKbps = 192; // 128 / 192 / 320
    private volatile boolean downloading = false;
    private volatile String downloadProgressText = "";

    // QR polling state
    private volatile boolean qrCancelled = false;
    private boolean qrDeviceMode = false;

    // Watch left-to-right swipe-back gesture state
    private float swipeDownX = 0f;
    private float swipeDownY = 0f;
    private boolean swipeTracking = false;
    private boolean swipeTriggered = false;

    // Smooth crown volume accumulator (no screen rebuild!)
    private float crownVolAccum = 0f;
    private String renderedPlayerTrackId = null;
    private final java.util.Set<String> likedTrackIds = new java.util.HashSet<>();

    // Player live progress ticker
    private TextView playerTitleView;
    private TextView playerArtistView;
    private TextView playerStatusTimeView;
    private VectorIconBtn playerPlayBtn;
    private LinearLayout playerActionsRow;
    private VectorIconBtn playerDownloadBtn;
    private VectorIconBtn playerLikeBtn;
    private TextView playerVolView;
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
        DiagLog.init(this);
        DiagLog.i("UI", "MainActivity onCreate");

        auth = new YandexAuth(this);
        api = new YandexMusicApi(auth);
        store = TrackStore.getInstance(this);

        root = new FrameLayout(this);
        root.setBackgroundColor(C_BG);
        setContentView(root);

        Intent svc = new Intent(this, PlayerService.class);
        bindService(svc, svcConn, Context.BIND_AUTO_CREATE);

        render();
        DiagLog.scheduleAutoUpload(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (currentScreen == Screen.PLAYER) {
            ui.removeCallbacks(playerTicker);
            ui.post(playerTicker);
        }
        // Upload diagnostic logs ONLY when user actively opens the app on Wi-Fi (max once per 5 min)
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
                if (dy > dp(28) && dy > dx) {
                    // Vertical scroll — stop tracking horizontal swipe
                    swipeTracking = false;
                } else if (dx > dp(46) && dx > dy * 1.6f) {
                    swipeTriggered = true;
                    swipeTracking = false;
                    // Cancel child click so swipe doesn't accidentally tap a button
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
        restoreNormalScreen();
        if (!backStack.isEmpty()) {
            currentScreen = backStack.remove(backStack.size() - 1);
            render();
        } else if (currentScreen != Screen.HOME) {
            currentScreen = Screen.HOME;
            render();
        } else {
            moveTaskToBack(true); // Keep player alive in background!
        }
    }

    @Override
    public void onPlayerStateChanged() {
        if (currentScreen == Screen.PLAYER) {
            // Update player controls IN-PLACE without tearing down the view hierarchy or crown focus!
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
        } else if (currentScreen == Screen.HOME) {
            render();
        }
    }

    private void navigateTo(Screen next) {
        qrCancelled = true;
        restoreNormalScreen();
        if (currentScreen != next) {
            backStack.add(currentScreen);
            currentScreen = next;
        }
        render();
    }

    private void render() {
        ui.removeCallbacks(playerTicker);
        root.removeAllViews();
        switch (currentScreen) {
            case HOME: renderHome(); break;
            case OFFLINE: renderOffline(); break;
            case PLAYLISTS: renderPlaylists(); break;
            case TRACKS: renderTracks(); break;
            case PLAYER: renderPlayer(); break;
            case QR_AUTH: renderQrAuth(); break;
            case STORAGE: renderStorage(); break;
        }
    }

    // ==================== 1. HOME (OFFLINE-FIRST) ====================

    private void renderHome() {
        ScrollView sv = makeRoundScroll();
        LinearLayout col = makeCol();
        sv.addView(col);

        // Header
        TextView title = makeHeader("W-music");
        col.addView(title);

        // Mini Now Playing bar if active
        if (player != null && player.getCurrentTrack() != null) {
            Track cur = player.getCurrentTrack();
            String icon = player.isPlaying() ? "▶ " : "⏸ ";
            col.addView(makePill(icon + cur.title,
                    cur.artist + " • " + player.getStatusText(),
                    C_ACCENT_DARK, C_ACCENT, v -> navigateTo(Screen.PLAYER)));
        }

        // Download progress banner
        if (downloading && !downloadProgressText.isEmpty()) {
            col.addView(makePill("⬇ Скачивание...", downloadProgressText, 0xFF1F2A38, C_YELLOW, null));
        }

        // 1) OFFLINE FIRST!
        List<Track> offline = store.getAllOfflineTracks();
        long offMb = store.getOfflineBytes() / (1024 * 1024);
        col.addView(makePill("📥 Скачанное",
                offline.size() + " треков • " + offMb + " МБ (без сети)",
                C_ACCENT_DARK, C_TEXT, v -> navigateTo(Screen.OFFLINE)));

        // 2) Playlists & Likes
        if (auth.isLoggedIn()) {
            String sub = auth.getLogin().isEmpty() ? "Плейлисты и Любимое" : auth.getLogin();
            col.addView(makePill("🎵 Плейлисты", sub, C_CARD, C_TEXT, v -> openPlaylists()));
            col.addView(makePill("🌊 Моя волна", "Бесконечный поток (сеть)", C_CARD, C_YELLOW, v -> launchMyWave()));
        } else {
            col.addView(makePill("🔐 Войти по QR", "Яндекс Go / Музыка (1 тап)", 0xFF2B240D, C_YELLOW, v -> {
                qrDeviceMode = false;
                navigateTo(Screen.QR_AUTH);
            }));
        }

        // 4) Storage, Test & Logs
        long freeMb = store.getFreeSpaceBytes() / (1024 * 1024);
        col.addView(makePill("💾 Память и тест",
                "Свободно " + freeMb + " МБ • Логи",
                C_CARD, C_MUTED, v -> navigateTo(Screen.STORAGE)));

        root.addView(sv);
        enableCrownScroll(sv);
    }

    // ==================== 2. OFFLINE SCREEN ====================

    private void renderOffline() {
        ScrollView sv = makeRoundScroll();
        LinearLayout col = makeCol();
        sv.addView(col);

        col.addView(makeHeader("Скачанное"));
        List<Track> offline = store.getAllOfflineTracks();

        if (offline.isEmpty()) {
            col.addView(makeMutedNote("Пока пусто.\nВойдите по QR и скачайте плейлист, или запустите тест фона ниже."));
            col.addView(makePill("🎧 Тест фона (офлайн WAV)",
                    "Запустит цикл 20с для проверки Watch 3",
                    C_ACCENT_DARK, C_ACCENT, v -> startBuiltInBgTest()));
        } else {
            col.addView(makePill("▶ Играть всё (" + offline.size() + ")",
                    "Полностью без интернета",
                    C_ACCENT_DARK, C_ACCENT, v -> {
                        if (player != null) {
                            player.playQueue(offline, 0, false);
                            navigateTo(Screen.PLAYER);
                        }
                    }));
            for (int i = 0; i < offline.size(); i++) {
                final int idx = i;
                Track t = offline.get(i);
                col.addView(makePill(t.title, t.artist, C_CARD, C_TEXT, v -> {
                    if (player != null) {
                        player.playQueue(offline, idx, false);
                        navigateTo(Screen.PLAYER);
                    }
                }));
            }
        }
        col.addView(makeSmallBtn("← Назад", C_CARD, v -> onBackPressed()));
        root.addView(sv);
        enableCrownScroll(sv);
    }

    // ==================== 3. PLAYLISTS ====================

    private void openPlaylists() {
        navigateTo(Screen.PLAYLISTS);
        if (cachedPlaylists.isEmpty()) {
            reloadPlaylists();
        }
    }

    private void reloadPlaylists() {
        netExec.execute(() -> {
            try {
                if (auth.getUid().isEmpty()) {
                    api.fetchAccountStatus();
                }
                List<Track.Playlist> pls = api.fetchPlaylists();
                cachedPlaylists = pls;
                ui.post(() -> {
                    if (currentScreen == Screen.PLAYLISTS) render();
                });
            } catch (Throwable t) {
                DiagLog.e("UI", "reloadPlaylists failed", t);
                ui.post(() -> toast("Ошибка: " + t.getMessage()));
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
                List<Track> list = p.isLikes
                        ? api.fetchLikesTracks(60)
                        : api.fetchPlaylistTracks(p.kind, p.title, 60);
                currentTrackList = list;
                ui.post(() -> {
                    if (currentScreen == Screen.TRACKS) render();
                });
            } catch (Throwable t) {
                DiagLog.e("UI", "openPlaylistTracks failed", t);
                ui.post(() -> toast("Ошибка: " + t.getMessage()));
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
            col.addView(makePill("⬇ Скачать на часы (" + Math.min(20, currentTrackList.size()) + ")",
                    downloading ? downloadProgressText : ("MP3 " + targetKbps + " kbps"),
                    C_ACCENT_DARK, C_ACCENT, v -> downloadTrackBatch(currentTrackList, currentListTitle, 20)));

            for (int i = 0; i < currentTrackList.size(); i++) {
                final int idx = i;
                Track t = currentTrackList.get(i);
                boolean dl = store.isDownloaded(t.id);
                col.addView(makePill((dl ? "✓ " : "") + t.title, t.artist, C_CARD, C_TEXT, v -> {
                    if (player != null) {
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

    private void downloadTrackBatch(List<Track> source, String plTitle, int maxCount) {
        if (downloading) {
            toast("Уже скачивается...");
            return;
        }
        final List<Track> batch = new ArrayList<>(source.subList(0, Math.min(maxCount, source.size())));
        downloading = true;
        downloadProgressText = "0 / " + batch.size();
        toast("Скачивание " + batch.size() + " треков...");
        render();

        netExec.execute(() -> {
            int ok = 0;
            for (int i = 0; i < batch.size(); i++) {
                Track t = batch.get(i);
                downloadProgressText = (i + 1) + " / " + batch.size() + ": " + t.title;
                ui.post(() -> {
                    if (currentScreen == Screen.TRACKS || currentScreen == Screen.HOME) render();
                });
                try {
                    if (store.isDownloaded(t.id)) {
                        ok++;
                        continue;
                    }
                    File dest = store.getOfflineFileForId(t.id);
                    api.downloadTrackToFile(t, dest, targetKbps);
                    store.registerDownloaded(t, dest, plTitle);
                    ok++;
                } catch (Throwable err) {
                    DiagLog.e("DL", "track failed " + t.id, err);
                }
            }
            final int done = ok;
            downloading = false;
            downloadProgressText = "";
            DiagLog.i("DL", "batch finished ok=" + done + "/" + batch.size());
            DiagLog.scheduleAutoUpload(false);
            ui.post(() -> {
                toast("Скачано: " + done + " из " + batch.size());
                render();
            });
        });
    }

    private void launchMyWave() {
        toast("Запуск Моей волны...");
        netExec.execute(() -> {
            try {
                YandexMusicApi.WaveBatch batch = api.startMyWave("user:onyourwave");
                if (batch.tracks.isEmpty()) throw new Exception("Волна вернула 0 треков");
                ui.post(() -> {
                    if (player != null) {
                        player.playQueue(batch.tracks, 0, false);
                        navigateTo(Screen.PLAYER);
                    }
                });
            } catch (Throwable t) {
                DiagLog.e("WAVE", "startMyWave failed", t);
                ui.post(() -> toast("Волна: " + t.getMessage()));
            }
        });
    }

    // ==================== 4. PLAYER SCREEN ====================

    private void renderPlayer() {
        Track cur = player != null ? player.getCurrentTrack() : null;
        renderedPlayerTrackId = cur != null ? cur.id : "";
        crownVolAccum = 0f;
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setBackgroundColor(C_BG);
        col.setPadding(dp(18), dp(14), dp(18), dp(10));

        // Row 1: Compact status + time on one line ("● ОФЛАЙН • 1:12 / 3:19")
        playerStatusTimeView = new TextView(this);
        playerStatusTimeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        playerStatusTimeView.setTextColor(C_ACCENT);
        playerStatusTimeView.setGravity(Gravity.CENTER);
        playerStatusTimeView.setSingleLine(true);
        col.addView(playerStatusTimeView);

        // Row 2 & 3: Track Title & Artist
        playerTitleView = new TextView(this);
        playerTitleView.setText(cur != null ? cur.title : "Нет трека");
        playerTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        playerTitleView.setTypeface(null, Typeface.BOLD);
        playerTitleView.setTextColor(C_TEXT);
        playerTitleView.setSingleLine(true);
        playerTitleView.setEllipsize(TextUtils.TruncateAt.END);
        playerTitleView.setGravity(Gravity.CENTER);
        playerTitleView.setPadding(dp(10), dp(1), dp(10), 0);
        col.addView(playerTitleView);

        playerArtistView = new TextView(this);
        playerArtistView.setText(cur != null ? cur.artist : "");
        playerArtistView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        playerArtistView.setTextColor(C_MUTED);
        playerArtistView.setSingleLine(true);
        playerArtistView.setEllipsize(TextUtils.TruncateAt.END);
        playerArtistView.setGravity(Gravity.CENTER);
        playerArtistView.setPadding(dp(14), 0, dp(14), dp(6));
        col.addView(playerArtistView);

        // Row 4: Main transport controls [Prev 42dp] [Play/Pause 56dp] [Next 42dp]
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

        LinearLayout.LayoutParams mpMid = new LinearLayout.LayoutParams(dp(56), dp(56));
        mpMid.setMargins(dp(14), 0, dp(14), 0);
        ctrl.addView(prevBtn, new LinearLayout.LayoutParams(dp(42), dp(42)));
        ctrl.addView(playerPlayBtn, mpMid);
        ctrl.addView(nextBtn, new LinearLayout.LayoutParams(dp(42), dp(42)));
        col.addView(ctrl);

        // Row 5: Yandex track actions [Dislike] [Download/Delete] [Like] — hidden for direct local files!
        playerActionsRow = new LinearLayout(this);
        playerActionsRow.setOrientation(LinearLayout.HORIZONTAL);
        playerActionsRow.setGravity(Gravity.CENTER);
        playerActionsRow.setPadding(0, dp(7), 0, 0);

        VectorIconBtn dislikeBtn = new VectorIconBtn(this, IconType.DISLIKE, C_CARD, C_MUTED, v -> {
            Track active = player != null ? player.getCurrentTrack() : null;
            if (active == null || !Track.SOURCE_YANDEX.equals(active.source) || !auth.isLoggedIn()) return;
            likedTrackIds.remove(active.id);
            toast("Дизлайк");
            if (player != null) player.next();
            netExec.execute(() -> {
                try { api.dislikeTrack(active.id); } catch (Throwable t) { DiagLog.e("API", "dislike err", t); }
            });
        });

        playerDownloadBtn = new VectorIconBtn(this, IconType.DOWNLOAD, C_CARD, C_ACCENT, v -> onToggleTrackDownload());
        playerLikeBtn = new VectorIconBtn(this, IconType.HEART_OUTLINE, C_CARD, C_YELLOW, v -> onToggleTrackLike());

        LinearLayout.LayoutParams actMid = new LinearLayout.LayoutParams(dp(34), dp(34));
        actMid.setMargins(dp(12), 0, dp(12), 0);
        playerActionsRow.addView(dislikeBtn, new LinearLayout.LayoutParams(dp(34), dp(34)));
        playerActionsRow.addView(playerDownloadBtn, actMid);
        playerActionsRow.addView(playerLikeBtn, new LinearLayout.LayoutParams(dp(34), dp(34)));
        col.addView(playerActionsRow);

        // Row 6: Compact volume pill [ - ]  65%  [ + ]
        LinearLayout volRow = new LinearLayout(this);
        volRow.setOrientation(LinearLayout.HORIZONTAL);
        volRow.setGravity(Gravity.CENTER);
        volRow.setPadding(0, dp(7), 0, 0);

        VectorIconBtn volDown = new VectorIconBtn(this, IconType.MINUS, C_CARD, C_TEXT, v -> stepVolume(-1));
        playerVolView = new TextView(this);
        playerVolView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        playerVolView.setTypeface(null, Typeface.BOLD);
        playerVolView.setTextColor(C_MUTED);
        playerVolView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams volTxtLp = new LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT);
        volTxtLp.setMargins(dp(6), 0, dp(6), 0);
        VectorIconBtn volUp = new VectorIconBtn(this, IconType.PLUS, C_CARD, C_TEXT, v -> stepVolume(1));

        volRow.addView(volDown, new LinearLayout.LayoutParams(dp(28), dp(28)));
        volRow.addView(playerVolView, volTxtLp);
        volRow.addView(volUp, new LinearLayout.LayoutParams(dp(28), dp(28)));
        col.addView(volRow);

        // Crown volume control (fixed direction: clockwise/up = louder, counter-clockwise/down = quieter)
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

        root.addView(col);
        updatePlayerActionButtons(cur);
        updatePlayerLiveViews();
        ui.post(playerTicker);
    }

    private void updatePlayerActionButtons(Track cur) {
        if (playerActionsRow == null) return;
        // Hide Like / Dislike / Download completely for direct local files (future companion MP3s)
        boolean isYandex = cur != null && Track.SOURCE_YANDEX.equals(cur.source) && auth.isLoggedIn();
        playerActionsRow.setVisibility(isYandex ? View.VISIBLE : View.GONE);
        if (!isYandex) return;

        boolean dl = store.isDownloaded(cur.id);
        if (playerDownloadBtn != null) {
            playerDownloadBtn.setIconType(dl ? IconType.TRASH : IconType.DOWNLOAD);
            playerDownloadBtn.setColors(dl ? C_DANGER : C_CARD, dl ? 0xFFFF7A85 : C_ACCENT);
        }
        boolean liked = likedTrackIds.contains(cur.id);
        if (playerLikeBtn != null) {
            playerLikeBtn.setIconType(liked ? IconType.HEART : IconType.HEART_OUTLINE);
            playerLikeBtn.setColors(liked ? 0xFF3A3110 : C_CARD, C_YELLOW);
        }
    }

    private void onToggleTrackDownload() {
        final Track active = player != null ? player.getCurrentTrack() : null;
        if (active == null || !Track.SOURCE_YANDEX.equals(active.source)) return;
        if (store.isDownloaded(active.id)) {
            store.deleteOfflineTrack(active.id);
            toast("Удалено из памяти");
            updatePlayerActionButtons(active);
            return;
        }
        // Fast path: if already in stream_cache, promote to offline instantly!
        if (store.promoteCacheToOffline(active, active.playlistTitle)) {
            toast("Сохранено в офлайн!");
            updatePlayerActionButtons(active);
            return;
        }
        toast("Скачивание трека...");
        netExec.execute(() -> {
            try {
                File dest = store.getOfflineFileForId(active.id);
                api.downloadTrackToFile(active, dest, targetKbps);
                store.registerDownloaded(active, dest, active.playlistTitle);
                ui.post(() -> {
                    toast("Скачано в офлайн!");
                    updatePlayerActionButtons(player != null ? player.getCurrentTrack() : active);
                });
            } catch (Throwable t) {
                DiagLog.e("DL", "single download err", t);
                ui.post(() -> toast("Ошибка скачивания"));
            }
        });
    }

    private void onToggleTrackLike() {
        final Track active = player != null ? player.getCurrentTrack() : null;
        if (active == null || !Track.SOURCE_YANDEX.equals(active.source) || !auth.isLoggedIn()) return;
        final boolean nowLiked = !likedTrackIds.contains(active.id);
        if (nowLiked) likedTrackIds.add(active.id);
        else likedTrackIds.remove(active.id);
        updatePlayerActionButtons(active);
        netExec.execute(() -> {
            try {
                api.likeTrack(active.id, nowLiked);
                ui.post(() -> toast(nowLiked ? "В «Мне нравится»" : "Убрано из «Мне нравится»"));
            } catch (Throwable t) {
                ui.post(() -> toast("Ошибка лайка"));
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
        if (playerStatusTimeView != null) {
            String src = player.isOfflineCurrent() ? "ОФЛАЙН" : player.getStatusText().toUpperCase(Locale.ROOT);
            playerStatusTimeView.setText("● " + src + " • " + fmtTime(player.getPositionMs()) + "/" + fmtTime(player.getDurationMs()));
        }
        if (playerVolView != null) {
            playerVolView.setText(player.getVolumePercent() + "%");
        }
    }

    // ==================== 5. QR AUTH SCREEN ====================

    private void renderQrAuth() {
        qrCancelled = false;
        boostScreenForQr();

        ScrollView sv = makeRoundScroll();
        LinearLayout col = makeCol();
        // Compact top padding so QR + status fit cleanly inside the 466x466 circle
        col.setPadding(dp(20), dp(18), dp(20), dp(40));
        sv.addView(col);

        TextView hdr = makeHeader(qrDeviceMode ? "Код ya.ru/device" : "Вход по QR");
        hdr.setPadding(0, 0, 0, dp(4));
        col.addView(hdr);

        // QR container with built-in "Идёт генерация..." overlay inside the box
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
                if (!qrCancelled) {
                    ui.post(() -> statusTv.setText("QR устарел — нажмите «Обновить»"));
                }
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
            DiagLog.i("AUTH", "LOGIN COMPLETE uid=" + acc.uid + " plus=" + acc.hasPlus);
            DiagLog.uploadNow(null);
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
            DiagLog.uploadNow(null);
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

    // ==================== 6. STORAGE, BG TEST & LOGS ====================

    private void renderStorage() {
        ScrollView sv = makeRoundScroll();
        LinearLayout col = makeCol();
        sv.addView(col);

        col.addView(makeHeader("Память и тест"));

        long freeMb = store.getFreeSpaceBytes() / (1024 * 1024);
        long offMb = store.getOfflineBytes() / (1024 * 1024);
        long cacheMb = store.getCacheBytes() / (1024 * 1024);
        col.addView(makeMutedNote("Свободно: " + freeMb + " МБ\nСкачано: " + offMb + " МБ • Кэш: " + cacheMb + " МБ\n"
                + "Логи: " + DiagLog.getLastUploadStatus()));

        col.addView(makePill("🎧 Тест фона (офлайн WAV)",
                "Проверка работы при погасшем экране",
                C_ACCENT_DARK, C_ACCENT, v -> startBuiltInBgTest()));

        col.addView(makePill("📤 Отправить логи сейчас",
                "Автовыгрузка на dev-сервер",
                C_CARD, C_YELLOW, v -> {
                    toast("Отправка логов...");
                    DiagLog.uploadNow((ok, detail) -> ui.post(() -> {
                        toast(ok ? "Логи отправлены: " + detail : "Ошибка: " + detail);
                        if (currentScreen == Screen.STORAGE) render();
                    }));
                }));

        final LinearLayout qualPill = (LinearLayout) makePill("🎚 Качество: " + targetKbps + " kbps",
                "128 (эконом) / 192 / 320 kbps",
                C_CARD, C_TEXT, null);
        final TextView qualTitleTv = (TextView) qualPill.getChildAt(0);
        qualPill.setOnClickListener(v -> {
            targetKbps = (targetKbps == 192) ? 320 : (targetKbps == 320 ? 128 : 192);
            if (player != null) player.setTargetKbps(targetKbps);
            qualTitleTv.setText("🎚 Качество: " + targetKbps + " kbps");
        });
        col.addView(qualPill);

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

        col.addView(makeSmallBtn("🧹 Очистить кэш", C_CARD, v -> {
            long freed = store.clearCache();
            toast("Кэш очищен (" + (freed / 1024) + " КБ)");
            render();
        }));

        col.addView(makeSmallBtn("🗑 Удалить все загрузки", C_DANGER, v -> {
            int n = store.deleteAllOffline();
            toast("Удалено файлов: " + n);
            render();
        }));

        if (auth.isLoggedIn()) {
            col.addView(makeSmallBtn("🚪 Выйти (" + auth.getLogin() + ")", C_DANGER, v -> {
                auth.logout();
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

        col.addView(makeSmallBtn("← Назад", C_CARD, v -> onBackPressed()));
        root.addView(sv);
        enableCrownScroll(sv);
    }

    private void startBuiltInBgTest() {
        netExec.execute(() -> {
            Track test = store.ensureBuiltInTestTrack();
            List<Track> one = new ArrayList<>();
            one.add(test);
            DiagLog.i("TEST", "Starting built-in background WAV loop test");
            ui.post(() -> {
                if (player != null) {
                    player.playQueue(one, 0, true);
                    navigateTo(Screen.PLAYER);
                    toast("Погасите экран — тест пишет heartbeat каждые 30с");
                }
            });
        });
    }

    // ==================== UI BUILDERS ====================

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
        // Circular watch safe margins so top/bottom/side items are never clipped on 466x466 AMOLED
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
            t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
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

    private enum IconType { PLAY, PAUSE, PREV, NEXT, MINUS, PLUS, HEART, HEART_OUTLINE, DISLIKE, DOWNLOAD, TRASH }

    /**
     * Crisp anti-aliased circular vector icon button (no inconsistent Android color emoji).
     */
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
            float w = getWidth();
            float h = getHeight();
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float r = Math.min(w, h) * 0.5f;
            c.drawCircle(cx, cy, r, bgPaint);

            float s = r * 0.44f; // glyph half-size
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
                    float bw = s * 0.46f;
                    float gap = s * 0.24f;
                    float rad = bw * 0.35f;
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
                    // Clean geometric thumbs-down silhouette
                    float sw = s * 0.22f;
                    fgPaint.setStyle(Paint.Style.STROKE);
                    fgPaint.setStrokeWidth(sw);
                    // Cuff on right
                    rect.set(cx + s * 0.42f, cy - s * 0.62f, cx + s * 0.85f, cy + s * 0.14f);
                    c.drawRoundRect(rect, s * 0.10f, s * 0.10f, fgPaint);
                    // Hand + thumb pointing down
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

    private TextView makeMutedNote(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTextColor(C_MUTED);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(6), dp(4), dp(6), dp(8));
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
