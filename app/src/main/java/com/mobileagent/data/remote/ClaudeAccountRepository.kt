package com.mobileagent.data.remote

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.mobileagent.security.KeystoreStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Claude 账号独立存储文件（与 API Key 的 settings 分开，避免污染现有配置）。 */
private val Context.claudeAccountDataStore: DataStore<Preferences> by preferencesDataStore(name = "claude_account")

/**
 * Claude Code 订阅账号的本地存储 + 有效期管理（2026-11-04 P2）。
 *
 * 安全：access/refresh token 用 [KeystoreStore] AES-GCM 加密后再落 DataStore（AAD 绑定 "claude_code_oauth"），
 * 明文只在内存；退出登录即删。
 */
@Singleton
class ClaudeAccountRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val keystore: KeystoreStore,
    private val oauth: ClaudeOAuthClient,
) {

    private companion object {
        const val AAD = "claude_code_oauth"
        val KEY = stringPreferencesKey("account")
    }

    /** 是否有登录账号（给设置流用：决定"已配置"状态，不用 suspend 读）。 */
    val linkedFlow: kotlinx.coroutines.flow.Flow<Boolean> =
        context.claudeAccountDataStore.data.map { it[KEY] != null }

    /** 已登录账号的 token 信息；未登录/解密失败返回 null。 */
    suspend fun account(): ClaudeOAuth.Tokens? {
        val blob = context.claudeAccountDataStore.data.first()[KEY] ?: return null
        val obj = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(blob).jsonObject
        }.getOrNull() ?: return null
        val access = obj["access"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?.let { keystore.decrypt(it, AAD) } ?: return null
        val refresh = obj["refresh"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?.let { keystore.decrypt(it, AAD) }
        return ClaudeOAuth.Tokens(
            accessToken = access,
            refreshToken = refresh?.takeIf { it.isNotBlank() },
            expiresAt = obj["expiresAt"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
            scope = obj["scope"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            accountEmail = obj["account"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            plan = obj["plan"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }

    suspend fun linked(): Boolean = account() != null

    suspend fun save(tokens: ClaudeOAuth.Tokens) {
        val blob = buildJsonObject {
            put("access", keystore.encrypt(tokens.accessToken, AAD))
            tokens.refreshToken?.takeIf { it.isNotBlank() }?.let { put("refresh", keystore.encrypt(it, AAD)) }
            put("expiresAt", tokens.expiresAt)
            put("scope", tokens.scope)
            put("account", tokens.accountEmail)
            put("plan", tokens.plan)
        }.toString()
        context.claudeAccountDataStore.edit { it[KEY] = blob }
    }

    suspend fun clear() {
        context.claudeAccountDataStore.edit { it.remove(KEY) }
    }

    /**
     * 取可用的 access token：临期自动用 refresh_token 换新并写回。
     * 没有账号 / 刷新失败返回 null（调用方跳过这条渠道，不影响其它渠道）。
     */
    suspend fun accessToken(): String? {
        val current = account() ?: return null
        if (!current.isExpiring()) return current.accessToken
        val refresh = current.refreshToken ?: return current.accessToken.takeIf {
            current.expiresAt > System.currentTimeMillis()
        }
        val refreshed = oauth.refresh(refresh).getOrNull() ?: return null
        val merged = refreshed.copy(
            refreshToken = refreshed.refreshToken ?: current.refreshToken,
            accountEmail = refreshed.accountEmail.ifBlank { current.accountEmail },
            plan = refreshed.plan.ifBlank { current.plan },
        )
        save(merged)
        return merged.accessToken
    }

    /** 粘贴授权码完成登录；成功后写入本地并返回 token。 */
    suspend fun login(rawPasted: String, challenge: ClaudeOAuth.CodeChallenge): Result<ClaudeOAuth.Tokens> {
        val code = ClaudeOAuth.parsePastedCode(rawPasted)
            ?: return Result.failure(IllegalArgumentException("没有识别到授权码，请把网页上的 code 完整复制回来"))
        val state = ClaudeOAuth.parsePastedState(rawPasted)
        if (!state.isNullOrBlank() && challenge.state.isNotBlank() && state != challenge.state) {
            return Result.failure(IllegalStateException("授权码和本次登录不匹配，请重新点「登录」再复制"))
        }
        val result = oauth.exchangeCode(code, challenge.verifier, state ?: challenge.state)
        result.getOrNull()?.let { save(it) }
        return result
    }

    /** 查询 Claude 的 5 小时/周额度。 */
    suspend fun usage(): Result<List<ClaudeOAuth.UsageWindow>> {
        val token = accessToken()
            ?: return Result.failure(IllegalStateException("还没有登录 Claude 账号"))
        return oauth.queryUsage(token)
    }
}
