package io.github.techsubodh.ui.viewer;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.BitmapShader;
import android.graphics.Shader;
import android.media.MediaMetadataRetriever;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Loads small audio artwork away from the UI thread for file rows and the player dialog. */
public final class AudioArtworkLoader {
    public static final int LIST_THUMBNAIL_SIZE = 96;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Object LOCK = new Object();
    private static final Map<String, List<Consumer<Bitmap>>> PENDING = new HashMap<>();
    private static final ThreadPoolExecutor EXECUTOR = new ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(64),
            runnable -> {
                Thread thread = new Thread(runnable, "audio-artwork");
                thread.setPriority(Thread.NORM_PRIORITY - 1);
                return thread;
            });
    private static final LruCache<String, Bitmap> THUMBNAILS = new LruCache<>(2 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return Math.max(1, value.getByteCount());
        }
    };
    private static final LruCache<String, PlayerArtwork> PLAYER_ARTWORK = new LruCache<>(6 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, PlayerArtwork value) {
            return value.bitmap == null ? 1 : Math.max(1, value.bitmap.getByteCount());
        }
    };

    public static final class PlayerArtwork {
        public final Bitmap bitmap;
        public final String title;
        public final String artist;

        private PlayerArtwork(Bitmap bitmap, String title, String artist) {
            this.bitmap = bitmap;
            this.title = title;
            this.artist = artist;
        }
    }

    private AudioArtworkLoader() {}

    public static String cacheKey(String path, long modified) {
        return path + '@' + modified;
    }

    /** Releases cached audio thumbnail and player artwork bitmaps on memory pressure. */
    public static void trimMemory() {
        synchronized (LOCK) {
            THUMBNAILS.evictAll();
            PLAYER_ARTWORK.evictAll();
        }
    }

    public static Bitmap getThumbnail(String path, long modified) {
        synchronized (LOCK) {
            Bitmap bm = THUMBNAILS.get(cacheKey(path, modified));
            return (bm != null && !bm.isRecycled()) ? bm : null;
        }
    }

    public static void loadThumbnail(String path, long modified, Consumer<Bitmap> callback) {
        String key = cacheKey(path, modified);
        synchronized (LOCK) {
            Bitmap cached = THUMBNAILS.get(key);
            if (cached != null && !cached.isRecycled()) {
                MAIN.post(() -> callback.accept(cached));
                return;
            }
            List<Consumer<Bitmap>> callbacks = PENDING.get(key);
            if (callbacks != null) {
                callbacks.add(callback);
                return;
            }
            callbacks = new ArrayList<>();
            callbacks.add(callback);
            PENDING.put(key, callbacks);
        }
        try {
            EXECUTOR.execute(() -> {
                Bitmap bitmap;
                try {
                    bitmap = decodeArtwork(path, LIST_THUMBNAIL_SIZE, true);
                } catch (OutOfMemoryError | RuntimeException e) {
                    android.util.Log.w("AudioArtworkLoader", "Could not decode row artwork", e);
                    bitmap = null;
                }
                if (bitmap != null && new File(path).lastModified() == modified) {
                    synchronized (LOCK) {
                        THUMBNAILS.put(key, bitmap);
                    }
                } else {
                    if (bitmap != null && !bitmap.isRecycled()) {
                        bitmap.recycle();
                    }
                    bitmap = null;
                }
                completeThumbnail(key, bitmap);
            });
        } catch (RejectedExecutionException e) {
            android.util.Log.w("AudioArtworkLoader", "Artwork request queue is full", e);
            completeThumbnail(key, null);
        }
    }

    public static void loadPlayerArtwork(String path, long modified, int size,
                                         Consumer<PlayerArtwork> callback) {
        String baseKey = cacheKey(path, modified);
        String key = baseKey + '#' + size;
        synchronized (LOCK) {
            PlayerArtwork cached = PLAYER_ARTWORK.get(key);
            if (cached != null) {
                MAIN.post(() -> callback.accept(cached));
                return;
            }
        }
        try {
            EXECUTOR.execute(() -> {
                PlayerArtwork artwork;
                try {
                    artwork = readPlayerArtwork(path, size);
                } catch (OutOfMemoryError | RuntimeException e) {
                    android.util.Log.w("AudioArtworkLoader", "Could not decode player artwork", e);
                    artwork = new PlayerArtwork(null, null, null);
                }
                if (new File(path).lastModified() != modified) {
                    artwork = new PlayerArtwork(null, null, null);
                }
                synchronized (LOCK) {
                    PLAYER_ARTWORK.put(key, artwork);
                }
                PlayerArtwork result = artwork;
                MAIN.post(() -> callback.accept(result));
            });
        } catch (RejectedExecutionException e) {
            android.util.Log.w("AudioArtworkLoader", "Player artwork request queue is full", e);
            MAIN.post(() -> callback.accept(new PlayerArtwork(null, null, null)));
        }
    }

    private static PlayerArtwork readPlayerArtwork(String path, int size) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        String title = null;
        String artist = null;
        try {
            retriever.setDataSource(path);
            title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
            artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
            Bitmap bitmap = decodeArtwork(retriever.getEmbeddedPicture(), size, false);
            return new PlayerArtwork(bitmap, title, artist);
        } catch (Exception | OutOfMemoryError e) {
            return new PlayerArtwork(null, title, artist);
        } finally {
            releaseRetriever(retriever);
        }
    }

    private static Bitmap decodeArtwork(String path, int targetSize, boolean rounded) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(path);
            return decodeArtwork(retriever.getEmbeddedPicture(), targetSize, rounded);
        } catch (Exception | OutOfMemoryError e) {
            return null;
        } finally {
            releaseRetriever(retriever);
        }
    }

    private static void releaseRetriever(MediaMetadataRetriever retriever) {
        try {
            retriever.release();
        } catch (IOException | RuntimeException e) {
            android.util.Log.w("AudioArtworkLoader", "Could not release metadata retriever", e);
        }
    }

    private static Bitmap decodeArtwork(byte[] data, int targetSize, boolean rounded) {
        if (data == null || data.length == 0) return null;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try {
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, targetSize);
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap decoded;
        try {
            decoded = BitmapFactory.decodeByteArray(data, 0, data.length, options);
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        }
        if (decoded == null) return null;
        try {
            int size = Math.max(1, Math.min(768, targetSize));
            Bitmap result = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(result);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            BitmapShader shader = new BitmapShader(decoded, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            float scale = Math.max((float) size / decoded.getWidth(), (float) size / decoded.getHeight());
            Matrix matrix = new Matrix();
            matrix.setScale(scale, scale);
            matrix.postTranslate((size - decoded.getWidth() * scale) / 2f,
                    (size - decoded.getHeight() * scale) / 2f);
            shader.setLocalMatrix(matrix);
            paint.setShader(shader);
            if (rounded) {
                float radius = size * 10f / 48f;
                canvas.drawRoundRect(new RectF(0, 0, size, size), radius, radius, paint);
            } else {
                canvas.drawRect(0, 0, size, size, paint);
            }
            return result;
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        } finally {
            decoded.recycle();
        }
    }

    private static int sampleSize(int width, int height, int targetSize) {
        int sample = 1;
        while (Math.max(width / (sample * 2), height / (sample * 2)) >= targetSize) {
            sample *= 2;
        }
        return sample;
    }

    private static void completeThumbnail(String key, Bitmap bitmap) {
        List<Consumer<Bitmap>> callbacks;
        synchronized (LOCK) {
            callbacks = PENDING.remove(key);
        }
        if (callbacks == null) return;
        for (Consumer<Bitmap> callback : callbacks) {
            MAIN.post(() -> callback.accept(bitmap));
        }
    }
}
