package com.mobileagent.data.remote

import java.io.IOException
import java.net.URLEncoder
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ConnectionPool
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * KAI 账号服务客户端（PocketBase 后端）。
 *
 * 覆盖：注册（带协议同意 + 可选的 Turnstile 令牌）、登录、协议补记、账号心跳（/me）。
 * 普通 HTTP + JSON，不引 SDK（PocketBase 没有官方 Android SDK，这几个接口也不需要）。
 *
 * 地址固定为官方后端：账号服务是受控的——与 BYOK 的"供应商地址随用户配"不同。
 */
@Singleton
class KaiAccountClient @Inject constructor(
    private val json: Json,
    private val http: OkHttpClient,
    /** 设备标识：随请求带上 X-KAI-Device，服务端据此做设备绑定（P0-2，非安全凭据）。 */
    private val deviceIdentity: DeviceIdentity,
    /** 全局封禁信号：任意云端请求撞到 403 banned 时通知 UI 立刻弹窗。 */
    private val bannedSignal: BannedSignal,
    /** 请求签名：token 之外再加一道设备密钥，防盗用/防重放（见 RequestSigner）。 */
    private val requestSigner: com.mobileagent.security.RequestSigner,
) {

    /** 一次登录会话：token 用于后续鉴权，email 用于界面展示。 */
    data class Session(val token: String, val email: String, val userId: String = "")

    /** 服务端返回的公告条目。 */
    data class Announcement(
        val id: String,
        val title: String,
        val body: String,
        val level: String,
        val created: String,
    )

    /** 内容包版本号（App 据此判断要不要拉新内容）。 */
    data class ContentVersions(
        val promptPack: Int,
        val mcpPresets: Int,
        val skillsBundle: Int,
    )

    /** 账号心跳结果。 */
    data class MeInfo(
        val id: String = "",
        val email: String,
        val banned: Boolean,
        val agreementVersion: String,
        val announcements: List<Announcement>,
        val content: ContentVersions,
    )

    /** token 无效/过期（网关层统一识别，调用方据此回登录页）。 */
    class Unauthorized : IOException("登录已过期，请重新登录")

    /**
     * 设备未绑定当前账号（服务端严格设备绑定模式返回 403 code=device_not_bound）。
     * 处理策略：回登录页重新登录（登录流程会用当前设备重新注册并绑定）。
     */
    class DeviceNotBound : IOException("这台设备未绑定账号，请重新登录")

    /** 设备还没在服务端注册完成（启动/刚登录时的短窗口，属可重试）。 */
    class DeviceNotRegistered : IOException("设备正在注册，请稍候…")

    /**
     * 当前安装包没有通过服务端官方 APK 白名单校验（attestation v2）。
     * 常见于：本地测试包、未同步白名单的新版本、被重打包的包。
     */
    class DeviceNotAttested : IOException("当前版本无法通过官方验证，请安装官方渠道最新版本后重试")

    /**
     * 设备被风控限制（integrity_failed / apk_sha256_mismatch 等）。
     * detail 只用于日志/排查；**不在用户界面展示内部代号**（避免"被限制使用（xxx）"这种吓人的提示）。
     */
    class DeviceRestricted(val detail: String) :
        IOException("当前版本无法通过官方验证，请安装官方渠道最新版本后重试")

    /**
     * 账号已被封禁（服务端对已登录 token 也可能返回 403 code=banned）。
     * 处理策略：**不要当成登录过期踢回登录页**，而是让账号守护弹"账户已被封禁"。
     */
    class Banned : IOException("账号已被封禁")

    /**
     * 服务端拒绝（403，且不是封禁/设备绑定）：会员专属接口最常见的形态是
     * `agent_pack_pro` 对非会员返回 403——调用方据此清掉本地 pro 内容并进入冷却，
     * **不能**把它当成普通网络错误去无限重试。
     */
    class Forbidden : IOException("当前功能需要会员")

    /**
     * 封禁观察器：任何云端请求只要返回 403 且 body 带 `code=banned`，
     * 立刻通过 BannedSignal 通知 UI（不依赖 60 秒心跳，也不丢掉已登录会话）。
     */
    private val bannedWatch = okhttp3.Interceptor { chain ->
        val response = chain.proceed(chain.request())
        if (response.code == 403) {
            val body = runCatching { response.peekBody(4096).string() }.getOrNull().orEmpty()
            if (bodyIndicatesBanned(body)) {
                bannedSignal.emit()
            }
        }
        response
    }

    /**
     * 统一设备头：服务端启用严格设备绑定后，所有打 `/api/kai/…` 的请求都必须带
     * `X-KAI-Device`（content/sync/activity 的公共前置校验依赖它）。
     * 0.1.69 修复：之前只有 accountHttp 挂了拦截器，技能包下载走的 bundleHttp 漏了 →
     * `device_binding_enforced=true` 时下载技能包会被 403（内容更新静默失败）。
     * 现在把拦截器抽成属性，所有派生 client 一并挂上；头不是安全凭据，只是设备识别。
     */
    private val deviceHeader = okhttp3.Interceptor { chain ->
        // P0-1：优先使用服务端签发的 device_id（与 HMAC 绑定）；未注册时退回本机匿名标识
        // （仅用于设备信息登记，不再是授权凭据）。
        val id = requestSigner.deviceId() ?: deviceIdentity.id
        val builder = chain.request().newBuilder().header("X-KAI-Device", id)
        // 2026-11-08 P1：渠道水印（构建期注入；服务端可记录用于泄露追溯，不参与授权判定）。
        builder.header("X-KAI-Channel", com.mobileagent.BuildConfig.KAI_CHANNEL)
        // P0-2（2026-11-05）：所有请求都带“当前安装包身份”（真实 APK SHA/证书/versionCode）。
        // 登录请求不签名，但服务端可在登录钩子里校验这三项是否官方；受保护接口再与
        // attestation 记录比对。重签包的真实证书/APK 哈希与官方不符 → 直接 403。
        requestSigner.claimHeaders().forEach { (k, v) -> builder.header(k, v) }
        // P0-2：硬件 Keystore 签名（登录/续期/敏感接口服务端用已注册公钥验签）。
        // 登录请求也带；首次登录时服务端还没公钥，会先记下、注册后开始强制。
        requestSigner.hardwareHeaders(chain.request().method, chain.request().url.encodedPath)
            .forEach { (k, v) -> builder.header(k, v) }
        chain.proceed(builder.build())
    }

    /**
     * 请求签名（2026-10-27）：受保护前缀带 HMAC 签名，服务端验时间窗 + nonce。
     *
     * 只在**本设备已登记密钥**时启用（`isRegistered()`）——没登记的设备照旧，
     * 服务端也不会强制，保证老客户端和首次启动不受影响。
     *
     * 与 [deviceHeader] 的区别：那个是"我是谁"，这个是"我能证明我是我"。
     */
    private val signingHeader = okhttp3.Interceptor { chain ->
        var req = chain.request()
        val path = req.url.encodedPath
        // H10（2026-11-01）：短期权益 token（服务端签发，10 分钟）随 /api/kai/ 请求携带。
        // 只用于服务端按需校验；客户端放行仍以服务端权益为准。
        if (path.startsWith("/api/kai/")) {
            val entToken = com.mobileagent.security.EntitlementTokenStore.token()
            if (!entToken.isNullOrBlank()) {
                req = req.newBuilder().header("X-KAI-Ent-Token", entToken).build()
            }
        }
        if (!requestSigner.isRegistered() || !requestSigner.needsSignature(path)) {
            chain.proceed(req)
        } else {
            val ts = System.currentTimeMillis().toString()
            val nonce = requestSigner.newNonce()
            val sig = runCatching { requestSigner.sign(req.method, path, ts, nonce) }.getOrNull()
            if (sig.isNullOrBlank()) {
                chain.proceed(req)
            } else {
                val builder = req.newBuilder()
                    .header("X-KAI-Ts", ts)
                    .header("X-KAI-Nonce", nonce)
                    .header("X-KAI-Sig", sig)
                // P0-2：签名覆盖的客户端身份（APK/证书/versionCode），服务端与 attestation 记录比对。
                requestSigner.claimHeaders().forEach { (k, v) -> builder.header(k, v) }
                chain.proceed(builder.build())
            }
        }
    }

    /**
     * 账号请求单独一套超时：共享的 OkHttpClient 读超时 300s（为流式推理调的），
     * 账号请求也卡 5 分钟对用户体验是灾难——派生一个 client 压到 25s 总超时。
     */
    private val accountHttp: OkHttpClient = http.newBuilder()
        .callTimeout(25, TimeUnit.SECONDS)
        // 2026-10-25 真机复测：同一网络下登录（HTTP/1.1）正常，云同步（默认 HTTP/2）
        // 反复 25s 超时；Cloudflare 在国内部分线路会干扰/黑洞 HTTP/2 长连接。
        // 账号类请求统一降级到 HTTP/1.1（与 authHttp 一致），避免同步/资料请求假死。
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .addInterceptor(bannedWatch)
        .addInterceptor(deviceHeader)
        .addInterceptor(signingHeader)
        .build()

    /**
     * 服务端执行模型调用专用：服务端 `$http.send` 允许 120s，账号默认 25s 总超时会把
     * 长推理/调研任务误判成“连接超时”。这里单独放宽到 150s 总超时/120s 读超时。
     */
    private val runHttp: OkHttpClient = accountHttp.newBuilder()
        .callTimeout(150, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * 云同步专用（2026-11-19）：同步响应体可能到几 MB（换机恢复的消息块），
     * 账号请求的 25s 总超时/20s 读超时把它误判成"连接超时"。这里单独放宽，
     * 并为签名方案 V2 预留足够的传输时间（服务端 V2 签名本身已是毫秒级）。
     */
    private val syncHttp: OkHttpClient = accountHttp.newBuilder()
        .callTimeout(120, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    /**
     * 登录/注册专用：服务器要跑 bcrypt、跨境链路也会抖，25s 对首登偏紧。
     * 单独放宽到 60s，避免"其实已登录成功、只是响应慢"被客户端判成超时。
     */
    private val authHttp: OkHttpClient = http.newBuilder()
        // 账号请求要"快失败、换线路"，但也不能短于服务端真实耗时：
        // 2026-10-18 真机事故：登录接口服务端要跑 bcrypt，实测一次 15.1 秒（服务器弱/限频或哈希强度高），
        // 客户端 20s 总超时 + 12s 读超时正好卡在边界 → 用户看到"服务器响应慢/连接超时"，
        // 而服务端日志里其实是 200 登录成功。这里放宽到 45s 总超时，让慢登录正常走完。
        .callTimeout(45, TimeUnit.SECONDS)
        .addInterceptor(bannedWatch)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .protocols(listOf(Protocol.HTTP_1_1))
        // H5 严格模式：登录请求本身也要设备签名（匿名 bootstrap 后）。
        .addInterceptor(deviceHeader)
        .addInterceptor(signingHeader)
        .build()

    /**
     * 账号服务器线路。
     *
     * 开源版只有一个地址：用户在构建时用 `-PkaiServerBase=` 注入自己的后端。
     * 没有注入时 [KaiServerConfig.effectiveBaseUrl] 是本机 discard 端口，请求会立即失败，
     * 所有服务端功能（登录/会员/云同步/云端环境）自然不可用。
     *
     * 保留 list 结构是为了兼容原有"失败换线路"逻辑；自建多线路时在这里扩展即可。
     */
    private val authBases = listOf(BASE_URL)

    @Volatile
    private var activeBase: String = BASE_URL

    /**
     * 依次尝试可用线路（当前线路优先）。只对幂等/登录类请求使用；
     * 返回成功即记住该线路。业务错误（4xx/5xx）不换线路。
     */
    private fun postWithLineFallback(
        path: String,
        jsonBody: String,
        client: OkHttpClient = authHttp,
    ): Pair<Int, String> {
        val order = (listOf(activeBase) + authBases.filter { it != activeBase }).distinct()
        var last: IOException? = null
        for (base in order.take(2)) {
            try {
                val result = post(path, jsonBody, client, base)
                activeBase = base
                return result
            } catch (t: IOException) {
                if (t is ApiMessageException) throw t
                last = t
            }
        }
        throw last ?: IOException("network error")
    }

    /** 技能包下载专用：包可能是几 MB，25s 总超时不够（但仍要有上限，别无限挂）。 */
    private val bundleHttp: OkHttpClient = http.newBuilder()
        .callTimeout(120, TimeUnit.SECONDS)
        // 真机复测：Cloudflare HTTP/2 在部分国内线路会卡死 → 内容下载同样走 HTTP/1.1
        .protocols(listOf(Protocol.HTTP_1_1))
        .retryOnConnectionFailure(true)
        // 也必须带设备头：/api/kai/content/skills/bundle 在严格设备绑定时会被前置校验
        .addInterceptor(deviceHeader)
        // 内容下载同样要签名（/api/kai/content/ 在受保护前缀里）
        .addInterceptor(signingHeader)
        .build()

    /** 头像/背景上传下载专用：5MB 上限 + 30s 总超时。 */
    private val mediaHttp: OkHttpClient = http.newBuilder()
        .callTimeout(30, TimeUnit.SECONDS)
        .protocols(listOf(Protocol.HTTP_1_1))
        .retryOnConnectionFailure(true)
        // 统一挂设备头（/api/files/token 与 users PATCH 走这条；服务端按需校验）
        .addInterceptor(deviceHeader)
        // H5 严格模式：/api/kai/me/profile 资料修改也受设备签名保护
        .addInterceptor(signingHeader)
        .build()

    suspend fun login(
        email: String,
        password: String,
        acceptedAgreementVersion: String? = null,
    ): Result<Session> = withContext(Dispatchers.IO) {
        try {
            val body = buildJsonObject {
                put("identity", email)
                put("password", password)
                acceptedAgreementVersion?.let {
                    put("agree", true)
                    put("agreement_version", it)
                }
            }.toString()
            val (status, responseBody) = postWithLineFallback("/api/collections/users/auth-with-password", body, authHttp)
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, responseBody))
            // 2026-10-29 真机内测 bug：生产后端（旧版 main.pb.js）在密码错误时把异常吞成
            // **HTTP 200 + 空 body**，客户端直接 parseToJsonElement("") → 抛
            // "Cannot read Json element because of unexpected end of the input"，
            // 用户看到的是技术错误而不是"账号或密码不正确"。这里兜底成人话。
            authBodyProblem(responseBody, action = "登录")?.let { throw ApiMessageException(it) }
            val root = json.parseToJsonElement(responseBody.trim()) as? JsonObject
                ?: throw ApiMessageException("服务器返回格式异常")
            val token = (root["token"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                ?: throw ApiMessageException("服务器没有返回登录凭据")
            val recordObj = root["record"] as? JsonObject
            val emailOut = (recordObj?.get("email") as? JsonPrimitive)
                ?.content?.takeIf { it.isNotBlank() } ?: email
            val userId = (recordObj?.get("id") as? JsonPrimitive)?.content.orEmpty()
            Result.success(Session(token, emailOut, userId))
        } catch (t: Throwable) {
            Result.failure(IOException(friendly(t), t))
        }
    }

    /**
     * token 续期（PocketBase 内置 auth-refresh）：用当前有效 token 换一个新 token。
     * 失败返回 Unauthorized（被删号/被封禁）或网络异常——调用方自行决定是否登出。
     */
    suspend fun refreshSession(token: String): Result<Session> = withContext(Dispatchers.IO) {
        try {
            val (status, responseBody) = postWithLineFallbackAuthed(
                "/api/collections/users/auth-refresh",
                "{}",
                token,
                authHttp,
            )
            if (status == 401) throw Unauthorized()
            // 被封禁的账号续期会被服务端拒绝（403 code=banned）。必须区分于普通 401，
            // 否则客户端会"被动登出"回登录页，而不是弹封禁提示。
            if (status == 403 && parseServerErrorCode(json, responseBody) == "banned") throw Banned()
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, responseBody))
            // 200 + 空/非法 body 不能当成功（服务端钩子吞异常的老 bug；见 authBodyProblem 注释）
            authBodyProblem(responseBody, action = "登录续期")?.let { throw ApiMessageException(it) }
            val root = json.parseToJsonElement(responseBody.trim()) as? JsonObject
                ?: throw ApiMessageException("服务器返回格式异常")
            val fresh = (root["token"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                ?: throw ApiMessageException("服务器没有返回续期凭据")
            val recordObj = root["record"] as? JsonObject
            val emailOut = (recordObj?.get("email") as? JsonPrimitive)
                ?.content?.takeIf { it.isNotBlank() }.orEmpty()
            val userId = (recordObj?.get("id") as? JsonPrimitive)?.content.orEmpty()
            Result.success(Session(fresh, emailOut, userId))
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /**
     * 注册（服务端要求协议同意；封禁/开关由服务端校验）。
     * @param turnstileToken Turnstile 人机校验令牌（服务端开关未开时可为 null）
     */
    suspend fun register(
        email: String,
        password: String,
        agreementVersion: String,
        turnstileToken: String? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val body = buildJsonObject {
                put("email", email)
                put("password", password)
                put("agree", true)
                put("agreement_version", agreementVersion)
                if (!turnstileToken.isNullOrBlank()) put("turnstile_token", turnstileToken)
            }.toString()
            val (status, responseBody) = postWithLineFallback("/api/kai/auth/register", body, authHttp)
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, responseBody))
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(IOException(friendly(t), t))
        }
    }

    /** 协议补记（老账号登录后静默调用；失败不影响使用）。 */
    suspend fun agree(token: String, agreementVersion: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val body = buildJsonObject {
                // 服务端 2026-10 起要求显式 agree=true（防脚本化"补签"）；
                // 这个调用本身就是"用户在协议页点了同意"后才发起的。
                put("agree", true)
                put("agreement_version", agreementVersion)
            }.toString()
            val (status, responseBody) = postWithLineFallbackAuthed("/api/kai/auth/agree", body, token, authHttp)
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, responseBody))
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(IOException(friendly(t), t))
        }
    }

    /** 修改密码（需登录 + 校验旧密码；成功后服务端立即让旧密码失效）。 */
    suspend fun changePassword(token: String, oldPassword: String, newPassword: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val body = buildJsonObject {
                    // 服务端读 body.token 也接受 Authorization；两个都带，兼容两种实现。
                    put("token", token)
                    put("old_password", oldPassword)
                    put("new_password", newPassword)
                }.toString()
                val (status, text) = postWithLineFallbackAuthed("/api/kai/auth/password", body, token, authHttp)
                if (status == 401) throw Unauthorized()
                if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, text))
                Result.success(Unit)
            } catch (t: Throwable) {
                Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
            }
        }

    /** 登出所有设备（P0-3）：服务端轮换 tokenKey，该账号所有已发 token 立即失效。 */
    suspend fun logoutAll(token: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val body = buildJsonObject { put("token", token) }.toString()
            val (status, text) = postWithLineFallbackAuthed("/api/kai/auth/logout-all", body, token, authHttp)
            if (status == 401) throw Unauthorized()
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, text))
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /**
     * 公开功能开关（无需登录）：注册页据此决定要不要显示 Turnstile。
     * 失败返回 null（调用方按"未开启"处理——当前默认姿态）。
     */
    suspend fun fetchPublicFlags(): Flags? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(activeBase + "/api/kai/config/public_flags")
                .header("Accept", "application/json")
                .get()
                .build()
            accountHttp.newCall(req).execute().use { response ->
                if (response.code !in 200..299) return@withContext null
                val root = json.parseToJsonElement(response.body?.string().orEmpty()) as? JsonObject
                    ?: return@withContext null
                val payload = root["payload"] as? JsonObject ?: return@withContext null
                Flags(
                    registrationEnabled = (payload["registration_enabled"] as? JsonPrimitive)?.content == "true",
                    turnstileEnabled = (payload["turnstile_enabled"] as? JsonPrimitive)?.content == "true",
                )
            }
        } catch (t: Throwable) {
            null
        }
    }

    /** 公开功能开关快照。 */
    data class Flags(val registrationEnabled: Boolean, val turnstileEnabled: Boolean)

    /**
     * 公开的「交流与反馈」配置（无需登录）：QQ 群/频道等入口由服务端下发，管理台改完即生效。
     * 失败返回 null，客户端用内置默认（不阻塞欢迎页）。
     */
    suspend fun fetchCommunityPayload(): JsonObject? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(activeBase + "/api/kai/config/community")
                .header("Accept", "application/json")
                .get()
                .build()
            accountHttp.newCall(req).execute().use { response ->
                if (response.code !in 200..299) return@withContext null
                val root = json.parseToJsonElement(response.body?.string().orEmpty()) as? JsonObject
                    ?: return@withContext null
                root["payload"] as? JsonObject
            }
        } catch (t: Throwable) {
            null
        }
    }

    /** 本人资料记录里的媒体文件名（空串 = 未设置）。 */
    data class ProfileRecord(
        val userId: String,
        val avatarFile: String,
        val backgroundFile: String,
        val updated: String,
        val displayName: String = "",
        val bio: String = "",
    )

    /** 读本人 users 记录（先 /me 拿 id，再按 id 取记录；头像/背景只有本人能读）。 */
    suspend fun myProfile(token: String): Result<ProfileRecord> = withContext(Dispatchers.IO) {
        try {
            val me = me(token).getOrElse { throw it }
            val uid = me.id
            if (uid.isBlank()) throw ApiMessageException("无法获取账号信息，请重新登录")
            val req = Request.Builder()
                .url(activeBase + "/api/collections/users/records/" + uid)
                .header("Authorization", "Bearer $token")
                .get()
                .build()
            mediaHttp.newCall(req).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (response.code == 401) throw Unauthorized()
                if (response.code !in 200..299) throw ApiMessageException(parseErrorMessage(response.code, text))
                val obj = json.parseToJsonElement(text) as? JsonObject
                    ?: throw ApiMessageException("响应格式异常，请稍后重试")
                Result.success(parseProfileRecord(obj, uid))
            }
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /**
     * 上传头像/背景：PATCH 本人 users 记录（multipart，字段名 = avatar / profile_background）。
     * 服务端规则仍是 id = @request.auth.id，非本人 token 改不了。
     */
    suspend fun uploadProfileImage(
        token: String,
        userId: String,
        field: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
    ): Result<ProfileRecord> = withContext(Dispatchers.IO) {
        try {
            if (userId.isBlank()) throw ApiMessageException("无法获取账号信息，请重新登录")
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(field, fileName, bytes.toRequestBody(mimeType.toMediaType()))
                .build()
            val req = Request.Builder()
                .url(activeBase + "/api/collections/users/records/" + userId)
                .header("Authorization", "Bearer $token")
                .patch(body)
                .build()
            mediaHttp.newCall(req).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (response.code == 401) throw Unauthorized()
                if (response.code !in 200..299) throw ApiMessageException(parseErrorMessage(response.code, text))
                val obj = json.parseToJsonElement(text) as? JsonObject
                    ?: throw ApiMessageException("响应格式异常，请稍后重试")
                Result.success(parseProfileRecord(obj, userId))
            }
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /**
     * 下载本人头像/背景文件。
     * 文件字段是 protected：PB 要求先换一个短时 file token，再拼到 URL 上；
     * 直接带 Bearer 访问会 404（实测），所以这里固定先取 token。
     */
    suspend fun downloadProfileFile(
        token: String,
        userId: String,
        fileName: String,
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        try {
            if (userId.isBlank() || fileName.isBlank()) throw ApiMessageException("文件不存在")
            val fileToken = fetchFileToken(token).orEmpty()
            if (fileToken.isBlank()) throw ApiMessageException("无法读取头像，请重新登录")
            val url = activeBase + "/api/files/users/" + userId + "/" + fileName +
                "?token=" + URLEncoder.encode(fileToken, "UTF-8")
            val req = Request.Builder().url(url).get().build()
            mediaHttp.newCall(req).execute().use { response ->
                if (response.code !in 200..299) throw ApiMessageException("头像文件读取失败")
                val bytes = response.body?.bytes() ?: throw ApiMessageException("文件为空")
                Result.success(bytes)
            }
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /** 换短时文件访问 token（PB 内置 /api/files/token）。 */
    private suspend fun fetchFileToken(token: String): String? {
        return try {
            val req = Request.Builder()
                .url(activeBase + "/api/files/token")
                .header("Authorization", "Bearer $token")
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            mediaHttp.newCall(req).execute().use { response ->
                if (response.code == 401) throw Unauthorized()
                if (response.code !in 200..299) return null
                val text = response.body?.string().orEmpty()
                val obj = json.parseToJsonElement(text) as? JsonObject ?: return null
                (obj["token"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
            }
        } catch (t: Throwable) {
            null
        }
    }

    /** 修改昵称/简介（走服务端白名单端点 /api/kai/me/profile；不再 PATCH users 集合）。 */
    suspend fun updateProfileText(
        token: String,
        userId: String,
        displayName: String,
        bio: String,
    ): Result<ProfileRecord> = withContext(Dispatchers.IO) {
        try {
            if (userId.isBlank()) throw ApiMessageException("无法获取账号信息，请重新登录")
            val body = buildJsonObject {
                put("name", displayName)
                put("bio", bio)
            }.toString()
            val req = Request.Builder()
                .url(activeBase + "/api/kai/me/profile")
                .header("Authorization", "Bearer $token")
                .patch(body.toRequestBody("application/json".toMediaType()))
                .build()
            mediaHttp.newCall(req).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (response.code == 401) throw Unauthorized()
                if (response.code !in 200..299) throw ApiMessageException(parseErrorMessage(response.code, text))
                val obj = json.parseToJsonElement(text) as? JsonObject
                    ?: throw ApiMessageException("响应格式异常，请稍后重试")
                // 白名单端点返回 {ok, profile:{...}}；兼容旧形态（直接是 users 记录）。
                val profileObj = obj["profile"] as? JsonObject ?: obj
                Result.success(parseProfileRecord(profileObj, userId))
            }
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    private fun parseProfileRecord(obj: JsonObject, uid: String): ProfileRecord {
        fun str(name: String): String = (obj[name] as? JsonPrimitive)?.content.orEmpty()
        return ProfileRecord(
            userId = uid,
            avatarFile = str("avatar").trim(),
            backgroundFile = str("profile_background").trim(),
            updated = str("updated"),
            displayName = str("name").trim(),
            bio = str("bio").trim(),
        )
    }

    /** 账号心跳：封禁状态 / 公告 / 内容版本。 */
    suspend fun me(token: String): Result<MeInfo> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(activeBase + "/api/kai/me")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $token")
                .get()
                .build()
            accountHttp.newCall(req).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (response.code == 401) throw Unauthorized()
                if (response.code == 403) {
                    // 2026-11-03 用户反馈（清数据后登录卡住）：严格设备/attestation 的 403
                    // 以前被当成普通 IOException → 启动门禁误报“网络连接失败”并反复重试。
                    when (parseServerErrorCode(json, text)) {
                        "banned" -> throw Banned()
                        "device_not_bound" -> throw DeviceNotBound()
                        "device_not_registered",
                        "signature_required",
                        "signature_check_failed",
                        "signature_invalid",
                        "device_credential_unavailable",
                        -> throw DeviceNotRegistered()
                        "device_not_attested", "attestation_failed" -> throw DeviceNotAttested()
                        "device_restricted" -> {
                            val reason = runCatching {
                                val obj = json.parseToJsonElement(text) as JsonObject
                                (obj["reason"] as? JsonPrimitive)?.content.orEmpty()
                            }.getOrDefault("")
                            throw DeviceRestricted(reason)
                        }
                    }
                }
                if (response.code !in 200..299) throw ApiMessageException(parseErrorMessage(response.code, text))
                val root = json.parseToJsonElement(text) as? JsonObject
                    ?: throw ApiMessageException("响应格式异常，请稍后重试")
                val user = root["user"] as? JsonObject ?: JsonObject(emptyMap())
                val announcements = ArrayList<Announcement>()
                (root["announcements"] as? JsonArray)?.forEach { el ->
                    val o = el as? JsonObject ?: return@forEach
                    announcements.add(
                        Announcement(
                            id = (o["id"] as? JsonPrimitive)?.content.orEmpty(),
                            title = (o["title"] as? JsonPrimitive)?.content.orEmpty(),
                            body = (o["body"] as? JsonPrimitive)?.content.orEmpty(),
                            level = (o["level"] as? JsonPrimitive)?.content ?: "info",
                            created = (o["created"] as? JsonPrimitive)?.content.orEmpty(),
                        ),
                    )
                }
                val contentObj = root["content"] as? JsonObject ?: JsonObject(emptyMap())
                fun intOf(key: String): Int = ((contentObj[key] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0).toInt()
                Result.success(
                    MeInfo(
                        id = (user["id"] as? JsonPrimitive)?.content.orEmpty(),
                        email = (user["email"] as? JsonPrimitive)?.content.orEmpty(),
                        banned = (user["banned"] as? JsonPrimitive)?.content == "true",
                        agreementVersion = (user["agreement_version"] as? JsonPrimitive)?.content.orEmpty(),
                        announcements = announcements,
                        content = ContentVersions(
                            promptPack = intOf("prompt_pack_version"),
                            mcpPresets = intOf("mcp_presets_version"),
                            skillsBundle = intOf("skills_bundle_version"),
                        ),
                    ),
                )
            }
        } catch (t: Throwable) {
            Result.failure(
                if (t is Unauthorized || t is DeviceNotBound || t is DeviceNotRegistered ||
                    t is DeviceNotAttested || t is DeviceRestricted
                ) {
                    t
                } else {
                    IOException(friendly(t), t)
                },
            )
        }
    }

    /**
     * 活跃上报：刷新在线状态；[launch] = true 时启动次数 +1。
     * App 冷启动时调一次（管理台看"在线 / 启动次数"）；失败静默。
     */
    suspend fun reportActivity(token: String, launch: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val body = buildJsonObject { put("launch", launch) }.toString()
            val (status, text) = postAuthed("/api/kai/activity", body, token)
            if (status == 401) throw Unauthorized()
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, text))
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /** 设备上报（登录成功后后台调用；失败静默，别打扰用户）。 */
    suspend fun registerDevice(
        deviceId: String,
        model: String,
        vendor: String,
        osVersion: String,
        appVersion: String,
        token: String? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val body = buildJsonObject {
                put("device_id", deviceId)
                put("model", model)
                put("vendor", vendor)
                put("os_version", osVersion)
                put("app_version", appVersion)
            }.toString()
            // 带 token 时服务端会把设备绑定到账号（管理台可见、device_limit 才生效）；
            // 不带 token 只做匿名上报——登录后的调用必须带上。
            val cleanToken = token?.takeIf { it.isNotBlank() }
            val (status, responseBody) = if (cleanToken != null) {
                postAuthed("/api/kai/devices/register", body, cleanToken)
            } else {
                post("/api/kai/devices/register", body)
            }
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, responseBody))
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(IOException(friendly(t), t))
        }
    }

    // ---------- 内容下发（二期）：技能包 / MCP 预设 / 提示词包，登录后才取 ----------

    /** 技能包清单（服务器当前发布版本的元信息）。 */
    data class SkillsManifest(
        val version: Int,
        val sha256: String,
        val size: Long,
        val filesCount: Int,
        val notes: String,
    )

    /** 云端 MCP 预设条目。 */
    data class RemotePreset(val name: String, val url: String, val note: String)

    data class McpPresetsPayload(val version: Int, val items: List<RemotePreset>)

    /**
     * 提示词包：extra_rules 为补充规则；base_rules 非空时整套替换内置规则正文（B 方案）。
     *
     * v45 起多 `level_rules`：每档专属执行策略（fast/standard/expert/auto），只认 4 个 key、
     * 单段 ≤4000 字符；解析失败/缺失 → 空 map（客户端回退本地文案，绝不出现"没有规则"）。
     */
    data class PromptPackPayload(
        val version: Int,
        val extraRules: String,
        val baseRules: String,
        val levelRules: Map<String, String> = emptyMap(),
    )

    // ---------- 商业化权益（2026-10-27） ----------

    /** 单个功能的权益状态。reason 取值见服务端 ent.js：ok / plan_required / quota_exceeded / disabled / revoked / expired / rollout_excluded。 */
    data class EntFeature(
        val ok: Boolean,
        val reason: String,
        val quotaLeft: Int,
        val quotaLimit: Int,
    )

    /**
     * 权益快照。
     *
     * **这不是授权凭证。** 它只用于 UI 提前置灰、显示剩余次数，避免"点进去才报错"。
     * 真正的放行永远发生在服务端：伪造这份数据不会让任何付费接口返回内容。
     */
    data class EntSnapshot(
        val plan: String,
        val planExpires: String,
        val features: Map<String, EntFeature>,
        val ttlSeconds: Int,
    )

    /**
     * 会员状态（2026-10-28 会员体系，契约 §2.1）。
     *
     * 字段口径是**跨执行面契约**：UI 直接读这些字段显示状态/卡网/权益列表，
     * 改字段名必须同步 UI 与管理台。`isMember` 由服务端按 `planRank>=10 && planActive` 判定，
     * 客户端不自行推断（本地只按到期时间做二次校验）。
     */
    data class MembershipInfo(
        val plan: String,
        val planExpires: String,
        val isMember: Boolean,
        val daysLeft: Int,
        val cardUrl: String,
        val priceNote: String,
        val benefits: List<String>,
        val redeemEnabled: Boolean,
        val contact: String,
        /** 免费模式（服务端虚拟会员；关闭后自动恢复真实套餐）。 */
        val freeMode: Boolean = false,
        val freeModeLabel: String = "",
        val freeModeMode: String = "",
        val freeModeExpires: String = "",
        val freeModeNote: String = "",
    )

    /** 兑换成功后的新状态（契约 §2.1）。 */
    data class RedeemResult(
        val plan: String,
        val planExpires: String,
        val daysLeft: Int,
        val durationLabel: String,
    )

    /** H10：服务端签发的短期权益 token（TTL 600s）。 */
    data class EntToken(
        val token: String,
        val expEpochSec: Long,
        val plan: String,
        val member: Boolean,
    )

    suspend fun fetchEntitlementSnapshot(token: String): Result<EntSnapshot> = withContext(Dispatchers.IO) {
        try {
            val (status, body) = getAuthed("/api/kai/ent/snapshot", token)
            if (status == 401) throw Unauthorized()
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, body))
            val root = json.parseToJsonElement(body) as? JsonObject
                ?: throw ApiMessageException("服务器返回格式异常")
            val feats = LinkedHashMap<String, EntFeature>()
            (root["features"] as? JsonObject)?.forEach { (k, v) ->
                val o = v as? JsonObject ?: return@forEach
                feats[k] = EntFeature(
                    ok = (o["ok"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false,
                    reason = (o["reason"] as? JsonPrimitive)?.content ?: "unknown",
                    quotaLeft = (o["quota_left"] as? JsonPrimitive)?.content?.toIntOrNull() ?: -1,
                    quotaLimit = (o["quota_limit"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0,
                )
            }
            Result.success(
                EntSnapshot(
                    plan = (root["plan"] as? JsonPrimitive)?.content ?: "free",
                    planExpires = (root["plan_expires"] as? JsonPrimitive)?.content.orEmpty(),
                    features = feats,
                    ttlSeconds = (root["ttl_sec"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 300,
                ),
            )
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /**
     * H10（2026-11-01）：获取服务端签发的短期权益 token。
     * 客户端只负责携带（X-KAI-Ent-Token），真实授权仍在服务端。
     */
    suspend fun fetchEntToken(token: String): Result<EntToken> = withContext(Dispatchers.IO) {
        try {
            val (status, body) = postAuthed("/api/kai/ent/token", "{}", token)
            if (status == 401) throw Unauthorized()
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, body))
            val root = json.parseToJsonElement(body) as? JsonObject
                ?: throw ApiMessageException("服务器返回格式异常")
            val tok = (root["token"] as? JsonPrimitive)?.content.orEmpty()
            if (tok.isBlank()) throw ApiMessageException("权益 token 为空")
            Result.success(
                EntToken(
                    token = tok,
                    expEpochSec = (root["exp"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L,
                    plan = (root["plan"] as? JsonPrimitive)?.content ?: "free",
                    member = (root["member"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false,
                ),
            )
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /** P0-1：领取一次性 attestation challenge（需要设备签名，已注册设备即可）。 */
    suspend fun fetchAttestChallenge(token: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val (status, text) = postAuthed("/api/kai/attest/challenge", "{}", token)
            if (status == 401) throw Unauthorized()
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, text))
            val root = json.parseToJsonElement(text) as? JsonObject
                ?: throw ApiMessageException("服务器返回格式异常")
            val challenge = (root["challenge"] as? JsonPrimitive)?.content.orEmpty()
            if (challenge.isBlank()) throw ApiMessageException("attestation challenge 为空")
            Result.success(challenge)
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /** P0-1：上报 native 证明；服务端校验 APK 哈希白名单后才标记 attested。 */
    suspend fun verifyAttestation(token: String, challenge: String, proof: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val body = buildJsonObject {
                    put("challenge", challenge)
                    put("proof", proof)
                }.toString()
                val (status, text) = postAuthed("/api/kai/attest/verify", body, token)
                if (status == 401) throw Unauthorized()
                if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, text))
                Result.success(Unit)
            } catch (t: Throwable) {
                Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
            }
        }

    /** P1-2：服务端执行编排（专家/自动/并行子代理）。 */
    data class RunOrchestration(
        val extraSystem: String,
        val subagentSystem: String,
        val subagentLimit: Int,
        val stepsTotal: Int,
    )

    data class RunStart(val runId: String, val runToken: String, val orchestration: RunOrchestration)

    /** 开始一次服务端许可的执行；free/未授权会返回 feature_required。 */
    suspend fun runStart(token: String, mode: String): Result<RunStart> = withContext(Dispatchers.IO) {
        try {
            val body = buildJsonObject { put("mode", mode) }.toString()
            val (status, text) = postAuthed("/api/kai/run/start", body, token)
            if (status == 401) throw Unauthorized()
            if (status !in 200..299) {
                logRunFailure("runStart", status, text)
                throw ApiMessageException(parseErrorMessage(status, text))
            }
            val root = json.parseToJsonElement(text) as? JsonObject
                ?: throw ApiMessageException("服务器返回格式异常")
            val runId = (root["run_id"] as? JsonPrimitive)?.content.orEmpty()
            val runToken = (root["run_token"] as? JsonPrimitive)?.content.orEmpty()
            val orch = root["orchestration"] as? JsonObject ?: JsonObject(emptyMap())
            if (runId.isBlank() || runToken.isBlank()) throw ApiMessageException("没有拿到执行许可，请重新开始任务")
            Result.success(
                RunStart(
                    runId = runId,
                    runToken = runToken,
                    orchestration = RunOrchestration(
                        extraSystem = (orch["extra_system"] as? JsonPrimitive)?.content.orEmpty(),
                        subagentSystem = (orch["subagent_system"] as? JsonPrimitive)?.content.orEmpty(),
                        subagentLimit = (orch["subagent_limit"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0,
                        stepsTotal = (orch["steps_total"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0,
                    ),
                ),
            )
        } catch (t: Throwable) {
            logRunFailure("runStart", t)
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /** 每个子代理/关键步骤前换取一次性 permit（服务端扣减配额）。 */
    suspend fun runCheck(token: String, runToken: String, action: String): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val body = buildJsonObject {
                    put("run_token", runToken)
                    put("action", action)
                }.toString()
                val (status, text) = postAuthed("/api/kai/run/check", body, token)
                if (status == 401) throw Unauthorized()
                if (status !in 200..299) {
                    logRunFailure("runCheck", status, text)
                    throw ApiMessageException(parseErrorMessage(status, text))
                }
                val root = json.parseToJsonElement(text) as? JsonObject
                    ?: throw ApiMessageException("响应格式异常，请稍后重试")
                val permit = (root["permit"] as? JsonPrimitive)?.content.orEmpty()
                if (permit.isBlank()) throw ApiMessageException("没有拿到执行许可，请重新开始任务")
                Result.success(permit)
            } catch (t: Throwable) {
                logRunFailure("runCheck", t)
                Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
            }
        }

    suspend fun runFinish(token: String, runToken: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val body = buildJsonObject { put("run_token", runToken) }.toString()
            val (status, text) = postAuthed("/api/kai/run/finish", body, token)
            if (status == 401) throw Unauthorized()
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, text))
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /**
     * P0-2：服务端执行一次模型调用（BYOK：api_key 只随本次请求临时上传，不落库）。
     * body 由 RunGuard 组装（run_token + api + messages/tools）；返回服务端解析后的 JSON。
     */
    suspend fun runExecute(token: String, bodyJson: String): Result<JsonObject> =
        withContext(Dispatchers.IO) {
            try {
                val (status, text) = postAuthed("/api/kai/run/execute", bodyJson, token, runHttp)
                if (status == 401) throw Unauthorized()
                if (status !in 200..299) {
                    logRunFailure("runExecute", status, text)
                    throw ApiMessageException(parseErrorMessage(status, text))
                }
                val root = json.parseToJsonElement(text) as? JsonObject
                    ?: throw ApiMessageException("响应格式异常，请稍后重试")
                Result.success(root)
            } catch (t: Throwable) {
                logRunFailure("runExecute", t)
                Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
            }
        }

    /**
     * H8（2026-11-01）：上报客户端完整性自检结果（只含布尔信号/哈希，不含敏感标识）。
     */
    suspend fun reportIntegrity(
        token: String,
        result: com.mobileagent.security.IntegrityGuard.Result,
        appVersion: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val signals = buildJsonObject {
                result.signals.forEach { (k, v) -> put(k, v) }
            }
            val body = buildJsonObject {
                put("device_id", requestSigner.deviceId() ?: deviceIdentity.id)
                put("ok", result.ok)
                put("signals", signals)
                put("apk_sha256", result.apkSha256)
                put("app_version", appVersion)
            }.toString()
            val (status, text) = postAuthed("/api/kai/security/integrity", body, token)
            if (status == 401) throw Unauthorized()
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, text))
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /**
     * 云端资产：Frida 脚本模板（2026-10-27 从 APK 迁出）。
     *
     * 返回 id -> script 的映射。**脚本正文只在服务端**，拆包拿不到；
     * 客户端只保留了模板目录（id/title/description）。
     */    suspend fun fetchFridaTemplates(token: String): Result<Map<String, String>> =
        withContext(Dispatchers.IO) {
            try {
                val (status, body) = getAuthed("/api/kai/content/assets/frida_templates", token)
                if (status == 401) throw Unauthorized()
                if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, body))
                val root = json.parseToJsonElement(body) as? JsonObject
                    ?: throw ApiMessageException("响应格式异常，请稍后重试")
                val payload = root["payload"] as? JsonObject
                    ?: throw ApiMessageException("资产格式异常")
                val list = payload["templates"] as? kotlinx.serialization.json.JsonArray
                    ?: throw ApiMessageException("资产缺少 templates")
                val out = LinkedHashMap<String, String>()
                list.forEach { el ->
                    val o = el as? JsonObject ?: return@forEach
                    val id = (o["id"] as? JsonPrimitive)?.content.orEmpty()
                    val script = (o["script"] as? JsonPrimitive)?.content.orEmpty()
                    if (id.isNotBlank() && script.isNotBlank()) out[id] = script
                }
                if (out.isEmpty()) throw ApiMessageException("资产为空")
                Result.success(out)
            } catch (t: Throwable) {
                Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
            }
        }

    /**
     * 云端智能体内容包（2026-10-28）：工具说明书 + 智能体提示词 + 领域正文。
     *
     * 一次性下发约 60–100KB JSON；客户端加密缓存、6 小时内不重复拉。
     * 这里返回 payload 原文，由 ContentSync 解析成 `AgentPack`（不在这里耦合数据模型）。
     * 内容在服务端 = 拆包拿不到；以后要按会员动态下发，服务端按权益裁剪这个包即可。
     */
    suspend fun fetchAgentPack(token: String): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val (status, body) = getAuthed("/api/kai/content/assets/agent_pack", token)
                if (status == 401) throw Unauthorized()
                if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, body))
                val root = json.parseToJsonElement(body) as? JsonObject
                    ?: throw ApiMessageException("响应格式异常，请稍后重试")
                val payload = root["payload"] ?: throw ApiMessageException("资产缺少 payload")
                val text = payload.toString()
                if (text.length < 2 || text == "{}") throw ApiMessageException("资产为空")
                Result.success(text)
            } catch (t: Throwable) {
                Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
            }
        }

    /**
     * 会员专属内容包（`agent_pack_pro`，2026-10-28）。
     *
     * 与免费包**同结构**，服务端按 `expert_mode` 权益硬锁：非会员 403。
     * 客户端把它作为 overlay 叠在免费包之上（见 `CloudPackStore.installProJson`），
     * 所以拿不到时只是"少一部分专家/自动内容"，基础任务不受影响。
     */
    suspend fun fetchAgentPackPro(token: String): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val (status, body) = getAuthed("/api/kai/content/assets/agent_pack_pro", token)
                if (status == 401) throw Unauthorized()
                // 403 = 非会员/权益失效：调用方要能区分，才能"清 pro 缓存 + 冷却"，而不是反复重试
                if (status == 403) throw Forbidden()
                if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, body))
                val root = json.parseToJsonElement(body) as? JsonObject
                    ?: throw ApiMessageException("响应格式异常，请稍后重试")
                val payload = root["payload"] ?: throw ApiMessageException("资产缺少 payload")
                val text = payload.toString()
                if (text.length < 2 || text == "{}") throw ApiMessageException("资产为空")
                Result.success(text)
            } catch (t: Throwable) {
                Result.failure(if (t is Unauthorized || t is Forbidden) t else IOException(friendly(t), t))
            }
        }

    /** 会员状态 + 卡网配置（契约 §1.2 `/api/kai/ent/membership`）。 */
    suspend fun fetchMembership(token: String): Result<MembershipInfo> = withContext(Dispatchers.IO) {
        try {
            val (status, body) = getAuthed("/api/kai/ent/membership", token)
            if (status == 401) throw Unauthorized()
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, body))
            Result.success(MembershipParsing.parseMembership(json, body))
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /**
     * 核销兑换码（契约 §1.2 `/api/kai/ent/redeem`）。
     *
     * 客户端只提交 code；**核销/时长/到期全在服务端事务里完成**。
     * 失败文案按契约做中性化：不区分"不存在/已用完/已过期"（服务端故意不泄露）。
     */
    suspend fun redeemMembershipCode(token: String, code: String): Result<RedeemResult> =
        withContext(Dispatchers.IO) {
            try {
                val body = buildJsonObject { put("code", code.trim()) }.toString()
                val (status, text) = postAuthed("/api/kai/ent/redeem", body, token)
                if (status == 401) throw Unauthorized()
                if (status !in 200..299) {
                    throw ApiMessageException(MembershipParsing.redeemErrorMessage(json, status, text))
                }
                val envelope = MembershipParsing.parseRedeem(json, text)
                if (!envelope.ok) throw ApiMessageException("兑换失败，请检查兑换码后重试")
                Result.success(envelope.result)
            } catch (t: Throwable) {
                Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
            }
        }

    /**
     * 会员转化漏斗上报（`POST /api/kai/ent/event`，2026-11-14）。
     *
     * 旧版服务端没有这个接口，会返回 404；这里按成功处理，调用方永远静默。
     * 埋点不是主流程，任何失败都不能阻塞购买/兑换/刷新。
     */
    suspend fun reportMembershipEvent(
        token: String,
        event: String,
        source: String,
        appVersion: String,
        platform: String,
        meta: Map<String, String> = emptyMap(),
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val metaJson = JsonObject(meta.mapValues { (_, value) -> JsonPrimitive(value) })
            val body = buildJsonObject {
                put("event", event)
                put("source", source)
                put("app_version", appVersion)
                put("platform", platform)
                put("meta", metaJson)
            }.toString()
            val (status, text) = postAuthed("/api/kai/ent/event", body, token)
            if (status == 401) throw Unauthorized()
            // 404 = 线上还是老服务端；埋点不能因此让会员页出现错误提示。
            if (status == 404 || status in 200..299) return@withContext Result.success(Unit)
            throw ApiMessageException(parseErrorMessage(status, text))
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /**
     * P0-1 设备注册：登录后向服务端领一次性 challenge，换服务端生成的 device_id/secret。
     * 客户端不再自选 device_id/secret（那是上一轮被伪造的根因）；secret 只此一次下发，
     * 调用方必须立刻存 Android Keystore（见 RequestSigner.installServerCredentials）。
     */
    data class DeviceCredentials(val deviceId: String, val deviceSecret: String)

    suspend fun registerDevice(token: String): Result<DeviceCredentials> = withContext(Dispatchers.IO) {
        try {
            val (status1, text1) = postAuthed("/api/kai/dev/challenge", "{}", token)
            if (status1 == 401) throw Unauthorized()
            if (status1 !in 200..299) throw ApiMessageException(parseErrorMessage(status1, text1))
            val root1 = json.parseToJsonElement(text1) as? JsonObject
                ?: throw ApiMessageException("服务器返回格式异常")
            val challenge = (root1["challenge"] as? JsonPrimitive)?.content.orEmpty()
            if (challenge.isBlank()) throw ApiMessageException("设备注册 challenge 为空")

            val body = buildJsonObject { put("challenge", challenge) }.toString()
            val (status2, text2) = postAuthed("/api/kai/dev/register", body, token)
            if (status2 == 401) throw Unauthorized()
            if (status2 !in 200..299) throw ApiMessageException(parseErrorMessage(status2, text2))
            val root2 = json.parseToJsonElement(text2) as? JsonObject
                ?: throw ApiMessageException("服务器返回格式异常")
            val deviceId = (root2["device_id"] as? JsonPrimitive)?.content.orEmpty()
            val secret = (root2["device_secret"] as? JsonPrimitive)?.content.orEmpty()
            if (deviceId.isBlank() || secret.length < 32) throw ApiMessageException("服务器返回的设备凭据无效")
            Result.success(DeviceCredentials(deviceId, secret))
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /** 兼容旧调用（已改为服务端发钥流程；旧参数不再使用）。 */
    @Deprecated("使用 registerDevice(token)")
    suspend fun registerDeviceKey(token: String, deviceId: String, secret: String): Result<Unit> =
        registerDevice(token).map { Unit }

    /**
     * P0-2（2026-11-05）：注册 Android Keystore 硬件公钥到服务端。
     * 每个设备只注册一次；服务端已有不同公钥会返回 409（需要人工重置）。
     */
    suspend fun registerHardwareKey(token: String, pubkeyHex: String): Result<Boolean> =
        withContext(Dispatchers.IO) {
            try {
                val body = buildJsonObject { put("pubkey", pubkeyHex) }.toString()
                val (status, text) = postAuthed("/api/kai/dev/hwkey", body, token)
                if (status == 401) throw Unauthorized()
                if (status == 409) return@withContext Result.success(false)
                if (status !in 200..299) {
                    throw ApiMessageException(parseErrorMessage(status, text))
                }
                Result.success(true)
            } catch (t: Throwable) {
                Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
            }
        }

    /** 单功能预检（服务端权威）。客户端在"即将执行付费动作"时用它兜底刷新。 */
    suspend fun checkFeature(token: String, feature: String): Result<EntFeature> = withContext(Dispatchers.IO) {
        try {
            val body = buildJsonObject { put("feature", feature) }.toString()
            val (status, text) = postAuthed("/api/kai/ent/check", body, token)
            if (status == 401) throw Unauthorized()
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, text))
            val root = json.parseToJsonElement(text) as? JsonObject
                ?: throw ApiMessageException("服务器返回格式异常")
            Result.success(
                EntFeature(
                    ok = (root["ok"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false,
                    reason = (root["reason"] as? JsonPrimitive)?.content ?: "unknown",
                    quotaLeft = (root["quota_left"] as? JsonPrimitive)?.content?.toIntOrNull() ?: -1,
                    quotaLimit = (root["quota_limit"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0,
                ),
            )
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /**
     * 技能包清单。返回 null = 服务器未发布技能包（不是错误）；
     * 401 抛 Unauthorized（调用方按登录态处理）。
     */
    suspend fun fetchSkillsManifest(token: String): Result<SkillsManifest?> = withContext(Dispatchers.IO) {
        try {
            val (status, body) = getAuthed("/api/kai/content/skills/manifest", token)
            if (status == 401) throw Unauthorized()
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, body))
            val root = json.parseToJsonElement(body) as? JsonObject
                ?: throw ApiMessageException("服务器返回格式异常")
            val version = ((root["version"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0).toInt()
            val latest = root["latest"] as? JsonObject
            if (version <= 0 || latest == null) return@withContext Result.success(null)
            Result.success(
                SkillsManifest(
                    version = version,
                    sha256 = (latest["sha256"] as? JsonPrimitive)?.content.orEmpty(),
                    size = ((latest["size"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0).toLong(),
                    filesCount = ((latest["files_count"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0).toInt(),
                    notes = (latest["notes"] as? JsonPrimitive)?.content.orEmpty(),
                ),
            )
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /**
     * 下载技能包到本地文件（流式落盘，不进内存整包）。
     * device_id / app_version 作为查询参数随包上报（服务端下载审计用）。
     * 返回写入的字节数；sha256 校验由调用方对落盘文件做。
     */
    suspend fun downloadSkillsBundleTo(
        token: String,
        destFile: java.io.File,
        deviceId: String,
        appVersion: String,
    ): Result<Long> = withContext(Dispatchers.IO) {
        try {
            val url = (activeBase + "/api/kai/content/skills/bundle").toHttpUrl().newBuilder()
                .addQueryParameter("device_id", deviceId)
                .addQueryParameter("app_version", appVersion)
                .build()
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/octet-stream")
                .header("Authorization", "Bearer $token")
                .get()
                .build()
            bundleHttp.newCall(request).execute().use { response ->
                if (response.code == 401) throw Unauthorized()
                if (response.code !in 200..299) {
                    throw ApiMessageException(parseErrorMessage(response.code, response.body?.string().orEmpty()))
                }
                val bytesWritten = response.body?.byteStream()?.use { input ->
                    destFile.parentFile?.mkdirs()
                    destFile.outputStream().use { output -> input.copyTo(output) }
                } ?: throw ApiMessageException("服务器没有返回技能包内容")
                Result.success(bytesWritten)
            }
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /** MCP 预设（服务器未发布时返回 version=0 空列表，不是错误）。 */
    suspend fun fetchMcpPresets(token: String): Result<McpPresetsPayload> = withContext(Dispatchers.IO) {
        try {
            val (status, body) = getAuthed("/api/kai/content/mcp_presets", token)
            if (status == 401) throw Unauthorized()
            if (status == 404) return@withContext Result.success(McpPresetsPayload(0, emptyList()))
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, body))
            val root = json.parseToJsonElement(body) as? JsonObject
                ?: throw ApiMessageException("服务器返回格式异常")
            val version = ((root["version"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0).toInt()
            val items = ArrayList<RemotePreset>()
            (root["items"] as? JsonArray)?.forEach { el ->
                val o = el as? JsonObject ?: return@forEach
                items.add(
                    RemotePreset(
                        name = (o["name"] as? JsonPrimitive)?.content.orEmpty(),
                        url = (o["url"] as? JsonPrimitive)?.content.orEmpty(),
                        note = (o["note"] as? JsonPrimitive)?.content.orEmpty(),
                    ),
                )
            }
            Result.success(McpPresetsPayload(version, items))
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /** 提示词包（未发布/停用时返回 version=0 空内容）。 */
    suspend fun fetchPromptPack(token: String): Result<PromptPackPayload> = withContext(Dispatchers.IO) {
        try {
            val (status, body) = getAuthed("/api/kai/content/prompt_pack", token)
            if (status == 401) throw Unauthorized()
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, body))
            // 纯解析抽到 PromptPackParsing（可单测）：v45 的 level_rules 缺失/坏值 → 空 map，不阻断 base_rules
            val payload = runCatching { PromptPackParsing.parse(json, body) }.getOrElse {
                throw ApiMessageException("服务器返回格式异常")
            }
            Result.success(payload)
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    // ---------- 用户数据云同步（三期）：pull / push / delete / 对话 ----------

    /** 同步条目（pull 返回；contentJson 是服务端原样带回的 JSON 文本）。 */
    data class SyncItem(val key: String, val rev: Int, val deleted: Boolean, val contentJson: String)

    data class SyncPullPage(
        val serverTime: String,
        val items: List<SyncItem>,
        val protocolVersion: Int = 1,
    )

    /** 待上传条目（rev=0 表示新建）。 */
    data class SyncPushItem(val key: String, val rev: Int, val contentJson: String)

    /** push 遇乐观并发冲突（409）：服务端带回云端当前值（key → (云端 rev, 云端内容 JSON)）。 */
    class SyncConflictException(
        val kind: String,
        val conflicts: Map<String, Pair<Int, String>>,
        /** Items from the same batch that were committed before a later conflict. */
        val applied: Map<String, Int> = emptyMap(),
        /** 服务端这一批全部冲突数（可能大于 conflicts.size：>20 条时被截断）。 */
        val conflictCount: Int = conflicts.size,
        /** true = 服务端因 409 响应体上限截断了 conflicts；需要立即全量对账一次。 */
        val truncated: Boolean = false,
    ) : IOException("同步冲突")

    /** 2026-11-08 P0-1：云同步响应验签失败 → 不是官方云端，绝不能把数据当官方云用。 */
    class NonOfficialCloudException : IOException("无法验证云端身份，已暂停同步；请检查网络或代理设置后重试")

    /**
     * 拉取某类目的云端条目（含墓碑），自动跟随服务端分页。
     *
     * @param since 上一次 pull 返回的 `server_time`（增量水位）；null/空 = 全量。
     *              只会在**第一页**带上：后续页用 cursor keyset 续页，再叠加 since 会改变语义。
     *              服务端会把 ISO 时间归一成 PB autodate 形态再比较；格式不认识会 400。
     */
    suspend fun syncPull(token: String, kind: String, since: String? = null): Result<SyncPullPage> = withContext(Dispatchers.IO) {
        try {
            val items = ArrayList<SyncItem>()
            var serverTime = ""
            var cursor: String? = null
            var protocolVersion = 1
            val seenCursors = HashSet<String>()
            while (true) {
                val sinceParam = since?.takeIf { it.isNotBlank() && cursor == null }
                val path = buildString {
                    append("/api/kai/sync/pull?kind=$kind")
                    sinceParam?.let {
                        append("&since=" + java.net.URLEncoder.encode(it, "UTF-8"))
                    }
                    cursor?.let { append("&cursor=$it") }
                }
                val (status, body, sig, sig2) = getAuthedSync(path, token)
                if (status == 401) throw Unauthorized()
                if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, body))
                if (!com.mobileagent.security.SyncSignature.isOfficial(body, sig, sig2)) throw NonOfficialCloudException()
                val root = json.parseToJsonElement(body) as? JsonObject
                    ?: throw ApiMessageException("响应格式异常，请稍后重试")
                if (serverTime.isBlank()) serverTime = (root["server_time"] as? JsonPrimitive)?.content.orEmpty()
                protocolVersion = (root["protocol_version"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 1
                (root["items"] as? JsonArray)?.forEach { el ->
                    val o = el as? JsonObject ?: return@forEach
                    items.add(
                        SyncItem(
                            key = (o["key"] as? JsonPrimitive)?.content.orEmpty(),
                            rev = ((o["rev"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0).toInt(),
                            deleted = (o["deleted"] as? JsonPrimitive)?.content == "true",
                            contentJson = decodeSyncContent(o["content"]),
                        ),
                    )
                }
                val next = SyncProtocol.nextCursor(root)
                if (next == null) break
                if (next.isBlank() || !seenCursors.add(next)) throw ApiMessageException("服务器分页游标异常")
                cursor = next
            }
            Result.success(
                SyncPullPage(
                    serverTime = serverTime,
                    items = items,
                    protocolVersion = protocolVersion,
                ),
            )
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /**
     * 推送一批条目（≤200 调用方自行分批）。成功返回 key → 新 rev。
     * 409 → [SyncConflictException]（带云端当前值，调用方按「云端保留 + 本地留副本」处理）。
     */
    suspend fun syncPush(
        token: String,
        kind: String,
        items: List<SyncPushItem>,
    ): Result<Map<String, Int>> = withContext(Dispatchers.IO) {
        try {
            if (items.isEmpty()) return@withContext Result.success(emptyMap())
            val arr = JsonArray(
                items.map { item ->
                    buildJsonObject {
                        put("key", item.key)
                        put("rev", item.rev)
                        // 对象形态（服务端也兼容字符串，但统一对象更少惊喜）
                        put("content", json.parseToJsonElement(item.contentJson))
                    }
                },
            )
            val body = buildJsonObject {
                put("kind", kind)
                put("items", arr)
            }.toString()
            val (status, text, sig, sig2) = postAuthedSync("/api/kai/sync/push", body, token)
            if (status == 401) throw Unauthorized()
            if ((status in 200..299 || status == 409) && !com.mobileagent.security.SyncSignature.isOfficial(text, sig, sig2)) throw NonOfficialCloudException()
            if (status == 409) {
                val root = json.parseToJsonElement(text) as? JsonObject
                    ?: throw ApiMessageException("冲突响应格式异常")
                val conflicts = LinkedHashMap<String, Pair<Int, String>>()
                (root["conflicts"] as? JsonArray)?.forEach { el ->
                    val o = el as? JsonObject ?: return@forEach
                    val k = (o["key"] as? JsonPrimitive)?.content.orEmpty()
                    val rev = ((o["rev"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 1.0).toInt()
                    // 与 syncPull 同源：服务端 json 字段回传可能是字节数组/字符串/对象三种形态，
                    // 直接 toString() 会把字节数组变成 "[123,34,…]" 文本，冲突合并时哈希/落盘全错。
                    if (k.isNotEmpty()) conflicts[k] = rev to decodeSyncContent(o["content"])
                }
                val applied = SyncProtocol.appliedRevisions(root)
                // R5 修复：>20 条冲突时服务端会截断（conflicts_truncated/conflict_count），
                // 必须把“还有多少条没回来”带上去，否则这些 key 会被静默漏掉。
                val totalConflicts = ((root["conflict_count"] as? JsonPrimitive)?.content?.toIntOrNull())
                    ?: conflicts.size
                val truncated = ((root["conflicts_truncated"] as? JsonPrimitive)?.content) == "true"
                throw SyncConflictException(kind, conflicts, applied, totalConflicts, truncated)
            }
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, text))
            val root = json.parseToJsonElement(text) as? JsonObject
                ?: throw ApiMessageException("服务器返回格式异常")
            val out = LinkedHashMap<String, Int>()
            (root["results"] as? JsonArray)?.forEach { el ->
                val o = el as? JsonObject ?: return@forEach
                val k = (o["key"] as? JsonPrimitive)?.content.orEmpty()
                if (k.isNotEmpty()) {
                    out[k] = ((o["rev"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 1.0).toInt()
                }
            }
            Result.success(out)
        } catch (t: Throwable) {
            // Preserve typed conflicts for CloudSyncRepository. Wrapping a
            // SyncConflictException as a generic IOException makes the 409
            // recovery path unreachable.
            Result.failure(
                if (t is Unauthorized || t is SyncConflictException) t
                else IOException(friendly(t), t),
            )
        }
    }

    /** 软删（写墓碑，其他设备拉到后清理本地）。 */
    suspend fun syncDelete(token: String, kind: String, keys: List<String>): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                if (keys.isEmpty()) return@withContext Result.success(Unit)
                val body = buildJsonObject {
                    put("kind", kind)
                    put("keys", JsonArray(keys.map { JsonPrimitive(it) }))
                }.toString()
                val (status, text, sig, sig2) = postAuthedSync("/api/kai/sync/delete", body, token)
                if (status == 401) throw Unauthorized()
                if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, text))
                if (!com.mobileagent.security.SyncSignature.isOfficial(text, sig, sig2)) throw NonOfficialCloudException()
                Result.success(Unit)
            } catch (t: Throwable) {
                Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
            }
        }

    /** 对话元数据（标题/消息数/本机映射）。 */
    suspend fun syncConversationMeta(
        token: String,
        conversationId: Long,
        count: Int,
        contentJson: String,
        expectedRev: Int? = null,
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val body = buildJsonObject {
                put("conversation_id", conversationId)
                put("count", count)
                // ⚠️ 必须发 JSON 对象：服务端校验 typeof content === "object"，
                // 字符串会被 400 拒绝（真机踩过：对话全部静默失败，云端只有 MCP）
                put("content", json.parseToJsonElement(contentJson))
                expectedRev?.let { put("rev", it) }
            }.toString()
            val (status, text, sig, sig2) = postAuthedSync("/api/kai/sync/conversations", body, token)
            if (status == 401) throw Unauthorized()
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, text))
            if (!com.mobileagent.security.SyncSignature.isOfficial(text, sig, sig2)) throw NonOfficialCloudException()
            val root = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            Result.success(((root?.get("rev") as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 1.0).toInt())
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /** 对话消息块（seq 从 1 递增；云端更全时服务端返回 cloud_wins，不回退）。 */
    suspend fun syncConversationBlocks(
        token: String,
        conversationId: Long,
        seq: Int,
        messageCount: Int,
        contentJson: String,
        snapshotId: String? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val body = buildJsonObject {
                put("conversation_id", conversationId)
                put("seq", seq)
                put("message_count", messageCount)
                // 同上：必须是对象（服务端 typeof 校验）
                put("content", json.parseToJsonElement(contentJson))
                snapshotId?.let { put("snapshot_id", it) }
            }.toString()
            val (status, text, sig, sig2) = postAuthedSync("/api/kai/sync/blocks", body, token)
            if (status == 401) throw Unauthorized()
            if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, text))
            if (!com.mobileagent.security.SyncSignature.isOfficial(text, sig, sig2)) throw NonOfficialCloudException()
            val root = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            Result.success((root?.get("result") as? JsonPrimitive)?.content ?: "stored")
        } catch (t: Throwable) {
            Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
        }
    }

    /**
     * 原生崩溃上报（P0 原生崩溃专项，2026-10-30）：写 `crash_reports` 集合。
     *
     * 服务端 `pb_migrations/1793200000_crash_reports.js` 的规则：
     * - createRule 要求已登录；list/view/update/delete 全 null（上报数据不可被普通用户
     *   横向读取/篡改/删除，只有服务端能看）；
     * - 字段有长度上限，客户端已在 [com.mobileagent.util.NativeCrashCollector.uploadPayload]
     *   里裁剪过，这里不再二次加工。
     *
     * 注意：这个接口**不带线路回退**（authBases 只给登录类请求用）。崩溃上报失败没有
     * 用户可感知的代价，下一轮启动会重试；不必为了它多打一次跨线路请求。
     */
    suspend fun createCrashReport(token: String, payloadJson: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val (status, body) = postAuthed(
                    "/api/collections/crash_reports/records",
                    payloadJson,
                    token,
                )
                if (status == 401) throw Unauthorized()
                if (status !in 200..299) throw ApiMessageException(parseErrorMessage(status, body))
                Result.success(Unit)
            } catch (t: Throwable) {
                Result.failure(if (t is Unauthorized) t else IOException(friendly(t), t))
            }
        }

    // ---------- 内部 ----------

    /** 带中文提示的业务异常（与纯网络层 IOException 区分，见 [friendly]）。 */
    private class ApiMessageException(message: String) : IOException(message)

    private fun post(
        path: String,
        jsonBody: String,
        client: OkHttpClient = accountHttp,
        base: String = activeBase,
    ): Pair<Int, String> {
        val request = Request.Builder()
            .url(base + path)
            .header("Accept", "application/json")
            .post(jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            return response.code to response.body?.string().orEmpty()
        }
    }

    private fun postAuthed(
        path: String,
        jsonBody: String,
        token: String,
        client: OkHttpClient = accountHttp,
    ): Pair<Int, String> {
        val request = Request.Builder()
            .url(activeBase + path)
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $token")
            .post(jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            return response.code to response.body?.string().orEmpty()
        }
    }

    /** 同步接口响应：状态码 + 原始响应体 + V1/V2 两个签名头（可能为空）。 */
    data class SyncHttpResponse(
        val status: Int,
        val body: String,
        val sig: String?,
        val sig2: String?,
    )

    /** P0-1：带响应头的鉴权 POST（同步接口验签用）。 */
    private fun postAuthedSync(
        path: String,
        jsonBody: String,
        token: String,
    ): SyncHttpResponse {
        val request = Request.Builder()
            .url(activeBase + path)
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $token")
            // 2026-11-19：声明支持 V2 摘要签名，服务端据此跳过昂贵的 V1 体签名。
            .header(
                com.mobileagent.security.SyncSignature.REQUEST_HEADER,
                com.mobileagent.security.SyncSignature.VERSION_V2,
            )
            .post(jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        syncHttp.newCall(request).execute().use { response ->
            val sig = response.header(com.mobileagent.security.SyncSignature.HEADER)
            val sig2 = response.header(com.mobileagent.security.SyncSignature.HEADER_V2)
            return SyncHttpResponse(response.code, response.body?.string().orEmpty(), sig, sig2)
        }
    }

    /** P0-1：带线路回退 + 响应头的鉴权 GET（pull 分页验签用）。 */
    private fun getAuthedSync(path: String, token: String): SyncHttpResponse {
        val order = (listOf(activeBase) + authBases.filter { it != activeBase }).distinct()
        var last: IOException? = null
        for (base in order.take(2)) {
            try {
                val request = Request.Builder()
                    .url(base + path)
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer $token")
                    .header(
                        com.mobileagent.security.SyncSignature.REQUEST_HEADER,
                        com.mobileagent.security.SyncSignature.VERSION_V2,
                    )
                    .get()
                    .build()
                syncHttp.newCall(request).execute().use { response ->
                    activeBase = base
                    val sig = response.header(com.mobileagent.security.SyncSignature.HEADER)
                    val sig2 = response.header(com.mobileagent.security.SyncSignature.HEADER_V2)
                    return SyncHttpResponse(response.code, response.body?.string().orEmpty(), sig, sig2)
                }
            } catch (t: IOException) {
                logNetFailure(path, base, t)
                last = t
            }
        }
        throw last ?: IOException("network error")
    }

    /** 带线路回退的鉴权 GET（心跳/同步拉取），幂等安全。 */
    private fun getAuthed(path: String, token: String): Pair<Int, String> {
        val order = (listOf(activeBase) + authBases.filter { it != activeBase }).distinct()
        var last: IOException? = null
        for (base in order.take(2)) {
            try {
                val request = Request.Builder()
                    .url(base + path)
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer $token")
                    .get()
                    .build()
                accountHttp.newCall(request).execute().use { response ->
                    activeBase = base
                    return response.code to response.body?.string().orEmpty()
                }
            } catch (t: IOException) {
                logNetFailure(path, base, t)
                last = t
            }
        }
        throw last ?: IOException("network error")
    }

    /** 带线路回退的鉴权 POST（仅登录态低风险操作：刷新 token/协议补记/改密码）。 */
    private fun postWithLineFallbackAuthed(
        path: String,
        jsonBody: String,
        token: String,
        client: OkHttpClient = authHttp,
    ): Pair<Int, String> {
        val order = (listOf(activeBase) + authBases.filter { it != activeBase }).distinct()
        var last: IOException? = null
        for (base in order.take(2)) {
            try {
                val request = Request.Builder()
                    .url(base + path)
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer $token")
                    .post(jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                client.newCall(request).execute().use { response ->
                    activeBase = base
                    return response.code to response.body?.string().orEmpty()
                }
            } catch (t: IOException) {
                if (t is ApiMessageException) throw t
                last = t
            }
        }
        throw last ?: IOException("network error")
    }

    /** 诊断日志：账号/同步请求线路失败时记录 异常类型+线路（不含 token），2026-11-19 MuMu 云同步排查加。 */
    private fun logNetFailure(path: String, base: String, t: Throwable) {
        android.util.Log.w(
            "KAI_NET",
            "$path via $base failed: ${t.javaClass.simpleName}: ${t.message?.take(200)}",
        )
    }

    /** 诊断日志：run 接口失败时记录状态码/服务端返回片段（不含 token/Key），便于真机排查。 */
    private fun logRunFailure(api: String, status: Int, body: String) {
        android.util.Log.w(
            "KAI_RUN",
            "$api HTTP $status body=" + body.replace(Regex("\\s+"), " ").take(400),
        )
    }

    private fun logRunFailure(api: String, t: Throwable) {
        android.util.Log.w("KAI_RUN", "$api failed: ${t.javaClass.simpleName}: ${t.message}")
    }

    private fun friendly(t: Throwable): String = when (t) {        is ApiMessageException -> t.message ?: "请求失败"
        // 会员专属接口/内容被服务端拒绝：文案要让用户知道"这是没开通会员"，不是网络坏了
        is Forbidden -> t.message ?: "当前功能需要会员"
        // 2026-11-19：验签失败之前掉进下面的 IOException 分支被报成"网络连接失败"，
        // 误导排查方向（MuMu 排查实例：其实是 debug 包测试公钥验不过生产签名）。
        // 必须显示自己的文案，让"云端身份验证失败"和"网络不通"可区分。
        is NonOfficialCloudException -> t.message ?: "无法验证云端身份，已暂停同步"
        // 面向用户的文案不暴露服务域名/线路：只说网络问题，细节留给日志/排查。
        is InterruptedIOException ->
            "连接超时：请检查网络后重试"
        is IOException ->
            "网络连接失败：请检查网络后重试"
        else -> t.message ?: "未知错误"
    }

    /**
     * 从错误响应里提取"说人话"的信息：message + data 下的字段级 code + 顶层 code。
     * （服务端约定：字段校验错误在 data.<field>.code；业务级错误在顶层 code，
     *   如 banned / agreement_required / registration_disabled / turnstile_failed。）
     */
    private fun parseErrorMessage(status: Int, body: String): String {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val message = (root?.get("message") as? JsonPrimitive)?.content
            ?: (root?.get("error") as? JsonPrimitive)?.content.orEmpty()
        val topCode = (root?.get("code") as? JsonPrimitive)?.content
        val data = root?.get("data") as? JsonObject
        val firstField = data?.entries?.firstOrNull { it.value is JsonObject }
        val field = firstField?.key
        val fieldCode = ((firstField?.value as? JsonObject)?.get("code") as? JsonPrimitive)?.content
        return AuthErrors.map(status, message, field, fieldCode ?: topCode)
    }

    companion object {
    /**
     * 规范化 sync pull 返回的 content 字段（2026-11-19 修复"云端有话题但恢复 0 条"）。
     *
     * 服务端 sync_blobs.content 是 json 字段，实际返回过三种形态：
     *  1) 字符串值（push 传入 JSON 文本）→ JsonPrimitive，取 content 即 JSON 文本；
     *  2) 字节数组（PB Go 侧 []byte 绑定）→ 数字 JsonArray，需按 UTF-8 字节还原；
     *  3) 对象（已解析形态）→ 直接取 JSON 文本。
     * 旧代码统一 toString()：形态 1 得到带引号字面量、形态 2 得到 "[123,34,…]" 数字文本，
     * 下游 convCount/convTitle 全部解析失败 → 云端话题被当空会话跳过（真机 10 条话题恢复 0）。
     */
    fun decodeSyncContent(el: kotlinx.serialization.json.JsonElement?): String = when (el) {
        null, kotlinx.serialization.json.JsonNull -> ""
        is JsonPrimitive -> el.content
        is JsonObject -> el.toString()
        is JsonArray -> {
            // 兼容无符号(0..255)与带符号(-128..-1)两种字节表示
            val bytes = el.mapNotNull { p ->
                (p as? JsonPrimitive)?.content?.toIntOrNull()
                    ?.takeIf { b -> b in 0..255 || b in -128..-1 }?.let { it and 0xFF }
            }
            if (bytes.size == el.size && bytes.isNotEmpty()) {
                val text = String(bytes.map { it.toByte() }.toByteArray(), Charsets.UTF_8)
                // 还原出来应是 JSON 文本；若不是（极老的裸文本），退回原样
                text.trimStart().let { if (it.startsWith("{") || it.startsWith("[")) text else el.toString() }
            } else {
                el.toString()
            }
        }
        else -> ""
    }

        /**
         * 后端地址（构建期注入，见 [KaiServerConfig]）。
         *
         * 开源版默认空 → 实际值是本机 discard 端口，不连接任何私有服务。
         * 自建后端：`./gradlew assembleDebug -PkaiServerBase=https://your.host`。
         */
        val BASE_URL: String get() = KaiServerConfig.effectiveBaseUrl

        /** Turnstile 站点密钥：自建后端启用注册人机校验时注入，开源版默认空。 */
        const val TURNSTILE_SITE_KEY = ""

        private val AUTH_JSON = Json { ignoreUnknownKeys = true }

        /**
         * 登录/续期响应体兜底检查：返回非 null = 应该展示给用户的错误文案。
         *
         * 2026-10-29 真机内测 bug：生产后端（旧版 main.pb.js）在密码错误时把异常吞成
         * **HTTP 200 + 空 body**；旧代码直接 `parseToJsonElement("")`，用户看到的是
         * "Cannot read Json element because of unexpected end of the input"。
         * 现在统一换成人话，并且**空 200 不再被当成成功**。
         */
        internal fun authBodyProblem(body: String, action: String = "登录"): String? {
            val t = body.trim()
            if (t.isEmpty()) {
                return action + "没有成功：账号或密码不正确，或服务暂时不可用。请确认后重试。"
            }
            val obj = runCatching { AUTH_JSON.parseToJsonElement(t) as? JsonObject }.getOrNull()
                ?: return action + "失败：服务器返回格式异常（不是 JSON）。请稍后重试；持续出现请更新 App。"
            val token = (obj["token"] as? JsonPrimitive)?.content
            if (token.isNullOrBlank()) {
                return action + "没有成功：服务器没有返回凭据。请确认账号密码后重试。"
            }
            return null
        }
    }
}

/**
 * 从服务端错误响应体里取 `code`（例如 device_not_bound / banned）。
 * 解析失败一律返回 null（调用方按普通错误处理，不误判成设备绑定问题）。
 */
internal fun parseServerErrorCode(json: Json, text: String): String? = runCatching {
    val root = json.parseToJsonElement(text) as? JsonObject ?: return@runCatching null
    val prim = root["code"] as? JsonPrimitive ?: return@runCatching null
    // 只接受字符串 code（数字/布尔不是契约里的错误码，不能误判）
    if (!prim.isString) return@runCatching null
    prim.content.takeIf { it.isNotBlank() }
}.getOrNull()


/** 403 响应体是否表示"账号已被封禁"（兼容紧凑/带空格两种 JSON 写法）。 */
internal fun bodyIndicatesBanned(body: String): Boolean =
    body.contains("\"code\":\"banned\"") || body.contains("\"code\": \"banned\"")


