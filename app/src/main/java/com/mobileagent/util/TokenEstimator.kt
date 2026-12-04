package com.mobileagent.util

import com.mobileagent.llm.LlmMessage

/** 粗略 token 估算：CJK 字符约 1 token/字，ASCII 约 4 字符/token。用于展示与压缩阈值判断。 */
object TokenEstimator {

    /** 估算一组消息的总 token（含每条消息的固定开销与图片）。 */
    fun estimateMessages(messages: List<LlmMessage>): Int = messages.sumOf { m ->
        4 + estimate(m.content ?: "") + m.toolCalls.sumOf { estimate(it.arguments) + 8 } +
            // 图片按 ~1500 token/张估（口径与 HistoryWindow 一致）：不估就会低估到撞 400
            m.imagesBase64.size * 1_500
    }

    fun estimate(text: String): Int {
        if (text.isEmpty()) return 0
        var cjk = 0
        var other = 0
        for (ch in text) {
            if (isCjk(ch)) cjk++ else other++
        }
        return cjk + (other + 3) / 4
    }

    private fun isCjk(ch: Char): Boolean {
        val code = ch.code
        return (code in 0x4E00..0x9FFF) ||   // 基本汉字
            (code in 0x3400..0x4DBF) ||      // 扩展 A
            (code in 0x3000..0x303F) ||      // CJK 标点
            (code in 0xFF00..0xFFEF) ||      // 全角字符
            (code in 0x3040..0x30FF)         // 日文假名
    }
}
