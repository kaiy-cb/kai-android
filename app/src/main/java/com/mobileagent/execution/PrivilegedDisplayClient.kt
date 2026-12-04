package com.mobileagent.execution

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.random.Random

/**
 * KAI 特权显示客户端（2026-11-01 通用虚拟屏方案）。
 *
 * 普通 App 没有 `ADD_TRUSTED_DISPLAY` 权限，建的虚拟屏在非默认 DisplayGroup，部分游戏
 * （Unity6+Vulkan）会在上面崩溃、子 Activity 会跳回主屏。这里改为：
 * - 把随 APK 打包的 `kai-displayd.jar`（源码 `tools/displayd/DisplaydMain.java`）用 root
 *   复制到 `/data/local/tmp`，以 shell/root 身份 `app_process` 启动守护进程；
 * - 守护进程用 `com.android.shell` package context 创建 **TRUSTED** 虚拟屏（1089/flags），
 *   启动任意 App、抓帧、注入输入、退出前 force-stop，从而对所有 App 通用；
 * - 本类用 TCP 回环（随机端口 + 随机 token）与守护进程通信。
 *
 * 失败（无 root / 守护进程起不来 / 目标崩溃）一律返回可读错误，由 [VirtualDisplaySession]
 * 决定降级到普通建屏或把错误抛给上层。
 */
internal class PrivilegedDisplayClient(
    private val context: Context,
    private val shell: ShellExecutor,
) {

    data class Status(
        val displayId: Int,
        val packageName: String,
        val alive: Boolean,
        val frames: Long,
        val flags: Int,
        val warning: String?,
    )

    private var socket: Socket? = null
    private var input: BufferedInputStream? = null
    private var output: BufferedOutputStream? = null
    private val ioLock = Any()
    private var daemonPid = -1
    // 预览帧缓存（2026-11-01 帧率优化）：记住上一帧序号/位图，没有新帧时不再解码+重绘。
    private var lastFrameSeq = -1L
    private var lastFrameBitmap: Bitmap? = null

    @Volatile var displayId: Int = -1
        private set
    @Volatile var flagsUsed: Int = 0
        private set
    @Volatile var lastError: String? = null
        private set

    private val started = AtomicBoolean(false)

    /** 本机是否具备特权通道（root 或 Shizuku）。 */
    suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val r = shell.exec("id -u", asRoot = true, timeoutMs = 5_000)
            (r.stdout + r.stderr).trim() == "0"
        }.getOrDefault(false) || runCatching { shell.hasRoot() }.getOrDefault(false)
    }

    /**
     * 启动守护进程并握手；成功返回 null，失败返回可读原因。
     * 注意：会先尝试 pkill 旧守护进程，避免端口/虚拟屏残留。
     */
    suspend fun start(): String? = withContext(Dispatchers.IO) {
        if (started.get()) return@withContext null
        lastError = null
        try {
            // ① 把 APK 里的 daemon jar 写入**外部**私有目录（root 和 Shizuku 的 shell 身份都能读；
            //    内部 filesDir 对 shell 不可读，Shizuku 通道会复制失败）
            val dexFile = File(
                context.getExternalFilesDir(null) ?: context.filesDir,
                "kai-displayd.jar",
            )
            writeAssetIfNeeded("kai-displayd.jar", dexFile)
            // ② root 复制到 /data/local/tmp（shell/root 都能读；app_process 需要可读路径）
            val cp = shell.exec(
                "cp ${dexFile.absolutePath} /data/local/tmp/kai-displayd.jar && " +
                    "chmod 644 /data/local/tmp/kai-displayd.jar && echo OK",
                asRoot = true,
                timeoutMs = 10_000,
            )
            if (!(cp.stdout + cp.stderr).contains("OK")) {
                return@withContext "特权通道准备失败：无法复制守护进程（" +
                    ((cp.stdout + cp.stderr).trim().take(160)) + "）"
            }
            // ③ 选一个空闲回环端口 + 随机 token
            val port = runCatching {
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            }.getOrElse { return@withContext "找不到空闲端口：${it.message}" }
            val token = buildString {
                repeat(24) { append("0123456789abcdef"[Random.nextInt(16)]) }
            }
            // ④ 清掉旧 daemon（多会话/上次崩溃残留），再后台启动
            // 注意：必须按类名 pkill —— 进程命令行里没有 "kai-displayd.jar"（那是环境变量），
            // 用 jar 名做 pattern 匹配不到，会留下孤儿守护进程（真机踩过：3 个残留）。
            // 用 [c] 正则技巧避免 pkill 匹配到它自己的命令行（否则会把自己 kill 掉）。
            runCatching {
                shell.exec(
                    "pkill -f '[c]om.mobileagent.displayd.DisplaydMain'",
                    asRoot = true,
                    timeoutMs = 5_000,
                )
            }
            val cmd = "nohup env CLASSPATH=/data/local/tmp/kai-displayd.jar " +
                "app_process /system/bin com.mobileagent.displayd.DisplaydMain " +
                "--port $port --token $token --log /data/local/tmp/kai-displayd.log " +
                ">/dev/null 2>&1 &"
            val launched = shell.exec(cmd, asRoot = true, timeoutMs = 10_000)
            Log.i(TAG, "启动特权显示守护进程 port=$port out=" +
                (launched.stdout + launched.stderr).trim().take(120))

            // ⑤ 连接 + HELLO 握手（重试最多 8 秒）
            val deadline = System.currentTimeMillis() + 8_000
            var sock: Socket? = null
            while (System.currentTimeMillis() < deadline) {
                val s = runCatching {
                    Socket().apply {
                        connect(java.net.InetSocketAddress("127.0.0.1", port), 400)
                        soTimeout = 8_000
                        tcpNoDelay = true
                    }
                }.getOrNull()
                if (s != null) {
                    sock = s
                    break
                }
                Thread.sleep(150)
            }
            val s = sock ?: return@withContext "特权显示守护进程没有起来（端口 $port 无响应；" +
                "请检查 root 授权或 /data/local/tmp/kai-displayd.log）"
            socket = s
            input = BufferedInputStream(s.getInputStream())
            output = BufferedOutputStream(s.getOutputStream())
            sendLine("HELLO $token")
            val hello = readLine() ?: ""
            if (!hello.startsWith("HELLO_OK")) {
                shutdownQuietly()
                return@withContext "特权显示守护进程握手失败：$hello"
            }
            hello.substringAfter("pid=", "").substringBefore(' ').toIntOrNull()?.let { daemonPid = it }
            hello.substringAfter("flags=", "").trim().toIntOrNull()?.let { flagsUsed = it }
            started.set(true)
            Log.i(TAG, "特权显示通道已连接 pid=$daemonPid")
            null
        } catch (t: Throwable) {
            shutdownQuietly()
            "特权通道启动异常：${t.javaClass.simpleName}：${t.message ?: ""}"
        }
    }

    /** 在特权虚拟屏上启动目标 App；成功返回 null，失败返回可读原因。 */
    suspend fun open(width: Int, height: Int, dpi: Int, packageName: String, component: String?): String? =
        withContext(Dispatchers.IO) {
            if (!started.get()) return@withContext "特权通道未就绪"
            synchronized(ioLock) {
                try {
                    sendLine("OPEN $width $height $dpi $packageName ${component ?: "-"}")
                    val reply = readLine() ?: return@synchronized "特权守护进程断开（OPEN 无响应）"
                    if (reply.startsWith("OK ")) {
                        displayId = reply.removePrefix("OK ").trim().toIntOrNull() ?: -1
                        lastFrameSeq = -1
                        lastFrameBitmap = null
                        null
                    } else {
                        lastError = reply
                        reply
                    }
                } catch (t: Throwable) {
                    lastError = t.message
                    "特权通道 OPEN 失败：${t.message ?: t.javaClass.simpleName}"
                }
            }
        }

    /** 取一帧 JPEG 缩略图（预览用）。没有新帧时返回上一帧（截图/弹窗等场景用）。 */
    suspend fun captureJpeg(maxWidth: Int = 480, quality: Int = 70): Bitmap? =
        withContext(Dispatchers.IO) {
            captureJpegInternal(maxWidth, quality, onlyIfNew = false)
        }

    /**
     * 预览帧泵专用：只有**新帧**才返回 Bitmap；没有新帧返回 null（调用方跳过重绘）。
     * 这样静止画面时不会每 60ms 重复解码/重组 UI，动起来才全速刷新。
     */
    suspend fun captureJpegFresh(maxWidth: Int = 480, quality: Int = 70): Bitmap? =
        withContext(Dispatchers.IO) {
            captureJpegInternal(maxWidth, quality, onlyIfNew = true)
        }

    private fun captureJpegInternal(maxWidth: Int, quality: Int, onlyIfNew: Boolean): Bitmap? {
        if (!started.get()) return null
        synchronized(ioLock) {
            try {
                sendLine("JPEG $maxWidth $quality")
                val line = readLine() ?: return null
                if (!line.startsWith("FRAME ")) return null
                val parts = line.split(' ')
                val len = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: return null
                val seq = parts.getOrNull(2)?.trim()?.toLongOrNull() ?: -1L
                val bytes = readBytes(len) ?: return null
                if (seq >= 0 && seq == lastFrameSeq && lastFrameBitmap != null) {
                    // 没有新帧：预览泵直接跳过；普通调用返回缓存
                    return if (onlyIfNew) null else lastFrameBitmap
                }
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
                lastFrameSeq = seq
                lastFrameBitmap = bmp
                return bmp
            } catch (t: Throwable) {
                return null
            }
        }
    }

    /** 全尺寸 PNG 截图；返回 (bytes, error)。 */
    suspend fun screenshotPng(): Pair<ByteArray?, String?> = withContext(Dispatchers.IO) {
        if (!started.get()) return@withContext null to "特权通道未就绪"
        synchronized(ioLock) {
            try {
                sendLine("SHOT")
                val line = readLine() ?: return@synchronized null to "特权守护进程断开"
                if (!line.startsWith("PNG ")) return@synchronized null to line
                val len = line.removePrefix("PNG ").trim().toIntOrNull()
                    ?: return@synchronized null to "截图长度非法：$line"
                val bytes = readBytes(len) ?: return@synchronized null to "截图读取失败"
                bytes to null
            } catch (t: Throwable) {
                null to "特权通道截图失败：${t.message ?: t.javaClass.simpleName}"
            }
        }
    }

    suspend fun tap(x: Int, y: Int): String? = command("TAP $x $y")

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String? =
        command("SWIPE $x1 $y1 $x2 $y2 $durationMs")

    suspend fun key(keyCode: Int): String? = command("KEY $keyCode")

    /**
     * 生产速率探针（调帧率用）：让守护进程在 [ms] 毫秒内以最大速率 `acquireLatestImage`，
     * 返回 (抓到的新帧数, 实际耗时ms) —— 用来区分"虚拟屏本身产出慢"还是"预览编码/传输慢"。
     */
    suspend fun probeFrames(ms: Int = 3_000): Pair<Int, Long>? = withContext(Dispatchers.IO) {
        if (!started.get()) return@withContext null
        synchronized(ioLock) {
            try {
                sendLine("PROBE $ms")
                val line = readLine() ?: return@synchronized null
                if (!line.startsWith("PROBE ")) return@synchronized null
                fun field(key: String): String =
                    line.substringAfter("$key=", "").substringBefore(' ').trim()
                val count = field("frames").toIntOrNull() ?: return@synchronized null
                val elapsed = field("ms").toLongOrNull() ?: 0L
                count to elapsed
            } catch (t: Throwable) {
                null
            }
        }
    }

    suspend fun status(): Status? = withContext(Dispatchers.IO) {
        if (!started.get()) return@withContext null
        synchronized(ioLock) {
            try {
                sendLine("STATUS")
                val line = readLine() ?: return@synchronized null
                if (!line.startsWith("STATUS")) return@synchronized null
                fun field(key: String): String =
                    line.substringAfter("$key=", "").substringBefore(' ').trim()
                Status(
                    displayId = field("display").toIntOrNull() ?: -1,
                    packageName = field("pkg"),
                    alive = field("alive") == "1",
                    frames = field("frames").toLongOrNull() ?: 0,
                    flags = field("flags").toIntOrNull() ?: 0,
                    warning = field("warning").takeIf { it.isNotEmpty() && it != "-" },
                )
            } catch (t: Throwable) {
                null
            }
        }
    }

    /** 关闭当前目标（守护进程会先 force-stop 再释放虚拟屏）。 */
    suspend fun closeDisplay(): String? = withContext(Dispatchers.IO) {
        if (!started.get()) return@withContext null
        synchronized(ioLock) {
            try {
                sendLine("CLOSE")
                readLine()
            } catch (t: Throwable) {
                null
            }
        }.also {
            displayId = -1
            lastFrameSeq = -1
            lastFrameBitmap = null
        }
    }

    /** 彻底结束守护进程（释放虚拟屏 + kill 进程）。 */
    suspend fun shutdown() {
        runCatching {
            synchronized(ioLock) {
                try {
                    sendLine("QUIT")
                    readLine()
                } catch (ignored: Throwable) {
                }
            }
        }
        shutdownQuietly()
        runCatching {
            shell.exec(
                if (daemonPid > 0) {
                    "kill -9 $daemonPid 2>/dev/null; pkill -f '[c]om.mobileagent.displayd.DisplaydMain'"
                } else {
                    "pkill -f '[c]om.mobileagent.displayd.DisplaydMain'"
                },
                asRoot = true,
                timeoutMs = 5_000,
            )
        }
        started.set(false)
        displayId = -1
        daemonPid = -1
    }

    fun isStarted(): Boolean = started.get()

    // ────────────────────────── 内部 ──────────────────────────

    private suspend fun command(cmd: String): String? = withContext(Dispatchers.IO) {
        if (!started.get()) return@withContext "特权通道未就绪"
        synchronized(ioLock) {
            try {
                sendLine(cmd)
                val line = readLine() ?: return@synchronized "特权守护进程断开"
                if (line.startsWith("ERR ")) line.removePrefix("ERR ").trim() else null
            } catch (t: Throwable) {
                "特权通道命令失败：${t.message ?: t.javaClass.simpleName}"
            }
        }
    }

    private fun sendLine(line: String) {
        val out = output ?: error("socket 未连接")
        out.write((line + "\n").toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun readLine(): String? {
        val inp = input ?: return null
        // 必须按字节读再整体 UTF-8 解码：逐字节 b.toChar() 会把中文回复变成乱码
        // （真机踩过：守护进程的"没有画面..."警告在工具里显示成 æ²¡æœ‰...）。
        val buf = java.io.ByteArrayOutputStream()
        while (true) {
            val b = inp.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) return buf.toString("UTF-8")
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > 4_096) return null
        }
    }

    private fun readBytes(len: Int): ByteArray? {
        val inp = input ?: return null
        if (len <= 0 || len > 32 * 1024 * 1024) return null
        val bytes = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = inp.read(bytes, off, len - off)
            if (n < 0) return null
            off += n
        }
        return bytes
    }

    private fun writeAssetIfNeeded(name: String, target: File) {
        val out = FileOutputStream(target)
        context.assets.open(name).use { inp -> inp.copyTo(out) }
        out.close()
    }

    private fun shutdownQuietly() {
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
    }

    companion object {
        private const val TAG = "KAI_PRIV_VD"
    }
}
