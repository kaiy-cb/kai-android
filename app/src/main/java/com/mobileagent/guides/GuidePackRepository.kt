package com.mobileagent.guides

import android.content.Context
import com.mobileagent.data.remote.DeviceIdentity
import com.mobileagent.data.remote.KaiAccountClient
import com.mobileagent.data.repo.KaiAccountRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 版本/新鲜度的**纯逻辑**（可 JVM 单测）：决定"要不要刷新""收不收这次下发"。
 */
internal object GuidePackCacheRules {

    /** 缓存新鲜期：12 小时。过期后后台静默重拉（不阻塞任何界面）。 */
    const val STALE_MS = 12L * 60 * 60 * 1000

    /** 是否该发起一次网络刷新。 */
    fun shouldRefresh(now: Long, fetchedAt: Long, hasValidCache: Boolean, force: Boolean): Boolean {
        if (force) return true
        if (!hasValidCache) return true
        if (fetchedAt <= 0L) return true
        return now - fetchedAt >= STALE_MS
    }

    /**
     * 是否接受这次下发：
     * - 没有可用缓存 → 接受；
     * - 版本更高 → 接受；
     * - 同版本但 sha 不同（运维修内容没升版本）→ 接受；
     * - sha 相同 → 跳过（省一次落盘）；
     * - 版本 < 1（服务端停用/异常）→ 拒绝（保留旧缓存，宁旧不错）。
     */
    fun shouldAccept(
        serverVersion: Int,
        serverSha: String,
        cachedVersion: Int,
        cachedSha: String,
        hasValidCache: Boolean,
    ): Boolean {
        if (serverVersion < 1) return false
        val sha = serverSha.trim().lowercase()
        if (sha.length != 64) return false
        if (!hasValidCache) return true
        if (cachedSha.isNotBlank() && sha == cachedSha.trim().lowercase()) return false
        if (serverVersion > cachedVersion) return true
        // 同版本内容修正（运维没升版本）也接受；降版本但内容确实变了（回滚）同样接受。
        return true
    }
}

/**
 * 云端业务文案包（Guide Pack）仓库 —— 商业化防拆包的核心客户端组件。
 *
 * 数据流（详见 docs/GUIDE-CLOUD-MIGRATION.md）：
 * 1. 登录后 [refresh] 拉 `/api/kai/content/guide_pack`（需登录 + X-KAI-Device）：
 *    `{version, sha256, guide_json}`；
 * 2. [GuidePackCodec.verify] 先校验 sha256 再解析（宁旧不错），结构清洗后写 SharedPreferences；
 * 3. 进程内通过 [GuidePackRuntime] 只读暴露；各业务点（playbook/报告模板/领域提示/工具步骤）
 *    同步读取，未加载时给中性兜底；
 * 4. 启动/首次使用异步刷新、失败静默；有缓存时 12 小时内不重复拉。
 *
 * 纪律：**不阻塞启动/聊天**（网络全在后台协程，工具内最多等 [ensureFresh] 的短超时）；
 * 缓存内容不含任何"可用正文"以外的判断逻辑；sha 不符直接丢弃。
 */
@Singleton
class GuidePackRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val http: OkHttpClient,
    private val account: KaiAccountRepository,
    private val deviceIdentity: DeviceIdentity,
    private val requestSigner: com.mobileagent.security.RequestSigner,
) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 并发去重：同一时刻只允许一个刷新请求。 */
    private val refreshing = AtomicBoolean(false)
    private val lastAttemptAt = AtomicLong(0)

    @Volatile
    private var loaded = false

    @Volatile
    private var current: GuidePack? = null

    init {
        // 缓存读取是本地小文件（约 20-30KB JSON），毫秒级；同步读一次保证首个工具调用前可用。
        loadCacheLocked()
        // 网络刷新完全异步：启动/聊天不等它。
        requestRefreshIfNeeded()
    }

    // ---------------------------------------------------------------- 读侧（热路径，无锁/无 IO）

    /** 当前文案包（未加载/未登录 = null）。 */
    fun current(): GuidePack? {
        ensureCacheLoaded()
        return current
    }

    /** 云端文案包是否已加载（界面/提示可用）。 */
    fun isLoaded(): Boolean {
        ensureCacheLoaded()
        return GuidePackRuntime.isLoaded()
    }

    fun loadedVersion(): Int = current()?.version ?: 0

    // ---------------------------------------------------------------- 刷新

    /** 启动/热点处调用：按"无缓存/过期"决定是否后台拉一次（不阻塞）。 */
    fun requestRefreshIfNeeded(force: Boolean = false) {
        ensureCacheLoaded()
        val cached = current
        val need = GuidePackCacheRules.shouldRefresh(
            now = System.currentTimeMillis(),
            fetchedAt = prefs.getLong(KEY_FETCHED_AT, 0L),
            hasValidCache = cached != null && cached.payload.let { GuidePackCodec.isUsable(it) },
            force = force,
        )
        if (!need) return
        scope.launch { runCatching { refresh(force = force) } }
    }

    /**
     * 工具执行前的**有界**等待：最多 [timeoutMs] 毫秒；拿不到就用现有缓存/中性兜底。
     * 永远不抛异常（失败静默）。
     */
    suspend fun ensureFresh(timeoutMs: Long = 2_500): GuidePack? {
        ensureCacheLoaded()
        if (!GuidePackCacheRules.shouldRefresh(
                now = System.currentTimeMillis(),
                fetchedAt = prefs.getLong(KEY_FETCHED_AT, 0L),
                hasValidCache = current != null,
                force = false,
            )
        ) {
            return current
        }
        withTimeoutOrNull(timeoutMs) { runCatching { refresh(force = false) } }
        return current
    }

    /**
     * 真正拉一次（失败/未登录/无网一律返回 false，不抛）。
     * @return 是否更新了本地文案包
     */
    suspend fun refresh(force: Boolean = false): Boolean {
        if (!refreshing.compareAndSet(false, true)) return false
        try {
            // 失败/未登录后的重试节流：避免工具被反复调用时把服务端打爆
            val startedAt = System.currentTimeMillis()
            if (!force && startedAt - lastAttemptAt.get() < MIN_RETRY_GAP_MS) return false
            lastAttemptAt.set(startedAt)
            val token = runCatching { account.authTokenOrNull() }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: return false
            val cached = current
            val hasValidCache = cached != null
            if (!GuidePackCacheRules.shouldRefresh(
                    now = System.currentTimeMillis(),
                    fetchedAt = prefs.getLong(KEY_FETCHED_AT, 0L),
                    hasValidCache = hasValidCache,
                    force = force,
                )
            ) {
                return false
            }

            val reqBuilder = Request.Builder()
                .url(KaiAccountClient.BASE_URL + ENDPOINT)
                .header("Authorization", "Bearer $token")
                .header("X-KAI-Device", requestSigner.deviceId() ?: runCatching { deviceIdentity.id }.getOrDefault(""))
                .header("Accept", "application/json")
            // P0-2：所有请求带当前安装包身份（真实 APK SHA/证书/versionCode），服务端与 attestation 比对。
            requestSigner.claimHeaders().forEach { (k, v) -> reqBuilder.header(k, v) }
            requestSigner.hardwareHeaders("GET", ENDPOINT).forEach { (k, v) -> reqBuilder.header(k, v) }
            // P0-1 严格模式：content 接口需要设备 HMAC（未注册时先跳过，下次心跳重试）
            if (requestSigner.needsSignature(ENDPOINT)) {
                val ts = System.currentTimeMillis().toString()
                val nonce = requestSigner.newNonce()
                val sig = runCatching { requestSigner.sign("GET", ENDPOINT, ts, nonce) }.getOrNull()
                if (!sig.isNullOrBlank()) {
                    reqBuilder.header("X-KAI-Ts", ts)
                        .header("X-KAI-Nonce", nonce)
                        .header("X-KAI-Sig", sig)
                }
            }
            val request = reqBuilder.get().build()
            // 404 = 服务端还没发布；401/403 = 登录/设备绑定问题；都静默保留旧缓存
            val response = runCatching { http.newCall(request).execute() }.getOrNull() ?: return false
            val body = response.use { r ->
                if (!r.isSuccessful) return false
                r.body?.string().orEmpty()
            }
            if (body.isBlank() || body.length > MAX_RESPONSE_CHARS) return false

            val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return false
            val version = (root["version"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
            val sha = (root["sha256"] as? JsonPrimitive)?.content.orEmpty()
            val guideJson = (root["guide_json"] as? JsonPrimitive)?.content.orEmpty()
            if (guideJson.isBlank()) return false

            // 先校验 sha256 再解析：坏包直接丢弃（保留旧缓存）
            val payload = GuidePackCodec.verify(guideJson, sha) ?: return false
            if (!GuidePackCacheRules.shouldAccept(
                    serverVersion = version,
                    serverSha = sha,
                    cachedVersion = cached?.version ?: 0,
                    cachedSha = cached?.sha256.orEmpty(),
                    hasValidCache = hasValidCache,
                )
            ) {
                return false
            }

            // 落盘：保存**校验通过的原文字符串** + sha + 版本 + 拉取时间（下次离线直接解析）
            prefs.edit()
                .putString(KEY_JSON, guideJson)
                .putString(KEY_SHA, sha.trim().lowercase())
                .putInt(KEY_VERSION, version)
                .putLong(KEY_FETCHED_AT, System.currentTimeMillis())
                .apply()
            current = GuidePack(version = version, sha256 = sha.trim().lowercase(), payload = payload)
            loaded = true
            GuidePackRuntime.install(payload, version)
            return true
        } catch (_: Throwable) {
            return false
        } finally {
            refreshing.set(false)
        }
    }

    // ---------------------------------------------------------------- 本地缓存

    private fun ensureCacheLoaded() {
        if (!loaded) loadCacheLocked()
    }

    private fun loadCacheLocked() {
        synchronized(this) {
            if (loaded) return
            loaded = true // 只尝试一次；失败就是"未加载"
            val cachedJson = prefs.getString(KEY_JSON, null)?.takeIf { it.isNotBlank() } ?: return
            val cachedSha = prefs.getString(KEY_SHA, null).orEmpty()
            if (cachedSha.isBlank()) return
            // 缓存也要校验 sha：文件被改/损坏 → 丢弃（宁缺勿错）
            val payload = GuidePackCodec.verify(cachedJson, cachedSha) ?: return
            val version = prefs.getInt(KEY_VERSION, 0)
            current = GuidePack(version = version, sha256 = cachedSha, payload = payload)
            GuidePackRuntime.install(payload, version)
        }
    }

    private companion object {
        const val PREFS_NAME = "kai_guide_pack"
        const val KEY_JSON = "guide_json"
        const val KEY_SHA = "sha256"
        const val KEY_VERSION = "version"
        const val KEY_FETCHED_AT = "fetched_at"

        const val ENDPOINT = "/api/kai/content/guide_pack"

        /** 响应体上限（正常 ~20-30KB；超限视为异常，避免恶意超大响应打满内存/存储）。 */
        const val MAX_RESPONSE_CHARS = 512 * 1024

        /** 失败后的最小重试间隔（避免工具调用密集时反复打服务端）。 */
        const val MIN_RETRY_GAP_MS = 60_000L
    }
}
