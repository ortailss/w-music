<p align="left">
  <img src="docs/icon.png" alt="W-music" width="64" height="64" align="left" style="margin-right:16px"/>
</p>

# W-music — Standalone Offline Music Player for Smartwatches

**English** | **[Русский](README.ru.md)**

[![Website & Install Guide](https://img.shields.io/badge/Website_&_Install-ortailss.github.io-2ee58c?style=for-the-badge)](https://ortailss.github.io/w-music/)
[![Latest Release](https://img.shields.io/github/v/release/ortailss/w-music?label=Release&color=56a8ff&style=for-the-badge)](https://github.com/ortailss/w-music/releases/latest)

Ultra-lightweight (**~150 KB APK**), GMS-free, offline-first music player purpose-built for **Huawei Watch 3 / 4** (HarmonyOS 2–4) and **Wear OS** round AMOLED screens (466×466).

## Supported Music Sources (Switchable In-App)
- **Yandex Music** — 1-tap QR login via Yandex Passport (opens Yandex Go / Yandex Music on phone), playlists, likes/dislikes, infinite **My Wave** with mood presets & finger-drag **Offline Wave** count picker (5–100 tracks).
- **Navidrome / Subsonic / OpenSubsonic** — connect any self-hosted server via phone/PC QR form (salted MD5 auth, zero DRM), playlists, Starred, Random Mix, full offline downloads.
- **SoundCloud** — connect your profile via QR, browse likes/tracks/playlists, stream & download offline.
- **Local MP3 / M4A / AAC / WAV / OGG / FLAC** — built-in token-protected Wi-Fi transfer server via QR code (works from iPhone Safari, Android Chrome, Windows/macOS/Linux browsers — no companion app needed).

## Key Features (v1.1.0)
- **5 Built-in Languages** with instant in-app switching: **English, Русский, 简体中文, Español, Deutsch** (+ Auto system locale).
- **True Watch UX**: circular perimeter progress arc, native left-to-right swipe-back, rotary crown volume & list scrolling, crisp vector icons, Shuffle & Repeat.
- **Rock-Solid Background Playback on HarmonyOS & Wear OS**: `ForegroundService` (`mediaPlayback`) + `MediaSession` (native watch widget & headset buttons) + `MediaButtonReceiver` (wakes player from Bluetooth headphones after long pause at 0% idle drain) + Race-to-Idle stream cache (prevents 2.4 GHz Wi-Fi/BT dropouts).

## 1-Line Installation (Zero Pre-Installed Tools)

- **Windows (PowerShell):**
  ```powershell
  irm https://ortailss.github.io/w-music/install.ps1 | iex
  ```
- **macOS / Linux (Terminal):**
  ```sh
  curl -fsSL https://ortailss.github.io/w-music/install.sh | sh
  ```
- **iPhone (`a-Shell` / `a-Shell mini`):**
  ```sh
  python3 -c "exec(__import__('urllib.request').request.urlopen('https://ortailss.github.io/w-music/iphone-install.py').read().decode())"
  ```

## Build from Source

```bash
./build.sh
```
Pure Android SDK (`aapt2` + `javac` + `d8` + `zipalign` + `apksigner`), zero Gradle or GMS dependencies.

---

*W-music is an independent open-source project and is not affiliated with Yandex, SoundCloud, or Huawei.*
