#!/usr/bin/env sh
# W-music 1-line installer for macOS & Linux.
# Zero extra installs needed: uses built-in python3 if available, or temporarily fetches official Google ADB.
set -eu

PKG="ru.wmusic.watch"
INSTALLER_PY_URL="${WMUSIC_PY_URL:-https://ortailss.github.io/w-music/iphone-install.py}"
APK_URL="${WMUSIC_APK_URL:-https://github.com/ortailss/w-music/releases/latest/download/W-music.apk}"

echo "=== W-music Installer (macOS / Linux) ==="

# Fast path: use pure-Python zero-dependency Wi-Fi ADB installer if python3 is present
if command -v python3 >/dev/null 2>&1; then
  TMP_PY="$(mktemp "${TMPDIR:-/tmp}/wmusic-install.XXXXXX.py")"
  trap 'rm -f "$TMP_PY"' EXIT
  curl -fsSL "$INSTALLER_PY_URL" -o "$TMP_PY"
  exec python3 "$TMP_PY" "$APK_URL" < /dev/tty
fi

# Fallback (e.g. fresh macOS without python3/Xcode CLT): temporary official Google platform-tools
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/wmusic-install.XXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

if command -v adb >/dev/null 2>&1; then
  ADB="adb"
else
  OS="$(uname -s)"
  case "$OS" in
    Darwin) PT_URL="https://dl.google.com/android/repository/platform-tools-latest-darwin.zip" ;;
    Linux)  PT_URL="https://dl.google.com/android/repository/platform-tools-latest-linux.zip" ;;
    *) echo "Неподдерживаемая ОС: $OS" >&2; exit 1 ;;
  esac
  echo "Загрузка временного ADB от Google (удаляется после установки)..."
  curl -fsSL "$PT_URL" -o "$TMP_DIR/pt.zip"
  unzip -q "$TMP_DIR/pt.zip" -d "$TMP_DIR"
  ADB="$TMP_DIR/platform-tools/adb"
  chmod +x "$ADB"
fi

printf "Введите IP часов (например 192.168.1.121): " > /dev/tty
read -r TARGET < /dev/tty
[ -n "$TARGET" ] || exit 0
case "$TARGET" in
  *:*) ;;
  *) TARGET="$TARGET:5555" ;;
esac
printf '%s' "$TARGET" | grep -Eq '^(192\.168\.|10\.|172\.(1[6-9]|2[0-9]|3[0-1])\.)[0-9]{1,3}\.[0-9]{1,3}:[0-9]{2,5}$' || {
  echo "Ошибка: разрешены только локальные IPv4 адреса (например 192.168.1.121)" >&2
  exit 1
}

echo "Скачивание W-music.apk..."
curl -fsSL "$APK_URL" -o "$TMP_DIR/W-music.apk"
MAGIC="$(od -An -tx1 -N4 "$TMP_DIR/W-music.apk" | tr -d ' \n')"
[ "$MAGIC" = "504b0304" ] || { echo "Ошибка: скачанный файл не является корректным APK" >&2; exit 1; }

echo "Подключение к $TARGET (подтвердите отладку на экране часов)..."
"$ADB" connect "$TARGET"
sleep 2
"$ADB" -s "$TARGET" wait-for-device

echo "Установка W-music..."
OUT="$("$ADB" -s "$TARGET" install -r "$TMP_DIR/W-music.apk" 2>&1 || true)"
case "$OUT" in
  *Success*) ;;
  *)
    "$ADB" -s "$TARGET" shell pm disable-user --user 0 com.android.packageinstaller >/dev/null 2>&1 || true
    OUT="$("$ADB" -s "$TARGET" install -r "$TMP_DIR/W-music.apk" 2>&1 || true)"
    "$ADB" -s "$TARGET" shell pm enable com.android.packageinstaller >/dev/null 2>&1 || true
    ;;
esac

case "$OUT" in
  *Success*) echo "✓ W-music установлен!" ;;
  *) echo "Ошибка установки: $OUT" >&2; exit 1 ;;
esac

"$ADB" -s "$TARGET" shell pm enable com.android.packageinstaller >/dev/null 2>&1 || true
"$ADB" -s "$TARGET" shell dumpsys deviceidle whitelist "+$PKG" >/dev/null 2>&1 || true
"$ADB" -s "$TARGET" shell cmd appops set "$PKG" RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true
"$ADB" -s "$TARGET" shell cmd appops set "$PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true
"$ADB" -s "$TARGET" shell cmd appops set "$PKG" WAKE_LOCK allow >/dev/null 2>&1 || true
"$ADB" -s "$TARGET" shell cmd appops set "$PKG" REQUEST_INSTALL_PACKAGES allow >/dev/null 2>&1 || true
"$ADB" -s "$TARGET" shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1 || true

echo "✓ Готово! W-music запущен на часах."
echo "Совет: выключите «Отладку по Wi-Fi» на часах ради экономии батареи."
