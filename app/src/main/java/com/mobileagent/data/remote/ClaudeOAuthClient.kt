package com.mobileagent.data.remote

import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Claude Code 订阅账号的网络部分：授权码换 token / 刷新 token / 查询额度。
 *
 * 用独立 OkHttpClient（不带 KAI 全局的安装包签名拦截器），避免把本机内部头带给第三方。
 * 纯解析逻辑在 [ClaudeOAuth]；本类只负责网络与错误归类。
 */
@Singleton
class ClaudeOAuthClient @Inject constructor() {

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    /** 授权码换 access/refresh token。token 端点新老地址都试（平台迁移期）。 */
    suspend fun exchangeCode(
        code: String,
        verifier: String,
        state: String,
    ): Result<ClaudeOAuth.Tokens> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("grant_type", "authorization_code")
                put("client_id", ClaudeOAuth.CLIENT_ID)
                put("code", code)
                put("code_verifier", verifier)
                put("redirect_uri", ClaudeOAuth.REDIRECT_URI)
                if (state.isNotBlank()) put("state", state)
            }.toString()
            val response = postToken(body)
            ClaudeOAuth.parseTokenResponse(response)
                ?: error("登录返回里没有 access_token")
        }
    }

    /** 刷新 access token（refresh_token 换新的 access/refresh）。 */
    suspend fun refresh(refreshToken: String): Result<ClaudeOAuth.Tokens> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("grant_type", "refresh_token")
                put("client_id", ClaudeOAuth.CLIENT_ID)
                put("refresh_token", refreshToken)
            }.toString()
            val response = postToken(body)
            ClaudeOAuth.parseTokenResponse(response)
                ?: error("刷新登录态失败：返回里没有 access_token")
        }
    }

    /** 查询 5 小时/周额度（未公开文档接口；失败归类成用户可读文案）。 */
    suspend fun queryUsage(accessToken: String): Result<List<ClaudeOAuth.UsageWindow>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url(ClaudeOAuth.USAGE_URL)
                    .header("Authorization", "Bearer $accessToken")
                    .header("anthropic-beta", ClaudeOAuth.BETA_HEADER)
                    .header("Accept", "application/json")
                    .get()
                    .build()
                http.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    when {
                        response.isSuccessful -> ClaudeOAuth.parseUsage(text)
                        response.code == 401 || response.code == 403 ->
                            error("登录已过期或被拒绝，请重新登录 Claude")
                        response.code == 429 -> error("查询太频繁，请稍后再试")
                        else -> error("查询额度失败，请稍后重试")
                    }
                }
            }
        }

    private fun postToken(body: String): String {
        val urls = listOf(ClaudeOAuth.TOKEN_URL, ClaudeOAuth.TOKEN_URL_LEGACY)
        var lastError: Throwable? = null
        for (url in urls) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .post(body.toRequestBody(jsonMedia))
                    .build()
                http.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (response.isSuccessful) return text
                    lastError = IllegalStateException(errorMessage(response.code, text))
                    // 只有"端点不存在"才试老地址；4xx 参数错误换地址也没用
                    if (response.code != 404 && response.code != 405) throw lastError!!
                }
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("登录失败，请稍后重试")
    }

    private fun errorMessage(code: Int, body: String): String {
        val snippet = body.replace(Regex("\\s+"), " ").take(160)
        val base = when (code) {
            400 -> "登录失败（授权码无效或已使用，请重新登录）"
            401, 403 -> "登录被拒绝（授权码/账号问题），请重新登录"
            429 -> "登录太频繁，请稍后再试"
            else -> "登录失败，请稍后重试"
        }
        return if (snippet.isBlank()) base else "$base：$snippet"
    }
}
