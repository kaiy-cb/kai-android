package com.mobileagent.tools.apk

import android.content.Context
import android.content.pm.PackageManager
import com.mobileagent.cases.CaseEvidence
import com.mobileagent.cases.CaseStore
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * APK 分析工作台（逆向任务的"一键分析 + 归档 + 版本对比"）。
 *
 * 为什么：`apk_info` 只是"看一眼"，专业流程需要把结果**落进案件工作区**、算 hash、
 * 记证据，最后进报告；版本对比（更新后加了什么权限/so/资源）也是逆向/安全的日常刚需。
 */
@Singleton
class ApkWorkbenchTools @Inject constructor(
    @ApplicationContext private val context: Context,
    private val apkInfoTool: ApkInfoTool,
    private val cases: CaseStore,
) {

    fun all(): List<AgentTool> = listOf(
        ApkAnalyzeTool(context, apkInfoTool, cases),
        ApkDiffTool(context, cases),
    )
}

/** 目标解析：APK 路径 / 包名 / self → File（读不到时抛出可读错误）。 */
internal object ApkTargets {
    fun resolve(context: Context, target: String): File {
        val t = target.trim()
        if (t.isEmpty()) error("缺少 target")
        if (t.equals("self", ignoreCase = true) || t == context.packageName) {
            val path = context.applicationInfo?.sourceDir ?: error("拿不到自己的 APK 路径")
            return File(path)
        }
        if (t.endsWith(".apk", ignoreCase = true)) {
            val f = File(t)
            if (!f.isFile) error("文件不存在：$t")
            if (!f.canRead()) error("读不了 $t（先用 root/文件工具复制到可读目录）")
            return f
        }
        val info = runCatching { context.packageManager.getPackageInfo(t, 0) }
            .getOrElse { error("不是可读 APK，也不是已安装包名：$t") }
        val src = info.applicationInfo?.sourceDir ?: error("$t 没有 sourceDir")
        val f = File(src)
        if (!f.canRead()) error("读不了 $src（用 root 复制出来再传路径）")
        return f
    }

    fun buildInfo(context: Context, file: File): String {
        val pm = context.packageManager
        val info = pm.getPackageArchiveInfo(file.absolutePath, 0) ?: return "（系统解析不了这个 APK）"
        val name = info.versionName ?: "?"
        val code = if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        return "包名 ${info.packageName} · 版本 $name ($code)"
    }
}

private class ApkAnalyzeTool(
    private val context: Context,
    private val apkInfoTool: ApkInfoTool,
    private val cases: CaseStore,
) : AgentTool {
    override val name = "apk_analyze"
    override val description = "一键 APK 分析并归档到案件（含证据链）。"
    override val parameters = schemaObject(
        properties = mapOf(
            "target" to prop("string", ""),
            "label" to prop("string", ""),
        ),
        required = listOf("target"),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val target = args.str("target")?.trim() ?: return ToolResult.error("缺少 target")
        val file = runCatching { ApkTargets.resolve(context, target) }
            .getOrElse { return ToolResult.error(it.message ?: "解析目标失败") }
        // 先保证有案件：专业流程的第一步就是建工作区
        if (cases.current() == null) {
            cases.start("APK分析 · ${args.str("label") ?: file.nameWithoutExtension}", "reverse", file.absolutePath)
        }
        val info = apkInfoTool.execute(buildJsonObject {
            put("target", file.absolutePath)
            put("entries", true)
        })
        val infoText = info.output
        val stamp = SimpleDateFormat("HHmmss", Locale.US).format(Date())
        val saved = cases.saveText("apk-info-$stamp", infoText)
        // 样本本体入证据链（自动算大小 + SHA-256）
        cases.append(CaseEvidence(System.currentTimeMillis(), "artifact", "样本 APK：" + file.name, "路径：" + file.absolutePath, file.absolutePath))
        saved?.let {
            cases.append(CaseEvidence(System.currentTimeMillis(), "tool", "apk_info 输出", ApkTargets.buildInfo(context, file), it.absolutePath))
        }
        return ToolResult.ok(
            infoText +
                "\n\n—— 工作台 ——\n案件：${cases.current()?.name ?: "(无)"}\n" +
                "归档：${saved?.absolutePath ?: "(未保存)"}\n" +
                "报告：完成后调用 case_finish 生成 report.md（可分享）。",
        )
    }
}

private class ApkDiffTool(
    private val context: Context,
    private val cases: CaseStore,
) : AgentTool {
    override val name = "apk_diff"
    override val description = "对比两个 APK 版本并归档差异。"
    override val parameters = schemaObject(
        properties = mapOf(
            "old" to prop("string", ""),
            "new" to prop("string", ""),
        ),
        required = listOf("old", "new"),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val oldTarget = args.str("old")?.trim() ?: return ToolResult.error("缺少 old")
        val newTarget = args.str("new")?.trim() ?: return ToolResult.error("缺少 new")
        val oldFile = runCatching { ApkTargets.resolve(context, oldTarget) }
            .getOrElse { return ToolResult.error("旧版：${it.message}") }
        val newFile = runCatching { ApkTargets.resolve(context, newTarget) }
            .getOrElse { return ToolResult.error("新版：${it.message}") }
        val diff = runCatching {
            ApkZipDiff.compare(ApkZipDiff.readEntries(oldFile), ApkZipDiff.readEntries(newFile))
        }.getOrElse { return ToolResult.error("读取 APK 失败：${it.message}") }

        val oldInfo = ApkTargets.buildInfo(context, oldFile)
        val newInfo = ApkTargets.buildInfo(context, newFile)
        val text = buildString {
            appendLine("# APK 版本对比")
            appendLine()
            appendLine("旧版：${oldFile.absolutePath}")
            appendLine("      $oldInfo")
            appendLine("新版：${newFile.absolutePath}")
            appendLine("      $newInfo")
            appendLine()
            appendLine(diff.summary())
        }
        if (cases.current() == null) {
            cases.start("APK对比 · ${oldFile.nameWithoutExtension} vs ${newFile.nameWithoutExtension}", "reverse", oldFile.absolutePath)
        }
        val stamp = SimpleDateFormat("HHmmss", Locale.US).format(Date())
        val saved = cases.saveText("apk-diff-$stamp", text)
        saved?.let {
            cases.append(CaseEvidence(System.currentTimeMillis(), "tool", "APK 版本对比", "变化 ${diff.totalChanges} 项", it.absolutePath))
        }
        return ToolResult.ok(text + "\n\n归档：${saved?.absolutePath ?: "(未保存)"}\n报告：case_finish 生成。")
    }
}
