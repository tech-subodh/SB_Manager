package io.github.techsubodh.ui.viewer

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.util.ArrayDeque

/**
 * A tiny, dependency-free XML tree used by [XmlDrawable].
 *
 * The framework's `Drawable.createFromXml()` only accepts an
 * `XmlBlock.Parser` (compiled binary XML). A `StringReader`-backed pull parser
 * is cast to that class internally and blows up with a `ClassCastException`,
 * so plain/decoded XML has to be inflated by hand. This class is the read side
 * of that: it keeps local attribute names (the `android:` prefix is stripped)
 * because drawable XML only ever uses framework attributes.
 */
internal class XmlNode(@JvmField val tag: String) {

    @JvmField
    val attrs: MutableMap<String, String> = LinkedHashMap()

    @JvmField
    val children: MutableList<XmlNode> = ArrayList()

    @JvmField
    var text: String? = null

    fun attr(name: String?): String? = if (name == null) null else attrs[name]

    fun attr(name: String?, fallback: String?): String? =
        (if (name == null) null else attrs[name]) ?: fallback

    fun first(childTag: String?): XmlNode? {
        if (childTag == null) return null
        for (c in children) {
            if (childTag == c.tag) return c
        }
        return null
    }

    /** Finds a child tag either directly or wrapped inside an `<aapt:attr name="...attrName">` element. */
    fun firstOrInAttr(attrName: String?, childTag: String?): XmlNode? {
        val direct = first(childTag)
        if (direct != null) return direct
        for (c in children) {
            if ("attr" != c.tag) continue
            val n = c.attr("name")
            if (n != null && (attrName == null || n == attrName || n.endsWith(":$attrName"))) {
                val inner = c.first(childTag)
                if (inner != null) return inner
            }
        }
        return null
    }

    fun all(childTag: String?): MutableList<XmlNode> {
        val out = ArrayList<XmlNode>()
        if (childTag == null) return out
        for (c in children) {
            if (childTag == c.tag) out.add(c)
        }
        return out
    }

    companion object {
        @JvmStatic
        @Throws(Exception::class)
        fun parse(xml: String?): XmlNode? {
            if (xml.isNullOrEmpty()) return null
            val parser = Xml.newPullParser()
            try {
                // Be tolerant of hand written XML that forgot to declare xmlns:android.
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            } catch (_: Throwable) {
            }
            parser.setInput(StringReader(xml))
            val stack = ArrayDeque<XmlNode>()
            var root: XmlNode? = null
            var event = parser.next()
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val node = XmlNode(local(parser.name))
                        val count = parser.attributeCount
                        for (i in 0 until count) {
                            val name = local(parser.getAttributeName(i))
                            if (name == "xmlns" || name.startsWith("xmlns:")) continue
                            val value = parser.getAttributeValue(i) ?: continue
                            node.attrs[name] = value
                        }
                        val parent = stack.peek()
                        if (parent != null) {
                            parent.children.add(node)
                        } else if (root == null) {
                            root = node
                        }
                        stack.push(node)
                    }

                    XmlPullParser.END_TAG -> {
                        if (stack.isNotEmpty()) stack.pop()
                    }

                    XmlPullParser.TEXT -> {
                        val top = stack.peek()
                        val t = parser.text
                        if (top != null && t != null) {
                            top.text = (top.text ?: "") + t
                        }
                    }
                }
                event = parser.next()
            }
            return root
        }

        private fun local(name: String?): String {
            if (name == null) return ""
            val colon = name.indexOf(':')
            return if (colon >= 0) name.substring(colon + 1) else name
        }
    }
}
