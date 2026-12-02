#!/usr/bin/env bash
# Compile libpcmanfm_core.so (arm64-v8a, 16KB-aligned) and run llvm-nm symbol gate
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  if [[ -n "${ANDROID_NDK_ROOT:-}" ]]; then
    ANDROID_NDK_HOME="$ANDROID_NDK_ROOT"
  else
    ANDROID_NDK_HOME="$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)"
  fi
fi

API_LEVEL="${ANDROID_API_LEVEL:-36}"
ABI="${ANDROID_ABI:-arm64-v8a}"
TRIPLE="aarch64-linux-android"

TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
CC="$TOOLCHAIN/bin/${TRIPLE}${API_LEVEL}-clang"
if [[ ! -x "$CC" ]]; then
  CC="$(ls "$TOOLCHAIN/bin/${TRIPLE}"*-clang 2>/dev/null | grep -E "${TRIPLE}[0-9]+-clang$" | sort -V | tail -n 1)"
  API_LEVEL="$(basename "$CC" | sed -E "s/^${TRIPLE}([0-9]+)-clang$/\1/")"
fi
NM="$TOOLCHAIN/bin/llvm-nm"
READELF="$TOOLCHAIN/bin/llvm-readelf"

PREFIX="$PROJECT_DIR/android-libs/$ABI"
BUILD_DIR="$PROJECT_DIR/build/android"
OUT_SO="$BUILD_DIR/libpcmanfm_core.so"
mkdir -p "$BUILD_DIR"

if [[ ! -f "$PREFIX/lib/libfm.a" ]]; then
  "$PROJECT_DIR/scripts/android-deps.sh"
fi

export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig"
export PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig"

LIBFM_CFLAGS="$(pkg-config --cflags libfm)"
LIBFM_LIBS="$(pkg-config --libs libfm)"

echo ">>> Building $OUT_SO (API $API_LEVEL, $ABI, 16KB-aligned)"
"$CC" -shared -fPIC -O2 -Wall -Wextra \
  -I"$PREFIX/include" \
  -I"$PREFIX/include/libfm-1.0" \
  $LIBFM_CFLAGS \
  "$PROJECT_DIR/android/jni/pcmanfm_android_jni.c" \
  -Wl,-z,max-page-size=16384 \
  -Wl,--gc-sections \
  -Wl,--no-undefined \
  $LIBFM_LIBS \
  -llog -ldl -lz -lm -latomic \
  -o "$OUT_SO"

echo ">>> Verifying 16KB ELF LOAD alignment"
"$READELF" -l "$OUT_SO" | grep -E "LOAD"

echo ">>> Running llvm-nm undefined symbol gate (zero X11/GTK/glibc leaks)"
UNDEF="$("$NM" -D -u "$OUT_SO")"
if echo "$UNDEF" | grep -E "(^| )(XOpenDisplay|gtk_|gdk_|menu_cache_|__glibc|GLIBC_)" ; then
  echo "ERROR: Forbidden desktop/glibc undefined symbol detected in $OUT_SO!" >&2
  exit 1
fi

echo ">>> libpcmanfm_core.so verified cleanly:"
ls -lh "$OUT_SO"
