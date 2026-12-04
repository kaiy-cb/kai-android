package com.mobileagent.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * 内置浏览器会话（单例）：模型工具与界面共用一个 WebView。
 *
 * 为什么需要它（对标 Cline/OpenHands 的 browser 工具）：手机上有大量"只有网页版、
 * 没有开放 API"的服务；`web_fetch` 只能拿静态 HTML，登录、翻页、填表、点按钮都做不了。
 * 内置浏览器让 Agent 在**自己可控的 WebView** 里操作网页，用户能看见并随时接管。
 *
 * 线程模型：WebView 只能在主线程创建/使用；工具跑在 IO 协程，所以所有操作
 * 都切主线程，并用 CompletableDeferred 把异步回调（页面加载完成 / JS 结果）桥接回协程。
 *
 * 界面在 [BrowserActivity]；它 attach/detach 唯一的 WebView。会话没打开时，
 * [ensureOpen] 负责把界面拉起来（App 在前台时可用；后台启动受限时返回明确错误）。
 */
@SuppressLint("StaticFieldLeak")
object BrowserSession {

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var webView: WebView? = null

    /** 页面加载完成的等待者（每次 loadUrl 前换新）。 */
    private val loadWaiters = ConcurrentHashMap.newKeySet<CompletableDeferred<Boolean>>()

    /** 当前页面是否已完成一次加载（截图/快照前用它判断"要不要等"）。 */
    @Volatile
    private var pageReady: Boolean = false

    /** 最近一次加载失败/超时的可读原因（工具层直接透出给模型）。 */
    @Volatile
    private var lastLoadError: String? = null

    // ────────────────────────────────────────────────────────────────────────
    // 可读诊断（2026-10-29）：控制台 / 网络失败
    //
    // 为什么要有：验收不能只靠截图。页面"看起来正常"但 console 有报错、某个 CSS/JS
    // 404 了、接口 500 了 —— 这些都是**确定性**证据，比让模型看图片准得多，也便宜得多。
    // 缓冲区按页保留、有上限（防止长会话把内存和上下文撑爆）。
    // ────────────────────────────────────────────────────────────────────────
    private val diagLock = Any()
    private val consoleBuffer = ArrayDeque<ConsoleEntry>()
    private val networkBuffer = ArrayDeque<NetworkError>()

    /** 打开新页面前清空上一页的诊断（否则会把旧页错误算到新页头上）。 */
    fun resetDiagnostics() {
        synchronized(diagLock) {
            consoleBuffer.clear()
            networkBuffer.clear()
        }
    }

    /** Activity 的 WebChromeClient.onConsoleMessage 回调。 */
    fun recordConsole(level: String?, message: String?, source: String? = null, line: Int = 0) {
        val msg = message?.trim().orEmpty()
        if (msg.isEmpty()) return
        val entry = ConsoleEntry(
            level = level?.trim()?.lowercase()?.ifBlank { "log" } ?: "log",
            message = msg,
            source = source.orEmpty(),
            line = line,
        )
        synchronized(diagLock) {
            if (consoleBuffer.size >= MAX_DIAGNOSTICS) consoleBuffer.removeFirst()
            consoleBuffer.addLast(entry)
        }
        refreshUiState()
    }

    /** Activity 的 WebViewClient.onReceivedHttpError 回调（子资源 4xx/5xx 都会走这里）。 */
    fun recordHttpError(url: String?, statusCode: Int) {
        val u = url?.trim().orEmpty()
        if (u.isEmpty() || statusCode < 400) return
        synchronized(diagLock) {
            if (networkBuffer.size >= MAX_DIAGNOSTICS) networkBuffer.removeFirst()
            networkBuffer.addLast(NetworkError(url = u, status = statusCode, kind = "http"))
        }
        refreshUiState()
    }

    /** 资源级加载失败（断网/CORS/被拦截），没有 HTTP 状态码。 */
    fun recordResourceError(url: String?, description: String? = null) {
        val u = url?.trim().orEmpty()
        if (u.isEmpty()) return
        synchronized(diagLock) {
            if (networkBuffer.size >= MAX_DIAGNOSTICS) networkBuffer.removeFirst()
            networkBuffer.addLast(
                NetworkError(url = u, status = 0, kind = description?.take(40)?.ifBlank { "resource" } ?: "resource"),
            )
        }
        refreshUiState()
    }

    fun consoleEntries(): List<ConsoleEntry> = synchronized(diagLock) { consoleBuffer.toList() }

    fun consoleErrors(): List<ConsoleEntry> = consoleEntries().filter { it.isError }

    fun networkErrors(): List<NetworkError> = synchronized(diagLock) { networkBuffer.toList() }

    data class PageResult(val url: String, val title: String)

    /** 由 BrowserActivity 在创建/销毁时调用。 */
    fun attach(view: WebView) {
        webView = view
        pageReady = false
        lastLoadError = null
    }

    fun detach(view: WebView) {
        if (webView === view) {
            webView = null
            pageReady = false
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    // 聊天内联动预览（2026-10-29 用户需求：看网页不要跳转全屏）
    //
    // 之前 WebView 只活在 BrowserActivity 里：工具一 open 就必须 startActivity，用户正在
    // 聊天时会被整屏切走。现在 WebView 由本单例持有，可挂到两个宿主上：
    //   ① 聊天里的内联预览卡（ChatScreen 的 AndroidView 容器）
    //   ② 全屏 BrowserActivity（点「全屏」时把同一个 WebView 移过去）
    // 两个宿主切换期间页面不重新加载。
    // ────────────────────────────────────────────────────────────────────────

    /** 给 Compose 看的浏览器状态（聊天预览卡）。 */
    data class UiState(
        val open: Boolean = false,
        val title: String = "",
        val url: String = "",
        val loading: Boolean = false,
        val loadError: String? = null,
        val consoleErrorCount: Int = 0,
        val networkErrorCount: Int = 0,
        val fullscreen: Boolean = false,
        /** 预览会话归属的会话 id（0 = 未知/旧行为）。多会话并行时卡片据此过滤。 */
        val ownerConversationId: Long = 0L,
        /**
         * 页面宽高比（内容高度 / 视口宽度）。聊天预览卡按它撑高，**竖屏长页不再只露顶部一条**。
         * 1.6 = 兜底（无数据时按普通 16:10 显示）。
         */
        val pageAspectRatio: Float = 1.6f,
        /**
         * 状态版本号：每次刷新 +1。作用：UiState 是 data class，字段都一样时 StateFlow 会去重，
         * 聊天卡不会重组 → AndroidView.update 不跑 → 全屏返回后 WebView 没人重新挂载（白屏）。
         * 递增版本号保证每次"宿主变化"都能触发一次卡片重组/重挂。
         */
        val revision: Int = 0,
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /** 全屏宿主（BrowserActivity）活着时为 true：聊天卡片让位，不再抢 WebView。 */
    @Volatile
    var fullscreenActive: Boolean = false
        private set

    /**
     * 2026-10-30：当前前台 Activity（App 生命周期回调维护）。
     * 浏览器截图用 PixelCopy，需要宿主 Window；WebView 是 Application context 创建的单例，
     * 从 view.context 反查不到 Activity，所以在这里记一份弱引用。
     */
    private var hostActivityRef: java.lang.ref.WeakReference<android.app.Activity>? = null

    fun setHostActivity(activity: android.app.Activity?) {
        hostActivityRef = activity?.let { java.lang.ref.WeakReference(it) }
    }

    fun clearHostActivity(activity: android.app.Activity) {
        if (hostActivityRef?.get() === activity) hostActivityRef = null
    }

    /**
     * 预览会话归属的会话 id（2026-10-30 修：多会话并行的串台/误关）。
     * 0 = 未知（旧行为：任何会话都显示、任务结束一律关闭）。
     */
    @Volatile
    var ownerConversationId: Long = 0L
        private set

    /** 页面宽高比（内容高/视口宽），由 onPageFinished 里的 JS 量出来，供预览卡算高度。 */
    @Volatile
    private var pageAspectRatio: Float = 1.6f

    fun setFullscreenActive(active: Boolean) {
        fullscreenActive = active
        refreshUiState()
    }

    /** 全屏 Activity 的界面回调（地址栏/标题/进度条）；聊天卡不需要。 */
    interface HostCallbacks {
        fun onTitle(title: String)
        fun onUrl(url: String)
        fun onProgress(progress: Int)
    }

    @Volatile
    private var hostCallbacks: HostCallbacks? = null

    fun setHostCallbacks(callbacks: HostCallbacks?) {
        hostCallbacks = callbacks
    }

    /** 当前 WebView 挂载的容器（聊天卡或全屏 Activity 的容器）。 */
    private var hostContainer: ViewGroup? = null

    /**
     * 隐藏宿主（2026-10-31 真机审计）：用户离开聊天页后，内联预览卡会被回收，WebView 失去父容器 →
     * 尺寸 0x0，截图/布局探针必然失败。现在把 WebView 挂到 Activity content 的**最底层**（被不透明
     * 界面盖住，用户看不见；alpha=0.01 保证 HWUI 继续绘制），这样浏览器工具在任意页面都能截图/探针。
     * 画布/WebGL 仍可能截不到（软件 draw 的限制），但静态页面已足够。
     */
    private var hiddenHost: android.widget.FrameLayout? = null

    /** WebView 当前是否挂在隐藏宿主上（截图据此跳过 PixelCopy，改软件绘制）。 */
    @Volatile
    var hiddenHostActive: Boolean = false
        private set

    /** 唯一 WebView（工具层/全屏/聊天卡共用）。 */
    fun hostOrNull(): WebView? = webView

    /** 调试用：宿主/隐藏宿主状态（DebugReceiver 读取，真机排查白屏/截图失败）。 */
    fun debugHostState(): String = buildString {
        append("hiddenHostActive=").append(hiddenHostActive)
        append(" hiddenHost=").append(hiddenHost != null)
        val v = webView
        append(" view=").append(
            if (v == null) "null"
            else v.width.toString() + "x" + v.height + " attached=" + v.isAttachedToWindow +
                " parent=" + (v.parent?.javaClass?.simpleName ?: "null"),
        )
        append(" activity=").append(hostActivityRef?.get()?.javaClass?.simpleName ?: "null")
        append(" container=").append(hostContainer?.javaClass?.simpleName ?: "null")
        append(" fullscreen=").append(fullscreenActive)
        append(" laidOut=").append(isHostLaidOut())
    }

    /**
     * 预览宿主是否已挂载并完成布局（聊天内联卡 / 全屏 Activity）。
     *
     * 2026-10-31 真机测试：用户切到设置页等其它页面时，聊天页不在组合树里 → 内联预览卡不存在
     * → WebView 没有父容器、尺寸 0x0。此时 DOM/JS（snapshot/probe 的文本部分）仍可用，
     * 但**截图与尺寸类指标必然失败**；工具层据此给明确原因，避免模型反复重试截图。
     */
    fun isHostLaidOut(): Boolean {
        val view = webView ?: return false
        return view.isAttachedToWindow && view.width > 0 && view.height > 0
    }

    /**
     * 等宿主完成挂载/布局（最多 timeoutMs）。用于"刚打开预览卡、对话框正在组合"的瞬时窗口，
     * 避免把"还没挂上"误判成"用户不在聊天页"。
     */
    suspend fun awaitHostLaidOut(timeoutMs: Long = 1_200): Boolean {
        if (isHostLaidOut()) return true
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            kotlinx.coroutines.delay(100)
            if (isHostLaidOut()) return true
        }
        return isHostLaidOut()
    }

    /**
     * 创建/复用全局唯一的 WebView —— **不需要 Activity**（application context）。
     * 主线程安全、幂等。返回 null = 成功；非 null = 可读失败原因。
     */
    suspend fun ensureHostResult(context: Context): String? =
        withContext(Dispatchers.Main) { ensureHostNow(context) }

    /** 非挂起版本（Activity 的 onCreate 里已经在主线程，直接用这个）。 */
    fun ensureHostNow(context: Context): String? {
        // 记录归属会话：工具调用发生在某轮任务里时，预览卡只在该会话显示 / 只被该会话收尾关闭。
        com.mobileagent.tools.RunContextHolder.conversationId?.let { if (it > 0) ownerConversationId = it }
        if (webView != null) return null
        return runCatching {
            val view = WebView(context.applicationContext)
            configure(view)
            webView = view
            pageReady = false
            lastLoadError = null
            // 先挂隐藏宿主：这样即使聊天预览卡还没组合出来（或用户已切到别的页面），
            // 页面也有真实尺寸，截图/探针可用。卡片稍后挂载时会把它从隐藏宿主摘走。
            attachHiddenHost()
            refreshUiState()
            null
        }.getOrElse { t ->
            "内置浏览器初始化失败：" + (t.message ?: t.javaClass.simpleName)
        }
    }

    /** 把唯一 WebView 挂到容器里（聊天卡 / 全屏 Activity 共用）。已挂同一容器时是 no-op。 */
    fun attachToContainer(container: ViewGroup) {
        val view = webView ?: return
        if (view.parent === container) {
            hostContainer = container
            refreshUiState()
            return
        }
        // 首次挂载（从没被布局过，尺寸为 0）时，页面可能是在"无宿主"状态加载的，
        // Chromium 会停在 0x0 的旧画面上 —— 真机表现为首次打开卡片是空白。
        // 挂载后补一次重绘；仍空白则由 onPageFinished 后的下一次 uiState 刷新触发。
        val neverLaidOut = view.width == 0 || view.height == 0
        runCatching {
            (view.parent as? ViewGroup)?.removeView(view)
            container.removeAllViews()
            container.addView(
                view,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            hostContainer = container
            hiddenHostActive = false
            // 2026-10-30：全屏返回后 WebView 是"被 reparent 过的"，即使尺寸不为 0 也要强制重绘；
            // 旧代码只在首次挂载（0x0）时 invalidate → 返回聊天后卡片白屏。
            // 另外 Chromium 从全屏 Activity 交还后，需要 resume 渲染管线才会重新出帧。
            view.post {
                runCatching {
                    view.onResume()
                    view.resumeTimers()
                    view.requestLayout()
                    view.invalidate()
                }
            }
        }
        refreshUiState()
        // 只在"页面已经加载完但从未显示过"时补一次 reload（换取正确首帧；只发生一次）
        if (neverLaidOut && pageReady) {
            view.post {
                runCatching {
                    if (view.parent != null && !fullscreenActive) view.reload()
                }
            }
        }
    }

    /** 从当前容器摘下（页面保活，不销毁 WebView）；有 Activity 时转挂隐藏宿主，保住尺寸与渲染。 */
    fun detachFromWindow() {
        val view = webView ?: return
        runCatching { (view.parent as? ViewGroup)?.removeView(view) }
        hostContainer = null
        hiddenHostActive = false
        if (!fullscreenActive) runCatching { attachHiddenHost() }
        refreshUiState()
    }

    /**
     * 把 WebView 挂到当前 Activity content 的最底层（View 可见但被上层界面完全盖住）。
     * 返回 true = 已挂上；false = 没有 Activity/content（此时维持旧行为，工具层给可读原因）。
     * 只在主线程调用。
     */
    private fun attachHiddenHost(): Boolean {
        val view = webView ?: return false
        val activity = hostActivityRef?.get() ?: run {
            android.util.Log.w("KAI_BROWSER_HOST", "attach skipped: no activity")
            return false
        }
        val content = runCatching {
            activity.findViewById<ViewGroup>(android.R.id.content)
        }.getOrNull() ?: run {
            android.util.Log.w("KAI_BROWSER_HOST", "attach skipped: no content view")
            return false
        }
        // 注意：不能直接写 view.parent === hiddenHost —— 两者都为 null 时 Kotlin 的引用相等
        // 会返回 true（真机踩过：隐藏宿主没挂上却把 hiddenHostActive 置 true，截图继续失败）。
        val currentHost = hiddenHost
        if (currentHost != null && view.parent === currentHost) {
            hiddenHostActive = true
            return true
        }
        return runCatching {
            val host = hiddenHost ?: android.widget.FrameLayout(activity).also { h ->
                // alpha 不能是 0：HWUI 会整层跳过，WebView 就不再出帧；0.01 肉眼不可见，但仍在绘制。
                h.alpha = 0.01f
                h.isFocusable = false
                h.isClickable = false
                h.importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                hiddenHost = h
            }
            (view.parent as? ViewGroup)?.removeView(view)
            host.removeAllViews()
            if (host.parent == null) {
                content.addView(
                    host,
                    0,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
            host.addView(
                view,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            hiddenHostActive = true
            android.util.Log.d(
                "KAI_BROWSER_HOST",
                "attached hidden host: content=${content.javaClass.simpleName} host.parent=${host.parent != null} " +
                    "view.parent=${view.parent != null}",
            )
            view.post {
                runCatching {
                    view.onResume()
                    view.resumeTimers()
                    view.requestLayout()
                    view.invalidate()
                }
                android.util.Log.d(
                    "KAI_BROWSER_HOST",
                    "after layout: view=${view.width}x${view.height} attached=${view.isAttachedToWindow}",
                )
            }
            true
        }.getOrElse { t ->
            android.util.Log.w("KAI_BROWSER_HOST", "attach failed: " + t, t)
            false
        }
    }

    /** 打开全屏界面（聊天卡「全屏」按钮 / browser_open 的 fullscreen=true）。 */
    fun openFullscreen(context: Context) {
        runCatching {
            context.startActivity(
                Intent(context, BrowserActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    /** 关闭会话：销毁 WebView、清空预览、关掉全屏界面。下次 open 会重新创建。 */
    suspend fun close() {
        withContext(Dispatchers.Main) {
            runCatching { closeRequester?.invoke() }
            closeRequester = null
            hostCallbacks = null
            val view = webView
            runCatching { (view?.parent as? ViewGroup)?.removeView(view) }
            runCatching {
                view?.loadUrl("about:blank")
                view?.destroy()
            }
            runCatching {
                hiddenHost?.let { h -> (h.parent as? ViewGroup)?.removeView(h) }
            }
            hiddenHost = null
            hiddenHostActive = false
            webView = null
            pageReady = false
            lastLoadError = null
            hostContainer = null
            fullscreenActive = false
            ownerConversationId = 0L
            pageAspectRatio = 1.6f
            resetDiagnostics()
            _uiState.value = UiState()
        }
    }

    /**
     * 任务结束收尾：只关**本会话**的预览。
     * 多会话并行时统一按"最后一个收尾者"关会误关别的会话正在用的预览（真机踩过）。
     * owner=0（未知）时保持旧行为（关）。
     */
    suspend fun closeIfOwnedBy(conversationId: Long) {
        val owner = ownerConversationId
        if (owner == 0L || owner == conversationId) close()
    }

    /** 共享的 WebView 配置 + 回调（全屏/内联两个宿主行为一致）。 */
    private fun configure(view: WebView) {
        view.settings.javaScriptEnabled = true
        view.settings.domStorageEnabled = true
        // 2026-10-28 真机 A/B：自动档用 browser_open 打开本地生成的 HTML 被拒，
        // 用户要求内置浏览器能渲染/截图本地页面 → 允许 file:// 访问（仅浏览器内生效，
        // web_fetch 等网络工具仍走各自的校验）。
        view.settings.allowFileAccess = true
        view.settings.allowContentAccess = true
        view.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        view.settings.userAgentString = view.settings.userAgentString + " KAI/1.0"

        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                // 2026-10-28 放松：只有"非网页 scheme"（intent://、javascript:）不进 WebView；
                // http/https 一律放行（用户明确要求删掉网页风控）。
                val scheme = request.url.scheme?.lowercase()
                if (scheme != "http" && scheme != "https") {
                    runCatching {
                        android.widget.Toast.makeText(
                            v.context,
                            "这个链接不是网页，浏览器里打不开；可以复制到对应 App 打开",
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                    return true
                }
                return false
            }

            override fun onReceivedError(
                v: WebView,
                request: WebResourceRequest,
                error: android.webkit.WebResourceError,
            ) {
                super.onReceivedError(v, request, error)
                if (request.isForMainFrame) {
                    onPageError(error.description?.toString())
                } else {
                    recordResourceError(request.url?.toString(), error.description?.toString())
                }
            }

            override fun onReceivedHttpError(
                v: WebView,
                request: WebResourceRequest,
                errorResponse: android.webkit.WebResourceResponse,
            ) {
                super.onReceivedHttpError(v, request, errorResponse)
                recordHttpError(request.url?.toString(), errorResponse.statusCode)
            }

            override fun onPageFinished(v: WebView, url: String) {
                onPageFinished()
                runCatching {
                    hostCallbacks?.onTitle((v.title ?: "").take(120))
                    hostCallbacks?.onUrl(url)
                }
                refreshUiState()
                // 2026-10-30 用户反馈"竖屏页面预览只显示一小截"：量出页面内容高度/视口宽度，
                // 让聊天卡片按真实比例撑高（长页在卡片内可滚动，全屏仍可交互）。
                runCatching {
                    v.evaluateJavascript(
                        "(function(){try{var h=Math.max(document.documentElement.scrollHeight||0," +
                            "document.body?document.body.scrollHeight:0);" +
                            "var w=Math.max(1,window.innerWidth||document.documentElement.clientWidth||1);" +
                            "return h/w;}catch(e){return 0;}})()",
                    ) { raw ->
                        val ratio = raw?.trim('"')?.toFloatOrNull() ?: 0f
                        if (ratio > 0.5f) {
                            pageAspectRatio = ratio.coerceIn(0.5f, 8f)
                            refreshUiState()
                        }
                    }
                }
            }
        }

        view.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(v: WebView?, newProgress: Int) {
                runCatching { hostCallbacks?.onProgress(newProgress) }
                _uiState.value = _uiState.value.copy(loading = newProgress in 1..99)
            }

            /**
             * 2026-10-29：控制台消息入库。
             * 页面 console.error 是最便宜的"它坏了"证据：不用截图、不用猜、一句话定位。
             */
            override fun onConsoleMessage(msg: android.webkit.ConsoleMessage): Boolean {
                recordConsole(
                    level = msg.messageLevel()?.name,
                    message = msg.message(),
                    source = msg.sourceId(),
                    line = msg.lineNumber(),
                )
                return true
            }
        }
    }

    /** 把会话内部状态同步给 Compose 预览卡（任何回调之后调；非主线程自动转主线程）。 */
    private fun refreshUiState() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { refreshUiState() }
            return
        }
        val v = webView
        val cur = _uiState.value
        val title = runCatching { v?.title.orEmpty() }.getOrDefault("")
        val url = runCatching { v?.url.orEmpty() }.getOrDefault("")
        _uiState.value = UiState(
            open = v != null,
            title = title.ifBlank { cur.title },
            url = url.ifBlank { cur.url },
            loading = cur.loading,
            loadError = lastLoadError,
            consoleErrorCount = consoleErrors().size,
            networkErrorCount = networkErrors().size,
            fullscreen = fullscreenActive,
            ownerConversationId = ownerConversationId,
            pageAspectRatio = pageAspectRatio,
            revision = cur.revision + 1,
        )
    }

    @Volatile
    private var closeRequester: (() -> Unit)? = null

    /** Activity 注册"关闭界面"的动作（工具层拿不到 Activity 引用）。 */
    fun setCloseRequester(requester: (() -> Unit)?) {
        closeRequester = requester
    }

    /** 关闭浏览器（工具调用；没开时无副作用）。销毁 WebView + 关掉全屏界面 + 清预览。 */
    suspend fun requestClose() {
        close()
    }

    fun isOpen(): Boolean = webView != null

    /** Activity 的 WebViewClient 回调：页面加载完成。 */
    fun onPageFinished() {
        pageReady = true
        lastLoadError = null
        completeWaiters(true)
        refreshUiState()
    }

    /** Activity 的 WebViewClient 回调：主框架加载失败（onReceivedError）。 */
    fun onPageError(description: String?) {
        pageReady = false
        lastLoadError = description?.takeIf { it.isNotBlank() } ?: "页面加载失败（站点不可达或拒绝 WebView）"
        completeWaiters(false)
        refreshUiState()
    }

    private fun completeWaiters(ok: Boolean) {
        loadWaiters.toList().forEach { runCatching { it.complete(ok) } }
        loadWaiters.clear()
    }

    /** 最近一次加载失败原因（没失败过为 null）。 */
    fun loadErrorOrNull(): String? = lastLoadError

    /** 页面是否已经加载完成（截图/快照前判断）。 */
    fun isPageReady(): Boolean = webView != null && pageReady

    /**
     * **只能在主线程调用**（WebView 的线程约束）。调试/主线程 UI 用；协程里请用 [urlNow]。
     *
     * 2026-10-29 真机 bug：`accept_check` 在 IO 线程调了这个 → 抛
     * "A WebView method was called on thread 'Thread-67'"，整个验收工具直接崩。
     */
    fun currentUrl(): String? = webView?.url

    /** 任意线程安全地读当前 URL（内部切主线程）。协程/工具里一律用这个。 */
    suspend fun urlNow(): String? = withContext(Dispatchers.Main) { webView?.url }

    /**
     * 打开浏览器界面（如果没开），并等待 WebView attach（最多 [timeoutMs]）。
     *
     * @return null = 成功；非 null = 可读的失败原因（不再只是 Boolean，避免工具层
     *   "不知道为什么打不开"；也不会无限等——真机反馈过一挂 100 多秒）。
     */
    suspend fun ensureOpenResult(context: Context, timeoutMs: Long = OPEN_TIMEOUT_MS): String? {
        // 2026-10-29（用户需求）：**不再启动全屏 Activity** —— 页面在会话里后台创建，
        // 聊天里立即出现内联预览卡；用户想看大图再点「全屏」（openFullscreen）。
        // timeoutMs 保留参数只为兼容旧调用方（现在是即时创建，不需要等待）。
        return ensureHostResult(context)
    }
    /**
     * 旧行为：直接打开全屏 BrowserActivity 并等它 attach（设置里关掉"聊天内预览"时用）。
     * 返回 null = 成功；非 null = 可读失败原因。
     */
    suspend fun ensureFullscreenResult(context: Context, timeoutMs: Long = OPEN_TIMEOUT_MS): String? {
        if (webView != null) return null
        val startProblem = withContext(Dispatchers.Main) {
            runCatching {
                context.startActivity(
                    Intent(context, BrowserActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.exceptionOrNull()
        }
        if (startProblem != null) {
            return "内置浏览器启动失败：" +
                (startProblem.message ?: startProblem.javaClass.simpleName) +
                "。请回到 KAI 再试，或让用户手动打开一次浏览器。"
        }
        val started = System.currentTimeMillis()
        while (System.currentTimeMillis() - started < timeoutMs) {
            if (webView != null) return null
            delay(100)
        }
        return "内置浏览器没有成功打开（等待 ${timeoutMs}ms 超时；App 在后台时系统可能限制启动界面）。" +
            "请回到 KAI 再试一次。"
    }

    /** 兼容旧调用方：true = 已打开。 */
    suspend fun ensureOpen(context: Context, timeoutMs: Long = OPEN_TIMEOUT_MS): Boolean =
        ensureOpenResult(context, timeoutMs) == null

    /**
     * 加载 URL 并等页面加载完成。
     *
     * @return null = 成功；非 null = 可读失败原因（超时/站点拒绝/主框架错误）。
     *   超时上限 [LOAD_TIMEOUT_MS]（默认 15 秒），不再把工具挂 100+ 秒。
     */
    suspend fun loadResult(url: String, timeoutMs: Long = LOAD_TIMEOUT_MS): String? {
        val view = webView ?: return "内置浏览器还没打开。先调用 browser_open 打开页面，再重试。"
        pageReady = false
        lastLoadError = null
        _uiState.value = _uiState.value.copy(loading = true, loadError = null, url = url)
        // 新页面：上一页的 console/网络诊断不能算到这一页头上
        resetDiagnostics()
        val waiter = CompletableDeferred<Boolean>()
        loadWaiters.add(waiter)
        val loadProblem = withContext(Dispatchers.Main) {
            runCatching { view.loadUrl(url) }.exceptionOrNull()
        }
        if (loadProblem != null) {
            loadWaiters.remove(waiter)
            return "页面加载失败：" + (loadProblem.message ?: loadProblem.javaClass.simpleName)
        }
        val ok = withContext(Dispatchers.IO) {
            runCatching { kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { waiter.await() } }.getOrNull()
        } ?: false
        loadWaiters.remove(waiter)
        if (!ok) {
            val reason = lastLoadError
            return if (!reason.isNullOrBlank()) {
                "页面加载失败：$reason（地址：$url）"
            } else {
                "页面加载超时（${timeoutMs / 1000} 秒）：$url。请检查网址是否可达；" +
                    "本地页面请确认服务已启动（如 http://127.0.0.1:端口/）。"
            }
        }
        // 给 SPA 一点渲染时间（React/Vue 首屏常常在 load 之后才注入 DOM）
        delay(SPA_SETTLE_MS)
        pageReady = true
        return null
    }

    /** 兼容旧调用方：true = 加载成功。 */
    suspend fun load(url: String, timeoutMs: Long = LOAD_TIMEOUT_MS): Boolean =
        loadResult(url, timeoutMs) == null

    /**
     * 等页面就绪（browser_screenshot/browser_snapshot 用）：已有页面直接返回；
     * 加载中最多等 [timeoutMs]；失败立即返回 false（调用方给明确错误）。
     */
    suspend fun awaitReady(timeoutMs: Long = READY_TIMEOUT_MS): Boolean {
        if (webView == null) return false
        if (pageReady) return true
        val started = System.currentTimeMillis()
        while (System.currentTimeMillis() - started < timeoutMs) {
            if (webView == null) return false
            if (pageReady) return true
            if (!lastLoadError.isNullOrBlank()) return false
            delay(120)
        }
        return pageReady
    }

    /** 执行内部固定模板 JS（不接受模型提供的任意 JS）。 */
    suspend fun evaluate(js: String): String? {
        val view = webView ?: return null
        return withContext(Dispatchers.Main) {
            // 防挂起：WebView 被销毁/回调不触发时最多等 8 秒（旧实现可能永远等不到回调）
            kotlinx.coroutines.withTimeoutOrNull(EVAL_TIMEOUT_MS) {
                suspendCancellableCoroutine<String?> { cont ->
                    runCatching {
                        view.evaluateJavascript(js) { value ->
                            // WebView 会把字符串结果再包一层 JSON 引号，这里还原
                            val raw = value?.trim().orEmpty()
                            val decoded = runCatching {
                                kotlinx.serialization.json.Json.parseToJsonElement(raw).let { el ->
                                    (el as? kotlinx.serialization.json.JsonPrimitive)?.content ?: raw
                                }
                            }.getOrDefault(raw)
                            if (cont.isActive) cont.resume(decoded)
                        }
                    }.onFailure { if (cont.isActive) cont.resume(null) }
                }
            }
        }
    }

    suspend fun snapshot(): PageSnapshot? = BrowserScripts.parseSnapshot(evaluate(BrowserScripts.snapshotScript()))

    /**
     * 页面结构探针（确定性指标：尺寸/溢出/坏图/可点元素）。
     *
     * 这是"网页验收"的主力：不需要把截图发给模型，就能回答
     * "有没有横向滚动、图片是不是 404、可点元素是不是太小、页面是不是空白"。
     */
    suspend fun probe(): WebProbe? =
        BrowserDiagnostics.parseProbe(evaluate(BrowserScripts.probeScript()))

    /**
     * 跑一组声明式断言（只接受白名单类型，不接受任意 JS）。
     *
     * @return index 与 [specs] 一一对应；JS 侧不判定的类型（no_console_errors /
     *   no_network_errors）返回 null，由调用方用原生缓冲区判定。
     */
    suspend fun runAssertions(specs: List<AssertSpec>): List<AssertionResult?> {
        val jsSpecs = specs.filter { it.type !in BrowserDiagnostics.NATIVE_ONLY_TYPES }
        if (jsSpecs.isEmpty()) return specs.map { null }
        val raw = evaluate(BrowserScripts.assertScript(BrowserScripts.assertChecksLiteral(jsSpecs)))
        val parsed = BrowserDiagnostics.parseAssertResults(raw, jsSpecs.size)
        // 把 JS 结果按原顺序摊回去（原生类型的位置留 null）
        var cursor = 0
        return specs.map { spec ->
            if (spec.type in BrowserDiagnostics.NATIVE_ONLY_TYPES) {
                null
            } else {
                parsed.firstOrNull { it.index == cursor }?.also { cursor++ }
            }
        }
    }

    suspend fun click(ref: Int): String = evaluate(BrowserScripts.clickScript(ref)) ?: "NO_BROWSER"

    suspend fun input(ref: Int, text: String, submit: Boolean): String =
        evaluate(BrowserScripts.inputScript(ref, text, submit)) ?: "NO_BROWSER"

    suspend fun scroll(direction: String): String =
        evaluate(BrowserScripts.scrollScript(direction)) ?: "NO_BROWSER"

    /** 把当前 WebView 画到位图（主线程），供工具落盘当证据。 */
    suspend fun screenshot(): Bitmap? = withContext(Dispatchers.Main) {
        val view = webView ?: return@withContext null
        if (view.width <= 0 || view.height <= 0) return@withContext null
        if (hiddenHostActive) {
            // 隐藏宿主在窗口最底层：PixelCopy 会抓到上层界面（或黑屏），只能软件绘制。
            return@withContext runCatching {
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { bmp ->
                    view.draw(Canvas(bmp))
                }
            }.getOrNull()
        }
        // 2026-10-30 真机：agent 反馈"内置浏览器截图截不到 canvas，只截到背景色"。
        // WebView.draw(Canvas) 在硬件加速下拿不到 GPU 合成的 canvas/WebGL 内容；
        // API 26+ 改用 PixelCopy 抓"窗口合成后的画面"（canvas/视频/WebGL 都能截到），失败再回退 draw()。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            captureByPixelCopy(view)?.let { return@withContext it }
        }
        runCatching {
            Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888).also { bmp ->
                view.draw(Canvas(bmp))
            }
        }.getOrNull()
    }

    /** PixelCopy 截图：需要当前 Activity 的 Window（全屏时 BrowserActivity，聊天内 MainActivity）。 */
    private suspend fun captureByPixelCopy(view: WebView): Bitmap? {
        if (!view.isAttachedToWindow) return null
        // WebView 用 Application context 创建时，view.context 链里没有 Activity；
        // 优先用 App 生命周期记录的当前前台 Activity（最可靠），再退回 context/rootView 反查。
        val activity = hostActivityRef?.get()
            ?: findActivity(view.context)
            ?: findActivity(view.rootView?.context)
        if (activity == null) {
            android.util.Log.d("KAI_BROWSER_SHOT", "no activity: ctx=${view.context}")
            return null
        }
        val w = view.width
        val h = view.height
        if (w <= 0 || h <= 0) return null
        val loc = IntArray(2)
        view.getLocationInWindow(loc)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        return suspendCancellableCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            var resumed = false
            fun finish(result: Bitmap?) {
                if (resumed) return
                resumed = true
                runCatching { handler.removeCallbacksAndMessages(null) }
                cont.resume(result)
            }
            handler.postDelayed({ finish(null) }, 1_500)
            runCatching {
                PixelCopy.request(
                    activity.window,
                    Rect(loc[0], loc[1], loc[0] + w, loc[1] + h),
                    bmp,
                    { result ->
                        android.util.Log.d(
                            "KAI_BROWSER_SHOT",
                            "pixelcopy result=$result act=${activity.javaClass.simpleName} " +
                                "view=${w}x$h at=${loc[0]},${loc[1]}",
                        )
                        finish(if (result == PixelCopy.SUCCESS) bmp else null)
                    },
                    handler,
                )
            }.onFailure {
                android.util.Log.d("KAI_BROWSER_SHOT", "pixelcopy throw: $it")
                finish(null)
            }
            cont.invokeOnCancellation { finish(null) }
        }
    }

    private fun findActivity(context: Context?): Activity? {
        var c = context
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return c as? Activity
    }

    /** 页面信息（标题/地址）。 */
    suspend fun pageInfo(): PageResult {
        val snap = snapshot()
        // 注意：不能用 currentUrl()（那是主线程专用同步读），否则在 IO 协程里会抛线程异常
        return PageResult(url = snap?.url ?: urlNow().orEmpty(), title = snap?.title.orEmpty())
    }

    /** 等待内置浏览器 attach 的上限：后台启动受限时快速失败，不挂住工具。 */
    private const val OPEN_TIMEOUT_MS = 6_000L

    /** 页面加载上限（用户真机反馈过 118s；现在 15s 必返回，错误里带可执行建议）。 */
    private const val LOAD_TIMEOUT_MS = 15_000L

    /** 截图/快照前等"页面就绪"的上限。 */
    private const val READY_TIMEOUT_MS = 5_000L

    /** 页面 load 后给 SPA 一次渲染机会（避免截图只有空壳）。 */
    private const val SPA_SETTLE_MS = 600L

    /** 单次 JS 取值（快照/点击/输入）的上限：WebView 回调不触发时不能无限等。 */
    private const val EVAL_TIMEOUT_MS = 8_000L

    /** 诊断缓冲区上限（控制台/网络各保留多少条）。 */
    private const val MAX_DIAGNOSTICS = 80
}
