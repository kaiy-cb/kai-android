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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** ChatGPT 账号独立存储文件（与 Claude/API Key 分开）。 */
private val Context.chatGptAccountDataStore: DataStore<Preferences> by preferencesDataStore(name = "chatgpt_account")

/**
 * ChatGPT / Codex 订阅账号的本地存储 + 设备码登录轮询（2026-11-04 P2）。
 *
 * 安全：access/refresh/id token 用 [KeystoreStore] AES-GCM 加密落盘（AAD `chatgpt_account`）；
 * 退出登录即删；明文只在内存。
 */
@Singleton
class ChatGptAccountRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val keystore: KeystoreStore,
    private val oauth: ChatGptOAuthClient,
) {

    private companion object {
        const val AAD = "chatgpt_account"
        val KEY = stringPreferencesKey("account")
    }

    val linkedFlow: kotlinx.coroutines.flow.Flow<Boolean> =
        context.chatGptAccountDataStore.data.map { it[KEY] != null }

    suspend fun account(): ChatGptOAuth.Tokens? {
        val blob = context.chatGptAccountDataStore.data.first()[KEY] ?: return null
        val obj = runCatching {
            Json.parseToJsonElement(blob).jsonObject
        }.getOrNull() ?: return null
        fun decrypt(field: String): String? = obj[field]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }?.let { keystore.decrypt(it, AAD) }
        val access = decrypt("access") ?: return null
        return ChatGptOAuth.Tokens(
            accessToken = access,
            refreshToken = decrypt("refresh")?.takeIf { it.isNotBlank() },
            idToken = decrypt("id")?.takeIf { it.isNotBlank() },
            expiresAt = obj["expiresAt"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
            accountId = obj["accountId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            email = obj["email"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            planType = obj["plan"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }

    suspend fun linked(): Boolean = account() != null

    suspend fun save(tokens: ChatGptOAuth.Tokens) {
        val blob = buildJsonObject {
            put("access", keystore.encrypt(tokens.accessToken, AAD))
            tokens.refreshToken?.takeIf { it.isNotBlank() }?.let { put("refresh", keystore.encrypt(it, AAD)) }
            tokens.idToken?.takeIf { it.isNotBlank() }?.let { put("id", keystore.encrypt(it, AAD)) }
            put("expiresAt", tokens.expiresAt)
            put("accountId", tokens.accountId)
            put("email", tokens.email)
            put("plan", tokens.planType)
        }.toString()
        context.chatGptAccountDataStore.edit { it[KEY] = blob }
    }

    suspend fun clear() {
        context.chatGptAccountDataStore.edit { it.remove(KEY) }
    }

    /** 有效账号（临期自动 refresh 并写回）；没有登录/刷新失败返回 null。 */
    suspend fun validAccount(): ChatGptOAuth.Tokens? {
        val current = account() ?: return null
        if (!current.isExpiring()) return current
        val refresh = current.refreshToken
        if (refresh.isNullOrBlank()) {
            // 没有 refresh token：只要还没真过期就继续用
            return current.takeIf { current.expiresAt > System.currentTimeMillis() }
        }
        val refreshed = oauth.refresh(refresh).getOrNull() ?: return null
        val merged = refreshed.copy(
            refreshToken = refreshed.refreshToken ?: current.refreshToken,
            idToken = refreshed.idToken ?: current.idToken,
            accountId = refreshed.accountId.ifBlank { current.accountId },
            email = refreshed.email.ifBlank { current.email },
            planType = refreshed.planType.ifBlank { current.planType },
        )
        save(merged)
        return merged
    }

    /** 开始设备码登录：返回给 UI 展示 user_code / 授权链接。 */
    suspend fun startDeviceLogin(): Result<ChatGptOAuth.DeviceCode> = oauth.requestDeviceCode()

    /**
     * 轮询直到用户完成授权（或超时/取消）。成功即写盘。
     * 安卓端不需要本地回调服务器：用户去网页输 code，App 这边轮询。
     */
    suspend fun pollDeviceLogin(
        device: ChatGptOAuth.DeviceCode,
        onWaiting: () -> Unit = {},
    ): Result<ChatGptOAuth.Tokens> {
        var intervalMs = device.intervalSeconds.coerceIn(2, 30) * 1000L
        val deadline = System.currentTimeMillis() + device.expiresInSeconds * 1000L
        while (System.currentTimeMillis() < deadline) {
            delay(intervalMs)
            when (val result = oauth.pollToken(device.deviceCode)) {
                is ChatGptOAuthClient.PollResult.Success -> {
                    save(result.tokens)
                    return Result.success(result.tokens)
                }
                ChatGptOAuthClient.PollResult.Pending -> onWaiting()
                ChatGptOAuthClient.PollResult.SlowDown -> {
                    intervalMs += 5_000L
                    onWaiting()
                }
                is ChatGptOAuthClient.PollResult.Failed ->
                    return Result.failure(IllegalStateException(result.message))
            }
        }
        return Result.failure(IllegalStateException("登录码已过期，请重新点击登录"))
    }

    suspend fun usage(): Result<List<ChatGptOAuth.UsageWindow>> {
        val account = validAccount()
            ?: return Result.failure(IllegalStateException("还没有登录 ChatGPT 账号"))
        return oauth.queryUsage(account.accessToken, account.accountId)
    }
}
