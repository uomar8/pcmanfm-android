#!/usr/bin/env bash
# Cross-compile headless arm64-v8a dependencies (glib-2.0 + libfm) for PCManFM Android
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/30.0.16248370}"
API_LEVEL="${ANDROID_API_LEVEL:-36}"
ABI="${ANDROID_ABI:-arm64-v8a}"

TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
export CC="$TOOLCHAIN/bin/aarch64-linux-android${API_LEVEL}-clang"
export CXX="$TOOLCHAIN/bin/aarch64-linux-android${API_LEVEL}-clang++"
export AR="$TOOLCHAIN/bin/llvm-ar"
export RANLIB="$TOOLCHAIN/bin/llvm-ranlib"
export STRIP="$TOOLCHAIN/bin/llvm-strip"
export NM="$TOOLCHAIN/bin/llvm-nm"

PREFIX="$PROJECT_DIR/android-libs/$ABI"
SRC_DIR="$PROJECT_DIR/build/deps-src"
mkdir -p "$PREFIX/lib/pkgconfig" "$PREFIX/include" "$SRC_DIR"

# Reuse prebuilt arm64-v8a glib-2.0/gio-unix-2.0/libffi/pcre2 if already built on this machine
if [[ ! -f "$PREFIX/lib/pkgconfig/gio-unix-2.0.pc" ]]; then
  if [[ -d "/home/antigravity/xemu/android-libs/$ABI/lib/pkgconfig" ]]; then
    echo ">>> Staging arm64-v8a glib-2.0 / gio-unix-2.0 / libffi / pcre2 into $PREFIX"
    cp -a "/home/antigravity/xemu/android-libs/$ABI/include/." "$PREFIX/include/"
    cp -a "/home/antigravity/xemu/android-libs/$ABI/lib/." "$PREFIX/lib/"
    for pc in "$PREFIX/lib/pkgconfig/"*.pc; do
      sed -i "s|/home/antigravity/xemu/android-libs/$ABI|$PREFIX|g" "$pc"
    done
  else
    echo "Error: Prebuilt glib-2.0 arm64-v8a not found in $PREFIX" >&2
    exit 1
  fi
fi

export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig"
export PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig"
export CFLAGS="-O2 -fPIC -I$PREFIX/include -Wno-error"
export LDFLAGS="-L$PREFIX/lib -Wl,-z,max-page-size=16384"

# Headless Android does not use XDG menu-cache daemon (menu://applications/);
# provide a minimal header-only stub so libfm's fm-file-info.c compiles with zero undefined symbols.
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

# Cross-compile headless libfm (no GTK, no X11, no udisks, no exif)
if [[ ! -f "$PREFIX/lib/libfm.a" ]]; then
  LIBFM_DIR="$SRC_DIR/libfm"
  if [[ ! -d "$LIBFM_DIR/.git" ]]; then
    echo ">>> Cloning lxde/libfm"
    git clone --depth 1 https://github.com/lxde/libfm.git "$LIBFM_DIR"
  fi

  echo ">>> Configuring & building headless libfm for aarch64-linux-android${API_LEVEL}"
  (
    cd "$LIBFM_DIR"
    # Avoid gtk-doc / po / docs failures during cross-compilation
    if [[ ! -f configure ]]; then
      NOCONFIGURE=1 ./autogen.sh
    fi
    if [[ ! -f Makefile ]]; then
      ./configure \
        --host=aarch64-linux-android \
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

    # Generate BUILT_SOURCES first, then build and install src/ (skip modules/po/docs/data)
    make -C src base/fm-marshal.h base/fm-marshal.c
    make -C src -j"$(nproc)" libfm-extra.la libfm.la
    make -C src SUBDIRS=. install-exec install-data
    make install-pkgconfigDATA 2>/dev/null || true
    cp -f libfm.pc libfm-extra.pc "$PREFIX/lib/pkgconfig/" 2>/dev/null || true
  )
fi

echo ">>> Android arm64-v8a dependencies ready in $PREFIX"
ls -lh "$PREFIX/lib/libfm.a" "$PREFIX/lib/libglib-2.0.a" "$PREFIX/lib/libgio-2.0.a"
