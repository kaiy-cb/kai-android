package com.mobileagent.tools

import com.mobileagent.guides.GuidePackCodec
import com.mobileagent.guides.GuidePackRepository
import com.mobileagent.guides.GuidePackRuntime
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject

/**
 * 领域作战手册工具：逆向/游戏/反作弊/破解/Web 逆向/前端/Android 开发的标准流程。
 *
 * 与"技能"的区别：技能正文由云端下发（防拆包）；playbook 的流程/工具/红线同样来自云端
 * Guide Pack（[GuidePackRepository]），APK 里**不再内置任何领域攻略正文**。
 * 未登录/未加载时只给中性提示（"攻略未加载，请联网同步"），不臆造流程。
 */
@Singleton
class PlaybookTool @Inject constructor(
    private val guides: GuidePackRepository,
) : AgentTool {

    override val name = "playbook"
    override val description =
        "获取某领域的标准作战流程（先调用）。"
    override val parameters = schemaObject(
        properties = mapOf(
            "id" to prop("string"),
        ),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        // 有界等一次云端刷新（最多 ~2.5s）；拿不到就用缓存，仍没有 → 中性提示
        val pack = guides.ensureFresh()
            ?: return ToolResult.error(NEUTRAL_NOT_LOADED)
        val payload = pack.payload
        val templates = GuidePackRuntime.toolHints("playbook")

        val id = args.str("id")?.trim()
        if (id.isNullOrBlank()) {
            if (payload.playbooks.isEmpty()) return ToolResult.error(NEUTRAL_NOT_LOADED)
            val lines = payload.playbooks.joinToString("\n") { GuidePackCodec.renderCatalogLine(it, templates) }
            val header = templates["catalog_header"]?.takeIf { it.isNotBlank() } ?: NEUTRAL_CATALOG_HEADER
            val hint = templates["catalog_hint"]?.takeIf { it.isNotBlank() } ?: NEUTRAL_CATALOG_HINT
            return ToolResult.ok(header + "\n" + lines + "\n\n" + hint)
        }

        val playbook = payload.playbookById(id)
            ?: return ToolResult.error(
                (templates["not_found"] ?: NEUTRAL_NOT_FOUND)
                    .replace("{id}", id)
                    .replace("{ids}", payload.playbooks.joinToString(", ") { it.id }),
            )
        return ToolResult.ok(GuidePackCodec.renderPlaybook(playbook, templates))
    }

    private companion object {
        /** 中性兜底：不含任何领域攻略正文，只说"未加载"与下一步。 */
        const val NEUTRAL_NOT_LOADED = "攻略未加载，请联网同步后重试（需要登录）。"
        const val NEUTRAL_CATALOG_HEADER = "可用清单："
        const val NEUTRAL_CATALOG_HINT = "用法：playbook id=<id>"
        const val NEUTRAL_NOT_FOUND = "没有这个 id：{id}；可用：{ids}"
    }
}
