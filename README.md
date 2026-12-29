<p align="left">
  <img src="docs/icon.png" alt="W-music" width="64" height="64" align="left" style="margin-right:16px"/>
</p>

# W-music — Standalone Offline Music Player for Smartwatches

**English** | **[Русский](README.ru.md)**

[![Website & Install Guide](https://img.shields.io/badge/Website_&_Install-ortailss.github.io-2ee58c?style=for-the-badge)](https://ortailss.github.io/w-music/)
[![Latest Release](https://img.shields.io/github/v/release/ortailss/w-music?label=Release&color=56a8ff&style=for-the-badge)](https://github.com/ortailss/w-music/releases/latest)
[![Issues](https://img.shields.io/github/issues/ortailss/w-music?label=Bugs_&_Ideas&color=ffb433&style=for-the-badge)](https://github.com/ortailss/w-music/issues)

Ultra-lightweight (**~205 KB APK**), GMS-free, offline-first music player purpose-built for **Huawei Watch 3 / 4** (HarmonyOS 2–4, works with iPhone & Android) and **Wear OS 2–5** round AMOLED screens (466×466).

👉 **Step-by-step install guide (Windows · macOS · Linux · iPhone · Android):** **[https://ortailss.github.io/w-music/](https://ortailss.github.io/w-music/)**

---

## Supported Music Sources (6 Sources, Switchable In-App)
- **Yandex Music** — 1-tap QR login via Yandex Passport (opens Yandex Go / Yandex Music on phone), playlists, likes/dislikes, infinite **My Wave** with mood presets & finger-drag **Offline Wave** count picker (5–100 tracks).
- **YouTube Music** — works immediately with **zero login & zero GMS** (live Charts, 1-tap **YT Mix** radio, public playlists/queries via Wi-Fi QR) + optional **PC/browser Cookie (`SAPISIDHASH`) sign-in** to unlock Liked Music, private library playlists & ❤️ likes from the watch; direct M4A streaming & offline downloads.
- **Jellyfin** — official open REST API with passwordless **Quick Connect** (6-digit code) or username/password login (token-only storage, never stores plaintext password), Favorites (with Heart toggle), Recently Added, playlists, **Jellyfin Mix** & offline downloads.
- **Navidrome / Subsonic / OpenSubsonic** — connect any self-hosted server via phone/PC QR form (salted MD5 auth, zero DRM), playlists, Starred, Random Mix & full offline downloads.
- **SoundCloud** — link your profile via QR, browse likes/tracks/playlists, stream & download offline.
- **Local MP3 / M4A / AAC / WAV / OGG / FLAC** — built-in token-protected **5-language Wi-Fi transfer server** via QR code: drag-and-drop individual files or **entire music folders (automatically created as playlists on your watch)** from iPhone Safari, Android Chrome, or desktop browsers.

## Key Features (v2.2.0 — Radial Aura UI)
- **Radial Aura Watch Design** — 1-screen 2×2 vector home hub (with adaptive 1-tap tile per streaming source: My Wave / YT Mix / Jellyfin Mix / Daily Mix / SC Likes / MP3 Mix), dynamic source aura glow, progress ring integrated around the morphing Play/Pause button, right-edge crown volume arc, curved round lists with gradient cover badges, and spring tap feedback.
- **5 Built-in Languages** with instant in-app switching: **English, Русский, 简体中文, Español, Deutsch** (+ Auto system locale).
- **In-App Self-Updates** — check & install new versions straight from the watch via GitHub Releases with SHA-256 signing certificate verification (works on Huawei Watch 3/4 via local ADB and on Wear OS via PackageInstaller).
- **True Watch UX** — circular perimeter progress arc, native left-to-right swipe-back, rotary crown volume & scrolling, unified vector icons, Shuffle & Repeat.
- **Rock-Solid Background Playback** — `ForegroundService` (`mediaPlayback`) + `MediaSession` (native watch widget & headset buttons) + `MediaButtonReceiver` (wakes player from Bluetooth headphones after pause at 0% idle drain) + Race-to-Idle stream cache.

## 1-Line Installation (Zero Pre-Installed Tools)

- **Windows (PowerShell 5.1 / 7+, SHA-256 verified):**
  ```powershell
  [Net.ServicePointManager]::SecurityProtocol=3072;$b=(New-Object Net.WebClient).DownloadData('https://github.com/ortailss/w-music/releases/download/v2.2.0/install.ps1');if(([BitConverter]::ToString([Security.Cryptography.SHA256]::Create().ComputeHash($b))-replace'-').ToLower()-ne'27af46d26b3e77fa05583c7659181334bd5503847bdcb9ee5b7eed8b988323c9'){throw 'SHA-256 mismatch'};iex([Text.Encoding]::UTF8.GetString($b))
  ```
- **macOS / Linux (Terminal, SHA-256 verified):**
  ```sh
  f=$(mktemp) && curl -fsSL https://github.com/ortailss/w-music/releases/download/v2.2.0/install.sh -o "$f" && [ "$( (sha256sum "$f" 2>/dev/null || shasum -a 256 "$f") | awk '{print $1}')" = "6139429ab2998dbb96f5505d7282cbfbd5dbf9853b3d47d36edece4f3c95308d" ] && sh "$f" < /dev/tty; rm -f "$f"
  ```
- **iPhone (`a-Shell` / `a-Shell mini`, SHA-256 verified):**
  ```sh
  python3 -c "import hashlib,urllib.request;d=urllib.request.urlopen('https://github.com/ortailss/w-music/releases/download/v2.2.0/iphone-install.py').read();assert hashlib.sha256(d).hexdigest()=='d2fa9b4f06bfc7fc125dedcc89e1e2f2595cf9b6f99a4c1ba84e40e387373a12','SHA-256 mismatch';exec(d.decode())"
  ```

> **Wear OS 4 / 5 note** (Galaxy Watch 5/6/7/8, Pixel Watch 2/3, OnePlus Watch 2/3, Xiaomi Watch 2, TicWatch Pro 5): `W-music.apk` works fully, but Wear OS 4/5 requires a 6-digit wireless pairing code (`adb pair`) instead of classic port `5555`. Install `W-music.apk` via **Wear Installer 2**, **Bugjaeger**, **WearPlay**, or `adb pair` + `adb install` on PC.

## Supported Smartwatches

| Smartwatch | OS | Status |
|---|---|---|
| **Huawei Watch 3 / 3 Pro / 4 / 4 Pro** | HarmonyOS 2–4 | ✓ Full (works with iPhone & Android, 1-line install) |
| **Wear OS 2 / 3** (TicWatch Pro 3, Fossil Gen 5/6, Oppo Watch, Galaxy Watch 4/5 on Wear OS 3.5) | Wear OS 2–3 | ✓ Full (1-line install) |
| **Wear OS 4 / 5** (Galaxy Watch 4–8/Ultra, Pixel Watch 1–3, Xiaomi Watch 2, OnePlus Watch 2/3) | Wear OS 4–5 | ✓ Works (install APK via `adb pair` / Bugjaeger / Wear Installer 2) |
| Huawei Watch GT 2–6, Watch Fit, Watch Ultimate 1 | LiteOS | ✗ Not supported (RTOS) |
| Huawei Watch 5 / Ultimate 2 | HarmonyOS 5 (NEXT) | ✗ Not supported (no Android subsystem) |

## Build from Source

```bash
./build.sh
```
Pure Android SDK (`aapt2` + `javac` + `d8` + `zipalign` + `apksigner`), zero Gradle or GMS dependencies.

---

## Ideas, Bugs & Feedback

Found a bug, tested W-music on another watch model, or have a feature idea?
Feel free to open an **[Issue](https://github.com/ortailss/w-music/issues)**!

When reporting a bug, please include:
1. Watch model & OS version (e.g. `Huawei Watch 3 Pro, HarmonyOS 3.0` or `Galaxy Watch 6, Wear OS 5`).
2. Active music source (Yandex Music / YouTube Music / Jellyfin / Navidrome / SoundCloud / Local MP3).
3. What happened (error text or photo of the watch screen).

---

## Other Open-Source Smartwatch Projects by Us

- **💳 [M-Кошелёк (M-Wallet)](https://ortailss.github.io/mir-wallet-hw3/)** ([GitHub](https://github.com/ortailss/mir-wallet-hw3)) — contactless **Mir Pay** NFC payments + offline loyalty / discount cards (30+ Russian retail chains) for **Huawei Watch 3 / 4** (iPhone & Android) and **Wear OS**.
- **📷 [A-Camera](https://ortailss.github.io/a-camera/)** ([GitHub](https://github.com/ortailss/a-camera)) — control native iPhone Camera from **Huawei Watch 3 / 4** (HarmonyOS 2–4): live AirPlay viewfinder at home and outdoors via Personal Hotspot, Bluetooth shutter for photo/video/Burst, timer, and floating overlay button over any screen (including workouts) with zero iPhone apps.

---

*W-music is an independent open-source community project and is not affiliated with Yandex, SoundCloud, or Huawei.*
