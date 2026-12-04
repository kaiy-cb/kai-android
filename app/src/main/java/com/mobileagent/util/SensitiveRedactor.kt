package com.mobileagent.util

/**
 * 敏感数据脱敏（落盘/审计/云同步前的最后一道过滤）。
 *
 * 背景：工具参数与输出会被**持久化**（会话消息、审计日志、云同步上传）。
 * 模型经常把用户密码、API Key、Bearer Token 写进命令或输入框，
 * 一旦原样落库，就等于把凭据长期留在手机上、还可能被同步到云端。
 *
 * 原则：
 * - 识别的是**常见凭据形态**（各类 token 前缀、认证头、password/api_key 赋值、JWT），
 *   宁可漏（保留可读性）也不把普通文本大面积打码；
 * - 只在**写库/写日志**前替换；内存里的当轮上下文保留原文——模型不会因为
 *   "它自己刚打过的字被换成占位符"而看不懂当前这一步；
 * - 这是兜底，不是保密承诺：真正的保密靠密钥本身不进模型上下文。
 */
object SensitiveRedactor {

    const val MASK = "[已脱敏]"

    private data class Rule(val regex: Regex, val replace: (MatchResult) -> String)

    private val rules: List<Rule> = listOf(
        // OpenAI / Anthropic / 兼容站常见 key：sk-、sk-ant-、sk-proj-…
        Rule(Regex("""\bsk-[A-Za-z0-9_\-]{12,}""")) { MASK },
        // Authorization: Bearer xxx / token 头
        Rule(Regex("""(?i)\bbearer\s+[A-Za-z0-9._\-]{12,}""")) { "Bearer " + MASK },
        // 供应商报错里的半遮罩 Key：`Your api key: ****107a is invalid`
        Rule(
            Regex("""(?i)\b(?:your\s+)?api[\s_-]?key\b\s*[:=]?\s*\*{2,}[A-Za-z0-9]{2,10}"""),
        ) { "API Key " + MASK },
        // 供应商报错里的 request id（排障用，但不该出现在用户聊天记录里）
        Rule(
            Regex("""(?i)\[?\b(?:x[-_])?request[-_]?id\b\s*[:=]\s*[A-Za-z0-9._\-]{6,}\]?"""),
        ) { "request_id " + MASK },
        // password / passwd / pwd / api_key / apikey / access_token / secret 赋值：
        // 保留字段名（含 JSON 引号）、只换值，便于排查"是什么被脱敏了"
        Rule(
            Regex(
                """(?i)(["']?(?:password|passwd|pwd|api[_-]?key|apikey|access[_-]?token|secret|client[_-]?secret)["']?\s*[:=]\s*)["']?[^\s"',;}\]]{4,}""",
            ),
        ) { m -> m.groupValues[1] + MASK },
        // AWS Access Key ID
        Rule(Regex("""\bAKIA[0-9A-Z]{16}\b""")) { MASK },
        // GitHub token
        Rule(Regex("""\bgh[pousr]_[A-Za-z0-9]{20,}\b""")) { MASK },
        // Google API key
        Rule(Regex("""\bAIza[0-9A-Za-z_\-]{30,}\b""")) { MASK },
        // JWT（三段点分）
        Rule(Regex("""\beyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\b""")) { MASK },
        // 私钥块头
        Rule(Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----""")) { "-----BEGIN PRIVATE KEY $MASK-----" },
    )

    /** 对任意文本做脱敏；null/空原样返回。 */
    fun redact(text: String?): String? {
        val input = text ?: return null
        if (input.isEmpty()) return input
        var s: String = input
        rules.forEach { rule ->
            s = rule.regex.replace(s) { m -> rule.replace(m) }
        }
        return s
    }

    /** 工具参数（JSON 字符串）脱敏。 */
    fun redactArguments(argumentsJson: String?): String = redact(argumentsJson).orEmpty()

    /** 工具输出/结果脱敏。 */
    fun redactOutput(output: String?): String = redact(output).orEmpty()
}
