# PCManFM for Android (Experimental / Alpha)

An experimental, alpha-stage Android 16/17 (`arm64-v8a`, 16KB page-aligned) port of [LXDE PCManFM](https://github.com/lxde/pcmanfm) backed by cross-compiled headless `libfm` 1.4.x + GLib/GIO and a native Android touch UI.

## Architecture

- **Native Core (`libpcmanfm_core.so`, `arm64-v8a`, 16KB-aligned)**:
  - Cross-compiled headless `libfm` (`--without-gtk --disable-udisks --disable-exif --disable-demo --disable-old-actions`) + `glib-2.0` / `gio-unix-2.0` / `gobject-2.0` / `pcre2` / `libffi`.
  - JNI bridge (`android/jni/pcmanfm_android_jni.c`) exposing `FmDirListJob`, `FmFileOpsJob` (copy, move, delete with live progress callbacks and automatic conflict renaming), `FmBookmarks`, `FmMimeType`, recursive search, file properties, and `pcmanfm.conf` persistence.
  - Built-in v1 observability: `stdout`/`stderr` tee to Android `logcat` and `pcmanfm-last.log` (rotated to `pcmanfm-prev.log`), plus an ARM64 `ucontext_t` signal crash handler (`PC`, `LR`, `dladdr`, raw `Insn`) writing to `pcmanfm-crash.log`.
- **Android Shell & UI (`android/src/org/lxde/pcmanfm/`)**:
  - `LauncherActivity`: Pure-Java crash catcher (finishes immediately on clean launch; displays `ApplicationExitInfo` + crash/last/prev logs + `logcat` with Copy/Share if a crash occurred).
  - `MainActivity`: Multi-tab browsing, Places & Bookmarks menu (Internal Storage, Downloads, Documents, DCIM, SD/USB OTG via `StorageManager`, `libfm` Bookmarks), breadcrumbs + editable path bar, recursive search, sort & hidden-files toggle, multi-select action bar (Copy, Cut, Paste, Delete, Rename, Share, Info), `FILES` All Files Access shortcut, and `LOG` diagnostics viewer.
  - `FileOpenProvider`: Lightweight zero-dependency `ContentProvider` for Android "Open With" and "Share" intents.

## Building from Source

Requires Android SDK (`platforms;android-36`, `build-tools;37.0.0`, `ndk;30.0.16248370`) and `intltool`, `gettext`, `libglib2.0-dev`.

```bash
# 1. Cross-compile headless libfm (arm64-v8a)
./scripts/android-deps.sh

# 2. Build 16KB-aligned libpcmanfm_core.so and run llvm-nm symbol gate
./scripts/android-build.sh

# 3. Package, 16KB-align, sign, and verify the APK
./scripts/android-apk.sh
```

Output APK: `dist/android/pcmanfm-android-arm64.apk`.
