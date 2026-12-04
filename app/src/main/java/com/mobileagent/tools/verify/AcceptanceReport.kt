package com.mobileagent.tools.verify

/**
 * 验收报告（纯逻辑，可单测）：把一次 `accept_check` 的结果落成**可回看、可分享**的文件。
 *
 * 为什么要有它（D 批，用户要"能自己验收"之外，还要"看得见它验了什么"）：
 * - 验收结果只躺在工具卡里 → 长任务里被滚走、用户没法复核、也没法拿去交付；
 * - 报告文件是**交付物**：客户/同事/未来的自己能看"这轮验了哪些项、哪些没验、限制在哪"。
 *
 * 这也是专家档的产品卖点：**专家档交付自带验收报告**，普通档只保证"完成"。
 */
object AcceptanceReport {

    /** 计数摘要：「通过 4 / 失败 1 / 跳过 2」。 */
    fun summarize(checks: List<CheckResult>): String {
        val passed = checks.count { it.passed && !it.skipped }
        val failed = checks.count { !it.passed && !it.skipped }
        val skipped = checks.count { it.skipped }
        return "通过 $passed / 失败 $failed / 跳过 $skipped"
    }

    /** 报告文件名（按时间排序稳定）：`验收-20261029-165500-web.md`。 */
    fun fileName(kind: TaskKind, timestamp: String): String =
        "验收-" + timestamp + "-" + kind.id + ".md"

    /**
     * 渲染 Markdown 报告。
     *
     * @param generatedAt 已格式化好的时间串（由调用方给，保持纯函数、可单测）
     * @param extras 额外证据（例如网页地址、包名、APK 路径），逐条列在"证据"里
     */
    fun render(
        kind: TaskKind,
        checks: List<CheckResult>,
        generatedAt: String,
        extras: List<String> = emptyList(),
    ): String = buildString {
        val failed = checks.count { !it.passed && !it.skipped }
        val passedAny = checks.any { !it.skipped }
        val ok = failed == 0 && passedAny

        appendLine("# 验收报告 · " + kind.label)
        appendLine()
        appendLine("- 生成时间：" + generatedAt)
        appendLine("- 结论：" + (if (ok) "✅ 通过" else "❌ 未通过"))
        appendLine("- 计数：" + summarize(checks))
        if (extras.isNotEmpty()) {
            appendLine("- 证据：")
            extras.forEach { appendLine("  - " + it) }
        }
        appendLine()
        appendLine("## 检查项")
        appendLine()
        appendLine("| 检查 | 结果 | 说明 |")
        appendLine("|---|---|---|")
        checks.forEach { c ->
            val mark = when {
                c.skipped -> "⏭ 跳过"
                c.passed -> "✅ 通过"
                else -> "❌ 失败"
            }
            appendLine(
                "| " + escapeCell(c.title) + " | " + mark + " | " + escapeCell(c.detail) + " |",
            )
        }
        val failures = checks.filter { !it.passed && !it.skipped }
        if (failures.isNotEmpty()) {
            appendLine()
            appendLine("## 必须整改")
            appendLine()
            failures.forEachIndexed { i, c ->
                appendLine((i + 1).toString() + ". **" + c.title + "**：" + oneLine(c.detail))
            }
        }
        val skipped = checks.filter { it.skipped }
        if (skipped.isNotEmpty()) {
            appendLine()
            appendLine("## 没条件验的项（不算通过）")
            appendLine()
            skipped.forEach { appendLine("- " + it.title + "：" + oneLine(it.detail)) }
        }
        appendLine()
        appendLine("## 已知限制")
        appendLine()
        appendLine("- 机器只能判「可判定」的东西：结构/报错/尺寸/日志/帧率/音频。")
        appendLine("- **美观、配色、视觉层次、手感** 无法机器判定，仍需人眼或截图复核。")
        appendLine("- 报告反映的是执行那一刻的状态；之后改代码/换设备不再有效。")
        appendLine()
        appendLine("> 由 KAI 自动生成（accept_check）。验收不通过时不应交付。")
    }.trimEnd()

    /** Markdown 表格单元格转义：竖线会破坏表格，换行会破坏行。 */
    private fun escapeCell(raw: String): String =
        raw.replace("|", "\\|").replace("\n", " ").trim()

    /** 列表项里也要压平换行：否则一条整改项会被拆成两行，Markdown 渲染变味。 */
    private fun oneLine(raw: String): String = raw.replace("\n", " ").replace("\r", " ").trim()
}
