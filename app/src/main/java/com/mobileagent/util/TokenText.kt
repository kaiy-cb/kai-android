package com.mobileagent.util

/**
 * 数字展示：上下文窗口这类大数加千分位。
 *
 * 2026-11-08 用户真机反馈：模型列表显示「上下文 1048576」、高级设置显示「当前生效 131072」，
 * 两串裸数字看起来像"对不上"。加千分位后（1,048,576 / 131,072）更易读，也便于和"声明值 /
 * 实际生效值"的标签一起理解；纯展示，不改变任何窗口计算。
 */
object TokenText {
    fun format(tokens: Int): String {
        if (tokens <= 0) return tokens.toString()
        val raw = tokens.toString()
        val sb = StringBuilder(raw.length + raw.length / 3)
        for ((index, ch) in raw.withIndex()) {
            if (index > 0 && (raw.length - index) % 3 == 0) sb.append(',')
            sb.append(ch)
        }
        return sb.toString()
    }
}
