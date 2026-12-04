package com.mobileagent.execution

import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/**
 * Shizuku 通道（免 root 特权执行）：
 *
 * 设备上装了 Shizuku（moe.shizuku.privileged.api）并**启动过服务**、且授权了本应用之后，
 * 我们就能以 **shell 身份（uid 2000）** 执行命令 —— 这是 Android 的"ADB 权限"，
 * 足够支撑 uiautomator dump / input / screencap / ime 这一整套界面操作，
 * 以及读 /sdcard、部分系统查询。**覆盖「没 root、又不想开无障碍」的用户。**
 *
 * 实现说明：官方已在 13.x 弃用 `Shizuku.newProcess`（推荐 UserService，属于重型方案），
 * 但服务端仍支持 —— 这里走 **`IShizukuService.newProcess` + 自写 Process 适配器**：
 * 不引入 UserService 那套独立进程机制，能力够、改动小。
 *
 * 设计约束（沿用项目铁律）：
 * - **没装 / 没启动 / 没授权时整个通道静默**：所有检测都吞异常返回 false，绝不打扰；
 * - 命令执行复用 [runProcess]（与普通进程同一套等待/取消/超时语义，见 ShellExecutor.kt）。
 */
object ShizukuChannel {

    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    /** 权限请求码（结果经监听器回调，与具体 Activity 无关）。 */
    const val REQUEST_CODE = 26261

    /** Shizuku 是否安装（没装就没必要给它排版面引导之外的任何东西）。 */
    fun installed(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    }.getOrDefault(false)

    /** Shizuku 服务是否活着（装而未启动 = false）。 */
    fun binderAlive(): Boolean = runCatching { rikka.shizuku.Shizuku.pingBinder() }.getOrDefault(false)

    /** 是否已授权本应用（未授权时请求会弹 Shizuku 的确认框）。 */
    fun permissionGranted(): Boolean = runCatching {
        binderAlive() &&
            rikka.shizuku.Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** 请求授权（从界面调用；结果经 `Shizuku.addRequestPermissionResultListener` 回调）。 */
    fun requestPermission() {
        runCatching { rikka.shizuku.Shizuku.requestPermission(REQUEST_CODE) }
    }

    /**
     * 以 shell 身份执行命令；返回与普通命令同构的 [ShellExecutor.ShellResult]。
     * 调用方保证不在主线程。
     */
    @Suppress("DEPRECATION")
    fun exec(
        command: String,
        timeoutMs: Long,
        shouldStop: () -> Boolean = { false },
    ): ShellExecutor.ShellResult {
        if (!permissionGranted()) {
            return ShellExecutor.ShellResult(-1, "", "Shizuku 未授权或服务未运行")
        }
        val binder = runCatching { rikka.shizuku.Shizuku.getBinder() }.getOrNull()
            ?: return ShellExecutor.ShellResult(-1, "", "Shizuku binder 不可用（服务未运行）")
        val service = runCatching {
            moe.shizuku.server.IShizukuService.Stub.asInterface(rikka.shizuku.ShizukuBinderWrapper(binder))
        }.getOrNull() ?: return ShellExecutor.ShellResult(-1, "", "Shizuku 服务接口连接失败")
        val remote = runCatching {
            service.newProcess(arrayOf("sh", "-c", command), null, null)
        }.getOrNull() ?: return ShellExecutor.ShellResult(-1, "", "Shizuku 启动进程失败（服务可能刚断开）")
        return runProcess(RemoteProcessAdapter(remote), timeoutMs, shouldStop)
    }

    /**
     * [moe.shizuku.server.IRemoteProcess] → [Process] 适配器：
     * 把 Shizuku 的 AIDL 远端进程包装成标准 Process，交给 [runProcess] 复用同一套
     * 等待/取消/超时/流式读取逻辑（exit=-2 = 被取消、timedOut 标记等语义完全一致）。
     */
    private class RemoteProcessAdapter(
        private val remote: moe.shizuku.server.IRemoteProcess,
    ) : Process() {

        override fun getOutputStream(): OutputStream =
            ParcelFileDescriptor.AutoCloseOutputStream(remote.outputStream)

        override fun getInputStream(): InputStream =
            ParcelFileDescriptor.AutoCloseInputStream(remote.inputStream)

        override fun getErrorStream(): InputStream =
            ParcelFileDescriptor.AutoCloseInputStream(remote.errorStream)

        override fun waitFor(): Int = remote.waitFor()

        /** 轮询 alive()：不与 Process 默认实现（靠 exitValue 抛异常判活）耦合，语义更可靠。 */
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            val deadline = System.nanoTime() + unit.toNanos(timeout)
            while (isAlive) {
                if (System.nanoTime() > deadline) return false
                Thread.sleep(50)
            }
            return true
        }

        override fun exitValue(): Int = try {
            remote.exitValue()
        } catch (t: Throwable) {
            throw IllegalThreadStateException(t.message ?: "process not exited")
        }

        override fun isAlive(): Boolean = runCatching { remote.alive() }.getOrDefault(false)

        override fun destroy() {
            runCatching { remote.destroy() }
        }
    }

    /**
     * 界面展示的状态文案（纯逻辑，可单测）。
     * [serviceRunning] = 服务活着且已授权（能给已有能力的都给了）。
     */
    fun statusText(installed: Boolean, serviceRunning: Boolean): String = when {
        serviceRunning -> "可用（免 root · shell 身份）"
        installed -> "已安装，服务未启动 / 未授权"
        else -> "未安装（可选）"
    }

    /** Shizuku 官方主页（引导用）。 */
    const val HOMEPAGE = "https://shizuku.rikka.app/"

    /** 常见安装来源（GitHub Releases：国内用户也够得着）。 */
    const val RELEASES = "https://github.com/RikkaApps/Shizuku/releases"

    /** 测试注入点：宿主系统是否具备 shell（避免测试在非 Android 环境里误判）。 */
    internal fun shellMarkerExists(): Boolean = File("/system/bin/sh").exists()
}

