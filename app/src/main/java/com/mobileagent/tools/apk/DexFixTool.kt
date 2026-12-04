package com.mobileagent.tools.apk

import android.content.Context
import com.mobileagent.cases.CaseEvidence
import com.mobileagent.cases.CaseStore
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject

/**
 * DEX 修复工具：脱壳产物（frida-dexdump/BlackDex）的头部 checksum/signature 通常是坏的，
 * 一键重算并验证，否则后续 jadx/apktool/加载器会出现各种"玄学失败"。
 */
@Singleton
class DexFixTool @Inject constructor(
    @ApplicationContext private val context: Context,
    private val cases: CaseStore,
) : AgentTool {

    override val name = "dex_fix"
    override val description = "修复脱壳 DEX 头部（SHA-1/Adler32）并校验。"
    override val parameters = schemaObject(
        properties = mapOf(
            "target" to prop("string", ""),
            "mode" to prop("string", "", listOf("fix", "verify")),
        ),
        required = listOf("target"),
    )

    override val risk = ToolRisk.MEDIUM

    override suspend fun execute(args: JsonObject): ToolResult {
        val path = args.str("target")?.trim() ?: return ToolResult.error("缺少 target")
        val mode = args.str("mode")?.trim()?.lowercase() ?: "fix"
        val target = File(path)
        if (!target.exists()) return ToolResult.error("路径不存在：$path")
        val result = if (target.isDirectory) {
            DexFixer.fixDirectory(target)
        } else {
            val bytes = runCatching { target.readBytes() }.getOrNull()
                ?: return ToolResult.error("读不了：$path")
            if (!DexFixer.isDex(bytes)) return ToolResult.error("不是合法 dex：$path")
            when (mode) {
                "verify" -> if (DexFixer.verify(bytes)) DexFixer.FixResult(0, 1, 0, listOf(target.name))
                else DexFixer.FixResult(0, 0, 1, listOf(target.name))
                else -> if (DexFixer.fixFile(target)) DexFixer.FixResult(1, 0, 0, listOf(target.name))
                else DexFixer.FixResult(0, 0, 1, listOf(target.name))
            }
        }
        val detail = "dex_fix: ${result.describe()}"
        cases.append(CaseEvidence(System.currentTimeMillis(), "tool", "DEX 修复/校验", detail, target.absolutePath))
        return if (result.failed > 0 && result.fixed == 0 && result.alreadyOk == 0) {
            ToolResult.error("没有可修复的 dex：$detail")
        } else {
            ToolResult.ok("$detail\n路径：${target.absolutePath}\n（修复后可交给 jadx/apktool 继续分析）")
        }
    }
}
