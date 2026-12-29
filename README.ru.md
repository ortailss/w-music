<p align="left">
  <img src="docs/icon.png" alt="W-music" width="64" height="64" align="left" style="margin-right:16px"/>
</p>

# W-music — автономный музыкальный плеер для умных часов

**[English](README.md)** | **Русский**

[![Сайт и инструкция](https://img.shields.io/badge/Сайт_и_инструкция-ortailss.github.io-2ee58c?style=for-the-badge)](https://ortailss.github.io/w-music/)
[![Последний релиз](https://img.shields.io/github/v/release/ortailss/w-music?label=Релиз&color=56a8ff&style=for-the-badge)](https://github.com/ortailss/w-music/releases/latest)
[![Issues](https://img.shields.io/github/issues/ortailss/w-music?label=Вопросы_и_идеи&color=ffb433&style=for-the-badge)](https://github.com/ortailss/w-music/issues)

Ультралёгкий (**~205 КБ APK**) автономный плеер без Google-сервисов для **Huawei Watch 3 / 4** (HarmonyOS 2–4, работает с iPhone и Android) и **Wear OS 2–5** с интерфейсом под круглый AMOLED-экран 466×466.

👉 **Пошаговая инструкция (Windows · macOS · Linux · iPhone · Android):** **[https://ortailss.github.io/w-music/](https://ortailss.github.io/w-music/)**

---

## Поддерживаемые источники музыки (6 источников, переключение в 1 тап)
- **Яндекс Музыка** — вход по QR через Яндекс Паспорт (открывается Яндекс Go / Музыка в 1 тап), полные плейлисты, лайки/дизлайки, бесконечная **«Моя волна»** с настроениями и колесом **«Волна в дорогу»** (5–100 треков).
- **YouTube Music** — работает сразу **без входа и без Google-сервисов** (живые чарты, **YT Микс** в 1 тап, публичные плейлисты и миксы по QR) + опциональный **вход по Cookie из браузера ПК (`SAPISIDHASH`)** для «Понравившихся», приватных плейлистов и лайков ❤️ с часов; скачивание треков в офлайн.
- **Jellyfin** — официальный открытый API: вход без пароля через **Quick Connect** (6-значный код) или логин/пароль (хранится только AccessToken), Избранное (с лайком из плеера), Недавние, плейлисты, **Jellyfin Микс** и офлайн-загрузка.
- **Navidrome / Subsonic / OpenSubsonic** — подключение своего медиасервера через QR-форму с телефона/ПК (salted MD5 без открытых паролей, ноль DRM), плейлисты, Избранное, Случайный микс и офлайн-скачивание.
- **SoundCloud** — подключение профиля по QR, лайки/треки/плейлисты и офлайн-скачивание.
- **Свои MP3 / M4A / AAC / WAV / OGG / FLAC** — встроенный защищённый **мультиязычный Wi-Fi загрузчик** по QR-коду: можно закидывать как отдельные файлы, так и **целые папки с музыкой (каждая папка становится отдельным плейлистом на часах)** с iPhone Safari, Android Chrome или ПК.

## Возможности (v2.2.2 — дизайн Radial Aura)
- **Новый часовой дизайн Radial Aura** — главный экран 2×2 без прокрутки с векторными плитками и адаптивной кнопкой под выбранный стриминг (Моя волна / YT Микс / Jellyfin Микс / Микс дня / Лайки SC / Микс MP3), динамическая аура источника, кольцо прогресса вокруг белой морф-кнопки Play/Pause, выдвижная дуга громкости коронки справа и curved-списки с цветными градиентными обложками.
- **5 языков с мгновенным переключением прямо на часах:** Русский, English, 简体中文, Español, Deutsch (+ Авто).
- **Обновление прямо с часов** — проверка и установка новых версий с GitHub Releases прямо в настройках W-music с криптографической проверкой подписи SHA-256 (на Huawei Watch 3/4 через локальный ADB, на Wear OS через PackageInstaller).
- **Настоящий часовой UI** — круговая дуга прогресса по краю экрана, свайп-назад, коронка громкости, векторные кнопки, Shuffle и Repeat.
- **Стабильный фон на HarmonyOS и Wear OS** — `ForegroundService` (`mediaPlayback`), нативный виджет часов, пробуждение с кнопки Bluetooth-наушников после паузы (`MediaButtonReceiver`, 0% разряда в простое), Race-to-Idle кэш с предзагрузкой 2 треков и приоритет воспроизведения над фоновой закачкой.

## Установка в 1 команду (без Bugjaeger и доустановки программ)

- **Windows (PowerShell 5.1 / 7+, с проверкой SHA-256):**
  ```powershell
  [Net.ServicePointManager]::SecurityProtocol=3072;$b=(New-Object Net.WebClient).DownloadData('https://github.com/ortailss/w-music/releases/download/v2.2.2/install.ps1');if(([BitConverter]::ToString([Security.Cryptography.SHA256]::Create().ComputeHash($b))-replace'-').ToLower()-ne'ef820bfeb557b61ecd614ac5e8606590b9f458e43ff77a79c33facbf2b380779'){throw 'SHA-256 mismatch'};iex([Text.Encoding]::UTF8.GetString($b))
  ```
- **macOS / Linux (Терминал, с проверкой SHA-256):**
  ```sh
  f=$(mktemp) && curl -fsSL https://github.com/ortailss/w-music/releases/download/v2.2.2/install.sh -o "$f" && [ "$( (sha256sum "$f" 2>/dev/null || shasum -a 256 "$f") | awk '{print $1}')" = "3d950419d22e9ac57aee18056aa1015ec2b07e76a37f8a8d5be9efeb549803f3" ] && sh "$f" < /dev/tty; rm -f "$f"
  ```
- **iPhone (`a-Shell` / `a-Shell mini`, с проверкой SHA-256):**
  ```sh
  python3 -c "import hashlib,urllib.request;d=urllib.request.urlopen('https://github.com/ortailss/w-music/releases/download/v2.2.2/iphone-install.py').read();assert hashlib.sha256(d).hexdigest()=='d2fa9b4f06bfc7fc125dedcc89e1e2f2595cf9b6f99a4c1ba84e40e387373a12','SHA-256 mismatch';exec(d.decode())"
  ```

> **Примечание для Wear OS 4 / 5** (Galaxy Watch 5/6/7/8, Pixel Watch 2/3, OnePlus Watch 2/3, Xiaomi Watch 2, TicWatch Pro 5): сам `W-music.apk` работает полностью, но в Wear OS 4/5 вместо порта `5555` используется беспроводная отладка с 6-значным кодом сопряжения (`adb pair`). Ставьте `W-music.apk` через **Bugjaeger**, **WearPlay**, **Wear Installer 2** или `adb pair` + `adb install` на ПК.

## Совместимость часов

| Модель часов | Система | Поддержка |
|---|---|---|
| **Huawei Watch 3 / 3 Pro / 4 / 4 Pro** | HarmonyOS 2–4 | ✓ Полная (работает с iPhone и Android, скрипт в 1 команду) |
| **Wear OS 2 / 3** (TicWatch Pro 3, Fossil Gen 5/6, Oppo Watch, Galaxy Watch 4/5 на Wear OS 3.5) | Wear OS 2–3 | ✓ Полная (скрипт в 1 команду) |
| **Wear OS 4 / 5** (Galaxy Watch 4–8/Ultra, Pixel Watch 1–3, Xiaomi Watch 2, OnePlus Watch 2/3) | Wear OS 4–5 | ✓ Работает (установка APK через `adb pair` / Bugjaeger / WearPlay) |
| Huawei Watch GT 2–6, Watch Fit, Watch Ultimate 1 | LiteOS | ✗ Не поддерживается (RTOS) |
| Huawei Watch 5 / Ultimate 2 | HarmonyOS 5 (NEXT) | ✗ Не поддерживается (нет Android-подсистемы) |

---

## Идеи, баги и обратная связь

Нашли баг, проверили на другой модели часов или есть идея, как сделать **W-music** ещё удобнее?
Смело открывайте **[Issue](https://github.com/ortailss/w-music/issues)**!

Если сообщаете о проблеме, пожалуйста, укажите:
1. Модель часов и версию прошивки (например, `Huawei Watch 3, HarmonyOS 3.0` или `Galaxy Watch 6, Wear OS 5`).
2. Какой сервис музыки был выбран (Яндекс Музыка / YouTube Music / Jellyfin / Navidrome / SoundCloud / локальные MP3).
3. Что именно произошло (текст ошибки или фото экрана часов).

---

## Другие наши открытые проекты для часов

- **💳 [M-Кошелёк](https://ortailss.github.io/mir-wallet-hw3/)** ([GitHub](https://github.com/ortailss/mir-wallet-hw3)) — бесконтактная оплата **Mir Pay** (работает с iPhone и Android) + офлайн скидочные карты 30+ сетей РФ на **Huawei Watch 3 / 4** и **Wear OS**.
- **📷 [A-Camera](https://ortailss.github.io/a-camera/)** ([GitHub](https://github.com/ortailss/a-camera)) — управление родной «Камерой» iPhone с **Huawei Watch 3 / 4** (HarmonyOS 2–4): живой видоискатель AirPlay дома и на улице через Режим модема, Bluetooth-спуск фото/видео/Burst, таймер и плавающая кнопка поверх любых экранов (включая тренировку) с 0 приложений на iPhone.

---

*W-music — независимый проект с открытым исходным кодом, не связан с ООО «Яндекс», SoundCloud и Huawei.*
