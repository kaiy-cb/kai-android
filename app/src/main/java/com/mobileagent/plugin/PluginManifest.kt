package com.mobileagent.plugin

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 插件附带的 MCP 预设（远程 HTTPS 服务；手机不支持 stdio 型）。 */
@Serializable
data class PluginMcpPreset(
    val name: String,
    val url: String,
    val note: String = "",
)

/**
 * 插件清单（数据型插件，不含可执行代码）。
 *
 * 为什么是"数据型"（2026-11-08 用户拍板 + 防拆包规则）：
 * - 插件 = 一段领域提示词 + 关联技能名 + MCP 预设；不加载任意代码，避免安全与拆包双输；
 * - 内置插件放在 APK assets（用户明确允许"插件可以放本地"）；用户插件可链接/JSON/文件导入；
 * - 用户插件可以覆盖普通行为/流程/风格规则，但不能覆盖 KAI 防破坏底线与代码级安全门禁。
 */
@Serializable
data class PluginManifest(
    val schema: Int = 1,
    val id: String,
    val name: String,
    val version: Int = 1,
    val author: String = "",
    val description: String = "",
    /** 注入系统提示词的领域片段；不设固定字数上限。 */
    val prompt: String = "",
    /** 关联的已安装技能名（提示词里告知模型；技能正文仍由内容包下发）。 */
    @SerialName("skill_refs")
    val skillRefs: List<String> = emptyList(),
    /** 附带 MCP 预设（提示词里列出；用户可在 MCP 设置里一键添加）。 */
    @SerialName("mcp_presets")
    val mcpPresets: List<PluginMcpPreset> = emptyList(),
    /** 最低客户端 versionCode；低于则拒绝安装。 */
    @SerialName("min_app_version")
    val minAppVersion: Int = 0,
)

/** 解析/校验插件的唯一入口（纯函数，便于单测与导入复用）。 */
object PluginManifestCodec {

    const val MAX_SKILL_REFS = 10
    const val MAX_MCP_PRESETS = 5

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
        explicitNulls = false
    }

    private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    private val SKILL_NAME_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")

    fun decode(text: String): Result<PluginManifest> {
        val manifest = runCatching { json.decodeFromString<PluginManifest>(text) }
            .getOrElse {
                return Result.failure(
                    IllegalArgumentException(
                        "插件文件解析失败：格式不对或文件已损坏，请确认是插件 JSON 后重试",
                        it,
                    ),
                )
            }
        val errors = validate(manifest)
        return if (errors.isEmpty()) Result.success(manifest) else Result.failure(IllegalArgumentException(errors.joinToString("；")))
    }

    fun encode(manifest: PluginManifest): String = json.encodeToString(PluginManifest.serializer(), manifest)

    fun validate(m: PluginManifest): List<String> = buildList {
        if (m.schema != 1) add("插件文件格式不受支持，请更新 App 或换一个插件文件后再试")
        if (!ID_PATTERN.matches(m.id)) add("插件 id 非法（只允许小写字母/数字/._-，2~64 位）")
        if (m.name.isBlank() || m.name.length > 40) add("插件名需为 1~40 字")
        if (m.version < 1 || m.version > 100_000) add("插件版本号非法")
        if (m.author.length > 40) add("作者名过长")
        if (m.description.length > 300) add("插件描述过长（≤300 字）")
        if (m.skillRefs.size > MAX_SKILL_REFS) add("关联技能过多（≤10 个）")
        m.skillRefs.forEach { if (!SKILL_NAME_PATTERN.matches(it)) add("关联技能名非法：" + it) }
        if (m.mcpPresets.size > MAX_MCP_PRESETS) add("MCP 预设过多（≤5 个）")
        m.mcpPresets.forEach { p ->
            if (p.name.isBlank() || p.name.length > 40) add("MCP 名称非法：" + p.name)
            if (!p.url.startsWith("https://") || p.url.length > 300) add("MCP 必须是 https 远程地址：" + p.url)
            if (p.note.length > 200) add("MCP 说明过长：" + p.name)
        }
        if (m.prompt.isBlank() && m.skillRefs.isEmpty() && m.mcpPresets.isEmpty()) {
            add("插件没有任何能力（prompt/技能/MCP 至少一项）")
        }
    }
}
