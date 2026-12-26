#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"
SDK_DIR="${ANDROID_SDK_ROOT:-/home/orlogic/.local/share/android-sdk}"
BUILD_TOOLS="$SDK_DIR/build-tools/34.0.0"
PLATFORM_JAR="$SDK_DIR/platforms/android-29/android.jar"

JAVA_HOME="$(mise where java@temurin-17)"
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$BUILD_TOOLS:$PATH"

BUILD_DIR="$ROOT_DIR/build"
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/res_compiled" "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex"

# 1. Compile resources with aapt2
aapt2 compile --dir "$ROOT_DIR/res" -o "$BUILD_DIR/res_compiled/resources.zip"

# 2. Link resources and generate R.java + base APK
aapt2 link \
  -I "$PLATFORM_JAR" \
  --manifest "$ROOT_DIR/AndroidManifest.xml" \
  -o "$BUILD_DIR/app-unaligned.apk" \
  --java "$BUILD_DIR/gen" \
  --min-sdk-version 26 \
  --target-sdk-version 29 \
  "$BUILD_DIR/res_compiled/resources.zip"

# 3. Compile Java sources
find "$ROOT_DIR/src" "$BUILD_DIR/gen" -name "*.java" > "$BUILD_DIR/sources.txt"
javac \
  -encoding UTF-8 \
  -source 1.8 -target 1.8 \
  -bootclasspath "$PLATFORM_JAR:$BUILD_TOOLS/core-lambda-stubs.jar" \
  -classpath "$PLATFORM_JAR" \
  -d "$BUILD_DIR/classes" \
  @"$BUILD_DIR/sources.txt"

# 4. Convert .class files to classes.dex with d8
CLASS_FILES=()
while IFS= read -r -d '' f; do
  CLASS_FILES+=("$f")
done < <(find "$BUILD_DIR/classes" -name "*.class" -print0)

d8 \
  --release \
  --min-api 26 \
  --lib "$PLATFORM_JAR" \
  --output "$BUILD_DIR/dex" \
  "${CLASS_FILES[@]}"

# 5. Add classes.dex into APK
(cd "$BUILD_DIR/dex" && zip -q -u "$BUILD_DIR/app-unaligned.apk" classes.dex)

# 6. Align APK
zipalign -f -p 4 "$BUILD_DIR/app-unaligned.apk" "$BUILD_DIR/app-aligned.apk"

# 7. Sign with v1+v2+v3
[ -f "$ROOT_DIR/.env.local" ] && source "$ROOT_DIR/.env.local"
KEYSTORE="${KEYSTORE_PATH:-$ROOT_DIR/w-music.jks}"
KEY_ALIAS="${KEYSTORE_ALIAS:-wmusic}"
if [ -z "${KEYSTORE_PASS:-}" ]; then
  KEYSTORE_PASS="$(openssl rand -hex 16)"
  printf 'KEYSTORE_PASS=%s\n' "$KEYSTORE_PASS" > "$ROOT_DIR/.env.local"
  chmod 600 "$ROOT_DIR/.env.local"
fi
export KEYSTORE_PASS

if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair \
    -keystore "$KEYSTORE" \
    -storepass:env KEYSTORE_PASS \
    -keypass:env KEYSTORE_PASS \
    -alias "$KEY_ALIAS" \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -dname "CN=W-music Watch, OU=Watch, O=W-music, L=Moscow, C=RU"
  chmod 600 "$KEYSTORE"
fi

OUT_APK="$ROOT_DIR/W-music.apk"
apksigner sign \
  --ks "$KEYSTORE" \
  --ks-pass env:KEYSTORE_PASS \
  --key-pass env:KEYSTORE_PASS \
  --ks-key-alias "$KEY_ALIAS" \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$OUT_APK" \
  "$BUILD_DIR/app-aligned.apk"

apksigner verify --verbose "$OUT_APK" | head -n 8
ls -lh "$OUT_APK"
