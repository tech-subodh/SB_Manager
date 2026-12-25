package io.github.techsubodh.ui.main;

import io.github.techsubodh.data.prefs.DirSizeCache;
import io.github.techsubodh.data.prefs.UiPrefs;
import io.github.techsubodh.domain.files.ZipEntryInfo;
import io.github.techsubodh.feature.apk.ApkIconHelper;
import io.github.techsubodh.feature.rive.RiveRuntimeLibs;
import io.github.techsubodh.feature.rive.RiveThumbnailCache;
import io.github.techsubodh.feature.rive.RiveThumbnailRenderer;
import io.github.techsubodh.privilege.api.PrivilegeManager;
import io.github.techsubodh.privilege.api.ShellSession;
import io.github.techsubodh.privilege.internal.RootFile;
import io.github.techsubodh.privilege.internal.ShizukuFile;
import io.github.techsubodh.ui.common.theme.ThemeRegistry;
import io.github.techsubodh.ui.main.MainActivity;
import io.github.techsubodh.ui.viewer.ApkDrawableRenderer;
import io.github.techsubodh.ui.viewer.AudioArtworkLoader;
import io.github.techsubodh.ui.viewer.SvgRenderer;
import io.github.techsubodh.util.archive.ArchiveBrowseUtil;
import io.github.techsubodh.util.io.FileTreeStats;
import io.github.techsubodh.util.io.FileUtils;
import io.github.techsubodh.util.io.SafFile;
import io.github.techsubodh.util.io.SafFs;
import io.github.techsubodh.util.misc.AppExecutors;
import io.github.techsubodh.util.misc.StickerUtil;
import io.github.techsubodh.util.text.FilePermissions;
import io.github.techsubodh.util.text.FileSize;
import io.github.techsubodh.util.text.PackageGuards;
import io.github.techsubodh.util.text.ShellQuote;


import android.content.Context;
import android.content.res.Resources;
import android.graphics.Bitmap;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.media.ThumbnailUtils;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.core.content.res.ResourcesCompat;
import androidx.preference.PreferenceManager;

import com.honey.product.R;

import org.apache.commons.io.FilenameUtils;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Collections;
import java.util.Locale;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.ratul.topactivity.App;

public class FileIconLoader {

    private static final ExecutorService iconLoaderService = Executors.newFixedThreadPool(4);
    /**
     * Bounded low-priority pool dedicated to 512-byte XML header sniffing and
     * compact vector/SVG rasterization so large XML folders never stutter scroll.
     */
    private static final ExecutorService vectorThumbService = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "vector-thumb");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    /**
     * Backend (root/Shizuku) stat lookups run here instead of on the icon pool.
     * Each one may spawn a shell process, and sharing the pool let a listing of
     * stat requests starve real icon work.
     */
    private static final ExecutorService backendStatService = Executors.newFixedThreadPool(2);
    /**
     * Folder-size walks run alone, delayed and at minimum priority. A recursive
     * walk of a big tree hammers storage; racing it against listing and icon
     * I/O on cold start is what made opening the app feel slow.
     */
    private static final ScheduledExecutorService folderSizeService =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "folder-size");
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            });
    private static final Object STATS_LOCK = new Object();
    private static final int MAX_ICON_CACHE_BYTES = (int) Math.min(
            12L * 1024L * 1024L,
            Math.max(4L * 1024L * 1024L, Runtime.getRuntime().maxMemory() / 12L));
    private static final int MAX_ZIP_THUMB_CACHE_BYTES = (int) Math.min(
            8L * 1024L * 1024L,
            Math.max(2L * 1024L * 1024L, Runtime.getRuntime().maxMemory() / 16L));
    private static final SyncDrawableCache iconCache = new SyncDrawableCache(MAX_ICON_CACHE_BYTES);
    private static final SyncCache<Drawable> badgeCache = new SyncCache<>(300);
    /** Rendered thumbnails for entries inside archives (images + drawable XMLs). */
    private static final SyncDrawableCache zipThumbCache = new SyncDrawableCache(MAX_ZIP_THUMB_CACHE_BYTES);
    private static final SyncCache<String> pkgNameCache = new SyncCache<>(500);
    private static final SyncCache<Long> mtimeCache = new SyncCache<>(400);
    private static final SyncCache<Long> sizeCache = new SyncCache<>(400);
    private static final SyncCache<Boolean> elfStatusCache = new SyncCache<>(1000);
    private static final SyncCache<OsEntryMeta> osMetaCache = new SyncCache<>(1500);
    private static final Set<String> pendingStats = new HashSet<>();
    private static final Set<String> pendingOsStats = java.util.Collections.synchronizedSet(new HashSet<>());
    private static final java.util.concurrent.ExecutorService osStatService =
            Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "os-lstat");
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            });

    /** Cached result of background {@code Os.lstat}/{@code Os.stat} for one path. */
    public static final class OsEntryMeta {
        public final boolean isSymlink;
        public final boolean isDir;
        public final long targetSize;
        public final long mtimeMs;
        public final String posix10;

        OsEntryMeta(boolean isSymlink, boolean isDir, long targetSize, long mtimeMs, String posix10) {
            this.isSymlink = isSymlink;
            this.isDir = isDir;
            this.targetSize = targetSize;
            this.mtimeMs = mtimeMs;
            this.posix10 = posix10;
        }
    }

    /** Cached symlink-target directory check for instant zero-I/O tap routing. */
    public Boolean isSymlinkDirCached(String path) {
        if (path == null) return null;
        OsEntryMeta meta = osMetaCache.get(path);
        return meta != null ? meta.isDir : null;
    }

    /** Cached directory check reusing per-listing metaMemo and osMetaCache without extra syscalls. */
    public boolean isDirCached(File file) {
        if (file == null) return false;
        if (file instanceof RootFile rf && rf.hasRootStat()) return rf.isDirectory();
        if (file instanceof ShizukuFile sf && sf.hasStat()) return sf.isDirectory();
        String key;
        try {
            key = file.getAbsolutePath();
        } catch (Exception e) {
            return treatAsFolder(file);
        }
        long[] memo = metaMemo.get(key);
        if (memo != null) return memo[0] == 1L;
        OsEntryMeta osMeta = osMetaCache.get(key);
        if (osMeta != null) return osMeta.isDir;
        long[] fresh = statDirect(file);
        metaMemo.put(key, fresh);
        return fresh[0] == 1L;
    }

    /** Releases cached icon and vector/SVG thumbnail bitmaps under memory pressure. */
    public static void trimMemory() {
        iconCache.clear();
        zipThumbCache.clear();
        badgeCache.clear();
        osMetaCache.clear();
        io.github.techsubodh.ui.viewer.GraphicXmlThumbRenderer.trimCache();
        io.github.techsubodh.ui.viewer.ApkDrawableRenderer.clearCache();
        io.github.techsubodh.ui.viewer.AudioArtworkLoader.trimMemory();
        io.github.techsubodh.ui.editor.PickerIconLoader.trimMemory();
    }

    /** Thread-safe byte-bounded LRU cache for Drawables that skips recycled bitmaps. */
    private static final class SyncDrawableCache {
        private final LruCache<String, Drawable> cache;
        SyncDrawableCache(int maxBytes) {
            cache = new LruCache<>(maxBytes) {
                @Override
                protected int sizeOf(String key, Drawable value) {
                    if (value instanceof BitmapDrawable bd) {
                        Bitmap b = bd.getBitmap();
                        if (b != null && !b.isRecycled()) return Math.max(1, b.getByteCount());
                    }
                    return 1024;
                }
            };
        }
        Drawable get(String key) {
            if (key == null) return null;
            synchronized (cache) {
                Drawable d = cache.get(key);
                if (d instanceof BitmapDrawable bd) {
                    Bitmap b = bd.getBitmap();
                    if (b == null || b.isRecycled()) {
                        cache.remove(key);
                        return null;
                    }
                }
                return d;
            }
        }
        void put(String key, Drawable value) {
            if (key == null || value == null) return;
            synchronized (cache) {
                cache.put(key, value);
            }
        }
        void clear() {
            synchronized (cache) {
                cache.evictAll();
            }
        }
    }

    /** android.util.LruCache is not thread safe and rows bind on the UI thread
     *  while loaders fill it from background threads, so every access is guarded. */
    private static final class SyncCache<V> {
        private final LruCache<String, V> cache;
        SyncCache(int maxEntries) {
            cache = new LruCache<>(maxEntries);
        }
        V get(String key) {
            synchronized (cache) {
                return cache.get(key);
            }
        }
        void put(String key, V value) {
            synchronized (cache) {
                cache.put(key, value);
            }
        }
        /** Drops every entry; used when the theme state changes. */
        void clear() {
            synchronized (cache) {
                cache.evictAll();
            }
        }
    }
    private static final Handler badgeHandler = new Handler(Looper.getMainLooper());

    private static Drawable cachedUpFolderIcon, cachedFolderIcon, cachedApkIcon, cachedSplitApkIcon, cachedJarIcon, cachedImageIcon, cachedVideoIcon, cachedRiveIcon,
            cachedDexIcon, cachedArscIcon, cachedZipIcon,
            cachedMusicIcon, cachedMusicPlaceholderIcon, cachedArchiveIcon, cachedPdfIcon, cachedJavaIcon, cachedTextIcon, cachedFileIcon, cachedStickerIcon, cachedElfIcon, cachedImgIcon,
            cachedDbIcon, cachedFontIcon, cachedSoIcon, cachedBinaryIcon, cachedProtoIcon, cachedDocIcon, cachedSheetIcon, cachedSlideIcon, cachedScriptIcon, cachedBackupIcon, cachedCertIcon;
    private static final Map<FileIconSpec, Drawable> cachedCodeIcons = new IdentityHashMap<>();
    private static int cachedIconTheme = -1;
    private static int cachedIconEpoch = -1;
    private static boolean cachedIconDark;
    private static boolean cachedIcon3d;
    private static int cachedIconBucket = -1;
    /**
     * Bumped whenever {@link #ensureCachedIcons} rebuilds the shared theme
     * icons (theme/epoch/dark/3D/density change). Async tasks capture it at
     * schedule time and skip cache puts and UI applies resolved against a
     * superseded theme, so callbacks cannot re-poison the invalidated caches
     * with stale artwork.
     */
    private static volatile int iconThemeVersion;
    /**
     * Types whose row art a theme pack explicitly configures ("apk",
     * "image", "video"): for those, {@link #resolveNonFolderIcon} skips the
     * real content icon (APK app icon, media thumbnail) so the pack art
     * wins. Empty when no pack overrides these keys.
     */
    private static volatile Set<String> packArtKeys = Collections.emptySet();

    private final MainActivity context;
    private final boolean isInZip;

    /**
     * Row metrics snapshotted once per listing (one loader instance serves one
     * adapter). Reading prefs and resolving the active backend used to happen on
     * every bind, which made big folders stutter while scrolling.
     */
    private float dateTextSize;
    private int dateTextSizePx;
    private String datePattern;
    private final boolean elevatedFileOps;
    /** Render Unix permissions instead of dates for non-user-storage rows. */
    private boolean showPerms;
    /** always: recursive sizes everywhere; archive: zip metadata only; never: no sizes. */
    private final String folderSizeMode;
    /** Backend readiness snapshotted once per listing; a binder ping per row stuttered scroll. */
    private final boolean elevatedStatsAvailable;
    /** Per-listing memo of [isDir, length, mtime] so rebinds do not re-stat. */
    private final Map<String, long[]> metaMemo = new ConcurrentHashMap<>();
    /**
     * Per-listing memo of permission display strings ("rwxr-x--x (750)");
     * "" marks a miss so rebinds do not retry. Instance-scoped like metaMemo
     * so the next listing (and the refresh after a chmod) re-resolves instead
     * of serving a stale mode.
     */
    private final Map<String, String> permMemo = new ConcurrentHashMap<>();
    /** Per-listing memo of resolved icons, so classification runs once per path. */
    private final Map<String, Drawable> iconMemo = new ConcurrentHashMap<>();
    private int thumbPx = THUMB_RENDER_PX;
    private int loaderThemeVersion;
    private volatile boolean cancelled = false;

    private static final class PendingFolderRow {
        final File file;
        final String path;
        final String prefix;

        PendingFolderRow(File file, String path, String prefix) {
            this.file = file;
            this.path = path;
            this.prefix = prefix;
        }
    }

    /** UI-thread-only map of visible TextViews waiting for a batch dir size measurement. */
    private final Map<TextView, PendingFolderRow> pendingFolderRows = new WeakHashMap<>();
    private final Object scrollBatchLock = new Object();
    private final List<File> pendingScrollDirs = new ArrayList<>();
    private final Set<String> pendingScrollPaths = new HashSet<>();
    private final Set<String> queriedTreeParents = Collections.synchronizedSet(new HashSet<>());
    private ScheduledFuture<?> scrollBatchFuture;

    private static final int SIZE_BATCH_FIRST_CHUNK = 12;
    private static final int SIZE_BATCH_NEXT_CHUNK = 24;
    private static final long SIZE_SCROLL_COALESCE_MS = 60L;

    /** Cancels in-flight batch folder size prefetching when navigating away or detaching adapter. */
    public void cancel() {
        cancelled = true;
        queriedTreeParents.clear();
        synchronized (scrollBatchLock) {
            if (scrollBatchFuture != null) {
                scrollBatchFuture.cancel(false);
                scrollBatchFuture = null;
            }
            pendingScrollDirs.clear();
            pendingScrollPaths.clear();
        }
        AppExecutors.runOnUiIfAlive(context, pendingFolderRows::clear);
    }

    /**
     * Ceiling on backend stat lookups for one listing. A listing normally has
     * the metadata already (RootFile caches it, ShizukuFile now parses it out of
     * {@code ls -l}, plain Files use a local stat), so anything beyond a handful
     * means a backend we cannot get data out of quickly. Rather than queue
     * hundreds of shell calls and leave dates blank for seconds, give up and
     * leave the row without a date.
     */
    private static final int MAX_BACKEND_STATS_PER_LISTING = 48;
    private final AtomicInteger backendStatBudget =
            new AtomicInteger(MAX_BACKEND_STATS_PER_LISTING);

    private boolean claimBackendStatSlot(String tag) {
        if (backendStatBudget.getAndDecrement() <= 0) {
            // Remember the refusal so rebinding this row does not retry.
            synchronized (STATS_LOCK) {
                sizeCache.put(tag, -1L);
                mtimeCache.put(tag, 0L);
            }
            return false;
        }
        return true;
    }

    public FileIconLoader(MainActivity context, boolean isInZip) {
        this(context, isInZip, false);
    }

    public FileIconLoader(MainActivity context, boolean isInZip, boolean metadataOnly) {
        this.context = context;
        this.isInZip = isInZip;
        reloadDisplayPrefs();
        String mode;
        try {
            mode = PreferenceManager.getDefaultSharedPreferences(context)
                    .getString("pref_folder_size_mode", "archive");
        } catch (Exception e) {
            mode = "archive";
        }
        this.folderSizeMode = mode;
        boolean elevated = false;
        try {
            elevated = !metadataOnly
                    && PrivilegeManager.Files.fileBackendCached(context) != PrivilegeManager.Backend.NONE;
        } catch (Exception ignored) {
        }
        this.elevatedFileOps = elevated;
        // Ready checks are peek-only so adapter creation on the UI thread never
        // blocks on synchronous Binder IPC or su spawns.
        this.elevatedStatsAvailable = elevated
                || (PrivilegeManager.Root.isRootMode(context)
                        && PrivilegeManager.Root.isRootAvailableCached(context))
                || PrivilegeManager.Shizuku.hasPermissionCached();
        ensureCachedIcons(context, context.theme);
        this.loaderThemeVersion = iconThemeVersion;
    }

    private void syncThemeIcons() {
        ensureCachedIcons(context, context.theme);
        if (loaderThemeVersion != iconThemeVersion) {
            loaderThemeVersion = iconThemeVersion;
            iconMemo.clear();
        }
    }

    private static final Map<MainActivity, FileIconLoader> unifiedLoaders = new java.util.WeakHashMap<>();

    /**
     * Binds a file or directory icon using the exact same unified icon/thumbnail
     * engine and async LRU cache as the main dual-pane file list.
     */
    public static void bindUnifiedIcon(MainActivity activity, File file, boolean isDirectory, ImageView iconView) {
        if (activity == null || iconView == null || file == null) return;
        FileIconLoader loader;
        synchronized (unifiedLoaders) {
            loader = unifiedLoaders.get(activity);
            if (loader == null) {
                loader = new FileIconLoader(activity, false, true);
                unifiedLoaders.put(activity, loader);
            }
        }
        loader.bindUnifiedIconInternal(file, isDirectory, iconView);
    }

    private void bindUnifiedIconInternal(File file, boolean isDirectory, ImageView iconView) {
        syncThemeIcons();
        iconView.setColorFilter(null);
        String path = file.getPath();
        if (isDirectory) {
            iconView.setTag(path);
            iconView.setImageDrawable(cloneForView(cachedFolderIcon));
            return;
        }
        iconView.setTag(path);
        setupNonFolderIconView(path, iconView);
    }

    /** Refreshes display prefs (scale, date format, permissions) after Settings edits. */
    public void reloadDisplayPrefs() {
        int scale = UiPrefs.getScale(context);
        this.dateTextSize = UiPrefs.dateSize(scale);
        this.dateTextSizePx = Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
                this.dateTextSize, context.getResources().getDisplayMetrics()));
        int nextThumbPx = Math.max(64, Math.min(160, UiPrefs.iconDp(context, scale)));
        if (nextThumbPx != this.thumbPx) {
            this.thumbPx = nextThumbPx;
            iconMemo.clear();
        }
        this.datePattern = UiPrefs.getDatePattern(context);
        boolean nextShowPerms = UiPrefs.showFilePermissions(context);
        if (nextShowPerms != this.showPerms) {
            this.showPerms = nextShowPerms;
            permMemo.clear();
        }
    }

    public static Drawable getCachedApkIcon() {
        return cachedApkIcon;
    }

    public static Drawable getCachedPdfIcon() {
        return cachedPdfIcon;
    }

    public static Drawable getCachedZipIcon() {
        return cachedZipIcon;
    }

    public static Drawable getCachedJavaIcon() {
        return cachedJavaIcon;
    }

    public static Drawable getCachedJarIcon() {
        return cachedJarIcon;
    }

    /** Configures the ".." parent navigation row with its distinct 3D parent folder icon. */
    public void setupUpView(ImageView icon, TextView detail) {
        syncThemeIcons();
        icon.setTag(null);
        icon.setImageDrawable(cachedUpFolderIcon);
        if (detail != null) {
            pendingFolderRows.remove(detail);
            detail.setTag(null);
            detail.setVisibility(View.GONE);
        }
    }

    /** Listing metadata only: no thumbnails, content sniffing, shell stats or folder walks. */
    public void setupMetadataView(String name, boolean directory, long size, long modified,
                                  boolean up, ImageView icon, TextView detail) {
        syncThemeIcons();
        icon.setTag(null);
        detail.setTag(null);
        icon.setImageDrawable(up ? cachedUpFolderIcon : (directory ? cachedFolderIcon : resolveNonFolderIcon(name, icon, false)));
        applyDateTextSize(detail);
        if (up) {
            detail.setText("");
            detail.setVisibility(View.GONE);
        } else if (directory && modified <= 0) {
            detail.setText("");
            detail.setVisibility(View.INVISIBLE);
        } else {
            detail.setVisibility(View.VISIBLE);
            String date = modified > 0 || !directory ? UiPrefs.formatDate(datePattern, modified) : "";
            detail.setText(directory ? date : date + " " + FileSize.getHumanReadableFileSize(size));
        }
    }

    public void setupZipEntryView(ZipEntryInfo zipEntry, ImageView fileIconView, TextView fileDateView) {
        if (zipEntry == null) return;
        syncThemeIcons();
        if (zipEntry.isDirectory() && "..".equals(zipEntry.getName())) {
            fileIconView.setImageDrawable(cachedUpFolderIcon);
            fileDateView.setVisibility(View.INVISIBLE);
            return;
        }
        if (zipEntry.isDirectory() && zipEntry.getFullPath() != null) {
            fileIconView.setImageDrawable(cachedFolderIcon);
            fileDateView.setVisibility(View.VISIBLE);
            applyDateTextSize(fileDateView);
            StringBuilder sb = new StringBuilder(UiPrefs.formatDate(datePattern, zipEntry.getLastModified()));
            if (!"never".equals(folderSizeMode)) {
                sb.append(' ').append(FileSize.getHumanReadableFileSize(zipEntry.getSize()));
            }
            fileDateView.setText(sb);
        } else if (zipEntry.isDirectory()) {
            fileIconView.setImageDrawable(cachedFolderIcon);
            fileDateView.setVisibility(View.INVISIBLE);
        } else {
            setupZipEntryNonFolderIconView(zipEntry, fileIconView);
            // Replaces the static type icon with the real picture / rendered
            // drawable once the entry is decoded (kept as-is on failure).
            setupZipThumbnailAsync(zipEntry, fileIconView);
            fileDateView.setVisibility(View.VISIBLE);
            applyDateTextSize(fileDateView);
            StringBuilder sb = new StringBuilder(UiPrefs.formatDate(datePattern, zipEntry.getLastModified()));
            if (!"never".equals(folderSizeMode)) {
                sb.append(' ').append(FileSize.getHumanReadableFileSize(zipEntry.getSize()));
            }
            fileDateView.setText(sb);
        }
    }

    /** Cap so a giant archive entry is never decoded into memory for a row icon. */
    private static final long MAX_ZIP_THUMB_BYTES = 5 * 1024 * 1024;

    /** Images, plus drawable/mipmap XMLs (vector & shape drawables render like pictures). */
    private static boolean isZipThumbnailCandidate(String fullPath) {
        if (fullPath == null || fullPath.endsWith("/")) return false;
        String lower = fullPath.toLowerCase(Locale.ROOT);
        String ext = FilenameUtils.getExtension(lower);
        String dot = ext == null || ext.isEmpty() ? "" : "." + ext;
        if (FileUtils.matchExt(dot, FileUtils.IMAGE_EXTS)) return true;
        return ApkDrawableRenderer.isDrawableXmlPath(fullPath);
    }

    /** Row icons are small; rendering at 3x keeps them crisp without wasting memory. */
    private static final int THUMB_RENDER_PX = 96;

    /**
     * Loads a real thumbnail for an archive entry: images are decoded straight
     * from the entry stream; drawable XMLs (binary AXML inside APKs or plain
     * text XML) are inflated into a Drawable and rendered. Results are cached
     * per archive+entry+archive-mtime, including the fallback icon on failure,
     * so scrolling never re-decodes.
     */
    public void setupZipThumbnailAsync(ZipEntryInfo zipEntry, ImageView fileIconView) {
        if (zipEntry == null || fileIconView == null) return;
        String fullPath = zipEntry.getFullPath();
        File zip = zipEntry.getZipFile();
        if (fullPath == null || zip == null || !isZipThumbnailCandidate(fullPath)) {
            fileIconView.setTag(null);
            return;
        }
        long entrySize = zipEntry.getSize();
        if (entrySize == 0 || entrySize > MAX_ZIP_THUMB_BYTES) {
            fileIconView.setTag(null);
            return;
        }
        final int targetPx = this.thumbPx;
        final boolean isDark = cachedIconDark;
        final boolean isXmlDrawable = ApkDrawableRenderer.isDrawableXmlPath(fullPath);
        String key = "zip:" + zip.getAbsolutePath() + "!" + fullPath + ":" + zip.lastModified()
                + ":" + zip.length() + ":" + targetPx + (isXmlDrawable ? (isDark ? ":d" : ":l") : "");
        Drawable cached = zipThumbCache.get(key);
        if (cached != null) {
            fileIconView.setTag(null);
            fileIconView.setImageDrawable(cloneForView(cached));
            return;
        }
        final Drawable fallback = fileIconView.getDrawable();
        fileIconView.setTag(key);
        final int themeAtStart = iconThemeVersion;
        final java.lang.ref.WeakReference<ImageView> viewRef = new java.lang.ref.WeakReference<>(fileIconView);
        iconLoaderService.execute(() -> {
            ImageView iv = viewRef.get();
            if (cancelled || iv == null || iconThemeVersion != themeAtStart || !key.equals(iv.getTag())) {
                return;
            }
            Drawable result = loadZipEntryDrawable(zip, fullPath, targetPx, isDark);
            if (result == null) {
                if (isXmlDrawable) {
                    if (fallback != null && iconThemeVersion == themeAtStart) {
                        zipThumbCache.put(key, fallback);
                    }
                    return;
                }
                result = cachedImageIcon;
            }
            if (cancelled || iconThemeVersion != themeAtStart) return;
            final Drawable finalResult = result;
            zipThumbCache.put(key, finalResult);
            AppExecutors.runOnUiIfAlive(context, () -> {
                ImageView target = viewRef.get();
                if (cancelled || target == null || iconThemeVersion != themeAtStart) return;
                if (key.equals(target.getTag())) {
                    target.setImageDrawable(cloneForView(finalResult));
                }
            });
        });
    }

    private Drawable loadZipEntryDrawable(File zip, String fullPath, int targetPx, boolean isDark) {
        String lower = fullPath.toLowerCase(Locale.ROOT);
        String ext = "." + FilenameUtils.getExtension(lower);
        try {
            if (FileUtils.matchExt(ext, FileUtils.IMAGE_EXTS)) {
                Bitmap bm = decodeZipBitmap(zip, fullPath, targetPx);
                return bm != null ? new BitmapDrawable(context.getResources(), bm) : null;
            }
            int fallbackColor = isDark ? 0xFFFFFFFF : 0xFF000000;
            // Compiled (binary AXML) drawables must be inflated through the APK's
            // own resource table - see ApkDrawableRenderer for why the old
            // "decode to text + Drawable.createFromXml" approach never worked.
            ApkDrawableRenderer.Result result =
                    ApkDrawableRenderer.render(context, zip, fullPath, targetPx, fallbackColor);
            Bitmap rendered = ApkDrawableRenderer.rasterize(result, null, 0, targetPx);
            if (rendered == null || rendered.isRecycled()) return null;
            // A checkerboard keeps white/black artwork visible in every theme.
            Bitmap composited = ApkDrawableRenderer.onCheckerboard(rendered,
                    Math.max(6, rendered.getWidth() / 8));
            if (composited != null && composited != rendered) {
                rendered.recycle();
                return new BitmapDrawable(context.getResources(), composited);
            }
            return new BitmapDrawable(context.getResources(), rendered);
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] readZipEntry(File zip, String entryPath) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (InputStream in = ArchiveBrowseUtil.openEntry(zip, entryPath)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (baos.size() + n > MAX_ZIP_THUMB_BYTES) return null;
                baos.write(buf, 0, n);
            }
        } catch (Throwable t) {
            return null;
        }
        return baos.toByteArray();
    }

    private static Bitmap decodeZipBitmap(File zip, String entryPath, int targetPx) {
        int safeTarget = Math.max(32, targetPx);
        if (SvgRenderer.isSvgName(entryPath)) {
            return SvgRenderer.decodeBytes(readZipEntry(zip, entryPath), safeTarget, true);
        }
        try (InputStream in = ArchiveBrowseUtil.openEntry(zip, entryPath)) {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(in, null, options);
            if (options.outWidth <= 0 || options.outHeight <= 0) return null;
            int largest = Math.max(options.outWidth, options.outHeight);
            int scale = 1;
            while (largest / (scale * 2) >= safeTarget) {
                scale *= 2;
            }
            try (InputStream in2 = ArchiveBrowseUtil.openEntry(zip, entryPath)) {
                options.inSampleSize = scale;
                options.inJustDecodeBounds = false;
                return scaleToMaxPx(BitmapFactory.decodeStream(in2, null, options), safeTarget);
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static Bitmap scaleToMaxPx(Bitmap decoded, int maxPx) {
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

    public void setupFileView(File file, ImageView fileIconView, TextView fileDateView) {
        setupFileView(file, fileIconView, fileDateView, null);
    }

    public void setupFileView(File file, ImageView fileIconView, TextView fileDateView,
                              TextView symlinkArrowView) {
        syncThemeIcons();
        if (symlinkArrowView != null) {
            symlinkArrowView.setVisibility(View.GONE);
            symlinkArrowView.setTag(null);
        }
        String path = null;
        try {
            path = file != null ? file.getAbsolutePath() : null;
        } catch (Exception ignored) {
        }
        boolean inSystemDir = path != null && !isUserStorage(path) && !(file instanceof SafFile);
        OsEntryMeta osMeta = path != null ? osMetaCache.get(path) : null;
        if (file instanceof io.github.techsubodh.storage.root.VirtualEntryFile vf && symlinkArrowView != null) {
            symlinkArrowView.setVisibility(vf.isSymlink() ? View.VISIBLE : View.GONE);
        } else if (osMeta != null && symlinkArrowView != null) {
            symlinkArrowView.setVisibility(osMeta.isSymlink ? View.VISIBLE : View.GONE);
        }
        long[] meta = metaOf(file);
        if (meta[0] == 1 || (osMeta != null && osMeta.isDir)) {
            fileIconView.setImageDrawable(cachedFolderIcon);
            bindPackageFolderIcon(file, fileIconView);
            showFolderDate(file, fileDateView, meta);
            if (symlinkArrowView != null && osMeta == null && path != null
                    && !(file instanceof SafFile)
                    && !(file instanceof io.github.techsubodh.storage.root.VirtualEntryFile)) {
                bindOsMetaAsync(file, path, fileDateView, symlinkArrowView, true, false);
            }
        } else {
            pendingFolderRows.remove(fileDateView);
            long len = meta[1];
            long mt = meta[2];
            if (file instanceof io.github.techsubodh.storage.root.VirtualEntryFile vf
                    && vf.getPosixMode() != null) {
                fileDateView.setTag(null);
                fileDateView.setVisibility(View.VISIBLE);
                applyDateTextSize(fileDateView);
                fileDateView.setText(vf.getPosixMode() + " "
                        + FilePermissions.formatCompactSize(len));
            } else if (inSystemDir && osMeta != null && osMeta.posix10 != null) {
                fileDateView.setTag(null);
                fileDateView.setVisibility(View.VISIBLE);
                applyDateTextSize(fileDateView);
                fileDateView.setText(osMeta.posix10 + " "
                        + FilePermissions.formatCompactSize(osMeta.targetSize));
            } else {
                boolean listedStat = (file instanceof RootFile rf && rf.hasRootStat())
                        || (file instanceof ShizukuFile sf && sf.hasStat());
                boolean ghost = !listedStat && len <= 0 && mt <= 0 && isGhostFile(file);
                if ((len > 0 || mt > 0) || ghost || !elevatedStatsAvailable || listedStat) {
                    fileDateView.setTag(null);
                    if (ghost || (listedStat && len <= 0 && mt <= 0 && !showPerms)) {
                        fileDateView.setVisibility(View.INVISIBLE);
                    } else if (listedStat && len <= 0 && mt <= 0) {
                        String perms = detailPrefixIfPerms(file);
                        if (perms != null) {
                            fileDateView.setVisibility(View.VISIBLE);
                            applyDateTextSize(fileDateView);
                            fileDateView.setText(new StringBuilder(perms)
                                    .append(' ').append(FilePermissions.formatCompactSize(0)));
                        } else {
                            fileDateView.setVisibility(View.INVISIBLE);
                        }
                    } else {
                        showFileStats(file, fileDateView, len, mt);
                        if (!inSystemDir) {
                            maybeFetchPerms(file, fileDateView, len, mt);
                        }
                    }
                } else {
                    showFileStatsAsync(file, fileDateView);
                }
                if (osMeta == null && path != null && !(file instanceof SafFile)
                        && (inSystemDir || symlinkArrowView != null)) {
                    bindOsMetaAsync(file, path, fileDateView, symlinkArrowView, false, inSystemDir);
                }
            }
            setupNonFolderIconView(file.getPath(), fileIconView);
            String extension = FilenameUtils.getExtension(file.getName());
            if (!isInZip && extension != null
                    && FileUtils.matchExt("." + extension.toLowerCase(Locale.ROOT), FileUtils.AUDIO_EXTS)) {
                setupAudioThumbnail(file, mt, fileIconView);
            }
        }
    }

    /**
     * Runs {@code Os.lstat}/{@code Os.stat} strictly on {@link #osStatService}
     * (never on the UI thread and never via shell {@code ls -l}) to populate the
     * right-aligned {@code ->} symlink indicator and exact 10-char POSIX mode +
     * target size subtitle for system files.
     */
    private void bindOsMetaAsync(File file, String path, TextView fileDateView,
                                 TextView symlinkArrowView, boolean isFolderHint,
                                 boolean applyPosixSubtitle) {
        if (path == null || path.isEmpty()) return;
        if (symlinkArrowView != null) {
            symlinkArrowView.setTag(path);
        }
        if (applyPosixSubtitle && fileDateView != null) {
            fileDateView.setTag(path);
        }
        if (!pendingOsStats.add(path)) return;
        osStatService.execute(() -> {
            OsEntryMeta computed = null;
            try {
                if (file instanceof RootFile rf && rf.isLink() && rf.getRootMode() != null) {
                    String m = rf.getRootMode().trim();
                    String p10 = m.length() == 10 ? m : (m.length() == 9 ? "l" + m : null);
                    computed = new OsEntryMeta(true, rf.isDirectory(),
                            Math.max(0L, rf.length()), rf.lastModified(), p10);
                } else if (file instanceof ShizukuFile sf && sf.isLink() && sf.getMode() != null) {
                    String m = sf.getMode().trim();
                    String p10 = m.length() == 10 ? m : (m.length() == 9 ? "l" + m : null);
                    computed = new OsEntryMeta(true, sf.isDirectory(),
                            Math.max(0L, sf.length()), sf.lastModified(), p10);
                } else {
                    StructStat lstat = Os.lstat(path);
                    boolean isLink = OsConstants.S_ISLNK(lstat.st_mode);
                    StructStat target = lstat;
                    if (isLink) {
                        try {
                            StructStat resolved = Os.stat(path);
                            if (resolved != null) target = resolved;
                        } catch (Throwable ignored) {
                            // Broken or restricted symlink target: keep lstat fallback.
                        }
                    }
                    boolean isDir = OsConstants.S_ISDIR(target.st_mode);
                    long targetSize = isDir ? 0L : Math.max(0L, target.st_size);
                    long mtimeMs = target.st_mtime * 1000L;
                    String posix10 = FilePermissions.formatPosix10(lstat.st_mode, isLink);
                    computed = new OsEntryMeta(isLink, isDir, targetSize, mtimeMs, posix10);
                }
            } catch (Throwable ignored) {
                // Unstatable path: cache sentinel so rebinds do not loop.
                boolean fallbackLink = (file instanceof RootFile rf && rf.isLink())
                        || (file instanceof ShizukuFile sf && sf.isLink());
                computed = new OsEntryMeta(fallbackLink, isFolderHint, 0L, 0L, null);
            } finally {
                pendingOsStats.remove(path);
            }
            if (computed == null) return;
            osMetaCache.put(path, computed);
            final OsEntryMeta result = computed;
            AppExecutors.runOnUiIfAlive(context, () -> {
                if (symlinkArrowView != null && path.equals(symlinkArrowView.getTag())) {
                    symlinkArrowView.setVisibility(result.isSymlink ? View.VISIBLE : View.GONE);
                }
                if (applyPosixSubtitle && fileDateView != null && path.equals(fileDateView.getTag())
                        && !result.isDir && result.posix10 != null) {
                    fileDateView.setVisibility(View.VISIBLE);
                    applyDateTextSize(fileDateView);
                    fileDateView.setText(result.posix10 + " "
                            + FilePermissions.formatCompactSize(result.targetSize));
                }
            });
        });
    }

    private void setupAudioThumbnail(File file, long modified, ImageView imageView) {
        String path = file.getAbsolutePath();
        String key = AudioArtworkLoader.cacheKey(path, modified);
        imageView.setTag(key);
        Bitmap cached = AudioArtworkLoader.getThumbnail(path, modified);
        if (cached != null) {
            imageView.setImageDrawable(new BitmapDrawable(context.getResources(), cached));
            return;
        }
        imageView.setImageDrawable(cloneForView(cachedMusicPlaceholderIcon));
        final java.lang.ref.WeakReference<ImageView> viewRef = new java.lang.ref.WeakReference<>(imageView);
        AudioArtworkLoader.loadThumbnail(path, modified, bitmap -> {
            ImageView target = viewRef.get();
            if (target == null || bitmap == null || bitmap.isRecycled() || cancelled || !key.equals(target.getTag())) return;
            target.setImageDrawable(new BitmapDrawable(context.getResources(), bitmap));
        });
    }

    private String detailPrefixIfPerms(File file) {
        if (!showPerms || file == null) return null;
        try {
            String path = file.getAbsolutePath();
            return isUserStorage(path) ? null : permOf(file, path);
        } catch (Exception e) {
            return null;
        }
    }

    private void showFileStats(File file, TextView view, long size, long mtime) {
        view.setVisibility(View.VISIBLE);
        applyDateTextSize(view);
        view.setText(new StringBuilder(detailPrefix(file, mtime))
                .append(' ').append(FileSize.getHumanReadableFileSize(size)));
    }

    /**
     * TextView.setTextSize() re-measures and requests a layout even when the size
     * is unchanged. Called per bound row that made every bind cost a layout pass,
     * which is what made big folders stutter while scrolling.
     */
    private void applyDateTextSize(TextView view) {
        if (view.getTextSize() != dateTextSizePx) view.setTextSize(dateTextSize);
    }

    /**
     * Leading detail text for a row: the formatted date, or Unix permissions
     * when the permissions option is on and the path is outside user storage.
     * Unknown permissions fall back to the date until the async lookup replaces
     * them.
     */
    private String detailPrefix(File file, long mtime) {
        String date = UiPrefs.formatDate(datePattern, mtime);
        if (!showPerms || file == null) return date;
        String path;
        try {
            path = file.getAbsolutePath();
        } catch (Exception e) {
            return date;
        }
        if (isUserStorage(path)) return date;
        String perms = permOf(file, path);
        return perms != null ? perms : date;
    }

    /**
     * Permission display for a path ("rwxr-x--x (750)"), or null when unknown.
     * Listing-carried metadata first ({@link RootFile} and {@link ShizukuFile} cache
     * either the {@code ls -l} mode column or octal stat output), then a local
     * {@code lstat}, which answers every world-stat-able path such as /system
     * with no shell at all. Misses are not memoized here so the async backend
     * lookup can fill the memo.
     */
    private String permOf(File file, String path) {
        String memo = permMemo.get(path);
        if (memo != null) return memo.isEmpty() ? null : memo;
        String perms = null;
        String mode = null;
        if (file instanceof RootFile) {
            mode = ((RootFile) file).getRootMode();
        } else if (file instanceof ShizukuFile) {
            mode = ((ShizukuFile) file).getMode();
        }
        if (mode != null) {
            perms = FilePermissions.formatLsMode(mode);
            if (perms == null) perms = FilePermissions.formatOctal(mode);
        }
        if (perms == null) {
            int stMode = statModeLocal(path);
            if (stMode >= 0) perms = FilePermissions.formatMode(stMode);
        }
        if (perms != null) permMemo.put(path, perms);
        return perms;
    }

    /** Local lstat; -1 when the app uid cannot stat the path. */
    private static int statModeLocal(String path) {
        try {
            return Os.lstat(path).st_mode;
        } catch (Throwable t) {
            return -1;
        }
    }

    private boolean canElevateStats() {
        return elevatedStatsAvailable;
    }

    /**
     * {@code stat -c %a} through the active backend, or null when it cannot
     * answer. The root mirror alone returns "Root mode is disabled" outside
     * root mode, which used to memoize a permanent miss for every row while
     * Shizuku was live; under Shizuku the shared shell session answers.
     */
    private String backendPermissions(String path) {
        try {
            if (PrivilegeManager.Root.isRootAvailable(context)) {
                PrivilegeManager.Root.StatInfo st = PrivilegeManager.Root.statInfo(context, path);
                if (st != null && st.exists() && st.mode() != null) {
                    return FilePermissions.formatOctal(st.mode());
                }
                return FilePermissions.formatOctal(
                        PrivilegeManager.Root.getPermissions(context, path));
            }
            if (PrivilegeManager.active(context) == PrivilegeManager.Backend.SHIZUKU
                    || PrivilegeManager.Shizuku.ready()) {
                ShellSession.Result r = PrivilegeManager.shell().exec(
                        "stat -c %a " + ShellQuote.escapeShellArg(path), 30);
                if (r.success && r.stdout != null) {
                    return FilePermissions.formatOctal(r.stdout.trim());
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Kicks the backend permission lookup for a row whose date is already shown. */
    private void maybeFetchPerms(File file, TextView view, long size, long mtime) {
        if (!showPerms) return;
        String path;
        try {
            path = file.getAbsolutePath();
        } catch (Exception e) {
            return;
        }
        if (isUserStorage(path) || permMemo.get(path) != null) return;
        if (!canElevateStats()) {
            permMemo.put(path, "");
            return;
        }
        requestBackendPerms(file, path, view, size, mtime);
    }

    /**
     * Backend permission lookup for one path, deduped per path like the
     * size/mtime stats and bounded by the same per-listing budget. Resolves
     * perms or "" (failed) into the memo and re-renders the row while it is
     * still bound to this path; folder rows fall back to their date detail
     * instead of staying blank.
     */
    private void requestBackendPerms(File file, String path, TextView view, long size, long mtime) {
        // Tag the row first: when a lookup for this path is already in flight
        // that one renders it, and a recycled row must not keep a stale tag.
        view.setTag(path);
        synchronized (STATS_LOCK) {
            if (!pendingStats.add(path)) return;
        }
        if (backendStatBudget.getAndDecrement() <= 0) {
            releasePending(path);
            // Budget spent: remember the miss so rebinding does not retry, and
            // keep the ordinary detail visible.
            permMemo.put(path, "");
            if (treatAsFolder(file)) restoreFolderRow(file, view, mtime);
            return;
        }
        backendStatService.execute(() -> {
            if (!path.equals(view.getTag())) {
                releasePending(path);
                return;
            }
            String resolved = backendPermissions(path);
            releasePending(path);
            permMemo.put(path, resolved != null ? resolved : "");
            if (!path.equals(view.getTag())) return;
            final String perms = resolved;
            AppExecutors.runOnUiIfAlive(context, () -> {
                if (!path.equals(view.getTag())) return;
                if (perms != null) {
                    if (treatAsFolder(file)) {
                        renderFolderDetail(file, view, perms);
                    } else {
                        view.setVisibility(View.VISIBLE);
                        applyDateTextSize(view);
                        view.setText(new StringBuilder(perms)
                                .append(' ').append(FileSize.getHumanReadableFileSize(size)));
                    }
                } else if (treatAsFolder(file)) {
                    restoreFolderRow(file, view, mtime);
                }
            });
        });
    }

    /** Date-based folder detail again after permissions turned out unavailable. */
    private void restoreFolderRow(File file, TextView view, long mtime) {
        showFolderDate(file, view, new long[]{1, 0, mtime});
    }

    /** Folder row detail: permissions text, plus the folder size per its mode. */
    private void renderFolderDetail(File file, TextView view, String perms) {
        if (UiPrefs.folderSizeMode(context) == UiPrefs.FOLDER_SIZE_NONE) {
            view.setVisibility(View.VISIBLE);
            applyDateTextSize(view);
            view.setText(perms);
            return;
        }
        showFolderSizeAndDate(file, view, perms);
    }

    /**
     * isDir/size/mtime for a listing entry, memoized per listing. Every rebind
     * of a plain {@link File} otherwise costs three syscalls, which is what made
     * large system folders such as /vendor stutter while scrolling.
     */
    private long[] metaOf(File file) {
        String key;
        try {
            key = file.getAbsolutePath();
        } catch (Exception e) {
            return statDirect(file);
        }
        long[] memo = metaMemo.get(key);
        if (memo != null) return memo;
        long[] fresh = statDirect(file);
        metaMemo.put(key, fresh);
        return fresh;
    }

    private static long[] statDirect(File file) {
        long[] meta = new long[3];
        meta[0] = treatAsFolder(file) ? 1 : 0;
        // Read the date for folders too. Leaving it at 0 made every folder row
        // take the backend path and spawn a shell stat, which was far slower
        // than the local stat that already answers this.
        try {
            meta[2] = file.lastModified();
        } catch (Exception ignored) {
        }
        if (meta[0] == 0) {
            try {
                meta[1] = file.length();
            } catch (Exception ignored) {
            }
        }
        return meta;
    }

    private void showFileStatsAsync(File file, TextView fileDateView) {
        String tag = file.getAbsolutePath();
        Long cachedSize = sizeCache.get(tag);
        Long cachedMtime = mtimeCache.get(tag);
        if (cachedSize != null && cachedMtime != null) {
            fileDateView.setTag(null);
            if (cachedSize > 0 || cachedMtime > 0) {
                showFileStats(file, fileDateView, cachedSize, cachedMtime);
                maybeFetchPerms(file, fileDateView, cachedSize, cachedMtime);
            } else {
                fileDateView.setVisibility(View.INVISIBLE);
            }
            return;
        }
        fileDateView.setVisibility(View.INVISIBLE);
        fileDateView.setTag(tag);
        if (!claimBackendStatSlot(tag)) return;
        synchronized (STATS_LOCK) {
            // A shell stat per row per bind is what made /vendor crawl, so only
            // one lookup per path may be in flight and failures are cached too.
            if (!pendingStats.add(tag)) return;
        }
        backendStatService.execute(() -> {
            if (!tag.equals(fileDateView.getTag())) {
                releasePending(tag);
                return;
            }
            long size = -1;
            long mtime = 0;
            boolean usedSingleStat = false;
            try {
                if (PrivilegeManager.Root.isRootAvailable(context)) {
                    PrivilegeManager.Root.StatInfo st = PrivilegeManager.Root.statInfo(context, tag);
                    if (st != null && st.exists()) {
                        usedSingleStat = true;
                        size = st.isDirectory() ? 0L : Math.max(0L, st.length());
                        mtime = Math.max(0L, st.lastModified());
                        if (showPerms && !isUserStorage(tag) && permMemo.get(tag) == null) {
                            String resolved = st.mode() != null ? FilePermissions.formatOctal(st.mode()) : null;
                            permMemo.put(tag, resolved != null ? resolved : "");
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            if (!usedSingleStat) {
                try {
                    size = PrivilegeManager.Files.getSize(context, tag);
                } catch (Exception ignored) {}
                try {
                    mtime = PrivilegeManager.Files.getMtime(context, tag);
                } catch (Exception ignored) {}
                // Piggyback the permission lookup on the same backend round trip
                // instead of queueing a second shell stat for the row.
                if (showPerms && !isUserStorage(tag) && permMemo.get(tag) == null) {
                    String resolved = backendPermissions(tag);
                    permMemo.put(tag, resolved != null ? resolved : "");
                }
            }
            releasePending(tag);
            sizeCache.put(tag, size);
            mtimeCache.put(tag, mtime);
            if (!tag.equals(fileDateView.getTag())) return;
            // Memoize the negative result too. Empty files stat as 0/0, and
            // without this every rebind of an empty root-only row asked the
            // backend again, spending two shell spawns each time.
            long[] memo = new long[]{0, Math.max(0, size), Math.max(0, mtime)};
            metaMemo.put(tag, memo);
            if (size <= 0 && mtime <= 0) return;
            final long finalSize = memo[1];
            final long finalMtime = memo[2];
            AppExecutors.runOnUiIfAlive(context, () -> {
                if (tag.equals(fileDateView.getTag())) showFileStats(file, fileDateView, finalSize, finalMtime);
            });
        });
    }

    private static void releasePending(String tag) {
        synchronized (STATS_LOCK) {
            pendingStats.remove(tag);
        }
    }

    private static boolean treatAsFolder(File file) {
        try {
            if (file instanceof io.github.techsubodh.storage.saf.PackageFolderFile) {
                return true;
            }
            if (file instanceof io.github.techsubodh.storage.root.VirtualEntryFile vf) {
                return vf.isDirectory();
            }
            if (file instanceof ShizukuFile || (file instanceof RootFile && ((RootFile) file).hasRootStat()))
                return file.isDirectory();
            if (file.isDirectory()) return file.exists();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isGhostFile(File file) {
        try {
            if (file instanceof ShizukuFile || file instanceof RootFile) return false;
            return !file.exists();
        } catch (Exception e) {
            return false;
        }
    }

    private void showFolderDate(File file, TextView fileDateView, long[] meta) {
        long mtime = meta[2];
        // Permissions option: folders outside user storage show permissions
        // instead of the date (size still follows its own mode).
        if (showPerms) {
            String path;
            try {
                path = file.getAbsolutePath();
            } catch (Exception e) {
                path = null;
            }
            if (path != null && !isUserStorage(path)) {
                String perms = permOf(file, path);
                if (perms != null) {
                    fileDateView.setTag(null);
                    renderFolderDetail(file, fileDateView, perms);
                    return;
                }
                if (permMemo.get(path) == null) {
                    if (!canElevateStats()) {
                        permMemo.put(path, "");
                    } else {
                        // Unknown so far: one budgeted backend lookup owns the
                        // row and falls back to the date logic below on failure
                        // or for later rebinds.
                        fileDateView.setVisibility(View.INVISIBLE);
                        requestBackendPerms(file, path, fileDateView, 0, mtime);
                        return;
                    }
                }
            }
        }
        int sizeMode = UiPrefs.folderSizeMode(context);
        if (sizeMode == UiPrefs.FOLDER_SIZE_NONE) {
            // "Never": date-only row
            fileDateView.setTag(null);
            if (mtime > 0) {
                fileDateView.setVisibility(View.VISIBLE);
                applyDateTextSize(fileDateView);
                fileDateView.setText(UiPrefs.formatDate(datePattern, mtime));
                return;
            }
        } else if (mtime > 0) {
            fileDateView.setTag(null);
            showFolderSizeAndDate(file, fileDateView, UiPrefs.formatDate(datePattern, mtime));
            return;
        }

        String tag = file.getAbsolutePath();
        Long cached = mtimeCache.get(tag);
        if (cached != null && cached > 0) {
            fileDateView.setTag(null);
            if (sizeMode == UiPrefs.FOLDER_SIZE_NONE) {
                fileDateView.setVisibility(View.VISIBLE);
                applyDateTextSize(fileDateView);
                fileDateView.setText(UiPrefs.formatDate(datePattern, cached));
            } else {
                showFolderSizeAndDate(file, fileDateView, UiPrefs.formatDate(datePattern, cached));
            }
            return;
        }

        boolean canElevate = canElevateStats()
                && !(file instanceof RootFile rf && rf.hasRootStat())
                && !(file instanceof ShizukuFile sf && sf.hasStat());

        if (!canElevate) {
            fileDateView.setTag(null);
            fileDateView.setVisibility(View.INVISIBLE);
            return;
        }

        fileDateView.setVisibility(View.INVISIBLE);
        fileDateView.setTag(tag);
        if (!claimBackendStatSlot(tag)) return;
        synchronized (STATS_LOCK) {
            if (!pendingStats.add(tag)) return;
        }
        backendStatService.execute(() -> {
            if (!tag.equals(fileDateView.getTag())) {
                releasePending(tag);
                return;
            }
            long m = 0;
            try {
                m = PrivilegeManager.Files.getMtime(context, tag);
            } catch (Exception ignored) {}
            releasePending(tag);
            mtimeCache.put(tag, m);
            if (m <= 0 || !tag.equals(fileDateView.getTag())) return;
            long[] memo = metaMemo.get(tag);
            if (memo != null) memo[2] = m;
            final long finalM = m;
            AppExecutors.runOnUiIfAlive(context, () -> {
                if (tag.equals(fileDateView.getTag())) {
                    if (sizeMode == UiPrefs.FOLDER_SIZE_NONE) {
                        fileDateView.setVisibility(View.VISIBLE);
                        applyDateTextSize(fileDateView);
                        fileDateView.setText(UiPrefs.formatDate(datePattern, finalM));
                    } else {
                        showFolderSizeAndDate(file, fileDateView, UiPrefs.formatDate(datePattern, finalM));
                    }
                }
            });
        });
    }

    public static boolean isUserStorage(String path) {
        if (path == null) return false;
        return path.startsWith("/storage/")
                || path.startsWith("/sdcard")
                || path.startsWith("/mnt/media_rw/")
                || path.startsWith("/mnt/sdcard")
                || path.equals("/storage")
                || path.equals("/sdcard");
    }

    private boolean shouldMeasureFolder(File file, int mode) {
        if (file == null || mode == UiPrefs.FOLDER_SIZE_NONE || !treatAsFolder(file)) return false;
        String path;
        try {
            path = file.getAbsolutePath();
        } catch (Exception e) {
            return false;
        }
        if (FileTreeStats.virtualFilesystem(path)) return false;
        if (mode == UiPrefs.FOLDER_SIZE_USER && !isUserStorage(path)) return false;
        return true;
    }

    /**
     * Upfront batch prefetcher called when an adapter binds a folder listing.
     * Measures uncached visible subdirectories first via one persistent {@code mpio serve}
     * batch round-trip (or Shizuku {@code dirSizeTree} fallback when unrooted),
     * then remaining folders in chunked low-priority slices.
     */
    public void prefetchListingSizes(Object[] values) {
        if (cancelled || isInZip || values == null || values.length == 0) return;
        final int mode = UiPrefs.folderSizeMode(context);
        if (mode == UiPrefs.FOLDER_SIZE_NONE) return;
        final Object[] snapshot = values.clone();
        folderSizeService.execute(() -> {
            if (cancelled) return;
            List<File> candidates = new ArrayList<>();
            for (Object item : snapshot) {
                if (cancelled) return;
                if (item instanceof File f && shouldMeasureFolder(f, mode)) {
                    candidates.add(f);
                }
            }
            if (!candidates.isEmpty() && !cancelled) {
                runBatchPrefetch(candidates);
            }
        });
    }

    private void runBatchPrefetch(List<File> candidates) {
        if (cancelled) return;
        Map<String, Long> cachedHits = new HashMap<>();
        List<File> uncached = new ArrayList<>();
        for (File dir : candidates) {
            if (cancelled) return;
            Long cached = DirSizeCache.peek(dir);
            if (cached != null) {
                cachedHits.put(dir.getAbsolutePath(), cached);
            } else if (!DirSizeCache.isInCooldown(dir)) {
                uncached.add(dir);
            }
        }
        if (!cachedHits.isEmpty()) {
            postApplyFolderSizes(cachedHits);
        }
        if (uncached.isEmpty() || cancelled) return;

        int endFirst = Math.min(SIZE_BATCH_FIRST_CHUNK, uncached.size());
        measureDirectoryBatch(uncached.subList(0, endFirst));
        for (int i = endFirst; i < uncached.size(); i += SIZE_BATCH_NEXT_CHUNK) {
            if (cancelled) return;
            int end = Math.min(i + SIZE_BATCH_NEXT_CHUNK, uncached.size());
            measureDirectoryBatch(uncached.subList(i, end));
        }
    }

    private void enqueueScrollFolder(File file) {
        if (cancelled || file == null) return;
        String path = file.getAbsolutePath();
        synchronized (scrollBatchLock) {
            if (pendingScrollPaths.contains(path) || pendingScrollDirs.size() >= 64) return;
            pendingScrollPaths.add(path);
            pendingScrollDirs.add(file);
            if (scrollBatchFuture == null || scrollBatchFuture.isDone()) {
                scrollBatchFuture = folderSizeService.schedule(
                        this::drainScrollBatch, SIZE_SCROLL_COALESCE_MS, TimeUnit.MILLISECONDS);
            }
        }
    }

    private void drainScrollBatch() {
        List<File> batch;
        synchronized (scrollBatchLock) {
            scrollBatchFuture = null;
            if (pendingScrollDirs.isEmpty() || cancelled) {
                pendingScrollDirs.clear();
                pendingScrollPaths.clear();
                return;
            }
            batch = new ArrayList<>(pendingScrollDirs);
            pendingScrollDirs.clear();
            pendingScrollPaths.clear();
        }
        List<File> needed = new ArrayList<>(batch.size());
        Map<String, Long> hits = new HashMap<>();
        for (File dir : batch) {
            Long cached = DirSizeCache.peek(dir);
            if (cached != null) {
                hits.put(dir.getAbsolutePath(), cached);
            } else if (!DirSizeCache.isInCooldown(dir)) {
                needed.add(dir);
            }
        }
        if (!hits.isEmpty()) postApplyFolderSizes(hits);
        if (!needed.isEmpty() && !cancelled) measureDirectoryBatch(needed);
    }

    private void measureDirectoryBatch(List<File> dirs) {
        if (cancelled || dirs == null || dirs.isEmpty()) return;
        List<File> claimed = new ArrayList<>(dirs.size());
        List<String> claimedPaths = new ArrayList<>(dirs.size());
        for (File d : dirs) {
            String p = d.getAbsolutePath();
            if (DirSizeCache.tryClaimScan(p)) {
                claimed.add(d);
                claimedPaths.add(p);
            }
        }
        if (claimed.isEmpty()) return;
        try {
            boolean needsElevatedProbe = (PrivilegeManager.Root.isRootMode(context)
                        && PrivilegeManager.Root.isRootAvailableCached(context))
                    || PrivilegeManager.active(context) == PrivilegeManager.Backend.ROOT;
            // Unreadable/system dirs only justify a live su probe when the user
            // already selected Root mode in Settings; never prompt on first launch.
            if (!needsElevatedProbe && PrivilegeManager.Root.isRootMode(context)) {
                for (File d : claimed) {
                    String p = d.getAbsolutePath();
                    if (!isUserStorage(p) || PrivilegeManager.Shizuku.isRestrictedAndroidDataPath(p) || !d.canRead()) {
                        needsElevatedProbe = true;
                        break;
                    }
                }
            }
            boolean rootAvail = false;
            if (needsElevatedProbe) {
                try {
                    rootAvail = PrivilegeManager.Root.isRootAvailable(context);
                } catch (Exception ignored) {
                }
            }
            boolean useNativeBatch = rootAvail;
            if (!useNativeBatch) {
                boolean anyNeedsShizuku = false;
                for (File d : claimed) {
                    String p = d.getAbsolutePath();
                    if (!isUserStorage(p) || PrivilegeManager.Shizuku.isRestrictedAndroidDataPath(p) || !d.canRead()) {
                        anyNeedsShizuku = true;
                        break;
                    }
                }
                if (anyNeedsShizuku
                        && PrivilegeManager.Files.fileBackendCached(context) == PrivilegeManager.Backend.SHIZUKU
                        && PrivilegeManager.Native.isShizukuNativeReady(context)) {
                    useNativeBatch = true;
                }
            }
            Map<String, Long> batchResolved = Collections.emptyMap();
            if (useNativeBatch) {
                final Map<String, Long> uiBuffer = new HashMap<>();
                final long[] lastFlushMs = {System.currentTimeMillis()};
                PrivilegeManager.Native.BatchResult batch =
                        PrivilegeManager.Native.measureSizesBatch(context, claimedPaths, 500L, 2000L,
                                (path, bytes) -> {
                                    DirSizeCache.record(new File(path), bytes);
                                    if (!cancelled) {
                                        uiBuffer.put(path, bytes);
                                        long now = System.currentTimeMillis();
                                        if (now - lastFlushMs[0] >= 80L) {
                                            lastFlushMs[0] = now;
                                            Map<String, Long> flush = new HashMap<>(uiBuffer);
                                            uiBuffer.clear();
                                            postApplyFolderSizes(flush);
                                        }
                                    }
                                });
                if (!cancelled && !uiBuffer.isEmpty()) {
                    postApplyFolderSizes(new HashMap<>(uiBuffer));
                    uiBuffer.clear();
                }
                if (!batch.sizes().isEmpty()) {
                    DirSizeCache.scheduleSave();
                }
                for (String t : batch.timedOut()) {
                    DirSizeCache.recordCooldown(t, DirSizeCache.COOLDOWN_TIMEOUT_MS);
                }
                for (String f : batch.failed()) {
                    DirSizeCache.recordCooldown(f, DirSizeCache.COOLDOWN_ERROR_MS);
                }
                if (batch.sizes() != null) batchResolved = batch.sizes();
                if (batchResolved.keySet().containsAll(claimedPaths)) {
                    return;
                }
                // Partial batch (some timed out / failed / missing): fall
                // through to the fallback below for the unresolved paths
                // instead of dropping them.
            }

            // Unrooted/fallback path: try parent tree once via Shizuku per parent across chunks,
            // then local stack walk for normal app-readable folders.
            Map<String, Long> resolved = new HashMap<>();
            List<File> remaining = new ArrayList<>();
            for (File d : claimed) {
                if (cancelled) return;
                String p = d.getAbsolutePath();
                if (batchResolved.containsKey(p)) continue;
                boolean needsShell = !isUserStorage(p)
                        || PrivilegeManager.Shizuku.isRestrictedAndroidDataPath(p)
                        || !d.canRead();
                if (!needsShell) {
                    long sz = calculateLocalFolderSize(d);
                    if (sz >= 0L) {
                        resolved.put(p, sz);
                        postApplyFolderSizes(java.util.Collections.singletonMap(p, sz));
                    } else {
                        DirSizeCache.recordCooldown(p, DirSizeCache.COOLDOWN_TIMEOUT_MS);
                    }
                    continue;
                }
                File parent = d.getParentFile();
                if (parent != null && queriedTreeParents.add(parent.getAbsolutePath())) {
                    Map<String, Long> tree = PrivilegeManager.Files.dirSizeTree(context, parent.getAbsolutePath());
                    if (tree != null && !tree.isEmpty()) {
                        resolved.putAll(tree);
                        postApplyFolderSizes(tree);
                    }
                }
                if (!resolved.containsKey(p)) {
                    Long treeCached = DirSizeCache.peek(d);
                    if (treeCached != null) {
                        resolved.put(p, treeCached);
                        postApplyFolderSizes(java.util.Collections.singletonMap(p, treeCached));
                    } else {
                        remaining.add(d);
                    }
                }
            }
            for (File d : remaining) {
                if (cancelled) return;
                String p = d.getAbsolutePath();
                long du = PrivilegeManager.Files.dirSize(context, p);
                if (du >= 0L) {
                    resolved.put(p, du);
                    postApplyFolderSizes(java.util.Collections.singletonMap(p, du));
                } else {
                    DirSizeCache.recordCooldown(p,
                            du == PrivilegeManager.Native.DIR_SIZE_TIMED_OUT
                                    ? DirSizeCache.COOLDOWN_TIMEOUT_MS
                                    : DirSizeCache.COOLDOWN_ERROR_MS);
                }
            }
            if (!resolved.isEmpty()) {
                DirSizeCache.recordBatch(resolved);
            }
        } finally {
            DirSizeCache.releaseScans(claimedPaths);
        }
    }

    private void postApplyFolderSizes(Map<String, Long> sizes) {
        if (cancelled || sizes == null || sizes.isEmpty()) return;
        AppExecutors.runOnUiIfAlive(context, () -> {
            if (cancelled) return;
            Iterator<Map.Entry<TextView, PendingFolderRow>> it = pendingFolderRows.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<TextView, PendingFolderRow> entry = it.next();
                TextView tv = entry.getKey();
                PendingFolderRow row = entry.getValue();
                if (tv == null || row == null || !row.path.equals(tv.getTag())) {
                    it.remove();
                    continue;
                }
                Long sz = sizes.get(row.path);
                if (sz != null && sz >= 0L) {
                    tv.setText(new StringBuilder(row.prefix)
                            .append(' ')
                            .append(FileSize.getHumanReadableFileSize(sz)));
                    it.remove();
                }
            }
        });
    }

    private void showFolderSizeAndDate(File file, TextView fileDateView, String dateStr) {
        fileDateView.setVisibility(View.VISIBLE);
        applyDateTextSize(fileDateView);
        if (file == null) {
            pendingFolderRows.remove(fileDateView);
            fileDateView.setText(dateStr);
            return;
        }
        int mode = UiPrefs.folderSizeMode(context);
        if (mode == UiPrefs.FOLDER_SIZE_NONE) {
            pendingFolderRows.remove(fileDateView);
            fileDateView.setText(dateStr);
            return;
        }
        String path = file.getAbsolutePath();
        if (mode == UiPrefs.FOLDER_SIZE_USER && !isUserStorage(path)) {
            pendingFolderRows.remove(fileDateView);
            fileDateView.setText(dateStr);
            return;
        }
        Long cached = DirSizeCache.peek(file);
        if (cached != null) {
            pendingFolderRows.remove(fileDateView);
            fileDateView.setTag(null);
            fileDateView.setText(new StringBuilder(dateStr).append(' ').append(FileSize.getHumanReadableFileSize(cached)));
            return;
        }
        fileDateView.setText(dateStr);
        if (!shouldMeasureFolder(file, mode) || DirSizeCache.isInCooldown(path)) {
            pendingFolderRows.remove(fileDateView);
            return;
        }
        fileDateView.setTag(path);
        pendingFolderRows.put(fileDateView, new PendingFolderRow(file, path, dateStr));
        if (DirSizeCache.isReady() && !DirSizeCache.isInFlight(path)) {
            enqueueScrollFolder(file);
        }
    }

    private static final int SIZE_WALK_MAX_ENTRIES = 20000;
    private static final long SIZE_WALK_MAX_TIME_MS = 4000;

    private static long calculateLocalFolderSize(File dir) {
        if (dir == null || !treatAsFolder(dir)) return 0;
        String path = dir.getAbsolutePath();
        if (FileTreeStats.virtualFilesystem(path)) return 0;
        if (!dir.canRead()) return -1;
        long deadline = System.currentTimeMillis() + SIZE_WALK_MAX_TIME_MS;
        ArrayDeque<File> stack = new ArrayDeque<>();
        stack.push(dir);
        long total = 0;
        int visited = 0;
        boolean rootChecked = false;
        while (!stack.isEmpty()) {
            if (++visited > SIZE_WALK_MAX_ENTRIES || System.currentTimeMillis() > deadline) return -1;
            File f = stack.pop();
            File[] children;
            try {
                children = f.listFiles();
            } catch (Exception e) {
                children = null;
            }
            if (!rootChecked) {
                rootChecked = true;
                if (children == null) return -1; // Unreadable root directory should never be treated as 0B
            }
            if (children == null) return -1;
            for (File c : children) {
                if (c == null) continue;
                if (FileUtils.isSymlink(c)) continue;
                if (c.isDirectory()) {
                    stack.push(c);
                } else {
                    total += c.length();
                }
            }
        }
        return total;
    }

    private static boolean isDataAppRoot(String path) {
        if (path == null || path.isEmpty()) return false;
        String p = path.endsWith("/") && path.length() > 1 ? path.substring(0, path.length() - 1) : path;
        return p.equals("/data/app");
    }

    private static boolean isInsideDataApp(String path) {
        if (path == null || path.isEmpty()) return false;
        String p = path.endsWith("/") && path.length() > 1 ? path.substring(0, path.length() - 1) : path;
        return p.startsWith("/data/app/");
    }

    private String resolvePackageName(File file, String listedDir) {
        String name = file.getName();
        if (name == null || name.isEmpty()) return null;
        if (isDataRoot(listedDir)) {
            return PackageGuards.isPackageNameValid(name) ? name : null;
        }
        if (isDataAppRoot(listedDir)) {
            // Android 8+: /data/app/~~.../com.pkg-... or legacy /data/app/com.pkg-...
            int dash = name.indexOf('-');
            String possiblePkg = dash > 0 ? name.substring(0, dash) : name;
            if (PackageGuards.isPackageNameValid(possiblePkg)) {
                return possiblePkg;
            }
            if (file.isDirectory()) {
                File[] children = null;
                try {
                    children = file.listFiles();
                } catch (Exception ignored) {}
                if (children != null && children.length > 0) {
                    for (File c : children) {
                        String cn = c.getName();
                        int cDash = cn.indexOf('-');
                        String cPkg = cDash > 0 ? cn.substring(0, cDash) : cn;
                        if (PackageGuards.isPackageNameValid(cPkg)) {
                            return cPkg;
                        }
                    }
                } else if (PrivilegeManager.Files.fileOpsOn(context)) {
                    // Try fast shell lookup if unreadable by normal user
                    try {
                        ShellSession.ShellResult r =
                                PrivilegeManager.Root.executeFs(context,
                                        "ls -1 -- " + ShellQuote.escapeShellArg(file.getAbsolutePath()) + " 2>/dev/null | head -n 5", 5);
                        if (r != null && r.isSuccess() && r.output() != null) {
                            for (String line : r.output().split("\\r?\\n")) {
                                String cn = line.trim();
                                int cDash = cn.indexOf('-');
                                String cPkg = cDash > 0 ? cn.substring(0, cDash) : cn;
                                if (PackageGuards.isPackageNameValid(cPkg)) {
                                    return cPkg;
                                }
                            }
                        }
                    } catch (Exception ignored) {}
                }
            }
        } else if (isInsideDataApp(listedDir)) {
            // Inside ~~...: folders like com.example.app-hash
            int dash = name.indexOf('-');
            String possiblePkg = dash > 0 ? name.substring(0, dash) : name;
            if (PackageGuards.isPackageNameValid(possiblePkg)) {
                return possiblePkg;
            }
        }
        return null;
    }

    private static String resolveListedParentPath(File file) {
        if (file == null) return null;
        if (file instanceof SafFile) {
            return SafFile.displayPathOf(file.getParentFile());
        }
        return file.getParent();
    }

    /**
     * For folders directly inside `Android/data`, `Android/obb`, or `Android/media`,
     * overlays the matching installed app icon as an MT Manager-style bottom-right
     * badge directly onto the folder icon on a background thread and caches the
     * composited drawable in {@link #iconCache}.
     */
    private void bindPackageFolderIcon(File file, ImageView fileIconView) {
        if (file == null || fileIconView == null || isInZip) return;
        final String parentPath = resolveListedParentPath(file);
        final boolean inAndroidContainer =
                io.github.techsubodh.storage.saf.AndroidDataSafManager.isAndroidAppIconContainerDir(parentPath);
        final boolean inDataApp =
                io.github.techsubodh.storage.root.VirtualRootExplorer.isDataAppPath(parentPath);
        if (!inAndroidContainer && !inDataApp) {
            return;
        }
        String pkg = null;
        if (file instanceof io.github.techsubodh.storage.root.VirtualEntryFile vf && vf.getPackageName() != null) {
            pkg = vf.getPackageName();
        } else if (inAndroidContainer) {
            String name = file.getName();
            if (io.github.techsubodh.storage.saf.AndroidDataSafManager.isValidPackageName(name)) {
                pkg = name;
            }
        } else if (inDataApp) {
            pkg = io.github.techsubodh.storage.root.VirtualRootExplorer
                    .resolvePackageNameForPath(null, file.getAbsolutePath());
        }
        final String knownPkg = pkg;
        final String pathKey = file.getAbsolutePath();
        final boolean dark = cachedIconDark;
        final int targetPx = Math.max(72, thumbPx);
        final String cacheKey = knownPkg != null
                ? ("pkg_folder:" + knownPkg + ":" + targetPx + ":" + (dark ? "d" : "l"))
                : ("pkg_folder_path:" + pathKey + ":" + targetPx + ":" + (dark ? "d" : "l"));
        if (knownPkg == null && !inDataApp) return;
        final Drawable cached = iconCache.get(cacheKey);
        if (cached != null) {
            fileIconView.setTag(cacheKey);
            fileIconView.setImageDrawable(cached);
            return;
        }
        final String missKey = "pkg_folder_miss:" + (knownPkg != null ? knownPkg : pathKey);
        if ("".equals(pkgNameCache.get(missKey))) {
            return;
        }
        final Drawable baseFolder = cachedFolderIcon;
        if (baseFolder == null) return;
        final int themeAtStart = iconThemeVersion;
        fileIconView.setTag(cacheKey);
        final java.lang.ref.WeakReference<ImageView> viewRef = new java.lang.ref.WeakReference<>(fileIconView);
        iconLoaderService.execute(() -> {
            ImageView iv = viewRef.get();
            if (cancelled || iv == null || iconThemeVersion != themeAtStart || !cacheKey.equals(iv.getTag())) {
                return;
            }
            try {
                String resolvedPkg = knownPkg;
                if (resolvedPkg == null && inDataApp) {
                    resolvedPkg = io.github.techsubodh.storage.root.VirtualRootExplorer
                            .resolvePackageNameForPath(context, pathKey);
                }
                if (resolvedPkg == null || resolvedPkg.isEmpty()) {
                    pkgNameCache.put(missKey, "");
                    return;
                }
                String resolvedCacheKey = "pkg_folder:" + resolvedPkg + ":" + targetPx + ":" + (dark ? "d" : "l");
                Drawable pkgHit = iconCache.get(resolvedCacheKey);
                if (pkgHit != null) {
                    iconCache.put(cacheKey, pkgHit);
                    final Drawable hitDrawable = pkgHit;
                    AppExecutors.runOnUiIfAlive(context, () -> {
                        ImageView target = viewRef.get();
                        if (!cancelled && target != null
                                && iconThemeVersion == themeAtStart
                                && cacheKey.equals(target.getTag())) {
                            target.setImageDrawable(hitDrawable);
                        }
                    });
                    return;
                }
                Drawable appIcon = io.github.techsubodh.storage.saf.PackageFolderIconCompositor
                        .loadAppIcon(context, resolvedPkg);
                if (appIcon == null) {
                    pkgNameCache.put(missKey, "");
                    return;
                }
                if (cancelled || iconThemeVersion != themeAtStart) return;
                Drawable composite = io.github.techsubodh.storage.saf.PackageFolderIconCompositor
                        .compose(context.getResources(), baseFolder, appIcon, targetPx, dark);
                if (composite == null) return;
                if (iconThemeVersion == themeAtStart) {
                    iconCache.put(resolvedCacheKey, composite);
                    iconCache.put(cacheKey, composite);
                }
                AppExecutors.runOnUiIfAlive(context, () -> {
                    ImageView target = viewRef.get();
                    if (!cancelled && target != null
                            && iconThemeVersion == themeAtStart
                            && cacheKey.equals(target.getTag())) {
                        target.setImageDrawable(composite);
                    }
                });
            } catch (Throwable ignored) {
            }
        });
    }

    public void requestRowBadge(File file, ImageView badgeView, String listedDir) {
        if (file == null || badgeView == null || isInZip) return;
        String name = file.getName();
        if (name == null || name.isEmpty()) return;
        String effectiveDir = (file instanceof SafFile)
                ? SafFile.displayPathOf(file.getParentFile())
                : listedDir;
        // Folders directly inside Android/data, Android/obb, Android/media, and /data/app
        // already display the composited MT Manager-style bottom-right app badge on the main folder icon.
        boolean inDataAppBadgeContainer =
                io.github.techsubodh.storage.root.VirtualRootExplorer.isDataAppPath(effectiveDir);
        if ((io.github.techsubodh.storage.saf.AndroidDataSafManager.isAndroidAppIconContainerDir(effectiveDir)
                || inDataAppBadgeContainer)
                && treatAsFolder(file)) {
            badgeView.setImageDrawable(null);
            badgeView.setVisibility(View.GONE);
            badgeView.setTag(null);
            return;
        }
        // Inside /data/app/.../, base.apk displays the real app icon directly and split APKs
        // keep the clean APK icon without a redundant circular corner badge.
        if (inDataAppBadgeContainer && name.toLowerCase(Locale.ROOT).endsWith(".apk")) {
            badgeView.setImageDrawable(null);
            badgeView.setVisibility(View.GONE);
            badgeView.setTag(null);
            return;
        }
        String tag = file.getAbsolutePath();

        // 1. Split APK bundles (.apks, .xapk, .apkm, .aspk) already render the
        // MT Manager composite brown tile + bottom-right app badge on the main icon.
        String lower = name.toLowerCase(Locale.ROOT);
        boolean splitCandidate = lower.endsWith(".apks") || lower.endsWith(".xapk")
                || lower.endsWith(".apkm") || lower.endsWith(".aspk");
        if (splitCandidate) {
            badgeView.setImageDrawable(null);
            badgeView.setVisibility(View.GONE);
            badgeView.setTag(null);
            return;
        }

        // 2. Fast in-memory check for cached package
        String cachedPkg = pkgNameCache.get(tag);
        if (cachedPkg != null) {
            if (!cachedPkg.isEmpty()) {
                String key = "pkg:" + cachedPkg;
                Drawable cached = badgeCache.get(key);
                if (cached != null) {
                    badgeView.setImageDrawable(cached);
                    badgeView.setVisibility(View.VISIBLE);
                    return;
                }
            } else if (!splitCandidate) {
                return;
            }
        }

        boolean maybeApp = isDataRoot(listedDir) || isDataAppRoot(listedDir) || isInsideDataApp(listedDir);
        if (!maybeApp && !splitCandidate) return;

        badgeView.setTag(tag);
        final java.lang.ref.WeakReference<ImageView> badgeRef = new java.lang.ref.WeakReference<>(badgeView);
        badgeHandler.postDelayed(() -> {
            ImageView bv = badgeRef.get();
            if (cancelled || bv == null || !tag.equals(bv.getTag())) return;
            iconLoaderService.execute(() -> {
                ImageView iv = badgeRef.get();
                if (cancelled || iv == null || !tag.equals(iv.getTag())) return;
                try {
                    String targetPkg = pkgNameCache.get(tag);
                    if (targetPkg == null) {
                        targetPkg = resolvePackageName(file, listedDir);
                        pkgNameCache.put(tag, targetPkg != null ? targetPkg : "");
                    }
                    if (cancelled) return;
                    if (targetPkg == null || targetPkg.isEmpty()) {
                        if (splitCandidate && file.isFile()) {
                            String key = "split:" + tag;
                            Drawable icon = badgeCache.get(key);
                            if (icon == null) {
                                Drawable raw = ApkIconHelper.getApkIcon(context, tag);
                                if (raw != null) {
                                    icon = circleDrawable(context.getResources(), raw);
                                    if (icon != null) badgeCache.put(key, icon);
                                }
                            }
                            if (icon != null && !cancelled) {
                                final Drawable finalIcon = icon;
                                AppExecutors.runOnUiIfAlive(context, () -> {
                                    ImageView target = badgeRef.get();
                                    if (!cancelled && target != null && tag.equals(target.getTag())) {
                                        target.setImageDrawable(finalIcon);
                                        target.setVisibility(View.VISIBLE);
                                    }
                                });
                            }
                        }
                        return;
                    }

                    String key = "pkg:" + targetPkg;
                    Drawable icon = badgeCache.get(key);
                    if (icon == null) {
                        Drawable appIcon = loadInstalledAppIcon(targetPkg);
                        if (appIcon != null) {
                            icon = circleDrawable(context.getResources(), appIcon);
                            if (icon != null) badgeCache.put(key, icon);
                        }
                    }
                    if (icon != null && !cancelled) {
                        final Drawable finalIcon = icon;
                        AppExecutors.runOnUiIfAlive(context, () -> {
                            ImageView target = badgeRef.get();
                            if (!cancelled && target != null && tag.equals(target.getTag())) {
                                target.setImageDrawable(finalIcon);
                                target.setVisibility(View.VISIBLE);
                            }
                        });
                    }
                } catch (Exception ignored) {}
            });
        }, 50);
    }

    private Drawable loadInstalledAppIcon(String pkg) {
        try {
            return context.getPackageManager().getApplicationIcon(pkg);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean isDataRoot(String path) {
        if (path == null || path.isEmpty()) return false;
        String p = path.endsWith("/") && path.length() > 1 ? path.substring(0, path.length() - 1) : path;
        if (p.endsWith("/Android/data") || p.endsWith("/Android/obb") || p.endsWith("/Android/media")) return true;
        if (p.equals("/data/data")) return true;
        String leaf = p.substring(p.lastIndexOf('/') + 1);
        String parent = p.substring(0, p.lastIndexOf('/'));
        if (!leaf.matches("[0-9]+")) return false;
        return parent.equals("/data/user") || parent.equals("/data/user_de");
    }

    private static Drawable circleDrawable(Resources res, Drawable d) {
        Bitmap bm = toBitmap(d);
        if (bm == null) return null;
        int w = bm.getWidth();
        int h = bm.getHeight();
        if (w <= 0 || h <= 0) return null;
        int size = Math.min(w, h);
        Bitmap square;
        try {
            square = Bitmap.createBitmap(bm, (w - size) / 2, (h - size) / 2, size, size);
        } catch (Exception e) {
            return null;
        }
        try {
            Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            c.drawCircle(size / 2f, size / 2f, size / 2f, paint);
            paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_IN));
            c.drawBitmap(square, 0, 0, paint);
            return new BitmapDrawable(res, out);
        } catch (Exception e) {
            return null;
        }
    }

    private static Bitmap toBitmap(Drawable d) {
        if (d == null) return null;
        try {
            if (d instanceof BitmapDrawable) {
                Bitmap b = ((BitmapDrawable) d).getBitmap();
                if (b != null) return b;
            }
            int w = d.getIntrinsicWidth();
            int h = d.getIntrinsicHeight();
            if (w <= 0) w = 192;
            if (h <= 0) h = 192;
            Bitmap bm = Bitmap.createBitmap(Math.min(w, 512), Math.min(h, 512), Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bm);
            d.setBounds(0, 0, c.getWidth(), c.getHeight());
            d.draw(c);
            return bm;
        } catch (Exception e) {
            return null;
        }
    }

    private void setupZipEntryNonFolderIconView(ZipEntryInfo zipEntry, ImageView fileIconView) {
        String path = zipEntry != null ? zipEntry.getFullPath() : null;
        if (path == null) {
            setupNonFolderIconView("", fileIconView);
            return;
        }
        Drawable memo = iconMemo.get(path);
        if (memo != null) {
            fileIconView.setImageDrawable(memo);
            return;
        }
        String ext = FilenameUtils.getExtension(path);
        if (ext != null) ext = "." + ext.toLowerCase(Locale.ROOT);
        else ext = "";

        if (".so".equals(ext)) {
            Drawable soIcon = cachedSoIcon != null ? cachedSoIcon : cachedBinaryIcon;
            iconMemo.put(path, soIcon);
            fileIconView.setImageDrawable(soIcon);
            return;
        }
        if (FileUtils.isElf(path)) {
            iconMemo.put(path, cachedElfIcon);
            fileIconView.setImageDrawable(cachedElfIcon);
            return;
        }
        setupNonFolderIconView(path, fileIconView);
    }

    private String thumbCacheKey(String path) {
        if (path == null) return "";
        long[] meta = metaMemo.get(path);
        long size = meta != null ? meta[1] : -1L;
        long mtime = meta != null ? meta[2] : -1L;
        return path + ":" + mtime + ":" + size + ":" + thumbPx + ":" + (cachedIconDark ? "d" : "l");
    }

    private void setupNonFolderIconView(String path, ImageView fileIconView) {
        if (!isInZip) {
            Drawable cached = iconCache.get(thumbCacheKey(path));
            if (cached != null) {
                fileIconView.setImageDrawable(cloneForView(cached));
                return;
            }
        }
        fileIconView.setImageDrawable(resolveNonFolderIcon(path, fileIconView));
    }

    /**
     * Resolves the icon for a path. The result is memoized per listing: only
     * APKs and images ever produced a cache hit before, so every ordinary file
     * re-ran the extension classification on every bind.
     */
    private Drawable resolveNonFolderIcon(String path, ImageView fileIconView) {
        return resolveNonFolderIcon(path, fileIconView, !isInZip);
    }

    private Drawable resolveNonFolderIcon(String path, ImageView fileIconView, boolean loadContent) {
        Drawable memo = iconMemo.get(path);
        if (memo != null) return memo;
        String ext = FilenameUtils.getExtension(path);
        if (ext != null) ext = "." + ext.toLowerCase(Locale.ROOT);
        else ext = "";

        Drawable resolved;
        if (".jar".equals(ext)) {
            resolved = cachedJarIcon;
        } else if (ApkIconHelper.isApkLikeExt(ext)) {
            if (isSplitApkExt(ext)) {
                resolved = cachedSplitApkIcon != null ? cachedSplitApkIcon : cachedArchiveIcon;
                if (loadContent && !isInZip && path != null) {
                    Drawable compHit = loadSplitApkCompositeIconAsync(path, fileIconView);
                    if (compHit != null) {
                        resolved = compHit;
                    } else {
                        // Do not memoize fallback brown tile while composite badge loads.
                        return resolved;
                    }
                }
            } else {
                resolved = cachedApkIcon;
                // Pack art for the APK type owns the row: no real APK icon load.
                if (loadContent && !packArtKeys.contains(FileIconSpec.APK.iconKey())) {
                    loadApkIconAsync(path, fileIconView);
                }
            }
        } else if (".zip".equals(ext)) {
            resolved = cachedZipIcon;
        } else if (FileUtils.matchExt(ext, FileUtils.IMAGE_EXTS)) {
            resolved = cachedImageIcon;
            if (loadContent && !packArtKeys.contains(FileIconSpec.IMAGE.iconKey())) {
                loadThumbnailAsync(path, fileIconView, false);
            }
        } else if (FileUtils.matchExt(ext, FileUtils.VIDEO_EXTS)) {
            resolved = cachedVideoIcon;
            if (loadContent && !packArtKeys.contains(FileIconSpec.VIDEO.iconKey())) {
                loadThumbnailAsync(path, fileIconView, true);
            }
        } else if (FileUtils.matchExt(ext, FileUtils.AUDIO_EXTS)) {
            resolved = cachedMusicIcon;
        } else if (".riv".equals(ext)) {
            resolved = cachedRiveIcon;
            if (loadContent) loadRiveThumbnailAsync(path, fileIconView);
        } else if (FileUtils.matchExt(ext, FileUtils.ARCHIVE_EXTS)) {
            resolved = cachedArchiveIcon;
        } else if (".pdf".equals(ext)) {
            resolved = cachedPdfIcon;
        } else if (".dex".equals(ext)) {
            resolved = cachedDexIcon;
        } else if (".arsc".equals(ext)) {
            resolved = cachedArscIcon;
        } else if (".properties".equals(ext)) {
            resolved = cachedTextIcon;
        } else {
            FileIconSpec codeSpec = FileIconSpec.codeSpecForExt(ext);
            Drawable codeDrawable = codeSpec != null ? cachedCodeIcons.get(codeSpec) : null;
            if (codeDrawable != null) {
                resolved = codeDrawable;
                if (loadContent && !isInZip && (".xml".equals(ext) || ".axml".equals(ext)) && path != null) {
                    Drawable vecHit = loadVectorXmlThumbnailAsync(path, fileIconView, codeDrawable);
                    if (vecHit != null) {
                        resolved = vecHit;
                    } else {
                        String resolvedPath = resolveAccessiblePath(path);
                        long[] xmlMeta = metaMemo.get(path);
                        long xmlSize = xmlMeta != null ? xmlMeta[1] : -1L;
                        long xmlMtime = xmlMeta != null ? xmlMeta[2] : 0L;
                        String sniffed = xmlMtime > 0L
                                ? io.github.techsubodh.ui.viewer.GraphicXmlThumbRenderer
                                        .peekSniffedRoot(resolvedPath, xmlMtime, xmlSize)
                                : null;
                        if (!"".equals(sniffed)) {
                            // Do not memoize the fallback blue XML icon while the
                            // vector thumbnail is still sniffing/rendering off-thread.
                            return resolved;
                        }
                    }
                }
            } else if (FileIconSpec.isDbSidecarExt(ext)) {
                resolved = cachedFileIcon;
            } else if (FileIconSpec.isDatabaseExt(ext)) {
                resolved = cachedDbIcon;
            } else if (FileIconSpec.isFontExt(ext)) {
                resolved = cachedFontIcon;
            } else if (".so".equals(ext)) {
                resolved = cachedSoIcon != null ? cachedSoIcon : cachedBinaryIcon;
            } else if (FileIconSpec.isBinaryExt(ext)) {
                resolved = cachedBinaryIcon;
            } else if (FileIconSpec.isProtoExt(ext)) {
                resolved = cachedProtoIcon;
            } else if (FileIconSpec.isWordExt(ext)) {
                resolved = cachedDocIcon;
            } else if (FileIconSpec.isSheetExt(ext)) {
                resolved = cachedSheetIcon;
            } else if (FileIconSpec.isSlideExt(ext)) {
                resolved = cachedSlideIcon;
            } else if (FileIconSpec.isScriptExt(ext)) {
                resolved = cachedScriptIcon;
            } else if (FileIconSpec.isBackupExt(ext)) {
                resolved = cachedBackupIcon;
            } else if (FileIconSpec.isCertExt(ext)) {
                resolved = cachedCertIcon;
            } else if (FileUtils.matchExt(ext, FileUtils.TEXT_EXTS)) {
                resolved = cachedTextIcon;
            } else if (".img".equals(ext) || ".iso".equals(ext) || ".vdi".equals(ext) || ".vhd".equals(ext)
                    || ".vhdx".equals(ext) || ".vmdk".equals(ext) || ".qcow2".equals(ext) || ".ext4".equals(ext)
                    || ".wad".equals(ext) || ".payload".equals(ext) || "payload.bin".equalsIgnoreCase(FilenameUtils.getName(path))) {
                resolved = cachedImgIcon;
            } else if (FileUtils.isElf(path)) {
                resolved = cachedElfIcon;
            } else if (!isInZip) {
                resolved = cachedFileIcon;
                loadMagicOrElfIconAsync(path, fileIconView);
            } else {
                resolved = cachedFileIcon;
            }
        }
        iconMemo.put(path, resolved);
        return resolved;
    }

    private void loadMagicOrElfIconAsync(String path, ImageView fileIconView) {
        final String cacheKey = thumbCacheKey(path);
        fileIconView.setTag(cacheKey);
        final int themeAtStart = iconThemeVersion;
        final java.lang.ref.WeakReference<ImageView> viewRef = new java.lang.ref.WeakReference<>(fileIconView);
        iconLoaderService.execute(() -> {
            ImageView iv = viewRef.get();
            if (cancelled || iv == null || iconThemeVersion != themeAtStart || !cacheKey.equals(iv.getTag())) return;
            try {
                Drawable magicIcon = probeMagicBytes(path);
                // Probed result is theme art; a mid-load theme change must not
                // re-poison the invalidated cache or the row.
                if (magicIcon == null || cancelled || iconThemeVersion != themeAtStart) return;
                iconMemo.put(path, magicIcon);
                iconCache.put(cacheKey, magicIcon);
                AppExecutors.runOnUiIfAlive(context, () -> {
                    ImageView target = viewRef.get();
                    if (cancelled || target == null || iconThemeVersion != themeAtStart) return;
                    if (cacheKey.equals(target.getTag())) target.setImageDrawable(cloneForView(magicIcon));
                });
            } catch (Exception ignored) {}
        });
    }

    private Drawable probeMagicBytes(String path) {
        try {
            String resolved = resolveAccessiblePath(path);
            File f = new File(resolved);
            if (!f.canRead()) return null;
            byte[] header = new byte[16];
            try (FileInputStream fis = new FileInputStream(f)) {
                int read = fis.read(header);
                if (read < 4) return null;
            }

            // 1. ELF (Executable and Linkable Format)
            if (header[0] == 0x7F && header[1] == 'E' && header[2] == 'L' && header[3] == 'F') {
                return cachedElfIcon;
            }

            // 2. SQLite 3 Database: "SQLite format 3\000"
            if (header[0] == 'S' && header[1] == 'Q' && header[2] == 'L' && header[3] == 'i') {
                return cachedDbIcon;
            }

            // 3. DEX (Dalvik Executable): "dex\n"
            if (header[0] == 'd' && header[1] == 'e' && header[2] == 'x' && header[3] == 0x0A) {
                return cachedDexIcon;
            }

            // 4. ZIP / APK / JAR: "PK\003\004"
            if (header[0] == 0x50 && header[1] == 0x4B && header[2] == 0x03 && header[3] == 0x04) {
                return cachedArchiveIcon;
            }

            // 5. PDF: "%PDF"
            if (header[0] == '%' && header[1] == 'P' && header[2] == 'D' && header[3] == 'F') {
                return cachedPdfIcon;
            }

            // 6. PNG Image: 0x89 'P' 'N' 'G'
            if ((header[0] & 0xFF) == 0x89 && header[1] == 'P' && header[2] == 'N' && header[3] == 'G') {
                return cachedImageIcon;
            }

            // 7. JPEG Image: 0xFF 0xD8 0xFF
            if ((header[0] & 0xFF) == 0xFF && (header[1] & 0xFF) == 0xD8 && (header[2] & 0xFF) == 0xFF) {
                return cachedImageIcon;
            }

            // 8. GIF Image: "GIF8"
            if (header[0] == 'G' && header[1] == 'I' && header[2] == 'F' && header[3] == '8') {
                return cachedImageIcon;
            }

            // 9. WebP: "RIFF....WEBP"
            if (header[0] == 'R' && header[1] == 'I' && header[2] == 'F' && header[3] == 'F') {
                return cachedImageIcon;
            }

            // 10. Shell script: "#!"
            if (header[0] == '#' && header[1] == '!') {
                return cachedScriptIcon;
            }

            // 11. TTF / OTF Font: 0x00 0x01 0x00 0x00 or "OTTO"
            if ((header[0] == 0x00 && header[1] == 0x01 && header[2] == 0x00 && header[3] == 0x00)
                    || (header[0] == 'O' && header[1] == 'T' && header[2] == 'T' && header[3] == 'O')) {
                return cachedFontIcon;
            }

            // 12. GZIP Archive: 0x1F 0x8B
            if ((header[0] & 0xFF) == 0x1F && (header[1] & 0xFF) == 0x8B) {
                return cachedArchiveIcon;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean isSplitApkExt(String extWithDot) {
        return ".apks".equals(extWithDot) || ".xapk".equals(extWithDot)
                || ".apkm".equals(extWithDot) || ".aspk".equals(extWithDot);
    }

    private Drawable cloneForView(Drawable drawable) {
        if (drawable == null) return null;
        Drawable.ConstantState state = drawable.getConstantState();
        return state != null ? state.newDrawable(context.getResources()) : drawable;
    }

    private void loadApkIconAsync(String path, ImageView fileIconView) {
        final String cacheKey = thumbCacheKey(path);
        fileIconView.setTag(cacheKey);
        final int themeAtStart = iconThemeVersion;
        final java.lang.ref.WeakReference<ImageView> viewRef = new java.lang.ref.WeakReference<>(fileIconView);
        iconLoaderService.execute(() -> {
            ImageView iv = viewRef.get();
            if (cancelled || iv == null || iconThemeVersion != themeAtStart || !cacheKey.equals(iv.getTag())) return;
            try {
                Drawable icon = iconCache.get(cacheKey);
                if (icon == null) {
                    if (path != null
                            && io.github.techsubodh.storage.root.VirtualRootExplorer.isInsideDataApp(path)
                            && path.toLowerCase(Locale.ROOT).endsWith("/base.apk")) {
                        String pkg = io.github.techsubodh.storage.root.VirtualRootExplorer
                                .resolvePackageNameForPath(context, path);
                        if (pkg != null) {
                            icon = io.github.techsubodh.storage.saf.PackageFolderIconCompositor
                                    .loadAppIcon(context, pkg);
                        }
                    }
                    if (icon == null) {
                        icon = ApkIconHelper.getApkIcon(context, path);
                    }
                    if (icon != null && !cancelled && iconThemeVersion == themeAtStart) {
                        iconCache.put(cacheKey, icon);
                    }
                }
                if (icon != null && !cancelled && iconThemeVersion == themeAtStart) {
                    final Drawable finalIcon = icon;
                    AppExecutors.runOnUiIfAlive(context, () -> {
                        ImageView target = viewRef.get();
                        if (cancelled || target == null || iconThemeVersion != themeAtStart) return;
                        if (cacheKey.equals(target.getTag())) {
                            target.setImageDrawable(cloneForView(finalIcon));
                        }
                    });
                }
            } catch (Exception ignored) {}
        });
    }

    /**
     * Loads and caches an MT Manager-style split-APK composite icon: the warm brown
     * Android robot tile ({@code mt_file_apks}) overlaid with the extracted app launcher
     * icon badge anchored at the bottom-right corner.
     *
     * <p>Returns immediately from the in-memory LRU cache if already built; otherwise
     * extracts asynchronously on {@link #iconLoaderService} and checks the ViewHolder tag
     * before applying on the UI thread so recycled rows never flicker or swap.
     */
    private Drawable loadSplitApkCompositeIconAsync(String path, ImageView fileIconView) {
        String resolvedPath = resolveAccessiblePath(path);
        long[] meta = metaMemo.get(path);
        long mtime = meta != null ? meta[2] : -1L;
        long size = meta != null ? meta[1] : -1L;
        final String key = "split_comp:" + resolvedPath + "|" + mtime + "|" + size + "|" + thumbPx;
        Drawable cached = iconCache.get(key);
        if (cached != null) {
            fileIconView.setTag(null);
            return cloneForView(cached);
        }
        fileIconView.setTag(key);
        final int themeAtStart = iconThemeVersion;
        final java.lang.ref.WeakReference<ImageView> viewRef = new java.lang.ref.WeakReference<>(fileIconView);
        iconLoaderService.execute(() -> {
            ImageView iv = viewRef.get();
            if (cancelled || iv == null || iconThemeVersion != themeAtStart || !key.equals(iv.getTag())) return;
            try {
                Drawable rawAppIcon = ApkIconHelper.getApkIcon(context, resolvedPath);
                if (rawAppIcon == null || cancelled || iconThemeVersion != themeAtStart) return;
                Drawable composite = composeSplitApkIcon(rawAppIcon);
                if (composite != null && !cancelled && iconThemeVersion == themeAtStart) {
                    iconCache.put(key, composite);
                    final Drawable finalComposite = composite;
                    AppExecutors.runOnUiIfAlive(context, () -> {
                        ImageView target = viewRef.get();
                        if (cancelled || target == null || iconThemeVersion != themeAtStart) return;
                        if (key.equals(target.getTag())) {
                            target.setImageDrawable(cloneForView(finalComposite));
                        }
                    });
                }
            } catch (Throwable ignored) {
            }
        });
        return null;
    }

    private Drawable composeSplitApkIcon(Drawable appBadge) {
        if (appBadge == null) return null;
        Resources res = context.getResources();
        float density = Math.max(1f, res.getDisplayMetrics().density);
        int canvasSize = Math.min(160, Math.max(96, Math.round(48f * density)));
        Bitmap out = Bitmap.createBitmap(canvasSize, canvasSize, Bitmap.Config.ARGB_8888);
        out.setDensity(res.getDisplayMetrics().densityDpi);
        Canvas canvas = new Canvas(out);

        // 1. Warm brown Android robot base tile occupying upper-left ~90% of canvas.
        int tileSize = Math.round(canvasSize * 0.90f);
        Drawable baseTile = ResourcesCompat.getDrawable(res, R.drawable.mt_file_apks, context.getTheme());
        if (baseTile != null) {
            Drawable tileCopy = baseTile.mutate();
            tileCopy.setBounds(0, 0, tileSize, tileSize);
            tileCopy.draw(canvas);
        }

        // 2. Extracted launcher icon badge (~48% of canvas) anchored at bottom-right corner.
        int badgeSize = Math.round(canvasSize * 0.48f);
        int badgeLeft = canvasSize - badgeSize;
        int badgeTop = canvasSize - badgeSize;
        float badgeRadius = badgeSize * 0.22f;

        Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bgPaint.setColor(ThemeRegistry.isDarkTheme(context) ? 0xFF2B2B2B : Color.WHITE);
        RectF badgeRect = new RectF(badgeLeft, badgeTop, canvasSize, canvasSize);
        float borderInset = Math.max(1f, density * 1.0f);
        RectF borderRect = new RectF(
                badgeLeft - borderInset,
                badgeTop - borderInset,
                canvasSize,
                canvasSize);
        canvas.drawRoundRect(borderRect, badgeRadius + borderInset, badgeRadius + borderInset, bgPaint);

        // Render badge icon clipped cleanly to rounded square.
        Bitmap badgeBmp = Bitmap.createBitmap(badgeSize, badgeSize, Bitmap.Config.ARGB_8888);
        Canvas badgeCanvas = new Canvas(badgeBmp);
        Path clipPath = new Path();
        clipPath.addRoundRect(new RectF(0, 0, badgeSize, badgeSize), badgeRadius, badgeRadius, Path.Direction.CW);
        badgeCanvas.clipPath(clipPath);
        Drawable iconCopy = appBadge.getConstantState() != null
                ? appBadge.getConstantState().newDrawable(res).mutate()
                : appBadge.mutate();
        iconCopy.setBounds(0, 0, badgeSize, badgeSize);
        iconCopy.draw(badgeCanvas);

        Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        canvas.drawBitmap(badgeBmp, badgeLeft, badgeTop, bmpPaint);
        badgeBmp.recycle();

        // Subtle crisp outline so dark icons stay sharp against both Light and Dark themes.
        Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(Math.max(1f, density * 0.75f));
        strokePaint.setColor(ThemeRegistry.isDarkTheme(context) ? 0x44FFFFFF : 0x26000000);
        canvas.drawRoundRect(badgeRect, badgeRadius, badgeRadius, strokePaint);

        return new BitmapDrawable(res, out);
    }

    private void loadThumbnailAsync(String path, ImageView fileIconView, boolean isVideo) {
        final String cacheKey = thumbCacheKey(path);
        final int targetPx = this.thumbPx;
        fileIconView.setTag(cacheKey);
        final int themeAtStart = iconThemeVersion;
        final java.lang.ref.WeakReference<ImageView> viewRef = new java.lang.ref.WeakReference<>(fileIconView);
        iconLoaderService.execute(() -> {
            ImageView iv = viewRef.get();
            if (cancelled || iv == null || iconThemeVersion != themeAtStart || !cacheKey.equals(iv.getTag())) return;
            Bitmap bitmap = isVideo ? loadVideoThumbnail(path, targetPx) : loadImageThumbnail(path, targetPx);
            if (bitmap != null && !bitmap.isRecycled()) {
                ImageView check = viewRef.get();
                if (cancelled || check == null || !cacheKey.equals(check.getTag())) {
                    // Still cache if valid theme so a later rebind hits cache immediately.
                    if (!cancelled && iconThemeVersion == themeAtStart) {
                        iconCache.put(cacheKey, new BitmapDrawable(context.getResources(), bitmap));
                    }
                    return;
                }
                applyLoadedThumbnail(cacheKey, viewRef,
                        new BitmapDrawable(context.getResources(), bitmap), themeAtStart);
            } else if (!isVideo && !cancelled && iconThemeVersion == themeAtStart) {
                // If an image (like a WhatsApp animated sticker .webp) failed decode,
                // check if it is actually a zip/lottie container or special package
                try {
                    String resolved = resolveAccessiblePath(path);
                    File f = new File(resolved);
                    if (StickerUtil.isLottieSticker(f)) {
                        Bitmap stickerBm = StickerUtil.renderThumbnailBitmap(f, targetPx);
                        applyLoadedThumbnail(cacheKey, viewRef, stickerBm != null
                                ? new BitmapDrawable(context.getResources(), stickerBm)
                                : cachedStickerIcon, themeAtStart);
                    } else if (isZipFileFormat(path)) {
                        applyLoadedThumbnail(cacheKey, viewRef, cachedArchiveIcon, themeAtStart);
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    /** Caches and applies a loaded row icon unless the theme moved on mid-load. */
    private void applyLoadedThumbnail(String cacheKey, java.lang.ref.WeakReference<ImageView> viewRef,
                                      Drawable icon, int themeAtStart) {
        if (icon == null || cancelled || iconThemeVersion != themeAtStart) return;
        iconCache.put(cacheKey, icon);
        AppExecutors.runOnUiIfAlive(context, () -> {
            ImageView target = viewRef.get();
            if (cancelled || target == null || iconThemeVersion != themeAtStart) return;
            if (cacheKey.equals(target.getTag())) target.setImageDrawable(cloneForView(icon));
        });
    }

    /**
     * Rive rows keep the branded type icon until a real frame exists. The
     * viewer drops a frame into {@link RiveThumbnailCache} after a successful
     * load; a row without one asks the off-screen renderer for a small frame,
     * which stays queued behind scrolling work and is skipped on failure.
     */
    private void loadRiveThumbnailAsync(String path, ImageView fileIconView) {
        if (isInZip || path == null) return;
        final String cacheKey = thumbCacheKey(path);
        final int targetPx = this.thumbPx;
        fileIconView.setTag(cacheKey);
        final int themeAtStart = iconThemeVersion;
        final java.lang.ref.WeakReference<ImageView> viewRef = new java.lang.ref.WeakReference<>(fileIconView);
        File file = new File(resolveAccessiblePath(path));
        iconLoaderService.execute(() -> {
            ImageView iv = viewRef.get();
            if (cancelled || iv == null || !cacheKey.equals(iv.getTag()) || iconThemeVersion != themeAtStart) return;
            Bitmap cached = RiveThumbnailCache.load(context, file, targetPx);
            if (cached != null) {
                applyLoadedThumbnail(cacheKey, viewRef,
                        new BitmapDrawable(context.getResources(), cached), themeAtStart);
                return;
            }
            if (RiveThumbnailCache.hasFailure(context, file)) return;
            // Thumbnails never prompt or download the Rive runtime: until the
            // viewer has downloaded it (after consent) the branded icon stays.
            if (!RiveRuntimeLibs.isLoaded() && !RiveRuntimeLibs.isInstalled(context)) return;
            AppExecutors.runOnUiIfAlive(context, () -> {
                ImageView target = viewRef.get();
                if (cancelled || target == null || !cacheKey.equals(target.getTag()) || iconThemeVersion != themeAtStart) return;
                RiveThumbnailRenderer.request(context, file, targetPx, bitmap -> {
                    if (bitmap == null) return;
                    if (cancelled || iconThemeVersion != themeAtStart) {
                        bitmap.recycle();
                        return;
                    }
                    RiveThumbnailCache.storeAsync(context, file, bitmap);
                    Drawable drawable = new BitmapDrawable(context.getResources(), bitmap);
                    iconCache.put(cacheKey, drawable);
                    ImageView dest = viewRef.get();
                    if (dest != null && cacheKey.equals(dest.getTag())) {
                        dest.setImageDrawable(cloneForView(drawable));
                    }
                });
            });
        });
    }

    private static boolean isZipFileFormat(String path) {
        if (path == null) return false;
        try {
            String resolved = resolveAccessiblePath(path);
            File f = new File(resolved);
            if (f.canRead()) {
                try (FileInputStream fis = new FileInputStream(f)) {
                    byte[] header = new byte[4];
                    if (fis.read(header) == 4) {
                        return header[0] == 0x50 && header[1] == 0x4B && header[2] == 0x03 && header[3] == 0x04;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void ensureCachedIcons(Context context, int theme) {
        Resources res = context.getResources();
        float density = res.getDisplayMetrics().density;
        int bucket = (int) (density * 4);
        int epoch = ThemeRegistry.currentEpoch();
        boolean dark = ThemeRegistry.isDarkTheme(context);
        boolean use3d = UiPrefs.use3dIcons(context);
        if (cachedIconTheme == theme && cachedIconEpoch == epoch
                && cachedIconDark == dark && cachedIcon3d == use3d
                && cachedIconBucket == bucket) return;
        cachedIconTheme = theme;
        cachedIconEpoch = epoch;
        cachedIconDark = dark;
        cachedIcon3d = use3d;
        cachedIconBucket = bucket;
        // iconCache (magic probe, sticker/zip tiles) and zipThumbCache (image
        // fallback tile) can hold theme art; drop it so a theme switch never
        // serves old epoch/dark artwork. Content thumbnails re-derive on demand.
        iconCache.clear();
        zipThumbCache.clear();
        cachedUpFolderIcon = FileIconSpec.parentDrawable(context);
        cachedFolderIcon = FileIconSpec.FOLDER.drawable(context);
        cachedApkIcon = FileIconSpec.APK.drawable(context);
        cachedSplitApkIcon = FileIconSpec.SPLIT_APK.drawable(context);
        cachedJarIcon = FileIconSpec.JAR.drawable(context);
        cachedImageIcon = FileIconSpec.IMAGE.drawable(context);
        cachedVideoIcon = FileIconSpec.VIDEO.drawable(context);
        cachedRiveIcon = FileIconSpec.RIVE.drawable(context);
        cachedMusicIcon = FileIconSpec.AUDIO.drawable(context);
        cachedMusicPlaceholderIcon = ResourcesCompat.getDrawable(
                context.getResources(), R.drawable.ic_audio_file, context.getTheme());
        cachedArscIcon = FileIconSpec.ARSC.drawable(context);
        cachedDexIcon = FileIconSpec.DEX.drawable(context);
        cachedArchiveIcon = FileIconSpec.ARCHIVE.drawable(context);
        cachedZipIcon = FileIconSpec.ZIP.drawable(context);
        cachedStickerIcon = FileIconSpec.STICKER.drawable(context);
        cachedPdfIcon = FileIconSpec.PDF.drawable(context);
        cachedJavaIcon = FileIconSpec.JAVA.drawable(context);
        cachedTextIcon = FileIconSpec.TEXT.drawable(context);
        cachedCodeIcons.put(FileIconSpec.JAVA, cachedJavaIcon);
        for (FileIconSpec codeSpec : new FileIconSpec[]{
                FileIconSpec.KOTLIN, FileIconSpec.XML, FileIconSpec.HTML,
                FileIconSpec.JSON, FileIconSpec.PYTHON, FileIconSpec.SMALI, FileIconSpec.JS}) {
            cachedCodeIcons.put(codeSpec, codeSpec.drawable(context));
        }
        cachedElfIcon = FileIconSpec.ELF.drawable(context);
        cachedImgIcon = FileIconSpec.DISK.drawable(context);
        cachedDbIcon = FileIconSpec.DATABASE.drawable(context);
        cachedFontIcon = FileIconSpec.FONT.drawable(context);
        cachedSoIcon = FileIconSpec.SO.drawable(context);
        cachedBinaryIcon = FileIconSpec.BINARY.drawable(context);
        cachedProtoIcon = FileIconSpec.PROTO.drawable(context);
        cachedDocIcon = FileIconSpec.DOCUMENT.drawable(context);
        cachedSheetIcon = FileIconSpec.SHEET.drawable(context);
        cachedSlideIcon = FileIconSpec.SLIDE.drawable(context);
        cachedScriptIcon = FileIconSpec.SCRIPT.drawable(context);
        cachedBackupIcon = FileIconSpec.BACKUP.drawable(context);
        cachedCertIcon = FileIconSpec.CERTIFICATE.drawable(context);
        cachedFileIcon = FileIconSpec.forPath("", false, theme).drawable(context);
        // Content-loaded kinds the pack explicitly configures: their pack art
        // wins and resolveNonFolderIcon skips the content load. Pack changes
        // bump the theme epoch, so this stays current.
        Set<String> art = new HashSet<>(3);
        for (FileIconSpec spec : new FileIconSpec[]{FileIconSpec.APK, FileIconSpec.IMAGE, FileIconSpec.VIDEO}) {
            if (FileIconSpec.packIconFile(context, spec.iconKey()) != null) art.add(spec.iconKey());
        }
        packArtKeys = Collections.unmodifiableSet(art);
        // Last, so async tasks only see the new version once the rebuilt icon
        // set is fully in place.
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

    public static Bitmap loadImageThumbnail(String path) {
        return loadImageThumbnail(path, THUMB_RENDER_PX);
    }

    private static Bitmap loadImageThumbnail(String path, int targetPx) {
        int safeTarget = Math.max(32, targetPx);
        if (SafFs.isSafPath(path)) {
            if (SvgRenderer.isSvgName(path)) {
                return SvgRenderer.decodeThumbnail(path, safeTarget, false);
            }
            // Provider documents have no readable path: decode through the
            // ContentResolver stream (bounds pass, then the scaled pass).
            try (InputStream in = FileUtils.getInputStream(new File(path))) {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                BitmapFactory.decodeStream(in, null, options);
                int width = options.outWidth;
                int height = options.outHeight;
                if (width <= 0 || height <= 0) return null;
                int largest = Math.max(width, height);
                int scale = 1;
                while (largest / (scale * 2) >= safeTarget) {
                    scale *= 2;
                }
                try (InputStream in2 = FileUtils.getInputStream(new File(path))) {
                    options.inSampleSize = scale;
                    options.inJustDecodeBounds = false;
                    return scaleToMaxPx(BitmapFactory.decodeStream(in2, null, options), safeTarget);
                }
            } catch (Throwable t) {
                return null;
            }
        }
        String resolvedPath = resolveAccessiblePath(path);
        Bitmap bitmap = decodeBitmapFromFile(resolvedPath, safeTarget);
        if (bitmap == null && !resolvedPath.equals(path)) {
            bitmap = decodeBitmapFromFile(path, safeTarget);
        }
        if (bitmap == null) {
            bitmap = loadImageThumbnailElevated(path, safeTarget);
        }
        return bitmap;
    }

    private static Bitmap loadImageThumbnailElevated(String path, int targetPx) {
        try {
            Context app = App.getInstance();
            if (app == null) return null;
            PrivilegeManager.Backend backend = PrivilegeManager.active(app);
            if (backend == PrivilegeManager.Backend.NONE) return null;
            if (!PrivilegeManager.Files.needsElevated(app, path)) return null;
            if (backend == PrivilegeManager.Backend.ROOT) {
                return decodeBitmapViaRootStream(path, targetPx);
            }
            if (backend == PrivilegeManager.Backend.SHIZUKU) {
                return decodeBitmapViaShizukuStream(path, targetPx);
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    private Drawable loadVectorXmlThumbnailAsync(String path, ImageView fileIconView, Drawable fallbackIcon) {
        if (path == null || SafFs.isSafPath(path)) return null;
        final String resolvedPath = resolveAccessiblePath(path);
        final File file = new File(resolvedPath);
        long[] xmlMeta = metaMemo.get(path);
        final long knownMtime = xmlMeta != null ? xmlMeta[2] : -1L;
        final long knownSize = xmlMeta != null ? xmlMeta[1] : -1L;
        final boolean isDark = cachedIconDark;
        final int targetPx = this.thumbPx;
        final String cacheKey = thumbCacheKey(path);
        if (knownMtime > 0L) {
            Bitmap cached = io.github.techsubodh.ui.viewer.GraphicXmlThumbRenderer
                    .getCachedThumbnail(resolvedPath, knownMtime, knownSize, targetPx, isDark);
            if (cached != null) {
                fileIconView.setTag(null);
                Drawable d = new BitmapDrawable(context.getResources(), cached);
                iconMemo.put(path, d);
                iconCache.put(cacheKey, d);
                return d;
            }
            String sniffed = io.github.techsubodh.ui.viewer.GraphicXmlThumbRenderer
                    .peekSniffedRoot(resolvedPath, knownMtime, knownSize);
            if ("".equals(sniffed)) {
                fileIconView.setTag(null);
                return null;
            }
        }
        final String tag = "vec:" + resolvedPath + ":" + knownMtime + ":" + knownSize + ":" + targetPx + ":" + (isDark ? "d" : "l");
        fileIconView.setTag(tag);
        final int themeAtStart = iconThemeVersion;
        final java.lang.ref.WeakReference<ImageView> viewRef = new java.lang.ref.WeakReference<>(fileIconView);
        vectorThumbService.execute(() -> {
            ImageView iv = viewRef.get();
            if (cancelled || iv == null || iconThemeVersion != themeAtStart || !tag.equals(iv.getTag())) {
                return;
            }
            Bitmap rendered = io.github.techsubodh.ui.viewer.GraphicXmlThumbRenderer
                    .renderThumbnail(context.getApplicationContext(), file, targetPx, isDark);
            if (rendered == null || rendered.isRecycled()) {
                // Non-graphic XML or failed decode: memoize default XML icon so
                // rebinds skip future background sniffing.
                if (!cancelled && iconThemeVersion == themeAtStart && fallbackIcon != null) {
                    iconMemo.put(path, fallbackIcon);
                }
                return;
            }
            if (cancelled || iconThemeVersion != themeAtStart) {
                return;
            }
            Drawable drawable = new BitmapDrawable(context.getResources(), rendered);
            iconMemo.put(path, drawable);
            iconCache.put(cacheKey, drawable);
            AppExecutors.runOnUiIfAlive(context, () -> {
                ImageView target = viewRef.get();
                if (!cancelled && target != null && iconThemeVersion == themeAtStart && tag.equals(target.getTag())) {
                    target.setImageDrawable(cloneForView(drawable));
                }
            });
        });
        return null;
    }

    private static Bitmap decodeBitmapFromFile(String filePath, int targetPx) {
        try {
            int safeTarget = Math.max(32, targetPx);
            File f = new File(filePath);
            if (!f.canRead()) return null;
            if (SvgRenderer.isSvgName(filePath)) {
                float density = android.content.res.Resources.getSystem().getDisplayMetrics().density;
                if (density <= 0f) density = 1f;
                int padPx = io.github.techsubodh.ui.viewer.GraphicXmlThumbRenderer
                        .computePaddingPx(safeTarget, density);
                int innerPx = Math.max(8, safeTarget - padPx * 2);
                Bitmap svg = SvgRenderer.decodeThumbnail(filePath, innerPx, false);
                if (svg == null) return null;
                Bitmap padded = io.github.techsubodh.ui.viewer.GraphicXmlThumbRenderer
                        .centerInPaddedBitmap(svg, safeTarget);
                if (padded != svg) svg.recycle();
                Bitmap contrasted = io.github.techsubodh.ui.viewer.GraphicXmlThumbRenderer
                        .applyContrastHaloIfNeeded(padded, cachedIconDark, density);
                if (contrasted != padded) padded.recycle();
                return contrasted;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(filePath, options);

            int width = options.outWidth;
            int height = options.outHeight;
            if (width <= 0 || height <= 0) return null;

            int scale = 1;
            int largest = Math.max(width, height);
            while (largest / (scale * 2) >= safeTarget) {
                scale *= 2;
            }

            options.inSampleSize = scale;
            options.inJustDecodeBounds = false;
            Bitmap decoded = scaleToMaxPx(BitmapFactory.decodeFile(filePath, options), safeTarget);
            return applyAlphaDepthIfNeeded(filePath, decoded, safeTarget);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Bitmap applyAlphaDepthIfNeeded(String path, Bitmap decoded, int targetPx) {
        if (decoded == null || decoded.isRecycled() || !decoded.hasAlpha()) {
            return decoded;
        }
        String lower = path == null ? "" : path.toLowerCase(java.util.Locale.ROOT);
        if (!lower.endsWith(".png") && !lower.endsWith(".webp") && !lower.endsWith(".gif")) {
            return decoded;
        }
        float density = android.content.res.Resources.getSystem().getDisplayMetrics().density;
        if (density <= 0f) density = 1f;
        return io.github.techsubodh.ui.viewer.GraphicXmlThumbRenderer
                .scalePadAndApplyDepth(decoded, targetPx, cachedIconDark, density);
    }

    private static Bitmap decodeBitmapViaRootStream(String path, int targetPx) {
        try {
            Context app = App.getInstance();
            if (app == null || !PrivilegeManager.Root.isRootMode(app)
                    || !PrivilegeManager.Root.isRootAvailable(app)) return null;
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            PrivilegeManager.Root.streamFromRoot(app, path, baos, 2 * 1024 * 1024); // Up to 2MB for thumbnail
            byte[] data = baos.toByteArray();
            if (data == null || data.length == 0) return null;
            return decodeBitmapFromBytes(path, data, targetPx);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Mirrors {@link #decodeBitmapViaRootStream} for the Shizuku backend, so
     * images under Android/data (or other unreadable paths) still get
     * thumbnails on non-rooted devices.
     */
    private static Bitmap decodeBitmapViaShizukuStream(String path, int targetPx) {
        try {
            if (!PrivilegeManager.Shizuku.ready()) return null;
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            PrivilegeManager.Shizuku.streamFrom(App.getInstance(), path, baos, 2 * 1024 * 1024); // Up to 2MB for thumbnail
            byte[] data = baos.toByteArray();
            if (data == null || data.length == 0) return null;
            return decodeBitmapFromBytes(path, data, targetPx);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Bitmap decodeBitmapFromBytes(String path, byte[] data, int targetPx) {
        int safeTarget = Math.max(32, targetPx);
        if (SvgRenderer.isSvgName(path)) {
            float density = android.content.res.Resources.getSystem().getDisplayMetrics().density;
            if (density <= 0f) density = 1f;
            int padPx = io.github.techsubodh.ui.viewer.GraphicXmlThumbRenderer
                    .computePaddingPx(safeTarget, density);
            int innerPx = Math.max(8, safeTarget - padPx * 2);
            Bitmap svg = SvgRenderer.decodeBytes(data, innerPx, false);
            if (svg == null) return null;
            Bitmap padded = io.github.techsubodh.ui.viewer.GraphicXmlThumbRenderer
                    .centerInPaddedBitmap(svg, safeTarget);
            if (padded != svg) svg.recycle();
            Bitmap contrasted = io.github.techsubodh.ui.viewer.GraphicXmlThumbRenderer
                    .applyContrastHaloIfNeeded(padded, cachedIconDark, density);
            if (contrasted != padded) padded.recycle();
            return contrasted;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, options);

        int width = options.outWidth;
        int height = options.outHeight;
        if (width <= 0 || height <= 0) return null;

        int scale = 1;
        int largest = Math.max(width, height);
        while (largest / (scale * 2) >= safeTarget) {
            scale *= 2;
        }

        options.inSampleSize = scale;
        options.inJustDecodeBounds = false;
        Bitmap decoded = scaleToMaxPx(BitmapFactory.decodeByteArray(data, 0, data.length, options), safeTarget);
        return applyAlphaDepthIfNeeded(path, decoded, safeTarget);
    }

    /** Videos larger than this stay on the default icon; staging a 2GB file for a thumbnail costs more than it returns. */
    private static final long VIDEO_THUMBNAIL_STAGE_LIMIT = 64L * 1024 * 1024;

    /**
     * MP4 metadata usually sits at the file tail, so streaming the head yields no
     * frame. Stage the whole file through the privileged backend instead, capped
     * at {@link #VIDEO_THUMBNAIL_STAGE_LIMIT} so a huge video never gets copied
     * just to draw a 160dp icon.
     */
    private static Bitmap loadVideoThumbnailElevated(String path, int targetPx) {
        File staged = null;
        try {
            Context app = App.getInstance();
            if (app == null || PrivilegeManager.active(app) == PrivilegeManager.Backend.NONE) {
                return null;
            }
            if (!PrivilegeManager.Files.needsElevated(app, path)) {
                return null;
            }
            long size = PrivilegeManager.Files.getSize(app, path);
            if (size <= 0 || size > VIDEO_THUMBNAIL_STAGE_LIMIT) return null;
            staged = PrivilegeManager.Staging.stageForRead(app, path);
            if (staged == null || !staged.isFile()) return null;
            return scaleToMaxPx(
                    ThumbnailUtils.createVideoThumbnail(staged.getAbsolutePath(), MediaStore.Video.Thumbnails.MINI_KIND),
                    targetPx);
        } catch (Throwable t) {
            return null;
        } finally {
            if (staged != null) {
                //noinspection ResultOfMethodCallIgnored
                staged.delete();
            }
        }
    }

    public static Bitmap loadVideoThumbnail(String path) {
        return loadVideoThumbnail(path, THUMB_RENDER_PX);
    }

    private static Bitmap loadVideoThumbnail(String path, int targetPx) {
        int safeTarget = Math.max(32, targetPx);
        String resolvedPath = resolveAccessiblePath(path);
        try {
            Bitmap b = ThumbnailUtils.createVideoThumbnail(resolvedPath, MediaStore.Video.Thumbnails.MINI_KIND);
            if (b != null) return scaleToMaxPx(b, safeTarget);
        } catch (Throwable ignored) {}
        if (!resolvedPath.equals(path)) {
            try {
                Bitmap b = ThumbnailUtils.createVideoThumbnail(path, MediaStore.Video.Thumbnails.MINI_KIND);
                if (b != null) return scaleToMaxPx(b, safeTarget);
            } catch (Throwable ignored) {}
        }
        return loadVideoThumbnailElevated(path, safeTarget);
    }
}
