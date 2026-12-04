package com.mobileagent.tools.web

import com.mobileagent.data.repo.CloudPackStore
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.StreamedAgentTool
import com.mobileagent.tools.bool
import com.mobileagent.tools.int
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** 云端可配置项：GitHub 加速镜像前缀（每行一个）。 */
private const val MIRROR_KEY = "web.mirrors"

/** 断网/未登录时的极短兜底：官方源优先，官方慢时至少还有一条镜像路。 */
private val FALLBACK_MIRROR_PREFIXES = listOf("https://ghproxy.net/")

/**
 * 当前 GitHub 加速镜像前缀（2026-10-28 上云：改镜像不用发版）。
 *
 * 云端正文格式：每行一个 `https://...` 前缀；未加载/解析不到时用 [FALLBACK_MIRROR_PREFIXES]，
 * 下载与抓取照常先试官方源，功能不受阻。
 */
internal fun mirrorPrefixes(): List<String> {
    val parsed = CloudPackStore.text(MIRROR_KEY).orEmpty()
        .lineSequence()
        .map { it.trim() }
        .filter { it.startsWith("https://") || it.startsWith("http://") }
        .toList()
    return parsed.ifEmpty { FALLBACK_MIRROR_PREFIXES }
}

/**
 * 联网工具：web_search（搜索）+ web_fetch（抓网页正文）。
 *
 * 搜索不需要任何 API Key：先走 Bing 的 RSS 输出，失败再走 DuckDuckGo 的 html 端点。
 * 抓取会把 HTML 转成纯文本再返回，避免把整页标签灌进上下文。
 */
@Singleton
class WebTools @Inject constructor(
    client: OkHttpClient,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
) {

    /**
     * 联网抓取专用的 client。
     *
     * 2026-10-28 用户要求放松网页风控：不再做私网/回环/DNS/明文校验，
     * 只保留 [RedirectGuard] 的"跳转目标可解析"兜底（跟随次数上限由 OkHttp 控制）。
     * 也不能全局关掉重定向（Bing 搜索靠 302 跳到 cn.bing.com）。
     */
    private val client: OkHttpClient = client.newBuilder()
        .addNetworkInterceptor(RedirectGuard(allowPrivate = false))
        .build()

    /** web_fetch 专用：短超时，别让坏站点拖住任务。 */
    private val fetchClient: OkHttpClient = client.newBuilder()
        .callTimeout(FETCH_CALL_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        .connectTimeout(FETCH_CONNECT_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        .readTimeout(FETCH_READ_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        .build()

    /** 同一对话内的网页缓存（2026-11-04）：重复抓同一 URL 不再走网络。 */
    private val pageCache = WebPageCache()

    /** 缓存按对话隔离；不在运行上下文里（如测试）归到 0 号。 */
    private fun currentConversationId(): Long? = com.mobileagent.tools.RunContextHolder.conversationId

    private companion object {
        const val MAX_BYTES = 512 * 1024L
        const val MAX_TEXT = 8000
        /** 官方源达到这个速度就不折腾镜像（用户要求官方优先）。 */
        const val OFFICIAL_FAST_BPS = 64L * 1024

        /** 单次下载上限：1.5GB（超过就让模型改用 run_shell 分段，避免 OOM/占满磁盘）。 */
        const val MAX_DOWNLOAD_BYTES = 1_500_000_000L
        /**
         * web_fetch 单次尝试的短超时（用户要求：别在一个链接上死磕）。
         * 之前继承全局 connect 20s / read 120s，一个坏站点能动辄卡 2 分钟；
         * 现在一次最多 10s，失败立刻换源。
         */
        const val FETCH_CALL_TIMEOUT_MS = 10_000L
        const val FETCH_CONNECT_TIMEOUT_MS = 5_000L
        const val FETCH_READ_TIMEOUT_MS = 8_000L
        /** 一次抓取最多试几个源（官方 + 镜像 + 通用兜底）。 */
        const val FETCH_MAX_SOURCES = 4
        /** deep 搜索时每条来源保留的正文上限（再长让模型自己 web_fetch+offset 继续读）。 */
        const val DEEP_PER_SOURCE_CHARS = 2_200
        const val UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
    }

    fun all(): List<AgentTool> = listOf(WebSearchTool(), WebFetchTool(), HttpRequestTool(), DownloadTool())

    inner class WebSearchTool : AgentTool {
        override val name = "web_search"
        override val description =
            "搜索网页并整理成编号来源（标题/链接/摘要）。deep=1 时会并发抓取前几条正文，" +
                "整理成带 [n] 引用的证据包（借鉴 Claude/OpenAI 的 search+citation 做法）。"

        override val parameters = schemaObject(
            properties = mapOf(
                "query" to prop("string", ""),
                "max_results" to prop("integer", ""),
                // 2026-11-04：对标大厂搜索工具——支持"搜完顺手读正文"、限定站点、带编号引用
                "deep" to prop("boolean", ""),
                "fetch_count" to prop("integer", ""),
                "site" to prop("string", ""),
            ),
            required = listOf("query"),
        )

        override suspend fun execute(args: JsonObject): ToolResult {
            val rawQuery = args.str("query")?.trim().orEmpty()
            if (rawQuery.isEmpty()) return ToolResult.error("query 不能为空")
            val site = args.str("site")?.trim()?.lowercase()?.takeIf {
                it.matches(Regex("[a-z0-9.-]{3,80}"))
            }
            val query = if (site != null) "$rawQuery site:$site" else rawQuery
            val max = (args.int("max_results") ?: 8).coerceIn(1, 15)
            val deep = args.bool("deep") == true
            val fetchCount = (args.int("fetch_count") ?: 3).coerceIn(1, 4)

            val (rawHits, engine) = search(query, max)
            if (rawHits.isEmpty()) {
                return ToolResult.error(
                    "搜索失败：Bing/DDG 两个通道都没返回结果（可能当前网络访问不了搜索引擎）。" +
                        "可以改用 web_fetch 直接抓已知网址，或让用户提供链接。",
                )
            }
            val hits = WebParser.dedupeSearchHits(rawHits).take(max)
            val ranked = WebSearchRanker.rank(hits)
            if (!deep) return ToolResult.ok(format(query, ranked, engine))
            val readings = readTop(ranked, fetchCount)
            return ToolResult.ok(formatDeep(query, ranked, engine, readings))
        }

        /** 依次尝试 Bing → cn.bing → DuckDuckGo，返回命中的通道与结果。 */
        private suspend fun search(query: String, max: Int): Pair<List<WebParser.SearchHit>, String> {
            val bing = runCatching {
                get("https://www.bing.com/search?format=rss&count=$max&q=" + urlEncode(query))
            }.getOrNull()
            bing?.let { WebParser.parseBingRss(it) }.orEmpty().takeIf { it.isNotEmpty() }?.let {
                return it to "Bing"
            }
            // 国内网络下 www.bing.com 偶尔不通：直接用 cn.bing.com 再试一次（只换一次，不重试）
            val bingCn = runCatching {
                get("https://cn.bing.com/search?format=rss&count=$max&q=" + urlEncode(query))
            }.getOrNull()
            bingCn?.let { WebParser.parseBingRss(it) }.orEmpty().takeIf { it.isNotEmpty() }?.let {
                return it to "Bing(CN)"
            }
            val ddg = runCatching {
                get("https://html.duckduckgo.com/html/?q=" + urlEncode(query))
            }.getOrNull()
            ddg?.let { WebParser.parseDuckDuckGo(it) }.orEmpty().takeIf { it.isNotEmpty() }?.let {
                return it to "DuckDuckGo"
            }
            return emptyList<WebParser.SearchHit>() to "无"
        }

        /** 并发抓取前 N 条正文（每条最多 [DEEP_PER_SOURCE_CHARS] 字），命中对话缓存则不再联网。 */
        private suspend fun readTop(
            ranked: List<WebSearchRanker.Ranked>,
            count: Int,
        ): List<Pair<WebSearchRanker.Ranked, Result<String>>> = coroutineScope {
            val conversationId = currentConversationId()
            ranked.take(count).map { entry ->
                async(Dispatchers.IO) {
                    entry to runCatching {
                        val cached = pageCache.get(conversationId, entry.hit.url)
                        val body = cached?.body ?: when (val fetched = fetchWithFallback(entry.hit.url, emptyList())) {
                            is Fetched.Failed ->
                                throw IllegalStateException(fetched.attempts.lastOrNull()?.second ?: "抓取失败")
                            is Fetched.Ok -> {
                                pageCache.put(conversationId, entry.hit.url, fetched.body)
                                fetched.body
                            }
                        }
                        val text = if (JsonExtractor.isJson(body)) {
                            JsonExtractor.pretty(body, DEEP_PER_SOURCE_CHARS * 2) ?: body
                        } else {
                            WebParser.htmlToText(body)
                        }
                        if (text.isBlank()) throw IllegalStateException("页面没有可读正文")
                        text
                    }
                }
            }.map { it.await() }
        }

        private fun format(
            query: String,
            ranked: List<WebSearchRanker.Ranked>,
            engine: String,
        ): String = buildString {
            append("搜索「").append(query).append("」(").append(engine).append(") 共 ")
                .append(ranked.size).append(" 条（已按新鲜度/来源可信度微调顺序）：\n")
            ranked.forEachIndexed { i, entry ->
                val h = entry.hit
                append("[").append(i + 1).append("] ").append(h.title).append("\n")
                if (entry.note.isNotBlank()) append("    ").append(entry.note).append("\n")
                append("    ").append(h.url).append("\n")
                if (h.snippet.isNotBlank()) append("    ").append(h.snippet.take(300)).append("\n")
            }
            append("\n回答时请在相关句子后用 [1][2] 标注来源，方便用户核对。\n")
            append("需要看某条详情：用 web_fetch 抓它的链接（长内容配合 offset 分段读）。")
        }

        private fun formatDeep(
            query: String,
            ranked: List<WebSearchRanker.Ranked>,
            engine: String,
            readings: List<Pair<WebSearchRanker.Ranked, Result<String>>>,
        ): String = buildString {
            append("搜索「").append(query).append("」(").append(engine).append(") 共 ")
                .append(ranked.size).append(" 条")
            if (readings.isNotEmpty()) append("；已并发深读前 ").append(readings.size).append(" 条正文")
            append("（已按新鲜度/来源可信度微调顺序）：\n")
            ranked.forEachIndexed { i, entry ->
                val h = entry.hit
                val read = readings.firstOrNull { it.first.hit.url == h.url }?.second
                append("[").append(i + 1).append("] ").append(h.title).append("\n")
                if (entry.note.isNotBlank()) append("    ").append(entry.note).append("\n")
                append("    URL: ").append(h.url).append("\n")
                if (h.snippet.isNotBlank()) append("    摘要: ").append(h.snippet.take(300)).append("\n")
                if (read != null) {
                    read.fold(
                        onSuccess = { text ->
                            append("    正文摘录（前 ").append(DEEP_PER_SOURCE_CHARS).append(" 字）：\n")
                            append(text.take(DEEP_PER_SOURCE_CHARS).replace("\n\n", "\n").trim()).append("\n")
                        },
                        onFailure = { t ->
                            append("    正文: 抓取失败（").append(t.message?.take(80) ?: "未知原因").append("）\n")
                        },
                    )
                }
                append("\n")
            }
            append("整理要求：先用一两句话给结论，再分点写证据；每个事实句末用 [n] 标注来源；")
            append("不同来源冲突时都列出来并标注 [n]。\n")
            append("需要更完整正文：对同一 URL 调 web_fetch（可配合 offset/max_chars 分段读）。")
        }
    }

    inner class WebFetchTool : AgentTool {
        override val name = "web_fetch"
        override val description =
            "抓取网页并转成可读正文。长内容用 max_chars + offset 分段读（会告诉你还有多少字未读）。"

        override val parameters = schemaObject(
            properties = mapOf(
                "url" to prop("string", ""),
                "max_chars" to prop("integer", ""),
                // 2026-11-04：长页面/长 JSON 不再只能截断，支持从 offset 继续读
                "offset" to prop("integer", ""),
                "alt_urls" to prop("string", ""),
                // 2026-11-04：JSON 接口只取需要的字段，不再把整段原文塞给模型
                "json_fields" to prop("string", ""),
                "max_items" to prop("integer", ""),
            ),
            required = listOf("url"),
        )

        override suspend fun execute(args: JsonObject): ToolResult {
            val url = args.str("url")?.trim().orEmpty()
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                return ToolResult.error("url 需要是完整网页地址（以 http:// 或 https:// 开头），例如 https://example.com")
            }
            val maxChars = (args.int("max_chars") ?: 6000).coerceIn(500, 20000)
            val offset = (args.int("offset") ?: 0).coerceAtLeast(0)
            val fields = args.str("json_fields")?.trim().orEmpty()
            val maxItems = (args.int("max_items") ?: 20).coerceIn(1, 100)
            val conversationId = currentConversationId()

            // 2026-11-04：同一对话内抓过的 URL 直接复用（避免重复抓）。
            pageCache.get(conversationId, url)?.let { cached ->
                return renderPage(
                    url = url,
                    usedUrl = url,
                    body = cached.body,
                    fields = fields,
                    maxItems = maxItems,
                    maxChars = maxChars,
                    offset = offset,
                    cacheHit = true,
                    fellBack = false,
                    attempts = emptyList(),
                )
            }

            val startedAt = System.currentTimeMillis()
            val alts = parseAltUrls(args.str("alt_urls"))
            when (val result = fetchWithFallback(url, alts)) {
                is Fetched.Failed -> {
                    val spent = (System.currentTimeMillis() - startedAt) / 1000.0
                    return ToolResult.error(
                        buildString {
                            append("抓取失败（短超时 10s/次，已换 ").append(result.attempts.size)
                                .append(" 个源，用了 ").append(String.format(java.util.Locale.US, "%.1f", spent))
                                .append("s）：\n")
                            result.attempts.forEach { (u, err) ->
                                append("- ").append(u.take(72)).append(" → ").append(err).append('\n')
                            }
                            append(
                                "提示：不要在同一个链接上反复重试；换搜索关键词、换来源，" +
                                    "或直接如实告诉用户这个站点当前访问不了。",
                            )
                        },
                    )
                }

                is Fetched.Ok -> {
                    pageCache.put(conversationId, url, result.body)
                    return renderPage(
                        url = url,
                        usedUrl = result.usedUrl,
                        body = result.body,
                        fields = fields,
                        maxItems = maxItems,
                        maxChars = maxChars,
                        offset = offset,
                        cacheHit = false,
                        fellBack = result.usedUrl != url,
                        attempts = result.attempts,
                    )
                }
            }
        }

        /** 统一渲染：JSON 字段提取 / JSON 美化 / 网页正文（含分页与缓存标记）。 */
        private fun renderPage(
            url: String,
            usedUrl: String,
            body: String,
            fields: String,
            maxItems: Int,
            maxChars: Int,
            offset: Int,
            cacheHit: Boolean,
            fellBack: Boolean,
            attempts: List<Pair<String, String>>,
        ): ToolResult {
            val header = buildString {
                append("来源：").append(usedUrl)
                if (cacheHit) append("（本对话已抓过，直接复用缓存，未重新发起请求）")
                append("\n")
                if (fellBack) {
                    append("（官方源访问失败/超时，已自动改用镜像/备用域名：")
                        .append(usedUrl.take(90)).append("）\n")
                    if (attempts.isNotEmpty()) {
                        append("已试过：").append(attempts.joinToString("；") { (u, _) -> u.take(50) }).append("\n")
                    }
                }
            }
            // 1) 指定字段：只输出需要的 JSON 字段
            if (fields.isNotBlank()) {
                val projection = JsonExtractor.project(body, fields, maxItems)
                    ?: return ToolResult.error(
                        "json_fields 提取失败：返回内容不是合法 JSON，或字段路径写错。" +
                            "示例：tag_name,name,published_at,assets[].name",
                    )
                return ToolResult.ok(
                    buildString {
                        append(header)
                        append("类型：JSON 字段提取（fields=").append(fields)
                            .append("；展示 ").append(projection.shownItems).append("/")
                            .append(projection.totalItems).append(" 项）\n\n")
                        append(projection.text)
                        append("\n\n（需要其它字段：换 json_fields；需要原始结构：不传 json_fields）")
                    },
                )
            }
            // 2) 自动识别 JSON：格式化显示
            val isJson = JsonExtractor.isJson(body)
            val text = if (isJson) {
                JsonExtractor.pretty(body, maxChars = 20000) ?: body
            } else {
                WebParser.htmlToText(body)
            }
            if (text.isBlank()) {
                return ToolResult.error("抓到的页面没有可读文本（可能是纯图片或需要登录）")
            }
            val slice = WebFetchSlice.slice(text, offset = offset, maxChars = maxChars)
            val title = if (isJson) null else WebParser.titleOf(body)
            return ToolResult.ok(
                buildString {
                    if (title != null) append("标题：").append(title).append("\n")
                    append(header)
                    if (isJson) {
                        append("说明：检测到 JSON，已格式化显示；建议用 json_fields 只取字段")
                        append("（例：tag_name,assets[].name）\n")
                    }
                    append("正文（").append(slice.total).append(" 字")
                    if (slice.offset > 0) append("，从第 ").append(slice.offset).append(" 字开始")
                    append("，本次返回 ").append(slice.text.length).append(" 字）：\n\n")
                    append(slice.text)
                    slice.nextOffset?.let { next ->
                        append("\n…（还有 ").append(slice.total - (slice.offset + slice.text.length))
                            .append(" 字未读；继续读请再调 web_fetch 并传 offset=").append(next)
                            .append("）")
                    }
                },
            )
        }
    }

    /**
     * http_request：发一次完整的 HTTP 请求（POST/PUT/PATCH/DELETE + headers/body），
     * 用于 API 渗透、接口联调、协议还原。GET 简单读取优先用 web_fetch。
     */
    inner class HttpRequestTool : AgentTool {
        override val name = "http_request"
        override val description = "发送一次 HTTP 请求（API 测试/协议还原）。"
        override val risk = com.mobileagent.tools.ToolRisk.MEDIUM

        override val parameters = schemaObject(
            properties = mapOf(
                "method" to prop("string", ""),
                "url" to prop("string", ""),
                "headers" to prop("string", ""),
                "body" to prop("string", ""),
                "content_type" to prop("string", ""),
                "max_chars" to prop("integer", ""),
            ),
            required = listOf("url"),
        )

        override suspend fun execute(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
            val rawUrl = args.str("url")?.trim().orEmpty()
            if (!rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) {
                return@withContext ToolResult.error("url 需要是完整网页地址（以 http:// 或 https:// 开头）")
            }
            val method = (args.str("method")?.trim()?.uppercase() ?: "GET")
            if (method !in setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")) {
                return@withContext ToolResult.error("method 只支持 GET/POST/PUT/PATCH/DELETE/HEAD")
            }
            val maxChars = (args.int("max_chars") ?: 6000).coerceIn(500, 12000)
            val builder = Request.Builder().url(rawUrl).header("User-Agent", UA)
            args.str("headers")?.lineSequence()?.forEach { line ->
                val i = line.indexOf(':')
                if (i > 0) {
                    val k = line.substring(0, i).trim()
                    val v = line.substring(i + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) builder.header(k, v)
                }
            }
            val bodyText = args.str("body")
            val hasBody = method != "GET" && method != "HEAD" && bodyText != null
            if (hasBody) {
                val ct = args.str("content_type")?.trim()?.takeIf { it.isNotEmpty() } ?: "application/json"
                builder.method(method, bodyText.toRequestBody(ct.toMediaTypeOrNull()))
            } else {
                builder.method(method, null)
            }
            val request = builder.build()
            runCatching {
                val call = client.newCall(request)
                // 2026-10-27：http_request 以前无超时，一个卡住的请求会把"停止"拖死。
                call.timeout().timeout(30, java.util.concurrent.TimeUnit.SECONDS)
                call.execute().use { response ->
                    val ct = response.header("Content-Type") ?: ""
                    val body = response.peekBody(MAX_BYTES).string()
                    val cut = body.length > maxChars
                    ToolResult.ok(
                        buildString {
                            append("HTTP ").append(response.code).append(' ').append(response.message).append('\n')
                            append("URL: ").append(rawUrl).append('\n')
                            if (ct.isNotBlank()) append("Content-Type: ").append(ct).append('\n')
                            append("\n")
                            append(body.take(maxChars))
                            if (cut) append("\n…（响应较长已截断）")
                        },
                    )
                }
            }.getOrElse {
                if (it is kotlinx.coroutines.CancellationException) throw it
                ToolResult.error("请求失败：" + (it.message ?: it.javaClass.simpleName))
            }
        }
    }

    /**
     * download_file：带**实时进度**的下载工具。
     *
     * 默认存进 Agent 私有工具箱（已在 PATH 里），下载一次以后所有任务都能直接按名字调用；
     * 进度通过 onOutput 流式推进工具卡，所以用户能看到「已下载 3.2MB / 12MB（26%）」。
     */
    inner class DownloadTool : StreamedAgentTool {
        override val name = "download_file"
        override val description = "下载文件并显示进度（按工具分目录）。"
        // 下载会把文件落到本机并默认 chmod +x —— 属于要过闸门的操作：
        // 逐次询问会先问（规则表支持按域名 allow/deny，见 permissions.txt 的 domain: 语法），
        // 自动审核/完全同意直接执行。（此前漏了这一行，下载完全不受审批闸门管。）
        override val risk = com.mobileagent.tools.ToolRisk.MEDIUM

        override val parameters = schemaObject(
            properties = mapOf(
                "url" to prop("string", ""),
                "filename" to prop("string", ""),
                "tool" to prop("string", ""),
                "dest" to prop("string", ""),
                "make_executable" to prop("string", ""),
                "alt_urls" to prop("string", ""),
            ),
            required = listOf("url"),
        )

        override suspend fun execute(args: JsonObject): ToolResult = executeWithStream(args) { }

        override suspend fun executeWithStream(
            args: JsonObject,
            onOutput: suspend (String) -> Unit,
        ): ToolResult {
            val url = args.str("url")?.trim().orEmpty()
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                return ToolResult.error("url 需要是完整网页地址（以 http:// 或 https:// 开头）")
            }
            val altUrls = parseAltUrls(args.str("alt_urls")).filter { alt ->
                alt.startsWith("http://") || alt.startsWith("https://")
            }
            val name = (args.str("filename")?.trim()?.takeIf { it.isNotEmpty() }
                ?: url.substringAfterLast('/').substringBefore('?').ifBlank { "download.bin" })
                .replace("/", "_")
            // 一个工具一个文件夹：默认落到 工具箱/<工具名>/ 下，相关的脚本/配置都放同一个文件夹
            val explicitDest = args.str("dest")?.trim()?.takeIf { it.isNotEmpty() }
            val toolName = args.str("tool")?.trim()?.takeIf { it.isNotEmpty() }
                ?: com.mobileagent.tools.Toolbox.toolKey(name)
            val rootDir = com.mobileagent.tools.Toolbox.root(context)
            val toolFolder = com.mobileagent.tools.Toolbox.toolDir(rootDir, toolName)
            val dir = explicitDest ?: toolFolder.absolutePath
            val target = java.io.File(dir, name)
            val chmod = args.str("make_executable")?.equals("false", ignoreCase = true) != true
            val expectedSha = args.str("sha256")?.trim()?.lowercase()?.takeIf { it.length == 64 }

            // 2026-10-27 用户反馈："下载中连停止都停不了"。
            // 根因：OkHttp 阻塞 execute() 不响应协程取消，旧代码又用 runCatching 把
            // CancellationException 吞成"下载失败"。这里：
            // ① 协程结束（用户点停止/页面销毁）时调 Call.cancel() 立刻断 socket；
            // ② 读循环里检查 isActive + 单次读等待上限，避免半死不活；
            // ③ 重新抛出 CancellationException，让 AgentLoop 的停止逻辑真正生效。
            val downloadCallRef = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>(null)
            val partialFile = java.io.File(dir, name + ".part")
            // 用独立看门狗轮询"发起下载的协程还在不在"：阻塞 IO 不响应取消，
            // 但 Job.isActive 在用户点停止的瞬间就会变 false —— 立刻 Call.cancel() 断开 socket。
            // （kotlinx.coroutines 的 Job.invokeOnCompletion(onCancelling=true) 是内部 API，不能用。）
            val ownerJob = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
            val cancelWatcher = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                while (ownerJob?.isActive == true) kotlinx.coroutines.delay(200)
                runCatching { downloadCallRef.get()?.cancel() }
            }
            // 下载专用 client：单次连接/读取都有上限，避免一个卡死的 TCP 拖住整个任务。
            val downloadClient = client.newBuilder()
                .callTimeout(10, java.util.concurrent.TimeUnit.MINUTES)
                .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                .cache(null)
                .build()
            try {
                return withContext(Dispatchers.IO) {
                    runCatching {
                        java.io.File(dir).mkdirs()
                        onOutput("下载中…（点停止可立即中断）\n")
                        val chosen = chooseDownloadUrl(url, altUrls) { msg -> onOutput(msg) }
                        if (chosen != url) onOutput("选用更优下载源：" + chosen.take(60) + "…\n")
                        val request = Request.Builder().url(chosen)
                            .header("User-Agent", UA)
                            .cacheControl(okhttp3.CacheControl.FORCE_NETWORK)
                            .build()
                        val call = downloadClient.newCall(request)
                        downloadCallRef.set(call)
                        call.execute().use { response ->
                            if (!response.isSuccessful) return@use ToolResult.error("下载失败：HTTP " + response.code)
                            val body = response.body ?: return@use ToolResult.error("下载失败：空响应")
                            val total = body.contentLength()
                            if (total > MAX_DOWNLOAD_BYTES) {
                                return@use ToolResult.error(
                                    "文件过大（${human(total)}），超过单次下载上限 ${human(MAX_DOWNLOAD_BYTES)}；请改用 run_shell 分段下载。",
                                )
                            }
                            val tmp = partialFile
                            var done = 0L
                            var lastReport = 0L
                            tmp.outputStream().use { out ->
                                val buf = ByteArray(64 * 1024)
                                body.byteStream().use { input ->
                                    while (true) {
                                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                        val read = input.read(buf)
                                        if (read <= 0) break
                                        out.write(buf, 0, read)
                                        done += read
                                        if (done > MAX_DOWNLOAD_BYTES) {
                                            throw java.io.IOException("下载超过上限 ${human(MAX_DOWNLOAD_BYTES)}，已中止")
                                        }
                                        val now = System.currentTimeMillis()
                                        if (now - lastReport > 400) {
                                            lastReport = now
                                            onOutput(progressLine(done, total) + "\n")
                                        }
                                    }
                                }
                            }
                            onOutput(progressLine(done, total) + "\n")
                            if (!tmp.renameTo(target)) {
                                target.delete()
                                tmp.copyTo(target, overwrite = true)
                                tmp.delete()
                            }
                            if (expectedSha != null) {
                                val actual = sha256Hex(target)
                                if (!actual.equals(expectedSha, ignoreCase = true)) {
                                    runCatching { target.delete() }
                                    return@use ToolResult.error(
                                        "下载内容哈希不匹配（可能来自被篡改的镜像），已删除文件。期望 $expectedSha，实际 $actual",
                                    )
                                }
                            }
                            if (chmod) runCatching { target.setExecutable(true, false) }
                            // 记录下来源：工具箱里一个工具一个文件夹，以后能看清哪个工具哪来的
                            com.mobileagent.tools.Toolbox.writeMeta(
                                java.io.File(dir),
                                toolName,
                                chosen,
                                note = "download_file 下载，共 " + human(done),
                            )
                            ToolResult.ok(
                                "已下载 " + human(done) + " → " + target.absolutePath +
                                    (if (chmod) "（已 chmod +x，可直接按名字 " + name + " 调用）" else "") +
                                    if (total > 0 && done < total) "\n注意：响应长度与预期不符，可能被截断" else "",
                            )
                        }
                    }.getOrElse { t ->
                        // 停止/取消必须原样向上抛，不能被当成"下载失败"吞掉
                        if (t is kotlinx.coroutines.CancellationException) throw t
                        ToolResult.error("下载失败：" + (t.message ?: t.javaClass.simpleName))
                    }
                }
            } finally {
                cancelWatcher.cancel()
                downloadCallRef.set(null)
                // 用户停止/异常时删掉半截 .part，别留下 20MB 垃圾文件
                if (kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive != true) {
                    runCatching { partialFile.delete() }
                }
            }
        }

        private fun sha256Hex(file: java.io.File): String = runCatching {
            val d = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    d.update(buf, 0, n)
                }
            }
            d.digest().joinToString("") { "%02x".format(it) }
        }.getOrDefault("")

        private fun progressLine(done: Long, total: Long): String = if (total > 0) {
            val pct = (done * 100 / total).coerceIn(0, 100)
            "已下载 " + human(done) + " / " + human(total) + "（" + pct + "%）"
        } else {
            "已下载 " + human(done)
        }

        private fun human(bytes: Long): String = when {
            bytes >= 1024 * 1024 -> String.format(java.util.Locale.US, "%.1fMB", bytes / 1048576.0)
            bytes >= 1024 -> String.format(java.util.Locale.US, "%.0fKB", bytes / 1024.0)
            else -> bytes.toString() + "B"
        }
    }

    /**
     * 国内网络下的下载降级链：GitHub 直连经常不通，按顺序换镜像重试。
     * （用户环境在中国大陆，不挂代理基本访问不了 github.com / raw.githubusercontent.com）
     */
    internal fun mirrorCandidates(url: String): List<String> = buildList {
        add(url)
        if (!url.contains("github.com") && !url.contains("githubusercontent.com")) return@buildList
        // raw 文件优先换 jsDelivr CDN（国内一般可达）：raw.githubusercontent.com/u/r/branch/path → cdn.jsdelivr.net/gh/u/r@branch/path
        Regex("raw\\.githubusercontent\\.com/([^/]+)/([^/]+)/([^/]+)/(.*)").find(url)?.let { m ->
            add("https://cdn.jsdelivr.net/gh/" + m.groupValues[1] + "/" + m.groupValues[2] +
                "@" + m.groupValues[3] + "/" + m.groupValues[4])
        }
        // 通用 GitHub 代理前缀（release 资产、archive、raw 都能加速；列表可在云端配置）
        mirrorPrefixes().forEach { add(it + url) }
    }

    /**
     * 依次探测候选渠道（GitHub 直连 → 国内镜像），返回第一个**连得上**的地址；都连不上就返回原地址
     * （让原来的失败路径照常报错，不会假成功）。用 HEAD 探测，代价极小。
     */
    private fun pickReachableUrl(original: String): String {
        val candidates = mirrorCandidates(original)
        if (candidates.size <= 1) return original
        for ((index, candidate) in candidates.withIndex()) {
            val reachable = runCatching {
                val request = Request.Builder().url(candidate).header("User-Agent", UA).head().build()
                val call = client.newCall(request)
                call.timeout().timeout(5, java.util.concurrent.TimeUnit.SECONDS)
                call.execute().use { response ->
                    // 405 说明主机是通的（只是不接受 HEAD），算可达。
                    // ⚠️ 403 **不算**：jsDelivr 对超过 20MB 的文件正是返回 403
                    // （"File size exceeded the configured limit of 20 MB"）。
                    // 以前把 403 当可达，会把大文件判给 jsDelivr，然后真实 GET 必然失败。
                    response.isSuccessful || response.code == 405
                }
            }.getOrDefault(false)
            if (reachable) return candidate
        }
        return original
    }

    /**
     * 下载源测速：Range 读最多 128KB / 2.5s，返回 bytes/s；不可达/403 返回 0。
     * 用户要求：明显慢就换快源，别死磕一个慢链接。
     */
    private fun speedProbe(url: String): Long = runCatching {
        val call = client.newCall(
            Request.Builder().url(url).header("User-Agent", UA)
                .header("Range", "bytes=0-131071").build(),
        )
        call.timeout().timeout(4, java.util.concurrent.TimeUnit.SECONDS)
        call.execute().use { response ->
            if (!response.isSuccessful && response.code != 206) return@use 0L
            val body = response.body ?: return@use 0L
            body.source().timeout().timeout(2500, java.util.concurrent.TimeUnit.MILLISECONDS)
            val buf = ByteArray(32 * 1024)
            var total = 0L
            val start = System.currentTimeMillis()
            runCatching {
                body.byteStream().use { input ->
                    while (total < 128 * 1024) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (System.currentTimeMillis() - start > 2500) break
                    }
                }
            }
            val ms = (System.currentTimeMillis() - start).coerceAtLeast(1)
            if (total <= 0) 0L else total * 1000 / ms
        }
    }.getOrDefault(0L)

    /**
     * 选下载源（用户要求：**官方优先**，官方慢/不可达才换镜像；镜像必须可校验）。
     * 1) 先测官方源速度：达到 64KB/s 就直接用官方；
     * 2) 官方慢/不通：对内置 GitHub 镜像 + alt_urls 测速，选最快的可达源；
     * 3) 全都不行返回官方（让原失败路径照常报错，不假成功）。
     */
    private suspend fun chooseDownloadUrl(
        original: String,
        alts: List<String>,
        onOutput: suspend (String) -> Unit,
    ): String {
        val officialSpeed = speedProbe(original)
        if (officialSpeed >= OFFICIAL_FAST_BPS) {
            onOutput("官方源可用（${rateLabel(officialSpeed)}），优先用官方\n")
            return original
        }
        onOutput("官方源较慢/不可达（${rateLabel(officialSpeed)}），尝试镜像…\n")
        val candidates = (mirrorCandidates(original).drop(1) + alts).distinct()
        var best = original
        var bestSpeed = 0L
        for (candidate in candidates) {
            val speed = speedProbe(candidate)
            if (speed > bestSpeed) {
                bestSpeed = speed
                best = candidate
            }
            if (speed > 0) onOutput("测速 " + candidate.take(64) + " → " + rateLabel(speed) + "\n")
        }
        if (bestSpeed <= 0) return original
        onOutput("镜像可用，选最快源：" + best.take(64) + "…（下载后会按 sha256 校验，若提供）\n")
        return best
    }


    private fun rateLabel(bytesPerSec: Long): String = when {
        bytesPerSec >= 1024 * 1024 -> String.format(java.util.Locale.US, "%.1fMB/s", bytesPerSec / 1048576.0)
        bytesPerSec >= 1024 -> String.format(java.util.Locale.US, "%.0fKB/s", bytesPerSec / 1024.0)
        else -> bytesPerSec.toString() + "B/s"
    }

    /** 一次 web_fetch 的最终结果（含尝试过的源，便于把"试过哪些"告诉模型）。 */
    private sealed interface Fetched {
        data class Ok(
            val usedUrl: String,
            val body: String,
            val attempts: List<Pair<String, String>>,
        ) : Fetched

        data class Failed(val attempts: List<Pair<String, String>>) : Fetched
    }

    /**
     * 短超时 + 换源抓取（用户要求：别在一个链接上死磕）：
     * - 官方源优先；失败后按 alt_urls → 已知镜像/等价域名 → Jina 兜底逐个试；
     * - 同一个链接最多试一次（除非没有别的源可试，才允许重试 1 次）；
     * - 每次最多 10s，整轮最多 4 个源，坏站点拖不住任务。
     */
    private suspend fun fetchWithFallback(primary: String, alts: List<String>): Fetched {
        val candidates = (listOf(primary) + alts + fetchMirrorCandidates(primary))
            .filter { it.startsWith("http") }
            .distinct()
            .take(FETCH_MAX_SOURCES)
        // 只有主源可试（没有镜像）时，才允许对同一链接再试一次——"没得选"的兜底
        val plan = if (candidates.size <= 1) listOf(primary, primary) else candidates
        val attempts = mutableListOf<Pair<String, String>>()
        for (candidate in plan) {
            // 2026-10-28 放松：不再做 SSRF/私网校验，直接抓；失败原因用真实网络错误
            val body = runCatching { get(candidate, fetchClient) }.getOrElse { e ->
                attempts += candidate to (e.message ?: e.javaClass.simpleName)
                null
            }
            if (body != null) return Fetched.Ok(candidate, body, attempts.toList())
        }
        return Fetched.Failed(attempts.toList())
    }

    private suspend fun get(url: String, httpClient: OkHttpClient = client): String = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).header("User-Agent", UA).build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("HTTP " + response.code)
            val body = response.body ?: throw IllegalStateException("空响应")
            // ⚠️ 不能写 body.bytes()：那是**先把整个响应读进内存**、之后才检查大小，
            // 一个 100MB 的响应会在检查之前就把 App 拖爆（MAX_BYTES 形同虚设）。
            // 正确做法：先看 Content-Length 快速拒绝，再**边读边计数**、超限立刻断。
            val declared = body.contentLength()
            if (declared > MAX_BYTES) {
                throw IllegalStateException("页面过大（>512KB，声明 " + (declared / 1024) + "KB）")
            }
            val bytes = readCapped(body.byteStream(), MAX_BYTES)
            // 不能用 bytes.toString(UTF_8)：GBK/GB2312 的中文站会整页乱码。
            // 三层识别：HTTP 头 → HTML meta → 字节合法性回退（见 HtmlCharset）。
            HtmlCharset.decode(bytes, response.header("Content-Type"))
        }
    }

    private fun urlEncode(s: String): String =
        java.net.URLEncoder.encode(s, "UTF-8")

    /**
     * 边读边计数，超过 [max] 就抛错——**绝不把整个响应读进内存**。
     *
     * 纯函数（不碰网络），可单测。原来用 `body.bytes()` 先全量读入再判大小，
     * MAX_BYTES 等于没设：一个超大响应会先在内存里落地。
     */
    internal fun readCapped(input: java.io.InputStream, max: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        input.use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                total += n
                if (total > max) {
                    throw IllegalStateException("页面过大（>512KB，读到 " + (total / 1024) + "KB 时中断）")
                }
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }
}

/**
 * web_fetch 的备用源猜测（纯函数，可单测；官方优先，失败才用）：
 * 1) 已知国内可达的等价域名（Android 官方文档 → google.cn 系）；
 * 2) GitHub 直连 → jsDelivr / ghproxy 镜像；
 * 3) 通用兜底：Jina Reader（把网页转成正文；国内时通时不通，交给短超时）。
 */
internal fun fetchMirrorCandidates(url: String): List<String> = buildList {
    val u = runCatching { java.net.URI(url) }.getOrNull() ?: return@buildList
    val scheme = u.scheme ?: return@buildList
    val host = u.host ?: return@buildList
    val path = u.rawPath.orEmpty() + (u.rawQuery?.takeIf { it.isNotBlank() }?.let { "?$it" } ?: "")
    when {
        host == "developer.android.com" -> add("https://developer.android.google.cn$path")
        host == "support.google.com" -> add("https://support.google.cn$path")
        host == "source.android.com" -> add("https://source.android.google.cn$path")

        host == "raw.githubusercontent.com" -> {
            Regex("raw\\.githubusercontent\\.com/([^/]+)/([^/]+)/([^/]+)/(.*)").find(url)?.let { m ->
                add(
                    "https://cdn.jsdelivr.net/gh/" + m.groupValues[1] + "/" + m.groupValues[2] +
                        "@" + m.groupValues[3] + "/" + m.groupValues[4],
                )
            }
            mirrorPrefixes()
                .forEach { add(it + url) }
        }

        host == "github.com" || host.endsWith(".github.com") -> {
            mirrorPrefixes()
                .forEach { add(it + url) }
        }
    }
    if (host != "r.jina.ai" && !host.endsWith("google.cn")) {
        add("https://r.jina.ai/" + url)
    }
}

/**
 * 解析 download_file 的 alt_urls：逗号/换行/分号/空白分隔，只保留 http(s)，去重保序。
 * 用户要求：慢就换快源，模型可以一次给多个候选（官方/镜像/GitHub 加速）。
 */
internal fun parseAltUrls(raw: String?): List<String> =
    raw.orEmpty()
        .split('\n', ',', ';', ' ', '\t')
        .map { it.trim() }
        .filter { it.startsWith("http://") || it.startsWith("https://") }
        .distinct()
