package io.github.techsubodh.ui.editor;

import io.github.techsubodh.feature.apk.ApkIconHelper;
import io.github.techsubodh.ui.common.theme.ThemeRegistry;
import io.github.techsubodh.ui.main.FileIconSpec;
import io.github.techsubodh.ui.viewer.SvgRenderer;
import io.github.techsubodh.util.io.FileUtils;
import io.github.techsubodh.util.text.FileSize;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.media.ThumbnailUtils;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.LruCache;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.apache.commons.io.FilenameUtils;


public class PickerIconLoader {

    private static final ExecutorService iconLoaderService = Executors.newFixedThreadPool(4);
    private static final int THUMB_TARGET_PX = 96;
    private static final int MAX_CACHE_BYTES = (int) Math.min(
            6L * 1024L * 1024L,
            Math.max(2L * 1024L * 1024L, Runtime.getRuntime().maxMemory() / 20L));
    private static final LruCache<String, Drawable> iconCache = new LruCache<>(MAX_CACHE_BYTES) {
        @Override
        protected int sizeOf(String key, Drawable value) {
            if (value instanceof BitmapDrawable bd) {
                Bitmap b = bd.getBitmap();
                if (b != null && !b.isRecycled()) return Math.max(1, b.getByteCount());
            }
            return 1024;
        }
    };

    /** Drops cached picker thumbnails on memory pressure. */
    public static void trimMemory() {
        synchronized (iconCache) {
            iconCache.evictAll();
        }
    }

    private static Drawable getCached(String key) {
        if (key == null) return null;
        synchronized (iconCache) {
            Drawable d = iconCache.get(key);
            if (d instanceof BitmapDrawable bd) {
                Bitmap b = bd.getBitmap();
                if (b == null || b.isRecycled()) {
                    iconCache.remove(key);
                    return null;
                }
            }
            return d;
        }
    }

    private static void putCached(String key, Drawable value) {
        if (key == null || value == null) return;
        synchronized (iconCache) {
            iconCache.put(key, value);
        }
    }

    private static Drawable cachedUpFolderIcon, cachedFolderIcon, cachedApkIcon, cachedImageIcon, cachedVideoIcon,
            cachedMusicIcon, cachedArchiveIcon, cachedZipIcon, cachedPdfIcon, cachedJavaIcon, cachedJarIcon, cachedTextIcon, cachedFileIcon;
    private static boolean cachedNight;
    private static boolean cached3d;
    private static int cachedEpoch = -1;
    private static int cachedBucket = -1;
    private static volatile int iconThemeVersion;
    private static volatile Set<String> packArtKeys = Collections.emptySet();

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());

    public PickerIconLoader(Context context) {
        this.context = context;
        ensureCachedIcons(context);
    }

    public void setupUpView(ImageView fileIconView, TextView fileDateView) {
        ensureCachedIcons(context);
        fileIconView.setTag(null);
        fileIconView.setImageDrawable(cachedUpFolderIcon);
        if (fileDateView != null) fileDateView.setVisibility(View.INVISIBLE);
    }

    public void setupFileView(File file, ImageView fileIconView, TextView fileDateView) {
        ensureCachedIcons(context);
        if (file == null) return;
        long mtime = file.lastModified();
        long size = file.isDirectory() ? 0L : file.length();
        fileIconView.setTag(file.getPath());
        if (!file.isDirectory()) {
            fileDateView.setVisibility(View.VISIBLE);
            SimpleDateFormat sdf = new SimpleDateFormat("yy-MM-dd HH:mm", Locale.US);
            String formattedDate = sdf.format(new Date(mtime));
            setupNonFolderIconView(file.getPath(), mtime, size, fileIconView);
            fileDateView.setText(formattedDate + ' ' + FileSize.getHumanReadableFileSize(size));
        } else {
            fileIconView.setTag(null);
            fileIconView.setImageDrawable(cachedFolderIcon);
            fileDateView.setVisibility(View.INVISIBLE);
        }
    }

    private static String thumbCacheKey(String path, long mtime, long size) {
        return path + ":" + mtime + ":" + size + ":" + THUMB_TARGET_PX;
    }

    private void setupNonFolderIconView(String path, long mtime, long size, ImageView fileIconView) {
        fileIconView.setTag(null);
        String cacheKey = thumbCacheKey(path, mtime, size);
        Drawable cached = getCached(cacheKey);
        if (cached != null) {
            Drawable.ConstantState cs = cached.getConstantState();
            fileIconView.setImageDrawable(cs != null ? cs.newDrawable(context.getResources()) : cached);
            return;
        }
        String ext = FilenameUtils.getExtension(path);
        ext = ext == null ? "" : "." + ext.toLowerCase(Locale.ROOT);

        if (".jar".equals(ext)) {
            fileIconView.setImageDrawable(cachedJarIcon);
        } else if (ApkIconHelper.isApkLikeExt(ext)) {
            fileIconView.setImageDrawable(cachedApkIcon);
            if (!packArtKeys.contains(FileIconSpec.APK.iconKey())) {
                loadApkIconAsync(path, cacheKey, fileIconView);
            }
        } else if (FileUtils.matchExt(ext, FileUtils.IMAGE_EXTS)) {
            fileIconView.setImageDrawable(cachedImageIcon);
            if (!packArtKeys.contains(FileIconSpec.IMAGE.iconKey())) {
                loadThumbnailAsync(path, cacheKey, fileIconView, false);
            }
        } else if (FileUtils.matchExt(ext, FileUtils.VIDEO_EXTS)) {
            fileIconView.setImageDrawable(cachedVideoIcon);
            if (!packArtKeys.contains(FileIconSpec.VIDEO.iconKey())) {
                loadThumbnailAsync(path, cacheKey, fileIconView, true);
            }
        } else if (FileUtils.matchExt(ext, FileUtils.AUDIO_EXTS)) {
            fileIconView.setImageDrawable(cachedMusicIcon);
        } else if (".zip".equals(ext)) {
            fileIconView.setImageDrawable(cachedZipIcon);
        } else if (FileUtils.matchExt(ext, FileUtils.ARCHIVE_EXTS)) {
            fileIconView.setImageDrawable(cachedArchiveIcon);
        } else if (".pdf".equals(ext)) {
            fileIconView.setImageDrawable(cachedPdfIcon);
        } else {
            FileIconSpec codeSpec = FileIconSpec.codeSpecForExt(ext);
            if (codeSpec != null) {
                fileIconView.setImageDrawable(codeSpec == FileIconSpec.JAVA ? cachedJavaIcon : codeSpec.drawable(context));
            } else {
                FileIconSpec resolved = FileIconSpec.forPath(path, false);
                if (resolved == FileIconSpec.TEXT) {
                    fileIconView.setImageDrawable(cachedTextIcon);
                } else {
                    fileIconView.setImageDrawable(resolved == FileIconSpec.FILE ? cachedFileIcon : resolved.drawable(context));
                }
            }
        }
    }

    private void loadApkIconAsync(String path, String cacheKey, ImageView fileIconView) {
        fileIconView.setTag(cacheKey);
        int themeAtStart = iconThemeVersion;
        iconLoaderService.execute(() -> {
            if (!cacheKey.equals(fileIconView.getTag())) return;
            try {
                Drawable icon = ApkIconHelper.getApkIcon(context, path);
                if (icon != null && iconThemeVersion == themeAtStart) {
                    putCached(cacheKey, icon);
                    handler.post(() -> {
                        if (iconThemeVersion != themeAtStart) return;
                        if (cacheKey.equals(fileIconView.getTag())) {
                            Drawable.ConstantState cs = icon.getConstantState();
                            fileIconView.setImageDrawable(cs != null ? cs.newDrawable(context.getResources()) : icon);
                        }
                    });
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void loadThumbnailAsync(String path, String cacheKey, ImageView fileIconView, boolean isVideo) {
        fileIconView.setTag(cacheKey);
        int themeAtStart = iconThemeVersion;
        iconLoaderService.execute(() -> {
            if (!cacheKey.equals(fileIconView.getTag())) return;
            Bitmap bitmap = isVideo ? loadVideoThumbnail(path) : loadImageThumbnail(path);
            if (bitmap == null || bitmap.isRecycled() || iconThemeVersion != themeAtStart) return;
            Drawable icon = new BitmapDrawable(context.getResources(), bitmap);
            putCached(cacheKey, icon);
            handler.post(() -> {
                if (iconThemeVersion != themeAtStart) return;
                if (cacheKey.equals(fileIconView.getTag())) {
                    Drawable.ConstantState cs = icon.getConstantState();
                    fileIconView.setImageDrawable(cs != null ? cs.newDrawable(context.getResources()) : icon);
                }
            });
        });
    }

    private static void ensureCachedIcons(Context context) {
        Resources res = context.getResources();
        boolean night = ThemeRegistry.isDarkTheme(context);
        boolean use3d = io.github.techsubodh.data.prefs.UiPrefs.use3dIcons(context);
        int epoch = ThemeRegistry.currentEpoch();
        int bucket = (int) (res.getDisplayMetrics().density * 4);
        if (cachedNight == night && cached3d == use3d && cachedEpoch == epoch
                && cachedBucket == bucket && cachedFolderIcon != null) {
            return;
        }
        cachedNight = night;
        cached3d = use3d;
        cachedEpoch = epoch;
        cachedBucket = bucket;
        trimMemory();
        cachedUpFolderIcon = FileIconSpec.parentDrawable(context);
        cachedFolderIcon = FileIconSpec.FOLDER.drawable(context);
        cachedApkIcon = FileIconSpec.APK.drawable(context);
        cachedImageIcon = FileIconSpec.IMAGE.drawable(context);
        cachedVideoIcon = FileIconSpec.VIDEO.drawable(context);
        cachedMusicIcon = FileIconSpec.AUDIO.drawable(context);
        cachedArchiveIcon = FileIconSpec.ARCHIVE.drawable(context);
        cachedZipIcon = FileIconSpec.ZIP.drawable(context);
        cachedPdfIcon = FileIconSpec.PDF.drawable(context);
        cachedJavaIcon = FileIconSpec.JAVA.drawable(context);
        cachedJarIcon = FileIconSpec.JAR.drawable(context);
        cachedTextIcon = FileIconSpec.TEXT.drawable(context);
        cachedFileIcon = FileIconSpec.FILE.drawable(context);
        Set<String> art = new HashSet<>(3);
        for (FileIconSpec spec : new FileIconSpec[]{FileIconSpec.APK, FileIconSpec.IMAGE, FileIconSpec.VIDEO}) {
            if (FileIconSpec.packIconFile(context, spec.iconKey()) != null) art.add(spec.iconKey());
        }
        packArtKeys = Collections.unmodifiableSet(art);
        iconThemeVersion++;
    }

    private static String resolveAccessiblePath(String path) {
        if (path == null) return null;
        if (path.startsWith("/data/media/0/")) {
            return "/storage/emulated/0/" + path.substring("/data/media/0/".length());
        } else if (path.startsWith("/data/media/")) {
            return "/storage/emulated/" + path.substring("/data/media/".length());
        }
        return path;
    }

    private static Bitmap loadImageThumbnail(String path) {
        String resolvedPath = resolveAccessiblePath(path);
        Bitmap bitmap = decodeBitmapFromFile(resolvedPath);
        if (bitmap == null && !resolvedPath.equals(path)) {
            bitmap = decodeBitmapFromFile(path);
        }
        return bitmap;
    }

    private static Bitmap scaleToMax(Bitmap decoded, int maxPx) {
        if (decoded == null || decoded.isRecycled() || maxPx <= 0) return decoded;
        int w = decoded.getWidth();
        int h = decoded.getHeight();
        int largest = Math.max(w, h);
        if (largest <= maxPx) return decoded;
        float ratio = maxPx / (float) largest;
        int tw = Math.max(1, Math.round(w * ratio));
        int th = Math.max(1, Math.round(h * ratio));
        try {
            Bitmap scaled = Bitmap.createScaledBitmap(decoded, tw, th, true);
            if (scaled != decoded) decoded.recycle();
            return scaled;
        } catch (OutOfMemoryError e) {
            return decoded;
        }
    }

    private static Bitmap decodeBitmapFromFile(String filePath) {
        try {
            File f = new File(filePath);
            if (!f.canRead()) return null;
            if (SvgRenderer.isSvgName(filePath)) {
                return SvgRenderer.decodeThumbnail(filePath, THUMB_TARGET_PX, false);
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(filePath, options);
            int width = options.outWidth;
            int height = options.outHeight;
            if (width <= 0 || height <= 0) return null;

            int scale = 1;
            int largest = Math.max(width, height);
            while (largest / (scale * 2) >= THUMB_TARGET_PX) {
                scale *= 2;
            }
            options.inSampleSize = scale;
            options.inJustDecodeBounds = false;
            return scaleToMax(BitmapFactory.decodeFile(filePath, options), THUMB_TARGET_PX);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Bitmap loadVideoThumbnail(String path) {
        String resolvedPath = resolveAccessiblePath(path);
        try {
            Bitmap b = ThumbnailUtils.createVideoThumbnail(resolvedPath, MediaStore.Video.Thumbnails.MINI_KIND);
            if (b != null) return scaleToMax(b, THUMB_TARGET_PX);
        } catch (Throwable ignored) {}
        if (!resolvedPath.equals(path)) {
            try {
                return scaleToMax(
                        ThumbnailUtils.createVideoThumbnail(path, MediaStore.Video.Thumbnails.MINI_KIND),
                        THUMB_TARGET_PX);
            } catch (Throwable ignored) {}
        }
        return null;
    }
}