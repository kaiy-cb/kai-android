package com.mobileagent.execution

/** fps 统计窗口：最近 2 秒的帧时间戳。 */
private const val FPS_WINDOW_MS = 2_000L

/** 帧时间戳最多保留多少个（限制内存）。 */
private const val MAX_FRAME_SAMPLES = 600

/**
 * **ROOT_MIRROR 流的统计**（纯逻辑、不依赖 Android → JVM 单测覆盖；2026-10-30 POC）。
 *
 * 为什么单独抽出来：真机验收时最关键的三个数字是 **fps / 首帧延迟 / 字节吞吐**。
 * 把它们从 MediaCodec / 进程 / SurfaceView 那些 Android 依赖里拆出来，就能用单测锁住
 * "帧数怎么算、fps 窗口怎么滚、错误只记一次"这些容易被改坏的细节。
 *
 * 线程模型：所有方法都用同一把锁（流读取线程、codec 回调线程、诊断线程都会打点）。
 */
class RootMirrorStats {

    /** 诊断/调试用的不可变快照。 */
    data class Snapshot(
        val startedAtMs: Long,
        val transport: String,
        val bytesRead: Long,
        val accessUnits: Int,
        val framesSubmitted: Int,
        val framesRendered: Int,
        val droppedFrames: Int,
        val errorCount: Int,
        val lastError: String?,
        val firstFrameAtMs: Long,
        val lastFrameAtMs: Long,
        val stoppedAtMs: Long,
        val fps: Float,
    ) {
        /** 首帧延迟（从 start 到第一帧渲染出来）；-1 = 还没出过帧。 */
        val firstFrameLatencyMs: Long
            get() = if (framesRendered > 0) firstFrameAtMs - startedAtMs else -1L

        fun render(): String = buildString {
            appendLine("transport=$transport bytes=$bytesRead au=$accessUnits")
            appendLine(
                "frames=${framesRendered}/${framesSubmitted} dropped=$droppedFrames " +
                    "fps=${String.format(java.util.Locale.US, "%.1f", fps)} 首帧延迟=${firstFrameLatencyMs}ms",
            )
            appendLine("errors=$errorCount lastError=" + (lastError ?: "-"))
        }
    }

    private val frameTimes = java.util.ArrayDeque<Long>()
    private var startedAtMs = 0L
    private var transport = "none"
    private var bytesRead = 0L
    private var accessUnits = 0
    private var framesSubmitted = 0
    private var framesRendered = 0
    private var droppedFrames = 0
    private var errorCount = 0
    private var lastError: String? = null
    private var firstFrameAtMs = 0L
    private var lastFrameAtMs = 0L
    private var stoppedAtMs = 0L

    @Synchronized
    fun start(nowMs: Long = System.currentTimeMillis(), transport: String = "none") {
        this.startedAtMs = nowMs
        this.transport = transport
        bytesRead = 0L
        accessUnits = 0
        framesSubmitted = 0
        framesRendered = 0
        droppedFrames = 0
        errorCount = 0
        lastError = null
        firstFrameAtMs = 0L
        lastFrameAtMs = 0L
        stoppedAtMs = 0L
        frameTimes.clear()
    }

    @Synchronized
    fun onTransport(name: String) {
        transport = name
    }

    @Synchronized
    fun onBytes(count: Long) {
        if (count > 0) bytesRead += count
    }

    @Synchronized
    fun onAccessUnit() {
        accessUnits++
    }

    /** 一帧送进解码器（可能因为输入队列满被丢，见 [onDropped]）。 */
    @Synchronized
    fun onSubmit() {
        framesSubmitted++
    }

    /** 解码器**真的渲染出一帧**（fps / 首帧延迟只认这个）。 */
    @Synchronized
    fun onFrame(nowMs: Long = System.currentTimeMillis()) {
        framesRendered++
        if (firstFrameAtMs == 0L) firstFrameAtMs = nowMs
        lastFrameAtMs = nowMs
        frameTimes.addLast(nowMs)
        pruneBefore(nowMs - FPS_WINDOW_MS)
        while (frameTimes.size > MAX_FRAME_SAMPLES) frameTimes.pollFirst()
    }

    private fun pruneBefore(cutoffMs: Long) {
        while (true) {
            val oldest = frameTimes.peekFirst() ?: return
            if (oldest >= cutoffMs) return
            frameTimes.pollFirst()
        }
    }

    @Synchronized
    fun onDropped() {
        droppedFrames++
    }

    @Synchronized
    fun onError(message: String) {
        errorCount++
        lastError = message
    }

    @Synchronized
    fun onStop(nowMs: Long = System.currentTimeMillis()) {
        if (stoppedAtMs == 0L) stoppedAtMs = nowMs
    }

    @Synchronized
    fun snapshot(nowMs: Long = System.currentTimeMillis()): Snapshot = Snapshot(
        startedAtMs = startedAtMs,
        transport = transport,
        bytesRead = bytesRead,
        accessUnits = accessUnits,
        framesSubmitted = framesSubmitted,
        framesRendered = framesRendered,
        droppedFrames = droppedFrames,
        errorCount = errorCount,
        lastError = lastError,
        firstFrameAtMs = firstFrameAtMs,
        lastFrameAtMs = lastFrameAtMs,
        stoppedAtMs = stoppedAtMs,
        fps = computeFpsLocked(nowMs),
    )

    /** fps = 最近 2 秒窗口内 (帧数-1) / (最后一帧-第一帧)；不足 2 帧按 0。 */
    private fun computeFpsLocked(nowMs: Long): Float {
        pruneBefore(nowMs - FPS_WINDOW_MS)
        if (frameTimes.size < 2) return 0f
        val first = frameTimes.peekFirst() ?: return 0f
        val last = frameTimes.peekLast() ?: return 0f
        val span = last - first
        if (span <= 0L) return 0f
        return (frameTimes.size - 1) * 1000f / span
    }
}
