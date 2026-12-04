package com.mobileagent.data.remote

import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * GitHub Copilot 订阅账号的网络部分：设备码登录、换 Copilot token、查用户/额度。
 * 独立 OkHttpClient（不带 KAI 全局签名拦截器）。
 */
@Singleton
class GitHubCopilotClient @Inject constructor() {

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    suspend fun requestDeviceCode(): Result<GitHubCopilotOAuth.DeviceCode> = withContext(Dispatchers.IO) {
        runCatching {
            val form = FormBody.Builder()
                .add("client_id", GitHubCopilotOAuth.CLIENT_ID)
                .add("scope", GitHubCopilotOAuth.SCOPE)
                .build()
            val request = Request.Builder()
                .url(GitHubCopilotOAuth.DEVICE_CODE_URL)
                .header("Accept", "application/json")
                .header("User-Agent", "KAI")
                .post(form)
                .build()
            http.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("申请登录码失败，请稍后重试")
                GitHubCopilotOAuth.parseDeviceCode(text) ?: error("登录码返回格式异常，请重试")
            }
        }
    }

    sealed interface PollResult {
        data class Success(val githubToken: String) : PollResult
        data object Pending : PollResult
        data object SlowDown : PollResult
        data class Failed(val message: String) : PollResult
    }

    suspend fun pollAccessToken(deviceCode: String): PollResult = withContext(Dispatchers.IO) {
        runCatching {
            val form = FormBody.Builder()
                .add("client_id", GitHubCopilotOAuth.CLIENT_ID)
                .add("device_code", deviceCode)
                .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                .build()
            val request = Request.Builder()
                .url(GitHubCopilotOAuth.ACCESS_TOKEN_URL)
                .header("Accept", "application/json")
                .header("User-Agent", "KAI")
                .post(form)
                .build()
            http.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val token = GitHubCopilotOAuth.parseAccessToken(text)
                if (!token.isNullOrBlank()) return@use PollResult.Success(token)
                when (GitHubCopilotOAuth.parseErrorCode(text)) {
                    "authorization_pending" -> PollResult.Pending
                    "slow_down" -> PollResult.SlowDown
                    "expired_token" -> PollResult.Failed("登录码已过期，请重新点击登录")
                    "access_denied", "bad_verification_code" -> PollResult.Failed("你取消了授权或登录码无效")
                    else -> PollResult.Failed("登录失败，请稍后重试")
                }
            }
        }.getOrElse { PollResult.Failed(it.message ?: "网络错误，请重试") }
    }

    /** GitHub token → 短期 Copilot token（约 25 分钟有效，需定期续期）。 */
    suspend fun exchangeCopilotToken(githubToken: String): Result<Pair<String, Long>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val base = Request.Builder()
                    .url(GitHubCopilotOAuth.COPILOT_TOKEN_URL)
                    .header("Authorization", "token $githubToken")
                    .header("Accept", "application/json")
                    .header("User-Agent", "KAI")
                    .header("Copilot-Integration-Id", GitHubCopilotOAuth.INTEGRATION_ID)
                    .header("Editor-Version", GitHubCopilotOAuth.EDITOR_VERSION)
                // 官方客户端用 POST；少数环境只认 GET，405 时回退一次
                val postResp = http.newCall(base.post(FormBody.Builder().build()).build()).execute()
                if (postResp.isSuccessful) {
                    postResp.use { resp ->
                        val text = resp.body?.string().orEmpty()
                        GitHubCopilotOAuth.parseCopilotToken(text) ?: error("Copilot token 返回格式异常")
                    }
                } else {
                    val code = postResp.code
                    postResp.close()
                    if (code != 405 && code != 404) error("换取 Copilot 登录态失败，请稍后重试")
                    val getResp = http.newCall(base.get().build()).execute()
                    getResp.use { resp ->
                        val text = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) error("换取 Copilot 登录态失败，请稍后重试")
                        GitHubCopilotOAuth.parseCopilotToken(text) ?: error("Copilot token 返回格式异常")
                    }
                }
            }
        }

    suspend fun fetchUser(githubToken: String): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder()
                .url("https://api.github.com/user")
                .header("Authorization", "token $githubToken")
                .header("Accept", "application/json")
                .header("User-Agent", "KAI")
                .get()
                .build()
            http.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("读取 GitHub 账号信息失败，请稍后重试")
                GitHubCopilotOAuth.parseUser(text)
            }
        }
    }

    suspend fun queryUsage(account: GitHubCopilotOAuth.CopilotAccount): Result<List<GitHubCopilotOAuth.UsageWindow>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val headers = mapOf(
                    "Accept" to "application/json",
                    "User-Agent" to "KAI",
                    "Copilot-Integration-Id" to GitHubCopilotOAuth.INTEGRATION_ID,
                    "Editor-Version" to GitHubCopilotOAuth.EDITOR_VERSION,
                )
                fun get(authHeader: String): Pair<Boolean, String> {
                    val builder = Request.Builder().url(GitHubCopilotOAuth.USAGE_URL).get()
                    headers.forEach { (k, v) -> builder.header(k, v) }
                    builder.header("Authorization", authHeader)
                    http.newCall(builder.build()).execute().use { resp ->
                        return resp.isSuccessful to resp.body?.string().orEmpty()
                    }
                }
                var (ok, text) = get("token ${account.githubToken}")
                if (!ok) {
                    // 少数环境要 Copilot token 作为 Bearer
                    val retry = get("Bearer ${account.copilotToken}")
                    ok = retry.first
                    text = retry.second
                }
                if (!ok) error("查询额度失败（可能是登录态过期，请重新登录）")
                GitHubCopilotOAuth.parseUsage(text)
            }
        }
}
