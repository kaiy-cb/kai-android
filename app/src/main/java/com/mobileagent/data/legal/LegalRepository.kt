package com.mobileagent.data.legal

import android.content.Context
import com.mobileagent.data.remote.KaiAccountClient
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** 两份协议的类型（key 与服务端 legal_docs.key 一致）。 */
enum class LegalKind(val key: String, val title: String, val assetName: String) {
    USER_AGREEMENT("user_agreement", "用户协议", "legal/user_agreement.md"),
    PRIVACY("privacy_policy", "隐私政策", "legal/privacy_policy.md"),
}

enum class LegalSource { CLOUD, CACHE, BUILTIN }

/** 一份协议文档。content 为 markdown；version 用于登录/注册时上报。 */
data class LegalDoc(
    val kind: LegalKind,
    val title: String,
    val version: String,
    val content: String,
    val updated: String = "",
    val source: LegalSource = LegalSource.CLOUD,
)

/** 云端 JSON 解析（纯逻辑，可单测）。 */
object LegalDocCodec {
    fun decode(kind: LegalKind, body: String): LegalDoc? {
        val root = runCatching {
            Json.parseToJsonElement(body) as? JsonObject
        }.getOrNull() ?: return null
        fun str(name: String): String =
            (root[name] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val key = str("key")
        val content = str("content")
        if (key.isNotBlank() && key != kind.key) return null
        if (content.isBlank()) return null
        val version = str("version").ifBlank { LegalVersionFallback.LEGACY }
        return LegalDoc(
            kind = kind,
            title = str("title").ifBlank { kind.title },
            version = version,
            content = content,
            updated = str("updated"),
            source = LegalSource.CLOUD,
        )
    }
}

/**
 * 旧服务端兼容：线上老版本把协议版本写死为 v1-2026-10-17，云端版本变了会被 403 拒绝。
 * 命中"协议版本不符"类错误时，客户端用旧常量自动重试一次——否则用户会被锁在登录页外。
 */
object LegalVersionFallback {
    const val LEGACY = "v1-2026-10-17"

    fun shouldRetryLegacy(error: Throwable?): Boolean {
        val text = (error?.message ?: "").lowercase()
        if (text.isBlank()) return false
        return text.contains("agreement_required") ||
            text.contains("agreement required") ||
            text.contains("agreement_version") ||
            text.contains("agreement version") ||
            text.contains("协议")
    }
}

/** 优先级：云端 > 本地缓存 > 安装包内置极简兜底。纯函数便于单测。 */
object LegalDocSelector {
    fun pick(cloud: LegalDoc?, cached: LegalDoc?, builtin: LegalDoc): LegalDoc =
        cloud ?: cached ?: builtin
}

/**
 * 协议仓库：云端为权威，本地缓存兜底，安装包内只保留**极简短版**兜底文本。
 *
 * 为什么还要内置兜底：登录页必须先展示协议才能勾选同意；服务端新接口未部署/断网时，
 * 不能把用户锁死在登录页。内置的是重写后的短版（不含服务器位置/内部实现等细节），
 * 与用户"不要过度介绍"的诉求一致；云端版本到达后覆盖缓存并优先展示。
 */
@Singleton
class LegalRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    baseHttp: OkHttpClient,
) {
    // 复用全局 OkHttpClient（带安装包签名头拦截器），只压短超时：
    // 协议接口也走自建后端；开启签名校验后没这个头会被 403。
    private val http = baseHttp.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private val cacheDir: File by lazy { File(context.filesDir, "legal").apply { mkdirs() } }
    private val memory = mutableMapOf<LegalKind, LegalDoc>()

    fun builtin(kind: LegalKind): LegalDoc = LegalDoc(
        kind = kind,
        title = kind.title,
        version = LegalVersionFallback.LEGACY,
        content = runCatching {
            context.assets.open(kind.assetName).bufferedReader().use { it.readText() }
        }.getOrDefault("# " + kind.title + "\n\n内容加载失败，请更新 App 后重试。"),
        updated = "",
        source = LegalSource.BUILTIN,
    )

    suspend fun load(kind: LegalKind, forceRefresh: Boolean = false): LegalDoc =
        withContext(Dispatchers.IO) {
            memory[kind]?.takeIf { !forceRefresh }?.let { return@withContext it }
            val cloud = fetch(kind)
            if (cloud != null) {
                writeCache(cloud)
                memory[kind] = cloud
                return@withContext cloud
            }
            val cached = readCache(kind)
            val doc = LegalDocSelector.pick(cloud = null, cached = cached, builtin = builtin(kind))
            memory[kind] = doc
            doc
        }

    /** 登录页/主界面启动时各预拉一次（失败静默，load 时再用缓存/兜底）。 */
    suspend fun prefetch() {
        LegalKind.entries.forEach { kind -> runCatching { load(kind, forceRefresh = true) } }
    }

    private fun fetch(kind: LegalKind): LegalDoc? = runCatching {
        // 开源版没有后端：直接用内置协议文本，不发请求。
        if (!com.mobileagent.data.remote.KaiServerConfig.isConfigured) return@runCatching null
        val request = Request.Builder()
            .url(KaiAccountClient.BASE_URL.trimEnd('/') + "/api/kai/legal/" + kind.key)
            .get()
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@runCatching null
            val body = response.body?.string().orEmpty()
            LegalDocCodec.decode(kind, body)
        }
    }.getOrNull()

    private fun cacheFile(kind: LegalKind) = File(cacheDir, kind.key + ".json")

    private fun writeCache(doc: LegalDoc) {
        runCatching {
            val json = JsonObject(
                mapOf(
                    "key" to JsonPrimitive(doc.kind.key),
                    "title" to JsonPrimitive(doc.title),
                    "version" to JsonPrimitive(doc.version),
                    "updated" to JsonPrimitive(doc.updated),
                    "content" to JsonPrimitive(doc.content),
                ),
            )
            cacheFile(doc.kind).writeText(json.toString(), Charsets.UTF_8)
        }
    }

    private fun readCache(kind: LegalKind): LegalDoc? = runCatching {
        val file = cacheFile(kind)
        if (!file.isFile) return@runCatching null
        LegalDocCodec.decode(kind, file.readText(Charsets.UTF_8))
            ?.copy(source = LegalSource.CACHE)
    }.getOrNull()
}
