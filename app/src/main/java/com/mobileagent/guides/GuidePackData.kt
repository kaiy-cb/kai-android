package com.mobileagent.guides

import kotlinx.serialization.Serializable

/**
 * 云端下发的"业务文案包"（Guide Pack）数据模型。
 *
 * 背景（2026-10-26 商业化防拆包）：APK 用 Dex 编辑器就能看到 Playbooks 的全部领域攻略、
 * 案件报告模板、领域提示、工具步骤文案——这些是产品资产，不能随包分发。
 * 现在统一由服务端 `/api/kai/content/guide_pack` 下发（需登录），本地只保留**中性兜底**，
 * 拆包拿不到任何业务正文（详见 docs/GUIDE-CLOUD-MIGRATION.md）。
 *
 * 数据形状（服务端 `guide_json` 字符串解析出来）：
 * ```
 * { "playbooks": [#Playbook], "caseTemplate": #CaseTemplate,
 *   "domainHints": [#DomainHint], "toolHints": { group: { key: text } } }
 * ```
 */

/** 领域作战手册（流程/工具/红线）：正文全部来自云端。 */
@Serializable
data class Playbook(
    val id: String = "",
    val title: String = "",
    val whenToUse: String = "",
    val steps: List<String> = emptyList(),
    val tools: List<String> = emptyList(),
    val redLines: List<String> = emptyList(),
)

/**
 * 案件报告模板（标题文案云端化）。
 *
 * 缺失时用 [FALLBACK]：只有 1-2 个通用中性标题，不含任何领域攻略/业务文案。
 */
@Serializable
data class CaseTemplate(
    val summaryHeading: String = "",
    val conclusionHeading: String = "",
    val riskHeading: String = "",
    val evidenceHeading: String = "",
    val footer: String = "",
) {
    /** 合并兜底：云端字段为空时逐项落到中性标题（报告结构仍可用，但不含业务文案）。 */
    fun resolved(): CaseTemplate = CaseTemplate(
        summaryHeading = summaryHeading.ifBlank { FALLBACK.summaryHeading },
        conclusionHeading = conclusionHeading.ifBlank { FALLBACK.conclusionHeading },
        riskHeading = riskHeading.ifBlank { FALLBACK.riskHeading },
        evidenceHeading = evidenceHeading.ifBlank { FALLBACK.evidenceHeading },
        footer = footer.ifBlank { "" },
    )

    companion object {
        /**
         * 离线/未加载时的极简中性模板：只含 2 个通用标题（"摘要"/"记录"），
         * 以及一个通用"详情"。**不得**加入任何领域/攻略/风险业务文案。
         */
        val FALLBACK = CaseTemplate(
            summaryHeading = "## 摘要",
            conclusionHeading = "## 详情",
            riskHeading = "## 说明",
            evidenceHeading = "## 记录",
            footer = "",
        )
    }
}

/** 领域提示（按 label 查）：长文本云端化，路由关键词仍在本机（纯逻辑，不泄露业务文案）。 */
@Serializable
data class DomainHint(
    val label: String = "",
    val text: String = "",
)

/** 服务端下发的文案包主体。 */
@Serializable
data class GuidePackPayload(
    val playbooks: List<Playbook> = emptyList(),
    val caseTemplate: CaseTemplate = CaseTemplate(),
    val domainHints: List<DomainHint> = emptyList(),
    /** toolHints[group][key] = 文案；group 如 apk_unpack_check / frida_deploy / frida_failure / playbook。 */
    val toolHints: Map<String, Map<String, String>> = emptyMap(),
) {
    fun playbookById(id: String): Playbook? =
        playbooks.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }

    fun domainHint(label: String): String? =
        domainHints.firstOrNull { it.label.equals(label.trim(), ignoreCase = true) }?.text?.takeIf { it.isNotBlank() }

    fun toolHint(group: String, key: String): String? =
        toolHints[group]?.get(key)?.takeIf { it.isNotBlank() }
}

/** 带版本与指纹的完整文案包（运行时/缓存里持有的就是它）。 */
data class GuidePack(
    val version: Int,
    val sha256: String,
    val payload: GuidePackPayload,
)
