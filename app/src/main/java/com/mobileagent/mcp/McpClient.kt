package com.mobileagent.mcp

import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * MCP (Model Context Protocol) 客户端：JSON-RPC 2.0 over Streamable HTTP。
 *
 * **会话常驻**（用户要求：MCP 开着就一直开着，不要用完就关）：
 * - 每台服务器只 initialize 一次，之后 tools/list、tools/call 全部复用同一个
 *   `Mcp-Session-Id`，不再每次调用重新握手（更快，也让服务器侧的有状态会话真正有意义）；
 * - 后台每 [KEEPALIVE_INTERVAL_MS] 发一次 `ping` 保活，避免空闲被服务器/网关回收；
 * - 服务器重启或会话失效（HTTP 404/410、session not found）时自动重建一次并重试，调用方无感；
 * - 服务器被删除/关闭时用 [forget] 主动释放，不留悬挂会话。
 *
 * 响应同时兼容 application/json 与 text/event-stream（SSE）两种形式。
 */
@Singleton
class McpClient @Inject constructor(
    private val json: Json,
    private val http: OkHttpClient,
) {

    companion object {
        const val CLIENT_PROTOCOL = "2025-06-18"
        private const val TIMEOUT_SECONDS = 45L

        /** 保活间隔（4 分钟）：比大多数网关的空闲回收阈值都短。 */
        private const val KEEPALIVE_INTERVAL_MS = 4 * 60 * 1000L
    }

    /** 一条常驻会话；key = 地址 + 请求头指纹（同服务器不同 Key 算两条）。 */
    private class Session(
        val url: String,
        val headers: Map<String, String>,
    ) {
        val lock = Any()

        @Volatile var sessionId: String? = null
        @Volatile var serverName: String? = null
        @Volatile var protocolVersion: String? = null
        @Volatile var lastUsedAt: Long = System.currentTimeMillis()
    }

    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Session>()

    private val keepAliveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var keepAliveJob: Job? = null

    /** 当前保持着的会话数（0 = 没有任何常驻连接）。 */
    fun sessionCount(): Int = sessions.values.count { it.sessionId != null }

    /** 主动释放一台服务器的会话（删除服务器 / 关闭开关时调用）。 */
    fun forget(url: String, headers: Map<String, String>) {
        sessions.remove(sessionKey(url, headers))
    }

    /** 2026-10-28 放松风控后仍要求：MCP 服务器地址必须是 http/https（否则 OkHttp 无法建连）。 */
    private fun requireHttpUrl(url: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw IllegalArgumentException("MCP 地址需要以 http:// 或 https:// 开头：$url")
        }
    }

    /** 释放全部会话（进程退出/调试用）。 */
    fun forgetAll() {
        sessions.clear()
    }

    /** 连接并拉取工具列表（复用常驻会话，不会每次重新握手）。 */
    suspend fun connect(
        url: String,
        headers: Map<String, String>,
        allowPrivate: Boolean,
    ): Result<McpConnectResult> = withContext(Dispatchers.IO) {
        runCatching {
            // 2026-10-28 放松：不再做 SSRF/私网/明文拦截；只要求是 http(s) 地址（否则连不上）
            requireHttpUrl(url)
            val session = sessionFor(url, headers)
            val tools = withSession(session) { sessionId ->
                val toolsResult = rpc(url, headers, sessionId, "tools/list", buildJsonObject { }, id = 2)
                val toolsArray = (toolsResult?.get("tools") as? JsonArray) ?: JsonArray(emptyList())
                toolsArray.mapNotNull { element ->
                    val obj = element as? JsonObject ?: return@mapNotNull null
                    val name = (obj["name"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                    McpToolDef(
                        name = name,
                        description = (obj["description"] as? JsonPrimitive)?.content.orEmpty(),
                        inputSchema = (obj["inputSchema"] as? JsonObject) ?: JsonObject(emptyMap()),
                    )
                }
            }
            McpConnectResult(
                serverName = session.serverName,
                protocolVersion = session.protocolVersion,
                tools = tools,
            )
        }
    }

    /** 调用工具（复用常驻会话；会话被服务器回收时自动重建一次并重试）。 */
    suspend fun callTool(
        url: String,
        headers: Map<String, String>,
        allowPrivate: Boolean,
        toolName: String,
        argumentsJson: String,
    ): Result<McpCallResult> = withContext(Dispatchers.IO) {
        runCatching {
            requireHttpUrl(url)
            val session = sessionFor(url, headers)
            val args = parseArguments(argumentsJson)
            val params = buildJsonObject {
                put("name", toolName)
                put("arguments", args)
            }
            withSession(session) { sessionId ->
                val result = rpc(url, headers, sessionId, "tools/call", params, id = 2)
                    ?: throw IOException("MCP 服务器未返回 tools/call 结果")
                val isError = (result["isError"] as? JsonPrimitive)?.content?.toBoolean() ?: false
                McpCallResult(isError = isError, text = renderContent(result, json))
            }
        }
    }

    // ---------- 内部实现 ----------

    private fun sessionKey(url: String, headers: Map<String, String>): String =
        url + "|" + headers.toSortedMap().entries.joinToString("&") { it.key + "=" + it.value }

    private fun sessionFor(url: String, headers: Map<String, String>): Session =
        sessions.getOrPut(sessionKey(url, headers)) { Session(url, headers) }

    /** 复用会话；没有就 initialize 一次（同一会话并发调用也只会握手一次）。 */
    private fun ensureSession(session: Session): String? = synchronized(session.lock) {
        session.sessionId?.let { return it }
        val params = buildJsonObject {
            put("protocolVersion", CLIENT_PROTOCOL)
            putJsonObject("capabilities") { }
            putJsonObject("clientInfo") {
                put("name", "KAI")
                put("version", "0.2.0")
            }
        }
        val (result, sessionId) = rpcFull(session.url, session.headers, null, "initialize", params, id = 1)
        session.protocolVersion = (result?.get("protocolVersion") as? JsonPrimitive)?.content
        session.serverName = ((result?.get("serverInfo") as? JsonObject)?.get("name") as? JsonPrimitive)?.content
        session.sessionId = sessionId
        session.lastUsedAt = System.currentTimeMillis()
        // 通知服务器初始化完成（无 id 的通知，部分服务器返回 202 空响应）
        runCatching { rpcFull(session.url, session.headers, sessionId, "notifications/initialized", null, id = null) }
        startKeepAlive()
        sessionId
    }

    /** 在常驻会话上执行一次调用；会话被服务器回收时重建一次再重试。 */
    private fun <T> withSession(session: Session, block: (String?) -> T): T {
        val sessionId = ensureSession(session)
        return try {
            block(sessionId)
        } catch (t: Throwable) {
            if (!isSessionGone(t)) throw t
            session.sessionId = null
            block(ensureSession(session))
        }
    }

    /** 服务器重启 / 会话超时的典型信号（HTTP 404、410，或明确的 session 失效文案）。 */
    private fun isSessionGone(t: Throwable): Boolean {
        val message = (t.message ?: "").lowercase()
        if (message.contains("http 404") || message.contains("http 410")) return true
        if (!message.contains("session")) return false
        return message.contains("expired") || message.contains("not found") ||
            message.contains("unknown") || message.contains("invalid")
    }

    private fun startKeepAlive() {
        if (keepAliveJob?.isActive == true) return
        keepAliveJob = keepAliveScope.launch {
            while (isActive) {
                delay(KEEPALIVE_INTERVAL_MS)
                runCatching { pingAll() }
                if (sessions.isEmpty()) break
            }
        }
    }

    /**
     * 对所有活跃会话发一次 `ping` 保活（MCP 协议自带的方法），避免空闲被服务器/网关回收。
     * 返回保活成功的台数；失败的会话直接丢掉（下次调用会自动重建），不抛错。
     */
    fun pingAll(): Int {
        var alive = 0
        sessions.values.forEach { session ->
            val sessionId = session.sessionId ?: return@forEach
            val attempt = runCatching {
                rpc(session.url, session.headers, sessionId, "ping", buildJsonObject { }, id = 3)
            }
            val failure = attempt.exceptionOrNull()
            val message = failure?.message.orEmpty()
            when {
                failure == null -> {
                    session.lastUsedAt = System.currentTimeMillis()
                    alive++
                }
                // 服务器没实现 ping（JSON-RPC -32601）：会话本身是好的，保留
                message.contains("32601") || message.contains("method not found", ignoreCase = true) -> {
                    session.lastUsedAt = System.currentTimeMillis()
                    alive++
                }
                else -> session.sessionId = null
            }
        }
        return alive
    }

    private fun rpc(
        url: String,
        headers: Map<String, String>,
        sessionId: String?,
        method: String,
        params: JsonObject?,
        id: Int,
    ): JsonObject? = rpcFull(url, headers, sessionId, method, params, id).first

    private fun rpcFull(
        url: String,
        headers: Map<String, String>,
        sessionId: String?,
        method: String,
        params: JsonObject?,
        id: Int?,
    ): Pair<JsonObject?, String?> {
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            if (id != null) put("id", id)
            put("method", method)
            if (params != null) put("params", params)
        }
        val builder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
        sessionId?.let { builder.header("Mcp-Session-Id", it) }
        headers.forEach { (key, value) -> builder.header(key, value) }
        val request = builder.post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val call = http.newCall(request)
        call.timeout().timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        call.execute().use { response ->
            val contentType = response.header("Content-Type")
            val body = response.body?.string().orEmpty()
            val newSessionId = response.header("Mcp-Session-Id") ?: sessionId
            if (!response.isSuccessful) {
                // 通知类请求（202）没有响应体，属正常
                if (id == null && response.code in 200..299) return null to newSessionId
                throw IOException("HTTP ${response.code}：${body.take(300).ifBlank { "无响应体" }}")
            }
            if (id == null) return null to newSessionId
            val message = McpResponseParser.extractMessage(json, contentType, body, id)
                ?: throw IOException("MCP 响应无法解析（Content-Type: ${contentType ?: "未知"}）")
            (message["error"] as? JsonObject)?.let { error ->
                val msg = (error["message"] as? JsonPrimitive)?.content ?: error.toString()
                throw IOException("MCP 错误：$msg")
            }
            val result = message["result"]
            return (result as? JsonObject) to newSessionId
        }
    }

    private fun parseArguments(raw: String): JsonElement {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return JsonObject(emptyMap())
        return try {
            val element = json.parseToJsonElement(trimmed)
            if (element is JsonNull) JsonObject(emptyMap()) else element
        } catch (t: Throwable) {
            // 参数不是合法 JSON 时包一层，避免直接失败
            buildJsonObject { put("input", trimmed) }
        }
    }

    private fun renderContent(result: JsonObject, json: Json): String {
        val content = result["content"] as? JsonArray ?: return result.toString()
        val pieces = ArrayList<String>()
        for (element in content) {
            val obj = element as? JsonObject ?: continue
            val type = (obj["type"] as? JsonPrimitive)?.content
            when (type) {
                "text" -> (obj["text"] as? JsonPrimitive)?.content?.let { pieces.add(it) }
                "resource" -> pieces.add(obj["resource"]?.toString() ?: "")
                else -> pieces.add(obj.toString())
            }
        }
        return if (pieces.isEmpty()) result.jsonObject.toString() else pieces.joinToString("\n")
    }
}

/** 解析 MCP 响应体（JSON 或 SSE）。纯函数，便于单测。 */
object McpResponseParser {

    fun extractMessage(json: Json, contentType: String?, body: String, expectedId: Int): JsonObject? {
        val isSse = contentType?.contains("text/event-stream", ignoreCase = true) == true
        if (!isSse) {
            return (try {
                json.parseToJsonElement(body) as? JsonObject
            } catch (t: Throwable) {
                null
            })
        }
        // SSE：逐行取 data: 负载，优先返回 id 匹配的那条
        var fallback: JsonObject? = null
        body.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) return@forEach
            val payload = trimmed.removePrefix("data:").trim()
            if (payload.isEmpty() || payload == "[DONE]") return@forEach
            val obj = try {
                json.parseToJsonElement(payload) as? JsonObject
            } catch (t: Throwable) {
                null
            } ?: return@forEach
            val id = (obj["id"] as? JsonPrimitive)?.content?.toIntOrNull()
            if (id == expectedId) return obj
            if (fallback == null && (obj["result"] != null || obj["error"] != null)) fallback = obj
        }
        return fallback
    }
}
