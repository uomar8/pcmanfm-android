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
        public final int modeOctal;

        public FileEntry(String name, String path, boolean isDir, long size, long mtime,
                         String mimeType, String mimeDesc, boolean isHidden,
                         boolean isSymlink, String linkTarget, String permissions, int modeOctal) {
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
            this.modeOctal = modeOctal;
        }
    }

    public static final class TrashItem {
        public final String trashName;
        public final String origPath;
        public final String deletionDate;
        public final boolean isDir;
        public final long size;

        public TrashItem(String trashName, String origPath, String deletionDate, boolean isDir, long size) {
            this.trashName = trashName;
            this.origPath = origPath;
            this.deletionDate = deletionDate;
            this.isDir = isDir;
            this.size = size;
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
        public boolean mingleDirs;
        public boolean sortIgnoreCase;
        public int viewMode; // 0=List, 1=Compact, 2=Icons, 3=Thumbnails
        public boolean dualPane;
        public boolean useTrash;
        public boolean confirmDelete;
        public boolean showThumbnails;
        public int zoomLevel; // 0=Small, 1=Normal, 2=Large
        public String homePath;
        public String lastPath;

        public AppConfig() {
            this.showHidden = false;
            this.sortMode = 0;
            this.sortAsc = true;
            this.mingleDirs = false;
            this.sortIgnoreCase = true;
            this.viewMode = 0;
            this.dualPane = false;
            this.useTrash = true;
            this.confirmDelete = true;
            this.showThumbnails = true;
            this.zoomLevel = 1;
            this.homePath = "";
            this.lastPath = "";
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
            int mode = 0644;
            try { size = Long.parseLong(p[3]); } catch (NumberFormatException ignored) {}
            try { mtime = Long.parseLong(p[4]); } catch (NumberFormatException ignored) {}
            if (p.length >= 12) {
                try { mode = Integer.parseInt(p[11]); } catch (NumberFormatException ignored) {}
            }
            list.add(new FileEntry(
                p[0], p[1], "1".equals(p[2]), size, mtime,
                p[5], p[6], "1".equals(p[7]), "1".equals(p[8]), p[9], p[10], mode
            ));
        }
        return list;
    }

    public static List<TrashItem> getTrashItems() {
        List<TrashItem> out = new ArrayList<>();
        String[] rows = nativeListTrash();
        if (rows == null) return out;
        for (String row : rows) {
            if (row == null) continue;
            String[] p = row.split("\t", -1);
            if (p.length < 5) continue;
            long sz = 0;
            try { sz = Long.parseLong(p[4]); } catch (NumberFormatException ignored) {}
            out.add(new TrashItem(p[0], p[1], p[2], "1".equals(p[3]), sz));
        }
        return out;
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
        AppConfig c = new AppConfig();
        String raw = nativeLoadConfig();
        if (raw == null) return c;
        String[] p = raw.split("\t", 13);
        if (p.length >= 1) c.showHidden = "1".equals(p[0]);
        if (p.length >= 2) c.sortMode = parseInt(p[1], 0);
        if (p.length >= 3) c.sortAsc = "1".equals(p[2]);
        if (p.length >= 4) c.mingleDirs = "1".equals(p[3]);
        if (p.length >= 5) c.sortIgnoreCase = "1".equals(p[4]);
        if (p.length >= 6) c.viewMode = parseInt(p[5], 0);
        if (p.length >= 7) c.dualPane = "1".equals(p[6]);
        if (p.length >= 8) c.useTrash = "1".equals(p[7]);
        if (p.length >= 9) c.confirmDelete = "1".equals(p[8]);
        if (p.length >= 10) c.showThumbnails = "1".equals(p[9]);
        if (p.length >= 11) c.zoomLevel = parseInt(p[10], 1);
        if (p.length >= 12) c.homePath = p[11];
        if (p.length >= 13) c.lastPath = p[12];
        return c;
    }

    public static void saveConfig(AppConfig c) {
        nativeSaveConfig(
            c.showHidden, c.sortMode, c.sortAsc,
            c.mingleDirs, c.sortIgnoreCase, c.viewMode,
            c.dualPane, c.useTrash, c.confirmDelete,
            c.showThumbnails, c.zoomLevel,
            c.homePath != null ? c.homePath : "",
            c.lastPath != null ? c.lastPath : ""
        );
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return def; }
    }

    public static native String nativeInit(String filesDir, String cacheDir, String extFilesDir);
    public static native String[] nativeListDir(String dirPath, boolean showHidden);
    public static native String nativeCopyFiles(String[] srcPaths, String destDir, boolean overwrite, ProgressCallback cb);
    public static native String nativeMoveFiles(String[] srcPaths, String destDir, boolean overwrite, ProgressCallback cb);
    public static native String nativeDeleteFiles(String[] srcPaths, ProgressCallback cb);
    public static native String nativeRename(String oldPath, String newName);
    public static native String nativeMkdir(String parentDir, String folderName);
    public static native String nativeCreateEmptyFile(String parentDir, String fileName);
    public static native String nativeCreateSymlink(String targetPath, String linkPath);
    public static native String nativeChmod(String path, int mode);
    public static native String nativeTrashFiles(String[] srcPaths);
    public static native String[] nativeListTrash();
    public static native String nativeRestoreTrash(String[] trashNames);
    public static native String nativeEmptyTrash();
    public static native String nativeGetProperties(String path);
    public static native String[] nativeSearchFiles(String rootDir, String query, boolean showHidden, int maxResults);
    public static native String[] nativeGetBookmarks();
    public static native void nativeAddBookmark(String path, String label);
    public static native void nativeRemoveBookmark(String path);
    public static native void nativeRenameBookmark(String path, String newLabel);
    public static native String nativeLoadConfig();
    public static native void nativeSaveConfig(
            boolean showHidden, int sortMode, boolean sortAsc,
            boolean mingleDirs, boolean sortIgnoreCase, int viewMode,
            boolean dualPane, boolean useTrash, boolean confirmDelete,
            boolean showThumbnails, int zoomLevel,
            String homePath, String lastPath);
}
