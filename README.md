# PCManFM for Android (Beta)

An **Android 16/17 (`arm64-v8a`, 16KB page-aligned)** port of [LXDE PCManFM](https://github.com/lxde/pcmanfm) 1.4.0 backed by cross-compiled headless `libfm` 1.4.1 + GLib/GIO and a native Android touch UI.

> **Status**: Beta — core file management, multi-tab & dual-pane browsing, thumbnails, XDG Trash, ZIP archive ops, permissions, and bookmarks work smoothly on-device; ongoing UI polish and enhancements continue.

## Features
- **Headless `libfm` 1.4.1 + GLib/GIO Core** (`libpcmanfm_core.so`, `arm64-v8a`, 16KB-aligned)
- **Multi-Tab & Dual-Pane (`◫`) Browsing** with one-tap **Copy → Other** and **Move → Other**
- **4 View Modes + Zoom (`⊞`)**: Detailed List, Compact, Icon Grid, and Thumbnail View with async image/video thumbnails
- **Full Navigation & Storage Info**: Back, Forward, Up, Home, Reload, Breadcrumbs, Editable Path Bar, and live Free / Total disk space
- **Places & Bookmarks (`☰`)**: Internal Storage, Downloads, Documents, DCIM, SD / USB OTG volumes, Trash, and `libfm` Bookmarks (add / rename / remove)
- **Live Folder Filter (`▽`)** (wildcards like `*.apk`, `*.pdf`) & **Recursive Search (`🔍`)**
- **XDG Trash / Recycle Bin**: Move to Trash, Restore, Empty Trash, or Permanent Delete
- **File Operations**: Copy, Cut, Paste (with live progress dialogs & automatic conflict renaming), Rename, Create Folder/File/Symlink, Interactive **Permissions (`chmod`)** Editor, ZIP Compress & Extract, Copy Path(s), Open Folder in New Tab, Invert Selection, Open With & Share
- **Preferences (`⚙`) & Built-in Diagnostics (`LOG`)**: Persisted `pcmanfm.conf`, plus pure-Java crash catcher (`ApplicationExitInfo`, `pcmanfm-crash.log`, `pcmanfm-prev.log`, `pcmanfm-last.log`, `logcat`)

## Building from Source
See [android/README.md](android/README.md) for full build instructions (`./scripts/android-deps.sh`, `./scripts/android-build.sh`, `./scripts/android-apk.sh`).
