package com.mobileagent.execution

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * **后台虚拟屏会话**（2026-10-30 用户需求，产品化版）。
 *
 * 用户原话："验证目标的话就尽量不要离开我当前这个聊天界面，除非是没办法必须离开"。
 *
 * 能力边界（真机 Android 15 实测）：
 * - App 自己 `DisplayManager.createVirtualDisplay`（OWN_CONTENT_ONLY）即可建屏，
 *   **不需要 MediaProjection / root**；输出 Surface 归我们所有 → 截图不需要权限。
 * - 把别的 App 启动到这块屏：App 内 `setLaunchDisplayId` 会被系统拒绝，必须走
 *   shell/root/Shizuku → 统一用 [ShellExecutor] 的 asRoot 通道（root 或 Shizuku 都走它）。
 * - 输入注入：`input -d <displayId>`（同上，需要特权通道）。
 * - **释放虚拟屏前必须先把目标 App 停掉**，否则系统会把屏上的 Activity 迁回主屏
 *   （真机踩过：设置页直接弹到用户前台）。
 *
 * 失败时一律返回可读原因，绝不冒充成功。
 */
class VirtualDisplaySession(
    private val context: Context,
    private val shell: ShellExecutor,
) {

    /** 给聊天内联卡片看的后台虚拟屏状态（2026-10-30 用户需求：虚拟屏也放进聊天流）。 */
    data class UiState(
        val open: Boolean = false,
        val packageName: String = "",
        val displayId: Int = -1,
        val preview: Bitmap? = null,
        val updatedAt: Long = 0L,
        val error: String? = null,
        /** 归属会话（0 = 未知/旧行为）。多会话并行时卡片据此过滤、收尾据此决定是否关闭。 */
        val ownerConversationId: Long = 0L,
        /**
         * 预览模式（2026-10-30 GPU 直通预览）：
         * - [MODE_SURFACE] = 虚拟屏输出直接合成到聊天卡的 SurfaceView（60fps 级别、不经过 Bitmap）；
         * - [MODE_BITMAP]  = 旧 ImageReader + Bitmap 帧泵（约 8fps）。
         * 用户无开关：不可用时自动回退，只在这里反映结果。
         */
        val previewMode: String = MODE_BITMAP,
        /** true = 本进程已判定直出不可用、不再尝试（卡片据此改为位图渲染）。 */
        val surfaceFallback: Boolean = false,
        /** 回退原因（排障用；正常路径为 null）。 */
        val fallbackReason: String? = null,
        /** 放大弹窗的第二块 SurfaceView 不可用 → 弹窗改为显示静态快照。 */
        val dialogFallback: Boolean = false,
        /** 放大弹窗的 SurfaceView 当前是否正在接收虚拟屏输出（false = 先用快照占位）。 */
        val dialogSurfaceActive: Boolean = false,
        /** 虚拟屏真实尺寸（卡片按它算画面纵横比和手势坐标，不再依赖 Bitmap 尺寸）。 */
        val displayWidth: Int = 1080,
        val displayHeight: Int = 1920,
    )

    /** 预览 Surface 的角色：聊天卡里的 SurfaceView / 放大弹窗里的 SurfaceView（弹窗优先出图）。 */
    enum class PreviewRole { CARD, DIALOG }

    /** 调试诊断（DebugRunner 的 `vdisp_mode` 用）：能证明"当前到底在走哪条路、为什么回退"。 */
    data class PreviewDiagnostics(
        val open: Boolean,
        val displayId: Int,
        val mode: String,
        val fallbackPinned: Boolean,
        val fallbackReason: String?,
        val displayWidth: Int,
        val displayHeight: Int,
        val cardSurfaceAttached: Boolean,
        val dialogSurfaceActive: Boolean,
        val dialogFallback: Boolean,
    )

    /**
     * ROOT_MIRROR（root 屏幕流镜像）预览传输的诊断快照（2026-10-30 POC）。
     * 给 DebugRunner 的 `root_mirror` / `verify_backend` 用，能一眼看出"这条通道现在活没活、为什么死"。
     */
    data class RootMirrorDiagnostics(
        val requested: Boolean,
        val live: Boolean,
        val transport: String,
        val lastError: String?,
        val lastStopReason: String?,
        val framesRendered: Int,
        val fps: Float,
        val bytesRead: Long,
        val firstFrameLatencyMs: Long,
        val displayId: Int,
        val previewSurfaceValid: Boolean,
    ) {
        fun render(): String = buildString {
            appendLine(
                "ROOT_MIRROR: requested=$requested live=$live transport=$transport" +
                    " display=$displayId previewSurface=$previewSurfaceValid",
            )
            appendLine("  frames=$framesRendered fps=$fps bytes=$bytesRead 首帧=${firstFrameLatencyMs}ms")
            appendLine("  lastError=" + (lastError ?: "-"))
            appendLine("  lastStopReason=" + (lastStopReason ?: "-"))
        }
    }

    companion object {
        /** 全局单例引用（ToolRegistry 创建；聊天卡片直接读它，避免 DI 穿透 UI 层）。 */
        @Volatile
        var instance: VirtualDisplaySession? = null
            private set

        /** OWN_CONTENT_ONLY 等 @hide flag 的位值（AOSP 稳定值）。 */
        private const val FLAG_PUBLIC = 1 shl 0        // 1
        private const val FLAG_OWN_CONTENT_ONLY = 1 shl 3 // 8
        private const val FLAG_SUPPORTS_TOUCH = 1 shl 6   // 64
        private val FLAGS = FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH

        /**
         * 调试开关：强制走旧（普通 App 建屏）通道，用于真机验证降级兜底路径。
         * 由 DebugReceiver op `vdisp_backend --es mode legacy|auto` 控制。
         */
        @Volatile
        var debugForceLegacy: Boolean = false

        /**
         * 特权通道预览分辨率（2026-11-01 用户反馈"分辨率好低"）：聊天卡画面区在手机上约 936px 宽，
         * 预览取 960 宽刚好 1:1。960 宽 JPEG 编码/解码仍在预算内（真机 30-50fps）。
         */
        internal const val PREVIEW_MAX_WIDTH = 960
        internal const val PREVIEW_JPEG_QUALITY = 75

        /** 预览模式常量（UiState.previewMode / DebugRunner 输出）。 */
        const val MODE_SURFACE = "surface"
        const val MODE_BITMAP = "bitmap"

        /**
         * 虚拟屏统一尺寸（2026-10-30 单一尺寸源）。
         *
         * 默认竖屏 1080×1920；目标 App 预判为横屏时用 1920×1080 建屏，
         * 避免横屏 App 被塞进竖屏虚拟屏产生 letterbox 黑边（用户反馈的"黑边"）。
         */
        const val DEFAULT_WIDTH = 1080
        const val DEFAULT_HEIGHT = 1920
        const val DEFAULT_DPI = 420
        const val LANDSCAPE_WIDTH = 1920
        const val LANDSCAPE_HEIGHT = 1080

        private const val TAG = "KAI_VD_PREVIEW"

        /** GPU 直出存活判定：接上宿主 Surface 后 3 秒内必须验证到至少一帧，否则自动回退（用户无感）。 */
        private const val SURFACE_FRAME_TIMEOUT_MS = 3_000L

        /** 临时切回 ImageReader 抓帧的等待上限（截图/首帧验证用）。 */
        private const val SURFACE_PROBE_WAIT_MS = 1_500L

        /**
         * 进程级"已经回退过"标记：某台机型直出不可用时，本次进程内不再反复尝试，
         * 避免"尝试→失败→回退→再尝试"的抖动（用户明确要求自动回退、不给开关）。
         */
        @Volatile
        private var gpuFallbackCommitted = false

        @Volatile
        private var gpuFallbackReason: String? = null

        /**
         * 调试用：非 0 时覆盖创建虚拟屏的 flags（2026-11-01 排查"部分游戏在虚拟屏上黑屏/崩溃"，需试
         * PRESENTATION / ROTATES_WITH_CONTENT / TRUSTED / OWN_FOCUS 等组合，不能每次改代码重编）。
         * 只由 debug 包调用；正式路径用 [FLAGS]。
         */
        @Volatile
        internal var debugFlagsOverride: Int = 0
    }

    private val lock = Any()
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var targetPackage: String? = null
    private var width = 1080
    private var height = 1920
    private var dpi = 420
    private val busy = AtomicBoolean(false)

    /**
     * 最近一帧缓存。为什么需要：虚拟屏**画面静止时不再产新帧**，ImageReader 就取不到图
     * （真机实测：第二次 backdisplay_screenshot 直接失败）。这时"最近一帧"就是当前画面，
     * 返回缓存才是正确语义；只有从没拿到过帧才报错。
     */
    private var lastBitmap: Bitmap? = null
    private var lastShotPath: String? = null

    // ── GPU 直通预览（2026-10-30 用户要求"像真机一样流畅"）────────────────────
    // 虚拟屏输出从 ImageReader 切到聊天卡 SurfaceView 的 Surface，由 SurfaceFlinger 直接合成，
    // 不再每帧解码成 Bitmap（旧路径被解码限速到约 8fps）。任何一环不可用 → 自动回退旧路径。
    // 所有输出 Surface 的切换都在 previewLock 内完成；截图/首帧验证临时切 ImageReader 时用
    // switchInProgress 标记，避免两个线程同时改 VirtualDisplay 的输出。
    private val previewLock = Any()
    private var cardSurface: Surface? = null
    private var dialogSurface: Surface? = null
    private var activeSurface: Surface? = null
    @Volatile private var surfaceModeActive = false
    /** 直出路径是否已通过"3 秒内确实产过帧"的验证（验证过就不再重复探测）。 */
    @Volatile private var surfaceVerified = false
    @Volatile private var dialogFallbackState = false
    @Volatile private var fallbackReasonText: String? = null
    /**
     * true = 本次会话的虚拟屏已被改成横屏尺寸（[resizeVirtualDisplay]），而聊天卡宿主
     * SurfaceView 的固定 buffer 尺寸是打开时定死的 → 继续直出会把画面拉伸。此时卡片改用
     * 位图渲染（比例正确），下次 open() 重置；截图/输入注入不受影响。
     */
    @Volatile private var previewSurfaceStale = false

    // ── 目标 App "逃回主屏"自愈（2026-11-01 真机定位）──────────────────────────
    // 现象：目标 App 在虚拟屏上再启动子 Activity（SDK 协议页/登录页/子任务）时会落到主屏，
    // 用户看到游戏突然全屏弹到面前、虚拟屏里黑屏。真机 dumpsys 实证 + `am display move-stack`
    // 可把任务搬回虚拟屏（详见 [VirtualDisplayTaskMover]）。这里在会话存续期间用轻量看门狗巡检。
    private var displayWatcherScope: kotlinx.coroutines.CoroutineScope? = null

    /**
     * 最近一次 [open] 的非致命警告（如"已上虚拟屏但取不到画面"）。
     * 工具层要如实带回给模型/用户，不能把黑屏当成功。
     */
    @Volatile
    var lastOpenWarning: String? = null
        private set

    // ── ROOT_MIRROR（2026-10-30 POC）：root screenrecord H264 → MediaCodec → 聊天卡 SurfaceView ──
    // 与上面的"VirtualDisplay 直出"是**两条独立的预览传输**：
    // - 直出：把虚拟屏输出 Surface 换成卡面 SurfaceView（GPU 直接合成）；
    // - ROOT_MIRROR：虚拟屏输出仍然留在 ImageReader（帧泵继续做位图兜底），卡面 Surface 交给
    //   root `screenrecord` + MediaCodec 解码输出。哪条能用用哪条，失败自动退回直出/位图。
    private val rootMirrorLock = Any()
    @Volatile private var rootMirror: RootMirrorStream? = null
    @Volatile private var rootMirrorRequested = false
    @Volatile private var rootMirrorLive = false
    @Volatile private var rootMirrorLastError: String? = null
    @Volatile private var rootMirrorLastStopReason: String? = null
    @Volatile private var lastRootMirrorStats: RootMirrorStream.Stats? = null
    /** start() 可能阻塞（探测 stdout ~1.2s），放到单线程里做，绝不让 UI 的 attach 回调卡住。 */
    private val rootMirrorExecutor: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "kai-root-mirror").apply { isDaemon = true }
        }

    /** 聊天卡 SurfaceView 当前交给会话的 Surface（ROOT_MIRROR 的解码目标；null = 卡片不可见）。 */
    @Volatile private var previewHostSurface: Surface? = null

    /** 预览 Surface 变更回调（SurfaceView 建/销毁、会话关闭时通知；外部可据此 stop / restart）。 */
    @Volatile private var previewSurfaceListener: ((Surface?) -> Unit)? = null
    /** true = 正在把输出临时切到 ImageReader 抓帧，期间别再动输出 Surface。 */
    private var switchInProgress = false
    private var surfaceWatchdogJob: kotlinx.coroutines.Job? = null
    private var surfaceWatchdogTarget: Surface? = null
    private var surfaceScope: kotlinx.coroutines.CoroutineScope? = null

    // 2026-10-30 用户反馈"后台虚拟屏好卡、帧数低、延迟高"：
    // 预览改为会话侧主动抽帧（见 startPreviewPump），聊天卡不再自己轮询。
    private var pumpJob: kotlinx.coroutines.Job? = null
    private var pumpScope: kotlinx.coroutines.CoroutineScope? = null

    var displayId: Int = -1
        private set

    // ── 特权显示通道（2026-11-01 通用方案，见 PrivilegedDisplayClient / tools/displayd）──
    // 用 root/Shizuku 建 TRUSTED 虚拟屏：所有 App/游戏（含 Unity6+Vulkan）统一可用；
    // 失败自动回退下面的普通 App 建屏旧通道，旧通道再失败才把错误抛给上层。
    private val privilegedClient by lazy { PrivilegedDisplayClient(context, shell) }
    @Volatile
    private var privilegedActive = false
    @Volatile
    private var privilegedFlags = 0
    private var privilegedPumpScope: kotlinx.coroutines.CoroutineScope? = null

    /** 归属会话（2026-10-30 修：多会话并行的串台/误关）。0 = 未知/旧行为。 */
    @Volatile
    var ownerConversationId: Long = 0L
        private set

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    init {
        instance = this
    }

    private fun publish(open: Boolean, pkg: String, id: Int, preview: Bitmap?, error: String? = null) {
        // 2026-10-30 真机：任务结束时虚拟屏已释放（displayId=-1），但帧泵在关闭瞬间还会发布
        // 一帧"open=true + 旧画面"，把关闭状态盖掉 → 聊天卡永远挂着 display=-1 的旧画面。
        // 迟到的"打开"发布一律丢弃；关闭发布永远允许。
        if (open && id < 0) return
        _uiState.value = UiState(
            open = open,
            packageName = pkg,
            displayId = id,
            preview = preview,
            updatedAt = System.currentTimeMillis(),
            error = error,
            ownerConversationId = ownerConversationId,
            previewMode = if (surfaceModeActive || rootMirrorLive) MODE_SURFACE else MODE_BITMAP,
            surfaceFallback = (gpuFallbackCommitted || previewSurfaceStale) && !rootMirrorRequested,
            fallbackReason = fallbackReasonText,
            dialogFallback = dialogFallbackState,
            dialogSurfaceActive = dialogSurface != null && activeSurface === dialogSurface,
            displayWidth = width,
            displayHeight = height,
        )
    }

    fun isOpen(): Boolean = display != null || privilegedActive

    /** 当前是否走特权（受信任虚拟屏）通道。 */
    fun isPrivileged(): Boolean = privilegedActive

    // ── 特权显示通道（2026-11-01 通用方案）────────────────────────────────────────

    /**
     * 先走特权通道（root/Shizuku 以 shell 身份建 TRUSTED 虚拟屏）：所有 App/游戏通用。
     * 成功返回 null；失败返回可读原因（调用方回退旧通道）。
     */
    private suspend fun openPrivileged(
        width: Int,
        height: Int,
        dpi: Int,
        packageName: String,
        component: String?,
    ): String? {
        val startErr = privilegedClient.start()
        if (startErr != null) return startErr
        val openErr = privilegedClient.open(width, height, dpi, packageName, component)
        if (openErr != null) {
            privilegedClient.shutdown()
            return openErr
        }
        this.width = width
        this.height = height
        this.dpi = dpi
        targetPackage = packageName
        displayId = privilegedClient.displayId
        privilegedFlags = privilegedClient.flagsUsed
        privilegedActive = true
        startPrivilegedPump()
        val preview = privilegedClient.captureJpeg(PREVIEW_MAX_WIDTH, PREVIEW_JPEG_QUALITY)
        if (preview == null) {
            lastOpenWarning = "目标 App 已上特权虚拟屏，但暂时取不到画面（可能启动较慢/不产帧）"
        }
        publish(open = true, pkg = packageName, id = displayId, preview = preview)
        Log.i(TAG, "特权虚拟屏已打开 display=$displayId flags=$privilegedFlags size=${width}x$height pkg=$packageName")
        return null
    }

    /** 调试用：测特权虚拟屏的**产出帧率**（区分显示合成瓶颈 vs 预览编码/传输瓶颈）。 */
    suspend fun privilegedProductionFps(ms: Int = 3_000): String? {
        if (!privilegedActive) return null
        val probe = privilegedClient.probeFrames(ms) ?: return null
        val fps = if (probe.second > 0) probe.first * 1000.0 / probe.second else 0.0
        return "frames=${probe.first} ms=${probe.second} fps=${"%.1f".format(fps)}"
    }

    private fun startPrivilegedPump() {
        stopPrivilegedPump()
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.IO,
        )
        privilegedPumpScope = scope
        scope.launch {
            // 2026-11-01 帧率优化：30ms 轮询（≈30fps 上限）+ 只在新帧才发布/重绘。
            // 守护进程侧对没新帧的请求直接回缓存 JPEG（零编码开销），有新帧才转换+编码（真机 ~14ms）。
            var published = 0
            var windowStart = System.currentTimeMillis()
            var fetchMs = 0L
            var fetchCount = 0
            while (privilegedActive && privilegedPumpScope === scope) {
                val t0 = System.currentTimeMillis()
                val frame = runCatching {
                    privilegedClient.captureJpegFresh(PREVIEW_MAX_WIDTH, PREVIEW_JPEG_QUALITY)
                }.getOrNull()
                fetchMs += System.currentTimeMillis() - t0
                fetchCount++
                if (frame != null) {
                    published++
                    publish(open = true, pkg = targetPackage ?: "", id = displayId, preview = frame)
                }
                val now = System.currentTimeMillis()
                if (now - windowStart >= 2_000) {
                    val avgFetch = if (fetchCount == 0) 0L else fetchMs / fetchCount
                    Log.i(
                        TAG,
                        "特权预览帧率：${"%.1f".format(published * 1000.0 / (now - windowStart))} fps" +
                            "（取帧均耗时 ${avgFetch}ms / ${fetchCount} 次）",
                    )
                    published = 0
                    windowStart = now
                    fetchMs = 0
                    fetchCount = 0
                }
                kotlinx.coroutines.delay(16)
            }
        }
    }

    private fun stopPrivilegedPump() {
        runCatching { privilegedPumpScope?.cancel() }
        privilegedPumpScope = null
    }

    /** 收掉特权通道：先让守护进程 force-stop 目标 App 再释放虚拟屏（防 App 迁回主屏）。 */
    private suspend fun teardownPrivileged() {
        if (!privilegedActive) return
        privilegedActive = false
        stopPrivilegedPump()
        runCatching { privilegedClient.closeDisplay() }
        privilegedClient.shutdown()
        displayId = -1
        targetPackage = null
        ownerConversationId = 0L
        publish(open = false, pkg = "", id = -1, preview = null)
    }

    /** 特权通道截图：由守护进程编码全尺寸 PNG，不再依赖本进程的 ImageReader。 */
    private suspend fun screenshotPrivileged(): Triple<String, Int, Int>? {
        val (bytes, err) = privilegedClient.screenshotPng()
        if (bytes == null) {
            lastOpenWarning = "特权虚拟屏截图失败：${err ?: "没有画面"}"
            return null
        }
        val dir = runCatching {
            val convId = com.mobileagent.tools.RunContextHolder.conversationId
            com.mobileagent.data.repo.KaiHome.sessionDir(context, convId).resolve("backdisplay").apply { mkdirs() }
        }.getOrElse { File(context.getExternalFilesDir(null) ?: context.filesDir, "backdisplay").apply { mkdirs() } }
        val file = File(dir, "backdisplay-" + System.currentTimeMillis() + ".png")
        withContext(Dispatchers.IO) {
            runCatching { FileOutputStream(file).use { it.write(bytes) } }
        }
        if (!file.isFile || file.length() <= 0) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        return Triple(file.absolutePath, opts.outWidth, opts.outHeight)
    }

    /** 当前虚拟屏是否是横屏尺寸（宽 > 高）；供自适应验证通道判定是否需要 resize。 */
    fun isLandscapeDisplay(): Boolean = width > height

    /** 当前虚拟屏尺寸文本（诊断/工具输出用）。 */
    fun displaySizeText(): String = "${width}x${height}"

    /**
     * 自适应验证通道（[com.mobileagent.execution.VerificationBackend]）复用的 context/shell。
     * 为什么这样做：探针和方向检测需要同一份 [Context]/[ShellExecutor]，但 BackDisplayTools
     * 没有 shell 依赖；从会话内部取可避免为了探针再加一条 DI 链路。
     */
    internal val backendContext: Context get() = context
    internal val backendShell: ShellExecutor get() = shell

    /**
     * **横屏适配**（2026-10-30 用户拍板：修横屏 App 黑边）。
     *
     * 虚拟屏默认 1080×1920（竖屏），横屏 App 会被塞进竖屏屏里产生 letterbox 黑边。
     * 目标 App 启动后由自适应验证通道判定为横屏 → 调 `VirtualDisplay.resize(1920,1080,dpi)`
     * 并重建同尺寸抓帧 Surface、发布 UiState（卡片按 displayWidth/Height 自适应）。
     *
     * 处理细节（为什么不只调 resize）：
     * - 旧 [ImageReader] 尺寸不会跟着变，截图/预览会错位拉伸 → 重建一块同尺寸的 reader；
     * - 聊天卡宿主 SurfaceView 的 buffer 尺寸是打开时固定死的 → 直出会拉伸，
     *   本次会话改回位图帧泵（[previewSurfaceStale]），下次 open() 恢复直出；
     * - resize 不被系统支持 / 抓帧 Surface 重建失败 → 返回可读原因，**保持原尺寸继续，不崩**。
     *
     * @return null = 已切到指定尺寸；非 null = 可读原因（调用方记录原因后继续竖屏）。
     */
    suspend fun resizeVirtualDisplay(
        width: Int,
        height: Int,
        dpi: Int = DEFAULT_DPI,
    ): String? = withContext(Dispatchers.IO) {
        if (width <= 0 || height <= 0) return@withContext "尺寸非法：${width}x$height"
        if (privilegedActive) return@withContext "特权虚拟屏不支持 resize（需关闭后重新打开）"
        if (!busy.compareAndSet(false, true)) return@withContext "虚拟屏正忙（上一条操作还没结束）"
        try {
            val vd = display ?: return@withContext "虚拟屏还没打开"
            if (this@VirtualDisplaySession.width == width && this@VirtualDisplaySession.height == height) {
                return@withContext null
            }
            val oldWidth = this@VirtualDisplaySession.width
            val oldHeight = this@VirtualDisplaySession.height
            stopPreviewPump()
            // ROOT_MIRROR 的 screenrecord 尺寸在起流时固定：resize 后必须重开虚拟屏才能恢复。
            // 这里直接关掉它并记录原因（不触发"回直出"切换，避免和下面的 reader 重建抢输出）。
            if (rootMirrorRequested || rootMirror != null) {
                synchronized(rootMirrorLock) { rootMirrorRequested = false }
                stopRootMirrorInternal("横屏适配 resize：ROOT_MIRROR 尺寸固定，需重开虚拟屏", isError = false)
                rootMirrorLastError = "横屏 resize 后 ROOT_MIRROR 需重开虚拟屏才能恢复"
            }
            // ① 先 resize 显示本身：系统拒绝就保持原尺寸继续（绝不中断验证）
            val resized = runCatching { vd.resize(width, height, dpi) }.isSuccess
            if (!resized) {
                runCatching { if (reader != null) startPreviewPump() }
                return@withContext "虚拟屏不支持 resize（系统拒绝），继续用 ${oldWidth}x$oldHeight"
            }
            this@VirtualDisplaySession.width = width
            this@VirtualDisplaySession.height = height
            this@VirtualDisplaySession.dpi = dpi
            // ② 重建与显示同尺寸的抓帧 Surface（旧 reader 尺寸不匹配 → 截图会拉伸/错位）
            val newReader = runCatching {
                ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            }.getOrNull()
            if (newReader == null) {
                // resize 已生效但抓帧 Surface 没重建：继续用旧 reader（画面可能拉伸），但不崩
                runCatching { if (reader != null) startPreviewPump() }
                publishCurrent()
                return@withContext "虚拟屏已改为 ${width}x$height，但重建抓帧 Surface 失败（截图可能拉伸）"
            }
            var switchError: String? = null
            var hostSurfaceDetached = false
            synchronized(previewLock) {
                when {
                    display == null -> {
                        runCatching { newReader.close() }
                        switchError = "虚拟屏已被关闭"
                    }
                    switchInProgress -> {
                        runCatching { newReader.close() }
                        switchError = "正在抓帧（switchInProgress），稍后重试"
                    }
                    else -> {
                        // 宿主 SurfaceView 的 buffer 尺寸在打开时固定：直出在横屏下会拉伸 → 改位图帧泵
                        hostSurfaceDetached = surfaceModeActive || cardSurface != null || dialogSurface != null
                        surfaceModeActive = false
                        activeSurface = null
                        cardSurface = null
                        dialogSurface = null
                        if (hostSurfaceDetached) {
                            previewSurfaceStale = true
                            dialogFallbackState = true
                            fallbackReasonText =
                                "横屏适配：虚拟屏已改为 ${width}x$height，预览改用位图帧泵（宿主 Surface 尺寸固定）"
                        }
                        if (runCatching { vd.setSurface(newReader.surface) }.isSuccess) {
                            val old = reader
                            reader = newReader
                            runCatching { old?.close() }
                        } else {
                            runCatching { newReader.close() }
                            // 切不过去：把输出还给旧 reader，至少预览/截图还能工作
                            runCatching { reader?.let { ir -> vd.setSurface(ir.surface) } }
                            switchError = "切换虚拟屏输出 Surface 失败"
                        }
                    }
                }
            }
            if (switchError != null) {
                fallbackReasonText = "横屏适配：$switchError（继续原尺寸预览）"
                runCatching { if (reader != null) startPreviewPump() }
                publishCurrent()
                return@withContext "虚拟屏已改为 ${width}x$height，但$switchError（截图/预览可能异常）"
            }
            startPreviewPump()
            publishCurrent()
            runCatching { pullEscapedTasksBack() }
            Log.i(TAG, "虚拟屏已切到 ${width}x$height（横屏适配；宿主 Surface=$hostSurfaceDetached）")
            null
        } finally {
            busy.set(false)
        }
    }

    /**
     * 预览帧泵（2026-10-30 修"卡/延迟高"）：
     * 旧实现 = 聊天卡每 1.2s 轮询一次、取不到新帧还要干等 500ms → 动画实际 ~0.8fps、
     * 点击后最多 ~1.7s 才看见变化。现在改成会话侧主动抽帧：
     * - 有新帧才解码（限速 ~8fps，缩略到 480 宽）→ 动画/滑动流畅很多；
     * - 没新帧就 40ms 后再看，**静态画面不解码、不发布、不耗 CPU**；
     * - 每 0.9s 最多更新一次全尺寸缓存，保证 backdisplay_screenshot 在静止画面仍有正确证据帧。
     */
    private fun startPreviewPump() {
        stopPreviewPump()
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
        )
        pumpScope = scope
        val job = scope.launch {
            val ir = reader ?: return@launch
            val maxWidth = 480
            var lastPublish = 0L
            var lastFull = 0L
            var windowStart = System.currentTimeMillis()
            var windowCount = 0
            // 只认自己这一代 scope：stopPreviewPump 会把 pumpScope 置空，循环立刻退出。
            while (pumpScope === scope) {
                if (displayId < 0) break
                val image = runCatching { ir.acquireLatestImage() }.getOrNull()
                if (image == null) {
                    kotlinx.coroutines.delay(40)
                    continue
                }
                val now = System.currentTimeMillis()
                try {
                    if (now - lastPublish < 110L) continue
                    val thumb = runCatching { decodeThumbnail(image, maxWidth) }.getOrNull() ?: continue
                    if (now - lastFull >= 900L) {
                        runCatching {
                            decodeFull(image)?.let { full ->
                                synchronized(lock) {
                                    lastBitmap = full
                                    lastShotPath = null
                                }
                            }
                        }
                        lastFull = now
                    }
                    lastPublish = now
                    windowCount++
                    // 关闭竞态兜底：已经不在这一代会话里就不要发布（避免把关闭态覆盖回 open）。
                    if (pumpScope !== scope || displayId < 0) break
                    publish(open = true, pkg = targetPackage.orEmpty(), id = displayId, preview = thumb)
                    if (now - windowStart >= 1_000L) {
                        if (com.mobileagent.BuildConfig.DEBUG) {
                            android.util.Log.d("KAI_VD_PREVIEW", "published=${windowCount}fps")
                        }
                        windowCount = 0
                        windowStart = now
                    }
                } finally {
                    runCatching { image.close() }
                }
            }
        }
        pumpJob = job
    }

    private fun stopPreviewPump() {
        runCatching { pumpJob?.cancel() }
        runCatching { pumpScope?.cancel() }
        pumpJob = null
        pumpScope = null
    }

    // ────────────────────────────────────────────────────────────────────────
    // GPU 直通预览：把 VirtualDisplay 的输出切到聊天卡/弹窗的 SurfaceView
    //
    // 原理：`VirtualDisplay.setSurface(surface)` 可以直接改输出目标。SurfaceView 的 Surface
    // 由 SurfaceFlinger 直接合成到屏幕，**不需要自己写 EGL**，也不经过 Bitmap 解码。
    // 一旦某台机器上接不上/3 秒无帧，就自动切回 ImageReader 帧泵（旧路径），用户无感。
    // ────────────────────────────────────────────────────────────────────────

    /**
     * 把虚拟屏输出切到某块宿主 SurfaceView 的 Surface（[PreviewRole.DIALOG] 优先于 CARD）。
     *
     * @return true = 已经/正在 SurfaceView 直出；false = 没接上（调用方继续用位图渲染）。
     */
    fun attachPreviewSurface(surface: Surface?, role: PreviewRole = PreviewRole.CARD): Boolean {
        if (surface == null || !surface.isValid) return false
        synchronized(previewLock) {
            // 特权通道没有本地 VirtualDisplay 对象（display==null），但 ROOT_MIRROR 解码仍需要
            // 卡面 SurfaceView 作为目标；所以这里不能直接 return false（2026-11-01 修复）。
            if (display == null && !privilegedActive) return false
            if (role == PreviewRole.CARD) {
                cardSurface = surface
                previewHostSurface = surface
            } else {
                dialogSurface = surface
            }
            notifyPreviewSurfaceListener(surface)
            // ROOT_MIRROR：这块 Surface 交给 MediaCodec 解码输出，**不走** VirtualDisplay.setSurface。
            // 注意：它和"直出已回退"无关（两条通道独立），但只要虚拟屏被 resize 过就不可用（尺寸固定）。
            if (rootMirrorRequested && !previewSurfaceStale) {
                // 新的宿主 Surface = 新一次机会：清掉上一次失败原因，允许重建后 restart。
                rootMirrorLastError = null
                requestRootMirrorStart()
                return true
            }
            // 特权模式：预览只走 ROOT_MIRROR 或位图帧泵，不做 VirtualDisplay.setSurface 直出。
            if (privilegedActive) return false
            if (gpuFallbackCommitted || previewSurfaceStale) return false
            val want = desiredSurfaceLocked() ?: return false
            if (surfaceModeActive && activeSurface === want) return true
            // 截图/首帧验证正在临时占用输出：先记下这块 Surface，等它收尾时按最新期望重新应用。
            if (switchInProgress) return surfaceModeActive
            val vd = display ?: return false
            val ok = runCatching { vd.setSurface(want) }.isSuccess
            if (ok) {
                activeSurface = want
                surfaceModeActive = true
                runCatching { stopPreviewPump() }
                if (!surfaceVerified) scheduleSurfaceWatchdogLocked(want)
                Log.i(TAG, "预览已切到 SurfaceView 直出（role=$role）")
                publishSurfaceModeSoon()
                return true
            }
            // setSurface 抛错/失败：
            // - 卡片 Surface 失败 = 这条通道在这台机器上不可用 → 永久回退（用户无感）；
            // - 弹窗 Surface 失败 = 只降级弹窗（显示静态快照），卡片直出保持。
            if (role == PreviewRole.CARD) {
                commitGpuFallbackLocked("把虚拟屏输出接到卡片 SurfaceView 失败（setSurface 异常）")
            } else {
                dialogSurface = null
                dialogFallbackState = true
                Log.w(TAG, "放大弹窗的 SurfaceView 接不上，改为静态快照")
                applyOutputLocked()
            }
            return false
        }
    }

    /** 宿主 SurfaceView 销毁（滚出屏幕/弹窗关闭/页面销毁）时调用：还原到另一块 Surface 或旧 ImageReader。 */
    fun detachPreviewSurface(surface: Surface?, role: PreviewRole = PreviewRole.CARD) {
        synchronized(previewLock) {
            val stored = if (role == PreviewRole.CARD) cardSurface else dialogSurface
            if (stored == null) return
            // 旧宿主的销毁回调晚到、新宿主已经建好时，别把新的 Surface 清掉（按对象身份比对）。
            if (surface != null && stored !== surface) return
            if (role == PreviewRole.CARD) {
                cardSurface = null
                previewHostSurface = null
            } else {
                dialogSurface = null
                dialogFallbackState = false
            }
            // ROOT_MIRROR 的解码目标没了：先停流（requested 保留 → 卡片重建 attach 时自动 restart）。
            if (rootMirrorRequested || rootMirror != null) {
                stopRootMirrorInternal("预览 SurfaceView 销毁（等待重建后自动重启）", isError = false)
                notifyPreviewSurfaceListener(null)
                publishCurrent()
                return
            }
            notifyPreviewSurfaceListener(previewHostSurface)
            if (display == null) return
            if (gpuFallbackCommitted) return
            if (switchInProgress) return
            val want = desiredSurfaceLocked()
            val applied = applyOutputLocked()
            if (want != null && !applied && !gpuFallbackCommitted) {
                // 另一块 Surface 还在但切不过去：先回到位图帧泵（不永久放弃，下次还能再试）
                Log.w(TAG, "预览 Surface 切换失败，暂时回到 Bitmap 帧泵")
            }
        }
    }

    /** 放大弹窗打开时调用：清掉上次"弹窗直出失败"标记，允许重新尝试第二块 SurfaceView。 */
    fun beginDialogPreview() {
        synchronized(previewLock) {
            if (gpuFallbackCommitted || !dialogFallbackState) return
            dialogFallbackState = false
            publishCurrent()
        }
    }

    /** 调试用（DebugRunner `vdisp_mode --es reset 1`）：清掉"本进程不再尝试直出"标记，便于真机反复验证。 */
    fun resetSurfaceFallbackForDebug() {
        synchronized(previewLock) {
            gpuFallbackCommitted = false
            gpuFallbackReason = null
            fallbackReasonText = null
            surfaceVerified = false
            dialogFallbackState = false
            publishCurrent()
        }
    }

    /**
     * 调试用（DebugRunner `vdisp_mode --es force 1`）：故障注入——模拟"直出通道不可用"，
     * 强制本进程回退旧 Bitmap 路径，用来真机验证自动回退后不白屏、仍能预览/截图。
     */
    fun forceGpuFallbackForDebug(reason: String = "debug fault injection") {
        synchronized(previewLock) {
            commitGpuFallbackLocked(reason)
            publishCurrent()
        }
    }

    /** 调试用：当前预览模式/回退状态快照（DebugRunner 的 `vdisp_mode`）。 */
    fun previewDiagnostics(): PreviewDiagnostics = synchronized(previewLock) {
        PreviewDiagnostics(
            open = display != null,
            displayId = displayId,
            mode = if (surfaceModeActive) MODE_SURFACE else MODE_BITMAP,
            fallbackPinned = gpuFallbackCommitted,
            fallbackReason = fallbackReasonText ?: gpuFallbackReason,
            displayWidth = width,
            displayHeight = height,
            cardSurfaceAttached = cardSurface?.isValid == true,
            dialogSurfaceActive = dialogSurface != null && activeSurface === dialogSurface,
            dialogFallback = dialogFallbackState,
        )
    }

    // ────────────────────────────────────────────────────────────────────────
    // ROOT_MIRROR 预览传输（2026-10-30 POC）
    //
    // 和"VirtualDisplay 直出"是两条独立的预览传输：直出把虚拟屏输出 Surface 换成卡面 SurfaceView；
    // ROOT_MIRROR 则把虚拟屏（displayId）用 root `screenrecord` 编码、App 端 MediaCodec 解码到
    // 那张卡面 SurfaceView，虚拟屏输出仍留在 ImageReader（帧泵继续做位图兜底 + 截图来源）。
    //
    // 生命周期（用户要求"不可用自动回退，不给开关"）：
    // - enable 后等卡面 SurfaceView 出现 → 起流 → 5 秒内出首帧才算成功；
    // - 成功 → UiState.previewMode 报 surface（卡片撤掉位图兜底层，显示解码画面）；
    // - 失败/中途断流 → 自动 stop + publish 位图模式，上层降级 ROOT_VIRTUAL_DISPLAY；
    // - SurfaceView 销毁 → stop；重建 attach → 自动 restart（requested 保留）。
    // ────────────────────────────────────────────────────────────────────────

    /** 预览 Surface 变更回调（SurfaceView 建/销毁、会话关闭时通知）。 */
    fun setPreviewSurfaceListener(listener: ((Surface?) -> Unit)?) {
        previewSurfaceListener = listener
    }

    /** 当前聊天卡预览宿主 Surface（ROOT_MIRROR 的解码目标；null = 卡片不可见）。 */
    fun currentPreviewSurface(): Surface? = previewHostSurface?.takeIf { it.isValid }

    /**
     * 尝试启用 ROOT_MIRROR 预览传输（虚拟屏必须已打开）。
     *
     * @return null = 已拿到首帧（ROOT_MIRROR 可用）；非 null = 失败原因（调用方降级 ROOT_VIRTUAL_DISPLAY）。
     */
    suspend fun tryEnableRootMirror(timeoutMs: Long = 6_000L): String? = withContext(Dispatchers.IO) {
        if (!isOpen()) return@withContext "虚拟屏还没打开（先 backdisplay_open / 跑一次验证任务）"
        synchronized(rootMirrorLock) {
            rootMirrorRequested = true
            rootMirrorLive = false
            rootMirrorLastError = null
            rootMirrorLastStopReason = null
        }
        // 关掉"VirtualDisplay 直出"：ROOT_MIRROR 期间卡面 Surface 归 MediaCodec，虚拟屏输出回 ImageReader。
        synchronized(previewLock) { runCatching { applyOutputLocked() } }
        publishCurrent()
        // 阶段 1：等聊天卡 SurfaceView 出现。卡片不可见时**快速失败**（最多等 1.5s），
        // 否则每次验证都要白等 6 秒，体验退化。
        val surfaceDeadline = System.currentTimeMillis() + minOf(1_500L, timeoutMs)
        while (System.currentTimeMillis() < surfaceDeadline) {
            if (previewHostSurface?.isValid == true) break
            delay(60)
        }
        if (previewHostSurface?.isValid != true) {
            stopRootMirrorInternal("聊天预览卡不可见（SurfaceView 未出现）", isError = false)
            publishCurrent()
            return@withContext "ROOT_MIRROR 需要聊天卡里的预览 SurfaceView，但当前界面看不到卡片"
        }
        requestRootMirrorStart()
        // 阶段 2：等首帧（screenrecord 起流 + MediaCodec 解码；5 秒无帧 = 失败）。
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (rootMirrorLive || rootMirror?.isLive() == true) {
                synchronized(rootMirrorLock) { rootMirrorLive = true }
                publishCurrent()
                return@withContext null
            }
            val error = rootMirrorLastError
            if (error != null) return@withContext error
            if (previewHostSurface?.isValid == true) requestRootMirrorStart()
            delay(80)
        }
        stopRootMirrorInternal("等待首帧超时（${timeoutMs}ms）", isError = false)
        publishCurrent()
        "ROOT_MIRROR 未能在 ${timeoutMs}ms 内拿到首帧（screenrecord 或 MediaCodec 不可用）"
    }

    /** 停止 ROOT_MIRROR 流（保留 requested 标记：SurfaceView 重建后会自动重启）。 */
    fun stopRootMirror(reason: String = "manual") {
        stopRootMirrorInternal(reason, isError = false)
        runCatching { publishCurrent() }
    }

    /** 彻底关闭 ROOT_MIRROR（连自动重启也不做）：降级 ROOT_VIRTUAL_DISPLAY 时调用。 */
    fun disableRootMirror(reason: String = "manual") {
        synchronized(rootMirrorLock) { rootMirrorRequested = false }
        stopRootMirror(reason)
        // 降级立刻生效：卡面 Surface 还在就恢复 VirtualDisplay 直出，否则回位图帧泵。
        synchronized(previewLock) { runCatching { applyOutputLocked() } }
        runCatching { publishCurrent() }
    }

    /** 当前（或最近一次）ROOT_MIRROR 流统计。 */
    fun rootMirrorStats(): RootMirrorStream.Stats? =
        synchronized(rootMirrorLock) { rootMirror?.stats() ?: lastRootMirrorStats }

    /** ROOT_MIRROR 诊断快照（DebugRunner `root_mirror` / `verify_backend` 用）。 */
    fun rootMirrorDiagnostics(): RootMirrorDiagnostics {
        val stream = rootMirror
        val live = rootMirrorLive
        val stats = runCatching { stream?.stats() }.getOrNull()
            ?: synchronized(rootMirrorLock) { lastRootMirrorStats }
        val snapshot = stats?.snapshot
        return RootMirrorDiagnostics(
            requested = rootMirrorRequested,
            live = live || stream?.isLive() == true,
            transport = snapshot?.transport ?: "none",
            lastError = rootMirrorLastError,
            lastStopReason = rootMirrorLastStopReason,
            framesRendered = snapshot?.framesRendered ?: 0,
            fps = snapshot?.fps ?: 0f,
            bytesRead = snapshot?.bytesRead ?: 0L,
            firstFrameLatencyMs = snapshot?.firstFrameLatencyMs ?: -1L,
            displayId = displayId,
            previewSurfaceValid = previewHostSurface?.isValid == true,
        )
    }

    /** 异步起流（start() 可能阻塞 1 秒级探测，绝不能在 UI/attach 回调里同步跑）。 */
    private fun requestRootMirrorStart() {
        if (!rootMirrorRequested) return
        runCatching { rootMirrorExecutor.execute { startRootMirrorNow() } }
    }

    private fun startRootMirrorNow() {
        val stream = RootMirrorStream()
        val surface: Surface
        synchronized(rootMirrorLock) {
            // 已经失败过且还没有新的宿主 Surface 时不要反复重试（避免 screenrecord 进程风暴）。
            if (!rootMirrorRequested || rootMirror != null || rootMirrorLastError != null || !isOpen()) return
            val host = previewHostSurface
            if (host == null || !host.isValid) return
            surface = host
            rootMirrorLive = false
            rootMirrorLastError = null
            rootMirror = stream
        }
        val started = runCatching {
            stream.start(
                displayId = displayId,
                width = width,
                height = height,
                surface = surface,
                onError = { reason -> onRootMirrorError(reason) },
                onFirstFrame = { onRootMirrorFirstFrame() },
            )
        }.getOrDefault(false)
        if (!started) {
            synchronized(rootMirrorLock) {
                if (rootMirror === stream) {
                    lastRootMirrorStats = runCatching { stream.stats() }.getOrNull()
                    rootMirror = null
                    rootMirrorLastError = lastRootMirrorStats?.lastError ?: "ROOT_MIRROR 启动失败"
                }
            }
            runCatching { publishCurrent() }
        }
    }

    private fun stopRootMirrorInternal(reason: String, isError: Boolean) {
        val stream: RootMirrorStream?
        synchronized(rootMirrorLock) {
            stream = rootMirror
            rootMirror = null
            rootMirrorLive = false
            rootMirrorLastStopReason = reason
            if (stream != null) lastRootMirrorStats = runCatching { stream.stats() }.getOrNull()
            if (isError) rootMirrorLastError = reason
        }
        runCatching { stream?.stop() }
    }

    private fun onRootMirrorFirstFrame() {
        var changed = false
        synchronized(rootMirrorLock) {
            if (rootMirror == null || rootMirrorLive) return
            rootMirrorLive = true
            rootMirrorLastError = null
            changed = true
        }
        if (changed) {
            Log.i(TAG, "ROOT_MIRROR 首帧已解码到聊天卡 SurfaceView（display=$displayId）")
            runCatching { publishCurrent() }
        }
    }

    private fun onRootMirrorError(reason: String) {
        stopRootMirrorInternal(reason, isError = true)
        Log.w(TAG, "ROOT_MIRROR 失败：$reason（自动降级 ROOT_VIRTUAL_DISPLAY / Bitmap 帧泵）")
        runCatching { publishCurrent() }
    }

    private fun notifyPreviewSurfaceListener(surface: Surface?) {
        val listener = previewSurfaceListener ?: return
        runCatching { listener(surface) }
            .onFailure { Log.w(TAG, "预览 Surface 变更回调异常：" + it.message) }
    }

    /** 当前期望的输出目标（弹窗 > 卡片；已回退/ROOT_MIRROR 时一律 null = ImageReader）。必须在 previewLock 内调用。 */
    private fun desiredSurfaceLocked(): Surface? {
        if (gpuFallbackCommitted || previewSurfaceStale || rootMirrorRequested) return null
        dialogSurface?.takeIf { it.isValid }?.let { return it }
        cardSurface?.takeIf { it.isValid }?.let { return it }
        return null
    }

    private fun publishCurrent() {
        publish(
            open = display != null,
            pkg = targetPackage.orEmpty(),
            id = displayId,
            preview = _uiState.value.preview,
        )
    }

    /**
     * 按"当前期望"重新决定虚拟屏输出：有可用 SurfaceView → 直出；否则 → 旧 ImageReader 帧泵。
     * 必须在 previewLock 内调用（临时切 ImageReader 期间除外）。返回 true = 正在直出。
     */
    private fun applyOutputLocked(): Boolean {
        val vd = display ?: return false
        if (switchInProgress) return surfaceModeActive
        val want = desiredSurfaceLocked()
        if (want != null) {
            val ok = runCatching { vd.setSurface(want) }.isSuccess
            if (ok) {
                activeSurface = want
                surfaceModeActive = true
                runCatching { stopPreviewPump() }
                if (!surfaceVerified) scheduleSurfaceWatchdogLocked(want)
                publishSurfaceModeSoon()
                return true
            }
        }
        // 回到旧路径：**必须保证帧泵在跑**，否则画面停在最后一帧（白屏/卡死）。
        surfaceModeActive = false
        activeSurface = null
        reader?.let { ir -> runCatching { vd.setSurface(ir.surface) } }
        if (pumpScope == null) runCatching { startPreviewPump() }
        publishCurrent()
        return false
    }

    /**
     * 直出生效后**延后一点**再把 UI 切到 SurfaceView：SurfaceView 在没有 buffer 时是"透明洞"，
     * 立刻撤掉位图兜底层会闪一下桌面/上一屏。等 ~220ms（60fps 下首帧早到了）再撤，用户看不到闪烁。
     */
    private fun publishSurfaceModeSoon() {
        val scope = surfaceScope ?: return
        scope.launch {
            delay(220)
            synchronized(previewLock) {
                if (surfaceModeActive) publishCurrent()
            }
        }
    }

    /** 接上直出 Surface 后起一个 3 秒存活断言：验证不到帧就自动回退（用户无感，日志留原因）。 */
    private fun scheduleSurfaceWatchdogLocked(target: Surface) {
        if (surfaceVerified) return
        // 同一个目标已经在等验证、或在探测中（probe 收尾会再次进来）时不要重复排。
        if (surfaceWatchdogJob?.isActive == true && surfaceWatchdogTarget === target) return
        val scope = surfaceScope ?: return
        surfaceWatchdogJob?.cancel()
        surfaceWatchdogTarget = target
        surfaceWatchdogJob = scope.launch {
            delay(SURFACE_FRAME_TIMEOUT_MS)
            if (!surfaceModeActive || activeSurface !== target || gpuFallbackCommitted) return@launch
            val alive = probeFrameViaReader(target)
            if (alive) {
                surfaceVerified = true
                Log.i(TAG, "直出预览首帧验证通过（${SURFACE_FRAME_TIMEOUT_MS}ms 内检测到新帧）")
                return@launch
            }
            synchronized(previewLock) {
                if (!surfaceModeActive || activeSurface !== target) return@launch
                if (dialogSurface === target && cardSurface != null) {
                    // 只是弹窗那块不通：降级弹窗为静态快照，卡片直出继续跑。
                    dialogSurface = null
                    dialogFallbackState = true
                    Log.w(TAG, "放大弹窗 SurfaceView 3 秒无帧，改为静态快照")
                    applyOutputLocked()
                } else {
                    commitGpuFallbackLocked("接上 SurfaceView 后 3 秒内没有检测到任何一帧")
                }
            }
        }
    }

    /**
     * 直出存活探测：临时把输出切回 ImageReader，抓一帧证明"这条链路真的在产帧"，再切回 SurfaceView。
     * 为什么不用 PixelCopy：它在部分 ROM 上对 SurfaceView 不可靠；ImageReader 是我们自己的 buffer。
     */
    private suspend fun probeFrameViaReader(expected: Surface): Boolean = withContext(Dispatchers.IO) {
        val vd = display ?: return@withContext false
        val ir = reader ?: return@withContext false
        synchronized(previewLock) {
            if (switchInProgress || !surfaceModeActive || activeSurface !== expected) return@withContext false
            drainReaderLocked(ir)
            if (!runCatching { vd.setSurface(ir.surface) }.isSuccess) return@withContext false
            switchInProgress = true
        }
        var got = false
        try {
            val deadline = System.currentTimeMillis() + SURFACE_PROBE_WAIT_MS
            while (System.currentTimeMillis() < deadline) {
                val image = runCatching { ir.acquireLatestImage() }.getOrNull()
                if (image != null) {
                    runCatching {
                        decodeFull(image)?.let { bmp ->
                            synchronized(lock) {
                                lastBitmap = bmp
                                lastShotPath = null
                            }
                        }
                    }
                    runCatching { image.close() }
                    got = true
                    break
                }
                delay(50)
            }
        } finally {
            synchronized(previewLock) {
                switchInProgress = false
                runCatching { applyOutputLocked() }
            }
        }
        got
    }

    /** 判定本进程直出不可用 → 永久回退旧路径（日志标注原因；用户无感）。 */
    private fun commitGpuFallbackLocked(reason: String) {
        if (gpuFallbackCommitted) return
        gpuFallbackCommitted = true
        gpuFallbackReason = reason
        fallbackReasonText = reason
        dialogFallbackState = true
        cardSurface = null
        dialogSurface = null
        activeSurface = null
        surfaceModeActive = false
        surfaceWatchdogJob?.cancel()
        surfaceWatchdogJob = null
        surfaceWatchdogTarget = null
        Log.w(TAG, "预览已自动回退到 Bitmap 帧泵：$reason（本进程不再尝试直出）")
        applyOutputLocked()
    }

    private fun drainReaderLocked(ir: ImageReader) {
        while (true) {
            val image = runCatching { ir.acquireLatestImage() }.getOrNull() ?: break
            runCatching { image.close() }
        }
    }

    private fun cachedFullBitmap(): Bitmap? = synchronized(lock) { lastBitmap?.takeIf { !it.isRecycled } }

    /**
     * 弹窗快照（2026-10-30）：surface 直出时 Dialog 里不再挂第二块 SurfaceView（会黑块/卡死），
     * 改为"定期抓一帧静态图"：临时把输出切回 ImageReader 抓一帧再切回，失败用最近缓存。
     * 这样放大后也能看到点按/滑动的结果，且不存在 Dialog Surface 的竞态。
     */
    suspend fun previewBitmapForDialog(): Bitmap? =
        captureViaReaderTemporarily() ?: cachedFullBitmap()

    /**
     * 直出模式下抓一帧位图（backdisplay_screenshot 证据图 / 弹窗快照）：
     * 临时把虚拟屏输出切回 ImageReader，抓一帧后立刻切回 SurfaceView（画面只冻结极短时间）。
     * 抓不到就返回最近一帧缓存 —— 语义仍是"当前画面"，绝不返回空当成功。
     */
    private suspend fun captureViaReaderTemporarily(): Bitmap? = withContext(Dispatchers.IO) {
        val vd = display ?: return@withContext cachedFullBitmap()
        val ir = reader ?: return@withContext cachedFullBitmap()
        synchronized(previewLock) {
            if (switchInProgress) return@withContext cachedFullBitmap()
            drainReaderLocked(ir)
            if (!runCatching { vd.setSurface(ir.surface) }.isSuccess) return@withContext cachedFullBitmap()
            switchInProgress = true
        }
        var bmp: Bitmap? = null
        try {
            val deadline = System.currentTimeMillis() + SURFACE_PROBE_WAIT_MS
            while (System.currentTimeMillis() < deadline) {
                val image = runCatching { ir.acquireLatestImage() }.getOrNull()
                if (image != null) {
                    bmp = runCatching { decodeFull(image) }.getOrNull()
                    runCatching { image.close() }
                    break
                }
                delay(60)
            }
        } finally {
            synchronized(previewLock) {
                switchInProgress = false
                runCatching { applyOutputLocked() }
            }
        }
        val out = bmp ?: cachedFullBitmap()
        if (out != null) {
            synchronized(lock) {
                lastBitmap = out
                lastShotPath = null
            }
        }
        out
    }

    /** 新开一块虚拟屏前重置直出状态（进程级"已回退"标记保留 → 不反复尝试）。 */
    private fun resetSurfacePreviewState() {
        synchronized(previewLock) {
            surfaceWatchdogJob?.cancel()
            surfaceWatchdogJob = null
            surfaceWatchdogTarget = null
            cardSurface = null
            dialogSurface = null
            activeSurface = null
            surfaceModeActive = false
            surfaceVerified = false
            switchInProgress = false
            dialogFallbackState = false
            previewSurfaceStale = false
            fallbackReasonText = if (gpuFallbackCommitted) gpuFallbackReason else null
        }
        // ROOT_MIRROR 状态随新会话重置：旧流必须停（否则 screenrecord 还在对着旧 displayId 跑）。
        stopRootMirrorInternal("虚拟屏重开，重置 ROOT_MIRROR", isError = false)
        synchronized(rootMirrorLock) {
            rootMirrorRequested = false
            rootMirrorLive = false
            rootMirrorLastError = null
            rootMirrorLastStopReason = null
            lastRootMirrorStats = null
        }
        runCatching { surfaceScope?.cancel() }
        surfaceScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.IO,
        )
    }

    /** 关闭虚拟屏时清掉所有直出状态（Surface 本身由宿主销毁，不主动 release）。 */
    private fun closeSurfacePreview() {
        surfaceWatchdogJob?.cancel()
        surfaceWatchdogJob = null
        surfaceWatchdogTarget = null
        runCatching { surfaceScope?.cancel() }
        surfaceScope = null
        synchronized(previewLock) {
            cardSurface = null
            dialogSurface = null
            activeSurface = null
            surfaceModeActive = false
            surfaceVerified = false
            switchInProgress = false
            dialogFallbackState = false
            previewSurfaceStale = false
        }
        stopRootMirrorInternal("虚拟屏关闭", isError = false)
        synchronized(rootMirrorLock) {
            rootMirrorRequested = false
            rootMirrorLive = false
        }
        previewHostSurface = null
        notifyPreviewSurfaceListener(null)
    }

    /** 直接从 Image 采样生成小图：只分配约 2MB，避免每帧 8MB 全尺寸位图的 GC 压力。 */
    private fun decodeThumbnail(img: android.media.Image, maxWidth: Int): Bitmap? {
        val plane = img.planes[0]
        val srcW = img.width
        val srcH = img.height
        if (srcW <= 0 || srcH <= 0) return null
        val pixelStride = if (plane.pixelStride > 0) plane.pixelStride else 4
        val rowStride = plane.rowStride
        val step = ((srcW + maxWidth - 1) / maxWidth).coerceAtLeast(1)
        val outW = (srcW + step - 1) / step
        val outH = (srcH + step - 1) / step
        val buf = plane.buffer
        buf.order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val capacity = buf.capacity()
        val pixels = IntArray(outW * outH)
        var i = 0
        var y = 0
        while (y < srcH) {
            val rowStart = y * rowStride
            var x = 0
            while (x < srcW) {
                val off = rowStart + x * pixelStride
                if (off + 4 > capacity) break
                val v = buf.getInt(off)
                val r = v and 0xFF
                val g = (v ushr 8) and 0xFF
                val b = (v ushr 16) and 0xFF
                val a = (v ushr 24) and 0xFF
                pixels[i++] = (a shl 24) or (r shl 16) or (g shl 8) or b
                x += step
            }
            y += step
        }
        if (i <= 0) return null
        return Bitmap.createBitmap(pixels, 0, outW, outW, outH, Bitmap.Config.ARGB_8888)
    }

    private fun decodeFull(img: android.media.Image): Bitmap? {
        val plane = img.planes[0]
        val paddedWidth = if (plane.pixelStride > 0) plane.rowStride / plane.pixelStride else img.width
        val bmp = Bitmap.createBitmap(paddedWidth, img.height, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(plane.buffer)
        return if (paddedWidth != img.width) {
            val cropped = Bitmap.createBitmap(bmp, 0, 0, img.width, img.height)
            bmp.recycle()
            cropped
        } else {
            bmp
        }
    }

    /** 特权通道是否可用（root 或 Shizuku 的 shell）。不可用时返回可读原因。 */
    suspend fun privilegeProblem(): String? = withContext(Dispatchers.IO) {
        val r = runCatching { shell.exec("id -u", asRoot = true, timeoutMs = 8_000) }.getOrNull()
            ?: return@withContext "无法执行特权命令（ShellExecutor 异常）"
        val uid = (r.stdout + r.stderr).trim().lines().firstOrNull()?.trim().orEmpty()
        if (!r.ok || (uid != "0" && uid != "2000")) {
            return@withContext "后台虚拟屏需要 root（Magisk）或 Shizuku 授权；当前特权通道不可用" +
                "（id -u 结果：${uid.ifBlank { "空" }}）。可以在「我的 → 工具与终端环境」里查看状态。"
        }
        null
    }

    // ── 目标 App 任务归位（2026-11-01）：真机测试支撑函数 ──────────────────────

    /**
     * 跑一条需要 root/shell 的命令，返回 stdout+stderr。
     *
     * 注意：**不能复用 [PersistentRootShell]**（那是给 input 注入的小命令用的常驻 shell）——
     * dumpsys 这类大输出会被截断/读不全，导致"任务快照为空 → 误判目标没上屏"。
     */
    private suspend fun rootExec(command: String, timeoutMs: Long = 10_000): String {
        val r = runCatching { shell.exec(command, asRoot = true, timeoutMs = timeoutMs) }.getOrNull()
            ?: return ""
        return (r.stdout + r.stderr).trim()
    }

    /** 读一次 ActivityManager 的任务/显示器快照（解析交给 [VirtualDisplayTaskMover]）。 */
    private suspend fun taskSnapshot(): List<VirtualDisplayTaskMover.TaskOnDisplay> {
        val out = rootExec("dumpsys activity activities 2>/dev/null", 10_000)
        return VirtualDisplayTaskMover.parseTasks(out)
    }

    /**
     * 把目标 App 落在**别的显示器**上的任务搬回本虚拟屏；返回搬了几个。
     *
     * 仅作用于目标包，避免误搬 KAI/桌面等其它任务；命令失败只记日志不抛（尽力而为）。
     */
    private suspend fun pullEscapedTasksBack(): Int {
        val pkg = targetPackage?.takeIf { it.isNotBlank() } ?: return 0
        val id = displayId
        if (id < 0) return 0
        val escaped = VirtualDisplayTaskMover.escapedTaskIds(taskSnapshot(), pkg, id)
        if (escaped.isEmpty()) return 0
        var moved = 0
        escaped.forEach { taskId ->
            val out = rootExec("am display move-stack $taskId $id", 10_000)
            if (out.isBlank() || !out.contains("Exception")) {
                moved++
                Log.i(TAG, "目标 App($pkg) 的 task=$taskId 跑到主屏了，已搬回虚拟屏 display=$id")
            } else {
                Log.w(TAG, "搬回 task=$taskId 失败：" + out.take(180))
            }
        }
        return moved
    }

    /** 目标 App 进程是否还活着（虚拟屏上任务还在、但进程已崩溃时不能算"可用"）。 */
    suspend fun targetAlive(): Boolean = withContext(Dispatchers.IO) {
        val pkg = targetPackage?.takeIf { it.isNotBlank() } ?: return@withContext false
        rootExec("pidof $pkg", 5_000).trim().isNotEmpty()
    }

    /** 等目标 App 真正出现在本虚拟屏上（期间持续把逃逸任务搬回）。 */
    private suspend fun waitTargetOnDisplay(pkg: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (VirtualDisplayTaskMover.isOnDisplay(taskSnapshot(), pkg, displayId) && targetAlive()) return true
            if (pullEscapedTasksBack() > 0) continue
            Thread.sleep(250)
        }
        pullEscapedTasksBack()
        return VirtualDisplayTaskMover.isOnDisplay(taskSnapshot(), pkg, displayId) && targetAlive()
    }

    /** 会话存续期间每 1.2s 巡检一次：目标 App 的子 Activity 一旦落到主屏就搬回虚拟屏。 */
    private fun startDisplayWatcher() {
        stopDisplayWatcher()
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.IO,
        )
        displayWatcherScope = scope
        scope.launch {
            while (displayWatcherScope === scope && display != null) {
                delay(1_200)
                if (displayWatcherScope !== scope || display == null) break
                runCatching { pullEscapedTasksBack() }
                // 目标 App 崩溃/被系统结束时提示（不静默把最后一帧当实时画面）
                if (targetPackage?.isNotBlank() == true && !targetAlive()) {
                    lastOpenWarning = "目标 App 进程已退出（崩溃或被系统结束），虚拟屏画面可能停住。"
                }
            }
        }
    }

    private fun stopDisplayWatcher() {
        displayWatcherScope?.cancel()
        displayWatcherScope = null
    }

    /**
     * 创建虚拟屏并把 [packageName]/[component] 启动上去。
     *
     * @param preferredLandscape 目标 App 预判为横屏（自适应验证通道对 ActivityInfo.screenOrientation
     *   的判定）→ 直接按 1920×1080 建屏，避免横屏 App 被塞进竖屏屏里产生 letterbox 黑边。
     *   未预判到的横屏 App 由 [resizeVirtualDisplay] 在启动后补救。
     * @return null = 成功；非 null = 可读失败原因。
     */
    suspend fun open(
        packageName: String,
        component: String? = null,
        width: Int = DEFAULT_WIDTH,
        height: Int = DEFAULT_HEIGHT,
        dpi: Int = DEFAULT_DPI,
        preferredLandscape: Boolean = false,
    ): String? = withContext(Dispatchers.IO) {
        if (!busy.compareAndSet(false, true)) return@withContext "虚拟屏正忙（上一条操作还没结束）"
        lastOpenWarning = null
        try {
            // 上一轮若是特权通道开着，先彻底收掉（防虚拟屏/目标 App 残留、防迁回主屏）
            if (privilegedActive) teardownPrivileged()
            // 换目标/重开前先停掉上一个 App：否则释放旧屏时它的 Activity 会被系统迁回主屏
            // （真机踩过：设置页突然弹到用户前台）。这是 close() 之外的第二个兜底点。
            targetPackage?.let { old ->
                runCatching { rootExec("am force-stop $old", 10_000) }
            }
            closeInternal()
            // 新一轮虚拟屏：重置直出状态（进程级"已回退"标记会保留，不再反复尝试直出）。
            resetSurfacePreviewState()
            com.mobileagent.tools.RunContextHolder.conversationId?.let { if (it > 0) ownerConversationId = it }
            privilegeProblem()?.let { return@withContext it }
            // 2026-10-30：预览/验收统一尺寸（单一尺寸源）。
            // 默认竖屏 1080×1920；横屏 App 用 1920×1080，消除 letterbox 黑边。
            // 模型传的 width/height 不再生效：历史上允许任意尺寸 → 卡片 SurfaceView buffer
            // 与虚拟屏不一致，出现过右侧裁切/下半黑块（本函数末尾的日志会标出被忽略的尺寸）。
            val sizeW = if (preferredLandscape) LANDSCAPE_WIDTH else DEFAULT_WIDTH
            val sizeH = if (preferredLandscape) LANDSCAPE_HEIGHT else DEFAULT_HEIGHT
            val sizeDpi = DEFAULT_DPI
            if (com.mobileagent.BuildConfig.DEBUG && (width != sizeW || height != sizeH || dpi != sizeDpi)) {
                Log.i(TAG, "单一尺寸源：忽略调用方尺寸 ${width}x$height@$dpi → ${sizeW}x$sizeH@$sizeDpi")
            }
            this@VirtualDisplaySession.width = sizeW
            this@VirtualDisplaySession.height = sizeH
            this@VirtualDisplaySession.dpi = sizeDpi
            // 2026-11-01 通用方案：先试特权通道（root/Shizuku 建 TRUSTED 虚拟屏，所有 App/游戏通用），
            // 失败再回退旧的普通 App 建屏（旧通道在部分 Vulkan 游戏上会崩溃/子页面逃逸）。
            if (!debugForceLegacy) {
                val privErr = openPrivileged(sizeW, sizeH, sizeDpi, packageName, component)
                if (privErr == null) return@withContext null
                lastOpenWarning = "特权显示通道失败：$privErr（已回退普通虚拟屏；部分游戏可能无法渲染）"
                Log.w(TAG, lastOpenWarning!!)
            }
            val ir = ImageReader.newInstance(sizeW, sizeH, PixelFormat.RGBA_8888, 2)
            val dm = context.getSystemService(DisplayManager::class.java)
            val createFlags = if (debugFlagsOverride != 0) debugFlagsOverride else FLAGS
            val vd = runCatching {
                dm.createVirtualDisplay(
                    "kai-background-display",
                    sizeW,
                    sizeH,
                    sizeDpi,
                    ir.surface,
                    createFlags,
                    null,
                    Handler(Looper.getMainLooper()),
                )
            }.getOrElse { t ->
                runCatching { ir.close() }
                return@withContext "创建虚拟屏失败：" + (t.message ?: t.javaClass.simpleName) +
                    "（部分系统限制普通 App 建屏；此时只能改用前台界面验证）"
            }
            reader = ir
            display = vd
            displayId = vd.display.displayId
            targetPackage = packageName

            Thread.sleep(300) // 等 DisplayManager 把 display 注册进 AMS
            // 2026-11-01 真机：目标 App 若已经在别处运行，`am start --display` 只会把 intent 投给
            // 现有实例（Warning: delivered to currently running top-most instance），虚拟屏拿不到窗口
            // → 黑屏。启动前无条件 force-stop，保证是在本虚拟屏上冷启动。
            rootExec("am force-stop $packageName", 10_000)
            Thread.sleep(250)
            var launch = launchInternal(packageName, component)
            if (launch != null) {
                // 启动失败：别留一块空屏占资源
                closeInternal()
                publish(open = false, pkg = "", id = -1, preview = null, error = launch)
                return@withContext launch
            }
            // 真实校验：Activity 必须落在本虚拟屏（旧实现 grep 'displayId=' 会误判成功）。
            // 目标 App 的子 Activity（协议页/登录页）经常逃到主屏，这里先把它们搬回来。
            if (!waitTargetOnDisplay(packageName, 3_000)) {
                // 自愈重试一次：彻底停掉再冷启动（真机经验：首次启动偶发把窗口甩回主屏）
                rootExec("am force-stop $packageName", 10_000)
                Thread.sleep(300)
                launch = launchInternal(packageName, component)
                if (launch != null) {
                    closeInternal()
                    publish(open = false, pkg = "", id = -1, preview = null, error = launch)
                    return@withContext launch
                }
                if (!waitTargetOnDisplay(packageName, 3_000)) {
                    closeInternal()
                    val msg = "目标 App 启动后没有出现在虚拟屏上（可能被系统拒绝在副屏运行，或它自己把窗口甩回主屏）。" +
                        "已停止，没有冒充成功。"
                    publish(open = false, pkg = "", id = -1, preview = null, error = msg)
                    return@withContext msg
                }
            }
            // 会话存续期间持续巡检：目标 App 后续再开子 Activity 跑到主屏也搬回来。
            startDisplayWatcher()
            Thread.sleep(2_000) // 等首帧渲染 + 暴露"启动即崩"（普通 App 通常够；游戏可再多等）
            // 崩溃/被杀检测：任务行可能还挂在 dumpsys 里，但进程没了 → 不准当成功。
            if (!targetAlive()) {
                val msg = "$packageName 在虚拟屏上启动后进程已退出（原生崩溃/被系统结束），无法后台渲染。" +
                    "可查看崩溃日志；这个 App 在当前机型上可能需要前台运行或其它方式验证。"
                closeInternal()
                publish(open = false, pkg = "", id = -1, preview = null, error = msg)
                return@withContext msg
            }
            val preview = previewBitmap()
            if (preview == null && !surfaceModeActive) {
                lastOpenWarning = "目标 App 已上虚拟屏，但没有取到画面（游戏/DRM/固件限制常见）。" +
                    "可稍后 backdisplay_screenshot 再看；若持续黑屏，这个 App 在当前机型上无法后台渲染。"
                Log.w(TAG, lastOpenWarning!!)
            }
            publish(open = true, pkg = packageName, id = displayId, preview = preview)
            startPreviewPump()
            null
        } finally {
            busy.set(false)
        }
    }

    /** 解析 App 的启动 Activity（package/Activity）；失败返回 null（调用方退回包名启动）。 */
    private fun resolveLauncherComponent(packageName: String): String? {
        val pm = runCatching { context.packageManager }.getOrNull() ?: return null
        runCatching {
            pm.getLaunchIntentForPackage(packageName)?.component?.let { c ->
                return c.packageName + "/" + c.className
            }
        }
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(packageName)
        val infos = runCatching { pm.queryIntentActivities(intent, 0) }.getOrNull().orEmpty()
        val info = infos.firstOrNull()?.activityInfo ?: return null
        return info.packageName + "/" + info.name
    }


    /** 把另一个 App 启动到已存在的虚拟屏（换目标用）。 */
    suspend fun launch(packageName: String, component: String? = null): String? = withContext(Dispatchers.IO) {
        if (display == null) return@withContext "虚拟屏还没打开。先 backdisplay_open。"
        val old = targetPackage
        if (!old.isNullOrBlank() && old != packageName) {
            // 换目标先停掉旧 App，避免旧 Activity 在屏上残留/释放时迁回主屏
            runCatching { rootExec("am force-stop $old", 10_000) }
        }
        // 2026-11-01：新目标若已在别处运行，`am start --display` 会被投给旧实例 → 虚拟屏黑屏。
        // 先无条件停掉，再冷启动到本虚拟屏（系统进程停不掉时由 waitTargetOnDisplay 搬回来）。
        runCatching { rootExec("am force-stop $packageName", 10_000) }
        Thread.sleep(200)
        val err = launchInternal(packageName, component)
        if (err != null) return@withContext err
        if (!waitTargetOnDisplay(packageName, 3_000)) {
            pullEscapedTasksBack()
            if (!VirtualDisplayTaskMover.isOnDisplay(taskSnapshot(), packageName, displayId)) {
                return@withContext "把 $packageName 启动到虚拟屏失败：没有窗口落到虚拟屏（可能被系统拒绝在副屏运行）"
            }
        }
        startDisplayWatcher()
        null
    }

    private suspend fun launchInternal(packageName: String, component: String?): String? {
        val id = displayId
        // 2026-11-01 真机：只给包名时 `am start -a MAIN -c LAUNCHER <pkg>` 不稳定
        // （“unable to resolve Intent … pkg=com.zc.warfare”，带 component 才成功）。
        // 这里先用 PackageManager 解析启动 Activity，再拼 `-n`，避免工具调用方必须自己找组件。
        val resolved = component ?: resolveLauncherComponent(packageName)
        val cmd = launchCommandFor(id, packageName, resolved)
        val r = runCatching { shell.exec(cmd, asRoot = true, timeoutMs = 20_000) }.getOrNull()
            ?: return "启动命令执行失败（ShellExecutor 异常）"
        val out = (r.stdout + r.stderr).trim()
        // am start 成功时会打印 "Starting: Intent {...}"；失败会带 Exception/SecurityException。
        // 2026-11-01：若打印 "delivered to currently running top-most instance"，说明 App 已在别处
        // 运行、intent 被投给旧实例。**这里不算失败**：调用方的 waitTargetOnDisplay 会通过
        // `am display move-stack` 把任务搬回虚拟屏（系统 App 的进程无法 force-stop 时靠这条兜底）。
        return if (r.ok && out.contains("Starting: Intent")) {
            targetPackage = packageName
            null
        } else {
            "把 $packageName 启动到虚拟屏失败：" +
                out.lineSequence().firstOrNull { it.contains("Exception") || it.contains("Error") }
                    ?.take(240)
                    ?: out.take(240)
        }
    }

    /**
     * 轻量预览：取一帧（优先新帧，没有就返回缓存的当前画面），**不落盘**。
     * 聊天内的虚拟屏卡片用它做周期刷新。
     */
    suspend fun previewBitmap(): Bitmap? {
        if (privilegedActive) {
            // 特权模式没有本进程 ImageReader：从守护进程取一帧 JPEG（弹窗/诊断用，取高清一档）。
            return privilegedClient.captureJpeg(1080, 90)
                ?: synchronized(lock) { lastBitmap?.takeIf { !it.isRecycled } }
        }
        if (surfaceModeActive) {
            // 2026-10-30 GPU 直出：聊天卡由 SurfaceView 直接出画面，不需要位图。这里主要服务
            // ① 放大弹窗降级成静态快照时要"现在"的画面；② 调试/诊断要看一张位图。
            return captureViaReaderTemporarily() ?: cachedFullBitmap()
        }
        val ir = reader ?: return null
        val fresh = withContext(Dispatchers.IO) {
            var image: android.media.Image? = null
            val deadline = System.currentTimeMillis() + 500
            while (System.currentTimeMillis() < deadline) {
                image = runCatching { ir.acquireLatestImage() }.getOrNull()
                if (image != null) break
                Thread.sleep(60)
            }
            if (image == null) return@withContext null
            image.use { img ->
                val plane = img.planes[0]
                val paddedWidth = if (plane.pixelStride > 0) plane.rowStride / plane.pixelStride else img.width
                val bmp = Bitmap.createBitmap(paddedWidth, img.height, Bitmap.Config.ARGB_8888)
                bmp.copyPixelsFromBuffer(plane.buffer)
                if (paddedWidth != img.width) {
                    val cropped = Bitmap.createBitmap(bmp, 0, 0, img.width, img.height)
                    bmp.recycle()
                    cropped
                } else {
                    bmp
                }
            }
        }
        if (fresh != null) {
            // 2026-10-30 真机日志实证（conv-44）：预览卡周期性取帧会把静态画面仅有的几帧消费掉，
            // 而这里原来没有写回缓存 → 紧接着的 backdisplay_screenshot 一直"截不到画面"（连续失败 3 次）。
            // 预览帧必须进缓存；旧帧**不主动 recycle**（可能仍被聊天卡片持有并正在绘制，recycle 会崩）。
            synchronized(lock) {
                lastBitmap = fresh
                lastShotPath = null
            }
            return fresh
        }
        return synchronized(lock) { lastBitmap?.takeIf { !it.isRecycled } }
    }

    /** 截虚拟屏当前画面并落盘（后台截图；不依赖 MediaProjection）。 */
    suspend fun screenshot(): Triple<String, Int, Int>? {
        if (privilegedActive) return screenshotPrivileged()
        if (!isOpen()) return null
        // 直出模式下临时把输出切回 ImageReader 抓一帧（证据图保持虚拟屏原始分辨率 1080x1920）；
        // 位图模式走原来的 ImageReader 轮询。抓不到时都返回最近一帧缓存（语义仍是"当前画面"）。
        val bmp = (if (surfaceModeActive) captureViaReaderTemporarily() else captureFrameFromReader())
            ?: return null
        val dir = runCatching {
            val convId = com.mobileagent.tools.RunContextHolder.conversationId
            com.mobileagent.data.repo.KaiHome.sessionDir(context, convId).resolve("backdisplay").apply { mkdirs() }
        }.getOrElse { File(context.getExternalFilesDir(null) ?: context.filesDir, "backdisplay").apply { mkdirs() } }
        val file = File(dir, "backdisplay-" + System.currentTimeMillis() + ".png")
        withContext(Dispatchers.IO) {
            runCatching { FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        }
        val w = bmp.width
        val h = bmp.height
        return if (file.isFile && file.length() > 0) {
            // 留作缓存（下次静止画面直接复用）。
            // 旧帧**不 recycle**：聊天预览卡可能仍持有它并正在绘制，recycle 会触发
            // "Canvas: trying to use a recycled bitmap" / 原生崩溃；交给 GC 回收即可。
            synchronized(lock) {
                lastBitmap = bmp
                lastShotPath = file.absolutePath
            }
            Triple(file.absolutePath, w, h)
        } else {
            bmp.recycle()
            null
        }
    }

    /** 位图模式（旧路径原样保留）：从 ImageReader 抓一帧；画面静止不产新帧时返回缓存。 */
    private suspend fun captureFrameFromReader(): Bitmap? {
        val ir = reader ?: return cachedFullBitmap()
        val fresh = withContext(Dispatchers.IO) {
            val deadline = System.currentTimeMillis() + 1_500
            var image: android.media.Image? = null
            while (System.currentTimeMillis() < deadline) {
                image = runCatching { ir.acquireLatestImage() }.getOrNull()
                if (image != null) break
                Thread.sleep(80)
            }
            // 画面静止 → 不产新帧：返回最近一帧（这就是当前画面）
            if (image == null) {
                return@withContext lastBitmap?.takeIf { !it.isRecycled }
            }
            image.use { img ->
                val plane = img.planes[0]
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride
                val paddedWidth = if (pixelStride > 0) rowStride / pixelStride else img.width
                val bitmap = Bitmap.createBitmap(paddedWidth, img.height, Bitmap.Config.ARGB_8888)
                bitmap.copyPixelsFromBuffer(plane.buffer)
                if (paddedWidth != img.width) {
                    val cropped = Bitmap.createBitmap(bitmap, 0, 0, img.width, img.height)
                    bitmap.recycle()
                    cropped
                } else {
                    bitmap
                }
            }
        }
        return fresh ?: cachedFullBitmap()
    }

    suspend fun tap(x: Int, y: Int): String? =
        if (privilegedActive) privilegedClient.tap(x, y) else inputCommand("tap $x $y")

    suspend fun swipe(fromX: Int, fromY: Int, toX: Int, toY: Int, durationMs: Int = 300): String? =
        if (privilegedActive) {
            privilegedClient.swipe(fromX, fromY, toX, toY, durationMs.coerceIn(50, 3000))
        } else {
            inputCommand("swipe $fromX $fromY $toX $toY ${durationMs.coerceIn(50, 3000)}")
        }

    private suspend fun inputCommand(rest: String): String? = withContext(Dispatchers.IO) {
        if (display == null) return@withContext "虚拟屏还没打开。先 backdisplay_open。"
        val cmd = "input -d $displayId $rest"
        val t0 = System.currentTimeMillis()
        // 2026-10-30 用户要求"点哪里马上有反应"：改走常驻 root 输入通道（只 fork input，
        // 不再每次起 su+shell，真机 audit 旧路径约 150ms/次）；不可用时回退一次性 exec。
        val persistent = runCatching { PersistentRootShell.run(cmd, 12_000) }.getOrNull()
        val out: String
        if (persistent != null) {
            out = persistent.trim()
        } else {
            val r = runCatching { shell.exec(cmd, asRoot = true, timeoutMs = 12_000) }.getOrNull()
                ?: return@withContext "输入注入命令执行失败"
            out = (r.stdout + r.stderr).trim()
        }
        android.util.Log.i(
            "KAI_INPUT",
            "输入注入耗时 ${System.currentTimeMillis() - t0}ms（${if (persistent != null) "常驻" else "回退"}）: $rest",
        )
        // 帧泵会在 ~100ms 内自动发布新画面；这里立刻推一张缓存缩略图，避免点击后短暂无反馈。
        synchronized(lock) { lastBitmap }?.takeIf { !it.isRecycled }?.let { full ->
            val w = 480
            val thumb = runCatching {
                if (full.width <= w) full
                else Bitmap.createScaledBitmap(full, w, (full.height * w / full.width).coerceAtLeast(1), true)
            }.getOrNull() ?: full
            publish(open = true, pkg = targetPackage.orEmpty(), id = displayId, preview = thumb)
        }
        if (out.isEmpty()) null else "输入注入可能失败：$out"
    }

    /** 目标 App 当前是否还在虚拟屏上（给模型/验收做证据）。 */
    suspend fun activityOnDisplay(): Boolean = withContext(Dispatchers.IO) {
        val id = displayId
        val pkg = targetPackage?.takeIf { it.isNotBlank() } ?: return@withContext false
        if (id < 0) return@withContext false
        // 2026-11-01 修复：旧实现 `grep -c 'displayId=$id'` 会把 dumpsys 里任意包含该串的行
        // （配置/窗口等）算成命中 → "活动窗口在虚拟屏上"长期误报 true。现在按"显示器分节里的
        // 目标包任务"判定（与自愈搬运同一份解析，见 [VirtualDisplayTaskMover]）。
        VirtualDisplayTaskMover.isOnDisplay(taskSnapshot(), pkg, id)
    }

    /**
     * 关闭虚拟屏。**先停目标 App**，再释放显示 —— 否则系统会把屏上的 Activity
     * 迁移回主屏（真机实测：会突然弹到用户前台）。
     */
    suspend fun close(): String = withContext(Dispatchers.IO) {
        if (privilegedActive) {
            val msg = runCatching { privilegedClient.closeDisplay() }.getOrNull()
            privilegedClient.shutdown()
            privilegedActive = false
            stopPrivilegedPump()
            closeInternal()
            return@withContext msg ?: "特权虚拟屏已释放"
        }
        val id = displayId
        val pkgs = LinkedHashSet<String>()
        targetPackage?.takeIf { it.isNotBlank() }?.let { pkgs.add(it) }
        // 2026-10-30 真机复现：目标 App 在虚拟屏上又打开了**别的包**（例如 ColorOS 启动器的
        // com.android.launcher 设置页），只 force-stop 最初的目标包不够——释放虚拟屏时系统会把
        // 那个 Activity 迁回主屏，用户看到的就是"验证突然切屏跳走"。
        // 修法：释放前把该 display 上**真实的**所有包都 force-stop（2026-11-01 改成解析
        // [VirtualDisplayTaskMover] 的分节任务，旧实现 grep 任意 displayId= 行会误杀其它显示器的包）。
        runCatching {
            taskSnapshot().filter { it.displayId == id }.forEach { pkgs.add(it.packageName) }
        }
        pkgs.remove("com.KAI.ai")
        val stopped = pkgs.filter { it.isNotBlank() }
        stopped.forEach { p ->
            runCatching { rootExec("am force-stop $p", 10_000) }
        }
        // 给 AMS 一点时间完成 force-stop，再释放显示（否则个别 ROM 仍会迁移 activity）。
        if (stopped.isNotEmpty()) runCatching { Thread.sleep(300) }
        closeInternal()
        if (stopped.isEmpty()) "虚拟屏已释放" else "已停止 ${stopped.joinToString("、")}；虚拟屏已释放"
    }

    /**
     * 任务结束收尾：只关**本会话**的虚拟屏。
     * 多会话并行时按"最后一个收尾者"统一关闭会误关别的会话正在验证的目标（真机踩过）。
     * owner=0（未知）时保持旧行为（关）。
     */
    suspend fun closeIfOwnedBy(conversationId: Long) {
        val owner = ownerConversationId
        if (owner == 0L || owner == conversationId) close()
    }

    private fun closeInternal() {
        if (privilegedActive) {
            // 兜底收尾（正常路径走 close()）：异步结束守护进程，避免孤儿虚拟屏/目标 App 残留。
            privilegedActive = false
            stopPrivilegedPump()
            val scope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + Dispatchers.IO,
            )
            scope.launch {
                runCatching { privilegedClient.closeDisplay() }
                privilegedClient.shutdown()
            }
        }
        stopDisplayWatcher()
        lastOpenWarning = null
        closeSurfacePreview()
        stopPreviewPump()
        runCatching { (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager) }
        runCatching { display?.release() }
        runCatching { reader?.close() }
        display = null
        reader = null
        displayId = -1
        targetPackage = null
        ownerConversationId = 0L
        synchronized(lock) {
            // 不 recycle：释放瞬间卡片可能仍在绘制上一帧（recycle 会崩），交给 GC。
            lastBitmap = null
            lastShotPath = null
        }
        publish(open = false, pkg = "", id = -1, preview = null)
    }
}

/**
 * 虚拟屏启动命令（纯函数，可单测）：有组件用 `-n`，否则退回包名 MAIN/LAUNCHER。
 * 2026-11-01：只给包名的启动方式在部分机型上会 “unable to resolve Intent”，
 * 调用方应先解析启动 Activity 再传入。
 */
internal fun launchCommandFor(displayId: Int, packageName: String, component: String?): String =
    if (!component.isNullOrBlank()) {
        "am start --display " + displayId + " -n " + component
    } else {
        "am start --display " + displayId + " -a android.intent.action.MAIN " +
            "-c android.intent.category.LAUNCHER " + packageName
    }
