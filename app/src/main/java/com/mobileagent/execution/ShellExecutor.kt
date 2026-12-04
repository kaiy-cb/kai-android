package com.mobileagent.execution

import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.BufferedReader
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import android.content.Context

/**
 * Shell 执行器：有 root 时优先拿**全局挂载命名空间**（Magisk `su -mm`，失败回退
 * `nsenter -t 1 -m`，再失败普通 `su -c`），否则退化为普通 `sh -c`。
 *
 * 背景（2026-11-10 真机取证）：`su -c` 继承 App 自己的 mount namespace，看不到
 * `/data/data/com.termux` 之外的很多目录；`su -mm` / nsenter 进 init 的全局视图后
 * 才能完整操作。用于获取 root 能力（系统命令、文件访问、input 注入兜底）与 root 检测。
 */
@Singleton
class ShellExecutor @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    companion object {
        /**
         * 给命令注入本轮任务的运行标记（KAI_RUN_TAG）。
         *
         * 纯字符串拼接、不碰进程，方便单测锁住格式；tag 由 [BackgroundCleanup.newTag] 生成，
         * 只会是 `kr` + 12 位十六进制，不含引号/空格，可直接拼进 shell。
         */
        internal fun withRunTag(command: String, runTag: String?): String =
            if (runTag.isNullOrBlank()) command else "export KAI_RUN_TAG=$runTag; $command"

        /**
         * 每次命令调用唯一的"叶子 tag"（复审 P1-2）：`<runTag>-<seq>`。
         *
         * - 任务级收尾用 base runTag：BackgroundCleanup 的 grep 是**子串匹配**
         *   （`KAI_RUN_TAG=krABC` 能命中 `KAI_RUN_TAG=krABC-7`），所以结束整轮时仍然全会清掉；
         * - 单条命令超时/取消只清自己的叶子 tag，不会误杀本轮早先启动的后台服务。
         */
        internal fun childRunTag(base: String?, seq: Long): String? {
            val b = base?.trim().orEmpty()
            if (b.isEmpty()) return null
            return b + "-" + seq
        }
    }

    /** 每次命令调用自增，用于生成叶子 tag。 */
    private val commandSeq = java.util.concurrent.atomic.AtomicLong(0)

    data class ShellResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean = false,
    ) {
        val ok: Boolean get() = exitCode == 0 && !timedOut

        fun summary(maxLen: Int = 4000): String = buildString {
            append("exit=").append(exitCode)
            if (timedOut) append("（超时）")
            if (stdout.isNotBlank()) append("\n").append(stdout.trim().take(maxLen))
            if (stderr.isNotBlank()) append("\n[stderr] ").append(stderr.trim().take(maxLen))
        }
    }

    @Volatile
    private var rootConfirmed = false

    /**
     * root 命令的挂载命名空间策略：-1 未探测 / 0 普通 `su -c` / 1 `su -mm` / 2 `nsenter`。
     * 第一次 root 执行时探测并缓存；探测失败也缓存，避免每条命令都多花 2×2 秒。
     */
    @Volatile
    private var rootExecMode = -1

    // ---------- 运行中输出快照（供工具卡实时流式展示） ----------

    private val runningOutputs = java.util.concurrent.ConcurrentHashMap<Long, StringBuffer>()
    private val seqCounter = java.util.concurrent.atomic.AtomicLong(0)

    /** 登记一条命令的输出缓冲；随后用 [snapshot] 轮询、结束时 [endCommand]。 */
    fun beginCommand(): Long = seqCounter.incrementAndGet().also { runningOutputs[it] = StringBuffer() }

    /** 当前已产出的完整输出快照（读取线程持续追加）。 */
    fun snapshot(seq: Long): String = runningOutputs[seq]?.toString().orEmpty()

    fun endCommand(seq: Long) {
        runningOutputs.remove(seq)
    }

    /** 是否已获得 root（首次调用会触发 Magisk 授权弹窗）。 */
    suspend fun hasRoot(): Boolean = withContext(Dispatchers.IO) {
        if (rootConfirmed) return@withContext true
        val job = coroutineContext.job
        val r = this@ShellExecutor.run(listOf("su", "-c", "id"), 20_000, null) { !job.isActive }
        val ok = r.ok && r.stdout.contains("uid=0")
        if (ok) rootConfirmed = true
        ok
    }

    /** 重置 root 缓存（用户可能刚刚授权）。 */
    fun resetRootCache() {
        rootConfirmed = false
    }

    /**
     * **能力探测**（自适应验证通道用，2026-10-30）：`su -c id -u` 返回 0 即视为有 root。
     *
     * 与 [hasRoot] 的区别：这里用短超时（默认 2 秒）。首次授权会弹 Magisk/KernelSU 弹窗，
     * [hasRoot] 的 20 秒会让通道探测"卡住"整条验证流程；探测只回答"现在能不能用"。
     * 成功会写入与 [hasRoot] 相同的缓存；失败**不写缓存**（用户可能正在授权弹窗，
     * 下一次探测要能重新问到）。
     *
     * @param force 忽略缓存强制重新探测（debug op verify_backend --es reset 1 用）
     */
    suspend fun probeRoot(timeoutMs: Long = 2_000, force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        if (rootConfirmed && !force) return@withContext true
        val job = coroutineContext.job
        val r = this@ShellExecutor.run(listOf("su", "-c", "id -u"), timeoutMs, null) { !job.isActive }
        val uid = (r.stdout + r.stderr).trim().lineSequence().firstOrNull()?.trim().orEmpty()
        val ok = r.ok && uid == "0"
        if (ok) rootConfirmed = true
        ok
    }

    /** Android platform commands must not load third-party terminal libraries. */
    suspend fun execSystem(
        command: String,
        asRoot: Boolean = true,
        timeoutMs: Long = 30_000,
    ): ShellResult = execCommand(command, asRoot, timeoutMs, systemOnly = true)

    suspend fun exec(
        command: String,
        asRoot: Boolean = true,
        timeoutMs: Long = 30_000,
        outputSeq: Long? = null,
    ): ShellResult = execCommand(command, asRoot, timeoutMs, outputSeq)

    private suspend fun execCommand(
        command: String,
        asRoot: Boolean,
        timeoutMs: Long,
        outputSeq: Long? = null,
        systemOnly: Boolean = false,
    ): ShellResult = withContext(Dispatchers.IO) {
        val job = coroutineContext.job
        val useRoot = asRoot && hasRoot()
        // 第三条通道：有 Shizuku（免 root 的 shell 身份）就用它 —— 覆盖「没 root、又不想开无障碍」的手机。
        // 有 root 时永远优先 root（能力更全）；Shizuku 只在"没有 root 但特权命令值得一试"时兜底。
        val useShizuku = asRoot && !useRoot && ShizukuChannel.permissionGranted()
        // 工具箱 PATH（审计 P0-9）：不再无条件把 files/bin **根目录**放进 PATH ——
        // 根目录里散落的同名文件会劫持 ls/dumpsys/pm 这类系统命令；只放"含可执行文件的工具子目录"。
        val prepared = if (systemOnly) {
            buildSystemCommand(command)
        } else {
            val privateBin = com.mobileagent.tools.Toolbox.root(context)
            val pathValue = (com.mobileagent.tools.Toolbox.safePathEntries(privateBin) + "\$PATH").joinToString(":")
            // 审计 P1-9（root 环境净化）：走 root 通道时先 unset LD_LIBRARY_PATH/LD_PRELOAD，
            // 否则系统二进制（app_process/screencap/uiautomator）会被 Termux 的库路径污染而
            // CANNOT LINK / segfault（真机 #61/#62/#37）。Termux 库路径只在命令显式引用
            // Termux 绝对路径时注入；工具箱 PATH 始终保留。
            buildPreparedCommand(
                privateBinPath = privateBin.absolutePath,
                basePathValue = pathValue,
                command = command,
                clearLinker = useRoot,
                injectTermuxLib = !useRoot || needsTermuxLibPath(command),
            )
        }
        // 后台进程收尾：把本轮任务的唯一 tag 写进环境变量，任务结束时按它 kill。
        // （Magisk su 会保留环境变量 —— 真机实测：su -c 'sleep 120 &' 的子进程 environ 里能看到 tag）
        //
        // 复审 P1-2：收尾 tag 再拼一个**每次调用唯一**的后缀（<runTag>-<seq>）。
        // 任务级 cleanup 仍用 base runTag（grep 是子串匹配，会命中所有 <runTag>-*），
        // 而单条命令超时/取消只清理它自己的子 tag —— 以前按整轮 tag 清，任何一条命令超时
        // 都会顺手杀掉本轮之前起的后台服务（mitmdump/frida-server/http.server）。
        val runTag = com.mobileagent.tools.RunContextHolder.runTag
        val leafTag = childRunTag(runTag, commandSeq.incrementAndGet())
        val tagged = if (systemOnly) prepared else withRunTag(prepared, leafTag)
        val result = when {
            useRoot -> this@ShellExecutor.run(rootExecArgv(tagged), timeoutMs, outputSeq) { !job.isActive }
            useShizuku -> ShizukuChannel.exec(tagged, timeoutMs) { !job.isActive }
            else -> this@ShellExecutor.run(listOf("sh", "-c", tagged), timeoutMs, outputSeq) { !job.isActive }
        }
        if (!systemOnly) triggerGuestCleanup(leafTag, result)
        if (asRoot && !useRoot && !useShizuku) {
            result.copy(
                stderr = buildString {
                    append("[未获得 root，已按普通权限执行]")
                    if (result.stderr.isNotBlank()) append("\n").append(result.stderr)
                },
            )
        } else {
            result
        }
    }

    /**
     * 在**内置 Linux 环境（Ubuntu via PRoot）**里执行命令：
     * 进程以 App 自己的 uid 跑 proot（不需要 root / 无障碍），guest 内 `-0` 表现为 root。
     * 与 [exec] 复用同一套等待/取消/超时/流式输出语义（[runProcess]）。
     */
    suspend fun execLinux(
        command: String,
        timeoutMs: Long = 60_000,
        outputSeq: Long? = null,
    ): ShellResult = withContext(Dispatchers.IO) {
        if (!LinuxEnv.isReady(context)) {
            return@withContext ShellResult(
                -1, "",
                "内置 Linux 环境未安装：请在「设置 → Linux 终端环境」下载（约 ${com.mobileagent.execution.LinuxEnvSources.DISPLAY_SIZE}）后重试。",
            )
        }
        val job = coroutineContext.job
        // 内置 Linux 里起的后台进程同样是"本轮任务起的进程"，必须带 KAI_RUN_TAG：
        // 旧实现只给宿主 shell 注入，PRoot guest 里的 nohup 服务漏网，任务结束后一直耗电。
        // 挂载自检（审计 P0-2）放在同一次 proot 启动里：/sdcard 不可见时直接给明确诊断，
        // 而不是让模型在每条命令的 "No such file or directory" 里盲猜。
        //
        // 复审 P1-2：同 execCommand，收尾 tag 用"每次调用唯一"的子 tag；超时/取消只清本条命令的
        // 子进程（含 guest 内），不再误杀本轮早先起的后台服务（任务级收尾仍按 base tag 前缀匹配）。
        val runTag = com.mobileagent.tools.RunContextHolder.runTag
        val leafTag = childRunTag(runTag, commandSeq.incrementAndGet())
        val launch = LinuxEnv.prepare(
            context,
            withRunTag(LinuxEnv.withMountCheck(command), leafTag),
        )
        val process = runCatching {
            ProcessBuilder(launch.argv).apply {
                // 保留基础环境（Android 的 linker 习惯有 PATH 等），只清掉会干扰 proot 的几个
                environment().apply {
                    remove("TMPDIR")
                    remove("LD_LIBRARY_PATH")
                    remove("LD_PRELOAD")
                    putAll(launch.env)
                }
            }.start()
        }.getOrElse {
            return@withContext ShellResult(-1, "", "启动 Linux 环境失败：${it.message ?: it.javaClass.simpleName}")
        }
        val result = runProcess(process, timeoutMs, { !job.isActive }) { chunk ->
            outputSeq?.let { seq -> runningOutputs[seq]?.append(chunk) }
        }
        // 审计 P1-6 + 复审 P1-2：超时/被停止时 proot 主进程被强杀，--kill-on-exit 来不及清理
        // guest 里的 pip/apt/python 子进程 → 当场按**本条命令**的叶子 tag 兜底清杀，
        // 不误杀本轮早先启动的后台服务（任务级收尾仍按 base tag 前缀全清）。
        triggerGuestCleanup(leafTag, result)
        result
    }

    /** 探测一次 root 命令应使用的挂载命名空间策略（结果缓存，避免每条命令都探测）。 */
    private fun ensureRootExecMode(): Int {
        rootExecMode.takeIf { it >= 0 }?.let { return it }
        // Magisk：`su -mm` 把命令放进全局 mount namespace（Android 10+ 仍可用）。
        val mm = run(listOf("su", "-mm", "-c", "id -u"), 2_000, null) { false }
        val mode = if (mm.ok && mm.stdout.trim().lineSequence().firstOrNull()?.trim() == "0") {
            1
        } else {
            // KernelSU / 无 -mm 支持时：先拿 root，再 nsenter 进 init 的 mount namespace。
            val ns = run(
                listOf("su", "-c", "nsenter -t 1 -m -- /system/bin/sh -c 'id -u'"),
                2_000, null,
            ) { false }
            if (ns.ok && ns.stdout.trim().lineSequence().firstOrNull()?.trim() == "0") 2 else 0
        }
        rootExecMode = mode
        return mode
    }

    /** 按探测结果拼 root 命令；nsenter 分支需要对用户命令做单引号转义。 */
    private fun rootExecArgv(tagged: String): List<String> = when (ensureRootExecMode()) {
        1 -> listOf("su", "-mm", "-c", tagged)
        2 -> listOf("su", "-c", "nsenter -t 1 -m -- /system/bin/sh -c " + shellQuote(tagged))
        else -> listOf("su", "-c", tagged)
    }

    /**
     * 阻塞执行。轮询等待进程退出并检查 [shouldStop]：用户点「停止」后协程被取消
     * （Job 不再 active），进程被立即强杀返回，而不是等满 timeout。
     */
    private fun run(argv: List<String>, timeoutMs: Long, outputSeq: Long?, shouldStop: () -> Boolean): ShellResult =
        execProcess(argv, timeoutMs, shouldStop) { chunk ->
            outputSeq?.let { seq -> runningOutputs[seq]?.append(chunk) }
        }
}

/**
 * 本机可能存在的**第三方终端环境**（如 Termux）的工具目录：
 * 有 root（或经 Shizuku/shell 通道）时可访问——**可访问就追加到 PATH 末尾**，
 * 于是系统没有的工具（python / clang / git / node…）装过就能直接按名字用，
 * 不用模型每次"重新发现一遍"（实测：模型在一台装了 Termux Python 的手机上，
 * 没意识到可以直接用，白白绕了一圈才发现）。
 *
 * 命名空间注意事项（真机取证：这台手机 App 的 root 与 adb 的 root 挂载命名空间不同
 * ——mnt:[4026536079] vs 全局 mnt:[4026532868]，App 命名空间里 /data/data/com.termux
 * **看不见**，全局命名空间才看得见）：目录在当前命名空间不可见时，回退试探
 * `/proc/1/root/<目录>`（init 的根 = 全局视图，root 可穿透），有就按这个前缀加进 PATH——
 * 于是"老手机上装着 Termux、但模型只能靠 nsenter 才发现"这种事不再发生。
 *
 * 只追加在**末尾**：系统自带命令的解析顺序完全不变，这些目录只起"缺什么补什么"的作用。
 */
internal val THIRD_PARTY_BIN_DIRS = listOf("/data/data/com.termux/files/usr/bin")

/** Clear inherited linker settings as well as avoiding toolbox/Termux augmentation. */
internal fun buildSystemCommand(command: String): String =
    "unset LD_LIBRARY_PATH LD_PRELOAD; " +
        "export PATH=/system/bin:/system/xbin:/system_ext/bin:/product/bin:/vendor/bin; " + command

/**
 * 拼「准备命令」：① 确保私有工具箱存在；② 设 PATH（工具箱 → 系统）；③ 第三方环境目录
 * **存在才追加**（当前命名空间不可见时回退 /proc/1/root 前缀）；④ 最后才是用户命令。
 * 抽成纯函数是为了单测锁住这个顺序与回退分支。
 *
 * @param clearLinker 先 `unset LD_LIBRARY_PATH LD_PRELOAD`（按审计 P1-9：root 通道默认净化，
 *   否则系统二进制 app_process/screencap/uiautomator 会被第三方库路径污染而链接失败）
 * @param injectTermuxLib 是否在 /proc 回退分支挂 Termux 的 LD_LIBRARY_PATH。
 *   root 通道只在命令**显式引用 Termux 绝对路径**时才为 true（其余情况保持干净环境）。
 */
internal fun buildPreparedCommand(
    privateBinPath: String,
    basePathValue: String,
    command: String,
    clearLinker: Boolean = false,
    injectTermuxLib: Boolean = true,
): String {
    val probe = THIRD_PARTY_BIN_DIRS.joinToString(" ") { d -> "\"$d\"" }
    // /proc 回退分支除了 PATH 还要挂 LD_LIBRARY_PATH：第三方环境（Termux）的二进制把 RUNPATH
    // 写死在全局路径（/data/data/com.termux/files/usr/lib），在当前命名空间里不存在 ——
    // 不挂这个，会"which 找得到、一执行就 CANNOT LINK"。
    return "mkdir -p " + privateBinPath + " 2>/dev/null; " +
        (if (clearLinker) "unset LD_LIBRARY_PATH LD_PRELOAD; " else "") +
        "export PATH=" + basePathValue + "; " +
        "for d in $probe; do " +
        "if [ -d " + "\"\$d\"" + " ]; then export PATH=" + "\"\$PATH:\$d\"" + "; " +
        "elif [ -d " + "\"/proc/1/root\$d\"" + " ]; then export PATH=" + "\"\$PATH:/proc/1/root\$d\"" + "; " +
        (if (injectTermuxLib) {
            "LB=" + "\"/proc/1/root\$d/../lib\"" + "; [ -d " + "\"\$LB\"" + " ] && export LD_LIBRARY_PATH=" +
                "\"\$LB\${LD_LIBRARY_PATH:+:\$LD_LIBRARY_PATH}\"" + "; "
        } else {
            ""
        }) +
        "fi; " +
        "done; " +
        command
}

/**
 * 这条命令是否**显式引用** Termux 绝对路径（审计 P1-9）。
 *
 * root 通道默认保持干净环境（unset LD_LIBRARY_PATH/LD_PRELOAD），只有模型明确要用
 * Termux 里的二进制时才把 Termux 的库路径注入回去 —— 既保留便利，又不污染系统命令。
 */
internal fun needsTermuxLibPath(command: String): Boolean =
    THIRD_PARTY_BIN_DIRS.any { command.contains(it) } ||
        command.contains("/proc/1/root/data/data/com.termux")

/**
 * 内置 Linux 命令是否以"超时/被用户停止"收尾（审计 P1-6）。
 *
 * 这两种情况下 proot 主进程被强杀，`--kill-on-exit` 来不及清理 guest 里的子进程
 * （pip/apt/python 变孤儿），必须**当场**按 KAI_RUN_TAG 兜底清杀，而不是等本轮任务结束。
 */
internal fun shouldCleanupGuestNow(result: ShellExecutor.ShellResult): Boolean =
    result.timedOut || result.exitCode == -2

/**
 * 超时/取消时立即触发本轮 tag 的进程清理（纯逻辑，[cleanup] 可注入便于单测）。
 *
 * 复用现有 [BackgroundCleanup.cleanupForRun]（它内部是 daemon 线程、有 6s 上限）；
 * 这里只决定"要不要触发、用什么 tag"，不自己起进程。
 */
internal fun triggerGuestCleanup(
    runTag: String?,
    result: ShellExecutor.ShellResult,
    cleanup: (String) -> Unit = { BackgroundCleanup.cleanupForRun(it) },
): Boolean {
    if (!shouldCleanupGuestNow(result)) return false
    val tag = runTag?.trim().orEmpty()
    if (tag.isEmpty()) return false
    cleanup(tag)
    return true
}

/**
 * 进程执行核心（独立顶层函数便于单测）：
 * 轮询 waitFor(100ms)；[shouldStop] 返回 true（任务取消）或超时时先 SIGTERM、
 * 1s 内未退出再 SIGKILL（见 [terminateProcess]），以 exit=-2 / timedOut 标记返回。
 * [onStdoutChunk] 在读取线程上回调 stdout 增量（流式展示用）。
 */
internal fun execProcess(
    argv: List<String>,
    timeoutMs: Long,
    shouldStop: () -> Boolean,
    onStdoutChunk: ((String) -> Unit)? = null,
): ShellExecutor.ShellResult {
    // A non-root Android device normally has no `su` binary. ProcessBuilder.start()
    // reports that as IOException; convert it to an ordinary failed command so
    // root probing can fall back to shell/Shizuku instead of crashing the UI.
    val process = try {
        ProcessBuilder(argv).start()
    } catch (t: Exception) {
        return ShellExecutor.ShellResult(-1, "", t.message ?: t.javaClass.simpleName)
    }
    return runProcess(process, timeoutMs, shouldStop, onStdoutChunk)
}

/**
 * 同上，但直接吃一个已启动的 [Process]（Shizuku 通道拿到的就是 Process，复刻同一套等待/取消/超时语义）。
 */
internal fun runProcess(
    process: Process,
    timeoutMs: Long,
    shouldStop: () -> Boolean,
    onStdoutChunk: ((String) -> Unit)? = null,
): ShellExecutor.ShellResult {
    return try {
        process.outputStream.close()
        val outSb = StringBuilder()
        val errSb = StringBuilder()
        val outThread = Thread {
            readCapped(process.inputStream.bufferedReader(Charsets.UTF_8), outSb) { chunk ->
                onStdoutChunk?.invoke(chunk)
            }
        }
        val errThread = Thread { readCapped(process.errorStream.bufferedReader(Charsets.UTF_8), errSb, null) }
        outThread.start()
        errThread.start()
        val deadline = System.currentTimeMillis() + timeoutMs
        var finished = false
        var cancelled = false
        var timedOut = false
        while (true) {
            if (process.waitFor(100, TimeUnit.MILLISECONDS)) {
                finished = true
                break
            }
            if (shouldStop()) {
                cancelled = true
                break
            }
            if (System.currentTimeMillis() > deadline) {
                timedOut = true
                break
            }
        }
        if (!finished) {
            // 先 SIGTERM 再 SIGKILL（审计 C-8/P1-6）：proot 的 `--kill-on-exit` 只在**正常退出**
            // 时清理被 trace 的进程，直接 destroyForcibly 会让 guest 子进程变孤儿；
            // 给 1s 优雅退出的窗口，还不行再强杀。
            terminateProcess(process)
        }
        outThread.join(1000)
        errThread.join(1000)
        val code = when {
            finished -> process.exitValue()
            cancelled -> -2
            else -> -1
        }
        val stderr = if (cancelled) {
            errSb.toString() + "\n[已被用户停止]"
        } else {
            errSb.toString()
        }
        ShellExecutor.ShellResult(code, outSb.toString(), stderr, timedOut)
    } catch (t: Throwable) {
        Log.w("ShellExecutor", "exec failed: ${t.message}")
        ShellExecutor.ShellResult(-1, "", t.message ?: t.javaClass.simpleName)
    }
}

/**
 * 终止一个进程：[graceMs] 内先 SIGTERM（给 proot `--kill-on-exit` 机会清理 tracee），
 * 超时后再 SIGKILL。任何异常都吞掉——收尾路径绝不能自己抛。
 */
internal fun terminateProcess(process: Process, graceMs: Long = 1_000) {
    runCatching {
        process.destroy()
        if (!process.waitFor(graceMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            process.waitFor(2, TimeUnit.SECONDS)
        }
    }
}

/** POSIX shell 单引号转义（nsenter 包装用户命令时使用；单测锁格式）。 */
internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

private fun readCapped(reader: BufferedReader, sb: StringBuilder, onChunk: ((String) -> Unit)? = null) {
    val cap = 64 * 1024
    try {
        reader.use { r ->
            val buf = CharArray(4096)
            while (true) {
                val n = r.read(buf)
                if (n < 0) break
                if (sb.length < cap) sb.append(buf, 0, minOf(n, cap - sb.length))
                if (onChunk != null && n > 0) onChunk(String(buf, 0, n))
            }
        }
    } catch (_: Throwable) {
    }
}
