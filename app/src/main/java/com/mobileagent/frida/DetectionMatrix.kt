package com.mobileagent.frida

import com.mobileagent.data.repo.CloudPackStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 检测点矩阵（反作弊评估的专业呈现层）。
 *
 * 把 detect-audit/bypass 的散点事件，映射成 12 类检测面 + OWASP MASVS-RESILIENCE 编号，
 * 每类给出「是否探测到 / 是否命中 / 证据」，没覆盖的明确标"未探测"，避免报告过度结论。
 *
 * 防拆包（2026-10-28）：**MASVS 编号与「怎么探」的专业正文来自云端内容包**
 * （`CloudPackStore.text("domain.detection_matrix")`，`areaId -> {masvs, howToProbe}` JSON）。
 * 本地只保留 12 类检测面的 id/名称/事件前缀（结构 + 匹配逻辑，执行必需）与极短兜底：
 * 断网/未登录时矩阵仍照常出表、照常判定命中，MASVS 与"怎么探"渲染成 "—"，绝不报错或空结果。
 */
object DetectionMatrix {

    /** 云端正文键：12 类检测面的 MASVS 编号 + 常见实现。 */
    const val CLOUD_KEY = "domain.detection_matrix"

    data class Area(
        val id: String,
        val name: String,
        /** 本地留空（正文在云端）；渲染时优先用云端值。 */
        val masvs: String,
        /** 事件 check 前缀（detect-audit 的命名空间） */
        val prefixes: List<String>,
        /** 本地留空（正文在云端）；渲染时优先用云端值。 */
        val howToProbe: String,
    )

    data class Row(val area: Area, val probed: Boolean, val hits: Int, val evidence: String) {
        val status: String
            get() = when {
                !probed -> "未探测"
                hits > 0 -> "命中 ×$hits"
                else -> "未命中"
            }
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** 云端正文（area id -> MASVS/怎么探）；未加载或解析失败 = 空 map，渲染时逐格落到 "—"。 */
    private fun cloudDetails(): Map<String, Pair<String, String>> {
        val raw = CloudPackStore.text(CLOUD_KEY)?.trim().orEmpty()
        if (raw.isEmpty()) return emptyMap()
        return runCatching {
            json.parseToJsonElement(raw).jsonObject.mapValues { (_, value) ->
                val obj = value.jsonObject
                (obj["masvs"]?.jsonPrimitive?.content.orEmpty()) to
                    (obj["howToProbe"]?.jsonPrimitive?.content.orEmpty())
            }
        }.getOrDefault(emptyMap())
    }

    val areas: List<Area> = listOf(
        Area("root", "Root/超级用户检测", "", listOf("root:"), ""),
        Area("frida", "Frida/注入框架检测", "", listOf("frida:"), ""),
        Area("emulator", "模拟器检测", "", listOf("emulator:"), ""),
        Area("debug", "调试器检测", "", listOf("debug:"), ""),
        Area("tamper", "篡改/重打包检测", "", listOf("tamper:", "signature:"), ""),
        Area("pinning", "证书绑定", "", listOf("pinning:", "ssl:"), ""),
        Area("integrity", "完整性校验", "", listOf("integrity:"), ""),
        Area("memory", "内存/注入检测", "", listOf("memory:"), ""),
        Area("multibox", "多开/虚拟化检测", "", listOf("multibox:", "virtual:"), ""),
        Area("proxy", "代理/VPN 检测", "", listOf("proxy:", "vpn:"), ""),
        Area("clock", "时钟/环境异常", "", listOf("clock:", "env:"), ""),
        Area("repack", "二次打包/签名方案", "", listOf("repack:", "v1:", "v2:"), ""),
    )

    /** 从检测事件（已含 check/hit/extra）生成矩阵行。 */
    fun evaluate(findings: List<DetectionSummary.Finding>): List<Row> = areas.map { area ->
        val matched = findings.filter { f -> area.prefixes.any { p -> f.check.startsWith(p, ignoreCase = true) } }
        val hits = matched.sumOf { it.hits }
        val evidence = matched.filter { it.hits > 0 }.joinToString("；") { it.detail }.take(300)
        Row(area = area, probed = matched.isNotEmpty(), hits = hits, evidence = evidence)
    }

    fun render(rows: List<Row>): String {
        val probed = rows.count { it.probed }
        val hit = rows.count { it.hits > 0 }
        val details = cloudDetails()
        val sb = StringBuilder()
        sb.appendLine("## 检测面矩阵（$probed/${rows.size} 类已探测，命中 $hit 类）")
        sb.appendLine()
        sb.appendLine("| 检测面 | 状态 | MASVS | 常见实现 | 证据 |")
        sb.appendLine("|---|---|---|---|---|")
        rows.forEach { r ->
            val detail = details[r.area.id]
            val masvs = detail?.first?.takeIf { it.isNotBlank() } ?: r.area.masvs.ifBlank { "—" }
            val howTo = detail?.second?.takeIf { it.isNotBlank() } ?: r.area.howToProbe.ifBlank { "—" }
            val evidence = r.evidence.ifBlank {
                if (r.probed) "—" else "模板未覆盖（建议补测：$howTo）"
            }
            sb.appendLine("| ${r.area.name} | ${r.status} | $masvs | $howTo | $evidence |")
        }
        sb.appendLine()
        if (probed < rows.size) {
            sb.appendLine("说明：\"未探测\"不代表目标没有该检测，只代表本轮脚本没有覆盖；结论只能基于已探测项。")
        }
        return sb.toString().trimEnd()
    }

    fun summarize(rows: List<Row>): String {
        val hit = rows.filter { it.hits > 0 }.map { it.area.name }
        val notProbed = rows.filter { !it.probed }.map { it.area.name }
        return buildString {
            append("命中 ${hit.size} 类" + if (hit.isNotEmpty()) "：" + hit.joinToString("、") else "")
            if (notProbed.isNotEmpty()) append("；未探测：" + notProbed.joinToString("、"))
        }
    }
}
