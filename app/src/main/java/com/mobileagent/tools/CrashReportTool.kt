package com.mobileagent.tools

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * 崩溃取证工具：目标 App/游戏闪退时，一次抓齐 exit-info、crash log、tombstone。
 *
 * 为什么需要：注入/修改后目标闪退，如果只看到"没了"而不看 native 崩溃栈，
 * 只能盲猜 hook 偏移/GL 状态；有 signal + backtrace 才能定位。需要 root。
 */
@Singleton
class CrashReportTool @Inject constructor(
    @ApplicationContext private val context: Context,
) : AgentTool {
    override val name = "crash_report"

    override val description =
        "收集目标 App 的崩溃证据（logcat/tombstone）。"

    override val parameters = schemaObject(
        properties = mapOf("package" to prop("string")),
        required = listOf("package"),
    )

    override suspend fun execute(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val pkg = args.str("package")?.trim().orEmpty()
        if (pkg.isBlank()) return@withContext ToolResult.error("缺少 package 参数")
        // 包名会拼进 root shell 命令；只允许字母/数字/下划线/点（禁止 shell 元字符）
        if (!com.mobileagent.util.PackageNames.isSafe(pkg)) {
            return@withContext ToolResult.error("包名不合法（只允许字母、数字、下划线、点）")
        }
        fun run(cmd: String): String = runCatching {
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor(20, TimeUnit.SECONDS)
            out
        }.getOrElse { "执行失败：${it.message}" }
        val parts = listOf(
            "### exit-info" to run("dumpsys activity exit-info $pkg 2>&1 | head -80"),
            "### crash log" to run("logcat -b crash -d -t 500 2>&1 | grep -iE \"$pkg|FATAL|signal|DEBUG\" | tail -120"),
            "### tombstones" to run("f=\$(ls -t /data/tombstones/tombstone_* 2>/dev/null | head -1); " +
                "if [ -n \"\$f\" ]; then echo \"file=\$f\"; tail -c 24000 \"\$f\"; else echo no_tombstone; fi"),
        )
        val text = parts.joinToString("\n\n") { (title, body) -> title + "\n" + body.trim() }.take(24000)
        ToolResult.ok(text.ifBlank { "没有采集到崩溃信息（可能没 root / 日志被清 / 不是崩溃）" })
    }
}
