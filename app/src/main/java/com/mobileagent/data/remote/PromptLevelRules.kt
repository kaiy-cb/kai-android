package com.mobileagent.data.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 云端「**每档专属执行策略**」`level_rules`（prompt_pack v45，2026-10-28）。
 *
 * 服务端契约（`GET /api/kai/content/prompt_pack`）：
 * ```
 * "level_rules": { "fast": "...", "standard": "...", "expert": "...", "auto": "..." }
 * ```
 * 客户端只认这 4 个 key；单段超过 [MAX_CHARS] 截断；其它 key/非字符串值/解析失败一律忽略
 * （**按空处理，绝不抛**，保证拉取失败时回退现有本地文案，不会出现"没有规则"）。
 *
 * 这里同时是**进程内缓存**（与 `CloudPackStore` 同一套路）：ContentSync 拉取后 install，
 * SystemPrompt 按本轮实际档位同步读取（热路径只读 `@Volatile` map，不碰磁盘）。
 */
object PromptLevelRules {

    /** 与契约一致的 4 个档位 key（顺序固定，便于单测/日志）。 */
    val KEYS: List<String> = listOf("fast", "standard", "expert", "auto")

    /** 单段策略的长度上限（超出截断，防止异常内容撑爆 system prompt）。 */
    const val MAX_CHARS = 4_000

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Volatile
    private var rules: Map<String, String> = emptyMap()

    /**
     * 规整一份 map：只保留 4 个 key、去空白、空串丢弃、超长截断。
     * 纯函数，供网络解析 / 缓存解码 / 单测共用。
     */
    fun sanitize(raw: Map<String, String>?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>(KEYS.size)
        for (key in KEYS) {
            val text = raw[key]?.trim().orEmpty()
            if (text.isEmpty()) continue
            out[key] = text.take(MAX_CHARS)
        }
        return out
    }

    /** 解析 wire 里的 `level_rules` 对象；不是对象/不是字符串值 → 忽略（返回空 map）。 */
    fun parseWire(element: JsonElement?): Map<String, String> {
        val obj = element as? JsonObject ?: return emptyMap()
        val raw = LinkedHashMap<String, String>()
        obj.forEach { (key, value) ->
            // 必须是字符串：JsonNull/数字/布尔都不算策略正文（JsonNull 的 content 是 "null"，
            // 不判 isString 会把它当规则注入——这里显式排除）。
            val prim = value as? JsonPrimitive ?: return@forEach
            if (!prim.isString) return@forEach
            raw[key] = prim.content
        }
        return sanitize(raw)
    }

    /** 缓存编码：`{"fast":"...","standard":"..."}`（空 map → `{}`，表示"已拉过但没有策略"）。 */
    fun encode(map: Map<String, String>?): String =
        buildJsonObject {
            sanitize(map).forEach { (key, text) -> put(key, text) }
        }.toString()

    /** 缓存解码：任何坏数据（截断/非 JSON/非对象）都返回空 map，不抛。 */
    fun decode(rawJson: String?): Map<String, String> {
        val text = rawJson?.trim().orEmpty()
        if (text.isEmpty()) return emptyMap()
        val element = runCatching { json.parseToJsonElement(text) }.getOrNull() ?: return emptyMap()
        return parseWire(element)
    }

    /** 安装进进程内缓存（ContentSync 拉取成功后调用；''/'{}' = 清空）。 */
    fun install(rawJson: String?) {
        rules = decode(rawJson)
    }

    fun installRules(map: Map<String, String>?) {
        rules = sanitize(map)
    }

    fun clear() {
        rules = emptyMap()
    }

    /** 当前缓存快照（SystemPrompt 默认读取源；调试/测试用）。 */
    fun snapshot(): Map<String, String> = rules

    /** 按档位 key（fast/standard/expert/auto）取策略；没有/空 → null。 */
    fun forLevel(levelId: String?): String? {
        val key = levelId?.trim()?.lowercase().orEmpty()
        if (key.isEmpty()) return null
        return rules[key]?.takeIf { it.isNotBlank() }
    }
}
