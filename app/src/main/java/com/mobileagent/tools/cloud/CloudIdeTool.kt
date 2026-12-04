package com.mobileagent.tools.cloud

import android.content.Context
import com.mobileagent.data.remote.KaiAccountClient
import com.mobileagent.data.repo.KaiAccountRepository
import com.mobileagent.data.repo.KaiHome
import com.mobileagent.tools.QuestionGate
import com.mobileagent.tools.RunContextHolder
import com.mobileagent.tools.StreamedAgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * 云端逆向工作台（会话式）：一次分析、反复查询。
 *
 * 为什么需要它：`cloud_run` 是"上传 → 跑完 → 出报告"的一次性任务。
 * 真正逆向时的节奏是**一问一答**：
 *   「这个 so 里有哪些函数」→「反编译 0x12E079C」→「谁调用它」→「哪些函数引用了这个字符串」
 * 每次都重新上传、重新分析（几十秒到几分钟）根本没法对话。
 *
 * 所以这里把 Ghidra 的分析结果（工程）留在云端工作台里，之后每次查询只读那份结果，
 * 单次 5~15 秒。工具安装包只有一份，工作台里只有用户自己的文件和工程；
 * 用户说结束（close）或闲置超时就整目录删除。
 *
 * 与 `cloud_run` 的分工：
 * - 要"看懂一个二进制、边看边问" → 用本工具；
 * - 要"跑一次编译/拆包/批量分析出报告" → 用 cloud_run。
 */
@Singleton
class CloudIdeTool @Inject constructor(
    @ApplicationContext private val context: Context,
    private val account: KaiAccountRepository,
    /** 工作台任务长时间无进展时，用提问卡片让用户选「继续等待 / 取消任务」。 */
    private val questions: QuestionGate,
    http: OkHttpClient,
) : StreamedAgentTool {

    override val name: String = "cloud_ide"

    override val description: String =
        "云端逆向工作台（会话式，IDB 常驻）：把二进制/so 上传一次分析好后，可以反复追问——" +
            "列函数、反编译某个函数、查谁调用它、搜字符串、看导入导出。适合逐层看懂一个二进制。" +
            "流程：action=open 上传并分析（首次 20~90 秒）→ action=query 反复问（每次 5~15 秒，不重新分析）" +
            "→ action=save 把产物存到手机 → action=close 删掉云端工作台。" +
            "分析用 Ghidra（支持 ARM64/ARM/x86/x64，反编译为伪 C）。"

    override val parameters: JsonObject = schemaObject(
        properties = mapOf(
            "action" to prop(
                "string",
                "open=上传并分析；query=在工作台里查（核心）；files=列出工作台文件；" +
                    "save=把云端文件存到手机；close=删除工作台；list=看当前工作台",
            ),
            "path" to prop("string", "open 用：手机上的二进制/so 路径（绝对路径或相对工作区）"),
            "proj" to prop("string", "工作台内的项目名（同一份二进制后续 query 都用这个名字，默认 sample）"),
            "query_action" to prop(
                "string",
                "query 用：info=程序概览 / functions=函数清单 / decompile=反编译(传函数名或0x地址) / " +
                    "xrefs=交叉引用 / callers=只看调用者 / strings=字符串 / search=按关键字搜 / " +
                    "imports=导入 / exports=导出 / disasm=反汇编",
            ),
            "arg" to prop("string", "query 用：函数名、0x 地址、关键字；functions 可传 \"offset:count\" 翻页"),
            "save_to" to prop("string", "save 用：云端文件相对路径（files 里列出的 path）"),
        ),
        required = listOf("action"),
    )

    override val risk: ToolRisk = ToolRisk.MEDIUM
    override val timeoutMs: Long = 20 * 60 * 1000L
    override val concurrencySafe: Boolean = false

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    private val client = http.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .build()

    /** 会话 → 工作台 id。同一话题里连续提问复用同一个工作台，切话题互不影响。 */
    private val wsByConversation = ConcurrentHashMap<Long, String>()

    override suspend fun execute(args: JsonObject): ToolResult = executeWithStream(args) {}

    override suspend fun executeWithStream(
        args: JsonObject,
        onOutput: suspend (String) -> Unit,
    ): ToolResult = withContext(Dispatchers.IO) {
        val action = args.str("action")?.trim()?.lowercase().orEmpty()
        if (action.isBlank()) return@withContext ToolResult.error("缺少 action（open/query/files/save/close/list）")
        val token = account.authTokenOrNull()
            ?: return@withContext ToolResult.error("请先登录 KAI 账号后再使用云端工作台")
        val convKey = RunContextHolder.conversationId ?: 0L
        val proj = args.str("proj")?.trim()?.takeIf { it.isNotBlank() } ?: "sample"

        try {
            when (action) {
                "open" -> openWorkspace(token, convKey, args.str("path").orEmpty(), proj, onOutput)
                "query" -> queryWorkspace(
                    token, convKey, proj,
                    args.str("query_action")?.trim()?.lowercase().orEmpty(),
                    args.str("arg").orEmpty(),
                    onOutput,
                )
                "files" -> listFiles(token, convKey)
                "save" -> saveFile(token, convKey, args.str("save_to").orEmpty())
                "close" -> closeWorkspace(token, convKey)
                "list" -> listWorkspaces(token)
                else -> ToolResult.error("未知 action：$action")
            }
        } catch (e: CloudIdeCanceledException) {
            ToolResult.ok("已取消云端工作台任务（用户选择取消等待），云端已终止且不会继续消耗资源。")
        } catch (e: CancellationException) {
            // 任务被停止：交给上层统一收尾，不能吞成工具错误。
            throw e
        } catch (e: Exception) {
            ToolResult.error("云端工作台调用失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    // ---------------------------------------------------------------- 动作

    private suspend fun openWorkspace(
        token: String,
        convKey: Long,
        rawPath: String,
        proj: String,
        onOutput: suspend (String) -> Unit,
    ): ToolResult {
        val file = resolveFile(rawPath)
            ?: return ToolResult.error("找不到文件：$rawPath")
        if (!file.isFile) return ToolResult.error("不是文件：${file.absolutePath}（目录请先打包）")
        val size = file.length()
        if (size <= 0L) return ToolResult.error("文件为空：${file.absolutePath}")

        var ws = wsByConversation[convKey]
        if (ws == null) {
            onOutput("创建云端工作台…\n")
            val (created, createError) = createWorkspace(token)
            if (created == null) {
                return ToolResult.error(createError ?: "云端工作台创建失败")
            }
            ws = created
            wsByConversation[convKey] = created
        }

        onOutput("上传 ${file.name}（${fmtSize(size)}）…\n")
        uploadFile(token, ws, file, "inbox/${file.name}", onOutput)?.let {
            return ToolResult.error("上传失败：$it")
        }

        onOutput("云端首次分析中（Ghidra，约 20~90 秒）…\n")
        val start = startOp(
            token, ws, "open",
            buildJsonObject {
                put("rel", "inbox/${file.name}")
                put("proj", proj)
            },
        )
        if (start == null) {
            // 服务端还没升级到异步接口：回退旧的阻塞调用（受网关 60s 限制仍可能误报失败）。
            return openBlocking(token, ws, proj, "inbox/${file.name}")
        }
        val text = waitOp(token, ws, onOutput)
        return ToolResult.ok(
            "已分析完成，工作台 proj=$proj（后续用 query 反复提问，不用再上传）\n\n" + text.take(3000),
        )
    }

    /** 旧服务端的阻塞 open：保留兼容，新版服务端走 start + status 轮询。 */
    private suspend fun openBlocking(token: String, ws: String, proj: String, rel: String): ToolResult {
        val op = call(
            token, "/api/kai/cloud/ws/op", buildJsonObject {
                put("id", ws)
                put("op", "open")
                put("rel", rel)
                put("proj", proj)
            },
            timeoutSec = 300,
        )
        if (op.code != 200) return ToolResult.error(explain(op, "分析请求失败"))
        val obj = op.obj ?: return ToolResult.error("云端返回为空")
        if (obj["ok"]?.jsonPrimitive?.toString() == "false") {
            val detail = obj["output"]?.jsonPrimitive?.contentOrNull.orEmpty()
            return ToolResult.error("分析失败：${detail.take(600)}")
        }
        val text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return ToolResult.ok(
            "已分析完成，工作台 proj=$proj（后续用 query 反复提问，不用再上传）\n\n" + text.take(3000),
        )
    }

    private suspend fun queryWorkspace(
        token: String,
        convKey: Long,
        proj: String,
        queryAction: String,
        arg: String,
        onOutput: suspend (String) -> Unit,
    ): ToolResult {
        val ws = wsByConversation[convKey]
            ?: return ToolResult.error("还没有打开工作台：先用 action=open 上传并分析一个文件")
        if (queryAction.isBlank()) {
            return ToolResult.error(
                "缺少 query_action：info / functions / decompile / xrefs / callers / strings / search / imports / exports / disasm",
            )
        }
        onOutput("查询 ${queryAction}${if (arg.isNotBlank()) "($arg)" else ""}…\n")
        val start = startOp(
            token, ws, "query",
            buildJsonObject {
                put("proj", proj)
                put("action", queryAction)
                put("arg", arg)
            },
        )
        if (start == null) {
            return queryBlocking(token, convKey, ws, proj, queryAction, arg)
        }
        val text = waitOp(token, ws, onOutput)
        return ToolResult.ok(text.take(20000))
    }

    /** 旧服务端的阻塞 query：保留兼容。 */
    private suspend fun queryBlocking(
        token: String,
        convKey: Long,
        ws: String,
        proj: String,
        queryAction: String,
        arg: String,
    ): ToolResult {
        val op = call(
            token, "/api/kai/cloud/ws/op", buildJsonObject {
                put("id", ws)
                put("op", "query")
                put("proj", proj)
                put("action", queryAction)
                put("arg", arg)
            },
            timeoutSec = 300,
        )
        if (op.code == 404) {
            wsByConversation.remove(convKey)
            return ToolResult.error("工作台已过期（闲置太久被回收），请重新 action=open 上传分析")
        }
        if (op.code != 200) return ToolResult.error(explain(op, "查询失败"))
        val obj = op.obj ?: return ToolResult.error("云端返回为空")
        val okFlag = obj["ok"]?.jsonPrimitive?.toString() == "true"
        val text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val out = obj["output"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (!okFlag && text.isBlank()) {
            return ToolResult.error("查询失败：${out.take(600)}")
        }
        return ToolResult.ok(text.take(20000).ifBlank { out.take(2000) })
    }

    private suspend fun listFiles(token: String, convKey: Long): ToolResult {
        val ws = wsByConversation[convKey]
            ?: return ToolResult.error("还没有打开工作台（先 action=open）")
        val r = call(token, "/api/kai/cloud/ws/files", buildJsonObject { put("id", ws) })
        if (r.code != 200) return ToolResult.error(explain(r, "列文件失败"))
        val arr = r.obj?.get("files")?.jsonArray
            ?: return ToolResult.ok("（工作台里没有文件）")
        if (arr.isEmpty()) return ToolResult.ok("（工作台里没有文件）")
        val sb = StringBuilder("工作台文件：\n")
        arr.forEach { el ->
            val o = el.jsonObject
            val p = o["path"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            val sz = o["size"]?.jsonPrimitive?.intOrNull ?: 0
            sb.append("- ").append(p).append("  ").append(fmtSize(sz.toLong())).append('\n')
        }
        val used = r.obj?.get("used_mb")?.jsonPrimitive?.intOrNull ?: 0
        val quota = r.obj?.get("quota_mb")?.jsonPrimitive?.intOrNull ?: 0
        sb.append("\n已用 ${used}MB / 上限 ${quota}MB")
        return ToolResult.ok(sb.toString())
    }

    private suspend fun saveFile(token: String, convKey: Long, remotePath: String): ToolResult {
        val ws = wsByConversation[convKey]
            ?: return ToolResult.error("还没有打开工作台（先 action=open）")
        if (remotePath.isBlank()) return ToolResult.error("缺少 save_to（用 files 看云端文件路径）")

        val dir = File(KaiHome.sessionPath(context, RunContextHolder.conversationId), "cloud-ide")
        dir.mkdirs()
        val name = remotePath.substringAfterLast('/').ifBlank { "artifact.bin" }
        val dest = File(dir, name)

        var offset = 0L
        var total = -1L
        dest.outputStream().use { out ->
            while (true) {
                val r = call(token, "/api/kai/cloud/ws/download", buildJsonObject {
                    put("id", ws)
                    put("path", remotePath)
                    put("offset", offset)
                    put("len", 393216)
                }, timeoutSec = 120)
                if (r.code != 200) return ToolResult.error(explain(r, "下载失败"))
                val o = r.obj ?: return ToolResult.error("下载返回为空")
                total = o["size"]?.jsonPrimitive?.intOrNull?.toLong() ?: -1L
                val b64 = o["b64"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (b64.isEmpty()) break
                val bytes = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP)
                if (bytes.isEmpty()) break
                out.write(bytes)
                offset += bytes.size
                if (total >= 0 && offset >= total) break
            }
        }
        if (dest.length() == 0L) {
            dest.delete()
            return ToolResult.error("云端文件为空或不存在：$remotePath")
        }
        return ToolResult.ok("已存到手机：${dest.absolutePath}（${fmtSize(dest.length())}）")
    }

    private suspend fun closeWorkspace(token: String, convKey: Long): ToolResult {
        val ws = wsByConversation.remove(convKey)
            ?: return ToolResult.ok("当前话题没有打开的工作台")
        val r = call(token, "/api/kai/cloud/ws/close", buildJsonObject { put("id", ws) })
        return if (r.code == 200) {
            ToolResult.ok("已删除云端工作台（文件与分析结果全部清理）")
        } else {
            ToolResult.error(explain(r, "删除失败"))
        }
    }

    private suspend fun listWorkspaces(token: String): ToolResult {
        val r = call(token, "/api/kai/cloud/ws/list", buildJsonObject { })
        if (r.code != 200) return ToolResult.error(explain(r, "查询失败"))
        val arr = r.obj?.get("workspaces")?.jsonArray
            ?: return ToolResult.ok("（没有工作台）")
        if (arr.isEmpty()) return ToolResult.ok("（没有工作台）")
        val sb = StringBuilder("云端工作台：\n")
        arr.forEach { el ->
            val o = el.jsonObject
            sb.append("- ").append(o["id"]?.jsonPrimitive?.contentOrNull.orEmpty())
                .append("  已用 ").append(o["used_mb"]?.jsonPrimitive?.intOrNull ?: 0).append("MB")
                .append('\n')
        }
        return ToolResult.ok(sb.toString())
    }

    // ---------------------------------------------------------------- 异步任务

    /**
     * 异步启动：新服务端返回 {ok,id,stage,...}，立刻返回，实际分析在后台跑（不再受网关 60s 限制）。
     * 返回 null 表示服务端还没有异步接口（旧版），调用方回退旧的阻塞 /ws/op。
     */
    private suspend fun startOp(token: String, ws: String, op: String, extra: JsonObject): HttpJson? {
        val body = buildJsonObject {
            put("id", ws)
            put("op", op)
            extra.forEach { (k, v) -> put(k, v) }
        }
        val r = call(token, "/api/kai/cloud/ws/start", body, timeoutSec = 120)
        if (r.code == 404) return null
        if (r.code != 200) throw CloudIdeException(explain(r, "启动云端任务失败"))
        if (r.obj?.get("ok")?.jsonPrimitive?.toString() == "false") {
            throw CloudIdeException(explain(r, "启动云端任务失败"))
        }
        return r
    }

    /**
     * 轮询任务状态，把阶段/已用时/细节打成 [cloud-progress] 标记给界面。
     * 安静超过阈值就问用户「继续等待 / 取消任务」；取消时真的调用 /ws/cancel 终止云端任务。
     */
    private suspend fun waitOp(
        token: String,
        ws: String,
        onOutput: suspend (String) -> Unit,
    ): String {
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + WAIT_TIMEOUT_MS
        var lastSignature = ""
        var lastProgressAt = startedAt
        var lastPromptAt = 0L
        var promptCount = 0
        while (true) {
            val now = System.currentTimeMillis()
            if (now > deadline) {
                cancelOp(token, ws)
                throw CloudIdeException("等待云端工作台超时（${WAIT_TIMEOUT_MS / 60000} 分钟），已终止云端任务")
            }
            val r = call(token, "/api/kai/cloud/ws/status", buildJsonObject { put("id", ws) })
            if (r.code == 404) {
                wsByConversation.entries.removeIf { it.value == ws }
                throw CloudIdeException("工作台已过期（闲置太久被回收），请重新 action=open 上传分析")
            }
            if (r.code != 200) throw CloudIdeException(explain(r, "查询云端任务状态失败"))
            val o = r.obj ?: throw CloudIdeException("云端返回为空")
            val stage = o["stage"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "running"
            val elapsedSec = (o["elapsed_ms"]?.jsonPrimitive?.longOrNull ?: 0L) / 1000
            val detail = o["detail"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val signature = stage + "|" + (detail ?: "")
            if (signature != lastSignature) {
                lastSignature = signature
                lastProgressAt = System.currentTimeMillis()
                onOutput(
                    buildString {
                        append("[cloud-progress] stage=ws_").append(stage)
                        if (elapsedSec > 0) append(" elapsed=").append(elapsedSec)
                        if (detail != null) {
                            append(" detail=").append(detail.replace(Regex("\\s+"), " ").trim().take(160))
                        }
                        append('\n')
                    },
                )
            }
            if (o["done"]?.jsonPrimitive?.booleanOrNull == true) {
                val rc = o["rc"]?.jsonPrimitive?.intOrNull ?: 0
                val text = o["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val error = o["error"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (rc != 0 && text.isBlank()) throw CloudIdeException("云端任务失败：${error.take(600)}")
                return text
            }
            if (CloudWaitPolicy.shouldAsk(now, lastProgressAt, lastPromptAt, promptCount)) {
                onOutput("云端任务等待较久，确认是否继续等待…\n")
                val answer = questions.askForAnswer(
                    CloudWaitPolicy.questionTitle(
                        waitedMs = now - lastProgressAt,
                        stageLabel = detail ?: stage,
                    ),
                    listOf(
                        QuestionGate.Option(CloudWaitPolicy.OPTION_WAIT, "有进展会继续显示，也可以随时再取消"),
                        QuestionGate.Option(CloudWaitPolicy.OPTION_CANCEL, "在云端终止这次任务并立即结束"),
                    ),
                )
                promptCount += 1
                lastPromptAt = System.currentTimeMillis()
                if (!answer.answered || CloudWaitPolicy.isCancelAnswer(answer.text)) {
                    cancelOp(token, ws)
                    currentCoroutineContext().ensureActive()
                    throw CloudIdeCanceledException()
                }
                onOutput("继续等待云端任务…\n")
                lastProgressAt = System.currentTimeMillis()
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    private suspend fun cancelOp(token: String, ws: String) {
        withContext(NonCancellable) {
            runCatching {
                call(token, "/api/kai/cloud/ws/cancel", buildJsonObject { put("id", ws) })
            }
        }
    }

    /** 用户在等待提示里选择取消：云端任务已终止，这不是失败。 */
    private class CloudIdeCanceledException : Exception("用户取消等待")

    /** 工作台任务失败（分析失败/超时/过期），信息可直接展示给用户。 */
    private class CloudIdeException(message: String) : Exception(message)

    // ---------------------------------------------------------------- HTTP

    private data class HttpJson(val code: Int, val obj: JsonObject?)

    private fun call(
        token: String,
        path: String,
        body: JsonObject,
        timeoutSec: Long = 60,
    ): HttpJson {
        val req = Request.Builder()
            .url(KaiAccountClient.BASE_URL + path)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        val c = if (timeoutSec > 60) client.newBuilder().readTimeout(timeoutSec, TimeUnit.SECONDS).build() else client
        c.newCall(req).execute().use { resp ->
            val text = runCatching { resp.body?.string() }.getOrNull().orEmpty()
            val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            if (resp.code != 200) {
                // 排查用：云端失败时把真实响应落 logcat（不含 token；正文截 300 字）。
                android.util.Log.w(
                    "KAI_IDE",
                    "http ${resp.code} ${path} :: ${text.replace('\n', ' ').take(300)}",
                )
            }
            return HttpJson(resp.code, obj)
        }
    }

    /** 新建工作台。返回 (id, null) 或 (null, 可直接展示的失败原因)。 */
    private fun createWorkspace(token: String): Pair<String?, String?> {
        val r = call(token, "/api/kai/cloud/ws/create", buildJsonObject { })
        if (r.code != 200) return null to explain(r, "云端工作台创建失败")
        val id = r.obj?.get("id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        return if (id != null) id to null else null to "云端工作台创建失败（返回里没有 id）"
    }

    /** 分片上传：每次 256KB（base64 后约 350KB，网关单请求上限 900KB）。返回失败原因，成功返回 null。 */
    private suspend fun uploadFile(
        token: String,
        ws: String,
        file: File,
        remotePath: String,
        onOutput: suspend (String) -> Unit,
    ): String? {
        var offset = 0L
        val total = file.length()
        val buf = ByteArray(CHUNK_BYTES)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                val b64 = android.util.Base64.encodeToString(
                    if (n == buf.size) buf else buf.copyOf(n),
                    android.util.Base64.NO_WRAP,
                )
                val r = call(token, "/api/kai/cloud/ws/upload", buildJsonObject {
                    put("id", ws)
                    put("path", remotePath)
                    put("offset", offset)
                    put("data_b64", b64)
                }, timeoutSec = 120)
                if (r.code != 200) return explain(r, "上传失败")
                offset += n
                if (total > 0) onOutput("已上传 ${offset * 100 / total}%\n")
            }
        }
        return null
    }

    // ---------------------------------------------------------------- 小工具

    private fun resolveFile(raw: String): File? {
        if (raw.isBlank()) return null
        val f = File(raw)
        if (f.isAbsolute) return f
        val ws = com.mobileagent.tools.WorkspaceHolder.workspace
        val base = if (!ws.isNullOrBlank()) File(ws) else File(KaiHome.sessionPath(context, RunContextHolder.conversationId))
        return File(base, raw)
    }

    private fun explain(r: HttpJson, fallback: String): String {
        val msg = r.obj?.get("error")?.jsonPrimitive?.contentOrNull
        val code = r.obj?.get("code")?.jsonPrimitive?.contentOrNull
        return when {
            code == "busy" || code == "ws_busy" -> "云端工作台正在执行上一个任务，等它完成再试，或先取消/close 掉不用的"
            code == "too_many_workspaces" -> "工作台数量已达上限，先 close 掉不用的"
            code == "workspace_capacity" -> "云端工作台已满，稍后再试"
            code == "workspace_not_found" -> "工作台已过期（闲置太久被回收），请重新 action=open 上传分析"
            code == "bad_op" -> "云端不支持这个操作（可能是服务端版本较旧）"
            !msg.isNullOrBlank() -> "$msg（HTTP ${r.code}）"
            else -> "$fallback（HTTP ${r.code}）"
        }
    }

    private fun fmtSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format("%.1fMB", bytes / 1024.0 / 1024.0)
        bytes >= 1024L -> String.format("%.1fKB", bytes / 1024.0)
        else -> "${bytes}B"
    }

    private companion object {
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        const val CHUNK_BYTES = 256 * 1024
        const val WAIT_TIMEOUT_MS = 15 * 60 * 1000L
        const val POLL_INTERVAL_MS = 1500L
    }
}
