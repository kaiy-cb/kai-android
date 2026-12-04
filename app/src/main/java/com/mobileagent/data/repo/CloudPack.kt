package com.mobileagent.data.repo

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * 云端「智能体内容包」（2026-10-28，用户要求：能搬的都搬到服务端）。
 *
 * 背景：APK 里残留的可抄内容有三类 —— 工具说明书（约 5.5 万字符）、方法论提示词/话术
 * （约 8 千字符）、领域知识正文（约 2.9 万字符）。它们都不需要编译期存在，
 * 只是运行时给模型看的文字。现在统一由 `/api/kai/content/assets/agent_pack` 在**登录后**下发，
 * 客户端只保留：
 *  - 工具名 + 参数**结构**（执行/校验必需，本身不是知识）；
 *  - 极短的中性兜底（断网/首登未拉到时模型仍可用，不会"没有工具"）。
 *
 * 商业化解耦（为以后按会员动态下发预留）：
 *  - 每个条目可带 [ToolMetaEntry.minPlan]；当前全 free（空 = 免费）。
 *  - 真正的硬锁仍应在服务端：`assets.pb.js` 已按资产名挂权益点（agent_pack），
 *    以后把该功能点注册成 `min_plan=pro` 即可"没会员拿不到包"。
 *  - 客户端这份包只用于"体验"（提示词/说明书），改包多拿不到任何东西。
 *
 * 缓存：加密落 SharedPreferences（与云端提示词同级），见 [ContentSyncRepository]。
 */
@Serializable
data class ToolMetaEntry(
    /** 工具说明（给模型看的"做什么/怎么用"）。空 = 用客户端内置短兜底。 */
    val description: String = "",
    /** 参数名 -> 说明。合并进本地 schema 的 properties[*].description（只填文字，不动结构）。 */
    val params: Map<String, String> = emptyMap(),
    /** 商业化预留：该工具要求的套餐（free/pro/team/enterprise）。空 = 免费。 */
    val minPlan: String = "",
)

/** 完整内容包。未知字段忽略（服务端后续加字段不用发版）。 */
@Serializable
data class AgentPack(
    val version: Int = 0,
    /** 工具名 -> 说明书。 */
    val toolMeta: Map<String, ToolMetaEntry> = emptyMap(),
    /** 智能体提示词（planner / requirement / subagent_research / subagent_verify …）。 */
    val prompts: Map<String, String> = emptyMap(),
    /** 领域正文（detection_matrix / frida_guide / apk_report / android_build / toolchain …）。 */
    val texts: Map<String, String> = emptyMap(),
)

/**
 * 进程内只读视图（`@Volatile` 单点持有，热路径同步读）。
 *
 * 与 [GuidePackRuntime] 同一套路：未加载时所有访问返回 null/原文，**绝不阻塞**调用方，
 * 也绝不因为是 null 就把任务打断——话术类拿不到就用短句继续。
 */
object CloudPackStore {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** 免费包（登录即下发，所有人可用）。 */
    @Volatile
    private var pack: AgentPack? = null

    /**
     * 会员 pro 包（2026-10-28 会员体系）：只对会员下发，作为 **overlay 叠在免费包之上**。
     *
     * 读侧顺序固定为 **pro → base**：pro 里有的条目盖掉免费包，免费包里有的照常可用。
     * 拿不到 pro（非会员/离线/403）时这里为 null，全部回退免费包——基础任务不受影响。
     */
    @Volatile
    private var proPack: AgentPack? = null

    /**
     * 云端内容包的「乱码护栏」（2026-10-29 真机内测发现）。
     *
     * 真实故障：服务端 `assets.pb.js` 曾用 Latin-1 逐字节解码资产文件，导致
     * UTF-8 中文变成 `å¨ææºä¸æ§è¡` 这种二次编码乱码；JSON 结构仍合法，客户端
     * 照常安装 → **工具说明书/方法论提示词全变垃圾给模型看**，而且不报任何错。
     *
     * 客户端这里做防御：命中典型二次编码特征就**拒绝安装**（保留旧包/回退本地内置文案），
     * 宁可少一点云端指导，也不要把乱码喂给模型。
     */
    internal fun looksDoubleEncoded(text: String): Boolean {
        if (text.isEmpty()) return false
        // ① 最强的信号：C1 控制符（U+0080–U+009F）。
        //    UTF-8 字节被按 Latin-1 解码时，多字节序列的续字节正好落在这个区间
        //    （"在" = E5 9C A8 → U+00E5 U+009C U+00A8）——正常 JSON 文本里几乎不可能出现。
        var c1 = 0
        for (c in text) {
            if (c.code in 0x80..0x9F) {
                c1++
                if (c1 >= 2) return true
            }
        }
        // ② 兜底：常见的二次编码可见特征（Ã¤ / Ã¥ / Ã¦ / å¤ / åÂ …）
        val markers = listOf(
            "\u00c3\u00a5",
            "\u00c3\u00a4",
            "\u00c3\u00a6",
            "\u00c3\u00a7",
            "\u00e5\u00a4",
            "\u00e5\u00c2",
            "\u00e6\u00e2",
        )
        var hits = 0
        markers.forEach { m ->
            var idx = text.indexOf(m)
            while (idx >= 0) {
                hits++
                if (hits >= 2) return true
                idx = text.indexOf(m, idx + m.length)
            }
        }
        return false
    }

    /** 解析并安装（来自网络或加密缓存）。失败返回 false，保留旧包。 */
    fun installJson(raw: String?): Boolean {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return false
        if (looksDoubleEncoded(text)) {
            runCatching { android.util.Log.w("KAI", "云端 agent_pack 疑似乱码（UTF-8 被当成 Latin-1），已拒绝安装") }
            return false
        }
        val parsed = runCatching { json.decodeFromString(AgentPack.serializer(), text) }.getOrNull()
            ?: return false
        if (parsed.version <= 0) return false
        pack = parsed
        return true
    }

    /** 解析并安装会员 pro 包（overlay）。失败返回 false，**保留旧 pro 包**。 */
    fun installProJson(raw: String?): Boolean {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return false
        if (looksDoubleEncoded(text)) {
            runCatching { android.util.Log.w("KAI", "云端 agent_pack_pro 疑似乱码，已拒绝安装") }
            return false
        }
        val parsed = runCatching { json.decodeFromString(AgentPack.serializer(), text) }.getOrNull()
            ?: return false
        if (parsed.version <= 0) return false
        proPack = parsed
        return true
    }

    fun install(p: AgentPack?) {
        pack = p
    }

    fun clear() {
        pack = null
        // 退出登录/清账号数据时免费包与 pro 包一起清（见 ContentSyncRepository.clearCloudContent）
        proPack = null
    }

    /** 只清会员 pro 包（非会员/退出会员/服务端 403 时调用）；免费包保留。 */
    fun clearPro() {
        proPack = null
    }

    fun isLoaded(): Boolean = pack != null

    fun loadedVersion(): Int = pack?.version ?: 0

    fun isProLoaded(): Boolean = proPack != null

    fun loadedProVersion(): Int = proPack?.version ?: 0

    /** 工具说明；没有则 null（调用方回退到内置短句）。pro 优先。 */
    fun toolDescription(name: String): String? =
        proPack?.toolMeta?.get(name)?.description?.takeIf { it.isNotBlank() }
            ?: pack?.toolMeta?.get(name)?.description?.takeIf { it.isNotBlank() }

    /** 该工具的所有参数说明（可能为空）。pro 覆盖免费包的同名参数。 */
    fun toolParamDescriptions(name: String): Map<String, String> {
        val base = pack?.toolMeta?.get(name)?.params.orEmpty()
        val pro = proPack?.toolMeta?.get(name)?.params.orEmpty()
        return if (pro.isEmpty()) base else base + pro
    }

    /** 智能体提示词（planner / requirement / subagent_* …）；没有则 null。pro 优先。 */
    fun prompt(key: String): String? =
        proPack?.prompts?.get(key)?.takeIf { it.isNotBlank() }
            ?: pack?.prompts?.get(key)?.takeIf { it.isNotBlank() }

    /** 领域正文（detection_matrix / frida_guide …）；没有则 null。pro 优先。 */
    fun text(key: String): String? =
        proPack?.texts?.get(key)?.takeIf { it.isNotBlank() }
            ?: pack?.texts?.get(key)?.takeIf { it.isNotBlank() }

    /** 方便测试/探针：当前包的键数量。 */
    fun stats(): Map<String, Int> = mapOf(
        "tools" to (pack?.toolMeta?.size ?: 0),
        "prompts" to (pack?.prompts?.size ?: 0),
        "texts" to (pack?.texts?.size ?: 0),
        "proTools" to (proPack?.toolMeta?.size ?: 0),
        "proPrompts" to (proPack?.prompts?.size ?: 0),
        "proTexts" to (proPack?.texts?.size ?: 0),
    )

    /**
     * 把云端参数说明合并进本地 schema：**只给 properties[*] 补 description**，
     * 结构（type/required/enum…）一个字都不动——云端发错字最多是说明难看，不会让工具调不通。
     *
     * @param local 客户端内置的 schema（已无长说明）。
     */
    fun mergeParamDescriptions(toolName: String, local: JsonObject): JsonObject {
        // pro 优先、**按参数名逐项回退**：会员包覆盖同名参数说明，其余参数仍用免费包的。
        // （两份 entry 都可能存在同一工具；只整条取 pro 会丢掉 base 独有的参数说明。）
        val proEntry = proPack?.toolMeta?.get(toolName)
        val baseEntry = pack?.toolMeta?.get(toolName)
        if (proEntry == null && baseEntry == null) return local
        val props = local["properties"] as? JsonObject ?: return local
        var changed = false
        val newProps = LinkedHashMap<String, JsonElement>(props.size)
        for ((paramName, value) in props) {
            val desc = proEntry?.params?.get(paramName) ?: baseEntry?.params?.get(paramName)
            val obj = value as? JsonObject
            if (desc.isNullOrBlank() || obj == null) {
                newProps[paramName] = value
                continue
            }
            newProps[paramName] = JsonObject(obj + mapOf("description" to JsonPrimitive(desc)))
            changed = true
        }
        if (!changed) return local
        return JsonObject(local + mapOf("properties" to JsonObject(newProps)))
    }
}
