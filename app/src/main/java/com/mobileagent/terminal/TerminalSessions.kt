package com.mobileagent.terminal

import android.content.Context
import android.content.Intent
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 持久终端会话（对标 AiCode 的容器终端 / Eta 的 PTY 控制台，落地为"常驻 shell 进程"）。
 *
 * 和现有 `run_shell` 的区别：
 * - run_shell：一条命令一个进程，**状态不保留**（cd/export/别名/后台进程都随进程结束）；
 * - 本会话：`sh`（有 root 时 `su -c sh`）**进程常驻**，cd/env/别名保留，
 *   后台任务（`nohup … &`、`sleep … &`）在命令返回后继续跑，可随时 `terminal_read` 续读。
 *
 * 诚实边界（Android 限制）：这是**管道式**持久 shell，不是内核 PTY——
 * vim/top 这类全屏交互程序不能正常渲染；`top -n 1`、`python3 -i`、构建、安装等可用。
 * 真正 PTY 需要 JNI（posix_openpt）或 Termux 终端内核库，后续可替换实现而工具接口不变。
 */
object TerminalSessions {

    private val nextId = AtomicLong(1)
    private val sessions = ConcurrentHashMap<Long, Session>()

    data class Snapshot(
        val id: Long,
        val name: String,
        val root: Boolean,
        val alive: Boolean,
        val buffer: String,
        val cwd: String?,
    )

    class Session(
        val id: Long,
        val name: String,
        val root: Boolean,
        val cwd: String?,
        private val process: Process,
    ) {
        private val stdin: OutputStream = process.outputStream
        private val buffer = StringBuilder()
        private val lock = Any()
        val startedAt: Long = System.currentTimeMillis()

        @Volatile
        var alive: Boolean = true
            private set

        init {
            Thread {
                runCatching {
                    InputStreamReader(process.inputStream, Charsets.UTF_8).use { reader ->
                        val chunk = CharArray(2048)
                        while (true) {
                            val n = reader.read(chunk)
                            if (n < 0) break
                            if (n > 0) append(String(chunk, 0, n))
                        }
                    }
                }
                alive = false
            }.apply { isDaemon = true; name = "kai-terminal-reader-$id" }.start()
            // stderr 合并进同一缓冲（ProcessBuilder.redirectErrorStream(true) 已设置）
        }

        private fun append(text: String) {
            synchronized(lock) {
                buffer.append(text)
                if (buffer.length > TerminalProtocol.MAX_BUFFER_CHARS) {
                    val kept = TerminalProtocol.trimBuffer(buffer.toString())
                    buffer.setLength(0)
                    buffer.append(kept)
                }
            }
        }

        fun length(): Int = synchronized(lock) { buffer.length }

        fun buffer(): String = synchronized(lock) { buffer.toString() }

        fun bufferSince(start: Int): String = synchronized(lock) {
            if (start >= buffer.length) "" else buffer.substring(start.coerceAtLeast(0))
        }

        fun writeRaw(text: String): Boolean = runCatching {
            stdin.write(text.toByteArray(Charsets.UTF_8))
            stdin.flush()
            true
        }.getOrDefault(false)

        fun destroy() {
            alive = false
            runCatching { stdin.close() }
            runCatching { process.destroy() }
        }
    }

    /** 创建一个会话：优先按请求用 root；root 起不来时自动退回普通 shell。 */
    suspend fun create(context: Context, cwd: String?, preferRoot: Boolean): Session = withContext(Dispatchers.IO) {
        val workDir = cwd?.takeIf { it.isNotBlank() }?.let(::File)
            ?.takeIf { it.isDirectory } ?: File(context.filesDir, "terminal").also { it.mkdirs() }
        val id = nextId.getAndIncrement()
        val name = "终端 $id"

        fun start(root: Boolean): Session {
            val pb = if (root) {
                ProcessBuilder("su", "-c", "exec sh")
            } else {
                ProcessBuilder("sh")
            }
            pb.directory(workDir)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            return Session(id, name, root, workDir.absolutePath, proc)
        }

        if (preferRoot) {
            val rootSession = runCatching { start(true) }.getOrNull()
            if (rootSession != null) {
                delay(350)
                if (rootSession.alive) {
                    sessions[id] = rootSession
                    // 记一下当前身份，方便模型判断
                    rootSession.writeRaw("export KAI_TERMINAL=1\n")
                    return@withContext rootSession
                }
                rootSession.destroy()
            }
        }
        val normal = start(false)
        delay(150)
        sessions[id] = normal
        normal.writeRaw("export KAI_TERMINAL=1\n")
        normal
    }

    fun get(id: Long?): Session? = if (id != null) sessions[id] else sessions.values.maxByOrNull { it.id }

    fun list(): List<Snapshot> = sessions.values.sortedBy { it.id }.map {
        Snapshot(it.id, it.name, it.root, it.alive, it.buffer(), it.cwd)
    }

    fun buffer(id: Long): String = get(id)?.buffer().orEmpty()

    /**
     * 在会话里执行一条命令并等待完成（标记法 + 超时兜底）。
     * @return 本次命令的输出与退出码；completed=false 表示命令可能仍在运行（超时）
     */
    suspend fun run(
        id: Long,
        command: String,
        timeoutMs: Long = 30_000,
    ): TerminalProtocol.RunResult = withContext(Dispatchers.IO) {
        val session = get(id) ?: return@withContext TerminalProtocol.RunResult(
            "终端会话不存在（可能已关闭）。先 terminal_open。", null, completed = true,
        )
        if (!session.alive) return@withContext TerminalProtocol.RunResult(
            "终端进程已退出。重新 terminal_open 开一个。", null, completed = true,
        )
        val token = TerminalProtocol.newToken()
        val start = session.length()
        session.writeRaw(TerminalProtocol.wrapCommand(command, token))
        val beganAt = System.currentTimeMillis()
        var lastLen = start
        var quietSince = beganAt
        while (System.currentTimeMillis() - beganAt < timeoutMs) {
            delay(120)
            val raw = session.bufferSince(start)
            if (raw.contains(TerminalProtocol.marker(token))) {
                return@withContext TerminalProtocol.extract(raw, token)
            }
            val len = session.length()
            if (len != lastLen) {
                lastLen = len
                quietSince = System.currentTimeMillis()
            } else if (loose && System.currentTimeMillis() - quietSince > 1_500) {
                // 没有标记也没有新输出：可能是交互式命令在等输入
                break
            }
        }
        val partial = session.bufferSince(start)
        val extracted = TerminalProtocol.extract(partial, token)
        if (extracted.completed) extracted else extracted.copy(output = extracted.output + "\n[命令可能仍在运行或等待输入，可用 terminal_read 续读；Ctrl-C 可中断]")
    }

    /** 用户/模型直接写原始输入（Ctrl-C、Tab、方向键等）。 */
    fun writeRaw(id: Long, text: String): Boolean = get(id)?.writeRaw(text) ?: false

    fun close(id: Long) {
        sessions.remove(id)?.destroy()
    }

    fun closeAll() {
        sessions.values.forEach { it.destroy() }
        sessions.clear()
    }

    /** 从工具/菜单调起终端界面（只是展示层；没有界面会话也能跑）。 */
    fun launchUi(context: Context, sessionId: Long? = null) {
        runCatching {
            context.startActivity(
                Intent(context, TerminalActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(TerminalActivity.EXTRA_SESSION_ID, sessionId ?: get(null)?.id ?: -1L),
            )
        }
    }

    // 宽松模式：给"没有标记且 1.5 秒没输出"一个提前退出机会（避免交互式命令白等满超时）
    private var loose: Boolean = true
}
