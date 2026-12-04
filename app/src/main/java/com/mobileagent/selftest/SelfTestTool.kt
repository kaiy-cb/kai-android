package com.mobileagent.selftest

import android.content.Context
import com.mobileagent.cases.CaseEvidence
import com.mobileagent.cases.CaseStore
import com.mobileagent.execution.LinuxEnv
import com.mobileagent.execution.ShellExecutor
import com.mobileagent.frida.FridaOutput
import com.mobileagent.frida.FridaTemplates
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.apk.PackerDetect
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.zip.ZipFile
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject

/**
 * 内置自检：一条命令验证"这次更新加的东西真的能工作"。
 *
 * 为什么（用户真实问题）：每次更新后只有单元测试/冷启动，用户看不到"新功能到底跑没跑通"。
 * 这个工具在真机上把关键链路各跑一遍（案件工作区读写/报告、APK 加固识别、Frida 模板与
 * 结构化解析、内置 Linux/frida 环境），给出 PASS/FAIL 清单——以后每次更新都能复验。
 */
@Singleton
class SelfTestTool @Inject constructor(
    @ApplicationContext private val context: Context,
    private val cases: CaseStore,
    private val shell: ShellExecutor,
) : AgentTool {

    override val name = "self_test"
    override val description = "运行内置端到端自检（案件/Frida/构建环境），返回 PASS/FAIL"
    override val parameters = com.mobileagent.tools.schemaObject()

    private data class Check(val name: String, val ok: Boolean, val detail: String)

    override suspend fun execute(args: JsonObject): ToolResult {
        val checks = mutableListOf<Check>()

        // 1) 案件工作区完整回环（建→证据→报告→清理）
        var testCaseId: String? = null
        val previousCaseId = cases.currentRawId() // 审计 P0：自检不能清掉用户正在做的案件
        try {
            val meta = cases.start("自检-${System.currentTimeMillis()}", "general", "self_test")
            testCaseId = meta.id
            cases.append(CaseEvidence(System.currentTimeMillis(), "note", "自检证据", "这是 self_test 写入的测试证据"))
            val pair = cases.finish("自检：验证报告链路", "报告渲染与落盘正常", "低")
            val ok = pair != null && pair.first.isFile && pair.second.contains("# 自检")
            checks += Check("案件工作区/证据链/报告", ok, if (ok) "report.md 已生成（${pair!!.first.length()} B）" else "报告未生成或内容异常")
        } catch (t: Throwable) {
            checks += Check("案件工作区/证据链/报告", false, "异常：${t.message}")
        } finally {
            // 自检数据不留在用户案件目录里；恢复用户原本的当前案件
            val dir = testCaseId?.let { File(cases.root(), it) }
            runCatching { dir?.deleteRecursively() }
            runCatching { cases.restoreCurrent(previousCaseId) }
        }

        // 2) APK 加固识别（对自己 APK）
        try {
            val selfApk = File(context.applicationInfo.sourceDir)
            val names = ZipFile(selfApk).use { z -> z.entries().asSequence().map { it.name }.toList() }
            val packers = PackerDetect.detect(names)
            checks += Check(
                "APK 加固识别（自身样本）",
                selfApk.isFile && names.isNotEmpty(),
                "条目 ${names.size}；识别结果：" + (packers.ifEmpty { listOf("未检出加固") }.joinToString("、")),
            )
        } catch (t: Throwable) {
            checks += Check("APK 加固识别（自身样本）", false, "异常：${t.message}")
        }

        // 3) Frida 模板目录 + 结构化解析
        try {
            val ids = FridaTemplates.all.map { it.id }
            val okCatalog = ids.size >= 8 && ids.toSet().size == ids.size && FridaTemplates.all.all { it.script.isNotBlank() }
            // 注意：这里必须用**真实换行**的普通字符串（见 FridaOutput.SELF_TEST_SAMPLE 注释）。
            // 旧代码用 raw string 导致 \n 是字面量，[KAI] 不在行首 → 永远解析 0 条 → 自检永远 FAIL。
            val sample = FridaOutput.extract(FridaOutput.SELF_TEST_SAMPLE)
            val okParse = sample.size == 1
            checks += Check(
                "Frida 模板 + 结构化解析",
                okCatalog && okParse,
                "模板 ${ids.size} 个（唯一 ${ids.toSet().size}）；解析事件 ${sample.size} 条",
            )
        } catch (t: Throwable) {
            checks += Check("Frida 模板 + 结构化解析", false, "异常：${t.message}")
        }

        // 4) 内置 Linux 环境
        try {
            val ready = LinuxEnv.isReady(context)
            checks += Check("内置 Linux 环境", ready, if (ready) "已就绪（可 linux_toolchain 装 jadx/frida 等）" else "未安装（设置 → Linux 终端环境下载一次）")
        } catch (t: Throwable) {
            checks += Check("内置 Linux 环境", false, "异常：${t.message}")
        }

        // 5) frida CLI（只报告，不算失败：很多人用电脑端）
        try {
            val r = shell.exec("command -v frida", asRoot = false, timeoutMs = 10_000)
            val has = r.stdout.isNotBlank()
            checks += Check("frida CLI（可选）", true, if (has) "已安装：${r.stdout.trim().lineSequence().first()}" else "未安装（可用电脑端 frida 或内置 Linux pip 安装）")
        } catch (t: Throwable) {
            checks += Check("frida CLI（可选）", true, "检测异常（不影响自检）：${t.message}")
        }

        val failed = checks.count { !it.ok }
        val sb = StringBuilder()
        sb.appendLine("KAI 自检：${checks.size - failed}/${checks.size} 通过" + if (failed > 0) "（$failed 项失败）" else " ✅")
        sb.appendLine()
        checks.forEach { c ->
            sb.appendLine((if (c.ok) "PASS" else "FAIL") + "  " + c.name + " — " + c.detail)
        }
        sb.appendLine()
        sb.appendLine(if (failed == 0) "结论：本次更新涉及的核心链路在真机上可跑通。" else "结论：有失败项，把上面的 FAIL 发给开发者排查。")
        return ToolResult.ok(sb.toString())
    }
}
