package com.mobileagent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * ask_user 参数的容错清洗（纯逻辑，可单测）。
 *
 * 真机踩坑（0.1.11 修复）：模型会把选项写成 DSML 标记直接塞进 question：
 *
 *     <｜｜DSML｜｜ calls>
 *     <｜｜DSML｜｜ invoke name="options" string="false">[{"label":"…","description":"…"}]
 *
 * 客户端原样显示 → 用户看到一串原始标记，而且 options 参数是空的、没有可点的选项。
 * 这里在进闸门前做两件事：
 * 1. 从 question 里抽出内嵌的 options（兼容 ASCII 双竖线 `||` 与全角 `｜｜`）；
 * 2. 把 DSML 标记及负载从要展示的文字里删掉。
 * 显式传入的 options 优先；抽不出就保持空列表（用户仍可自由输入）。
 */
object AskUserSanitizer {

    data class Result(
        val question: String,
        val options: List<QuestionGate.Option>,
    )

    /** DSML 标记开头：`<||DSML||` 或 `<｜｜DSML｜｜`（大小写不敏感）。 */
    private val MARKER = Regex("<[|｜]{2}\\s*DSML\\s*[|｜]{2}", RegexOption.IGNORE_CASE)
    private val INVOKE_NAME = Regex("""invoke\s+name\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val LEFTOVER_TAG = Regex("<\\/?[|｜]{2}\\s*DSML\\s*[|｜]{2}[^>\\n]*>", RegexOption.IGNORE_CASE)

    fun sanitize(rawQuestion: String, explicitOptions: List<QuestionGate.Option>): Result {
        val recovered = ArrayList<QuestionGate.Option>()
        val removals = ArrayList<IntRange>()

        var from = 0
        while (from < rawQuestion.length) {
            val marker = MARKER.find(rawQuestion, from) ?: break
            val tagStart = marker.range.first
            val tagEnd = rawQuestion.indexOf('>', marker.range.last + 1)
            if (tagEnd < 0) {
                removals += tagStart until rawQuestion.length
                break
            }
            val tag = rawQuestion.substring(tagStart, tagEnd + 1)
            var payloadStart = tagEnd + 1
            while (payloadStart < rawQuestion.length && rawQuestion[payloadStart].isWhitespace()) payloadStart++
            var payloadEnd = payloadStart
            if (payloadStart < rawQuestion.length &&
                (rawQuestion[payloadStart] == '[' || rawQuestion[payloadStart] == '{')
            ) {
                payloadEnd = jsonEnd(rawQuestion, payloadStart) ?: run {
                    // 畸形负载：至少把它到行尾一起删掉，别把半截 JSON 留给用户看
                    val newline = rawQuestion.indexOf('\n', payloadStart)
                    if (newline >= 0) newline else rawQuestion.length
                }
            }
            val name = INVOKE_NAME.find(tag)?.groupValues?.getOrNull(1).orEmpty()
            if (name.isNotEmpty()) {
                if (name.equals("options", ignoreCase = true) && payloadEnd > payloadStart) {
                    recovered += parseOptions(rawQuestion.substring(payloadStart, payloadEnd))
                }
                removals += tagStart until payloadEnd
            } else {
                removals += tagStart..tagEnd
            }
            from = maxOf(payloadEnd, tagEnd + 1)
        }

        val cleaned = removeRanges(rawQuestion, removals)
            .let { LEFTOVER_TAG.replace(it, "") }
            // 2026-11-01 真机：模型偶发输出损坏的 UTF-8 字符（U+FFFD 替换符），
            // 例如“无广\uFFFD\uFFFD无权限”。这里直接清掉，不让用户看到问号方块。
            .replace("\uFFFD", "")
            .trim()

        val options = (if (explicitOptions.isNotEmpty()) {
            explicitOptions
        } else {
            recovered.distinctBy { it.label }.take(4)
        }).map { cleanOption(it) }
            // 清洗可能把整段坏字符清成空串，或让两个选项变成同名 → 过滤空选项、去重。
            .filter { it.label.isNotBlank() }
            .distinctBy { it.label }
        return Result(question = cleaned, options = options)
    }

    /**
     * 解析新版 `questions` 数组（一次问 2-3 题，逐题呈现）。
     *
     * 2026-11-01 审计 P1：上一轮只给旧的单问题路径接了 U+FFFD/DSML 清洗，`questions`
     * 数组路径把模型输出原样交给界面 —— 多问题时用户仍会看到 `无广\uFFFD\uFFFD无权限`
     * 这类坏字符。这里把清洗收进纯函数，两条路径共用同一口径；同时补上
     * "清洗后空 label 丢弃、同名选项去重"（旧实现只在清洗前过滤，会漏）。
     */
    fun parseQuestions(array: JsonArray): List<QuestionGate.Question> = array.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val title = cleanDisplay((obj["title"] as? JsonPrimitive)?.content)
        if (title.isBlank()) return@mapNotNull null
        val options = (obj["options"] as? JsonArray)?.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val label = cleanDisplay((o["label"] as? JsonPrimitive)?.content)
            if (label.isBlank()) return@mapNotNull null
            QuestionGate.Option(label, cleanDisplay((o["description"] as? JsonPrimitive)?.content))
        }.orEmpty().distinctBy { it.label }.take(4)
        val multiple = (obj["multiple"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
        val defaultLabel = cleanDisplay((obj["default"] as? JsonPrimitive)?.content)
            .takeIf { it.isNotBlank() }
        QuestionGate.Question(title, options, multiple, defaultLabel)
    }.take(3)

    /** 展示文案清洗（供多问题数组的每个字段复用）：DSML 标记/负载 + U+FFFD 一并清掉。 */
    fun cleanDisplay(raw: String?): String = sanitize(raw.orEmpty(), emptyList()).question

    /** 选项文案同样清掉损坏字符（模型可能在任意字段里输出 U+FFFD）。 */
    private fun cleanOption(option: QuestionGate.Option): QuestionGate.Option =
        QuestionGate.Option(
            label = option.label.replace("\uFFFD", "").trim(),
            description = option.description.replace("\uFFFD", "").trim(),
        )

    private fun removeRanges(text: String, ranges: List<IntRange>): String {
        if (ranges.isEmpty()) return text
        val sb = StringBuilder(text.length)
        var cursor = 0
        ranges.sortedBy { it.first }.forEach { r ->
            if (r.first > cursor) sb.append(text, cursor, r.first)
            cursor = maxOf(cursor, r.last + 1)
        }
        if (cursor < text.length) sb.append(text, cursor, text.length)
        return sb.toString()
    }

    /** 从 [start] 处的 `[`/`{` 开始找配对的右括号；找不到返回 null。 */
    private fun jsonEnd(text: String, start: Int): Int? {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val ch = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '[', '{' -> depth++
                ']', '}' -> {
                    depth--
                    if (depth == 0) return i + 1
                }
            }
        }
        return null
    }

    private fun parseOptions(json: String): List<QuestionGate.Option> = runCatching {
        val root = Json.parseToJsonElement(json)
        val array = root as? JsonArray ?: return@runCatching emptyList()
        array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val label = (obj["label"] as? JsonPrimitive)?.content?.trim().orEmpty()
            if (label.isEmpty()) return@mapNotNull null
            val desc = (obj["description"] as? JsonPrimitive)?.content?.trim().orEmpty()
            QuestionGate.Option(label, desc)
        }
    }.getOrDefault(emptyList())
}
