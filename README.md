# W-music

Лёгкий офлайн-ориентированный клиент **Яндекс Музыки** для умных часов **Huawei Watch 3 / 4** (HarmonyOS 2–4, Android 10 без GMS) и **Wear OS**.

## Возможности прототипа (v0.1.0-alpha)
- **Вход по QR-коду через Яндекс Паспорт** — сканирование камерой открывает Яндекс Go / Яндекс Музыку с нативным подтверждением в 1 тап (+ резервный режим `ya.ru/device`).
- **Offline-first интерфейс** под круглый AMOLED-экран 466×466 (поддержка вращения коронки).
- **Скачивание плейлистов и «Мне нравится»** в MP3 (192 / 320 kbps), управление памятью и очистка кэша.
- **«Моя волна»** (`rotor/session/new`).
- **Фоновый аудиоплеер** (`ForegroundService` `mediaPlayback` + `MediaSession` + `AudioFocus` + `PARTIAL_WAKE_LOCK` + автопауза при отключении Bluetooth-наушников).
- **Диагностика и автовыгрузка логов** (`DiagLog` → dev-сервер `tools/dev-server.py`, heartbeat каждые 30 секунд).

## Сборка

```bash
./build.sh
```

Собирает и подписывает `W-music.apk` чистым Android SDK (`aapt2` + `javac` + `d8` + `zipalign` + `apksigner`).
