package com.mobileagent.perception

import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

/** 一次 uiautomator dump 的结果：节点树 + 前台包名 + 旋转角。 */
data class ParsedUi(
    val root: DumpNode,
    val packageName: String,
    val rotation: Int,
)

/**
 * 把 `uiautomator dump` 生成的 XML 解析成 [DumpNode] 树。
 *
 * 这样「有 root、没无障碍」时可以直接复用 [UiTreeDumper] 的裁剪与编号逻辑，
 * 于是 dump_screen 输出的 element_id、tap/input_text 的语义与无障碍通道**完全一致**，
 * 模型不需要知道自己这次走的是哪条通道。
 *
 * 纯 JVM 实现（org.w3c.dom，不依赖 android.graphics），可在单元测试里直接跑。
 */
object UiautomatorXml {

    /** 解析失败返回 null（调用方给用户一句可读的错误）。 */
    fun parse(xml: String): ParsedUi? = runCatching { parseOrThrow(xml) }.getOrNull()

    fun parseOrThrow(xml: String): ParsedUi {
        if (xml.isBlank()) throw IllegalArgumentException("uiautomator 没有输出内容")
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isExpandEntityReferences = false
            // 本机生成的 XML，仍然按最小权限解析（不支持该特性的解析器忽略即可）
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val document = factory.newDocumentBuilder()
            .parse(InputSource(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8))))
        val hierarchy = document.documentElement
            ?: throw IllegalArgumentException("uiautomator 输出里没有 <hierarchy>")
        val rootElement = firstChildElement(hierarchy)
            ?: throw IllegalArgumentException("uiautomator 输出里没有节点（屏幕可能是空的或已锁定）")
        val rotation = hierarchy.getAttribute("rotation").trim().toIntOrNull() ?: 0
        return ParsedUi(
            root = XmlDumpNode(rootElement),
            packageName = rootElement.getAttribute("package").orEmpty(),
            rotation = rotation,
        )
    }

    /** "[12,34][56,78]" → intArrayOf(12,34,56,78)；解析不出来时退化为全 0（= 不可见）。 */
    internal fun parseBounds(raw: String?): IntArray {
        val fallback = intArrayOf(0, 0, 0, 0)
        if (raw.isNullOrBlank()) return fallback
        val numbers = Regex("-?\\d+").findAll(raw).mapNotNull { it.value.toIntOrNull() }.toList()
        if (numbers.size < 4) return fallback
        return intArrayOf(numbers[0], numbers[1], numbers[2], numbers[3])
    }

    /** uiautomator 不提供 isEditable，只能按控件类名判断。 */
    internal fun isEditableClass(className: String): Boolean {
        val cls = className.lowercase()
        return cls.endsWith("edittext") ||
            cls.endsWith("autocompletetextview") ||
            cls.endsWith("searchview") ||
            cls.endsWith("multiautocompletetextview")
    }

    private fun firstChildElement(parent: Element): Element? {
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node.nodeType == Node.ELEMENT_NODE) return node as Element
        }
        return null
    }

    private fun childElements(parent: Element): List<Element> {
        val nodes = parent.childNodes
        val out = ArrayList<Element>(nodes.length)
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node.nodeType == Node.ELEMENT_NODE) out.add(node as Element)
        }
        return out
    }

    /** XML 节点 → [DumpNode]；payload 用 IntArray 边界（root 通道不需要 AccessibilityNodeInfo）。 */
    private class XmlDumpNode(private val element: Element) : DumpNode {

        private fun attr(name: String): String = element.getAttribute(name).orEmpty()

        private fun bool(name: String): Boolean = attr(name).equals("true", ignoreCase = true)

        private val boundsValue: IntArray = parseBounds(attr("bounds"))

        override val className: String = attr("class")
        override val text: String? = attr("text").takeIf { it.isNotBlank() }
        override val contentDescription: String? = attr("content-desc").takeIf { it.isNotBlank() }
        override val viewId: String? = attr("resource-id").takeIf { it.isNotBlank() }
        override val clickable: Boolean = bool("clickable")
        override val longClickable: Boolean = bool("long-clickable")
        override val editable: Boolean = isEditableClass(className)
        override val scrollable: Boolean = bool("scrollable")
        override val checkable: Boolean = bool("checkable")
        override val checked: Boolean = bool("checked")
        override val enabled: Boolean = !attr("enabled").equals("false", ignoreCase = true)
        override val visible: Boolean
            get() = boundsValue[2] > boundsValue[0] && boundsValue[3] > boundsValue[1]

        override val bounds: IntArray get() = boundsValue

        /** root 通道的 payload = 屏幕坐标 [left, top, right, bottom]。 */
        override val payload: Any get() = boundsValue

        override val children: List<DumpNode> by lazy { childElements(element).map { XmlDumpNode(it) } }
    }
}
