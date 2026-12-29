package ru.wmusic.watch;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Lightweight 5-language localization (RU, EN, ZH, ES, DE) with instant in-app switching.
 * Works reliably on Huawei Watch 3/4 (HarmonyOS) & Wear OS without Activity restart glitches.
 */
public final class L10n {
    private static final String PREFS = "wmusic_lang";
    private static final String KEY_LANG = "lang_code"; // "auto", "ru", "en", "zh", "es", "de"

    public static final String[] LANG_CODES = {"auto", "ru", "en", "zh", "es", "de"};
    public static final String[] LANG_LABELS = {"Auto", "Русский", "English", "中文", "Español", "Deutsch"};

    private static volatile SharedPreferences sp;
    private static volatile String cachedEffective = "en";

    private static final Map<String, String[]> STR = new HashMap<>();
    // Order in array: [0]=en, [1]=ru, [2]=zh, [3]=es, [4]=de
    static {
        add("downloaded", "Downloaded", "Скачанное", "已下载", "Descargado", "Geladen");
        add("tracks_mb_offline", "%d tracks • %d MB (offline)", "%d треков • %d МБ (без сети)", "%d 首 • %d MB (离线)", "%d pistas • %d MB (sin red)", "%d Titel • %d MB (offline)");
        add("playlists", "Playlists", "Плейлисты", "播放列表", "Listas", "Playlists");
        add("likes_and_pls", "Playlists & Likes", "Плейлисты и Любимое", "歌单与喜欢", "Listas y Favoritos", "Playlists & Favoriten");
        add("my_wave", "My Wave", "Моя волна", "我的电台", "Mi Onda", "Mein Mix");
        add("wave_sub", "Moods + offline road", "Настроения + в дорогу", "心情 + 离线缓存", "Ánimo + sin red", "Stimmung + offline");
        add("login_qr", "Sign in via QR", "Войти по QR", "扫码登录", "Entrar con QR", "QR-Login");
        add("login_yandex_sub", "Yandex Go / Music (1 tap)", "Яндекс Go / Музыка (1 тап)", "手机扫码一键确认", "Confirmar en 1 toque", "1-Tap auf Handy");
        add("upload_mp3", "Upload own MP3", "Закинуть свои MP3", "Wi-Fi 传歌", "Subir MP3", "Eigene MP3s");
        add("upload_mp3_sub", "From iPhone, Android or PC", "С iPhone, Android или ПК", "支持手机和电脑浏览器", "Desde móvil o PC", "Von Handy oder PC");
        add("services", "Music service", "Сервис музыки", "音乐来源", "Servicio", "Musikdienst");
        add("settings", "Storage & settings", "Память и настройки", "存储与设置", "Memoria y ajustes", "Speicher & Setup");
        add("free_mb", "Free %d MB", "Свободно %d МБ", "可用 %d MB", "Libre %d MB", "Frei %d MB");
        add("back", "← Back", "← Назад", "← 返回", "← Atrás", "← Zurück");
        add("cancel", "← Cancel", "← Отмена", "← 取消", "← Cancelar", "← Abbrechen");
        add("refresh", "↻ Refresh", "↻ Обновить", "↻ 刷新", "↻ Actualizar", "↻ Aktualisieren");
        add("play_all", "▶ Play all (%d)", "▶ Играть всё (%d)", "▶ 播放全部 (%d)", "▶ Reproducir (%d)", "▶ Alle (%d)");
        add("shuffle_all", "Shuffle", "Перемешать", "随机播放", "Aleatorio", "Zufällig");
        add("empty_offline", "Empty yet.\nDownload a playlist, offline Wave, or upload MP3 via Wi-Fi.",
                "Пока пусто.\nСкачайте плейлист, «Волну в дорогу» или закиньте свои MP3 по Wi-Fi.",
                "暂无离线音乐。\n可下载歌单或通过 Wi-Fi 传入本地 MP3。",
                "Vacío.\nDescarga una lista o sube tus MP3 por Wi-Fi.",
                "Noch leer.\nPlaylist laden oder eigene MP3s per Wi-Fi senden.");
        add("delete_pl", "Delete playlist", "Удалить плейлист", "删除此歌单", "Borrar lista", "Playlist löschen");
        add("download_all", "⬇ Download all (%d)", "⬇ Скачать весь (%d)", "⬇ 下载全部 (%d)", "⬇ Descargar todo (%d)", "⬇ Alle laden (%d)");
        add("cancel_dl", "✕ Cancel download", "✕ Отменить скачивание", "✕ 取消下载", "✕ Cancelar descarga", "✕ Download stoppen");
        add("downloading_tap", "⬇ Downloading (tap to cancel)", "⬇ Скачивание (нажмите для отмены)", "⬇ 下载中 (点击取消)", "⬇ Descargando (toca cancelar)", "⬇ Lädt (tippen = Stopp)");
        add("loading_pls", "Loading playlists...", "Загрузка плейлистов...", "加载歌单中...", "Cargando listas...", "Lade Playlists...");
        add("loading_tracks", "Loading tracks...", "Загрузка треков...", "加载歌曲中...", "Cargando pistas...", "Lade Titel...");
        add("offline_badge", "OFFLINE", "ОФЛАЙН", "离线", "OFFLINE", "OFFLINE");
        add("online_cache", "ONLINE (CACHE)", "ОНЛАЙН (КЭШ)", "在线缓存", "ONLINE (CACHÉ)", "ONLINE (CACHE)");
        add("preparing", "Preparing...", "Подготовка...", "准备中...", "Preparando...", "Lädt...");
        add("paused", "Paused", "Пауза", "已暂停", "Pausa", "Pause");
        add("rep_all", "Repeat all", "Повтор все", "列表循环", "Repetir todo", "Alle wdh.");
        add("rep_one", "Repeat 1", "Повтор 1", "单曲循环", "Repetir 1", "1 wdh.");
        add("rep_off", "No repeat", "Без повтора", "不循环", "Sin repetir", "Kein Wdh.");
        add("quality", "Quality: %d kbps", "Качество: %d kbps", "音质: %d kbps", "Calidad: %d kbps", "Qualität: %d kbps");
        add("language", "Language: %s", "Язык: %s", "语言: %s", "Idioma: %s", "Sprache: %s");
        add("clear_cache", "Clear cache", "Очистить кэш", "清理缓存", "Limpiar caché", "Cache leeren");
        add("delete_all_dl", "Delete all downloads", "Удалить все загрузки", "清空所有下载", "Borrar descargas", "Alle Downloads löschen");
        add("auto_logs", "📡 Auto-upload logs: %s", "📡 Автовыгрузка логов: %s", "📡 自动上传日志: %s", "📡 Auto-logs: %s", "📡 Auto-Logs: %s");
        add("hb_logs", "🩺 Heartbeat logs: %s", "🩺 Heartbeat-логи: %s", "🩺 心跳日志: %s", "🩺 Heartbeat: %s", "🩺 Heartbeat: %s");
        add("on", "ON", "ВКЛ", "开", "SÍ", "AN");
        add("off", "OFF", "ВЫКЛ", "关", "NO", "AUS");
        add("logout", "🚪 Sign out (%s)", "🚪 Выйти (%s)", "🚪 退出 (%s)", "🚪 Salir (%s)", "🚪 Abmelden (%s)");
        add("wifi_upload_hdr", "Wi-Fi Transfer", "Загрузка по Wi-Fi", "Wi-Fi 传歌", "Subida Wi-Fi", "Wi-Fi Upload");
        add("wifi_upload_note", "Scan with iPhone / Android or open address in PC browser (same Wi-Fi)",
                "Отсканируйте с iPhone / Android или откройте адрес в браузере ПК (один Wi-Fi)",
                "手机扫码或在电脑浏览器打开此地址 (同一 Wi-Fi)",
                "Escanea con tu móvil o abre la dirección en tu PC (mismo Wi-Fi)",
                "Mit Handy scannen oder im PC-Browser öffnen (gleiches WLAN)");
        add("stop_exit", "✕ Stop & exit", "✕ Остановить и выйти", "✕ 停止并退出", "✕ Detener y salir", "✕ Stopp & zurück");
        add("qr_generating", "Generating...", "Идёт генерация...", "生成中...", "Generando...", "Erzeuge QR...");
        add("qr_scan", "Scan with camera", "Отсканируйте камерой", "请用手机扫码", "Escanea con cámara", "Mit Kamera scannen");
        add("wave_road", "— Offline Wave —", "— Волна в дорогу (офлайн) —", "— 离线电台缓存 —", "— Onda sin red —", "— Offline-Mix —");
        add("wave_drag", "▲  drag up / down  ▼", "▲  проведите вверх/вниз  ▼", "▲  上下滑动选数量  ▼", "▲  desliza arriba/abajo  ▼", "▲  hoch / runter ziehen  ▼");
        add("wave_dl_btn", "⬇ Download Wave", "⬇ Скачать Волну в дорогу", "⬇ 下载离线电台", "⬇ Descargar Onda", "⬇ Mix laden");
        add("svc_choose", "Choose service", "Выбор сервиса", "选择音乐服务", "Elegir servicio", "Dienst wählen");
        add("svc_yandex", "Yandex Music", "Яндекс Музыка", "Yandex 音乐", "Yandex Music", "Yandex Music");
        add("svc_ytmusic", "YouTube Music", "YouTube Music", "YouTube Music", "YouTube Music", "YouTube Music");
        add("svc_jellyfin", "Jellyfin", "Jellyfin", "Jellyfin", "Jellyfin", "Jellyfin");
        add("svc_subsonic", "Navidrome / Subsonic", "Navidrome / Subsonic", "Navidrome / Subsonic", "Navidrome / Subsonic", "Navidrome / Subsonic");
        add("svc_soundcloud", "SoundCloud", "SoundCloud", "SoundCloud", "SoundCloud", "SoundCloud");
        add("svc_offline", "Local MP3 only", "Только свои MP3", "仅本地音乐", "Solo MP3 locales", "Nur lokale MP3s");
        add("connect_via_qr", "Setup via phone/PC QR", "Настроить по QR с телефона/ПК", "扫码用手机/电脑配置", "Configurar por QR", "Per QR einrichten");
        add("ytm_ready_sub", "Charts + QR playlists", "Чарты + плейлисты по QR", "榜单 + 扫码添加歌单", "Éxitos + listas QR", "Charts + QR-Listen");
        add("ytm_likes", "♥ YT Liked Music", "♥ Понравившиеся YT", "♥ YT 喜欢的音乐", "♥ Me gusta YT", "♥ YT Gefällt mir");
        add("jf_favorites", "♥ Jellyfin Favorites", "♥ Избранное Jellyfin", "♥ Jellyfin 收藏", "♥ Favoritos Jellyfin", "♥ Jellyfin Favoriten");
        add("jf_recent", "★ Recently Added", "★ Недавно добавлено", "★ 最近添加", "★ Recientes", "★ Kürzlich hinzugefügt");
        add("tile_yt_mix", "YT Mix", "YT Микс", "YT 电台", "Mix YT", "YT-Mix");
        add("tile_yt_sub", "Charts & Radio", "Чарты и радио", "榜单与电台", "Éxitos y radio", "Charts & Radio");
        add("tile_jf_mix", "Jellyfin Mix", "Jellyfin Микс", "Jellyfin 随机", "Mix Jellyfin", "Jellyfin-Mix");
        add("random_mix", "🎲 Random Mix", "🎲 Случайный микс", "🎲 随机电台", "🎲 Mix aleatorio", "🎲 Zufallsmix");
        add("sc_likes", "♥ SoundCloud Likes", "♥ Лайки SoundCloud", "♥ SoundCloud 喜欢", "♥ Favoritos SoundCloud", "♥ SoundCloud Likes");
        add("sc_tracks", "♫ User Tracks", "♫ Треки профиля", "♫ 用户曲目", "♫ Pistas del perfil", "♫ Profil-Titel");
        add("upd_check", "⬆ Check updates", "⬆ Проверить обновления", "⬆ 检查更新", "⬆ Buscar actualizaciones", "⬆ Updates prüfen");
        add("upd_checking", "Checking GitHub...", "Проверка GitHub...", "正在检查更新...", "Comprobando...", "Prüfe GitHub...");
        add("upd_latest", "✓ Up to date (%s)", "✓ Актуальная версия (%s)", "✓ 已是最新版 (%s)", "✓ Actualizado (%s)", "✓ Aktuell (%s)");
        add("upd_avail", "⬇ Update to %s", "⬇ Обновить до %s", "⬇ 更新到 %s", "⬇ Actualizar a %s", "⬇ Update auf %s");
        add("upd_enable_adb", "Enable Wi-Fi Debugging & tap again", "Включите «Отладку по Wi-Fi» и нажмите снова", "请开启 Wi-Fi 调试后重试", "Activa Depuración Wi-Fi y reintenta", "WLAN-Debugging aktivieren & erneut tippen");
        add("upd_downloading", "Downloading APK...", "Скачивание APK...", "下载安装包...", "Descargando APK...", "Lade APK...");
        add("upd_verifying", "Verifying signature...", "Проверка подписи...", "校验签名...", "Verificando firma...", "Prüfe Signatur...");
        add("upd_adb_connect", "Connecting local ADB...", "Подключение к ADB...", "连接本地 ADB...", "Conectando ADB...", "Verbinde ADB...");
        add("upd_installing", "Installing update...", "Установка обновления...", "正在安装...", "Instalando...", "Installiere...");
        add("upd_confirm", "Confirm install on screen", "Подтвердите установку", "请在屏幕确认安装", "Confirma instalación", "Installation bestätigen");
        // Radial Aura v2.0 compact home tile labels
        add("tile_dl", "Offline", "Скачано", "已下载", "Offline", "Offline");
        add("tile_all_tracks", "All tracks", "Все треки", "全部曲目", "Todo", "Alle Titel");
        add("tile_wave", "My Wave", "Моя волна", "我的电台", "Mi Onda", "Mein Mix");
        add("tile_wave_sub", "Moods", "Настроения", "心情电台", "Ánimo", "Stimmung");
        add("tile_mix_day", "Daily Mix", "Микс дня", "随机电台", "Mix diario", "Tagesmix");
        add("tile_sc_likes", "SC Likes", "Лайки SC", "SC 喜欢", "Likes SC", "SC Likes");
        add("tile_quick", "Quick play", "Быстрый старт", "一键播放", "Inicio rápido", "Schnellstart");
        add("tile_mp3_mix", "MP3 Mix", "Микс MP3", "随机本地", "Mix MP3", "MP3-Mix");
        add("tile_shuffle_sub", "Shuffle", "Вперемешку", "随机播放", "Aleatorio", "Zufällig");
        add("tile_folders", "Folders", "Папки", "文件夹", "Carpetas", "Ordner");
        add("tile_wifi_qr", "Wi-Fi MP3", "Wi-Fi MP3", "Wi-Fi 传歌", "Wi-Fi MP3", "Wi-Fi MP3");
        add("tile_wifi_sub", "Folders QR", "Папки QR", "扫码传歌", "Carpetas QR", "Ordner QR");
        add("tile_connect", "Connect", "Подключить", "扫码连接", "Conectar", "Verbinden");
        add("tile_qr_sub", "Via QR", "По QR", "手机扫码", "Por QR", "Per QR");
    }

    private static void add(String key, String en, String ru, String zh, String es, String de) {
        STR.put(key, new String[]{en, ru, zh, es, de});
    }

    private L10n() {}

    public static void init(Context ctx) {
        if (sp == null) {
            sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        }
        refreshEffective();
    }

    public static String getSettingCode() {
        return sp == null ? "auto" : sp.getString(KEY_LANG, "auto");
    }

    public static void setLanguageCode(String code) {
        if (sp != null) {
            sp.edit().putString(KEY_LANG, code == null ? "auto" : code).apply();
        }
        refreshEffective();
    }

    public static String cycleLanguage() {
        String cur = getSettingCode();
        int idx = 0;
        for (int i = 0; i < LANG_CODES.length; i++) {
            if (LANG_CODES[i].equals(cur)) { idx = i; break; }
        }
        String next = LANG_CODES[(idx + 1) % LANG_CODES.length];
        setLanguageCode(next);
        return next;
    }

    public static String getCurrentLabel() {
        String cur = getSettingCode();
        for (int i = 0; i < LANG_CODES.length; i++) {
            if (LANG_CODES[i].equals(cur)) {
                return "auto".equals(cur) ? ("Auto (" + cachedEffective.toUpperCase(Locale.US) + ")") : LANG_LABELS[i];
            }
        }
        return "English";
    }

    public static String getEffectiveLang() {
        return cachedEffective;
    }

    private static void refreshEffective() {
        String setting = getSettingCode();
        if (!"auto".equals(setting)) {
            cachedEffective = setting;
            return;
        }
        String sys = Locale.getDefault().getLanguage().toLowerCase(Locale.US);
        if (sys.startsWith("ru") || sys.startsWith("be") || sys.startsWith("kk")) cachedEffective = "ru";
        else if (sys.startsWith("zh")) cachedEffective = "zh";
        else if (sys.startsWith("es")) cachedEffective = "es";
        else if (sys.startsWith("de")) cachedEffective = "de";
        else cachedEffective = "en";
    }

    private static int langIdx() {
        switch (cachedEffective) {
            case "ru": return 1;
            case "zh": return 2;
            case "es": return 3;
            case "de": return 4;
            default: return 0;
        }
    }

    public static String t(String key) {
        String[] arr = STR.get(key);
        if (arr == null) return key;
        int i = langIdx();
        return i < arr.length ? arr[i] : arr[0];
    }

    public static String tf(String key, Object... args) {
        try {
            return String.format(Locale.US, t(key), args);
        } catch (Throwable e) {
            return t(key);
        }
    }
}
