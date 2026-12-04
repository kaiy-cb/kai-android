package com.mobileagent.tools.cloud

import android.content.Context
import com.mobileagent.data.remote.KaiAccountClient
import com.mobileagent.data.repo.KaiAccountRepository
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 云端环境查询（2026-11-09）：让模型知道"云端现在有什么能力、我能不能用、限制是什么"。
 *
 * 为什么需要它：模型看不到服务器；如果只给一个 cloud_build，它不知道云端还有哪些环境、
 * 自己是不是会员、项目大小限制多少。查一次（只读、不产生费用）比让模型瞎猜更省 token。
 *
 * 能力清单来自服务端 `/api/kai/cloud/config`（以后加逆向环境只改服务端，不用发版）。
 */
@Singleton
class CloudEnvTool @Inject constructor(
    @ApplicationContext private val context: Context,
    private val account: KaiAccountRepository,
    http: OkHttpClient,
) : AgentTool {

    override val name: String = "cloud_env"

    override val description: String =
        "查询云端环境：能力清单（逆向分析 / 构建，含每项单文件上限、最长耗时、options 用法）、" +
            "套餐与额度、该用什么方式调用。用户问\"云端能做什么/能不能用云端环境\"、" +
            "或不确定该选哪个云端能力时先调它（只读、不产生费用）。"

    override val parameters: JsonObject = schemaObject(
        properties = emptyMap(),
        required = emptyList(),
    )

    override val risk: ToolRisk = ToolRisk.LOW
    override val timeoutMs: Long = 60_000L
    override val concurrencySafe: Boolean = true

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    private val client = http.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    override suspend fun execute(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val token = account.authTokenOrNull()
            ?: return@withContext ToolResult.error("请先登录 KAI 账号后再查询云端环境")
        val request = Request.Builder()
            .url(KaiAccountClient.BASE_URL + "/api/kai/cloud/config")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .get()
            .build()
        try {
            client.newCall(request).execute().use { resp ->
                val text = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                if (!resp.isSuccessful || obj == null) {
                    val msg = obj?.get("error")?.jsonPrimitive?.contentOrNull
                    return@withContext ToolResult.error(
                        when (resp.code) {
                            401 -> "登录已失效，请重新登录后再查询"
                            403 -> msg ?: "当前账号没有云端能力"
                            else -> msg ?: "云端环境查询失败（HTTP ${resp.code}）"
                        },
                    )
                }
                return@withContext ToolResult.ok(render(obj))
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            ToolResult.error("云端环境查询失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun render(obj: JsonObject): String = renderCloudEnv(obj)
}

/** 云端能力卡片（服务端下发；旧服务端缺新字段时用长说明兜底，保证向后兼容）。 */
internal data class CloudCapabilityUi(
    val id: String,
    val name: String,
    val short: String,
    val brief: String,
    val group: String,
    val inputKind: String,
    val maxInputMb: Long?,
    val maxMinutes: Long?,
    val optionsHint: String?,
    val memberOnly: Boolean,
)

internal fun parseCloudCapabilities(obj: JsonObject): List<CloudCapabilityUi> =
    obj["capabilities"]?.jsonArray?.mapNotNull { el ->
        val cap = el as? JsonObject ?: return@mapNotNull null
        val id = cap["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val limits = cap["limits"]?.jsonObject
        val timeoutSec = limits?.get("timeout_sec")?.jsonPrimitive?.longOrNull
            ?: limits?.get("build_timeout_sec")?.jsonPrimitive?.longOrNull
        val detail = cap["detail"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val brief = cap["brief"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: detail.take(80).let { if (detail.length > 80) "$it…" else it }
        CloudCapabilityUi(
            id = id,
            name = cap["name"]?.jsonPrimitive?.contentOrNull ?: id,
            short = cap["short"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: cap["name"]?.jsonPrimitive?.contentOrNull ?: id,
            brief = brief,
            group = cap["group"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "能力",
            inputKind = cap["input_kind"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            maxInputMb = limits?.get("max_input_mb")?.jsonPrimitive?.longOrNull?.takeIf { it > 0 },
            maxMinutes = timeoutSec?.takeIf { it > 0 }?.let { (it + 59) / 60 },
            optionsHint = cap["options_hint"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            memberOnly = cap["member_only"]?.jsonPrimitive?.booleanOrNull == true,
        )
    }.orEmpty()

/**
 * cloud_env 的展示文案（2026-11-20 用户要求：一行一个能力 + 关键限制 + 使用说明）。
 *
 * 为什么要短：这段输出会进模型上下文，旧版逐条塞 2000+ 字长描述，每次调用都费 token，
 * 手机上读起来也像小作文。现在每条一行（id + 短名 + 上限 + 一句话用途），
 * 用法/选型/options 单独成段，让模型照着就能选对能力。
 */
internal fun renderCloudEnv(obj: JsonObject): String {
    val allowed = obj["allowed"]?.jsonPrimitive?.booleanOrNull == true
    val plan = obj["plan"]?.jsonPrimitive?.contentOrNull ?: "free"
    val test = obj["test"]?.jsonPrimitive?.booleanOrNull == true
    val maxZip = obj["max_zip_mb"]?.jsonPrimitive?.intOrNull ?: 800
    val caps = parseCloudCapabilities(obj)
    val sb = StringBuilder()
    sb.append("云端环境：").append(if (allowed) "可用" else "不可用")
    sb.append("（套餐 ").append(plan)
    if (test) sb.append("，测试白名单")
    if (allowed && caps.any { it.memberOnly }) sb.append("，会员能力")
    sb.append("）")
    if (!allowed) {
        sb.append("\n开通会员后才能用云端能力；本地工具仍可用。")
        return sb.toString()
    }
    sb.append("｜单包 ≤").append(maxZip).append("MB；超过单文件上限会在上传前拦下并给替代方案\n")
    sb.append("用法：cloud_run(capability, path) 一步到位（上传/排队/进度/下载/清理全自动）；")
    sb.append("要构建或逆向工具链时优先用它，别先在手机装工具链。\n")

    if (caps.isEmpty()) {
        sb.append("\n能力清单：服务端未返回（请重试；云端环境暂时不可用）\n")
        return sb.toString()
    }
    // 按服务端下发的分组顺序输出（逆向分析在前，构建在后）
    caps.groupBy { it.group }.forEach { (group, list) ->
        sb.append('\n').append('【').append(group).append('】').append(groupInputHint(group)).append('\n')
        list.forEach { cap ->
            sb.append("- ").append(cap.id)
            if (cap.short.isNotBlank()) sb.append(' ').append(cap.short)
            val limit = buildList {
                cap.maxInputMb?.let { add("≤${it}MB") }
                cap.maxMinutes?.let { add("≤${it}min") }
            }.joinToString(" ")
            if (limit.isNotBlank()) sb.append(' ').append(limit)
            if (cap.brief.isNotBlank()) sb.append("｜").append(cap.brief)
            sb.append('\n')
        }
    }

    val withOptions = caps.filter { !it.optionsHint.isNullOrBlank() }
    if (withOptions.isNotEmpty()) {
        // 一行说完，别为了 options 再占 9 行（每个能力的 hints 服务端下发，客户端只做拼接）
        sb.append("\noptions（仅部分能力）：")
        sb.append(withOptions.joinToString("；") { "${it.id}→${it.optionsHint}" })
        sb.append('\n')
    }
    sb.append("\n大样本：接近上限时耗时会明显变长，先跟用户说预计几分钟；任务可随时取消。\n")
    sb.append("产物：zip（report/ 下是文本报告）或 APK（可 install=true 拉起安装）；结束云端删除源码与成品。")
    return sb.toString()
}

private fun groupInputHint(group: String): String = when {
    group.contains("构建") -> "（输入：工程目录）"
    group.contains("逆向") || group.contains("分析") -> "（输入：样本文件或含样本的目录）"
    else -> ""
}


