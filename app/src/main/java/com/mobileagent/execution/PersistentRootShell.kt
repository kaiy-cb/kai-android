package com.mobileagent.execution

import android.util.Log
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * 常驻 root shell（2026-10-30，用户要求"点哪里马上有反应"）。
 *
 * 背景：虚拟屏的点按/滑动原来每次执行 `su -c "input -d N ..."`：
 * su 启动 + shell 启动 + input 进程，真机 audit 实测约 **150ms/次**。
 * 这里维护一条常驻 `su -c sh`，每次只 fork `input` 进程；目标把单次注入压到 ~50–90ms。
 *
 * 安全/健壮性：
 * - 只用于"注入到虚拟屏的输入事件"，不接受任意模型命令（模型 shell 仍走 ShellTools 审批链）；
 * - 串行化（ReentrantLock），读输出带超时；进程挂死/输出异常 → 销毁并回退一次性 exec；
 * - 失败静默回退，不影响原有功能。
 */
object PersistentRootShell {
    private const val TAG = "KAI_ROOT_SHELL"
    private const val READY_MARK = "__KAI_SHELL_READY__"

    private val lock = ReentrantLock()
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null

    /** 执行一条命令并返回输出（不含 marker）；不可用时返回 null，由调用方回退。 */
    fun run(command: String, timeoutMs: Long = 5_000): String? {
        if (!lock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)) return null
        try {
            if (!ensureStarted(timeoutMs)) return null
            val out = writer ?: return null
            val input = reader ?: return null
            val marker = "__KAI_DONE_" + System.nanoTime() + "__"
            runCatching { out.write("{ $command ; } 2>&1; echo $marker\n"); out.flush() }
                .getOrNull() ?: return null
            val sb = StringBuilder()
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (reader != input) return null
                if (!runCatching { input.ready() }.getOrDefault(false)) {
                    Thread.sleep(8)
                    continue
                }
                val line = runCatching { input.readLine() }.getOrNull() ?: return null
                if (line == marker) return sb.toString().trim()
                if (sb.length < 4_000) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(line)
                }
            }
            // 超时：进程可能卡死，销毁避免后续命令排队出错（下次调用会重建）
            destroy()
            return null
        } finally {
            lock.unlock()
        }
    }

    /** 一次性兜底（常驻不可用时）：等价旧行为。 */
    fun runOneShot(command: String, timeoutMs: Long = 12_000): String? = runCatching {
        val p = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().use { it.readText() }
        if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            p.destroyForcibly()
            null
        } else {
            text.trim()
        }
    }.getOrNull()

    private fun ensureStarted(timeoutMs: Long): Boolean {
        val p = process
        if (p != null && p.isAlive && writer != null && reader != null) return true
        destroy()
        val started = runCatching {
            ProcessBuilder("su", "-c", "sh").redirectErrorStream(true).start()
        }.getOrNull() ?: return false
        val w = BufferedWriter(OutputStreamWriter(started.outputStream))
        val r = BufferedReader(InputStreamReader(started.inputStream))
        process = started
        writer = w
        reader = r
        val deadline = System.currentTimeMillis() + 2_500
        val ready = runCatching { w.write("echo $READY_MARK\n"); w.flush() }.isSuccess
        if (!ready) {
            destroy()
            return false
        }
        while (System.currentTimeMillis() < deadline) {
            if (!started.isAlive) {
                destroy()
                return false
            }
            val line = runCatching { if (r.ready()) r.readLine() else null }.getOrNull()
            if (line == READY_MARK) {
                Log.i(TAG, "常驻 root 注入通道已就绪（省去每次 su 启动开销）")
                return true
            }
            Thread.sleep(10)
        }
        destroy()
        return false
    }

    private fun destroy() {
        runCatching { writer?.close() }
        runCatching { reader?.close() }
        runCatching { process?.destroy() }
        writer = null
        reader = null
        process = null
    }
}
