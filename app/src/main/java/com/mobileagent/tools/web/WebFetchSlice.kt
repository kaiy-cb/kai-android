package com.mobileagent.tools.web

/**
 * web_fetch 的长内容分段读取（2026-11-04 用户反馈：抓长网页/JSON 被截断，担心丢关键信息）。
 *
 * 以前只有 max_chars 一刀切，模型想看后面必须重抓整页再自己猜位置；现在支持 offset 分页：
 * 返回这一段 + "还有多少字未读 + 下次 offset"，模型可以按需把长内容读全，而不是被截断。
 */
object WebFetchSlice {

    data class Part(
        val text: String,
        val offset: Int,
        val total: Int,
        /** 下一次该传的 offset；null = 已经读完。 */
        val nextOffset: Int?,
    )

    fun slice(
        text: String,
        offset: Int = 0,
        maxChars: Int = 6000,
    ): Part {
        val safeOffset = offset.coerceIn(0, text.length)
        val safeMax = maxChars.coerceAtLeast(1)
        val end = (safeOffset + safeMax).coerceAtMost(text.length)
        return Part(
            text = text.substring(safeOffset, end),
            offset = safeOffset,
            total = text.length,
            nextOffset = end.takeIf { it < text.length },
        )
    }
}
