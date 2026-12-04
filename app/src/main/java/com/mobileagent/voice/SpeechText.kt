package com.mobileagent.voice

/**
 * 把 Markdown 回答变成"适合念出来"的文本（纯逻辑，可单测）。
 *
 * 为什么需要它：直接朗读原文会把 `**`、```、表格竖线、链接 URL 一起念出来，
 * 听感极差；而 TTS 引擎对超长文本还会截断。这里做两件事：
 * 1. 清理 Markdown 噪音（保留语义：代码块读成"代码块，N 行"）；
 * 2. 按句子切成不超过 [MAX_CHUNK] 的片段，交给 TTS 逐段播报。
 */
object SpeechText {

    /** 单段上限：Android TTS 对单次 speak 的文本长度有限制，留足余量。 */
    const val MAX_CHUNK = 600

    /**
     * 清理 Markdown。规则刻意保守：只去掉"念出来会奇怪"的符号，不改写内容。
     */
    fun cleanup(markdown: String): String {
        if (markdown.isBlank()) return ""
        var s = markdown

        // 代码块：整体替换成一句说明（行数对听者有意义，代码本身念出来没意义）
        s = Regex("```[a-zA-Z0-9_+\\-]*\\n([\\s\\S]*?)```").replace(s) { m ->
            val lines = m.groupValues[1].lines().count { it.isNotBlank() }
            "（代码块，$lines 行）"
        }
        // 行内代码：去掉反引号，保留内容（函数名/参数名念出来是需要的）
        s = s.replace(Regex("`([^`]*)`"), "$1")
        // 图片：只保留替代文字
        s = s.replace(Regex("!\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
        // 链接：[文字](url) → 文字（不念 URL）
        s = s.replace(Regex("\\[([^\\]]+)\\]\\([^)]*\\)"), "$1")
        // 裸 URL 不念
        s = s.replace(Regex("https?://\\S+"), "")
        // 标题 / 引用 / 列表符号
        s = s.replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
        s = s.replace(Regex("(?m)^\\s*>\\s?"), "")
        s = s.replace(Regex("(?m)^\\s*[-*+]\\s+"), "")
        s = s.replace(Regex("(?m)^\\s*\\d+[.)]\\s+"), "")
        // 粗体/斜体/删除线：只去掉**包裹用的**标记。
        // 不能简单删所有下划线——`run_shell` 这类标识符里的下划线要保留（念出来才分得清）。
        s = s.replace(Regex("\\*\\*([^*\\n]+)\\*\\*"), "$1")
        s = s.replace(Regex("__([^_\\n]+)__"), "$1")
        s = s.replace(Regex("~~([^~\\n]+)~~"), "$1")
        s = s.replace(Regex("(?<![A-Za-z0-9*])\\*([^*\\n]+)\\*(?![A-Za-z0-9*])"), "$1")
        s = s.replace(Regex("(?<![A-Za-z0-9_])_([^_\\n]+)_(?![A-Za-z0-9_])"), "$1")
        // 表格：去掉分隔行，竖线换成停顿
        s = s.replace(Regex("(?m)^\\s*\\|?\\s*:?-{2,}.*$"), "")
        s = s.replace("|", "，")
        // HTML 标签（模型偶尔会输出 <br> 之类）
        s = s.replace(Regex("<[^>]{1,80}>"), " ")
        // 多余空行与空格
        s = s.replace(Regex("[ \\t]+"), " ")
        s = s.replace(Regex("\\n{2,}"), "\n")
        return s.trim()
    }

    /**
     * 按句子切成片段，每段不超过 [maxChars]。
     *
     * 切点优先级：句号/问号/感叹号/分号/换行。实在找不到就硬切（避免单段过长被引擎截断）。
     */
    fun chunk(text: String, maxChars: Int = MAX_CHUNK): List<String> {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return emptyList()
        val limit = maxChars.coerceAtLeast(20)
        val out = ArrayList<String>()
        val sentenceEnds = setOf('。', '！', '？', '；', '.', '!', '?', ';', '\n')

        var start = 0
        while (start < cleaned.length) {
            val hardEnd = minOf(start + limit, cleaned.length)
            if (hardEnd == cleaned.length) {
                out.add(cleaned.substring(start).trim())
                break
            }
            // 在窗口内从后往前找句末，优先切在句子边界
            var cut = -1
            for (i in hardEnd - 1 downTo start + (limit / 2)) {
                if (cleaned[i] in sentenceEnds) {
                    cut = i + 1
                    break
                }
            }
            if (cut <= start) cut = hardEnd
            val piece = cleaned.substring(start, cut).trim()
            if (piece.isNotEmpty()) out.add(piece)
            start = cut
        }
        return out
    }

    /** 一步到位：清理 + 切段（UI 只需要这一个入口）。 */
    fun prepare(markdown: String, maxChars: Int = MAX_CHUNK): List<String> =
        chunk(cleanup(markdown), maxChars)
}
