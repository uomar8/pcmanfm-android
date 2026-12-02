#!/usr/bin/env bash
# Self-contained cross-compilation of arm64-v8a dependencies (libffi, pcre2, glib-2.0, headless libfm)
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
if [[ -z "$ANDROID_NDK_HOME" || ! -d "$ANDROID_NDK_HOME" ]]; then
  echo "Error: Android NDK not found under $ANDROID_HOME/ndk" >&2
  exit 1
fi

API_LEVEL="${ANDROID_API_LEVEL:-36}"
ABI="${ANDROID_ABI:-arm64-v8a}"
TRIPLE="aarch64-linux-android"
CPU_FAMILY="aarch64"
CPU="armv8-a"

TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
SYSROOT="$TOOLCHAIN/sysroot"
export CC="$TOOLCHAIN/bin/${TRIPLE}${API_LEVEL}-clang"
if [[ ! -x "$CC" ]]; then
  # Fallback to highest available API level in NDK (e.g. API 35 on NDK r28)
  CC="$(ls "$TOOLCHAIN/bin/${TRIPLE}"*-clang 2>/dev/null | grep -E "${TRIPLE}[0-9]+-clang$" | sort -V | tail -n 1)"
  API_LEVEL="$(basename "$CC" | sed -E "s/^${TRIPLE}([0-9]+)-clang$/\1/")"
fi
export CXX="$TOOLCHAIN/bin/${TRIPLE}${API_LEVEL}-clang++"
export AR="$TOOLCHAIN/bin/llvm-ar"
export RANLIB="$TOOLCHAIN/bin/llvm-ranlib"
export STRIP="$TOOLCHAIN/bin/llvm-strip"
export NM="$TOOLCHAIN/bin/llvm-nm"

PREFIX="$PROJECT_DIR/android-libs/$ABI"
SRC_DIR="$PROJECT_DIR/build/deps-src"
BUILD_DIR="$PROJECT_DIR/build/deps-build-$ABI"
PKG_CONFIG_DIR="$PREFIX/lib/pkgconfig"
CROSS_FILE="$PREFIX/meson-cross.ini"
JOBS="$(nproc 2>/dev/null || echo 4)"

mkdir -p "$PKG_CONFIG_DIR" "$PREFIX/include" "$SRC_DIR" "$BUILD_DIR"

# Fast-path: reuse local prebuilt glib-2.0 if present on dev VM
if [[ ! -f "$PKG_CONFIG_DIR/gio-unix-2.0.pc" && -d "/home/antigravity/xemu/android-libs/$ABI/lib/pkgconfig" ]]; then
  echo ">>> Staging prebuilt arm64-v8a glib-2.0 / libffi / pcre2 into $PREFIX"
  cp -a "/home/antigravity/xemu/android-libs/$ABI/include/." "$PREFIX/include/"
  cp -a "/home/antigravity/xemu/android-libs/$ABI/lib/." "$PREFIX/lib/"
  for pc in "$PKG_CONFIG_DIR/"*.pc; do
    sed -i "s|/home/antigravity/xemu/android-libs/$ABI|$PREFIX|g" "$pc"
  done
fi

export PKG_CONFIG_LIBDIR="$PKG_CONFIG_DIR"
export PKG_CONFIG_PATH="$PKG_CONFIG_DIR"
COMMON_CFLAGS="-O2 -fPIC -I$PREFIX/include -Wno-error"
COMMON_LDFLAGS="-L$PREFIX/lib -Wl,-z,max-page-size=16384"

# Provide zlib.pc for NDK's built-in libz
if [[ ! -f "$PKG_CONFIG_DIR/zlib.pc" ]]; then
  cat > "$PKG_CONFIG_DIR/zlib.pc" <<EOF
prefix=$SYSROOT/usr
exec_prefix=\${prefix}
libdir=\${exec_prefix}/lib
includedir=\${prefix}/include

Name: zlib
Description: Android NDK built-in zlib
Version: 1.3.1
Libs: -lz
EOF
fi

cat > "$CROSS_FILE" <<EOF
[binaries]
c = '$CC'
cpp = '$CXX'
ar = '$AR'
strip = '$STRIP'
nm = '$NM'
pkg-config = 'pkg-config'
cmake = '$(command -v cmake || echo cmake)'

[built-in options]
c_args = ['-fPIC', '-O2', '-I$PREFIX/include']
cpp_args = ['-fPIC', '-O2', '-I$PREFIX/include']
c_link_args = ['-L$PREFIX/lib', '-Wl,-z,max-page-size=16384']
cpp_link_args = ['-L$PREFIX/lib', '-Wl,-z,max-page-size=16384']

[properties]
pkg_config_libdir = '$PKG_CONFIG_DIR'
needs_exe_wrapper = true

[host_machine]
system = 'android'
cpu_family = '$CPU_FAMILY'
cpu = '$CPU'
endian = 'little'
EOF

fetch_and_extract() {
  local name="$1"
  local url="$2"
  local archive="$SRC_DIR/$(basename "$url")"
  local target_dir="$SRC_DIR/$name"
  if [[ -d "$target_dir" ]]; then return; fi
  if [[ ! -f "$archive" ]]; then
    echo ">>> Downloading $name"
    curl -fSL "$url" -o "$archive"
  fi
  mkdir -p "$target_dir"
  tar -xf "$archive" -C "$target_dir" --strip-components=1
}

# 1. libffi 3.4.6
if [[ ! -f "$PKG_CONFIG_DIR/libffi.pc" ]]; then
  fetch_and_extract "libffi-3.4.6" "https://github.com/libffi/libffi/releases/download/v3.4.6/libffi-3.4.6.tar.gz"
  rm -rf "$BUILD_DIR/libffi" && mkdir -p "$BUILD_DIR/libffi"
  (
    cd "$BUILD_DIR/libffi"
    CFLAGS="$COMMON_CFLAGS" LDFLAGS="$COMMON_LDFLAGS" \
      "$SRC_DIR/libffi-3.4.6/configure" --host="$TRIPLE" --prefix="$PREFIX" --enable-static --disable-shared --disable-docs
    make -j"$JOBS" && make install
  )
fi

# 2. pcre2 10.44
if [[ ! -f "$PKG_CONFIG_DIR/libpcre2-8.pc" ]]; then
  fetch_and_extract "pcre2-10.44" "https://github.com/PCRE2Project/pcre2/releases/download/pcre2-10.44/pcre2-10.44.tar.gz"
  rm -rf "$BUILD_DIR/pcre2"
  cmake -S "$SRC_DIR/pcre2-10.44" -B "$BUILD_DIR/pcre2" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM="android-$API_LEVEL" \
    -DCMAKE_INSTALL_PREFIX="$PREFIX" \
    -DCMAKE_C_FLAGS="-fPIC -O2" \
    -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384" \
    -DBUILD_SHARED_LIBS=OFF \
    -DPCRE2_BUILD_PCRE2_8=ON \
    -DPCRE2_BUILD_PCRE2GREP=OFF \
    -DPCRE2_BUILD_TESTS=OFF \
    -DPCRE2_SUPPORT_JIT=OFF
  cmake --build "$BUILD_DIR/pcre2" -j"$JOBS"
  cmake --install "$BUILD_DIR/pcre2"
fi

# 3. glib 2.82.4 (static, no NLS/libmount/selinux)
if [[ ! -f "$PKG_CONFIG_DIR/glib-2.0.pc" ]]; then
  fetch_and_extract "glib-2.82.4" "https://download.gnome.org/sources/glib/2.82/glib-2.82.4.tar.xz"
  rm -rf "$BUILD_DIR/glib"
  meson setup "$BUILD_DIR/glib" "$SRC_DIR/glib-2.82.4" \
    --cross-file="$CROSS_FILE" \
    --prefix="$PREFIX" \
    --libdir=lib \
    --default-library=static \
    --buildtype=release \
    -Dnls=disabled \
    -Dtests=false \
    -Dinstalled_tests=false \
    -Dintrospection=disabled \
    -Dlibmount=disabled \
    -Dselinux=disabled \
    -Dxattr=false \
    -Dlibelf=disabled \
    -Dman-pages=disabled \
    -Ddtrace=disabled \
    -Dsystemtap=disabled \
    -Dsysprof=disabled
  ninja -C "$BUILD_DIR/glib" -j"$JOBS"
  ninja -C "$BUILD_DIR/glib" install
fi

# Header-only menu-cache.h stub (Android does not use XDG menu-cache daemon)
if [[ ! -f "$PREFIX/include/menu-cache.h" ]]; then
  cat > "$PREFIX/include/menu-cache.h" << 'EOF'
#ifndef __MENU_CACHE_STUB_H__
#define __MENU_CACHE_STUB_H__
#include <glib.h>
typedef struct _MenuCacheItem MenuCacheItem;
typedef struct _MenuCacheDir  MenuCacheDir;
typedef struct _MenuCacheApp  MenuCacheApp;
typedef enum {
    MENU_CACHE_TYPE_NONE = 0,
    MENU_CACHE_TYPE_DIR  = 1,
    MENU_CACHE_TYPE_APP  = 2,
    MENU_CACHE_TYPE_SEP  = 3
} MenuCacheType;
#define MENU_CACHE_ITEM(x) ((MenuCacheItem*)(x))
#define MENU_CACHE_DIR(x)  ((MenuCacheDir*)(x))
#define MENU_CACHE_APP(x)  ((MenuCacheApp*)(x))
#define MENU_CACHE_CHECK_VERSION(a,b,c) 1
static inline const char* menu_cache_item_get_icon(MenuCacheItem* item) { (void)item; return NULL; }
static inline const char* menu_cache_item_get_name(MenuCacheItem* item) { (void)item; return NULL; }
static inline MenuCacheType menu_cache_item_get_type(MenuCacheItem* item) { (void)item; return MENU_CACHE_TYPE_NONE; }
static inline char* menu_cache_item_get_file_path(MenuCacheItem* item) { (void)item; return NULL; }
static inline gboolean menu_cache_dir_is_visible(MenuCacheDir* dir) { (void)dir; return FALSE; }
static inline gboolean menu_cache_app_get_is_visible(MenuCacheApp* app, guint32 flags) { (void)app; (void)flags; return FALSE; }
#endif
EOF
fi

# 4. Headless libfm
if [[ ! -f "$PREFIX/lib/libfm.a" ]]; then
  LIBFM_DIR="$SRC_DIR/libfm"
  if [[ ! -d "$LIBFM_DIR/.git" ]]; then
    echo ">>> Cloning lxde/libfm"
    git clone --depth 1 https://github.com/lxde/libfm.git "$LIBFM_DIR"
  fi
  echo ">>> Configuring & building headless libfm for ${TRIPLE}${API_LEVEL}"
  (
    cd "$LIBFM_DIR"
    export CFLAGS="$COMMON_CFLAGS"
    export LDFLAGS="$COMMON_LDFLAGS"
    if [[ ! -f configure ]]; then
      NOCONFIGURE=1 ./autogen.sh
    fi
    if [[ ! -f Makefile ]]; then
      ./configure \
        --host="$TRIPLE" \
        --prefix="$PREFIX" \
        --without-gtk \
        --disable-udisks \
        --disable-exif \
        --disable-demo \
        --disable-old-actions \
        --disable-gtk-doc \
        --enable-static \
        --disable-shared \
        MENU_CACHE_CFLAGS=" " \
        MENU_CACHE_LIBS=" " \
        ac_cv_func_malloc_0_nonnull=yes \
        ac_cv_func_realloc_0_nonnull=yes
    fi
    make -C src base/fm-marshal.h base/fm-marshal.c
    make -C src -j"$JOBS" libfm-extra.la libfm.la
    make -C src SUBDIRS=. install-exec install-data
    make install-pkgconfigDATA 2>/dev/null || true
    cp -f libfm.pc libfm-extra.pc "$PKG_CONFIG_DIR/" 2>/dev/null || true
  )
fi

echo ">>> Android arm64-v8a dependencies ready in $PREFIX"
ls -lh "$PREFIX/lib/libfm.a" "$PREFIX/lib/libglib-2.0.a" "$PREFIX/lib/libgio-2.0.a"
