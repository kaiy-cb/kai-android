package com.mobileagent.execution

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * **ROOT_MIRROR 预览传输（2026-10-30 POC）**：把一块虚拟屏（displayId）的画面用 root
 * `screenrecord --output-format h264` 编码成 H264 流，App 端用 [MediaCodec] 硬解到聊天卡的
 * SurfaceView —— 绕开 ImageReader 取帧（旧路径被解码限速到约 8fps），也绕开
 * `VirtualDisplay.setSurface` 直出在部分 ROM 上的限制。
 *
 * 数据链路：
 * ```
 * root: screenrecord --display-id N --output-format h264  ──(stdout 或 FIFO)──▶  App 读取
 *        ──▶ H264AccessUnitParser（Annex-B / AVCC → 访问单元）──▶ MediaCodec(video/avc)
 *        ──▶ 聊天卡 SurfaceView
 * ```
 *
 * 两种取流方式（本机都实现，实际用了哪种记在 [stats] 的 transport 里）：
 * 1. **stdout**：`screenrecord ... -`（若该 ROM 支持 `-` 即直接读进程 stdout）；
 * 2. **FIFO**：`mkfifo /data/local/tmp/kai-mirror-<ts>.h264` + `screenrecord ... <fifo>` 写、
 *    `su -c cat <fifo>` 读（AOSP screenrecord 只认文件名时的兜底）。
 *
 * 失败纪律（用户拍板"不可用自动降级"）：
 * - 任何失败都通过 `onError(可读原因)` 回调一次，**不崩、不抛给调用方**；
 * - 启动后 5 秒还没渲染出第一帧 → 判定失败（[FIRST_FRAME_TIMEOUT_MS]）；
 * - [stop] 幂等、有界（≤3 秒），杀进程/释放 codec/删临时文件；进程还额外带 KAI_RUN_TAG，
 *   万一 stop 没跑到，任务级 BackgroundCleanup 也能按 tag 收掉。
 *
 * 线程模型：读流线程（解析）、MediaCodec 回调线程（喂/取）、cleanup 线程（释放），
 * 与调用方（UI/DebugRunner）之间只有 volatile 状态与回调。
 */
class RootMirrorStream {

    companion object {
        private const val TAG = "KAI_ROOT_MIRROR"
        private const val MIME_TYPE = "video/avc"

        /** 编码码率（8Mbps，1080p 画面够用且不压垮 root 进程）。 */
        private const val BIT_RATE = 8_000_000

        /** screenrecord 单次最长录制秒数（AOSP 上限 180；到点流会结束 → 由上层决定是否重启）。 */
        private const val TIME_LIMIT_SEC = 180

        /** 启动后多久还没解出第一帧就判定失败（用户要求 5 秒无帧 = 失败）。 */
        const val FIRST_FRAME_TIMEOUT_MS = 5_000L

        /** 临时文件目录（root 可写、App 不可直接读 → 用 root 命令清理）。 */
        private const val TMP_DIR = "/data/local/tmp"

        /** 探测 stdout 方式是否可用：等这么久还没字节就判定不支持，切 FIFO。 */
        private const val STDOUT_PROBE_MS = 1_200L

        /** 输入队列长度（低延迟优先：满了丢最旧的帧，不积压）。 */
        private const val MAX_INPUT_QUEUE = 12

        /** 还没拿到 SPS/PPS 时最多暂存多少个访问单元。 */
        private const val MAX_PENDING_AUS = 32
    }

    /** 对外统计（诊断/DebugRunner 用）。 */
    data class Stats(
        val live: Boolean,
        val lastError: String?,
        val snapshot: RootMirrorStats.Snapshot,
    )

    private val stats = RootMirrorStats()
    private val parser = H264AccessUnitParser()
    private val uniqueId = "kai-mirror-" + System.currentTimeMillis()

    private val stopped = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private val errorReported = AtomicBoolean(false)
    private val firstFrameLatch = CountDownLatch(1)
    private val frameQueue = ArrayBlockingQueue<ByteArray>(MAX_INPUT_QUEUE)
    private val availableInput = ArrayDeque<Int>()
    private val pendingAus = ArrayDeque<Pair<ByteArray, Boolean>>()
    private val codecLock = Any()
    private val cleanupExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kai-mirror-cleanup").apply { isDaemon = true }
    }
    private val readerGeneration = AtomicInteger(0)
    private val onErrorRef = AtomicReference<((String) -> Unit)?>(null)
    private val onFirstFrameRef = AtomicReference<(() -> Unit)?>(null)
    private val pidFiles = java.util.Collections.synchronizedList(ArrayList<String>())

    @Volatile private var stdoutProcess: Process? = null
    @Volatile private var writerProcess: Process? = null
    @Volatile private var readerProcess: Process? = null
    @Volatile private var readerThread: Thread? = null
    @Volatile private var stderrThread: Thread? = null
    @Volatile private var watchdogThread: Thread? = null
    @Volatile private var fifoPath: String? = null
    @Volatile private var decoder: MediaCodec? = null
    @Volatile private var codecThread: HandlerThread? = null
    @Volatile private var codecHandler: Handler? = null
    @Volatile private var targetSurface: Surface? = null
    @Volatile private var running = false
    private val cleanedUp = AtomicBoolean(false)
    private var targetWidth = 0
    private var targetHeight = 0
    private var frameIndex = 0L
    private val stderrTail = StringBuilder()

    /** 是否已经解出第一帧（判断"ROOT_MIRROR 可用"的唯一标准）。 */
    fun isLive(): Boolean = !stopped.get() && firstFrameLatch.count == 0L

    fun isRunning(): Boolean = running && !stopped.get()

    /** 等待第一帧渲染出来；返回 true = 5 秒（或指定窗口）内成功出帧。 */
    fun awaitFirstFrame(timeoutMs: Long): Boolean {
        if (isLive()) return true
        return runCatching {
            firstFrameLatch.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        }.getOrDefault(false) && !stopped.get()
    }

    fun stats(): Stats {
        val snapshot = stats.snapshot()
        return Stats(live = isLive(), lastError = snapshot.lastError, snapshot = snapshot)
    }

    /**
     * 启动 ROOT_MIRROR 流。
     *
     * @param displayId 目标虚拟屏 id（[VirtualDisplaySession.displayId]）
     * @param width/height 虚拟屏尺寸（screenrecord `--size`，与 display 一致避免缩放）
     * @param surface 解码输出目标（聊天卡 SurfaceView 的 Surface）
     * @param onError 失败回调（**只回调一次**；调用方据此降级）
     * @return true = 已经起流（不代表已出帧，出帧看 [awaitFirstFrame]）
     */
    fun start(
        displayId: Int,
        width: Int,
        height: Int,
        surface: Surface,
        onError: (String) -> Unit = {},
        onFirstFrame: (() -> Unit)? = null,
    ): Boolean {
        if (running || stopRequested.get()) return false
        if (displayId < 0 || width <= 0 || height <= 0 || !surface.isValid) {
            notifyError("ROOT_MIRROR 参数非法（displayId=$displayId, ${width}x${height}, surfaceValid=${surface.isValid}）")
            return false
        }
        targetSurface = surface
        targetWidth = width
        targetHeight = height
        onErrorRef.set(onError)
        onFirstFrameRef.set(onFirstFrame)
        running = true
        stats.start(transport = "none")
        return try {
            val ok = startStdout(displayId, width, height) || startFifo(displayId, width, height)
            if (ok) {
                startWatchdog()
                Log.i(
                    TAG,
                    "ROOT_MIRROR 已起流：display=$displayId ${width}x$height 方式=${stats.snapshot().transport}",
                )
                true
            } else {
                notifyError("screenrecord 启动失败（stdout / FIFO 两种方式都不可用；需要 root）")
                false
            }
        } catch (t: Throwable) {
            notifyError("ROOT_MIRROR 启动异常：" + (t.message ?: t.javaClass.simpleName))
            false
        }
    }

    /**
     * 停止并释放（**异步、幂等、绝不阻塞调用方**）：codec/进程/临时文件都在 cleanup 线程里收。
     * 为什么异步：SurfaceView 的 surfaceDestroyed/onRelease 在 UI 线程回调，同步等 codec.release()
     * 有 ANR 风险；清理线程本身有界（每条 root 命令都带超时）。
     */
    fun stop() {
        if (!stopRequested.compareAndSet(false, true)) return
        stopped.set(true)
        running = false
        stats.onStop()
        runCatching { cleanupExecutor.execute { stopInternal() } }
    }

    // ────────────────────────────────────────────────────────────────────────
    // 起流：stdout 优先，失败切 FIFO
    // ────────────────────────────────────────────────────────────────────────

    private fun startStdout(displayId: Int, width: Int, height: Int): Boolean {
        val command = buildScreenrecordCommand(displayId, width, height, output = "-")
        val process = runCatching { spawnRoot(command) }.getOrNull() ?: return false
        stdoutProcess = process
        val firstBytes = startReader(process, "stdout")
        val gotBytes = runCatching {
            firstBytes.await(STDOUT_PROBE_MS, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (gotBytes) {
            stats.onTransport("stdout")
            return true
        }
        // 该 ROM 的 screenrecord 不支持 `-`（或直接失败）：杀掉，改 FIFO。
        readerGeneration.incrementAndGet()
        runCatching { process.destroyForcibly() }
        stdoutProcess = null
        stats.onTransport("stdout-unsupported")
        Log.i(TAG, "screenrecord 的 stdout（`-`）方式不可用，改用 FIFO")
        return false
    }

    private fun startFifo(displayId: Int, width: Int, height: Int): Boolean {
        val fifo = "$TMP_DIR/$uniqueId.h264"
        fifoPath = fifo
        rootExec("rm -f $fifo; mkfifo -m 666 $fifo", 4_000)
        if (!rootExec("test -p $fifo && echo KAI_FIFO_OK", 3_000).contains("KAI_FIFO_OK")) {
            stats.onTransport("fifo-create-failed")
            Log.w(TAG, "FIFO 创建失败：$fifo（/data/local/tmp 不可写或 root 未授权）")
            return false
        }
        val writer = runCatching {
            spawnTracked(buildScreenrecordCommand(displayId, width, height, output = fifo), "writer")
        }.getOrNull()
        if (writer == null) {
            stats.onTransport("fifo-writer-failed")
            cleanupTempFiles()
            return false
        }
        writerProcess = writer
        startStderrDrain(writer)
        val reader = runCatching { spawnTracked("cat $fifo", "reader") }.getOrNull()
        if (reader == null) {
            stats.onTransport("fifo-reader-failed")
            runCatching { writer.destroyForcibly() }
            cleanupTempFiles()
            return false
        }
        readerProcess = reader
        startReader(reader, "fifo")
        stats.onTransport("fifo")
        return true
    }

    private fun buildScreenrecordCommand(displayId: Int, width: Int, height: Int, output: String): String =
        "screenrecord --display-id $displayId --output-format h264 --size ${width}x$height" +
            " --bit-rate $BIT_RATE --time-limit $TIME_LIMIT_SEC $output"

    // ────────────────────────────────────────────────────────────────────────
    // 读流 / 解析 / 喂解码器
    // ────────────────────────────────────────────────────────────────────────

    private fun startReader(process: Process, transportName: String): CountDownLatch {
        val latch = CountDownLatch(1)
        val generation = readerGeneration.incrementAndGet()
        val thread = Thread {
            val input = process.inputStream
            val buffer = ByteArray(16 * 1024)
            try {
                while (!stopped.get() && generation == readerGeneration.get()) {
                    val n = runCatching { input.read(buffer) }.getOrDefault(-1)
                    if (n < 0) break
                    if (n > 0) {
                        latch.countDown()
                        stats.onBytes(n.toLong())
                        feedBytes(buffer, n)
                    }
                }
            } catch (_: Throwable) {
                // 读流失败由 finally 统一上报（不在这里抛）
            } finally {
                if (!stopped.get() && generation == readerGeneration.get()) {
                    val tail = stderrTailText()
                    notifyError(
                        "screenrecord 流结束（$transportName）" + if (tail.isBlank()) "" else "：$tail",
                    )
                }
            }
        }
        thread.isDaemon = true
        thread.name = "kai-mirror-reader-$transportName"
        readerThread = thread
        thread.start()
        startStderrDrain(process)
        return latch
    }

    private fun feedBytes(data: ByteArray, length: Int) {
        val units = runCatching { parser.feed(data, 0, length) }.getOrElse { emptyList() }
        for (unit in units) {
            stats.onAccessUnit()
            if (decoder == null && !ensureDecoder(unit)) continue
            enqueueAccessUnit(unit.toAnnexB())
        }
    }

    private fun enqueueAccessUnit(annex: ByteArray) {
        if (stopped.get()) return
        stats.onSubmit()
        if (!frameQueue.offer(annex)) {
            frameQueue.poll()
            if (!frameQueue.offer(annex)) {
                stats.onDropped()
                return
            }
            stats.onDropped()
        }
        codecHandler?.post { drainInput() }
    }

    /**
     * 第一次拿到 SPS/PPS 时创建并启动解码器。
     * 参数集还没到 → 先把访问单元暂存（关键帧缺失保护：真正起解时只保留从关键帧开始的部分）。
     */
    private fun ensureDecoder(currentUnit: H264AccessUnitParser.AccessUnit): Boolean {
        val csd = parser.codecSpecificData ?: run {
            if (pendingAus.size >= MAX_PENDING_AUS) pendingAus.pollFirst()
            pendingAus.addLast(currentUnit.toAnnexB() to currentUnit.keyframe)
            return false
        }
        return try {
            val thread = HandlerThread("kai-mirror-codec").apply { start() }
            codecThread = thread
            val handler = Handler(thread.looper)
            codecHandler = handler
            val codec = MediaCodec.createDecoderByType(MIME_TYPE)
            codec.setCallback(codecCallback, handler)
            val format = MediaFormat.createVideoFormat(MIME_TYPE, targetWidth, targetHeight)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd.first))
            format.setByteBuffer("csd-1", ByteBuffer.wrap(csd.second))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // 低延迟解码：不支持的 ROM 会忽略/抛错，这里不再回退（对 POC 只是慢一点）。
                runCatching { format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
            }
            codec.configure(format, targetSurface, null, 0)
            codec.start()
            synchronized(codecLock) { decoder = codec }
            Log.i(
                TAG,
                "MediaCodec 解码器已启动：${targetWidth}x${targetHeight}（csd ${csd.first.size}+${csd.second.size}B）",
            )
            // 先把参数集到达前暂存的 AU 处理掉：只保留从第一个关键帧开始的，避免"首帧无 IDR"解码报错。
            var keyframeSeen = false
            while (true) {
                val pending = pendingAus.pollFirst() ?: break
                if (!keyframeSeen && !pending.second) continue
                keyframeSeen = true
                enqueueAccessUnit(pending.first)
            }
            true
        } catch (t: Throwable) {
            notifyError("MediaCodec 初始化失败：" + (t.message ?: t.javaClass.simpleName))
            false
        }
    }

    private fun drainInput() {
        val codec = decoder ?: return
        val handler = codecHandler ?: return
        // 约定：所有 codec 操作都在 codec 回调线程上（回调本身就在这个 Handler 上）
        if (Thread.currentThread() !== codecThread) {
            handler.post { drainInput() }
            return
        }
        while (true) {
            val index = availableInput.pollFirst() ?: return
            val annex = frameQueue.poll() ?: run {
                availableInput.addFirst(index)
                return
            }
            try {
                val inputBuffer = codec.getInputBuffer(index) ?: return
                inputBuffer.clear()
                if (inputBuffer.remaining() < annex.size) {
                    notifyError("输入 buffer 太小（需要 ${annex.size}，只有 ${inputBuffer.remaining()}）")
                    return
                }
                inputBuffer.put(annex)
                codec.queueInputBuffer(index, 0, annex.size, frameIndex++ * 16_666L, 0)
            } catch (t: Throwable) {
                notifyError("喂解码器失败：" + (t.message ?: t.javaClass.simpleName))
                return
            }
        }
    }

    private val codecCallback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            if (stopped.get()) return
            availableInput.addLast(index)
            drainInput()
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            val hasFrame = info.size > 0
            runCatching { codec.releaseOutputBuffer(index, hasFrame) }
            if (hasFrame) {
                stats.onFrame()
                if (firstFrameLatch.count > 0L) {
                    firstFrameLatch.countDown()
                    runCatching { onFirstFrameRef.get()?.invoke() }
                }
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 && !stopped.get()) {
                notifyError("解码器流结束（EOS）")
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            notifyError("解码器错误：" + (e.diagnosticInfo ?: e.message ?: "unknown"))
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            val width = runCatching { format.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(-1)
            val height = runCatching { format.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(-1)
            if (width > 0 && height > 0) {
                // 分辨率变化（例如虚拟屏被横屏 resize）：解码器继续输出到同一块 Surface，
                // SurfaceView 按 buffer 尺寸缩放；这里只记录，不重建（POC 边界，报告里写明）。
                Log.i(TAG, "解码输出尺寸变化：${width}x$height（目标 Surface ${targetWidth}x$targetHeight}）")
            }
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    // 进程 / 临时文件 / 清理
    // ────────────────────────────────────────────────────────────────────────

    private fun spawnRoot(command: String): Process {
        // 与 ShellExecutor 同一条 root 通道（su -c）；顺带注入本轮 KAI_RUN_TAG：
        // 万一 stop() 没跑到（App 被杀），任务级 BackgroundCleanup 也能收掉这些进程。
        val runTag = runCatching { com.mobileagent.tools.RunContextHolder.runTag }.getOrNull()
        val tagged = if (runTag.isNullOrBlank()) command else "export KAI_RUN_TAG=$runTag; $command"
        return ProcessBuilder("su", "-c", tagged).start()
    }

    /**
     * 起一个"可精准杀掉"的 root 进程：先把自己的 pid 写进文件，再 exec 目标命令
     * （exec 后 pid 不变，所以 pid 文件里就是 screenrecord/cat 本体的 pid）。
     */
    private fun spawnTracked(command: String, tag: String): Process {
        val pidFile = "$TMP_DIR/$uniqueId.$tag.pid"
        pidFiles.add(pidFile)
        val shell = "echo \$\$ > $pidFile; exec $command"
        return spawnRoot(shell)
    }

    /** 有界 root 命令（用于 mkfifo / rm / kill；最多等 [timeoutMs]，绝不挂死）。 */
    private fun rootExec(command: String, timeoutMs: Long): String = runCatching {
        val process = ProcessBuilder("su", "-c", command).start()
        val output = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader().use { reader ->
                    val buffer = CharArray(1024)
                    while (true) {
                        val n = reader.read(buffer)
                        if (n < 0) break
                        if (output.length < 8192) output.append(buffer, 0, minOf(n, 8192 - output.length))
                    }
                }
            }
        }
        reader.isDaemon = true
        reader.start()
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) runCatching { process.destroyForcibly() }
        reader.join(300)
        output.toString()
    }.getOrDefault("")

    private fun startWatchdog() {
        val thread = Thread {
            try {
                firstFrameLatch.await(FIRST_FRAME_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (!stopped.get() && firstFrameLatch.count > 0L) {
                notifyError("${FIRST_FRAME_TIMEOUT_MS}ms 内没有解出任何一帧（screenrecord / MediaCodec 不可用）")
            }
        }
        thread.isDaemon = true
        thread.name = "kai-mirror-watchdog"
        watchdogThread = thread
        thread.start()
    }

    private fun startStderrDrain(process: Process) {
        // 每个进程单独一条 stderr 线程（stdout 探测失败会换 FIFO，两个进程的 stderr 都要能读到）。
        val thread = Thread {
            runCatching {
                process.errorStream.bufferedReader().use { reader ->
                    val buffer = CharArray(1024)
                    while (true) {
                        val n = reader.read(buffer)
                        if (n < 0) break
                        synchronized(stderrTail) {
                            if (stderrTail.length < 4 * 1024) stderrTail.append(buffer, 0, n)
                        }
                    }
                }
            }
        }
        thread.isDaemon = true
        thread.name = "kai-mirror-stderr"
        stderrThread = thread
        thread.start()
    }

    private fun stderrTailText(): String = synchronized(stderrTail) {
        stderrTail.toString().replace(Regex("\\s+"), " ").trim().take(240)
    }

    /** 失败统一入口：只报一次 + 异步清理（清理绝不能在 codec 回调线程上同步做）。 */
    private fun notifyError(reason: String) {
        if (!errorReported.compareAndSet(false, true)) return
        stats.onError(reason)
        running = false
        Log.w(TAG, "ROOT_MIRROR 失败：" + reason)
        if (stopRequested.compareAndSet(false, true)) {
            stopped.set(true)
            stats.onStop()
            runCatching { cleanupExecutor.execute { stopInternal() } }
            runCatching { cleanupExecutor.shutdown() }
        }
        runCatching { onErrorRef.get()?.invoke(reason) }
    }

    private fun stopInternal() {
        if (!cleanedUp.compareAndSet(false, true)) return
        runCatching { readerGeneration.incrementAndGet() }
        runCatching { stdoutProcess?.destroyForcibly() }
        runCatching { writerProcess?.destroyForcibly() }
        runCatching { readerProcess?.destroyForcibly() }
        stdoutProcess = null
        writerProcess = null
        readerProcess = null
        runCatching { readerThread?.interrupt() }
        runCatching { stderrThread?.interrupt() }
        runCatching { watchdogThread?.interrupt() }
        killTrackedPids()
        cleanupTempFiles()
        releaseDecoder()
        targetSurface = null
        running = false
        Log.i(TAG, "ROOT_MIRROR 已停止：" + stats.snapshot().render().replace("\n", " | "))
    }

    private fun killTrackedPids() {
        val files = synchronized(pidFiles) { pidFiles.toList() }
        if (files.isEmpty()) return
        val script = files.joinToString("; ") { file ->
            "P=\$(cat $file 2>/dev/null); [ -n \"\$P\" ] && kill -9 \$P 2>/dev/null; rm -f $file"
        }
        rootExec(script, 3_000)
    }

    private fun cleanupTempFiles() {
        val fifo = fifoPath
        fifoPath = null
        val files = synchronized(pidFiles) { pidFiles.toList() }
        val command = buildString {
            fifo?.let { append("rm -f ").append(it).append("; ") }
            files.forEach { append("rm -f ").append(it).append("; ") }
        }
        if (command.isNotBlank()) rootExec(command, 3_000)
    }

    private fun releaseDecoder() {
        val handler = codecHandler
        val codec = decoder
        val thread = codecThread
        codecHandler = null
        synchronized(codecLock) { decoder = null }
        if (codec != null && handler != null) {
            val latch = CountDownLatch(1)
            val posted = handler.post {
                runCatching { codec.stop() }
                runCatching { codec.release() }
                latch.countDown()
            }
            if (posted) runCatching { latch.await(1_200, TimeUnit.MILLISECONDS) }
        }
        runCatching { thread?.quitSafely() }
        runCatching { thread?.join(800) }
        codecThread = null
    }
}
