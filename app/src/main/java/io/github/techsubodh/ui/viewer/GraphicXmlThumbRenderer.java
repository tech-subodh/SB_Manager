package io.github.techsubodh.ui.viewer;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import androidx.collection.LruCache;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Fast, bounded thumbnail sniffing and rendering for loose Android graphic XMLs
 * — BOTH plain-text XML ({@code <vector>}, {@code <animated-vector>},
 * {@code <shape>}, {@code <svg>}) AND compiled Android Binary XML (AXML,
 * magic {@code 0x03 0x00 0x08 0x00}) — with theme-aware contrast outlines for
 * pure white or pure dark monochrome icons.
 */
public final class GraphicXmlThumbRenderer {

    public static final long MAX_XML_BYTES = 2L * 1024L * 1024L;
    private static final int SNIFF_BYTES = 512;
    private static final int TEXT_SNIFF_RETRY_BYTES = 8192;
    private static final int MAX_CACHE_BYTES = (int) Math.min(
            8L * 1024L * 1024L,
            Math.max(2L * 1024L * 1024L, Runtime.getRuntime().maxMemory() / 16L));

    private static final int RES_XML_TYPE = 0x0003;
    private static final int RES_STRING_POOL_TYPE = 0x0001;
    private static final int RES_XML_START_ELEMENT_TYPE = 0x0102;
    private static final int UTF8_FLAG = 1 << 8;

    private static final LruCache<String, Bitmap> THUMB_CACHE = new LruCache<>(MAX_CACHE_BYTES) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value == null ? 0 : Math.max(1, value.getByteCount());
        }
    };

    /** Maps "path:mtime:size" to detected root tag name, or "" when non-graphic. */
    private static final LruCache<String, String> SNIFF_CACHE = new LruCache<>(2000);

    private GraphicXmlThumbRenderer() {
    }

    /** Clears both rendered bitmap and header-sniff caches on memory pressure. */
    public static void trimCache() {
        synchronized (THUMB_CACHE) {
            THUMB_CACHE.evictAll();
        }
        synchronized (SNIFF_CACHE) {
            SNIFF_CACHE.evictAll();
        }
    }

    public static String cacheKey(String path, long lastModified, boolean isDarkTheme) {
        return cacheKey(path, lastModified, -1L, 0, isDarkTheme);
    }

    public static String cacheKey(String path, long lastModified, long fileLen,
                                  int targetPx, boolean isDarkTheme) {
        return path + ":" + lastModified + ":" + fileLen + ":" + targetPx + ":" + (isDarkTheme ? "d" : "l");
    }

    private static String sniffKey(String path, long lastModified, long fileLen) {
        return path + ":" + lastModified + ":" + fileLen;
    }

    @Nullable
    public static Bitmap getCachedThumbnail(String path, long lastModified, boolean isDarkTheme) {
        return getCachedThumbnail(path, lastModified, -1L, 0, isDarkTheme);
    }

    @Nullable
    public static Bitmap getCachedThumbnail(String path, long lastModified, long fileLen,
                                            int targetPx, boolean isDarkTheme) {
        if (path == null) return null;
        String key = cacheKey(path, lastModified, fileLen, targetPx, isDarkTheme);
        synchronized (THUMB_CACHE) {
            Bitmap bm = THUMB_CACHE.get(key);
            return (bm != null && !bm.isRecycled()) ? bm : null;
        }
    }

    /**
     * Returns the cached sniff result without doing disk I/O:
     * {@code null} if unknown, {@code ""} if non-graphic, or the graphic root tag name.
     */
    @Nullable
    public static String peekSniffedRoot(String path, long lastModified) {
        return peekSniffedRoot(path, lastModified, -1L);
    }

    @Nullable
    public static String peekSniffedRoot(String path, long lastModified, long fileLen) {
        if (path == null) return null;
        String key = sniffKey(path, lastModified, fileLen);
        synchronized (SNIFF_CACHE) {
            return SNIFF_CACHE.get(key);
        }
    }

    /**
     * Sniffs whether {@code file} is a plain-text graphic XML or a compiled binary
     * AXML ({@code 0x03 0x00 0x08 0x00}) whose root element is a supported drawable/SVG tag.
     */
    @Nullable
    public static String sniffRootTag(File file) {
        if (file == null || !file.isFile() || !file.canRead()) return null;
        long len = file.length();
        long mtime = file.lastModified();
        String key = sniffKey(file.getAbsolutePath(), mtime, len);
        synchronized (SNIFF_CACHE) {
            String cached = SNIFF_CACHE.get(key);
            if (cached != null) return cached.isEmpty() ? null : cached;
        }
        String detected = "";
        if (len > 0L && len <= MAX_XML_BYTES) {
            detected = readAndMatchRootTag(file, len);
        }
        synchronized (SNIFF_CACHE) {
            SNIFF_CACHE.put(key, detected);
        }
        return detected.isEmpty() ? null : detected;
    }

    public static boolean isGraphicXmlFile(File file) {
        return sniffRootTag(file) != null;
    }

    private static boolean isSupportedGraphicTag(String tag, boolean allowSvg) {
        if (tag == null || tag.isEmpty()) return false;
        switch (tag) {
            case "vector":
            case "animated-vector":
            case "shape":
            case "selector":
            case "animated-selector":
            case "layer-list":
            case "level-list":
            case "adaptive-icon":
            case "ripple":
            case "inset":
            case "clip":
            case "scale":
            case "rotate":
            case "transition":
            case "animation-list":
            case "bitmap":
            case "nine-patch":
                return true;
            case "svg":
                return allowSvg;
            default:
                return false;
        }
    }

    private static String readAndMatchRootTag(File file, long fileLen) {
        byte[] buf = new byte[SNIFF_BYTES];
        int total = readHead(file, buf);
        if (total <= 0) return "";

        // Compiled Android Binary XML (AXML): RES_XML_TYPE (0x0003), headerSize (0x0008).
        if (total >= 8
                && (buf[0] & 0xFF) == 0x03
                && (buf[1] & 0xFF) == 0x00
                && (buf[2] & 0xFF) == 0x08
                && (buf[3] & 0xFF) == 0x00) {
            String fromHead = sniffBinaryAxmlRoot(buf, total);
            if (fromHead != null) return fromHead;
            // String pool exceeded 512 bytes (long pathData strings); read file bytes safely.
            if (fileLen <= MAX_XML_BYTES) {
                byte[] full = ApkDrawableRenderer.readFileBytes(file, (int) MAX_XML_BYTES);
                if (full != null) {
                    String fromFull = sniffBinaryAxmlRoot(full, full.length);
                    return fromFull == null ? "" : fromFull;
                }
            }
            return "";
        }

        String fromHead = sniffTextXmlRoot(buf, total);
        if (fromHead != null) return fromHead;
        // Comment / XML declaration exceeded 512 bytes (common for Apache license headers).
        if (fileLen > SNIFF_BYTES) {
            int retrySize = (int) Math.min(fileLen, TEXT_SNIFF_RETRY_BYTES);
            byte[] wider = new byte[retrySize];
            int widerTotal = readHead(file, wider);
            if (widerTotal > 0) {
                String fromWider = sniffTextXmlRoot(wider, widerTotal);
                return fromWider == null ? "" : fromWider;
            }
        }
        return "";
    }

    private static int readHead(File file, byte[] buf) {
        int total = 0;
        try (InputStream in = new FileInputStream(file)) {
            while (total < buf.length) {
                int r = in.read(buf, total, buf.length - total);
                if (r <= 0) break;
                total += r;
            }
        } catch (Throwable ignored) {
            return 0;
        }
        return total;
    }

    /**
     * Parses only the string pool + first {@code RES_XML_START_ELEMENT_TYPE}
     * chunk of a compiled AXML buffer. Returns {@code null} when {@code len}
     * truncated before the first start element, {@code ""} when non-graphic,
     * or the matched graphic root tag name.
     */
    @Nullable
    private static String sniffBinaryAxmlRoot(byte[] data, int len) {
        try {
            if (len < 16) return null;
            ByteBuffer bb = ByteBuffer.wrap(data, 0, len).order(ByteOrder.LITTLE_ENDIAN);
            int fileType = bb.getShort(0) & 0xFFFF;
            int fileHeaderSize = bb.getShort(2) & 0xFFFF;
            if (fileType != RES_XML_TYPE || fileHeaderSize < 8) return "";

            int pos = fileHeaderSize;
            String[] pool = null;

            while (pos + 8 <= len) {
                int chunkType = bb.getShort(pos) & 0xFFFF;
                int chunkHeaderSize = bb.getShort(pos + 2) & 0xFFFF;
                int chunkSize = bb.getInt(pos + 4);
                if (chunkSize < 8 || chunkHeaderSize < 8) return "";
                if (pos + chunkSize > len) {
                    // Truncated chunk: caller may retry with full file bytes.
                    return null;
                }

                if (chunkType == RES_STRING_POOL_TYPE && pool == null) {
                    pool = readStringPool(data, bb, pos, chunkHeaderSize, chunkSize);
                    if (pool == null) return "";
                } else if (chunkType == RES_XML_START_ELEMENT_TYPE) {
                    if (pool == null || pos + chunkHeaderSize + 8 > pos + chunkSize) return "";
                    int nameIdx = bb.getInt(pos + chunkHeaderSize + 4);
                    if (nameIdx < 0 || nameIdx >= pool.length || pool[nameIdx] == null) return "";
                    String tag = pool[nameIdx].toLowerCase(Locale.ROOT);
                    int colon = tag.indexOf(':');
                    if (colon >= 0) tag = tag.substring(colon + 1);
                    if (isSupportedGraphicTag(tag, false)) {
                        return tag;
                    }
                    return "";
                }
                pos += chunkSize;
            }
            return null;
        } catch (Throwable ignored) {
            return "";
        }
    }

    @Nullable
    private static String[] readStringPool(byte[] data, ByteBuffer bb, int chunkStart,
                                           int headerSize, int chunkSize) {
        if (headerSize < 28 || chunkStart + 28 > data.length) return null;
        int stringCount = bb.getInt(chunkStart + 8);
        int flags = bb.getInt(chunkStart + 16);
        int stringsStart = bb.getInt(chunkStart + 20);
        if (stringCount < 0 || stringCount > 65536) return null;
        boolean utf8 = (flags & UTF8_FLAG) != 0;
        int offsetsBase = chunkStart + headerSize;
        int dataBase = chunkStart + stringsStart;
        int chunkEnd = chunkStart + chunkSize;
        if (offsetsBase + stringCount * 4 > chunkEnd || dataBase < chunkStart || dataBase > chunkEnd) {
            return null;
        }
        String[] out = new String[stringCount];
        for (int i = 0; i < stringCount; i++) {
            int relOffset = bb.getInt(offsetsBase + i * 4);
            if (relOffset < 0) continue;
            int p = dataBase + relOffset;
            if (p < dataBase || p >= chunkEnd) continue;
            if (utf8) {
                // Skip UTF-16 char length varint (1 or 2 bytes).
                int u16Len = data[p++] & 0xFF;
                if ((u16Len & 0x80) != 0) p++;
                if (p >= chunkEnd) continue;
                int byteLen = data[p++] & 0xFF;
                if ((byteLen & 0x80) != 0) {
                    if (p >= chunkEnd) continue;
                    byteLen = ((byteLen & 0x7F) << 8) | (data[p++] & 0xFF);
                }
                if (byteLen < 0 || p + byteLen > chunkEnd) continue;
                out[i] = new String(data, p, byteLen, StandardCharsets.UTF_8);
            } else {
                if (p + 2 > chunkEnd) continue;
                int charLen = bb.getShort(p) & 0xFFFF;
                p += 2;
                if ((charLen & 0x8000) != 0) {
                    if (p + 2 > chunkEnd) continue;
                    charLen = ((charLen & 0x7FFF) << 16) | (bb.getShort(p) & 0xFFFF);
                    p += 2;
                }
                int byteLen = charLen * 2;
                if (byteLen < 0 || p + byteLen > chunkEnd) continue;
                out[i] = new String(data, p, byteLen, StandardCharsets.UTF_16LE);
            }
        }
        return out;
    }

    /**
     * Parses the start of a text XML buffer. Returns {@code null} when a leading
     * declaration/comment/DOCTYPE is truncated at {@code total} (caller may retry
     * with a wider buffer), {@code ""} when non-graphic, or the root tag name.
     */
    @Nullable
    private static String sniffTextXmlRoot(byte[] buf, int total) {
        String head;
        if (total >= 2 && (buf[0] & 0xFF) == 0xFF && (buf[1] & 0xFF) == 0xFE) {
            head = new String(buf, 2, (total - 2) & ~1, StandardCharsets.UTF_16LE);
        } else if (total >= 2 && (buf[0] & 0xFF) == 0xFE && (buf[1] & 0xFF) == 0xFF) {
            head = new String(buf, 2, (total - 2) & ~1, StandardCharsets.UTF_16BE);
        } else if (total >= 3 && (buf[0] & 0xFF) == 0xEF
                && (buf[1] & 0xFF) == 0xBB && (buf[2] & 0xFF) == 0xBF) {
            head = new String(buf, 3, total - 3, StandardCharsets.UTF_8);
        } else {
            head = new String(buf, 0, total, StandardCharsets.UTF_8);
        }
        int i = 0;
        int n = head.length();
        if (n > 0 && head.charAt(0) == '\uFEFF') i++;
        while (i < n) {
            while (i < n && Character.isWhitespace(head.charAt(i))) i++;
            if (i >= n) return null;
            if (head.charAt(i) != '<') return "";
            if (head.startsWith("<?", i)) {
                int end = head.indexOf("?>", i + 2);
                if (end < 0) return null;
                i = end + 2;
                continue;
            }
            if (head.startsWith("<!--", i)) {
                int end = head.indexOf("-->", i + 4);
                if (end < 0) return null;
                i = end + 3;
                continue;
            }
            if (head.startsWith("<!", i)) {
                int end = head.indexOf('>', i + 2);
                if (end < 0) return null;
                i = end + 1;
                continue;
            }
            break;
        }
        if (i >= n) return null;
        if (head.charAt(i) != '<') return "";
        int start = i + 1;
        int end = start;
        while (end < n) {
            char c = head.charAt(end);
            if (Character.isWhitespace(c) || c == '>' || c == '/') break;
            end++;
        }
        if (end >= n && start < n) return null;
        if (end <= start) return "";
        String tag = head.substring(start, end).toLowerCase(Locale.ROOT);
        int colon = tag.indexOf(':');
        if (colon >= 0) tag = tag.substring(colon + 1);
        return isSupportedGraphicTag(tag, true) ? tag : "";
    }

    /** Computes 3dp inner shadow padding (clamped for small bitmaps). */
    public static int computePaddingPx(int targetPx, float density) {
        float safeDensity = density > 0f ? density : 1f;
        return Math.min(Math.max(0, targetPx / 5), Math.max(4, Math.round(3.0f * safeDensity)));
    }

    /** Centers a rendered bitmap inside a {@code targetPx x targetPx} ARGB_8888 bitmap. */
    public static Bitmap centerInPaddedBitmap(Bitmap raw, int targetPx) {
        if (raw == null || raw.isRecycled() || targetPx <= 0) return raw;
        int w = raw.getWidth();
        int h = raw.getHeight();
        if (w == targetPx && h == targetPx) return raw;
        try {
            Bitmap out = Bitmap.createBitmap(targetPx, targetPx, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(out);
            float left = (targetPx - w) * 0.5f;
            float top = (targetPx - h) * 0.5f;
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            canvas.drawBitmap(raw, left, top, paint);
            return out;
        } catch (Throwable ignored) {
            return raw;
        }
    }

    /**
     * Renders a graphic XML (plain-text or compiled binary AXML) or embedded SVG
     * to a compact cached thumbnail bitmap in its exact original colors, baking a
     * subtle BlurMaskFilter.OUTER edge-fade depth shadow when a neutral monochrome
     * icon blends into the active theme surface.
     */
    @Nullable
    public static Bitmap renderThumbnail(Context context, File file, int targetPx, boolean isDarkTheme) {
        if (context == null || file == null || targetPx <= 0) return null;
        String path = file.getAbsolutePath();
        long mtime = file.lastModified();
        long len = file.length();
        Bitmap cached = getCachedThumbnail(path, mtime, len, targetPx, isDarkTheme);
        if (cached != null) return cached;

        String root = sniffRootTag(file);
        if (root == null) return null;

        float density = context.getResources().getDisplayMetrics().density;
        if (density <= 0f) density = 1f;
        int padPx = computePaddingPx(targetPx, density);
        int innerPx = Math.max(8, targetPx - padPx * 2);

        Bitmap raw = null;
        try {
            if ("svg".equals(root)) {
                try (InputStream in = new FileInputStream(file)) {
                    raw = SvgRenderer.decodeStream(in, innerPx, innerPx, false);
                }
            } else {
                int fallbackColor = isDarkTheme ? 0xFFFFFFFF : 0xFF000000;
                ApkDrawableRenderer.Result res = ApkDrawableRenderer.renderFile(
                        context, file, innerPx, fallbackColor);
                if (res != null && res.ok()) {
                    raw = ApkDrawableRenderer.rasterize(res, null, 0, innerPx);
                }
            }
        } catch (Throwable ignored) {
            return null;
        }
        if (raw == null || raw.isRecycled()) return null;

        Bitmap padded = centerInPaddedBitmap(raw, targetPx);
        if (padded != raw) {
            raw.recycle();
        }
        Bitmap finalBm = applyContrastHaloIfNeeded(padded, isDarkTheme, density);
        if (finalBm != padded) {
            padded.recycle();
        }
        String key = cacheKey(path, mtime, len, targetPx, isDarkTheme);
        synchronized (THUMB_CACHE) {
            THUMB_CACHE.put(key, finalBm);
        }
        return finalBm;
    }

    /**
     * Convenience overload using system display density.
     */
    public static Bitmap applyContrastHaloIfNeeded(Bitmap src, boolean isDarkTheme) {
        float density = Resources.getSystem().getDisplayMetrics().density;
        return applyContrastHaloIfNeeded(src, isDarkTheme, density > 0f ? density : 1f);
    }

    /**
     * Scales a transparent bitmap down proportionally inside a padded square
     * thumbnail and applies {@link #applyContrastHaloIfNeeded} when low-contrast.
     */
    public static Bitmap scalePadAndApplyDepth(Bitmap raw, int targetPx, boolean isDarkTheme, float density) {
        if (raw == null || raw.isRecycled() || targetPx <= 0) return raw;
        float safeDensity = density > 0f ? density : 1f;
        int padPx = computePaddingPx(targetPx, safeDensity);
        int innerPx = Math.max(8, targetPx - padPx * 2);
        int rw = raw.getWidth();
        int rh = raw.getHeight();
        if (rw <= 0 || rh <= 0) return raw;

        float scale = Math.min(innerPx / (float) rw, innerPx / (float) rh);
        int dw = Math.max(1, Math.round(rw * scale));
        int dh = Math.max(1, Math.round(rh * scale));
        Bitmap scaled = raw;
        try {
            if (rw != dw || rh != dh) {
                scaled = Bitmap.createScaledBitmap(raw, dw, dh, true);
            }
            Bitmap padded = centerInPaddedBitmap(scaled, targetPx);
            if (padded != scaled && scaled != raw) {
                scaled.recycle();
            }
            Bitmap contrasted = applyContrastHaloIfNeeded(padded, isDarkTheme, safeDensity);
            if (contrasted != padded) {
                padded.recycle();
            }
            if (contrasted != raw && !raw.isRecycled()) {
                raw.recycle();
            }
            return contrasted;
        } catch (Throwable ignored) {
            if (scaled != raw && !scaled.isRecycled()) scaled.recycle();
            return raw;
        }
    }

    /**
     * Samples non-transparent pixels off the UI thread checking luminance,
     * saturation spread, and near-white fraction so colorful/pastel icons stay
     * untouched, then bakes a subtle {@link BlurMaskFilter.Blur#OUTER} edge-fade
     * depth shadow strictly outside opaque borders (leaving inner cutout centers
     * 100% transparent to the theme background).
     */
    public static Bitmap applyContrastHaloIfNeeded(Bitmap src, boolean isDarkTheme, float density) {
        if (src == null || src.isRecycled()) return src;
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= 0 || h <= 0) return src;
        float safeDensity = density > 0f ? density : 1f;

        int step = Math.max(1, Math.min(w, h) / 28);
        double lumSum = 0.0;
        double spreadSum = 0.0;
        int nearWhiteCount = 0;
        int count = 0;
        int[] row = new int[w];
        for (int y = 0; y < h; y += step) {
            src.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x += step) {
                int px = row[x];
                if (Color.alpha(px) <= 40) continue;
                int r = Color.red(px);
                int g = Color.green(px);
                int b = Color.blue(px);
                double lum = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0;
                int max = Math.max(r, Math.max(g, b));
                int min = Math.min(r, Math.min(g, b));
                int spread = max - min;
                lumSum += lum;
                spreadSum += spread;
                if (lum > 0.85 && spread < 40) {
                    nearWhiteCount++;
                }
                count++;
            }
        }
        if (count == 0) return src;
        double avgLum = lumSum / count;
        double avgSpread = spreadSum / count;
        double nearWhiteFrac = (double) nearWhiteCount / count;

        boolean needsDarkShadow = !isDarkTheme
                && ((avgLum > 0.85 && avgSpread < 40.0) || nearWhiteFrac > 0.75);
        boolean needsLightShadow = isDarkTheme && avgLum < 0.15 && avgSpread < 40.0;
        if (!needsDarkShadow && !needsLightShadow) {
            return src;
        }

        Bitmap alpha = null;
        try {
            alpha = src.extractAlpha();
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(out);

            Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            shadowPaint.setColor(needsDarkShadow ? 0x70000000 : 0x68FFFFFF);
            shadowPaint.setMaskFilter(new BlurMaskFilter(
                    Math.max(1.0f, 1.25f * safeDensity), BlurMaskFilter.Blur.OUTER));

            float offsetY = needsDarkShadow ? (0.4f * safeDensity) : 0f;
            canvas.drawBitmap(alpha, 0f, offsetY, shadowPaint);

            Paint origPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            canvas.drawBitmap(src, 0f, 0f, origPaint);
            return out;
        } catch (Throwable ignored) {
            return src;
        } finally {
            if (alpha != null && !alpha.isRecycled()) {
                alpha.recycle();
            }
        }
    }
}
