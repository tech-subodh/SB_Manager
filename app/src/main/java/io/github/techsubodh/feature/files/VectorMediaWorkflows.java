package io.github.techsubodh.feature.files;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.honey.product.R;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import javax.xml.parsers.DocumentBuilderFactory;

import io.github.techsubodh.feature.apk.ApkInstallDialogHelper;
import io.github.techsubodh.ui.common.base.BaseDialog;
import io.github.techsubodh.ui.main.MainActivity;
import io.github.techsubodh.ui.viewer.ApkDrawableRenderer;
import io.github.techsubodh.ui.viewer.GraphicXmlThumbRenderer;
import io.github.techsubodh.ui.viewer.SvgRenderer;
import io.github.techsubodh.ui.viewer.VectorImageViewerActivity;
import io.github.techsubodh.ui.viewer.XmlDrawable;
import io.github.techsubodh.util.misc.AppExecutors;
import io.github.techsubodh.util.svg.SvgVectorConverter;

/**
 * Dedicated MT Manager-style Open with... radio dialogs and converters for
 * binary AXML, plain-text Vector XML, and SVG/SVGZ files.
 */
public final class VectorMediaWorkflows {

    private static final int MAX_PNG_DIM = 4096;
    private static final int MT_BLUE = 0xFF2196F3;

    private VectorMediaWorkflows() {
    }

    /** Shows the MT radio-list dialog for binary AXML (5 items for vectors, 2 for non-vectors). */
    public static void showBinaryAxmlMenu(@NonNull MainActivity activity, boolean pane1,
                                          @NonNull File readable, @NonNull File original,
                                          @NonNull Intent editorIntent) {
        showBinaryAxmlMenu(activity, pane1, readable, original, () -> {
            activity.startActivity(editorIntent
                    .putExtra("axml", true)
                    .putExtra("path", readable.getPath()));
            io.github.techsubodh.ui.editor.EditorChromeHelper.applyOpenTransition(activity);
        });
    }

    /** Shows the MT radio-list dialog for binary AXML with a custom Decompile action (e.g., APK writeback). */
    public static void showBinaryAxmlMenu(@NonNull MainActivity activity, boolean pane1,
                                          @NonNull File readable, @NonNull File original,
                                          @NonNull Runnable onDecompile) {
        boolean isVector = isGraphicRoot(readable);
        String[] items = isVector
                ? new String[]{"Decompile", "String pool", "View image", "Xml2Svg", "Xml2Png"}
                : new String[]{"Decompile", "String pool"};

        showRadioDialog(activity, original.getName(), items, which -> {
            switch (which) {
                case 0 -> onDecompile.run();
                case 1 -> AxmlStringPoolActivity.open(activity, readable, original);
                case 2 -> VectorImageViewerActivity.open(activity, readable.getPath(),
                        original.getName(), false);
                case 3 -> convertXmlToSvgAsync(activity, pane1, readable, original);
                case 4 -> showToPngDialog(activity, pane1, readable, original, false);
                default -> { }
            }
        });
    }

    /** Shows the MT radio-list dialog for plain-text Vector/graphic XML (4 items). */
    public static void showPlainVectorXmlMenu(@NonNull MainActivity activity, boolean pane1,
                                              @NonNull File readable, @NonNull File original,
                                              @NonNull Intent editorIntent) {
        showPlainVectorXmlMenu(activity, pane1, readable, original, () -> {
            activity.startActivity(editorIntent.putExtra("path", readable.getPath()));
            io.github.techsubodh.ui.editor.EditorChromeHelper.applyOpenTransition(activity);
        });
    }

    /** Shows the MT radio-list dialog for plain-text Vector/graphic XML with a custom editor action. */
    public static void showPlainVectorXmlMenu(@NonNull MainActivity activity, boolean pane1,
                                              @NonNull File readable, @NonNull File original,
                                              @NonNull Runnable onOpenEditor) {
        String[] items = {"Text editor", "View image", "Xml2Svg", "Xml2Png"};
        showRadioDialog(activity, original.getName(), items, which -> {
            switch (which) {
                case 0 -> onOpenEditor.run();
                case 1 -> VectorImageViewerActivity.open(activity, readable.getPath(),
                        original.getName(), false);
                case 2 -> convertXmlToSvgAsync(activity, pane1, readable, original);
                case 3 -> showToPngDialog(activity, pane1, readable, original, false);
                default -> { }
            }
        });
    }

    /** Shows the MT radio-list dialog for non-vector plain-text XML files. */
    public static void showPlainXmlMenu(@NonNull MainActivity activity,
                                        @NonNull File original,
                                        @NonNull Runnable onOpenEditor) {
        String[] items = {"Text editor"};
        showRadioDialog(activity, original.getName(), items, which -> {
            if (which == 0) onOpenEditor.run();
        });
    }

    /** Shows the MT radio-list dialog for .svg / .svgz files (4 items). */
    public static void showSvgMenu(@NonNull MainActivity activity, boolean pane1,
                                   @NonNull File readable, @NonNull File original,
                                   @NonNull Intent editorIntent) {
        String[] items = {"View image", "Edit code", "Svg2Xml", "Svg2Png"};
        showRadioDialog(activity, original.getName(), items, which -> {
            switch (which) {
                case 0 -> VectorImageViewerActivity.open(activity, readable.getPath(),
                        original.getName(), false);
                case 1 -> {
                    activity.startActivity(editorIntent.putExtra("path", readable.getPath()));
                    io.github.techsubodh.ui.editor.EditorChromeHelper.applyOpenTransition(activity);
                }
                case 2 -> convertSvgToXmlAsync(activity, pane1, readable, original);
                case 3 -> showToPngDialog(activity, pane1, readable, original, true);
                default -> { }
            }
        });
    }

    public static boolean isGraphicRoot(@NonNull File file) {
        String root = GraphicXmlThumbRenderer.sniffRootTag(file);
        return root != null && ("vector".equals(root)
                || "animated-vector".equals(root)
                || "shape".equals(root));
    }

    private interface OnPickListener {
        void onPick(int which);
    }

    private static void showRadioDialog(@NonNull Activity activity, @NonNull String title,
                                        @NonNull String[] items, @NonNull OnPickListener listener) {
        AlertDialog dialog = BaseDialog.builder(activity)
                .setTitle("Open with...")
                .setSingleChoiceItems(items, -1, (d, which) -> {
                    d.dismiss();
                    listener.onPick(which);
                })
                .create();
        ApkInstallDialogHelper.applyMtDialogWindow(dialog);
        dialog.setCanceledOnTouchOutside(true);
        dialog.show();
    }

    // ------------------------------------------------------------------ target & naming

    private static final class TargetInfo {
        final File dir;
        final boolean targetPane1;
        final boolean isOpposite;

        TargetInfo(@NonNull File dir, boolean targetPane1, boolean isOpposite) {
            this.dir = dir;
            this.targetPane1 = targetPane1;
            this.isOpposite = isOpposite;
        }
    }

    @Nullable
    private static TargetInfo resolveTargetDir(@NonNull MainActivity activity,
                                               boolean sourcePane1, @NonNull File sourceFile) {
        boolean oppPane1 = !sourcePane1;
        if (!isPaneInVirtualArchive(activity, oppPane1)) {
            File oppDir = activity.paneFolder(oppPane1);
            if (isRealWritableDir(oppDir)) {
                return new TargetInfo(oppDir, oppPane1, true);
            }
        }
        if (!isPaneInVirtualArchive(activity, sourcePane1)) {
            File srcDir = activity.paneFolder(sourcePane1);
            if (isRealWritableDir(srcDir)) {
                return new TargetInfo(srcDir, sourcePane1, false);
            }
            File parent = sourceFile.getParentFile();
            if (isRealWritableDir(parent)) {
                return new TargetInfo(parent, sourcePane1, false);
            }
        }
        return null;
    }

    private static boolean isPaneInVirtualArchive(@NonNull MainActivity activity, boolean pane1) {
        try {
            androidx.recyclerview.widget.RecyclerView rv = activity.paneView(pane1);
            if (rv != null && rv.getAdapter() instanceof io.github.techsubodh.ui.main.MainFilesArrayAdapter adapter) {
                return adapter.isInZip;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isRealWritableDir(@Nullable File dir) {
        if (dir == null || !dir.isDirectory()) return false;
        String cls = dir.getClass().getSimpleName();
        if ("RemoteFile".equals(cls) || "FTPFileWrapper".equals(cls)) {
            return false;
        }
        String abs = dir.getAbsolutePath();
        if (abs == null || abs.isEmpty()) return false;
        String norm = abs.endsWith("/") ? abs : abs + "/";
        if (norm.equals("/")
                || norm.startsWith("/bin/")
                || norm.startsWith("/etc/")
                || norm.startsWith("/system/")
                || norm.startsWith("/system_ext/")
                || norm.startsWith("/vendor/")
                || norm.startsWith("/product/")
                || norm.startsWith("/odm/")
                || norm.startsWith("/proc/")
                || norm.startsWith("/sys/")
                || norm.startsWith("/dev/")
                || norm.startsWith("/apex/")
                || norm.startsWith("/bootstrap-apex/")) {
            return false;
        }
        try {
            return dir.canWrite();
        } catch (SecurityException ignored) {
            return false;
        }
    }

    /**
     * Collision-safe naming inside {@code targetDir}: {@code name.ext},
     * {@code name(1).ext}, {@code name(2).ext}, ... Never overwrites an existing file.
     */
    public static File uniqueParenSibling(@NonNull File targetDir, @NonNull File source, @NonNull String newExt) {
        String name = source.getName();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = newExt.startsWith(".") ? newExt : "." + newExt;
        File candidate = new File(targetDir, base + ext);
        if (!candidate.exists()) return candidate;
        int n = 1;
        while (n < 10000) {
            File numbered = new File(targetDir, base + "(" + n + ")" + ext);
            if (!numbered.exists()) return numbered;
            n++;
        }
        return new File(targetDir, base + "_" + System.currentTimeMillis() + ext);
    }

    /** Backward-compatible overload targeting the source file's parent directory. */
    public static File uniqueParenSibling(@NonNull File source, @NonNull String newExt) {
        File dir = source.getParentFile();
        return uniqueParenSibling(dir != null ? dir : new File("."), source, newExt);
    }

    private static void notifyCreatedAndHighlight(@NonNull MainActivity activity,
                                                  @NonNull TargetInfo target, @NonNull File outFile) {
        AppExecutors.runOnUiIfAlive(activity, () -> {
            String name = outFile.getName();
            activity.markGreen(target.targetPane1, name);
            activity.loadFolderInPane(target.dir, target.targetPane1);
            activity.handler.postDelayed(() -> {
                activity.markGreen(target.targetPane1, name);
                activity.highlightAndFocusItem(target.targetPane1, name);
            }, 220);
            Toast.makeText(activity, "Created: " + name, Toast.LENGTH_SHORT).show();
        });
    }

    // ----------------------------------------------------------------- Svg2Xml

    private static void convertSvgToXmlAsync(@NonNull MainActivity activity, boolean sourcePane1,
                                             @NonNull File readable, @NonNull File original) {
        TargetInfo target = resolveTargetDir(activity, sourcePane1, original);
        if (target == null) {
            Toast.makeText(activity, "Target directory is not writable", Toast.LENGTH_SHORT).show();
            return;
        }
        AppExecutors.io().execute(() -> {
            try {
                SvgVectorConverter.Result result = SvgVectorConverter.convertFile(readable);
                File out = uniqueParenSibling(target.dir, original, ".xml");
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    fos.write(result.vectorXml().getBytes(StandardCharsets.UTF_8));
                }
                notifyCreatedAndHighlight(activity, target, out);
            } catch (Throwable t) {
                AppExecutors.runOnUiIfAlive(activity, () -> Toast.makeText(
                        activity, "Svg2Xml failed: " + t.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    // ----------------------------------------------------------------- Xml2Svg

    private static void convertXmlToSvgAsync(@NonNull MainActivity activity, boolean sourcePane1,
                                             @NonNull File readable, @NonNull File original) {
        TargetInfo target = resolveTargetDir(activity, sourcePane1, original);
        if (target == null) {
            Toast.makeText(activity, "Target directory is not writable", Toast.LENGTH_SHORT).show();
            return;
        }
        AppExecutors.io().execute(() -> {
            try {
                byte[] data = readAllBytes(readable);
                String xml = ApkDrawableRenderer.decodeXml(data);
                String svg = vectorXmlToSvg(xml);
                File out = uniqueParenSibling(target.dir, original, ".svg");
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    fos.write(svg.getBytes(StandardCharsets.UTF_8));
                }
                notifyCreatedAndHighlight(activity, target, out);
            } catch (Throwable t) {
                AppExecutors.runOnUiIfAlive(activity, () -> Toast.makeText(
                        activity, "Xml2Svg failed: " + t.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    private static String vectorXmlToSvg(@NonNull String xml) throws Exception {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setNamespaceAware(false);
        Document doc = dbf.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
        Element root = doc.getDocumentElement();
        if (root == null) throw new IOException("Empty XML document");
        String tag = localName(root.getTagName());
        if (!"vector".equals(tag)) {
            throw new IOException("Only <vector> XML can be converted to SVG (found <" + tag + ">)");
        }
        String vwStr = attr(root, "viewportWidth", "24");
        String vhStr = attr(root, "viewportHeight", "24");
        String wStr = stripDimUnit(attr(root, "width", vwStr));
        String hStr = stripDimUnit(attr(root, "height", vhStr));
        float vw = parseFloat(vwStr, 24f);
        float vh = parseFloat(vhStr, 24f);
        float w = parseFloat(wStr, vw);
        float h = parseFloat(hStr, vh);

        StringBuilder sb = new StringBuilder(512);
        sb.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"")
                .append(trimNum(w)).append("\" height=\"").append(trimNum(h))
                .append("\" viewBox=\"0 0 ").append(trimNum(vw)).append(' ').append(trimNum(vh))
                .append("\">\n");
        appendVectorChildren(sb, root, "  ");
        sb.append("</svg>\n");
        return sb.toString();
    }

    private static void appendVectorChildren(StringBuilder sb, Element parent, String indent) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (!(n instanceof Element el)) continue;
            String tag = localName(el.getTagName());
            if ("group".equals(tag)) {
                String tx = attr(el, "translateX", "0");
                String ty = attr(el, "translateY", "0");
                String rot = attr(el, "rotation", "0");
                String sx = attr(el, "scaleX", "1");
                String sy = attr(el, "scaleY", "1");
                String px = attr(el, "pivotX", "0");
                String py = attr(el, "pivotY", "0");
                StringBuilder tr = new StringBuilder();
                float ftx = parseFloat(tx, 0f), fty = parseFloat(ty, 0f);
                float frot = parseFloat(rot, 0f);
                float fsx = parseFloat(sx, 1f), fsy = parseFloat(sy, 1f);
                float fpx = parseFloat(px, 0f), fpy = parseFloat(py, 0f);
                if (ftx != 0f || fty != 0f) {
                    tr.append("translate(").append(trimNum(ftx)).append(' ').append(trimNum(fty)).append(") ");
                }
                if (frot != 0f) {
                    tr.append("rotate(").append(trimNum(frot)).append(' ')
                            .append(trimNum(fpx)).append(' ').append(trimNum(fpy)).append(") ");
                }
                if (fsx != 1f || fsy != 1f) {
                    tr.append("translate(").append(trimNum(fpx)).append(' ').append(trimNum(fpy)).append(") ")
                            .append("scale(").append(trimNum(fsx)).append(' ').append(trimNum(fsy)).append(") ")
                            .append("translate(").append(trimNum(-fpx)).append(' ').append(trimNum(-fpy)).append(")");
                }
                sb.append(indent).append("<g");
                if (tr.length() > 0) {
                    sb.append(" transform=\"").append(tr.toString().trim()).append("\"");
                }
                sb.append(">\n");
                appendVectorChildren(sb, el, indent + "  ");
                sb.append(indent).append("</g>\n");
            } else if ("path".equals(tag)) {
                String d = attr(el, "pathData", null);
                if (d == null || d.isEmpty()) continue;
                sb.append(indent).append("<path d=\"").append(escAttr(d)).append("\"");
                String fill = normalizeSvgColor(attr(el, "fillColor", null));
                if (fill != null) {
                    sb.append(" fill=\"").append(fill).append("\"");
                } else {
                    sb.append(" fill=\"none\"");
                }
                String fillAlpha = attr(el, "fillAlpha", null);
                if (fillAlpha != null && !fillAlpha.isEmpty()) {
                    sb.append(" fill-opacity=\"").append(fillAlpha).append("\"");
                }
                String fillType = attr(el, "fillType", null);
                if ("evenOdd".equals(fillType) || "1".equals(fillType)) {
                    sb.append(" fill-rule=\"evenodd\"");
                }
                String stroke = normalizeSvgColor(attr(el, "strokeColor", null));
                if (stroke != null) {
                    sb.append(" stroke=\"").append(stroke).append("\"");
                }
                String strokeWidth = attr(el, "strokeWidth", null);
                if (strokeWidth != null && !strokeWidth.isEmpty()) {
                    sb.append(" stroke-width=\"").append(stripDimUnit(strokeWidth)).append("\"");
                }
                String strokeAlpha = attr(el, "strokeAlpha", null);
                if (strokeAlpha != null && !strokeAlpha.isEmpty()) {
                    sb.append(" stroke-opacity=\"").append(strokeAlpha).append("\"");
                }
                String cap = attr(el, "strokeLineCap", null);
                if (cap != null) {
                    sb.append(" stroke-linecap=\"").append(mapCap(cap)).append("\"");
                }
                String join = attr(el, "strokeLineJoin", null);
                if (join != null) {
                    sb.append(" stroke-linejoin=\"").append(mapJoin(join)).append("\"");
                }
                sb.append("/>\n");
            }
        }
    }

    @Nullable
    private static String normalizeSvgColor(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) return null;
        String s = raw.trim();
        if (!s.startsWith("#")) return null;
        if (s.length() == 4) {
            return "#" + s.charAt(1) + s.charAt(1) + s.charAt(2) + s.charAt(2)
                    + s.charAt(3) + s.charAt(3);
        }
        if (s.length() == 7) {
            return s;
        }
        if (s.length() == 9) {
            // #AARRGGBB -> #RRGGBB (alpha handled by SVG viewers if needed)
            return "#" + s.substring(3);
        }
        return null;
    }

    private static String mapCap(String s) {
        if ("1".equals(s) || "round".equalsIgnoreCase(s)) return "round";
        if ("2".equals(s) || "square".equalsIgnoreCase(s)) return "square";
        return "butt";
    }

    private static String mapJoin(String s) {
        if ("1".equals(s) || "round".equalsIgnoreCase(s)) return "round";
        if ("2".equals(s) || "bevel".equalsIgnoreCase(s)) return "bevel";
        return "miter";
    }

    // --------------------------------------------------------- Xml2Png / Svg2Png

    private static void showToPngDialog(@NonNull MainActivity activity, boolean pane1,
                                        @NonNull File readable, @NonNull File original,
                                        boolean isSvg) {
        AppExecutors.io().execute(() -> {
            int initW = 96;
            int initH = 96;
            try {
                if (isSvg) {
                    int[] dims = SvgRenderer.measureFile(readable.getPath());
                    if (dims != null && dims.length >= 2 && dims[0] > 0 && dims[1] > 0) {
                        initW = dims[0];
                        initH = dims[1];
                    }
                } else {
                    ApkDrawableRenderer.Result res = ApkDrawableRenderer.renderFile(
                            activity.getApplicationContext(), readable, 256);
                    if (res != null) {
                        if (res.intrinsicWidth > 0) initW = res.intrinsicWidth;
                        if (res.intrinsicHeight > 0) initH = res.intrinsicHeight;
                    }
                }
            } catch (Throwable ignored) {
            }
            final int startW = Math.max(1, Math.min(MAX_PNG_DIM, initW));
            final int startH = Math.max(1, Math.min(MAX_PNG_DIM, initH));
            final float ratio = startW / (float) startH;

            AppExecutors.runOnUiIfAlive(activity, () -> {
                View view = LayoutInflater.from(activity)
                        .inflate(R.layout.dialog_vector_to_png, null);
                EditText etWidth = view.findViewById(R.id.etWidth);
                EditText etHeight = view.findViewById(R.id.etHeight);
                ImageButton btnLock = view.findViewById(R.id.btnAspectLock);

                final boolean[] locked = {true};
                final boolean[] updating = {false};

                etWidth.setText(String.valueOf(startW));
                etHeight.setText(String.valueOf(startH));
                btnLock.setImageResource(R.drawable.lock_24px);
                btnLock.clearColorFilter();
                btnLock.setOnClickListener(v -> {
                    locked[0] = !locked[0];
                    btnLock.setImageResource(locked[0]
                            ? R.drawable.lock_24px : R.drawable.lock_open_24px);
                    if (locked[0]) {
                        btnLock.clearColorFilter();
                        btnLock.setAlpha(1.0f);
                    } else {
                        btnLock.setColorFilter(0xFF888888);
                        btnLock.setAlpha(0.65f);
                    }
                });

                etWidth.addTextChangedListener(new TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                    @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
                    @Override
                    public void afterTextChanged(Editable s) {
                        if (updating[0] || !locked[0]) return;
                        int w = parsePositiveInt(s.toString());
                        if (w <= 0) return;
                        int h = Math.max(1, Math.min(MAX_PNG_DIM, Math.round(w / ratio)));
                        updating[0] = true;
                        etHeight.setText(String.valueOf(h));
                        updating[0] = false;
                    }
                });
                etHeight.addTextChangedListener(new TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                    @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
                    @Override
                    public void afterTextChanged(Editable s) {
                        if (updating[0] || !locked[0]) return;
                        int h = parsePositiveInt(s.toString());
                        if (h <= 0) return;
                        int w = Math.max(1, Math.min(MAX_PNG_DIM, Math.round(h * ratio)));
                        updating[0] = true;
                        etWidth.setText(String.valueOf(w));
                        updating[0] = false;
                    }
                });

                AlertDialog dialog = BaseDialog.builder(activity)
                        .setTitle(isSvg ? "Svg2Png" : "Xml2Png")
                        .setView(view)
                        .setNegativeButton("CANCEL", null)
                        .setPositiveButton("OK", (d, wBtn) -> {
                            int outW = Math.min(MAX_PNG_DIM, parsePositiveInt(etWidth.getText().toString()));
                            int outH = Math.min(MAX_PNG_DIM, parsePositiveInt(etHeight.getText().toString()));
                            if (outW <= 0 || outH <= 0) {
                                Toast.makeText(activity, "Invalid dimensions", Toast.LENGTH_SHORT).show();
                                return;
                            }
                            renderToPngAsync(activity, pane1, readable, original, isSvg, outW, outH);
                        })
                        .create();
                ApkInstallDialogHelper.applyMtDialogWindow(dialog);
                dialog.show();
                if (dialog.getButton(AlertDialog.BUTTON_POSITIVE) != null) {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(MT_BLUE);
                }
                if (dialog.getButton(AlertDialog.BUTTON_NEGATIVE) != null) {
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(MT_BLUE);
                }
            });
        });
    }

    private static void renderToPngAsync(@NonNull MainActivity activity, boolean sourcePane1,
                                         @NonNull File readable, @NonNull File original,
                                         boolean isSvg, int outW, int outH) {
        TargetInfo target = resolveTargetDir(activity, sourcePane1, original);
        if (target == null) {
            Toast.makeText(activity, "Target directory is not writable", Toast.LENGTH_SHORT).show();
            return;
        }
        AppExecutors.io().execute(() -> {
            Bitmap bm = null;
            Bitmap exact = null;
            try {
                int maxEdge = Math.max(outW, outH);
                if (isSvg) {
                    bm = SvgRenderer.decodeViewerBitmap(readable.getPath(), maxEdge);
                } else {
                    ApkDrawableRenderer.Result res = ApkDrawableRenderer.renderFile(
                            activity.getApplicationContext(), readable, maxEdge, 0xFF000000);
                    if (res != null && res.ok()) {
                        exact = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
                        Canvas c = new Canvas(exact);
                        res.drawable.setBounds(0, 0, outW, outH);
                        res.drawable.draw(c);
                    }
                }
                if (exact == null && bm != null) {
                    if (bm.getWidth() == outW && bm.getHeight() == outH) {
                        exact = bm;
                    } else {
                        exact = Bitmap.createScaledBitmap(bm, outW, outH, true);
                    }
                }
                if (exact == null) {
                    throw new IOException("Unable to rasterize graphic");
                }
                File out = uniqueParenSibling(target.dir, original, ".png");
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    exact.compress(Bitmap.CompressFormat.PNG, 100, fos);
                }
                notifyCreatedAndHighlight(activity, target, out);
            } catch (Throwable t) {
                AppExecutors.runOnUiIfAlive(activity, () -> Toast.makeText(
                        activity, (isSvg ? "Svg2Png" : "Xml2Png") + " failed: " + t.getMessage(),
                        Toast.LENGTH_LONG).show());
            } finally {
                if (bm != null && bm != exact && !bm.isRecycled()) bm.recycle();
                if (exact != null && !exact.isRecycled()) exact.recycle();
            }
        });
    }

    // ----------------------------------------------------------------- helpers

    private static byte[] readAllBytes(File file) throws IOException {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) >= 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static String localName(String tag) {
        int colon = tag.indexOf(':');
        return colon >= 0 ? tag.substring(colon + 1) : tag;
    }

    @Nullable
    private static String attr(Element el, String local, @Nullable String fallback) {
        String v = el.getAttribute("android:" + local);
        if (v != null && !v.isEmpty()) return v;
        v = el.getAttribute(local);
        if (v != null && !v.isEmpty()) return v;
        return fallback;
    }

    private static String stripDimUnit(String s) {
        if (s == null) return "";
        String t = s.trim().toLowerCase(Locale.ROOT);
        for (String u : new String[]{"dip", "dp", "px", "sp", "pt", "mm", "in"}) {
            if (t.endsWith(u)) return t.substring(0, t.length() - u.length()).trim();
        }
        return t;
    }

    private static float parseFloat(String s, float fallback) {
        if (s == null) return fallback;
        try {
            return Float.parseFloat(stripDimUnit(s));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int parsePositiveInt(String s) {
        try {
            int v = Integer.parseInt(s.trim());
            return v > 0 ? v : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private static String trimNum(float v) {
        if (Math.abs(v - Math.round(v)) < 0.001f) {
            return String.valueOf(Math.round(v));
        }
        return String.format(Locale.US, "%.2f", v);
    }

    private static String escAttr(String s) {
        return s.replace("&", "&amp;").replace("\"", "&quot;")
                .replace("<", "&lt;").replace(">", "&gt;");
    }
}
