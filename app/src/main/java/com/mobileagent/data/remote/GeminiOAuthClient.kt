package com.mobileagent.data.remote

import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Gemini CLI（Google 账号）的网络部分：授权码换 token / 刷新 / 项目发现 / 额度查询。
 * 独立 OkHttpClient（不带 KAI 全局签名拦截器）。
 */
@Singleton
class GeminiOAuthClient @Inject constructor() {

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    suspend fun exchangeCode(
        code: String,
        verifier: String,
        redirectUri: String,
    ): Result<GeminiOAuth.Tokens> = withContext(Dispatchers.IO) {
        runCatching {
            check(GeminiOAuth.isConfigured) {
                "未配置 Google OAuth 客户端：请填写 GeminiOAuth.CLIENT_ID / CLIENT_SECRET；也可改用 API Key 方式"
            }
            val form = FormBody.Builder()
                .add("code", code)
                .add("client_id", GeminiOAuth.CLIENT_ID)
                .add("client_secret", GeminiOAuth.CLIENT_SECRET)
                .add("redirect_uri", redirectUri)
                .add("grant_type", "authorization_code")
                .add("code_verifier", verifier)
                .build()
            val request = Request.Builder()
                .url(GeminiOAuth.TOKEN_URL)
                .header("Accept", "application/json")
                .post(form)
                .build()
            http.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error(googleError(resp.code, text))
                GeminiOAuth.parseTokenResponse(text) ?: error("登录返回里没有 access_token")
            }
        }
    }

    suspend fun refresh(refreshToken: String): Result<GeminiOAuth.Tokens> = withContext(Dispatchers.IO) {
        runCatching {
            check(GeminiOAuth.isConfigured) {
                "未配置 Google OAuth 客户端：请填写 GeminiOAuth.CLIENT_ID / CLIENT_SECRET；也可改用 API Key 方式"
            }
            val form = FormBody.Builder()
                .add("client_id", GeminiOAuth.CLIENT_ID)
                .add("client_secret", GeminiOAuth.CLIENT_SECRET)
                .add("refresh_token", refreshToken)
                .add("grant_type", "refresh_token")
                .build()
            val request = Request.Builder()
                .url(GeminiOAuth.TOKEN_URL)
                .header("Accept", "application/json")
                .post(form)
                .build()
            http.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("登录已过期，请重新登录 Google")
                GeminiOAuth.parseTokenResponse(text) ?: error("刷新登录态返回格式异常")
            }
        }
    }

    /** loadCodeAssist：拿 Code Assist 的项目 id（额度/推理都要它）。 */
    suspend fun loadProject(accessToken: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("metadata", buildJsonObject {
                    put("ideType", "GEMINI_CLI")
                    put("pluginType", "GEMINI")
                })
            }.toString()
            val request = Request.Builder()
                .url(GeminiOAuth.LOAD_CODE_ASSIST_URL)
                .header("Authorization", "Bearer $accessToken")
                .header("Content-Type", "application/json")
                .post(body.toRequestBody(jsonMedia))
                .build()
            http.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("读取 Gemini 订阅信息失败，请稍后重试")
                GeminiOAuth.parseProject(text)
            }
        }
    }

    suspend fun queryQuota(accessToken: String, project: String): Result<List<GeminiOAuth.UsageWindow>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = if (project.isBlank()) "{}" else
                    buildJsonObject { put("project", project) }.toString()
                val request = Request.Builder()
                    .url(GeminiOAuth.QUOTA_URL)
                    .header("Authorization", "Bearer $accessToken")
                    .header("Content-Type", "application/json")
                    .post(body.toRequestBody(jsonMedia))
                    .build()
                http.newCall(request).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    when {
                        resp.isSuccessful -> GeminiOAuth.parseQuota(text)
                        resp.code == 401 || resp.code == 403 -> error("登录已过期或被拒绝，请重新登录 Google")
                        resp.code == 429 -> error("查询太频繁，请稍后再试")
                        else -> error("查询额度失败，请稍后重试")
                    }
                }
            }
        }

    private fun googleError(code: Int, body: String): String {
        val snippet = body.replace(Regex("\\s+"), " ").take(160)
        val base = when (code) {
            400 -> "登录失败（授权码无效或已使用，请重新登录）"
            401, 403 -> "登录被拒绝（授权码/账号问题），请重新登录"
            else -> "登录失败，请稍后重试"
        }
        return if (snippet.isBlank()) base else "$base：$snippet"
    }
}
