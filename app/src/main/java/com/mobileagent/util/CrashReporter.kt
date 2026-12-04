package com.mobileagent.util

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃记录：**App 自己抓崩溃，落到文件里**。
 *
 * 为什么必须有（真实事故）：用户升级后"一打开就闪退"，而 App **自己没有任何崩溃记录** ——
 * 只能靠用户额外装一个第三方 App（AppErrorsTracking）才拿到堆栈。没有这个，
 * release 包一旦启动即崩，等于用户彻底没法用、我们也没法查。
 *
 * 设计取舍：
 * - **不引第三方 SDK**（ACRA/Sentry/Crashlytics）：前两者体积与依赖不小，
 *   Crashlytics 依赖 GMS（国内机型可能初始化失败）。这里要的只是"留下证据"，自写 ~80 行足够；
 * - **纯本地、不联网**：崩溃堆栈可能含用户数据，不外发；
 * - **release 也生效**（DebugRunner 只在 debug 编译，靠不住）；
 * - **同步写盘**：进程马上要死，不能用协程/异步；
 * - **保留最近 N 个**：不能让崩溃文件无限堆积。
 */
object CrashReporter {

    private const val DIR = "crashes"
    private const val MAX_FILES = 10

    /** 最近一次崩溃的目录（设置页可读）。 */
    fun dir(context: Context): File =
        File(context.filesDir, DIR).also { runCatching { it.mkdirs() } }

    /** 装上全局崩溃钩子。放在 Application.onCreate 的最前面。 */
    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            // 先写盘（同步），再交回系统默认处理 —— 否则系统崩溃对话框/系统记录会消失
            runCatching { write(app, thread, throwable) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun write(context: Context, thread: Thread, throwable: Throwable) {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir(context), "crash-" + stamp + ".txt")
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val text = buildString {
            appendLine("时间：" + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            appendLine("线程：" + thread.name + "（id=" + thread.id + "）")
            appendLine("版本：" + appVersion(context))
            appendLine("异常：" + throwable.javaClass.name)
            appendLine("信息：" + (throwable.message ?: "(无)"))
            appendLine()
            appendLine("堆栈：")
            appendLine(sw.toString())
        }
        file.writeText(text)
        prune(context)
    }

    private fun appVersion(context: Context): String = runCatching {
        val pm = context.packageManager
        val info = pm.getPackageInfo(context.packageName, 0)
        info.versionName + "(" + info.longVersionCode + ")"
    }.getOrDefault("未知")

    /** 只留最近 [MAX_FILES] 个崩溃文件。 */
    private fun prune(context: Context) {
        runCatching {
            val all = com.mobileagent.util.SafeFiles.listFiles(dir(context))?.sortedByDescending { it.name }.orEmpty()
            all.drop(MAX_FILES).forEach { it.delete() }
        }
    }

    /** 读最近的崩溃记录（设置页展示；没有就返回 null）。 */
    fun latest(context: Context): Pair<File, String>? = runCatching {
        val f = com.mobileagent.util.SafeFiles.listFiles(dir(context))?.sortedByDescending { it.name }?.firstOrNull() ?: return null
        f to f.readText()
    }.getOrNull()

    fun clear(context: Context) {
        runCatching { com.mobileagent.util.SafeFiles.listFiles(dir(context))?.forEach { it.delete() } }
    }
}
