#!/usr/bin/env bash
# Offline Android 16/17 APK packager (arm64-v8a, 16KB-aligned, persistent keystore, auto versionCode)
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
BUILD_TOOLS="${ANDROID_BUILD_TOOLS:-$(ls -d "$ANDROID_HOME"/build-tools/* 2>/dev/null | sort -V | tail -n 1)}"
PLATFORM_JAR="${ANDROID_PLATFORM_JAR:-$ANDROID_HOME/platforms/android-36/android.jar}"
if [[ ! -f "$PLATFORM_JAR" ]]; then
  PLATFORM_JAR="$(ls "$ANDROID_HOME"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n 1)"
fi
ABI="${ANDROID_ABI:-arm64-v8a}"

AAPT2="$BUILD_TOOLS/aapt2"
D8="$BUILD_TOOLS/d8"
ZIPALIGN="$BUILD_TOOLS/zipalign"
APKSIGNER="$BUILD_TOOLS/apksigner"

WORK_DIR="$PROJECT_DIR/build/apk"
DIST_DIR="$PROJECT_DIR/dist/android"
KEYSTORE="$DIST_DIR/debug.keystore"
NATIVE_SO="$PROJECT_DIR/build/android/libpcmanfm_core.so"

mkdir -p "$WORK_DIR/res_compiled" "$WORK_DIR/gen" "$WORK_DIR/classes" "$WORK_DIR/dex" "$WORK_DIR/stage/lib/$ABI" "$DIST_DIR"

if [[ ! -f "$NATIVE_SO" ]]; then
  "$PROJECT_DIR/scripts/android-build.sh"
fi

GIT_REV_COUNT="$(git -C "$PROJECT_DIR" rev-list --count HEAD 2>/dev/null || echo 1)"
GIT_SHORT_SHA="$(git -C "$PROJECT_DIR" rev-parse --short HEAD 2>/dev/null || echo dev)"
VERSION_CODE="${PCMANFM_VERSION_CODE:-$GIT_REV_COUNT}"
VERSION_NAME="${PCMANFM_VERSION_NAME:-1.4.0-android-${GIT_SHORT_SHA}}"

echo ">>> Packaging PCManFM Android APK (versionCode=$VERSION_CODE, versionName=$VERSION_NAME)"

rm -rf "$WORK_DIR/res_compiled" "$WORK_DIR/gen" "$WORK_DIR/classes" "$WORK_DIR/dex" "$WORK_DIR/stage"
mkdir -p "$WORK_DIR/res_compiled" "$WORK_DIR/gen" "$WORK_DIR/classes" "$WORK_DIR/dex" "$WORK_DIR/stage/lib/$ABI"

"$AAPT2" compile --dir "$PROJECT_DIR/android/res" -o "$WORK_DIR/res_compiled/res.zip"
"$AAPT2" link \
  -I "$PLATFORM_JAR" \
  --manifest "$PROJECT_DIR/android/AndroidManifest.xml" \
  --replace-version \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME" \
  --java "$WORK_DIR/gen" \
  -o "$WORK_DIR/base.apk" \
  "$WORK_DIR/res_compiled/res.zip"

find "$PROJECT_DIR/android/src" "$WORK_DIR/gen" -name "*.java" > "$WORK_DIR/sources.list"
javac \
  -source 11 -target 11 \
  -classpath "$PLATFORM_JAR" \
  -d "$WORK_DIR/classes" \
  @"$WORK_DIR/sources.list"

find "$WORK_DIR/classes" -name "*.class" > "$WORK_DIR/classes.list"
"$D8" \
  --min-api 36 \
  --lib "$PLATFORM_JAR" \
  --output "$WORK_DIR/dex" \
  @"$WORK_DIR/classes.list"

cp "$WORK_DIR/base.apk" "$WORK_DIR/unsigned.apk"
cp "$NATIVE_SO" "$WORK_DIR/stage/lib/$ABI/libpcmanfm_core.so"
cp "$WORK_DIR/dex/classes.dex" "$WORK_DIR/stage/classes.dex"

(
  cd "$WORK_DIR/stage"
  zip -q -u "$WORK_DIR/unsigned.apk" classes.dex
  zip -q -u -0 "$WORK_DIR/unsigned.apk" "lib/$ABI/libpcmanfm_core.so"
)

"$ZIPALIGN" -f -P 16 4 "$WORK_DIR/unsigned.apk" "$WORK_DIR/aligned.apk"

if [[ ! -f "$KEYSTORE" ]]; then
  echo ">>> Generating persistent debug keystore at $KEYSTORE"
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -storepass android \
    -alias androiddebugkey \
    -keypass android \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -dname "CN=PCManFM Android Debug,O=LXDE,C=US"
fi

OUT_APK="$DIST_DIR/pcmanfm-android-arm64.apk"
"$APKSIGNER" sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:android \
  --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --out "$OUT_APK" \
  "$WORK_DIR/aligned.apk"

if [[ -x "$PROJECT_DIR/scripts/android-preflight.sh" ]]; then
  "$PROJECT_DIR/scripts/android-preflight.sh" "$OUT_APK"
else
  "$ZIPALIGN" -c -P 16 4 "$OUT_APK"
  "$APKSIGNER" verify --verbose "$OUT_APK" | grep -E "Verifies|Verified using"
fi

echo ">>> PCManFM Android APK ready:"
ls -lh "$OUT_APK"
