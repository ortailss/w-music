<p align="left">
  <img src="docs/icon.png" alt="W-music" width="64" height="64" align="left" style="margin-right:16px"/>
</p>

# W-music — автономный музыкальный плеер для умных часов

**[English](README.md)** | **Русский**

Ультралёгкий (**~150 КБ APK**) автономный плеер без Google-сервисов для **Huawei Watch 3 / 4** (HarmonyOS 2–4) и **Wear OS** с интерфейсом под круглый AMOLED-экран 466×466.

## Поддерживаемые источники музыки (переключение внутри приложения)
- **Яндекс Музыка** — вход по QR через Яндекс Паспорт (открывается Яндекс Go / Музыка в 1 тап), полные плейлисты, лайки/дизлайки, бесконечная **«Моя волна»** с настроениями и колесом **«Волна в дорогу»** (5–100 треков).
- **Navidrome / Subsonic / OpenSubsonic** — подключение своего медиасервера через QR-форму с телефона/ПК (salted MD5 без открытых паролей, ноль DRM), плейлисты, Избранное, Случайный микс и офлайн-скачивание.
- **SoundCloud** — подключение профиля по QR, лайки/треки/плейлисты и офлайн-скачивание.
- **Свои MP3 / M4A / AAC / WAV / OGG / FLAC** — встроенный защищённый Wi-Fi загрузчик по QR-коду с одноразовым токеном (работает с iPhone Safari, Android Chrome, Windows/macOS/Linux без установки компаньона).

## Возможности (v1.1.0)
- **5 языков с мгновенным переключением прямо на часах:** Русский, English, 简体中文, Español, Deutsch (+ Авто).
- **Настоящий часовой UI:** круговая дуга прогресса по краю экрана, свайп-назад, коронка громкости, векторные кнопки, Shuffle и Repeat.
- **Стабильный фон на HarmonyOS и Wear OS:** `ForegroundService` (`mediaPlayback`), нативный виджет часов, пробуждение с кнопки Bluetooth-наушников после паузы (`MediaButtonReceiver`, 0% разряда в простое), Race-to-Idle кэш с предзагрузкой 2 треков и приоритет воспроизведения над фоновой закачкой.

## Установка в 1 команду (без Bugjaeger и доустановки программ)

- **Windows (PowerShell):**
  ```powershell
  irm https://ortailss.github.io/w-music/install.ps1 | iex
  ```
- **macOS / Linux (Терминал):**
  ```sh
  curl -fsSL https://ortailss.github.io/w-music/install.sh | sh
  ```
- **iPhone (`a-Shell` / `a-Shell mini`):**
  ```sh
  python3 -c "exec(__import__('urllib.request').request.urlopen('https://ortailss.github.io/w-music/iphone-install.py').read().decode())"
  ```

---

*W-music — независимый проект с открытым исходным кодом, не связан с ООО «Яндекс», SoundCloud и Huawei.*
