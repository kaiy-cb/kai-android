package com.mobileagent.tools.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.mobileagent.data.repo.KaiHome
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.RunContextHolder
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.WorkspaceHolder
import com.mobileagent.tools.int
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/**
 * 本地 HTML 预览的**纯逻辑**部分（路径解析 / 参数钳制 / 输出命名），与 WebView 解耦，便于单测。
 *
 * 背景（审计 P0-5）：UI/前端任务要求"截图验收"，但 `file://` 不能直接塞给浏览器、早期
 * `127.0.0.1` 又曾被 URL 守卫误拦（2026-10-28 已放松）—— preview_html 用内置 WebView
 * **离屏**把工作区里的 HTML 画成 PNG，不联网、不弹窗、不依赖任何外部服务。
 */
object PreviewHtml {

    /** 允许预览的扩展名（本地 HTML，仅此两类）。 */
    private val ALLOWED_EXTENSIONS = listOf("html", "htm")

    /** HTML 读取上限：再大就不是"本地页面预览"了，读进内存也容易把 WebView 拖死。 */
    const val MAX_HTML_BYTES = 4 * 1024 * 1024L

    /** 渲染视口（像素）。 */
    data class Viewport(
        val width: Int,
        val height: Int,
        /** 输出图片缩放百分比（100 = 原尺寸；compileSdk 36 已移除 WebSettings.setInitialScale，改为位图缩放）。 */
        val scalePct: Int,
    )

    /**
     * 把工具参数里的路径解析成绝对路径（与 ShellTools.resolvePath 同口径，纯函数）：
     * 绝对路径原样；`~` = KAI 家目录；相对路径拼到工作区（没有工作区时拼 KAI 家目录）。
     */
    fun resolveInput(raw: String?, workspace: String?, kaiBase: String): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed == "." || trimmed == "./") return workspace ?: kaiBase
        if (trimmed.startsWith("/")) return trimmed
        if (trimmed.startsWith("~")) return kaiBase.trimEnd('/') + trimmed.removePrefix("~")
        val base = (workspace ?: kaiBase).trimEnd('/')
        return "$base/$trimmed"
    }

    /** 目标文件能否预览；不能则返回给模型看的错误说明（纯逻辑，可单测）。 */
    fun checkInput(file: File): String? {
        if (!file.exists()) return "文件不存在：${file.absolutePath}"
        if (!file.isFile) return "不是普通文件：${file.absolutePath}"
        val ext = file.name.substringAfterLast('.', "").lowercase()
        if (ext.isBlank()) {
            return "不是 HTML 文件（缺少扩展名）：${file.name}。这个工具只预览本地 .html/.htm 页面。"
        }
        if (ext !in ALLOWED_EXTENSIONS) {
            return "只支持预览 .html/.htm（收到 .$ext）：${file.absolutePath}"
        }
        if (file.length() > MAX_HTML_BYTES) {
            return "HTML 太大（${file.length()} 字节，上限 $MAX_HTML_BYTES）：请精简页面或先裁剪后再预览。"
        }
        return null
    }

    /** 视口参数钳制（纯函数）：非法/过大输入一律收敛到安全范围，避免一张图吃掉几百 MB。 */
    fun viewportOf(width: Int?, height: Int?, scalePct: Int?): Viewport = Viewport(
        // R2-P1：上限收紧（1440×2560×100% ≈ 14.7MB ARGB），旧值 2160×4096×200% ≈ 141MB 会 OOM
        width = (width ?: 1080).coerceIn(320, 1440),
        height = (height ?: 1920).coerceIn(320, 2560),
        scalePct = (scalePct ?: 100).coerceIn(25, 100),
    )

    /**
     * R2-P1：预览只允许**工作区 / KAI 家目录**内的文件（canonical 路径前缀校验）。
     *
     * 纯逻辑：根目录或目标不可 canonical（不存在/无权限）时按不安全处理（false）。
     */
    fun isWithinRoot(root: String?, path: File): Boolean {
        val rootCanon = root?.takeIf { it.isNotBlank() }
            ?.let { runCatching { File(it).canonicalPath }.getOrNull() }
            ?: return false
        val pathCanon = runCatching { path.canonicalPath }.getOrNull() ?: return false
        val prefix = if (rootCanon.endsWith(File.separator)) rootCanon else rootCanon + File.separator
        return pathCanon == rootCanon || pathCanon.startsWith(prefix)
    }

    /**
     * 渲染不可用时的**静态检查**（2026-11-08 真机 WebView 超时兜底）：
     * 不改结果语义——明确告诉模型"没渲染成功，只做了静态检查"，不许当截图证据用。
     */
    data class StaticCheck(val ok: Boolean, val findings: List<String>)

    fun staticCheck(html: String): StaticCheck {
        val lower = html.lowercase()
        val findings = ArrayList<String>()
        val hasHtml = lower.contains("<html") && lower.contains("</html>")
        val hasBody = lower.contains("<body") && lower.contains("</body>")
        if (!hasHtml) findings += "缺少完整 <html>…</html> 结构"
        if (!hasBody) findings += "缺少完整 <body>…</body> 结构"
        if (lower.contains("http://") || lower.contains("https://")) {
            findings += "页面引用了外部 http(s) 资源（离屏渲染会拒绝联网，页面应自包含）"
        }
        val scriptCount = Regex("<script\\b", RegexOption.IGNORE_CASE).findAll(html).count()
        if (scriptCount > 0) findings += "包含 $scriptCount 个 <script>（预览默认禁用 JS，交互不会生效）"
        val ok = hasHtml && hasBody
        return StaticCheck(ok = ok, findings = findings)
    }

    /** PNG 输出文件：放在会话目录下，名字带会话 id 与时间戳，避免互相覆盖（纯函数，可单测）。 */
    fun outputFile(sessionDir: File, conversationId: Long?, nowMs: Long): File {
        val conv = conversationId?.toString() ?: "default"
        return File(sessionDir, "preview-$conv-$nowMs.png")
    }
}

/**
 * 本地 HTML 离屏渲染成 PNG（审计 P0-5 的"产物预览"最小闭环）。
 *
 * 行为约定：
 * - **只读本地文件**：参数 `path` 必须是工作区（或 KAI 家目录）里的 `.html/.htm`；
 * - **完全不联网**：`blockNetworkLoads = true`，CDN/字体/接口请求会被直接拒绝（页面要自包含）；
 * - 渲染在**内置 WebView** 里离屏完成（不弹 Activity、不抢焦点），PNG 落到**会话目录**；
 * - 返回 PNG 绝对路径，可直接写进回答给用户看，也可作为 UI 验收证据。
 *
 * WebView 离屏渲染无法在 Robolectric 单测里真实执行，因此纯逻辑都抽在 [PreviewHtml] 里单测，
 * 这里只做"读文件 → WebView 画一帧 → 存 PNG"。
 */
@Singleton
class PreviewHtmlTool @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: com.mobileagent.execution.ShellExecutor,
) : AgentTool {

    override val name = "preview_html"

    override val description =
        "把本地 HTML 渲染成 PNG 图片。"
    override val parameters = schemaObject(
        properties = mapOf(
            "path" to prop("string"),
            "width" to prop("integer"),
            "height" to prop("integer"),
            "scale" to prop("integer"),
        ),
        required = listOf("path"),
    )

    /**
     * 只读本地 HTML → 渲染 → 存图。脚本/文件/网络全关，渲染在离屏 WebView 内完成。
     * 风险从 HIGH 降为 MEDIUM（2026-10-27 用户反馈"安全风控太多，做啥都卡"）：
     * AUTO 档不再弹审批卡；ASK 档仍会问一次。
     */
    override val risk = ToolRisk.MEDIUM

    override suspend fun execute(args: JsonObject): ToolResult {
        val rawPath = args.str("path")
        val workspace = WorkspaceHolder.workspace
        val kaiBase = KaiHome.base(context).absolutePath
        val resolved = PreviewHtml.resolveInput(
            raw = rawPath,
            workspace = workspace,
            kaiBase = kaiBase,
        ) ?: return ToolResult.error("缺少 path 参数（本地 HTML 路径，如 index.html）")
        val htmlFile = File(resolved)
        PreviewHtml.checkInput(htmlFile)?.let { return ToolResult.error(it) }
        // R2-P1：只允许工作区 / KAI 家目录内的文件（canonical 前缀校验，防绝对路径越界）
        if (!PreviewHtml.isWithinRoot(workspace, htmlFile) && !PreviewHtml.isWithinRoot(kaiBase, htmlFile)) {
            return ToolResult.error(
                "安全限制：preview_html 只允许预览**工作区或 KAI 家目录**里的本地 HTML；" +
                    "当前路径不在允许范围内：${htmlFile.absolutePath}。请把页面写到工作区后再预览。",
            )
        }

        val viewport = PreviewHtml.viewportOf(
            width = args.int("width"),
            height = args.int("height"),
            scalePct = args.int("scale"),
        )

        // 会话目录：与"任务产物"放在一起，用户/后续工具都找得到；不可写时退回 App 缓存目录
        val now = System.currentTimeMillis()
        val conversationId = RunContextHolder.conversationId
        val sessionDir = runCatching { KaiHome.sessionDir(context, conversationId) }.getOrNull()
        val outFile = PreviewHtml.outputFile(
            sessionDir = sessionDir?.takeIf { it.isDirectory } ?: context.cacheDir,
            conversationId = conversationId,
            nowMs = now,
        )

        // 2026-11-08 真机根因：模型用 root 写出的 HTML 属主是 root/600，App 进程读不了 →
        // 离屏 WebView 拿不到内容，表现为"超时"，之前的静态检查也被误判为"结构不完整"。
        // 现在先由 App 进程读一次；读不到就明确报权限问题，别让模型反复试渲染。
        // 直读失败时走 root cat（与 read_file 的 root 兜底同思路）：
        // /storage/emulated 的 FUSE 可能忽略 chmod，root 写出的文件 App 仍读不到，但不影响 root 读。
        val directHtml = runCatching { htmlFile.readText() }.getOrNull()
        val html = directHtml ?: runCatching {
            shell.exec("cat " + shellQuote(htmlFile.absolutePath), asRoot = true, timeoutMs = 10_000).stdout
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return ToolResult.error(
            "文件不可读：App 直读与 root 读取都失败（路径：${htmlFile.absolutePath}）。\n" +
                "请确认文件存在且是普通文件；必要时用 write_file 重写后再预览。",
        )
        // 第二层保险：即使主线程 Handler 因 ROM 异常没触发，也绝不让工具无限挂起。
        val bitmap = withTimeoutOrNull(RENDER_TIMEOUT_MS + 5_000) {
            renderOffscreen(htmlFile, html, viewport)
        } ?: run {
            // 2026-11-08 真机：WebView 两入口都超时（系统 WebView 正常但 App 内离屏渲染不可用）。
            // 不再让模型反复重试烧 token：做静态检查并**明确标注渲染失败**，任务继续收口。
            val check = PreviewHtml.staticCheck(html)
            val verdict = if (check.ok) "静态结构完整" else "静态结构不完整"
            return ToolResult.ok(
                buildString {
                    append("渲染不可用：WebView 没能在 ").append(RENDER_TIMEOUT_MS).append("ms 内画出页面。\n")
                    append("已改做静态检查（").append(verdict).append("）：\n")
                    if (check.findings.isEmpty()) append("- 未发现明显问题（结构/资源/脚本检查）\n")
                    else check.findings.forEach { append("- ").append(it).append('\n') }
                    append("文件：").append(htmlFile.absolutePath).append('\n')
                    append("注意：这是静态检查，不是截图验收；请如实告诉用户「渲染/截图验收不可用」并给出静态结论。\n")
                    append("不要再尝试 browser_open/file:// 或其它渲染工具（在本机同样会超时）；现在直接交付最终答复：文件路径 + 静态检查结论 + 明确说明截图验收不可用。")
                },
            )
        }
        // 2026-11-08 真机：/storage/emulated/0/KAI 可能不可写（会话目录创建失败/权限），
        // 保存失败时回退到 App 缓存目录（一定能写），并在结果里如实说明位置。
        val candidates = listOfNotNull(
            outFile.takeIf { it.parentFile?.let { p -> runCatching { p.mkdirs() || p.isDirectory }.getOrDefault(false) } == true },
            File(context.cacheDir, outFile.name),
        ).distinctBy { it.absolutePath }
        var savedFile: File? = null
        for (candidate in candidates) {
            val ok = runCatching {
                candidate.parentFile?.mkdirs()
                FileOutputStream(candidate).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                candidate.isFile && candidate.length() > 0
            }.getOrDefault(false)
            if (ok) { savedFile = candidate; break }
        }
        bitmap.recycle()
        val finalFile = savedFile ?: return ToolResult.error(
            "PNG 保存失败（会话目录与缓存目录都不可写）：${outFile.absolutePath}",
        )
        val cacheFallback = finalFile != outFile

        return ToolResult.ok(
            buildString {
                append("已离屏渲染本地 HTML：").append(htmlFile.absolutePath).append('\n')
                append("PNG：").append(finalFile.absolutePath).append('\n')
                append("视口：").append(viewport.width).append('x').append(viewport.height)
                append("（scale ").append(viewport.scalePct).append("%）")
                append(if (cacheFallback) "；会话目录不可写，已存到 App 缓存目录（用户仍可让\"打开\"预览）\n" else "；不联网、未打开任何窗口。\n")
                append("下一步：把 PNG 路径直接写进回答给用户看（或作为 UI 验收证据）；")
                append("页面若明显不对，可改 HTML 后再次 preview_html 对比。")
            },
        )
    }

    /**
     * 离屏渲染：在**主线程**创建 WebView（WebView 要求 Looper），等 onPageFinished 后画一帧。
     * 失败/超时返回 null（调用方给明确诊断，而不是抛异常）。
     */
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun renderOffscreen(
        htmlFile: File,
        html: String,
        vp: PreviewHtml.Viewport,
    ): Bitmap? =
        withContext(Dispatchers.Main) {
            val webView = WebView(context)
            android.util.Log.i("PreviewHtml", "create WebView ok; ctx=" + context.javaClass.simpleName)
            try {
                webView.settings.apply {
                    // R2-P1：预览页来自"模型生成的本地 HTML"，一律不执行脚本、不读本地文件。
                    // 页面必须自包含（内联样式/数据 URI）；关掉 JS 也堵住"页面里藏指令/外联"的面。
                    javaScriptEnabled = false
                    domStorageEnabled = false
                    allowFileAccess = false
                    allowContentAccess = false
                    // 双保险（不同 WebView/ROM 默认值不一致；均已废弃但仍有生效版本）
                    allowFileAccessFromFileURLs = false
                    allowUniversalAccessFromFileURLs = false
                    // "不需要网络"的硬保证：外部资源直接拒绝，页面必须自包含
                    blockNetworkLoads = true
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    // 注意：compileSdk 36 已移除 WebSettings.setInitialScale，缩放改为渲染后按比例缩放位图
                    // （见 drawToBitmap 的 scalePct 处理）。
                    builtInZoomControls = false
                    displayZoomControls = false
                }
                // 离屏必须走软件层：硬件层依赖真实 window/surface，detached WebView 会画成空白
                webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                webView.measure(
                    View.MeasureSpec.makeMeasureSpec(vp.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(vp.height, View.MeasureSpec.EXACTLY),
                )
                webView.layout(0, 0, vp.width, vp.height)

                suspendCancellableCoroutine<Bitmap?> { cont ->
                    var settled = false
                    val finish: (Bitmap?) -> Unit = { bmp ->
                        if (!settled) {
                            settled = true
                            if (cont.isActive) cont.resume(bmp)
                        }
                    }
                    // 2026-10-27 真机事故：离屏 WebView 从未 attach 到窗口，`webView.postDelayed`
                    // 会进 View 的"未 attach 队列"，永远不会执行 —— 超时和 onPageFinished 的
                    // postDelayed 都可能永不触发，preview_html 于是无限挂起（实测 267s+ 没返回）。
                    // 超时/收尾必须用**主线程 Handler**，不能依赖 View.postDelayed。
                    val main = android.os.Handler(android.os.Looper.getMainLooper())
                    val timeoutRunnable = Runnable {
                        android.util.Log.w("PreviewHtml", "render timeout " + RENDER_TIMEOUT_MS + "ms; contentHeight=" + webView.contentHeight)
                        finish(null)
                    }
                    main.postDelayed(timeoutRunnable, RENDER_TIMEOUT_MS)
                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            android.util.Log.i("PreviewHtml", "onPageFinished url=" + url + " progress=" + webView.progress)
                            // 留一帧给字体/布局（否则偶发只画到一半）
                            main.postDelayed({ finish(drawToBitmap(webView, vp)) }, SETTLE_MS)
                        }
                    }
                    cont.invokeOnCancellation {
                        main.removeCallbacks(timeoutRunnable)
                        runCatching { webView.stopLoading() }
                        runCatching { webView.destroy() }
                    }
                    // 用 loadDataWithBaseURL 而不是 loadUrl("file://…")：前者只要 App 能读文件就一定能渲染，
                    // 后者受 WebView 的 file URL 策略限制（真机/不同 ROM 行为不一致）。相对资源仍按目录解析。
                    val baseUrl = runCatching { htmlFile.parentFile?.toURI()?.toString() }.getOrNull()
                        ?.trimEnd('/')?.plus("/") ?: "file:///"
                    android.util.Log.i("PreviewHtml", "loading html len=" + html.length + " base=" + baseUrl)
                webView.loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", null)
                }
            } finally {
                runCatching { webView.stopLoading() }
                runCatching { webView.destroy() }
            }
        }

    /** 把已加载的 WebView 画进 Bitmap（白底，避免透明 PNG 在聊天页里看不清）。 */
    private fun drawToBitmap(webView: WebView, vp: PreviewHtml.Viewport): Bitmap? =
        runCatching {
            webView.measure(
                View.MeasureSpec.makeMeasureSpec(vp.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(vp.height, View.MeasureSpec.EXACTLY),
            )
            webView.layout(0, 0, vp.width, vp.height)
            // contentHeight <= 0 说明 WebView 根本没完成布局（空白页/加载失败），别存一张纯白图冒充验收
            android.util.Log.i("PreviewHtml", "draw: contentHeight=" + webView.contentHeight + " progress=" + webView.progress)
            if (webView.contentHeight <= 0) return@runCatching null
            val bitmap = Bitmap.createBitmap(vp.width, vp.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            webView.draw(canvas)
            scaleBitmap(bitmap, vp.scalePct)
        }.getOrNull()

    /** 按百分比缩放输出图（compileSdk 36 移除了 WebSettings.setInitialScale，用位图缩放实现同一个参数）。 */
    private fun scaleBitmap(bitmap: Bitmap, scalePct: Int): Bitmap {
        if (scalePct == 100) return bitmap
        val w = (bitmap.width.toLong() * scalePct / 100).toInt().coerceAtLeast(1)
        val h = (bitmap.height.toLong() * scalePct / 100).toInt().coerceAtLeast(1)
        val scaled = runCatching { Bitmap.createScaledBitmap(bitmap, w, h, true) }.getOrNull() ?: return bitmap
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private companion object {
        /** 页面完成后再等一帧（布局/字体）再截。 */
        const val SETTLE_MS = 250L

        /** 整个渲染的超时（含加载 + 绘制）。 */
        // 2026-11-08 真机：首次渲染 WebView 初始化+布局在低端机可能 >10s（网页任务实测超时），
        // 放宽到 20s；外层再留 5s 收尾。仍失败就提示改用 browser 兜底。
        const val RENDER_TIMEOUT_MS = 20_000L
    }
}
