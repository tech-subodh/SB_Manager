package io.github.techsubodh.ui.viewer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;

import com.apk.axml.aXMLDecoder;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** Regression tests for preview sniffing, AXML attribute mapping, and SVG scaling bounds. */
public class PreviewAuditTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void aXmlDecoderMapsStrokeAlphaAndVectorAttrsCorrectly() {
        assertEquals(0x010104CB, aXMLDecoder.frameworkAttrId("strokeAlpha"));
        assertEquals(0x010104CC, aXMLDecoder.frameworkAttrId("fillAlpha"));
        assertEquals(0x01010199, aXMLDecoder.frameworkAttrId("drawable"));
        assertEquals(0x0101019D, aXMLDecoder.frameworkAttrId("startColor"));
        assertEquals(0x0101019E, aXMLDecoder.frameworkAttrId("endColor"));
        assertEquals(0x0101020B, aXMLDecoder.frameworkAttrId("centerColor"));
        assertEquals(0x0101045A, aXMLDecoder.frameworkAttrId("translateX"));
        assertEquals(0x0101045B, aXMLDecoder.frameworkAttrId("translateY"));
        assertEquals(0x01010510, aXMLDecoder.frameworkAttrId("startX"));
        assertEquals(0x01010514, aXMLDecoder.frameworkAttrId("offset"));
        assertEquals(0x01010324, aXMLDecoder.frameworkAttrId("scaleX"));
        assertEquals(0x01010326, aXMLDecoder.frameworkAttrId("rotation"));
        assertEquals(0x010101B5, aXMLDecoder.frameworkAttrId("pivotX"));
    }

    @Test
    public void sniffRootTagSupportsDrawablesLongCommentsUtf16AndMalformedFiles() throws Exception {
        String longLicense = "<!-- " + "Apache License 2.0 ".repeat(40) + "-->\n";
        File vectorLong = writeText("ic_long.xml", longLicense + "<vector android:viewportWidth=\"24\"/>");
        assertEquals("vector", GraphicXmlThumbRenderer.sniffRootTag(vectorLong));

        File selector = writeText("sel.xml", "<selector><item/></selector>");
        assertEquals("selector", GraphicXmlThumbRenderer.sniffRootTag(selector));

        File adaptive = writeText("ic_launcher.xml", "<adaptive-icon><background/><foreground/></adaptive-icon>");
        assertEquals("adaptive-icon", GraphicXmlThumbRenderer.sniffRootTag(adaptive));

        File layerList = writeText("layers.xml", "<layer-list><item/></layer-list>");
        assertEquals("layer-list", GraphicXmlThumbRenderer.sniffRootTag(layerList));

        File prefixedSvg = writeText("prefixed.xml", "<svg:svg width=\"24\" height=\"24\"/>");
        assertEquals("svg", GraphicXmlThumbRenderer.sniffRootTag(prefixedSvg));

        File layout = writeText("layout.xml", "<LinearLayout android:layout_width=\"match_parent\"/>");
        assertNull(GraphicXmlThumbRenderer.sniffRootTag(layout));

        File empty = writeText("empty.xml", "");
        assertNull(GraphicXmlThumbRenderer.sniffRootTag(empty));

        File garbage = tmp.newFile("garbage.xml");
        try (FileOutputStream fos = new FileOutputStream(garbage)) {
            fos.write(new byte[]{0x03, 0x00, 0x08, 0x00, 0x01, 0x00, 0x00, 0x00, (byte) 0xFF});
        }
        assertNull(GraphicXmlThumbRenderer.sniffRootTag(garbage));

        // UTF-16LE with BOM
        File utf16 = tmp.newFile("utf16.xml");
        try (FileOutputStream fos = new FileOutputStream(utf16)) {
            fos.write(new byte[]{(byte) 0xFF, (byte) 0xFE});
            fos.write("<?xml version=\"1.0\"?><vector/>".getBytes(StandardCharsets.UTF_16LE));
        }
        assertEquals("vector", GraphicXmlThumbRenderer.sniffRootTag(utf16));
    }

    @Test
    public void sniffRootTagHandlesBinaryAxmlVectorAndAdaptiveIcon() throws Exception {
        File vec = writeBytes("bin_vec.xml", buildMinimalAxml("vector"));
        assertEquals("vector", GraphicXmlThumbRenderer.sniffRootTag(vec));

        File adaptive = writeBytes("bin_adaptive.xml", buildMinimalAxml("adaptive-icon"));
        assertEquals("adaptive-icon", GraphicXmlThumbRenderer.sniffRootTag(adaptive));

        File manifest = writeBytes("bin_manifest.xml", buildMinimalAxml("manifest"));
        assertNull(GraphicXmlThumbRenderer.sniffRootTag(manifest));
    }

    @Test
    public void cacheKeySeparatesLengthSizeAndTheme() {
        String base = GraphicXmlThumbRenderer.cacheKey("/a.xml", 100L, 50L, 96, false);
        assertNotEquals(base, GraphicXmlThumbRenderer.cacheKey("/a.xml", 100L, 51L, 96, false));
        assertNotEquals(base, GraphicXmlThumbRenderer.cacheKey("/a.xml", 100L, 50L, 128, false));
        assertNotEquals(base, GraphicXmlThumbRenderer.cacheKey("/a.xml", 100L, 50L, 96, true));
    }

    @Test
    public void svgComputeTargetSizeRejectsNonFiniteDimensions() {
        assertArrayEquals(new int[]{128, 128},
                SvgRenderer.computeTargetSize(Float.NaN, Float.POSITIVE_INFINITY, null, 128, 128));
        assertArrayEquals(new int[]{128, 128},
                SvgRenderer.computeTargetSize(Float.NEGATIVE_INFINITY, 0f, null, 128, 128));
        assertArrayEquals(new int[]{2048, 1024},
                SvgRenderer.computeTargetSize(100000f, 50000f, null, 0, 0));
    }

    private File writeText(String name, String content) throws Exception {
        return writeBytes(name, content.getBytes(StandardCharsets.UTF_8));
    }

    private File writeBytes(String name, byte[] bytes) throws Exception {
        File f = tmp.newFile(name);
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(bytes);
        }
        return f;
    }

    private static byte[] buildMinimalAxml(String rootTag) {
        byte[] utf8 = rootTag.getBytes(StandardCharsets.UTF_8);
        int strEntrySize = 2 + utf8.length + 1;
        int strPad = (4 - (strEntrySize % 4)) % 4;
        int poolChunkSize = 28 + 4 + strEntrySize + strPad;
        int elemChunkSize = 36;
        int totalSize = 8 + poolChunkSize + elemChunkSize;

        ByteBuffer bb = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN);
        // File header
        bb.putShort((short) 0x0003);
        bb.putShort((short) 0x0008);
        bb.putInt(totalSize);
        // String pool chunk header
        bb.putShort((short) 0x0001);
        bb.putShort((short) 28);
        bb.putInt(poolChunkSize);
        bb.putInt(1); // stringCount
        bb.putInt(0); // styleCount
        bb.putInt(1 << 8); // UTF-8 flag
        bb.putInt(28 + 4); // stringsStart
        bb.putInt(0); // stylesStart
        bb.putInt(0); // offset[0]
        bb.put((byte) rootTag.length());
        bb.put((byte) utf8.length);
        bb.put(utf8);
        bb.put((byte) 0);
        for (int i = 0; i < strPad; i++) bb.put((byte) 0);
        // RES_XML_START_ELEMENT_TYPE chunk
        bb.putShort((short) 0x0102);
        bb.putShort((short) 16);
        bb.putInt(elemChunkSize);
        bb.putInt(1); // lineNumber
        bb.putInt(-1); // comment
        bb.putInt(-1); // ns
        bb.putInt(0); // name index -> rootTag
        bb.putShort((short) 20); // attributeStart
        bb.putShort((short) 20); // attributeSize
        bb.putShort((short) 0); // attributeCount
        bb.putShort((short) 0); // idIndex
        bb.putShort((short) 0); // classIndex
        bb.putShort((short) 0); // styleIndex
        return bb.array();
    }
}
