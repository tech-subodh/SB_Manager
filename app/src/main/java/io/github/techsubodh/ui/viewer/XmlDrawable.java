package io.github.techsubodh.ui.viewer;

import android.R;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A {@link Drawable} inflated from plain (or AXML-decoded) XML, without the
 * framework inflater.
 *
 * <p>{@code Drawable.createFromXml()} cannot be used here: both
 * {@code Resources.obtainAttributes} and {@code Theme.obtainStyledAttributes}
 * cast the AttributeSet to {@code XmlBlock.Parser}, so any text-XML parser
 * fails with a ClassCastException. Rendering to a Canvas directly is the only
 * portable route, and it also gives us control over states, levels and alpha
 * for the preview.</p>
 *
 * <p>Supported roots: shape, selector, layer-list, level-list, inset, clip,
 * scale, rotate, ripple, transition, animation-list, bitmap, nine-patch, color,
 * vector (including groups, paths, clip-paths and gradients) and adaptive-icon.
 * When the APK's own {@code Resources} are available, nested
 * {@code @drawable/...} references are inflated by the framework instead, so
 * those keep 100% fidelity.</p>
 */
public final class XmlDrawable extends Drawable {

    private static final Map<String, Integer> STATE_ATTRS = new HashMap<>();

    static {
        STATE_ATTRS.put("state_pressed", R.attr.state_pressed);
        STATE_ATTRS.put("state_focused", R.attr.state_focused);
        STATE_ATTRS.put("state_selected", R.attr.state_selected);
        STATE_ATTRS.put("state_checkable", R.attr.state_checkable);
        STATE_ATTRS.put("state_checked", R.attr.state_checked);
        STATE_ATTRS.put("state_enabled", R.attr.state_enabled);
        STATE_ATTRS.put("state_activated", R.attr.state_activated);
        STATE_ATTRS.put("state_window_focused", R.attr.state_window_focused);
        STATE_ATTRS.put("state_hovered", R.attr.state_hovered);
        STATE_ATTRS.put("state_first", R.attr.state_first);
        STATE_ATTRS.put("state_middle", R.attr.state_middle);
        STATE_ATTRS.put("state_last", R.attr.state_last);
        STATE_ATTRS.put("state_single", R.attr.state_single);
        STATE_ATTRS.put("state_accelerated", R.attr.state_accelerated);
        STATE_ATTRS.put("state_drag_can_accept", R.attr.state_drag_can_accept);
        STATE_ATTRS.put("state_drag_hovered", R.attr.state_drag_hovered);
    }

    private final XmlNode root;
    private final DrawableResolver res;
    private final int depth;
    private final int fallbackVectorColor;
    private boolean usedFallbackColor;
    private int alpha = 255;
    private ColorFilter colorFilter;
    private int intrinsicWidth = -1;
    private int intrinsicHeight = -1;

    XmlDrawable(XmlNode root, DrawableResolver res, int depth) {
        this.root = root;
        this.res = res;
        this.depth = depth;
        this.fallbackVectorColor = res != null ? res.getFallbackVectorColor() : defaultFallbackVectorColor;
        measure();
    }

    /** Returns {@code true} if an unresolved color reference fell back during drawing. */
    public boolean usedFallbackColor() {
        return usedFallbackColor;
    }

    private void measure() {
        if (root == null) return;
        if ("vector".equals(root.tag)) {
            float dw = res.dimensionPx(root.attr("width"), -1f);
            float dh = res.dimensionPx(root.attr("height"), -1f);
            float vw = res.number(root.attr("viewportWidth"), -1f);
            float vh = res.number(root.attr("viewportHeight"), -1f);
            if ((!Float.isFinite(dw) || dw <= 0f) && Float.isFinite(vw) && vw > 0f) {
                dw = vw;
            }
            if ((!Float.isFinite(dh) || dh <= 0f) && Float.isFinite(vh) && vh > 0f) {
                dh = vh;
            }
            intrinsicWidth = Float.isFinite(dw) && dw > 0f ? Math.max(1, Math.round(dw)) : -1;
            intrinsicHeight = Float.isFinite(dh) && dh > 0f ? Math.max(1, Math.round(dh)) : -1;
        } else if ("shape".equals(root.tag)) {
            XmlNode size = root.first("size");
            if (size != null) {
                float dw = res.dimensionPx(size.attr("width"), -1f);
                float dh = res.dimensionPx(size.attr("height"), -1f);
                intrinsicWidth = Float.isFinite(dw) && dw > 0f ? Math.max(1, Math.round(dw)) : -1;
                intrinsicHeight = Float.isFinite(dh) && dh > 0f ? Math.max(1, Math.round(dh)) : -1;
            }
        }
    }

    @Override
    public void draw(Canvas canvas) {
        if (root == null) return;
        renderNode(canvas, getBounds(), root, 0);
    }

    @Override
    public void setAlpha(int a) {
        alpha = a;
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter cf) {
        colorFilter = cf;
        invalidateSelf();
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    @Override
    public int getIntrinsicWidth() {
        return intrinsicWidth;
    }

    @Override
    public int getIntrinsicHeight() {
        return intrinsicHeight;
    }

    @Override
    protected boolean onStateChange(int[] state) {
        invalidateSelf();
        return true;
    }

    @Override
    protected boolean onLevelChange(int level) {
        invalidateSelf();
        return true;
    }

    // ------------------------------------------------------------------ switch

    private void renderNode(Canvas canvas, Rect bounds, XmlNode node, int d) {
        if (node == null || bounds == null || bounds.width() <= 0 || bounds.height() <= 0
                || d > 12) return;
        switch (node.tag) {
            case "shape":
                drawShape(canvas, bounds, node);
                break;
            case "selector":
            case "animated-selector":
                drawSelector(canvas, bounds, node, d);
                break;
            case "layer-list":
                drawLayerList(canvas, bounds, node, d);
                break;
            case "level-list":
                drawLevelList(canvas, bounds, node, d);
                break;
            case "inset":
                drawInset(canvas, bounds, node, d);
                break;
            case "clip":
                drawClip(canvas, bounds, node, d);
                break;
            case "scale":
                drawScale(canvas, bounds, node, d);
                break;
            case "rotate":
                drawRotate(canvas, bounds, node, d);
                break;
            case "ripple":
                drawRipple(canvas, bounds, node, d);
                break;
            case "transition":
            case "animation-list": {
                List<XmlNode> items = node.all("item");
                if (!items.isEmpty()) {
                    int index = getLevel() >= 5000 && items.size() > 1 ? 1 : 0;
                    drawItem(canvas, bounds, items.get(index), d + 1);
                }
                break;
            }
            case "adaptive-icon":
                drawAdaptiveIcon(canvas, bounds, node, d);
                break;
            case "bitmap":
            case "nine-patch":
                drawRef(canvas, bounds, node.attr("src"), d);
                break;
            case "color":
                fillColor(canvas, bounds, res.color(node.attr("color"), Color.TRANSPARENT));
                break;
            case "vector":
                drawVector(canvas, bounds, node, d);
                break;
            case "item":
                drawItem(canvas, bounds, node, d);
                break;
            default:
                if (!drawRef(canvas, bounds, node.attr("drawable"), d)) {
                    for (XmlNode child : node.children) {
                        renderNode(canvas, bounds, child, d + 1);
                    }
                }
                break;
        }
    }

    private boolean drawRef(Canvas canvas, Rect bounds, String ref, int d) {
        if (ref == null || ref.trim().isEmpty()) return false;
        Drawable child = res.drawable(ref, depth + d);
        if (child == null) return false;
        drawChild(canvas, bounds, child);
        return true;
    }

    private void drawChild(Canvas canvas, Rect bounds, Drawable child) {
        child.setBounds(bounds.left, bounds.top, bounds.right, bounds.bottom);
        child.setState(getState());
        child.setLevel(getLevel());
        child.setAlpha(alpha);
        if (colorFilter != null) child.setColorFilter(colorFilter);
        child.draw(canvas);
    }

    private void fillColor(Canvas canvas, Rect bounds, int color) {
        if (Color.alpha(color) == 0) return;
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setAlpha((int) (Color.alpha(color) * (alpha / 255f)));
        if (colorFilter != null) p.setColorFilter(colorFilter);
        canvas.drawRect(bounds, p);
    }

    // ------------------------------------------------------------------- shape

    private void drawShape(Canvas canvas, Rect bounds, XmlNode node) {
        GradientDrawable gd = new GradientDrawable();
        String shape = res.text(node.attr("shape", "rectangle"));
        int shapeType = GradientDrawable.RECTANGLE;
        if ("oval".equals(shape) || "1".equals(shape)) shapeType = GradientDrawable.OVAL;
        else if ("line".equals(shape) || "2".equals(shape)) shapeType = GradientDrawable.LINE;
        else if ("ring".equals(shape) || "3".equals(shape)) shapeType = GradientDrawable.RING;
        gd.setShape(shapeType);

        XmlNode gradient = node.first("gradient");
        if (gradient != null) {
            int start = res.color(gradient.attr("startColor"), Color.TRANSPARENT);
            int end = res.color(gradient.attr("endColor"), Color.TRANSPARENT);
            String centerRaw = gradient.attr("centerColor");
            int[] colors;
            if (centerRaw != null) {
                colors = new int[]{start, res.color(centerRaw, start), end};
            } else {
                colors = new int[]{start, end};
            }
            try {
                gd.setColors(colors);
            } catch (Throwable ignored) {
            }
            float angle = res.number(gradient.attr("angle"), 0f);
            try {
                gd.setOrientation(angleToOrientation(Float.isFinite(angle) ? angle : 0f));
            } catch (Throwable ignored) {
            }
            String type = res.text(gradient.attr("type", "linear"));
            if ("radial".equals(type) || "1".equals(type)) {
                gd.setGradientType(GradientDrawable.RADIAL_GRADIENT);
                float rad = res.dimensionPx(gradient.attr("gradientRadius"), 100f);
                gd.setGradientRadius(Math.max(0.01f, Float.isFinite(rad) ? rad : 100f));
                gd.setGradientCenter(res.fraction(gradient.attr("centerX"), 0.5f),
                        res.fraction(gradient.attr("centerY"), 0.5f));
            } else if ("sweep".equals(type) || "2".equals(type)) {
                gd.setGradientType(GradientDrawable.SWEEP_GRADIENT);
                gd.setGradientCenter(res.fraction(gradient.attr("centerX"), 0.5f),
                        res.fraction(gradient.attr("centerY"), 0.5f));
            } else {
                gd.setGradientType(GradientDrawable.LINEAR_GRADIENT);
            }
            gd.setUseLevel(res.bool(gradient.attr("useLevel"), false));
        } else {
            XmlNode solid = node.first("solid");
            int c = solid == null ? Color.TRANSPARENT
                    : res.color(solid.attr("color"), Color.TRANSPARENT);
            gd.setColor(c);
        }

        XmlNode corners = node.first("corners");
        if (corners != null) {
            float radius = Math.max(0f, res.dimensionPx(corners.attr("radius"), 0f));
            float tl = Math.max(0f, res.dimensionPx(corners.attr("topLeftRadius"), radius));
            float tr = Math.max(0f, res.dimensionPx(corners.attr("topRightRadius"), radius));
            float bl = Math.max(0f, res.dimensionPx(corners.attr("bottomLeftRadius"), radius));
            float br = Math.max(0f, res.dimensionPx(corners.attr("bottomRightRadius"), radius));
            if (tl == tr && tr == br && br == bl) {
                if (tl > 0f) gd.setCornerRadius(tl);
            } else {
                gd.setCornerRadii(new float[]{tl, tl, tr, tr, br, br, bl, bl});
            }
        }
        XmlNode stroke = node.first("stroke");
        if (stroke != null) {
            int width = (int) res.dimensionPx(stroke.attr("width"), 0f);
            int color = res.color(stroke.attr("color"), Color.TRANSPARENT);
            float dash = res.dimensionPx(stroke.attr("dashWidth"), 0f);
            float gap = res.dimensionPx(stroke.attr("dashGap"), 0f);
            if (width > 0) {
                if (dash > 0) gd.setStroke(width, color, dash, gap);
                else gd.setStroke(width, color);
            }
        }
        XmlNode size = node.first("size");
        if (size != null) {
            gd.setSize((int) res.dimensionPx(size.attr("width"), -1),
                    (int) res.dimensionPx(size.attr("height"), -1));
        }
        gd.setBounds(bounds);
        gd.setAlpha(alpha);
        if (colorFilter != null) gd.setColorFilter(colorFilter);
        gd.draw(canvas);
    }

    private static GradientDrawable.Orientation angleToOrientation(float angle) {
        float a = ((angle % 360) + 360) % 360;
        if (a >= 337.5f || a < 22.5f) return GradientDrawable.Orientation.LEFT_RIGHT;
        if (a < 67.5f) return GradientDrawable.Orientation.BL_TR;
        if (a < 112.5f) return GradientDrawable.Orientation.BOTTOM_TOP;
        if (a < 157.5f) return GradientDrawable.Orientation.BR_TL;
        if (a < 202.5f) return GradientDrawable.Orientation.RIGHT_LEFT;
        if (a < 247.5f) return GradientDrawable.Orientation.TR_BL;
        if (a < 292.5f) return GradientDrawable.Orientation.TOP_BOTTOM;
        return GradientDrawable.Orientation.TL_BR;
    }

    // ---------------------------------------------------------------- selector

    private void drawSelector(Canvas canvas, Rect bounds, XmlNode node, int d) {
        List<XmlNode> items = node.all("item");
        if (items.isEmpty()) return;
        XmlNode selected = null;
        XmlNode fallback = null;
        int[] state = getState();
        for (XmlNode item : items) {
            boolean hasStateSpec = false;
            for (String key : item.attrs.keySet()) {
                if (STATE_ATTRS.containsKey(key)) {
                    hasStateSpec = true;
                    break;
                }
            }
            if (!hasStateSpec) {
                fallback = item;
                continue;
            }
            if (selected == null && matchesState(item, state)) selected = item;
        }
        if (selected == null) selected = fallback;
        if (selected != null) drawItem(canvas, bounds, selected, d + 1);
    }

    private void drawLevelList(Canvas canvas, Rect bounds, XmlNode node, int d) {
        int level = getLevel();
        XmlNode chosen = null;
        int bestMin = Integer.MIN_VALUE;
        for (XmlNode item : node.all("item")) {
            int min = res.integer(item.attr("minLevel"), 0);
            int max = res.integer(item.attr("maxLevel"), Integer.MAX_VALUE);
            if (level >= min && level <= max && min >= bestMin) {
                bestMin = min;
                chosen = item;
            }
        }
        if (chosen != null) drawItem(canvas, bounds, chosen, d + 1);
    }

    private boolean matchesState(XmlNode item, int[] state) {
        for (Map.Entry<String, String> e : item.attrs.entrySet()) {
            Integer attr = STATE_ATTRS.get(e.getKey());
            if (attr == null) continue;
            boolean want = res.bool(e.getValue(), false);
            if (want != contains(state, attr)) return false;
        }
        return true;
    }

    private static boolean contains(int[] state, int attr) {
        if (state == null) return false;
        for (int i : state) {
            if (i == attr) return true;
        }
        return false;
    }

    private void drawItem(Canvas canvas, Rect bounds, XmlNode item, int d) {
        String ref = item.attr("drawable");
        if (ref != null && drawRef(canvas, bounds, ref, d)) return;
        for (XmlNode child : item.children) {
            renderNode(canvas, bounds, child, d + 1);
        }
    }

    private Rect inset(Rect bounds, XmlNode node, String left, String top,
                       String right, String bottom) {
        int l = (int) res.dimensionPx(node.attr(left), 0f);
        int t = (int) res.dimensionPx(node.attr(top), 0f);
        int r = (int) res.dimensionPx(node.attr(right), 0f);
        int b = (int) res.dimensionPx(node.attr(bottom), 0f);
        Rect out = new Rect(bounds.left + l, bounds.top + t,
                bounds.right - r, bounds.bottom - b);
        return out;
    }

    // ------------------------------------------------------- wrappers / layers

    private void drawLayerList(Canvas canvas, Rect bounds, XmlNode node, int d) {
        for (XmlNode item : node.all("item")) {
            Rect r = inset(bounds, item, "left", "top", "right", "bottom");
            drawItem(canvas, r, item, d + 1);
        }
    }

    private void drawInset(Canvas canvas, Rect bounds, XmlNode node, int d) {
        float all = res.dimensionPx(node.attr("inset"), -1f);
        Rect r;
        if (all >= 0) {
            int v = (int) all;
            r = new Rect(bounds.left + v, bounds.top + v, bounds.right - v, bounds.bottom - v);
        } else {
            r = inset(bounds, node, "insetLeft", "insetTop", "insetRight", "insetBottom");
        }
        if (!drawRef(canvas, r, node.attr("drawable"), d)) {
            for (XmlNode child : node.children) renderNode(canvas, r, child, d + 1);
        }
    }

    private void drawClip(Canvas canvas, Rect bounds, XmlNode node, int d) {
        float fraction = Math.max(0f, Math.min(1f, getLevel() / 10000f));
        String orient = res.text(node.attr("clipOrientation", "horizontal"));
        boolean horizontal = !"vertical".equals(orient) && !"2".equals(orient);
        int save = canvas.save();
        Rect clip = new Rect(bounds);
        if (horizontal) clip.right = bounds.left + (int) (bounds.width() * fraction);
        else clip.top = bounds.bottom - (int) (bounds.height() * fraction);
        canvas.clipRect(clip);
        renderContent(canvas, bounds, node, d);
        canvas.restoreToCount(save);
    }

    private void drawScale(Canvas canvas, Rect bounds, XmlNode node, int d) {
        float fraction = Math.max(0f, Math.min(1f, getLevel() / 10000f));
        float scaleX = res.fraction(node.attr("scaleWidth"), 1f);
        float scaleY = res.fraction(node.attr("scaleHeight"), 1f);
        float sx = 1f - scaleX * (1f - fraction);
        float sy = 1f - scaleY * (1f - fraction);
        int save = canvas.save();
        canvas.scale(sx, sy, bounds.centerX(), bounds.centerY());
        renderContent(canvas, bounds, node, d);
        canvas.restoreToCount(save);
    }

    private void drawRotate(Canvas canvas, Rect bounds, XmlNode node, int d) {
        float from = res.number(node.attr("fromDegrees"), 0f);
        float to = res.number(node.attr("toDegrees"), 360f);
        float level = Math.max(0f, Math.min(1f, getLevel() / 10000f));
        float angle = from + (to - from) * level;
        float px = res.fraction(node.attr("pivotX"), 0.5f) * bounds.width();
        float py = res.fraction(node.attr("pivotY"), 0.5f) * bounds.height();
        int save = canvas.save();
        canvas.rotate(angle, bounds.left + px, bounds.top + py);
        renderContent(canvas, bounds, node, d);
        canvas.restoreToCount(save);
    }

    private void drawRipple(Canvas canvas, Rect bounds, XmlNode node, int d) {
        for (XmlNode item : node.all("item")) {
            drawItem(canvas, bounds, item, d + 1);
        }
        if (node.children.isEmpty()) {
            // A ripple with no child is a solid mask; paint its colour faintly.
            int c = res.color(node.attr("color"), Color.TRANSPARENT);
            if (c != Color.TRANSPARENT) fillColor(canvas, bounds, (c & 0x00FFFFFF) | 0x22000000);
        } else if (contains(getState(), R.attr.state_pressed)) {
            int c = res.color(node.attr("color"), Color.TRANSPARENT);
            if (c != Color.TRANSPARENT) fillColor(canvas, bounds, (c & 0x00FFFFFF) | 0x55000000);
        }
    }

    private void drawAdaptiveIcon(Canvas canvas, Rect bounds, XmlNode node, int d) {
        drawAdaptiveLayer(canvas, bounds, node.first("background"), d);
        boolean hasForeground = drawAdaptiveLayer(canvas, bounds, node.first("foreground"), d);
        if (!hasForeground) {
            drawAdaptiveLayer(canvas, bounds, node.first("monochrome"), d);
        }
    }

    private boolean drawAdaptiveLayer(Canvas canvas, Rect bounds, XmlNode layer, int d) {
        if (layer == null) return false;
        if (drawRef(canvas, bounds, layer.attr("drawable"), d)) return true;
        boolean drew = false;
        for (XmlNode child : layer.children) {
            if ("attr".equals(child.tag)) {
                for (XmlNode inner : child.children) {
                    renderNode(canvas, bounds, inner, d + 1);
                    drew = true;
                }
            } else {
                renderNode(canvas, bounds, child, d + 1);
                drew = true;
            }
        }
        return drew;
    }

    private void renderContent(Canvas canvas, Rect bounds, XmlNode node, int d) {
        if (!drawRef(canvas, bounds, node.attr("drawable"), d)) {
            for (XmlNode child : node.children) {
                if ("attr".equals(child.tag)) {
                    for (XmlNode inner : child.children) {
                        renderNode(canvas, bounds, inner, d + 1);
                    }
                } else {
                    renderNode(canvas, bounds, child, d + 1);
                }
            }
        }
    }

    // ------------------------------------------------------------------ vector

    private static volatile int defaultFallbackVectorColor = 0xFF000000;

    /** Sets the default fallback color used when no per-render color is provided. */
    public static void setFallbackVectorColor(int color) {
        defaultFallbackVectorColor = color;
    }

    static int getFallbackVectorColor() {
        return defaultFallbackVectorColor;
    }

    private static boolean isExplicitTransparent(String raw) {
        if (raw == null) return false;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.equals("@null") || s.equals("@empty") || s.equals("null")
                || s.equals("@0106000d") || s.equals("@0x0106000d")
                || s.equals("@android:color/transparent")
                || s.equals("@color/transparent")) {
            return true;
        }
        if (s.startsWith("#")) {
            Integer parsed = DrawableResolver.parseColorLiteral(s);
            return parsed != null && Color.alpha(parsed) == 0;
        }
        return false;
    }

    private static boolean isUnresolvedRef(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        return (s.startsWith("@") || s.startsWith("?")) && !isExplicitTransparent(s);
    }

    private static int applyTintColor(int src, int tint) {
        int a = Math.round(Color.alpha(src) * (Color.alpha(tint) / 255f));
        return (Math.max(0, Math.min(255, a)) << 24) | (tint & 0x00FFFFFF);
    }

    private void drawVector(Canvas canvas, Rect bounds, XmlNode node, int d) {
        float fallbackW = intrinsicWidth > 0 ? intrinsicWidth : 24f;
        float fallbackH = intrinsicHeight > 0 ? intrinsicHeight : 24f;
        float vw = res.number(node.attr("viewportWidth"), fallbackW);
        float vh = res.number(node.attr("viewportHeight"), fallbackH);
        if (!Float.isFinite(vw) || !Float.isFinite(vh) || vw <= 0 || vh <= 0) return;
        float vectorAlpha = res.number(node.attr("alpha"), 1f);
        if (!Float.isFinite(vectorAlpha)) vectorAlpha = 1f;
        String tintAttr = node.attr("tint");
        // Ignore unresolved tint references (?attr/... or 0x7f...) so concrete path colors remain intact.
        Integer tintObj = res.colorOrNull(tintAttr);
        int tint = (tintObj != null && Color.alpha(tintObj) > 0) ? tintObj : 0;
        int save = canvas.save();
        canvas.translate(bounds.left, bounds.top);
        canvas.scale(bounds.width() / vw, bounds.height() / vh);
        for (XmlNode child : node.children) {
            drawVectorPart(canvas, child, vectorAlpha, tint, d + 1);
        }
        canvas.restoreToCount(save);
    }

    private void drawVectorPart(Canvas canvas, XmlNode node, float vectorAlpha,
                                int tint, int d) {
        if (d > 12 || node == null) return;
        switch (node.tag) {
            case "group": {
                int save = canvas.save();
                float px = res.number(node.attr("pivotX"), 0f);
                float py = res.number(node.attr("pivotY"), 0f);
                float tx = res.number(node.attr("translateX"), 0f);
                float ty = res.number(node.attr("translateY"), 0f);
                if (!Float.isFinite(px)) px = 0f;
                if (!Float.isFinite(py)) py = 0f;
                if (!Float.isFinite(tx)) tx = 0f;
                if (!Float.isFinite(ty)) ty = 0f;
                canvas.translate(tx, ty);
                float rotation = res.number(node.attr("rotation"), 0f);
                if (Float.isFinite(rotation) && rotation != 0f) canvas.rotate(rotation, px, py);
                float sx = res.number(node.attr("scaleX"), 1f);
                float sy = res.number(node.attr("scaleY"), 1f);
                if (!Float.isFinite(sx)) sx = 1f;
                if (!Float.isFinite(sy)) sy = 1f;
                if (sx != 1f || sy != 1f) canvas.scale(sx, sy, px, py);
                for (XmlNode child : node.children) {
                    drawVectorPart(canvas, child, vectorAlpha, tint, d + 1);
                }
                canvas.restoreToCount(save);
                break;
            }
            case "clip-path": {
                Path p = VectorPath.parse(node.attr("pathData"));
                if (!p.isEmpty()) canvas.clipPath(p);
                break;
            }
            case "path":
                drawVectorPath(canvas, node, vectorAlpha, tint);
                break;
            case "gradient":
            case "attr":
                break;
            default:
                for (XmlNode child : node.children) {
                    drawVectorPart(canvas, child, vectorAlpha, tint, d + 1);
                }
                break;
        }
    }

    private Path applyTrimPath(Path source, XmlNode node) {
        float trimStart = res.number(node.attr("trimPathStart"), 0f);
        float trimEnd = res.number(node.attr("trimPathEnd"), 1f);
        float trimOffset = res.number(node.attr("trimPathOffset"), 0f);
        if (!Float.isFinite(trimStart)) trimStart = 0f;
        if (!Float.isFinite(trimEnd)) trimEnd = 1f;
        if (!Float.isFinite(trimOffset)) trimOffset = 0f;
        if (trimStart == 0f && trimEnd == 1f && trimOffset == 0f) return source;
        float start = (trimStart + trimOffset) % 1.0f;
        float end = (trimEnd + trimOffset) % 1.0f;
        if (start < 0f) start += 1f;
        if (end < 0f) end += 1f;
        if (trimStart == trimEnd) return new Path();
        if (end == 0f && trimEnd > 0f && start == 0f) return source;
        try {
            android.graphics.PathMeasure pm = new android.graphics.PathMeasure(source, false);
            Path out = new Path();
            do {
                float len = pm.getLength();
                if (len <= 0f) continue;
                float s = start * len;
                float e = end * len;
                if (s > e) {
                    pm.getSegment(s, len, out, true);
                    pm.getSegment(0f, e, out, true);
                } else {
                    pm.getSegment(s, e, out, true);
                }
            } while (pm.nextContour());
            return out;
        } catch (Throwable ignored) {
            return source;
        }
    }

    private void drawVectorPath(Canvas canvas, XmlNode node, float vectorAlpha, int tint) {
        String data = node.attr("pathData");
        if (data == null) return;
        Path path = VectorPath.parse(data);
        if (path.isEmpty()) return;
        path = applyTrimPath(path, node);
        if (path.isEmpty()) return;
        String fillTypeVal = res.text(node.attr("fillType", "nonZero"));
        if ("evenOdd".equals(fillTypeVal) || "1".equals(fillTypeVal)) {
            path.setFillType(Path.FillType.EVEN_ODD);
        } else {
            path.setFillType(Path.FillType.WINDING);
        }
        float global = Math.max(0f, Math.min(1f, vectorAlpha * (alpha / 255f)));

        XmlNode fillGradient = node.firstOrInAttr("fillColor", "gradient");
        XmlNode strokeGradient = node.firstOrInAttr("strokeColor", "gradient");

        String fillAttr = node.attr("fillColor");
        Integer fillObj = res.colorOrNull(fillAttr);
        boolean fillUnresolved = fillObj == null && isUnresolvedRef(fillAttr);
        int fill = fillObj != null ? fillObj : Color.TRANSPARENT;
        float fillAlpha = res.number(node.attr("fillAlpha"), 1f);
        if (!Float.isFinite(fillAlpha)) fillAlpha = 1f;
        fillAlpha = Math.max(0f, Math.min(1f, fillAlpha));
        if (fillGradient == null) {
            if (tint != 0 && (fill != Color.TRANSPARENT || fillUnresolved)) {
                fill = fillUnresolved ? tint : applyTintColor(fill, tint);
            } else if (fillUnresolved) {
                fill = fallbackVectorColor;
                usedFallbackColor = true;
            }
        }

        String strokeAttr = node.attr("strokeColor");
        Integer strokeObj = res.colorOrNull(strokeAttr);
        boolean strokeUnresolved = strokeObj == null && isUnresolvedRef(strokeAttr);
        int stroke = strokeObj != null ? strokeObj : Color.TRANSPARENT;
        float strokeWidth = res.number(node.attr("strokeWidth"), 0f);
        if (!Float.isFinite(strokeWidth)) strokeWidth = 0f;
        float strokeAlpha = res.number(node.attr("strokeAlpha"), 1f);
        if (!Float.isFinite(strokeAlpha)) strokeAlpha = 1f;
        strokeAlpha = Math.max(0f, Math.min(1f, strokeAlpha));
        if (strokeGradient == null && strokeWidth > 0f) {
            if (tint != 0 && (stroke != Color.TRANSPARENT || strokeUnresolved)) {
                stroke = strokeUnresolved ? tint : applyTintColor(stroke, tint);
            } else if (strokeUnresolved) {
                stroke = fallbackVectorColor;
                usedFallbackColor = true;
            }
        }

        if (Color.alpha(fill) > 0 || fillGradient != null) {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setStyle(Paint.Style.FILL);
            if (fillGradient != null) {
                applyShader(p, fillGradient);
                int computedAlpha = Math.round(255f * fillAlpha * global);
                p.setAlpha(Math.max(0, Math.min(255, computedAlpha)));
                if (colorFilter != null) {
                    p.setColorFilter(colorFilter);
                } else if (tint != 0) {
                    p.setColorFilter(new android.graphics.PorterDuffColorFilter(
                            tint, android.graphics.PorterDuff.Mode.SRC_IN));
                }
            } else {
                p.setColor(fill);
                int computedAlpha = Math.round(Color.alpha(fill) * fillAlpha * global);
                p.setAlpha(Math.max(0, Math.min(255, computedAlpha)));
                if (colorFilter != null) p.setColorFilter(colorFilter);
            }
            canvas.drawPath(path, p);
        }

        if ((Color.alpha(stroke) > 0 || strokeGradient != null) && strokeWidth > 0f) {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(strokeWidth);
            p.setStrokeCap(capFor(res.text(node.attr("strokeLineCap", "butt"))));
            p.setStrokeJoin(joinFor(res.text(node.attr("strokeLineJoin", "miter"))));
            float miter = res.number(node.attr("strokeMiterLimit"), 4f);
            p.setStrokeMiter(Float.isFinite(miter) && miter >= 0f ? miter : 4f);
            if (strokeGradient != null) {
                applyShader(p, strokeGradient);
                int computedAlpha = Math.round(255f * strokeAlpha * global);
                p.setAlpha(Math.max(0, Math.min(255, computedAlpha)));
                if (colorFilter != null) {
                    p.setColorFilter(colorFilter);
                } else if (tint != 0) {
                    p.setColorFilter(new android.graphics.PorterDuffColorFilter(
                            tint, android.graphics.PorterDuff.Mode.SRC_IN));
                }
            } else {
                p.setColor(stroke);
                int computedAlpha = Math.round(Color.alpha(stroke) * strokeAlpha * global);
                p.setAlpha(Math.max(0, Math.min(255, computedAlpha)));
                if (colorFilter != null) p.setColorFilter(colorFilter);
            }
            canvas.drawPath(path, p);
        }
    }

    private void applyShader(Paint paint, XmlNode grad) {
        if (grad == null) return;
        int[] colors = null;
        float[] positions = null;
        List<XmlNode> stops = grad.all("item");
        if (!stops.isEmpty()) {
            int n = stops.size();
            int[] stopColors = new int[n];
            float[] stopOffsets = new float[n];
            int valid = 0;
            for (int i = 0; i < n; i++) {
                XmlNode item = stops.get(i);
                Integer c = res.colorOrNull(item.attr("color"));
                if (c == null) {
                    if (!isUnresolvedRef(item.attr("color"))) continue;
                    c = fallbackVectorColor;
                    usedFallbackColor = true;
                }
                float off = res.number(item.attr("offset"), n > 1 ? (float) i / (n - 1) : 0f);
                if (!Float.isFinite(off)) off = n > 1 ? (float) i / (n - 1) : 0f;
                stopColors[valid] = c;
                stopOffsets[valid] = Math.max(0f, Math.min(1f, off));
                valid++;
            }
            if (valid == 1) {
                colors = new int[]{stopColors[0], stopColors[0]};
                positions = new float[]{0f, 1f};
            } else if (valid >= 2) {
                // Sort stops by offset (insertion sort for tiny arrays)
                for (int i = 1; i < valid; i++) {
                    float o = stopOffsets[i];
                    int col = stopColors[i];
                    int j = i - 1;
                    while (j >= 0 && stopOffsets[j] > o) {
                        stopOffsets[j + 1] = stopOffsets[j];
                        stopColors[j + 1] = stopColors[j];
                        j--;
                    }
                    stopOffsets[j + 1] = o;
                    stopColors[j + 1] = col;
                }
                colors = java.util.Arrays.copyOf(stopColors, valid);
                positions = java.util.Arrays.copyOf(stopOffsets, valid);
            }
        }
        if (colors == null) {
            String startRaw = grad.attr("startColor");
            String endRaw = grad.attr("endColor");
            Integer startObj = res.colorOrNull(startRaw);
            Integer endObj = res.colorOrNull(endRaw);
            int start = startObj != null ? startObj
                    : (isUnresolvedRef(startRaw) ? fallbackVectorColor : Color.TRANSPARENT);
            int end = endObj != null ? endObj
                    : (isUnresolvedRef(endRaw) ? fallbackVectorColor : Color.TRANSPARENT);
            if ((startObj == null && isUnresolvedRef(startRaw))
                    || (endObj == null && isUnresolvedRef(endRaw))) {
                usedFallbackColor = true;
            }
            String centerRaw = grad.attr("centerColor");
            if (centerRaw == null) {
                colors = new int[]{start, end};
            } else {
                Integer centerObj = res.colorOrNull(centerRaw);
                int center = centerObj != null ? centerObj
                        : (isUnresolvedRef(centerRaw) ? fallbackVectorColor : start);
                if (centerObj == null && isUnresolvedRef(centerRaw)) {
                    usedFallbackColor = true;
                }
                colors = new int[]{start, center, end};
            }
        }
        float sx = res.number(grad.attr("startX"), 0f);
        float sy = res.number(grad.attr("startY"), 0f);
        float ex = res.number(grad.attr("endX"), 0f);
        float ey = res.number(grad.attr("endY"), 0f);
        float cx = res.number(grad.attr("centerX"), 0f);
        float cy = res.number(grad.attr("centerY"), 0f);
        float radius = res.number(grad.attr("gradientRadius"), 1f);
        if (!Float.isFinite(radius) || radius <= 0.01f) radius = 1f;
        Shader.TileMode tile = tileFor(res.text(grad.attr("tileMode", "clamp")));
        String type = res.text(grad.attr("type", "linear"));
        try {
            if ("radial".equals(type) || "1".equals(type)) {
                paint.setShader(new RadialGradient(cx, cy, radius,
                        colors, positions, tile));
            } else if ("sweep".equals(type) || "2".equals(type)) {
                paint.setShader(new SweepGradient(cx, cy, colors, positions));
            } else {
                paint.setShader(new LinearGradient(sx, sy, ex, ey, colors, positions, tile));
            }
        } catch (Throwable ignored) {
        }
    }

    private static Shader.TileMode tileFor(String s) {
        if ("repeat".equals(s) || "1".equals(s)) return Shader.TileMode.REPEAT;
        if ("mirror".equals(s) || "2".equals(s)) return Shader.TileMode.MIRROR;
        return Shader.TileMode.CLAMP;
    }

    private static Paint.Cap capFor(String s) {
        if ("round".equals(s) || "1".equals(s)) return Paint.Cap.ROUND;
        if ("square".equals(s) || "2".equals(s)) return Paint.Cap.SQUARE;
        return Paint.Cap.BUTT;
    }

    private static Paint.Join joinFor(String s) {
        if ("round".equals(s) || "1".equals(s)) return Paint.Join.ROUND;
        if ("bevel".equals(s) || "2".equals(s)) return Paint.Join.BEVEL;
        return Paint.Join.MITER;
    }
}
