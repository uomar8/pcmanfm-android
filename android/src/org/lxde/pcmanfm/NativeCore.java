package org.lxde.pcmanfm;

import java.util.ArrayList;
import java.util.List;

public final class NativeCore {
    private static volatile boolean sLoaded = false;

    public interface ProgressCallback {
        void onProgress(int percent, String currentFile);
    }

    public static final class FileEntry {
        public final String name;
        public final String path;
        public final boolean isDir;
        public final long size;
        public final long mtime;
        public final String mimeType;
        public final String mimeDesc;
        public final boolean isHidden;
        public final boolean isSymlink;
        public final String linkTarget;
        public final String permissions;

        public FileEntry(String name, String path, boolean isDir, long size, long mtime,
                         String mimeType, String mimeDesc, boolean isHidden,
                         boolean isSymlink, String linkTarget, String permissions) {
            this.name = name;
            this.path = path;
            this.isDir = isDir;
            this.size = size;
            this.mtime = mtime;
            this.mimeType = mimeType;
            this.mimeDesc = mimeDesc;
            this.isHidden = isHidden;
            this.isSymlink = isSymlink;
            this.linkTarget = linkTarget;
            this.permissions = permissions;
        }
    }

    public static final class BookmarkItem {
        public final String label;
        public final String path;

        public BookmarkItem(String label, String path) {
            this.label = label;
            this.path = path;
        }
    }

    public static final class AppConfig {
        public boolean showHidden;
        public int sortMode; // 0=Name, 1=Size, 2=Date, 3=Type
        public boolean sortAsc;
        public String lastPath;

        public AppConfig(boolean showHidden, int sortMode, boolean sortAsc, String lastPath) {
            this.showHidden = showHidden;
            this.sortMode = sortMode;
            this.sortAsc = sortAsc;
            this.lastPath = lastPath;
        }
    }

    public static synchronized void ensureLoaded() {
        if (!sLoaded) {
            System.loadLibrary("pcmanfm_core");
            sLoaded = true;
        }
    }

    public static List<FileEntry> parseEntries(String[] rows) {
        List<FileEntry> list = new ArrayList<>();
        if (rows == null) return list;
        for (String row : rows) {
            if (row == null) continue;
            String[] p = row.split("\t", -1);
            if (p.length < 11) continue;
            long size = 0, mtime = 0;
            try { size = Long.parseLong(p[3]); } catch (NumberFormatException ignored) {}
            try { mtime = Long.parseLong(p[4]); } catch (NumberFormatException ignored) {}
            list.add(new FileEntry(
                p[0], p[1], "1".equals(p[2]), size, mtime,
                p[5], p[6], "1".equals(p[7]), "1".equals(p[8]), p[9], p[10]
            ));
        }
        return list;
    }

    public static List<BookmarkItem> getBookmarks() {
        List<BookmarkItem> out = new ArrayList<>();
        String[] rows = nativeGetBookmarks();
        if (rows == null) return out;
        for (String row : rows) {
            if (row == null) continue;
            String[] p = row.split("\t", 2);
            if (p.length == 2) {
                out.add(new BookmarkItem(p[0], p[1]));
            }
        }
        return out;
    }

    public static AppConfig loadConfig() {
        String raw = nativeLoadConfig();
        if (raw == null) return new AppConfig(false, 0, true, "");
        String[] p = raw.split("\t", 4);
        boolean showHidden = p.length > 0 && "1".equals(p[0]);
        int sortMode = 0;
        if (p.length > 1) {
            try { sortMode = Integer.parseInt(p[1]); } catch (NumberFormatException ignored) {}
        }
        boolean sortAsc = p.length <= 2 || "1".equals(p[2]);
        String lastPath = p.length > 3 ? p[3] : "";
        return new AppConfig(showHidden, sortMode, sortAsc, lastPath);
    }

    public static native String nativeInit(String filesDir, String cacheDir, String extFilesDir);
    public static native String[] nativeListDir(String dirPath, boolean showHidden);
    public static native String nativeCopyFiles(String[] srcPaths, String destDir, boolean overwrite, ProgressCallback cb);
    public static native String nativeMoveFiles(String[] srcPaths, String destDir, boolean overwrite, ProgressCallback cb);
    public static native String nativeDeleteFiles(String[] srcPaths, ProgressCallback cb);
    public static native String nativeRename(String oldPath, String newName);
    public static native String nativeMkdir(String parentDir, String folderName);
    public static native String nativeCreateEmptyFile(String parentDir, String fileName);
    public static native String nativeGetProperties(String path);
    public static native String[] nativeSearchFiles(String rootDir, String query, boolean showHidden, int maxResults);
    public static native String[] nativeGetBookmarks();
    public static native void nativeAddBookmark(String path, String label);
    public static native void nativeRemoveBookmark(String path);
    public static native String nativeLoadConfig();
    public static native void nativeSaveConfig(boolean showHidden, int sortMode, boolean sortAsc, String lastPath);
}
