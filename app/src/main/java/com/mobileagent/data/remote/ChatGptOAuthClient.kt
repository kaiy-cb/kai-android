package com.mobileagent.data.remote

import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * ChatGPT / Codex 订阅账号的网络部分：设备码登录（发起 + 轮询）、刷新、用量。
 *
 * 独立 OkHttpClient（不带 KAI 全局签名拦截器）；错误归类成用户可读文案。
 */
@Singleton
class ChatGptOAuthClient @Inject constructor() {

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    /** 第一步：申请设备码（用户拿 user_code 去网页授权）。 */
    suspend fun requestDeviceCode(): Result<ChatGptOAuth.DeviceCode> = withContext(Dispatchers.IO) {
        runCatching {
            val form = FormBody.Builder()
                .add("client_id", ChatGptOAuth.CLIENT_ID)
                .add("scope", ChatGptOAuth.SCOPE)
                .build()
            val request = Request.Builder()
                .url(ChatGptOAuth.DEVICE_CODE_URL)
                .header("Accept", "application/json")
                .post(form)
                .build()
            http.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error(apiErrorMessage(resp.code, text))
                ChatGptOAuth.parseDeviceCode(text) ?: error("登录码返回格式异常，请重试")
            }
        }
    }

    sealed interface PollResult {
        data class Success(val tokens: ChatGptOAuth.Tokens) : PollResult
        data object Pending : PollResult
        data object SlowDown : PollResult
        data class Failed(val message: String) : PollResult
    }

    /** 第二步：轮询一次 token（UI 按 interval 循环调用，直到 Success/Failed/超时）。 */
    suspend fun pollToken(deviceCode: String): PollResult = withContext(Dispatchers.IO) {
        runCatching {
            val form = FormBody.Builder()
                .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                .add("device_code", deviceCode)
                .add("client_id", ChatGptOAuth.CLIENT_ID)
                .build()
            val request = Request.Builder()
                .url(ChatGptOAuth.TOKEN_URL)
                .header("Accept", "application/json")
                .post(form)
                .build()
            http.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val tokens = ChatGptOAuth.parseTokenResponse(text)
                    return@use tokens?.let { PollResult.Success(it) }
                        ?: PollResult.Failed("登录返回缺少 access_token")
                }
                val errorCode = runCatching {
                    Json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.contentOrNull
                }.getOrNull().orEmpty()
                when (errorCode) {
                    "authorization_pending" -> PollResult.Pending
                    "slow_down" -> PollResult.SlowDown
                    "expired_token" -> PollResult.Failed("登录码已过期，请重新点击登录")
                    "access_denied" -> PollResult.Failed("你取消了授权")
                    else -> PollResult.Failed(apiErrorMessage(resp.code, text))
                }
            }
        }.getOrElse { PollResult.Failed(it.message ?: "网络错误，请重试") }
    }

    /** 刷新 access token。 */
    suspend fun refresh(refreshToken: String): Result<ChatGptOAuth.Tokens> = withContext(Dispatchers.IO) {
        runCatching {
            val form = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", refreshToken)
                .add("client_id", ChatGptOAuth.CLIENT_ID)
                .build()
            val request = Request.Builder()
                .url(ChatGptOAuth.TOKEN_URL)
                .header("Accept", "application/json")
                .post(form)
                .build()
            http.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("登录已过期，请重新登录 ChatGPT")
                ChatGptOAuth.parseTokenResponse(text) ?: error("刷新登录态返回格式异常")
            }
        }
    }

    /** 查询 ChatGPT/Codex 订阅用量（5 小时/本周）。 */
    suspend fun queryUsage(
        accessToken: String,
        accountId: String,
    ): Result<List<ChatGptOAuth.UsageWindow>> = withContext(Dispatchers.IO) {
        runCatching {
            val builder = Request.Builder()
                .url(ChatGptOAuth.USAGE_URL)
                .header("Authorization", "Bearer $accessToken")
                .header("originator", ChatGptOAuth.ORIGINATOR)
                .header("OpenAI-Beta", ChatGptOAuth.BETA_HEADER)
                .header("Accept", "application/json")
            if (accountId.isNotBlank()) builder.header("chatgpt-account-id", accountId)
            http.newCall(builder.get().build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                when {
                    resp.isSuccessful -> ChatGptOAuth.parseUsage(text)
                    resp.code == 401 || resp.code == 403 -> error("登录已过期或被拒绝，请重新登录 ChatGPT")
                    resp.code == 429 -> error("查询太频繁，请稍后再试")
                    else -> error("查询额度失败，请稍后重试")
                }
            }
        }
    }

    /**
     * 把 OpenAI 的错误体翻译成人能看懂的话（尤其是地区限制：
     * `unsupported_country_region_territory` — 中国大陆网络会直接 403，不是代码 bug）。
     */
    internal fun apiErrorMessage(code: Int, body: String): String {
        val errorObj = runCatching {
            Json.parseToJsonElement(body).jsonObject["error"] as? kotlinx.serialization.json.JsonObject
        }.getOrNull()
        val errCode = errorObj?.get("code")?.jsonPrimitive?.contentOrNull.orEmpty()
        val errMsg = errorObj?.get("message")?.jsonPrimitive?.contentOrNull.orEmpty()
        return when {
            errCode == "unsupported_country_region_territory" ||
                errMsg.contains("not supported", ignoreCase = true) ->
                "当前网络/地区被 OpenAI 拒绝：需要能访问 ChatGPT 的网络（代理/海外网络）后再登录"
            errCode.isNotBlank() ->
                "OpenAI 登录失败：$errCode" + if (errMsg.isNotBlank()) "（$errMsg）" else ""
            code == 401 || code == 403 -> "OpenAI 拒绝了登录请求，请稍后重试"
            code == 429 -> "登录太频繁，请稍后再试"
            else -> "登录请求失败，请稍后重试"
        }
    }
}
