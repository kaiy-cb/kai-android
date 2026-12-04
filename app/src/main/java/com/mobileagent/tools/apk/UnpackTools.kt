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
import java.util.zip.ZipFile
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject

/**
 * 加固特征识别（纯函数，可单测）。
 *
 * 用途：拿到一个 APK，先判断"是不是壳"、什么壳，再决定脱壳路线；
 * 没加固的包直接 jadx/apktool，别浪费时间。
 */
object PackerDetect {

    private val MARKERS: Map<String, List<String>> = linkedMapOf(
        "360加固" to listOf("libjiagu", "libjiagu_art", "libjiagu_x86", "libjiagush", "assets/libjiagu"),
        "腾讯乐固" to listOf("libshella", "libshellx", "libshell", "libmtguard"),
        "腾讯御安全" to listOf("libtup.so", "libtosprotection", "libtup"),
        "梆梆加固" to listOf("libsecexe", "libsecmain", "libdexhelper", "libsecshell"),
        "爱加密" to listOf("libexec.so", "libexecmain", "libijm", "assets/ijiami"),
        "阿里聚安全" to listOf("libmobisec", "libsgmain", "libsgsecuritybody", "libsgmainso"),
        "网易易盾" to listOf("libnqshield", "libyidun", "libyidunx"),
        "百度加固" to listOf("libbaiduprotect", "libbaiduprotect1"),
        "通付盾" to listOf("libegis", "libegisshield"),
        "顶象加固" to listOf("libdingxiang", "libdingxiangvmp"),
        "娜迦加固" to listOf("libchaosvmp", "libnagaina"),
        "几维安全" to listOf("libkwscmm", "libkwscr", "libkwscrash"),
    )

    /** 返回命中的加固厂商（按标记表顺序去重）。 */
    fun detect(entryNames: List<String>): List<String> {
        val joined = entryNames.joinToString("\n").lowercase()
        return MARKERS.filter { (_, marks) -> marks.any { joined.contains(it) } }.keys.toList()
    }

    /**
     * 脱壳/重打包工作计划。
     *
     * 防拆包（2026-10-26）：计划正文（流程/命令/校验点说明）全部来自云端 Guide Pack
     * （`toolHints["apk_unpack_check"]["plan_packed"|"plan_clean"]`），APK 里不再内置；
     * 未加载时只返回中性短提示（不臆造流程）。
     * 模板占位符：`{packers}`（命中的加固厂商，顿号分隔）、`{pkg}`（目标路径/包名）。
     */
    fun plan(packers: List<String>, packageOrPath: String): String {
        val pkg = packageOrPath.trim()
        val key = if (packers.isEmpty()) "plan_clean" else "plan_packed"
        val template = com.mobileagent.guides.GuidePackRuntime.toolHint(GUIDE_GROUP, key)
            ?: return NEUTRAL_PLAN
        return template
            .replace("{packers}", packers.joinToString("、"))
            .replace("{pkg}", pkg)
    }

    /** Guide Pack 里本工具的文案分组名。 */
    const val GUIDE_GROUP = "apk_unpack_check"

    /** 中性兜底：不含任何领域流程正文。 */
    const val NEUTRAL_PLAN = "流程未加载，请联网同步后重试。"
}

/** 脱壳/重打包工作台工具：识别加固 + 给出可执行流程（不自动改原包）。 */
@Singleton
class UnpackTools @Inject constructor(
    @ApplicationContext private val context: Context,
    private val cases: CaseStore,
    /** 云端业务文案包（防拆包）：计划正文从这里取；未加载用中性兜底。 */
    private val guides: com.mobileagent.guides.GuidePackRepository,
) {

    fun all(): List<AgentTool> = listOf(UnpackCheckTool(context, cases, guides))
}

private class UnpackCheckTool(
    private val context: Context,
    private val cases: CaseStore,
    private val guides: com.mobileagent.guides.GuidePackRepository,
) : AgentTool {
    override val name = "apk_unpack_check"
    override val description = "识别 APK 加固厂商并给出脱壳/重打包路线。"
    override val parameters = schemaObject(
        properties = mapOf(
            "target" to prop("string", ""),
        ),
        required = listOf("target"),
    )

    override val risk = ToolRisk.LOW

    override suspend fun execute(args: JsonObject): ToolResult {
        // 有界等一次云端文案刷新（最多 ~2.5s）；未登录/无网立即返回，用中性兜底
        runCatching { guides.ensureFresh() }
        val target = args.str("target")?.trim() ?: return ToolResult.error("缺少 target")
        val file = runCatching { ApkTargets.resolve(context, target) }
            .getOrElse { return ToolResult.error(it.message ?: "解析目标失败") }
        val names = runCatching { ZipFile(file).use { z -> z.entries().asSequence().map { it.name }.toList() } }
            .getOrElse { return ToolResult.error("读 APK 失败：${it.message}") }
        val packers = PackerDetect.detect(names)
        val plan = PackerDetect.plan(packers, file.absolutePath)
        if (cases.current() == null) {
            cases.start("脱壳分析 · ${file.nameWithoutExtension}", "reverse", file.absolutePath)
        }
        val hitText = packers.ifEmpty { listOf("无") }.joinToString("、")
        cases.append(
            CaseEvidence(
                System.currentTimeMillis(), "artifact",
                hintText("evidence_detect_title", "检测结果：{name}").replace("{name}", file.name),
                hintText("evidence_detect_detail", "命中：{packers}").replace("{packers}", hitText),
                file.absolutePath,
            ),
        )
        val saved = cases.saveRaw("unpack-plan-" + System.currentTimeMillis() + ".md", plan)
        saved?.let {
            cases.append(
                CaseEvidence(
                    System.currentTimeMillis(), "artifact",
                    hintText("evidence_plan_title", "计划"), "", it.absolutePath,
                ),
            )
        }
        val tail = hintText("result_tail", "计划已保存：{path}").replace("{path}", saved?.absolutePath ?: "(未保存)")
        return ToolResult.ok(
            "APK：${file.absolutePath}\n条目数：${names.size}\n\n$plan\n\n$tail",
        )
    }

    /** 取云端文案（缺失用中性兜底）。 */
    private fun hintText(key: String, fallback: String): String =
        com.mobileagent.guides.GuidePackRuntime.toolHint(PackerDetect.GUIDE_GROUP, key) ?: fallback
}
