package com.mobileagent.data.repo

import android.content.Context
import com.mobileagent.agent.SubagentRunner
import com.mobileagent.data.remote.KaiAccountClient
import com.mobileagent.llm.LlmConfig
import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.LlmToolCall
import com.mobileagent.llm.LlmToolDef
import com.mobileagent.llm.ProviderProtocol
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * P0-2（第三版）：服务端执行编排 + 服务端执行模型调用。
 *
 * 子代理/付费执行不再在手机上“想跑就跑”：
 *   1) POST /api/kai/run/start  → 服务端校验 plan/features，返回 run_token + 服务端编排文本；
 *   2) POST /api/kai/run/check  → 换一次性 permit（服务端扣步数额度）；
 *   3) 每次模型调用 POST /api/kai/run/execute → **服务端代调模型**（BYOK：用户自己的 Key
 *      随请求临时上传、内存用完即弃、不落库）。客户端只拿结果，不能本地伪造执行。
 *
 * 免费/未授权账号在第一步 403；伪造 run_token 在 run/execute 被 403。
 */
@Singleton
class RunGuard @Inject constructor(
    @ApplicationContext private val context: Context,
    private val client: KaiAccountClient,
    private val account: KaiAccountRepository,
) {

    data class Authorization(
        val runToken: String,
        val permit: String,
        val orchestration: KaiAccountClient.RunOrchestration,
    )

    /** 连续瞬时失败后的冷却截止时间：避免模型在同一次任务里反复重派子代理。 */
    @Volatile
    private var subagentBusyUntilMs: Long = 0L

    /** 申请一次执行许可；失败（未登录/无权益/网络）一律 fail-closed。 */
    suspend fun authorize(mode: String, action: String): Result<Authorization> {
        val token = account.currentTokenOrNull()
            ?: return Result.failure(IllegalStateException("需要登录"))
        // 刚失败过（服务端 5xx/网络抖动）→ 直接返回可读提示，别让模型连续重试刷屏。
        if (SubagentRetry.cooldownRemainingMs(subagentBusyUntilMs, System.currentTimeMillis()) > 0) {
            return Result.failure(IllegalStateException(COOLDOWN_MARKER))
        }
        // P1-1：会员端点要求 ent_token；没有/快过期就现拉一次，避免用户刚登录就点执行被 403。
        if (com.mobileagent.security.EntitlementTokenStore.needsRefresh()) {
            runCatching {
                client.fetchEntToken(token).onSuccess {
                    com.mobileagent.security.EntitlementTokenStore.update(it.token, it.expEpochSec)
                }
            }
        }
        var lastFailure: Throwable? = null
        for (attempt in 0 until SubagentRetry.MAX_ATTEMPTS) {
            val result = runCatching {
                val start = client.runStart(token, mode).getOrElse { throw it }
                val permit = client.runCheck(token, start.runToken, action).getOrElse { throw it }
                Authorization(start.runToken, permit, start.orchestration)
            }
            result.getOrNull()?.let {
                subagentBusyUntilMs = 0L
                return Result.success(it)
            }
            lastFailure = result.exceptionOrNull()
            val transient = SubagentRetry.isTransientMessage(lastFailure?.message.orEmpty())
            if (!transient) return Result.failure(lastFailure!!)
            if (attempt < SubagentRetry.MAX_ATTEMPTS - 1) {
                delay(SubagentRetry.backoffMs(attempt))
            }
        }
        // 自动重试仍失败：进入 1 分钟冷却，提示模型直接自己做（不要继续派子代理）。
        subagentBusyUntilMs = System.currentTimeMillis() + SubagentRetry.COOLDOWN_MS
        return Result.failure(lastFailure ?: IllegalStateException("子代理服务暂时不可用"))
    }

    /**
     * P0-2：服务端执行一次模型调用（OpenAI 兼容协议）。
     * config 来自用户自己的渠道设置；api_key 仅本次请求临时上传，服务端不落库。
     */
    suspend fun complete(
        runToken: String,
        config: LlmConfig,
        messages: List<LlmMessage>,
        tools: List<LlmToolDef>,
    ): Result<SubagentRunner.Reply> {
        if (config.protocol != ProviderProtocol.OPENAI) {
            return Result.failure(
                IllegalStateException("子代理暂不支持该渠道，请切换到 OpenAI 兼容渠道后再试"),
            )
        }
        val token = account.currentTokenOrNull()
            ?: return Result.failure(IllegalStateException("需要登录"))
        val body = buildJsonObject {
            put("run_token", runToken)
            putJsonObject("api") {
                put("base_url", config.baseUrl)
                put("api_key", config.apiKey)
                put("model", config.model)
            }
            put("messages", messagesJson(messages))
            if (tools.isNotEmpty()) put("tools", toolsJson(tools))
        }.toString()
        val root = client.runExecute(token, body).getOrElse { return Result.failure(it) }
        return runCatching {
            val text = root["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val calls = ArrayList<LlmToolCall>()
            (root["tool_calls"] as? kotlinx.serialization.json.JsonArray)?.forEach { item ->
                val o = item.jsonObject
                calls.add(
                    LlmToolCall(
                        id = o["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        name = o["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        arguments = o["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}",
                    ),
                )
            }
            val usage = root["usage"]?.jsonObject
            SubagentRunner.Reply(
                text = text,
                toolCalls = calls,
                usage = SubagentRunner.Usage(
                    promptTokens = usage?.get("prompt_tokens")?.jsonPrimitive?.intOrNull ?: 0,
                    completionTokens = usage?.get("completion_tokens")?.jsonPrimitive?.intOrNull ?: 0,
                    cachedTokens = 0,
                ),
            )
        }.recoverCatching { t ->
            throw IllegalStateException("执行失败，请稍后重试")
        }.let { it }
    }

    private fun messagesJson(messages: List<LlmMessage>) = buildJsonArray {
        messages.forEach { m ->
            add(buildJsonObject {
                put("role", m.role.wire)
                m.content?.let { put("content", it) }
                if (m.toolCalls.isNotEmpty()) {
                    putJsonArray("tool_calls") {
                        m.toolCalls.forEach { c ->
                            add(buildJsonObject {
                                put("id", c.id)
                                put("type", "function")
                                putJsonObject("function") {
                                    put("name", c.name)
                                    put("arguments", c.arguments)
                                }
                            })
                        }
                    }
                }
                m.toolCallId?.let { put("tool_call_id", it) }
                m.toolName?.let { put("name", it) }
            })
        }
    }

    private fun toolsJson(tools: List<LlmToolDef>) = buildJsonArray {
        tools.forEach { t ->
            add(buildJsonObject {
                put("type", "function")
                putJsonObject("function") {
                    put("name", t.name)
                    put("description", t.description)
                    put("parameters", t.parametersJson)
                }
            })
        }
    }

    /** 收尾（失败静默：不影响用户当前任务）。 */
    suspend fun finish(runToken: String) {
        val token = account.currentTokenOrNull() ?: return
        runCatching { client.runFinish(token, runToken) }
    }

    companion object {
        /** 服务端繁忙冷却期的内部标记（不直接展示给用户）。 */
        private const val COOLDOWN_MARKER = "subagent_busy_cooldown"

        /** 把服务端错误转成用户能看懂的一句话（用于工具返回）。 */
        fun friendly(t: Throwable): String {
            val msg = t.message.orEmpty()
            return when {
                msg.contains("feature_required") -> "这是会员功能，当前账号未开通或未授权"
                msg.contains("run_quota_exceeded") -> "本次执行的步数额度已用完，请重新开始任务"
                msg.contains("run_token_invalid") || msg.contains("run_not_found") ->
                    "执行许可失效，请重新开始任务"
                // 2026-11-02：服务端已给中文可操作提示（渠道非 https / 内网 / 策略限制），直接透传。
                msg.contains("当前模型渠道") -> msg
                // 旧版服务端仍返回英文策略词：翻成用户能执行的中文（换渠道或关子代理）。
                msg.contains("base_url host not in allowlist") || msg.contains("base_url must be https") ->
                    "当前模型渠道不支持子代理（该功能需要 https 公网渠道）。请换一个渠道，或关闭子代理继续用主对话。"
                msg.contains("需要登录") -> msg
                msg.contains(COOLDOWN_MARKER) ->
                    "子代理暂时繁忙，已自动重试仍失败；先别重试子代理，直接用文件/命令/联网工具串行做完即可。"
                msg.contains("http 500") || msg.contains("http 502") ||
                    msg.contains("http 503") || msg.contains("http 504") ||
                    msg.contains("服务器忙") || msg.contains("timeout") ->
                    "子代理暂时繁忙，已自动重试仍失败；这次先用文件/命令/联网工具串行做完，稍后可以再试子代理。"
                else -> "暂时无法开始这次执行，请稍后重试"
            }
        }

        /** 这次失败是否属于“服务端/网络暂时忙”——是的话工具应提示模型直接自己做，而不是反复重派。 */
        fun shouldFallbackToSelf(t: Throwable): Boolean {
            val msg = t.message.orEmpty()
            return msg.contains(COOLDOWN_MARKER) ||
                SubagentRetry.isTransientMessage(msg) ||
                msg.contains("子代理服务")
        }
    }
}
