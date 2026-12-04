package com.mobileagent.execution

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import com.mobileagent.input.AgentIme
import com.mobileagent.perception.DumpResult
import com.mobileagent.perception.UiTreeDumper
import com.mobileagent.perception.UiautomatorXml
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * **root 通道**的设备操作（不需要无障碍）。
 *
 * 原理：Android 自带的能力本来就够用，只是普通 App 没权限调 —— 有 root 就能直接调。
 *
 * | 要做的事 | 无障碍方式 | root 方式（本类） |
 * |---|---|---|
 * | 读屏幕结构 | AccessibilityNodeInfo 树 | `uiautomator dump` → XML → [UiautomatorXml] |
 * | 点按/滑动 | dispatchGesture | `input tap` / `input swipe` |
 * | 截图 | AccessibilityService.takeScreenshot | `screencap -p` |
 * | 返回/主页/最近任务 | performGlobalAction | `input keyevent` |
 * | 输入 ASCII | ACTION_SET_TEXT | `input text` |
 * | 输入中文/emoji | ACTION_SET_TEXT | 临时切到 [AgentIme]（`ime set`）提交文本 |
 *
 * 结论：**有 root 就不需要无障碍**，唯一代价是 dump 慢一些（uiautomator 约 1~2 秒）。
 */
@Singleton
class RootDevice @Inject constructor(
    private val shell: ShellExecutor,
    @ApplicationContext private val context: Context,
) {

    private companion object {
        const val TAG = "RootDevice"
        const val DUMP_TIMEOUT_MS = 25_000L

        /** 没拿到 root 的缓存时长：60 秒后允许重试（用户可能刚补了授权）。 */
        const val FAIL_CACHE_MS = 60_000L
        const val SHORT_TIMEOUT_MS = 15_000L
    }

    private val dumper = UiTreeDumper()

    /**
     * 读屏/截图临时文件放在 **App 外部目录**：root 与 shell（Shizuku）都能写、App 自己也能读。
     * （私有 cacheDir 只有 App 的 uid 和 root 写得了，Shizuku 的 shell 身份写不进去。）
     */
    private fun scratchFile(name: String): File {
        val dir = context.getExternalFilesDir(null) ?: context.cacheDir
        dir.mkdirs()
        val stem = name.substringBeforeLast('.')
        val extension = name.substringAfterLast('.')
        return File(dir, "$stem-${java.util.UUID.randomUUID()}.$extension")
    }

    /** root 可用性缓存：null = 还没测过（第一次会弹 Magisk 授权）。 */
    @Volatile
    private var rootUsable: Boolean? = null

    @Volatile
    private var checkedAt = 0L

    /**
     * 是否可用于特权操作（root 或 Shizuku——两者都走 [ShellExecutor] 的 asRoot 通道）。
     *
     * - 成功结果永久缓存（拿到就是拿到了）；
     * - 失败结果只缓存 [_FAIL_CACHE_MS]：用户可能刚在 Magisk / Shizuku 里补了授权，
     *   不能让一次「没授权/没来得及点允许」把特权通道锁死一整个会话。
     */
    suspend fun available(): Boolean {
        if (rootUsable == true) return true
        val now = android.os.SystemClock.elapsedRealtime()
        if (rootUsable == false && now - checkedAt < FAIL_CACHE_MS) return false
        val ok = runCatching { shell.hasRoot() }.getOrDefault(false) ||
            ShizukuChannel.permissionGranted()
        rootUsable = ok
        checkedAt = now
        return ok
    }

    /** 已缓存的 root 状态（null = 还没测过）；给界面用，不会触发授权弹窗。 */
    fun cachedAvailability(): Boolean? = rootUsable

    /** 用户刚在 Magisk 里改过授权时调用。 */
    fun invalidateRootCache() {
        rootUsable = null
        shell.resetRootCache()
    }

    // ---------- 感知 ----------

    suspend fun screenSizePx(): Pair<Int, Int> {
        val r = shell.execSystem("wm size", asRoot = true, timeoutMs = 8000)
        val match = Regex("(\\d+)x(\\d+)").find(r.stdout)
        return if (match != null) {
            match.groupValues[1].toInt() to match.groupValues[2].toInt()
        } else {
            1080 to 2400
        }
    }

    fun appLabel(pkg: String): String {
        if (pkg.isBlank()) return "未知"
        return try {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, 0)
            }
            pm.getApplicationLabel(info).toString()
        } catch (t: Throwable) {
            pkg
        }
    }

    /**
     * uiautomator dump → 解析 → 复用 [UiTreeDumper] 裁剪成与无障碍通道同格式的元素列表。
     * XML 写到独立的临时文件，再调整权限供本 App 读取；失败后不会复用旧屏幕。
     */
    suspend fun dumpScreen(): DumpResult {
        val file = scratchFile("ma-ui.xml")
        var xml = ""
        var failure = "没有返回可用结构"
        try {
            // Unique per invocation: a failed dump cannot reuse an older screen tree.
            for (attempt in 0 until 2) {
                val result = shell.execSystem(
                    "uiautomator dump ${shQuote(file.absolutePath)} && chmod 666 ${shQuote(file.absolutePath)}",
                    asRoot = true,
                    timeoutMs = DUMP_TIMEOUT_MS,
                )
                xml = if (result.ok) runCatching { file.readText() }.getOrDefault("") else ""
                if (xml.contains("<hierarchy")) break
                failure = result.summary(300)
                if (attempt == 0) delay(400)
            }
        } finally {
            runCatching { file.delete() }
        }
        val parsed = UiautomatorXml.parse(xml)
            ?: throw ToolException(
                "root 读取屏幕失败：$failure（请确认屏幕已解锁并停止其他读屏任务）",
            )
        val (w, h) = screenSizePx()
        val label = appLabel(parsed.packageName)
        val header = "App: $label (${parsed.packageName}) | 屏幕: ${w}x${h}px | 通道: root"
        return dumper.dump(parsed.root, header)
    }

    /** screencap -p → Bitmap（无需无障碍）。 */
    suspend fun screenshot(): Bitmap? {
        val file = scratchFile("ma-shot.png")
        try {
            val r = shell.execSystem(
                "screencap -p ${shQuote(file.absolutePath)} && chmod 666 ${shQuote(file.absolutePath)}",
                asRoot = true,
                timeoutMs = SHORT_TIMEOUT_MS,
            )
            if (!r.ok) {
                Log.w(TAG, "screencap failed: ${r.summary(200)}")
                return null
            }
            return runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
        } finally {
            runCatching { file.delete() }
        }
    }

    // ---------- 执行 ----------

    suspend fun tap(x: Int, y: Int): Boolean {
        // 拟人化（P2-13）：与无障碍通道同一套抖动与节奏（root 通道的特征同样会被风控记录）
        val jx = Humanize.jitter(x)
        val jy = Humanize.jitter(y)
        delay(Humanize.jitterDelayMs())
        return shell.execSystem("input tap $jx $jy", asRoot = true, timeoutMs = SHORT_TIMEOUT_MS).ok
    }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        // 拟人化（P2-13）：端点 ±2px 抖动 + 时长 ±10%（input swipe 只能走直线，轨迹插值留给无障碍通道）
        val duration = Humanize.jitterDurationMs(durationMs.coerceIn(50, 3000))
        val jx1 = Humanize.jitter(x1)
        val jy1 = Humanize.jitter(y1)
        val jx2 = Humanize.jitter(x2)
        val jy2 = Humanize.jitter(y2)
        delay(Humanize.jitterDelayMs())
        return shell.execSystem(
            "input swipe $jx1 $jy1 $jx2 $jy2 $duration",
            asRoot = true,
            timeoutMs = SHORT_TIMEOUT_MS,
        ).ok
    }

    /** 系统按键：back / home / recents / notifications / enter。 */
    suspend fun pressKey(key: String): String {
        val k = key.lowercase().trim()
        if (k == "notifications") {
            val r = shell.execSystem("cmd statusbar expand-notifications", asRoot = true, timeoutMs = SHORT_TIMEOUT_MS)
            if (!r.ok) throw ToolException("打开通知栏失败：${r.summary(160)}")
            delay(350)
            return "已打开通知栏（root）"
        }
        val code = when (k) {
            "back" -> "KEYCODE_BACK"
            "home" -> "KEYCODE_HOME"
            "recents" -> "KEYCODE_APP_SWITCH"
            "enter" -> "KEYCODE_ENTER"
            else -> throw ToolException("不支持的按键：$key（可用：back / home / recents / notifications / enter）")
        }
        val r = shell.execSystem("input keyevent $code", asRoot = true, timeoutMs = SHORT_TIMEOUT_MS)
        if (!r.ok) throw ToolException("按键 $k 失败：${r.summary(160)}")
        delay(300)
        return "已执行 $k（root）"
    }

    /** 纯 ASCII 文本：直接 `input text`（比切输入法快得多）。 */
    suspend fun inputAsciiText(text: String): Boolean {
        val r = shell.execSystem("input text ${shQuote(escapeInputText(text))}", asRoot = true, timeoutMs = SHORT_TIMEOUT_MS)
        return r.ok
    }

    /**
     * 任意文本（中文/emoji）：临时把默认输入法换成 [AgentIme]，提交完立刻切回用户原来的输入法。
     * 这是 root 通道能输入中文的关键——`input text` 只支持 ASCII。
     */
    suspend fun inputImeText(text: String): Boolean {
        val previous = currentIme()
        AgentIme.prepare(text)
        val committed = try {
            if (!switchIme(AgentIme.COMPONENT)) {
                throw ToolException("切换 KAI 输入法失败：无法写入中文文本（可改用无障碍输入）")
            }
            AgentIme.awaitCommit(3000)
        } finally {
            AgentIme.reset()
            // Stopping a task while the temporary IME is active must restore the keyboard.
            withContext(NonCancellable) { restoreIme(previous) }
        }
        if (!committed) {
            throw ToolException(
                "中文文本没能写进输入框：请先用 dump_screen + tap 指定并聚焦输入框（element_id），再重试",
            )
        }
        return true
    }

    // ---------- 输入法切换 ----------

    private suspend fun currentIme(): String? =
        shell.execSystem("settings get secure default_input_method", asRoot = true, timeoutMs = 8000)
            .stdout.trim()
            .takeIf { it.isNotBlank() && it != "null" }

    private suspend fun switchIme(id: String): Boolean {
        shell.execSystem(
            "ime enable $id >/dev/null 2>&1; " +
                "(ime set $id >/dev/null 2>&1 || settings put secure default_input_method $id) >/dev/null 2>&1",
            asRoot = true,
            timeoutMs = SHORT_TIMEOUT_MS,
        )
        delay(180)
        return currentIme() == id
    }

    /**
     * 切回用户原来的输入法，并把自己这个临时输入法收回「未启用」——
     * 不在用户的输入法列表里留下任何东西（下次要输中文时会自动再 enable）。
     */
    private suspend fun restoreIme(previous: String?) {
        if (previous.isNullOrBlank()) {
            // 原来没有默认输入法：清掉我们的，避免残留在用户手机上
            shell.execSystem(
                "ime reset >/dev/null 2>&1; settings delete secure default_input_method >/dev/null 2>&1",
                asRoot = true,
                timeoutMs = 8000,
            )
        } else if (currentIme() != previous) {
            shell.execSystem(
                "(ime set $previous >/dev/null 2>&1 || settings put secure default_input_method $previous) >/dev/null 2>&1",
                asRoot = true,
                timeoutMs = SHORT_TIMEOUT_MS,
            )
        }
        // 只有确认已经切走了，才把自己禁用掉；万一没切回去（还选着我们），
        // 保持启用更安全 —— 否则用户会看到「没有键盘」。
        if (currentIme() != AgentIme.COMPONENT) {
            shell.execSystem("ime disable " + AgentIme.COMPONENT + " >/dev/null 2>&1", asRoot = true, timeoutMs = 8000)
        }
    }

    // ---------- 工具函数（internal 便于单测） ----------

    /** `input text` 用 %s 表示空格；换行无法表达，退化成空格。 */
    internal fun escapeInputText(text: String): String =
        text.replace("\r", "").replace("\n", " ").replace(" ", "%s")

    /** 单引号包裹成 shell 安全字符串（su -c 里还会再经过一层 sh）。 */
    internal fun shQuote(raw: String): String = "'" + raw.replace("'", "'\\''") + "'"
}
