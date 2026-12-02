package org.lxde.pcmanfm;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Pure-Java ZIP compress & extract helper (matches PCManFM archiver integration).
 */
public final class ArchiveHelper {

    public static String compressToZip(String[] srcPaths, File destZip, NativeCore.ProgressCallback cb) {
        if (srcPaths == null || srcPaths.length == 0) return "No files to compress";
        List<File> allFiles = new ArrayList<>();
        List<String> entryNames = new ArrayList<>();

        for (String p : srcPaths) {
            File f = new File(p);
            if (!f.exists()) continue;
            collectFiles(f, f.getName(), allFiles, entryNames);
        }
        if (allFiles.isEmpty()) return "Nothing to archive";

        byte[] buf = new byte[32768];
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(destZip)))) {
            int total = allFiles.size();
            for (int i = 0; i < total; i++) {
                File f = allFiles.get(i);
                String name = entryNames.get(i);
                if (cb != null) cb.onProgress((i * 100) / Math.max(1, total), name);
                if (f.isDirectory()) {
                    zos.putNextEntry(new ZipEntry(name.endsWith("/") ? name : (name + "/")));
                    zos.closeEntry();
                } else {
                    zos.putNextEntry(new ZipEntry(name));
                    try (BufferedInputStream bis = new BufferedInputStream(new FileInputStream(f))) {
                        int n;
                        while ((n = bis.read(buf)) > 0) {
                            zos.write(buf, 0, n);
                        }
                    }
                    zos.closeEntry();
                }
            }
            if (cb != null) cb.onProgress(100, destZip.getName());
            return null;
        } catch (IOException e) {
            return "Compress failed: " + e.getMessage();
        }
    }

    private static void collectFiles(File f, String relPath, List<File> files, List<String> names) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children == null || children.length == 0) {
                files.add(f);
                names.add(relPath + "/");
            } else {
                for (File c : children) {
                    collectFiles(c, relPath + "/" + c.getName(), files, names);
                }
            }
        } else {
            files.add(f);
            names.add(relPath);
        }
    }

    public static String extractZip(File zipFile, File destDir, NativeCore.ProgressCallback cb) {
        if (!destDir.exists() && !destDir.mkdirs()) {
            return "Cannot create destination directory: " + destDir.getAbsolutePath();
        }
        String canonicalDest;
        try {
            canonicalDest = destDir.getCanonicalPath() + File.separator;
        } catch (IOException e) {
            return "Invalid destination: " + e.getMessage();
        }

        byte[] buf = new byte[32768];
        int count = 0;
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                File outFile = new File(destDir, entry.getName());
                String canonicalOut = outFile.getCanonicalPath();
                if (!canonicalOut.startsWith(canonicalDest)) {
                    throw new IOException("Blocked unsafe zip entry: " + entry.getName());
                }
                count++;
                if (cb != null) cb.onProgress(Math.min(99, (count * 5) % 100), entry.getName());

                if (entry.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    outFile.mkdirs();
                } else {
                    File parent = outFile.getParentFile();
                    if (parent != null && !parent.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        parent.mkdirs();
                    }
                    try (BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(outFile))) {
                        int n;
                        while ((n = zis.read(buf)) > 0) {
                            bos.write(buf, 0, n);
                        }
                    }
                }
                zis.closeEntry();
            }
            if (cb != null) cb.onProgress(100, "Extracted " + count + " entries");
            return null;
        } catch (IOException e) {
            return "Extract failed: " + e.getMessage();
        }
    }
}
