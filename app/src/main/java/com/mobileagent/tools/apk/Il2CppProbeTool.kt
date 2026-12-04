package com.mobileagent.tools.apk

import android.content.Context
import com.mobileagent.cases.CaseEvidence
import com.mobileagent.cases.CaseStore
import com.mobileagent.data.repo.CloudPackStore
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

/** 云端报告正文（il2cpp 引擎判定/推荐路线）：断网/未登录时用极短中性兜底。 */
private fun il2cppText(key: String, fallback: String): String =
    CloudPackStore.text(key) ?: fallback

/** il2cpp 元数据解析（纯逻辑，可单测）：magic 0xFAB11BAF + 版本号在 offset 4。 */
object Il2CppMetadata {

    const val MAGIC = 0xFAB11BAF.toInt()

    fun readIntLE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8) or
            ((b[off + 2].toInt() and 0xff) shl 16) or ((b[off + 3].toInt() and 0xff) shl 24)

    /** 返回 metadata 版本；不是合法 il2cpp metadata 时 null。 */
    fun version(bytes: ByteArray): Int? {
        if (bytes.size < 8) return null
        if (readIntLE(bytes, 0) != MAGIC) return null
        return readIntLE(bytes, 4)
    }

    fun describe(version: Int): String = when (version) {
        24 -> "Unity 2019.x（metadata v24）"
        27 -> "Unity 2020.x（metadata v27）"
        29 -> "Unity 2021.x（metadata v29）"
        31 -> "Unity 2022.x+ / 2023（metadata v31）"
        else -> "metadata v$version"
    }
}

/**
 * il2cpp/Unity 游戏探针（游戏逆向入口，不需要 PC）：
 * - 从 APK 里找 libil2cpp.so / libmono.so / global-metadata.dat；
 * - 读出 metadata 版本（对应 Unity 代次）；
 * - 给出手机端可执行的 dump 路线（Il2CppDumper-Termux / frida 运行时枚举 / PC 兜底）。
 */
@Singleton
class Il2CppProbeTool @Inject constructor(
    @ApplicationContext private val context: Context,
    private val cases: CaseStore,
) : AgentTool {

    override val name = "il2cpp_probe"
    override val description = "探测 Unity/il2cpp 结构并给出 dump 路线。"
    override val parameters = schemaObject(
        properties = mapOf(
            "target" to prop("string", ""),
        ),
        required = listOf("target"),
    )

    override val risk = ToolRisk.LOW

    override suspend fun execute(args: JsonObject): ToolResult {
        val target = args.str("target")?.trim() ?: return ToolResult.error("缺少 target")
        val file = runCatching { ApkTargets.resolve(context, target) }
            .getOrElse { return ToolResult.error(it.message ?: "解析目标失败") }
        val scan = runCatching {
            ZipFile(file).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toList()
                val metaEntry = names.firstOrNull { it.endsWith("global-metadata.dat", ignoreCase = true) }
                val libEntries = names.filter { it.endsWith("libil2cpp.so", true) || it.endsWith("libmono.so", true) || it.endsWith("libunity.so", true) }
                var bytes: ByteArray? = null
                if (metaEntry != null) {
                    zip.getInputStream(zip.getEntry(metaEntry)).use { input ->
                        // 只读头部 64B 足够解析 magic/version
                        val buf = ByteArray(64)
                        val n = input.read(buf)
                        bytes = if (n > 0) buf.copyOf(n) else null
                    }
                }
                return@use Triple(names, bytes, libEntries)
            }
        }.getOrElse {
            return ToolResult.error("读 APK 失败：${it.message}")
        }
        val entries = scan.first
        val metadataBytes = scan.second
        val libs = scan.third

        val version = metadataBytes?.let { Il2CppMetadata.version(it) }
        val unity = libs.any { it.contains("libil2cpp") }
        val mono = libs.any { it.contains("libmono.so") }
        val sb = StringBuilder()
        sb.appendLine("APK：${file.absolutePath}")
        sb.appendLine("条目：${entries.size}")
        sb.appendLine("引擎判定：" + when {
            unity -> il2cppText("apk.report.il2cpp_engine_il2cpp", "Unity + il2cpp")
            mono -> il2cppText("apk.report.il2cpp_engine_mono", "Unity + Mono")
            else -> il2cppText("apk.report.il2cpp_engine_unknown", "未发现 Unity il2cpp/Mono 特征")
        })
        libs.forEach { sb.appendLine("  - $it") }
        val metaPath = entries.firstOrNull { it.endsWith("global-metadata.dat", true) }
        if (metaPath != null) {
            sb.appendLine("metadata：$metaPath")
            val versionText = version?.let { Il2CppMetadata.describe(it) }
                ?: il2cppText("apk.report.il2cpp_meta_bad_magic", "magic 不对（可能被加密/自定义）")
            sb.appendLine("版本：$versionText")
        } else if (unity) {
            sb.appendLine(
                "metadata：" + il2cppText("apk.report.il2cpp_meta_missing", "APK 内未找到 global-metadata.dat"),
            )
        }
        sb.appendLine()
        sb.appendLine("推荐路线：")
        when {
            unity && version != null -> sb.appendLine(
                il2cppText(
                    "apk.report.il2cpp_route_il2cpp",
                    "路线：Il2CppDumper 静态 dump 或 frida 枚举。",
                ),
            )
            mono -> sb.appendLine(
                il2cppText("apk.report.il2cpp_route_mono", "解包 Managed/*.dll，用 ILSpy 查看逻辑。"),
            )
            else -> sb.appendLine(
                il2cppText("apk.report.il2cpp_route_unknown", "先 apk_unpack_check 判加固，再选分析路线。"),
            )
        }
        if (cases.current() == null) cases.start("il2cpp 探针 · ${file.nameWithoutExtension}", "game", file.absolutePath)
        cases.append(CaseEvidence(System.currentTimeMillis(), "artifact", "il2cpp 探针：${file.name}", "engine=" + when { unity -> "il2cpp"; mono -> "mono"; else -> "unknown" } + " metadata=${version ?: "-"}", file.absolutePath))
        return ToolResult.ok(sb.toString())
    }
}
