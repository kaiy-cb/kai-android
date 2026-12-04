package com.mobileagent.perception

/** 一次屏幕解析中被编号的元素。id 只在下次 dump 之前有效。 */
data class UiElement(
    val id: Int,
    val className: String,
    val label: String,
    val flags: List<String>,
    val cx: Int,
    val cy: Int,
    val payload: Any?,
)

data class DumpResult(
    val text: String,
    val elements: List<UiElement>,
    val totalNodes: Int,
    val truncated: Boolean,
)

/**
 * 把无障碍节点树裁剪成给 LLM 看的紧凑文本。
 *
 * 设计要点：
 * - 只保留「可操作」或「有文字」的节点，容器节点与重复文字被折叠；
 * - 元素按文档顺序编号，模型用 element_id 操作，比纯坐标可靠；
 * - 元素数量与字符数双重上限，防止复杂页面把上下文撑爆。
 */
class UiTreeDumper(
    private val maxElements: Int = 150,
    private val maxChars: Int = 8000,
    private val maxDepth: Int = 80,
) {

    private class Candidate(
        val node: DumpNode,
        val order: Int,
        val label: String,
        val actionable: Boolean,
    )

    fun dump(root: DumpNode, header: String): DumpResult {
        val candidates = ArrayList<Candidate>()
        var total = 0

        fun visit(node: DumpNode, inheritedLabel: String?, depth: Int) {
            if (depth > maxDepth) return
            total++
            val label = normalize(node.text) ?: normalize(node.contentDescription) ?: ""
            val actionable = node.clickable || node.longClickable || node.editable ||
                node.scrollable || node.checkable
            val duplicateOfAncestor = !actionable && label.isNotEmpty() && label == inheritedLabel
            val worthKeeping = actionable || (label.isNotEmpty() && node.visible)
            if (worthKeeping && !duplicateOfAncestor) {
                candidates.add(Candidate(node, candidates.size, label, actionable))
            }
            val nextInherited = if (label.isNotEmpty()) label else inheritedLabel
            for (child in node.children) visit(child, nextInherited, depth + 1)
        }
        visit(root, null, 0)

        val kept = cap(candidates)

        val sb = StringBuilder()
        sb.append(header).append('\n')
        val elements = ArrayList<UiElement>(kept.size)
        var charBudgetHit = false
        for (c in kept) {
            val n = c.node
            val cx = (n.bounds[0] + n.bounds[2]) / 2
            val cy = (n.bounds[1] + n.bounds[3]) / 2
            val flags = buildList {
                if (n.clickable) add("click")
                if (n.longClickable) add("longclick")
                if (n.editable) add("edit")
                if (n.scrollable) add("scroll")
                if (n.checkable) add(if (n.checked) "checked" else "check")
                if (!n.enabled) add("disabled")
            }
            val cls = n.className.substringAfterLast('.').ifBlank { "View" }
            val labelPart = if (c.label.isNotEmpty()) " \"${c.label.take(80)}\"" else ""
            val idPart = if (c.label.isEmpty()) {
                n.viewId?.substringAfterLast('/')?.takeIf { it.isNotBlank() }?.let { " id=$it" } ?: ""
            } else ""
            val flagsPart = if (flags.isNotEmpty()) " ${flags.joinToString(",")}" else ""
            val line = "[${elements.size + 1}] $cls$labelPart$idPart$flagsPart @($cx,$cy)"
            if (sb.length + line.length + 1 > maxChars) {
                charBudgetHit = true
                break
            }
            sb.append(line).append('\n')
            elements.add(UiElement(elements.size + 1, cls, c.label, flags, cx, cy, n.payload))
        }

        val truncated = charBudgetHit || elements.size < candidates.size
        if (truncated) {
            sb.append("...（元素过多，已截断：显示 ${elements.size}/${candidates.size} 个）\n")
        }
        return DumpResult(sb.toString().trimEnd(), elements, total, truncated)
    }

    /** 超限时优先保留可操作元素，再按文档顺序补齐文字元素，最后按原顺序还原。 */
    private fun cap(candidates: List<Candidate>): List<Candidate> {
        if (candidates.size <= maxElements) return candidates
        val actionable = candidates.filter { it.actionable }
        val textOnly = candidates.filter { !it.actionable }
        val result = ArrayList<Candidate>(maxElements)
        if (actionable.size >= maxElements) {
            result.addAll(actionable.take(maxElements))
        } else {
            result.addAll(actionable)
            result.addAll(textOnly.take(maxElements - actionable.size))
        }
        return result.sortedBy { it.order }
    }

    private fun normalize(raw: String?): String? {
        if (raw == null) return null
        val t = raw.replace(Regex("\\s+"), " ").trim()
        return t.ifEmpty { null }
    }
}
