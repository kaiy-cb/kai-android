package com.mobileagent.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import com.mobileagent.perception.A11yNode
import com.mobileagent.perception.DumpResult
import com.mobileagent.perception.ElementRegistry
import com.mobileagent.perception.UiTreeDumper
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * 核心无障碍服务：
 * - 读取屏幕（无障碍树 → 裁剪文本 / 截图）
 * - 执行手势（坐标点击、滑动）与全局动作（返回/主页/最近任务）
 *
 * 节点级操作（按 element_id 点击、输入）由 execution/AccessibilityExecutor 基于本服务完成。
 */
class AgentAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "AgentA11y"

        @Volatile
        var instance: AgentAccessibilityService? = null
            private set

        /** 无障碍连接的实时状态：界面靠它显示「已断开，点这里重开」的提示条。 */
        private val _connected = kotlinx.coroutines.flow.MutableStateFlow(false)
        val connected: kotlinx.coroutines.flow.StateFlow<Boolean> = _connected

        fun isConnected(): Boolean = instance != null

        /** 检查系统设置里是否已启用本服务（用于引导页状态显示）。 */
        fun isEnabledInSettings(context: Context): Boolean {
            val expected = ComponentName(context, AgentAccessibilityService::class.java)
            val setting = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            if (setting.isBlank()) return false
            val full = expected.flattenToString()
            val short = expected.flattenToShortString()
            return setting.split(':').any {
                it.equals(full, ignoreCase = true) || it.equals(short, ignoreCase = true)
            }
        }
    }

    private val dumper = UiTreeDumper()
    val registry = ElementRegistry()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _connected.value = true
        Log.i(TAG, "accessibility service connected")
    }

    override fun onDestroy() {
        if (instance === this) { instance = null; _connected.value = false }
        super.onDestroy()
        Log.i(TAG, "accessibility service destroyed")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    // ---------- 感知 ----------

    fun screenSizePx(): Pair<Int, Int> {
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = wm.currentWindowMetrics.bounds
                b.width() to b.height()
            } else {
                @Suppress("DEPRECATION")
                val size = android.graphics.Point().also { wm.defaultDisplay.getRealSize(it) }
                size.x to size.y
            }
        } catch (t: Throwable) {
            Log.w(TAG, "screenSize failed: ${t.message}")
            1080 to 2400
        }
    }

    fun appLabel(pkg: String): String {
        if (pkg.isBlank()) return "未知"
        return try {
            val pm = packageManager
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

    /** 解析当前屏幕，返回裁剪后的文本与元素列表（同时刷新 registry）。 */
    fun dumpScreen(): DumpResult? {
        val root = rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString().orEmpty()
        val (w, h) = screenSizePx()
        val header = "App: ${appLabel(pkg)} ($pkg) | 屏幕: ${w}x${h}px"
        val result = dumper.dump(A11yNode(root), header)
        registry.update(result.elements)
        return result
    }

    /** 截图（Android 11+，系统限制最小间隔约 333ms）。 */
    suspend fun captureScreenshot(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    ContextCompat.getMainExecutor(this),
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                            val bmp = try {
                                val hw = screenshot.hardwareBuffer
                                val copy = Bitmap.wrapHardwareBuffer(hw, screenshot.colorSpace)
                                    ?.copy(Bitmap.Config.ARGB_8888, false)
                                hw.close()
                                copy
                            } catch (t: Throwable) {
                                Log.w(TAG, "screenshot decode failed: ${t.message}")
                                null
                            }
                            if (cont.isActive) cont.resume(bmp)
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.w(TAG, "takeScreenshot failed: $errorCode")
                            if (cont.isActive) cont.resume(null)
                        }
                    },
                )
            } catch (t: Throwable) {
                Log.w(TAG, "takeScreenshot threw: ${t.message}")
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    // ---------- 执行 ----------

    /** 派发手势（坐标点击、滑动）。 */
    suspend fun performGesture(path: Path, durationMs: Long): Boolean = suspendCancellableCoroutine { cont ->
        val desc = try {
            GestureDescription.Builder()
                .addStroke(
                    GestureDescription.StrokeDescription(
                        path, 0, durationMs.coerceIn(1, GestureDescription.getMaxGestureDuration()),
                    ),
                )
                .build()
        } catch (t: Throwable) {
            if (cont.isActive) cont.resume(false)
            return@suspendCancellableCoroutine
        }
        val dispatched = try {
            dispatchGesture(desc, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            }, null)
        } catch (t: Throwable) {
            Log.w(TAG, "dispatchGesture threw: ${t.message}")
            false
        }
        if (!dispatched && cont.isActive) cont.resume(false)
    }

    fun globalAction(action: Int): Boolean = try {
        performGlobalAction(action)
    } catch (t: Throwable) {
        Log.w(TAG, "globalAction failed: ${t.message}")
        false
    }
}
