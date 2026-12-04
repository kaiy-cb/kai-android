package com.mobileagent.frida

/**
 * Frida 结构化输出约定：模板里用 `kai("event", data)` 打印一行：
 *
 *     [KAI] {"tpl":"java-hook","event":"call","data":{...}}
 *
 * 为什么：只靠 console.log 的自由文本，证据链/报告/回归测试都没法自动处理。
 * 统一前缀 + JSON 后，frida_run 可以把它抽出来落成 hooks.jsonl，报告里直接统计命中。
 */
object FridaOutput {

    const val PREFIX = "[KAI] "

    /**
     * self_test 用的样例输出。
     *
     * 2026-10-31 真机自检发现：这里写成 Kotlin **raw string**（"""...\n..."""）时，
     * \n 是字面量而不是换行，[KAI] 不在行首 → extract() 永远返回 0 条，
     * self_test 因此**每次都误报 FAIL**。改成普通字符串（真实换行），并集中到这里由单测锁住。
     */
    const val SELF_TEST_SAMPLE = "[java] log\n[KAI] {\"tpl\":\"self\",\"event\":\"ok\"}"

    /** 从整段 stdout 里抽出所有合法结构化事件（保持原始顺序，非法 JSON 丢弃）。 */
    fun extract(output: String): List<String> = output.lineSequence()
        .map { it.trim() }
        .filter { it.startsWith(PREFIX) }
        .map { it.removePrefix(PREFIX).trim() }
        .filter { line ->
            line.startsWith("{") && line.endsWith("}") && runCatching {
                kotlinx.serialization.json.Json.parseToJsonElement(line)
            }.isSuccess
        }
        .toList()

    fun toJsonl(events: List<String>): String = events.joinToString("\n")

    /** 给报告/工具返回用的一句话摘要。 */
    fun summary(events: List<String>): String {
        if (events.isEmpty()) return "结构化事件：0 条（模板里用 kai() 输出才会被统计）"
        val templates = events.mapNotNull { line ->
            runCatching {
                val o = kotlinx.serialization.json.Json.parseToJsonElement(line) as? kotlinx.serialization.json.JsonObject
                (o?.get("tpl") as? kotlinx.serialization.json.JsonPrimitive)?.content
            }.getOrNull()
        }.filter { it.isNotBlank() }.groupingBy { it }.eachCount()
        val byTpl = templates.entries.joinToString("、") { "${it.key}×${it.value}" }
        return "结构化事件：${events.size} 条" + if (byTpl.isNotBlank()) "（$byTpl）" else ""
    }

    /**
     * 已知问题识别（2026-11-16 真机验收挖出）：对两类高频报错给出可操作解法，
     * 让模型/用户不用每次现场排查。
     * ① `idund did not start listening`：CLI 与 frida-server **版本不配套**（真机：17.26 CLI ↔ 17.9 server）；
     * ② `Java is not defined`：Frida 17+ 移除了内置 Java bridge，Java 系脚本需要 16.x server
     *    或自带 frida-java-bridge 的编译脚本。
     */
    fun knownIssueHints(output: String): String = buildString {
        if (output.contains("idund did not start listening")) {
            appendLine("⚠️ 已知问题：frida CLI 与 ${FridaCommands.serverBase()} 版本不配套。")
            appendLine("   解法：先 `frida_deploy mode=status` 看 server 版本，再在内置 Linux 里装配套 CLI：")
            appendLine("   run_shell env=linux 执行 pip3 install --break-system-packages \"frida==<server版本>\" \"frida-tools\"")
        }
        if (output.contains("Java is not defined")) {
            appendLine("⚠️ 已知问题：Frida 17+ 移除了内置 Java bridge，Java 系脚本会报这个错。")
            appendLine("   解法：改用 16.x 的 ${FridaCommands.serverBase()}（frida_deploy version=16.x 部署），或写 native hook（不依赖 Java bridge）。")
        }
        if (output.contains("unrecognized arguments: --no-pause")) {
            appendLine("⚠️ 已知问题：旧版 frida CLI 不支持 --no-pause 参数。")
            appendLine("   解法：spawn 命令去掉该参数重跑（工具已不再默认附加）。")
        }
    }.trim()
}
