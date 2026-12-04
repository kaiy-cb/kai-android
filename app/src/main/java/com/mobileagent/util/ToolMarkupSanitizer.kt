package com.mobileagent.util

/**
 * 清理模型误当正文输出的工具调用标记。
 *
 * 2026-11-05 真机：有界交付物到 16 步硬收口后不再给工具，模型仍尝试调用
 * `browser_click`，把 `<||DSML|| calls>...` 原样吐进了最终回复，用户会看到一串标记。
 * 2026-11-08 真机（release 0.1.150，conversation 19 / message 211）：模型改用 XML 形态
 * 把工具调用写进正文（`<system>…</system>` + `<run_shell>{…}</run_shell>`）；旧实现只认
 * DSML，原文落库，用户看到原始标记，且该轮没有工具被执行（空跑）。
 *
 * 这里在落库/展示前把标记及其 JSON 负载删掉；**只删白名单里的工具/编排标签**，
 * 普通 HTML/XML 代码（`<div>`、`<LinearLayout>`、用户要的 XML 片段）不受影响。
 * 只影响展示文本，不碰真正的 toolCalls。
 */
object ToolMarkupSanitizer {

    // ---------------- DSML（2026-11-05，保持原行为） ----------------

    private val DSML_START_TAG = Regex("<[|｜]{2}\\s*DSML\\s*[|｜]{2}[^>\\n]*>", RegexOption.IGNORE_CASE)
    private val DSML_LEFTOVER_TAG = Regex("<\\/?[|｜]{2}\\s*DSML\\s*[|｜]{2}[^>\\n]*>", RegexOption.IGNORE_CASE)

    // ---------------- XML 工具调用正文（2026-11-08） ----------------

    /** 已知工具名白名单：只删这些标签，避免误伤普通 HTML/XML。 */
    private val TOOL_TAGS = listOf(
        "run_shell", "read_file", "write_file", "edit_file", "list_dir", "search_files",
        "web_search", "web_fetch", "dump_screen", "tap", "swipe", "input_text", "press_key",
        "screenshot", "open_app", "use_tools", "use_skill", "todo_write", "plan", "ask_user",
        "present", "repo_map", "search_code", "apply_patch", "download_file", "preview_html",
        "browser_open", "mcp_call", "mcp_list_tools", "spawn_agent", "spawn_agents",
        "apply_draft", "schedule",
    ).joinToString("|")

    /** 弱模型常见的外层包装标签（可带属性，如 `<invoke name="run_shell">`）。 */
    private val WRAPPER_TAGS = "function_calls|tool_call|invoke"

    /** `<system>…</system>`：模型泄漏内部提示/系统消息（保留正文其它内容）。 */
    private val SYSTEM_BLOCK = Regex(
        "<\\s*system\\s*>.*?</\\s*system\\s*>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    /** 外层包装块：`<function_calls>…</function_calls>`、`<invoke name="x">…</invoke>` 等。 */
    private val WRAPPER_BLOCK = Regex(
        "<\\s*($WRAPPER_TAGS)(?=[\\s/>])[^>]*>.*?</\\s*\\1\\s*>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    /** 成对 XML 工具块：`<run_shell>…</run_shell>`（非贪婪、跨行）。 */
    private val TOOL_BLOCK = Regex(
        "<\\s*($TOOL_TAGS)\\s*>.*?</\\s*\\1\\s*>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    /** 孤儿开头标签 + JSON 负载：从该标签一直删到文末，避免残留 JSON。 */
    private val ORPHAN_TOOL_JSON = Regex(
        "<\\s*(?:$TOOL_TAGS|$WRAPPER_TAGS)(?=[\\s/>])[^>\\n]*>\\s*\\{.*$",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    /** 兜底：删掉残余的白名单标签本身（例如只漏了 `</run_shell>`，或 `<system>` 没闭合）。 */
    private val LEFTOVER_XML_TAG = Regex(
        "</?\\s*(?:$TOOL_TAGS|$WRAPPER_TAGS|system)(?=[\\s/>])[^>\\n]*>",
        RegexOption.IGNORE_CASE,
    )

    /**
     * 文本里是否存在白名单闭合标签：成对块正则只在有时才跑。
     * 否则长文本里反复出现 `<plan>` 这类开口标签却没有闭合时，*.?* 会退化成 O(n²)
     * （实测 30,000 个 `<plan>` ≈ 20s 卡住；有闭合才扫是线性）。
     */
    private val ANY_CLOSING_TAG = Regex(
        "</\\s*(?:$TOOL_TAGS|$WRAPPER_TAGS|system)\\s*>",
        RegexOption.IGNORE_CASE,
    )

    fun strip(raw: String): String {
        var out = stripDsml(raw)
        if (ANY_CLOSING_TAG.containsMatchIn(out)) {
            out = SYSTEM_BLOCK.replace(out, "")
            out = WRAPPER_BLOCK.replace(out, "")
            out = TOOL_BLOCK.replace(out, "")
        }
        out = ORPHAN_TOOL_JSON.replace(out, "")
        out = LEFTOVER_XML_TAG.replace(out, "")
        return tidy(out)
    }

    /** 2026-11-05 DSML 清理：保留原有「开始标记 ~ 下一个开始标记/结尾」的负载删除策略。 */
    private fun stripDsml(raw: String): String {
        if (!raw.contains("DSML", ignoreCase = true)) return raw
        var out = raw
        while (true) {
            val start = DSML_START_TAG.find(out) ?: break
            val next = DSML_START_TAG.find(out, start.range.last + 1)
            val end = next?.range?.first ?: out.length
            out = out.removeRange(start.range.first, end)
        }
        return DSML_LEFTOVER_TAG.replace(out, "")
    }

    /** 收尾：统一换行、trim、最多保留一个空行；纯空白返回空串。 */
    private fun tidy(text: String): String {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val kept = ArrayList<String>(normalized.length / 24 + 1)
        var pendingBlank = false
        for (line in normalized.split('\n')) {
            if (line.isBlank()) {
                pendingBlank = true
            } else {
                if (pendingBlank && kept.isNotEmpty()) kept.add("")
                pendingBlank = false
                kept.add(line)
            }
        }
        return kept.joinToString("\n").trim()
    }
}
