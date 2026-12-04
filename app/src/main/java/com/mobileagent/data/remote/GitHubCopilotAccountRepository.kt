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

private val Context.copilotAccountDataStore: DataStore<Preferences> by preferencesDataStore(name = "copilot_account")

/**
 * GitHub Copilot 订阅账号的本地存储 + 设备码登录轮询（2026-11-04 P2）。
 * GitHub token / 短期 Copilot token 用 [KeystoreStore] AES-GCM 加密落盘（AAD `copilot_account`）。
 */
@Singleton
class GitHubCopilotAccountRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val keystore: KeystoreStore,
    private val client: GitHubCopilotClient,
) {

    private companion object {
        const val AAD = "copilot_account"
        val KEY = stringPreferencesKey("account")
    }

    val linkedFlow: kotlinx.coroutines.flow.Flow<Boolean> =
        context.copilotAccountDataStore.data.map { it[KEY] != null }

    suspend fun account(): GitHubCopilotOAuth.CopilotAccount? {
        val blob = context.copilotAccountDataStore.data.first()[KEY] ?: return null
        val obj = runCatching { Json.parseToJsonElement(blob).jsonObject }.getOrNull() ?: return null
        fun decrypt(field: String): String? = obj[field]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }?.let { keystore.decrypt(it, AAD) }
        val copilotToken = decrypt("copilot") ?: return null
        val githubToken = decrypt("github") ?: return null
        return GitHubCopilotOAuth.CopilotAccount(
            copilotToken = copilotToken,
            githubToken = githubToken,
            expiresAt = obj["expiresAt"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
            login = obj["login"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            plan = obj["plan"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }

    suspend fun linked(): Boolean = account() != null

    suspend fun save(account: GitHubCopilotOAuth.CopilotAccount) {
        val blob = buildJsonObject {
            put("copilot", keystore.encrypt(account.copilotToken, AAD))
            put("github", keystore.encrypt(account.githubToken, AAD))
            put("expiresAt", account.expiresAt)
            put("login", account.login)
            put("plan", account.plan)
        }.toString()
        context.copilotAccountDataStore.edit { it[KEY] = blob }
    }

    suspend fun clear() {
        context.copilotAccountDataStore.edit { it.remove(KEY) }
    }

    /** 有效账号：Copilot token 临期就用 GitHub token 续期并写回。 */
    suspend fun validAccount(): GitHubCopilotOAuth.CopilotAccount? {
        val current = account() ?: return null
        if (!current.isExpiring()) return current
        val exchanged = client.exchangeCopilotToken(current.githubToken).getOrNull() ?: return null
        val merged = current.copy(copilotToken = exchanged.first, expiresAt = exchanged.second)
        save(merged)
        return merged
    }

    suspend fun startDeviceLogin(): Result<GitHubCopilotOAuth.DeviceCode> = client.requestDeviceCode()

    /** 轮询直到用户在 GitHub 完成授权；成功后换 Copilot token + 读账号信息并写盘。 */
    suspend fun pollDeviceLogin(
        device: GitHubCopilotOAuth.DeviceCode,
        onWaiting: () -> Unit = {},
    ): Result<GitHubCopilotOAuth.CopilotAccount> {
        var intervalMs = device.intervalSeconds.coerceIn(2, 30) * 1000L
        val deadline = System.currentTimeMillis() + device.expiresInSeconds * 1000L
        while (System.currentTimeMillis() < deadline) {
            delay(intervalMs)
            when (val result = client.pollAccessToken(device.deviceCode)) {
                is GitHubCopilotClient.PollResult.Success -> {
                    val exchanged = client.exchangeCopilotToken(result.githubToken)
                        .getOrElse { return Result.failure(it) }
                    val (login, plan) = client.fetchUser(result.githubToken).getOrDefault("" to "")
                    val account = GitHubCopilotOAuth.CopilotAccount(
                        copilotToken = exchanged.first,
                        githubToken = result.githubToken,
                        expiresAt = exchanged.second,
                        login = login,
                        plan = plan,
                    )
                    save(account)
                    return Result.success(account)
                }
                GitHubCopilotClient.PollResult.Pending -> onWaiting()
                GitHubCopilotClient.PollResult.SlowDown -> {
                    intervalMs += 5_000L
                    onWaiting()
                }
                is GitHubCopilotClient.PollResult.Failed ->
                    return Result.failure(IllegalStateException(result.message))
            }
        }
        return Result.failure(IllegalStateException("登录码已过期，请重新点击登录"))
    }

    suspend fun usage(): Result<List<GitHubCopilotOAuth.UsageWindow>> {
        val account = validAccount()
            ?: return Result.failure(IllegalStateException("还没有登录 GitHub Copilot 账号"))
        return client.queryUsage(account)
    }
}
