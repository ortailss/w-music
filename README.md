<p align="left">
  <img src="docs/icon.png" alt="W-music" width="64" height="64" align="left" style="margin-right:16px"/>
</p>

# W-music — офлайн Яндекс Музыка и MP3-плеер для умных часов

Лёгкий автономный клиент **Яндекс Музыки** и локальный аудиоплеер для **Huawei Watch 3 / 4** (HarmonyOS 2–4, Android 10 без GMS) и **Wear OS**. Вес APK — **~130 КБ**, чистый Android без Google Play Services и тяжёлых фреймворков.

## Возможности (v1.0.0)
- **Offline-first интерфейс под круглый AMOLED 466×466**: нативный свайп-назад, управление громкостью коронкой часов, круговая дуга прогресса трека, единые векторные иконки.
- **Вход по QR через Яндекс Паспорт**: сканирование камерой открывает Яндекс Go / Музыку с подтверждением в 1 тап (+ резервный вход по коду `ya.ru/device`).
- **Полноценные офлайн-плейлисты**: группировка «Скачанного» по плейлистам, фоновое скачивание целого плейлиста в `ForegroundService` (128 / 192 / 320 kbps), удаление отдельного плейлиста в 1 тап.
- **Прокачанная «Моя волна»**: выбор настроения (Обычная, Бодрое/Бег, Весёлое, Спокойное, Грустное), бесконечная автоподгрузка и фидбек (`trackFinished` / `skip` / `like` / `dislike`), плюс **«Волна в дорогу»** с прокруткой числа треков (5–100) прямо пальцем.
- **Своя музыка с iPhone, Android и ПК**: встроенный Wi-Fi загрузчик по QR-коду (MP3 / M4A / AAC / WAV / OGG / FLAC) с одноразовым токеном и защитой от path traversal.
- **Надёжный фон и гарнитура**: `ForegroundService` (`mediaPlayback`) + `MediaSession` + `MediaButtonReceiver` (пробуждение с кнопки Bluetooth-наушников после паузы при 0% расхода в простое) + Race-to-Idle кэш с предзагрузкой 2 треков.

## Установка с iPhone / ПК / Android (без Bugjaeger и ADB)

```bash
python3 -c "exec(__import__('urllib.request').request.urlopen('http://192.168.1.112:8765/iphone-install.py').read().decode())"
```
*(После публикации на GitHub Pages — замените URL на `https://ortailss.github.io/w-music/iphone-install.py`.)*

## Сборка из исходников

```bash
./build.sh
```

## Безопасность
- `android:allowBackup="false"`, строгий `network_security_config.xml` (все домены Яндекса только по HTTPS).
- Автовыгрузка диагностических логов отключена по умолчанию (`DiagLog.isAutoUploadEnabled() == false`).
- Встроенный Wi-Fi загрузчик музыки работает только пока открыт его экран, принимает соединения только из приватной локальной сети и требует случайный одноразовый токен (`SecureRandom`, constant-time проверка).
