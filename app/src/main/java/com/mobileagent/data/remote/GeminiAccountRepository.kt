package com.mobileagent.data.remote

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.mobileagent.security.KeystoreStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private val Context.geminiAccountDataStore: DataStore<Preferences> by preferencesDataStore(name = "gemini_account")

/**
 * Gemini CLI（Google 账号订阅）的本地存储 + 登录（2026-11-04 P2）。
 *
 * 登录用 **loopback 回调**：App 在 127.0.0.1 起一个临时 HTTP 服务，浏览器授权后跳回该地址，
 * App 捕获 code 换 token（桌面客户端允许任意 loopback 端口）。若系统浏览器打不开本地地址，
 * 支持把地址栏完整链接粘贴回来兜底。
 *
 * 安全：access/refresh/id token 用 [KeystoreStore] AES-GCM 加密落盘（AAD `gemini_account`）。
 */
@Singleton
class GeminiAccountRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val keystore: KeystoreStore,
    private val client: GeminiOAuthClient,
) {

    private companion object {
        const val AAD = "gemini_account"
        const val LOGIN_TIMEOUT_MS = 5 * 60 * 1000
        val KEY = stringPreferencesKey("account")
    }

    data class LoginSession(val authUrl: String, val redirectUri: String)

    private class Pending(val session: LoginSession, val server: ServerSocket, val verifier: String, val state: String)

    @Volatile
    private var pending: Pending? = null

    val linkedFlow: kotlinx.coroutines.flow.Flow<Boolean> =
        context.geminiAccountDataStore.data.map { it[KEY] != null }

    suspend fun account(): GeminiOAuth.Tokens? {
        val blob = context.geminiAccountDataStore.data.first()[KEY] ?: return null
        val obj = runCatching { Json.parseToJsonElement(blob).jsonObject }.getOrNull() ?: return null
        fun decrypt(field: String): String? = obj[field]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }?.let { keystore.decrypt(it, AAD) }
        val access = decrypt("access") ?: return null
        return GeminiOAuth.Tokens(
            accessToken = access,
            refreshToken = decrypt("refresh")?.takeIf { it.isNotBlank() },
            idToken = decrypt("id")?.takeIf { it.isNotBlank() },
            expiresAt = obj["expiresAt"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
            email = obj["email"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            project = obj["project"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }

    suspend fun linked(): Boolean = account() != null

    suspend fun save(tokens: GeminiOAuth.Tokens) {
        val blob = buildJsonObject {
            put("access", keystore.encrypt(tokens.accessToken, AAD))
            tokens.refreshToken?.takeIf { it.isNotBlank() }?.let { put("refresh", keystore.encrypt(it, AAD)) }
            tokens.idToken?.takeIf { it.isNotBlank() }?.let { put("id", keystore.encrypt(it, AAD)) }
            put("expiresAt", tokens.expiresAt)
            put("email", tokens.email)
            put("project", tokens.project)
        }.toString()
        context.geminiAccountDataStore.edit { it[KEY] = blob }
    }

    suspend fun clear() {
        cancelLogin()
        context.geminiAccountDataStore.edit { it.remove(KEY) }
    }

    /** 有效账号：临期自动 refresh 并写回（项目 id 缺失时补一次 loadCodeAssist）。 */
    suspend fun validAccount(): GeminiOAuth.Tokens? {
        val current = account() ?: return null
        var tokens = current
        if (current.isExpiring()) {
            val refresh = current.refreshToken
            if (refresh.isNullOrBlank()) {
                if (current.expiresAt <= System.currentTimeMillis()) return null
            } else {
                val refreshed = client.refresh(refresh).getOrNull() ?: return null
                tokens = refreshed.copy(
                    refreshToken = refreshed.refreshToken ?: current.refreshToken,
                    idToken = refreshed.idToken ?: current.idToken,
                    email = refreshed.email.ifBlank { current.email },
                    project = current.project,
                )
            }
        }
        if (tokens.project.isBlank()) {
            val project = client.loadProject(tokens.accessToken).getOrDefault("")
            if (project.isNotBlank()) tokens = tokens.copy(project = project)
        }
        save(tokens)
        return tokens
    }

    /** 第一步：起本地回调服务 + 生成授权 URL（UI 负责打开浏览器）。 */
    suspend fun startLogin(): Result<LoginSession> = withContext(Dispatchers.IO) {
        runCatching {
            cancelLogin()
            val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            val redirectUri = GeminiOAuth.redirectUri(server.localPort)
            val challenge = GeminiOAuth.newChallenge()
            val session = LoginSession(
                authUrl = GeminiOAuth.buildAuthUrl(challenge, redirectUri),
                redirectUri = redirectUri,
            )
            pending = Pending(session, server, challenge.verifier, challenge.state)
            session
        }
    }

    /** 第二步：等待浏览器回调（最多 5 分钟），拿到 code 后换 token + 项目 id 并写盘。 */
    suspend fun awaitLogin(): Result<GeminiOAuth.Tokens> = withContext(Dispatchers.IO) {
        runCatching {
            val current = pending ?: error("请先点「登录 Google」")
            try {
                current.server.soTimeout = LOGIN_TIMEOUT_MS
                current.server.accept().use { socket ->
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                    val requestLine = reader.readLine().orEmpty()
                    val path = requestLine.split(' ').getOrNull(1).orEmpty()
                    val callback = GeminiOAuth.parseCallback("http://127.0.0.1$path")
                    // 给浏览器一个可读的完成页
                    val html = "<html><body style='font-family:sans-serif;padding:24px'>" +
                        "<h3>KAI 登录完成</h3><p>可以回到 KAI 了。</p></body></html>"
                    runCatching {
                        socket.getOutputStream().write(
                            ("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                                "Content-Length: ${html.toByteArray().size}\r\nConnection: close\r\n\r\n$html")
                                .toByteArray(),
                        )
                        socket.getOutputStream().flush()
                    }
                    val (code, state) = callback ?: error("回调里没有授权码，请重试")
                    if (!state.isNullOrBlank() && state != current.state) {
                        error("登录状态不匹配，请重新登录")
                    }
                    completeLogin(code, current, current.session.redirectUri)
                }
            } catch (te: SocketTimeoutException) {
                error("等待登录超时，请重新登录")
            } finally {
                cancelLogin()
            }
        }
    }

    /** 兜底：浏览器打不开 127.0.0.1 时，用户把地址栏里的完整回调链接粘贴回来。 */
    suspend fun finishWithCallback(raw: String): Result<GeminiOAuth.Tokens> = withContext(Dispatchers.IO) {
        runCatching {
            val current = pending ?: error("请先点「登录 Google」再粘贴回调链接")
            val (code, state) = GeminiOAuth.parseCallback(raw) ?: error("没有识别到授权码")
            if (!state.isNullOrBlank() && state != current.state) {
                error("登录状态不匹配，请重新登录")
            }
            completeLogin(code, current, current.session.redirectUri)
        }.also { cancelLogin() }
    }

    fun cancelLogin() {
        runCatching { pending?.server?.close() }
        pending = null
    }

    private suspend fun completeLogin(
        code: String,
        current: Pending,
        redirectUri: String,
    ): GeminiOAuth.Tokens {
        val tokens = client.exchangeCode(code, current.verifier, redirectUri).getOrThrow()
        val project = client.loadProject(tokens.accessToken).getOrDefault("")
        val withProject = tokens.copy(project = project)
        save(withProject)
        return withProject
    }

    suspend fun usage(): Result<List<GeminiOAuth.UsageWindow>> {
        val account = validAccount()
            ?: return Result.failure(IllegalStateException("还没有登录 Google 账号"))
        return client.queryQuota(account.accessToken, account.project)
    }
}
