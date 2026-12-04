package com.mobileagent.util

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 操作审计：**App 自己执行的每个工具调用都留一条账**。
 *
 * 为什么必须有（真实事故）：用户让它"查一下有没有病毒"，它把面具（Magisk）停用了、root 没了。
 * 事后**居然查不到它执行过什么** —— 会话消息里的工具输出会被截断、删会话就没了。
 * 出了事能复盘，是"敢用"的前提。
 *
 * 设计取舍：
 * - **独立于会话**：删会话不影响这份账（不然等于没有）；
 * - **append-only 文本文件**：不引数据库、不用迁移（Room 加表要配 MIGRATION_4_5，
 *   改动风险比审计本身大）；纯追加、只读不写回；
 * - **只记"够复盘"的信息**：时间 / 工具名 / 参数摘要 / 结果成败 / 耗时。
 *   参数可能含 Key 或用户数据，所以**做长度截断并按 key 过滤敏感字段**；
 * - **按大小滚动**：超过 [MAX_BYTES] 只保留后半段（不然手机里会越堆越大）。
 */
object AuditLog {

    private const val DIR = "audit"
    private const val FILE = "tools.log"
    private const val MAX_BYTES = 512 * 1024

    /** 参数里出现这些字段名时，值替换成 ***（避免把 Key/密码写进日志）。 */
    private val SENSITIVE_KEYS = listOf(
        "api_key", "apikey", "api-key", "key", "token", "secret", "password", "passwd",
        "authorization", "auth", "cookie", "credential",
    )

    private fun file(context: Context): File {
        val dir = File(context.filesDir, DIR).also { runCatching { it.mkdirs() } }
        return File(dir, FILE)
    }

    /**
     * 追加一条记录（**同步写**：调用点在工具执行路径上，必须写完再返回）。
     * 任何异常都吞掉——审计失败绝不能影响工具执行本身。
     */
    fun record(
        context: Context,
        toolName: String,
        argumentsJson: String,
        ok: Boolean,
        resultPreview: String,
        elapsedMs: Long,
        conversationId: Long? = null,
    ) {
        runCatching {
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val line = buildString {
                append(stamp).append('\t')
                append(toolName).append('\t')
                append(if (ok) "OK" else "FAIL").append('\t')
                append(elapsedMs).append("ms").append('\t')
                if (conversationId != null) append("conv=").append(conversationId).append('\t')
                append("args=").append(redact(argumentsJson)).append('\t')
                append("out=").append(oneLine(redact(resultPreview)).take(200))
                append('\n')
            }
            val f = file(context)
            f.appendText(line)
            rollIfTooBig(f)
        }
    }

    /** 读最近的记录（设置页展示复盘用；倒序返回最近 [limit] 条）。 */
    fun recent(context: Context, limit: Int = 200): List<String> =
        runCatching {
            val f = file(context)
            if (!f.isFile) emptyList()
            else f.readLines().filter { it.isNotBlank() }.takeLast(limit).reversed()
        }.getOrDefault(emptyList())

    fun clear(context: Context) {
        runCatching { file(context).delete() }
    }

    /** 文件超过上限就只留后半段（简单的滚动策略，不做多文件轮转）。 */
    private fun rollIfTooBig(f: File) {
        if (f.length() <= MAX_BYTES) return
        val keep = f.readLines().takeLast(2000)
        f.writeText(keep.joinToString("\n") + "\n")
    }

    /** 参数脱敏 + 截断：含敏感 key 的值打码，再叠加通用凭据形态脱敏，整体最长 300 字符。 */
    internal fun redact(argumentsJson: String): String {
        var s = argumentsJson
        for (k in SENSITIVE_KEYS) {
            // 形如 "api_key":"xxx" 或 api_key=xxx
            s = Regex("(?i)(\"?" + Regex.escape(k) + "\"?\\s*[:=]\\s*\"?)([^\",}\\s]{4,})")
                .replace(s) { m -> m.groupValues[1] + "***" }
        }
        s = SensitiveRedactor.redact(s).orEmpty()
        return oneLine(s).take(300)
    }

    private fun oneLine(s: String): String = s.replace('\n', ' ').replace('\r', ' ').trim()
}
