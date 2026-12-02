package org.lxde.pcmanfm;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Asynchronous image & video thumbnail loader with in-memory LruCache.
 */
public final class ThumbnailLoader {
    private final LruCache<String, Bitmap> mCache;
    private final ExecutorService mPool = Executors.newFixedThreadPool(3);
    private final Handler mMain = new Handler(Looper.getMainLooper());

    public ThumbnailLoader() {
        int maxKb = (int) (Runtime.getRuntime().maxMemory() / 1024L) / 10;
        mCache = new LruCache<String, Bitmap>(Math.max(4096, maxKb)) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount() / 1024;
            }
        };
    }

    public static boolean isThumbnailSupported(NativeCore.FileEntry e) {
        if (e == null || e.isDir) return false;
        String m = e.mimeType != null ? e.mimeType.toLowerCase(Locale.US) : "";
        String n = e.name.toLowerCase(Locale.US);
        return m.startsWith("image/") || m.startsWith("video/")
                || n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png")
                || n.endsWith(".webp") || n.endsWith(".gif") || n.endsWith(".bmp")
                || n.endsWith(".mp4") || n.endsWith(".mkv") || n.endsWith(".webm") || n.endsWith(".mov");
    }

    public void load(final String path, final String mimeType, final int targetPx,
                     final ImageView target, final Runnable onFallback) {
        final String key = path + "@" + targetPx;
        target.setTag(key);

        Bitmap cached = mCache.get(key);
        if (cached != null) {
            target.setImageBitmap(cached);
            return;
        }

        mPool.execute(() -> {
            Bitmap bmp = decodeThumbnail(path, mimeType, targetPx);
            if (bmp != null) {
                mCache.put(key, bmp);
            }
            mMain.post(() -> {
                if (!key.equals(target.getTag())) return;
                if (bmp != null) {
                    target.setImageBitmap(bmp);
                } else if (onFallback != null) {
                    onFallback.run();
                }
            });
        });
    }

    private static Bitmap decodeThumbnail(String path, String mimeType, int reqSize) {
        String lower = path.toLowerCase(Locale.US);
        boolean isVideo = (mimeType != null && mimeType.startsWith("video/"))
                || lower.endsWith(".mp4") || lower.endsWith(".mkv")
                || lower.endsWith(".webm") || lower.endsWith(".mov");
        if (isVideo) {
            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(path);
                Bitmap frame = mmr.getFrameAtTime(1000000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                if (frame != null) {
                    return Bitmap.createScaledBitmap(frame, reqSize, reqSize, true);
                }
            } catch (Throwable ignored) {
            } finally {
                try { mmr.release(); } catch (Throwable ignored) {}
            }
            return null;
        }

        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, opts);
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null;

            int sample = 1;
            while ((opts.outWidth / sample) > reqSize * 2 && (opts.outHeight / sample) > reqSize * 2) {
                sample *= 2;
            }
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = sample;
            return BitmapFactory.decodeFile(path, opts);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public void shutdown() {
        mPool.shutdownNow();
        mCache.evictAll();
    }
}
