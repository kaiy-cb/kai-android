package com.mobileagent.terminal

/**
 * 持久终端会话的协议小工具（纯逻辑，可单测）。
 *
 * 为什么需要"完成标记"：shell 是流式的，"命令跑完"没有天然信号。
 * 做法：把命令和一个 `echo __KAI_DONE_<token>__$?` 一起送进去——
 * 命令结束时 shell 才会打印标记，标记里带退出码；模型/UI 只看标记前的输出。
 * 阻塞型命令（top/read/长编译）永远等不到标记时由超时兜底，如实说明"可能仍在运行"。
 */
object TerminalProtocol {

    /** 输出缓冲上限（字符），超出从头部裁剪，避免常驻进程把内存吃满。 */
    const val MAX_BUFFER_CHARS = 200_000

    fun newToken(): String = "K" + java.lang.Long.toHexString(System.nanoTime()) + "_"

    fun marker(token: String): String = "__KAI_DONE_${token}__"

    /** 送进 shell 的完整输入：命令 + 换行 + 完成标记。 */
    fun wrapCommand(command: String, token: String): String =
        command.trimEnd('\n') + "\n" + "echo " + marker(token) + "$?" + "\n"

    data class RunResult(val output: String, val exitCode: Int?, val completed: Boolean) {
        val ok: Boolean get() = completed && exitCode == 0
    }

    /**
     * 从会话原始输出里切出"本次命令的输出"：
     * - 找到 `__KAI_DONE_<token>__<exit>` 即视为完成，退出码为后面的数字；
     * - 没找到（超时/阻塞）则 completed=false，输出原样返回。
     */
    fun extract(raw: String, token: String): RunResult {
        val marker = marker(token)
        val idx = raw.indexOf(marker)
        if (idx < 0) return RunResult(raw.trimEnd('\n'), null, completed = false)
        val before = raw.substring(0, idx)
        val afterMarker = raw.substring(idx + marker.length)
        // 标记后紧跟退出码（同一行），例如 __KAI_DONE_Kx__0
        val digits = afterMarker.takeWhile { it.isDigit() }
        val exit = digits.toIntOrNull()
        return RunResult(before.trimEnd('\n'), exit, completed = exit != null)
    }

    /** 环形裁剪：保留末尾 [max] 字符。 */
    fun trimBuffer(text: String, max: Int = MAX_BUFFER_CHARS): String =
        if (text.length <= max) text else text.substring(text.length - max)

    /** 取末尾 N 行（terminal_read 用）。 */
    fun tailLines(text: String, lines: Int): String {
        if (lines <= 0) return ""
        val all = text.lines()
        return all.takeLast(lines.coerceAtMost(all.size)).joinToString("\n")
    }
}
