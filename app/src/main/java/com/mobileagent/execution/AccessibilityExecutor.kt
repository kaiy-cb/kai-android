package com.mobileagent.execution

import android.accessibilityservice.AccessibilityService
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.mobileagent.perception.DumpResult
import com.mobileagent.perception.UiElement
import com.mobileagent.service.AgentAccessibilityService
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.delay

class ToolException(message: String) : Exception(message)

/**
 * **无障碍通道**的设备操作执行器：节点级操作优先（直接对真实控件做 ACTION_CLICK / ACTION_SET_TEXT），
 * 失败时降级为坐标手势（dispatchGesture）。
 *
 * 只在无障碍已连接时被 [DeviceUi] 使用。没有无障碍但**有 root** 时，
 * [DeviceUi] 会自动改走 [RootDevice]（uiautomator + input + ime），上层无感。
 */
@Singleton
class AccessibilityExecutor @Inject constructor() {

    private val service: AgentAccessibilityService
        get() = AgentAccessibilityService.instance
            ?: throw ToolException(
                "无障碍服务未连接。请到「设置 → 权限与引导」开启 KAI 的无障碍服务后再试。",
            )

    fun isReady(): Boolean = AgentAccessibilityService.isConnected()

    fun dumpScreen(): DumpResult =
        service.dumpScreen() ?: throw ToolException("无法读取屏幕（rootInActiveWindow 为空，可能屏幕已锁定或处于特殊界面）")

    suspend fun clickElement(element: UiElement): String {
        val node = element.payload as? AccessibilityNodeInfo
        if (node != null) {
            var current: AccessibilityNodeInfo? = node
            var depth = 0
            while (current != null && depth < 6) {
                if (current.isClickable || current.isLongClickable) {
                    if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        delay(250)
                        return "已点击 ${describe(element)}（无障碍·节点直点）"
                    }
                    break
                }
                current = current.parent
                depth++
            }
        }
        return if (tap(element.cx, element.cy)) {
            delay(250)
            "已点击 ${describe(element)}（无障碍·坐标点击）"
        } else {
            throw ToolException("点击 ${describe(element)} 失败")
        }
    }

    suspend fun tap(x: Int, y: Int): Boolean {
        // 拟人化（P2-13）：坐标 ±2px 抖动 + 操作前 50~150ms 随机延迟（防风控特征）
        val jx = Humanize.jitter(x)
        val jy = Humanize.jitter(y)
        delay(Humanize.jitterDelayMs())
        val path = Path().apply {
            moveTo(jx.toFloat(), jy.toFloat())
            lineTo(jx + 1f, jy.toFloat())
        }
        return service.performGesture(path, 60)
    }

    suspend fun swipe(direction: String, element: UiElement?, durationMs: Long): String {
        val dir = direction.lowercase().trim()
        if (dir !in listOf("up", "down", "left", "right")) {
            throw ToolException("direction 必须是 up/down/left/right，收到：$direction")
        }
        val (screenW, screenH) = service.screenSizePx()
        var rect = Rect(0, 0, screenW, screenH)

        if (element != null) {
            val node = element.payload as? AccessibilityNodeInfo
            if (node != null && node.isScrollable) {
                val action = if (dir == "up" || dir == "left") {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                if (node.performAction(action)) {
                    delay(300)
                    return "已滚动 ${describe(element)}（无障碍·节点滚动）"
                }
            }
            val bounds = element.payload as? AccessibilityNodeInfo
            if (bounds != null) {
                val r = Rect()
                bounds.getBoundsInScreen(r)
                if (r.width() > 20 && r.height() > 20) rect = r
            }
        }

        val cx = rect.centerX()
        val cy = rect.centerY()
        val dx = (rect.width() * 0.3f).toInt().coerceAtLeast(60)
        val dy = (rect.height() * 0.25f).toInt().coerceAtLeast(60)
        val (x1, y1, x2, y2) = when (dir) {
            "up" -> listOf(cx, cy + dy, cx, cy - dy)
            "down" -> listOf(cx, cy - dy, cx, cy + dy)
            "left" -> listOf(cx + dx, cy, cx - dx, cy)
            else -> listOf(cx - dx, cy, cx + dx, cy)
        }
        // 拟人化（P2-13）：端点 ±2px 抖动 + 轨迹插值（不滑完美直线）+ 操作前随机延迟
        val jx1 = Humanize.jitter(x1)
        val jy1 = Humanize.jitter(y1)
        val jx2 = Humanize.jitter(x2)
        val jy2 = Humanize.jitter(y2)
        delay(Humanize.jitterDelayMs())
        val points = Humanize.swipeWaypoints(jx1, jy1, jx2, jy2)
        val path = Path().apply {
            moveTo(points.first().first, points.first().second)
            points.drop(1).forEach { (px, py) -> lineTo(px, py) }
        }
        val ok = service.performGesture(path, durationMs.coerceIn(50, 3000))
        return if (ok) {
            delay(250)
            "已向 $dir 滑动"
        } else {
            throw ToolException("滑动失败")
        }
    }

    suspend fun inputText(element: UiElement?, text: String, submit: Boolean): String {
        val target = resolveTextTarget(element)
            ?: throw ToolException("找不到可输入的输入框：请先用 dump_screen 查看，并用 element_id 指定输入框")
        if (!target.isEditable) {
            throw ToolException("指定的元素不是输入框（不可编辑），请重新确认 element_id")
        }
        if (!target.isFocused) {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (target.isClickable) target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            delay(150)
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val written = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!written) {
            throw ToolException("写入文本失败：该输入框可能不支持无障碍写文本，可尝试先点击它再重试")
        }
        delay(150)
        var note = ""
        if (submit) {
            val enterOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } else {
                false
            }
            note = if (enterOk) "，并已发送回车" else "（已输入，但未能自动回车，请点击发送按钮）"
        }
        return "已输入文本${note}"
    }

    private fun resolveTextTarget(element: UiElement?): AccessibilityNodeInfo? {
        if (element != null) return element.payload as? AccessibilityNodeInfo
        service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let {
            if (it.isEditable) return it
        }
        return service.registry.all()
            .firstOrNull { "edit" in it.flags }
            ?.payload as? AccessibilityNodeInfo
    }

    suspend fun pressKey(key: String): String {
        val k = key.lowercase().trim()
        when (k) {
            "back", "home", "recents" -> {
                val action = when (k) {
                    "back" -> AccessibilityService.GLOBAL_ACTION_BACK
                    "home" -> AccessibilityService.GLOBAL_ACTION_HOME
                    else -> AccessibilityService.GLOBAL_ACTION_RECENTS
                }
                if (!service.globalAction(action)) throw ToolException("执行 $k 失败")
                delay(350)
                return "已执行 $k"
            }

            "notifications" -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                    throw ToolException("当前系统版本不支持打开通知栏")
                }
                if (!service.globalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)) {
                    throw ToolException("打开通知栏失败")
                }
                delay(350)
                return "已打开通知栏"
            }

            "enter" -> {
                val focus = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && focus != null) {
                    focus.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                } else {
                    false
                }
                if (!ok) throw ToolException("回车失败：没有聚焦的输入框（可改用点击发送按钮）")
                delay(200)
                return "已发送回车"
            }

            else -> throw ToolException("不支持的按键：$key（可用：back / home / recents / notifications / enter）")
        }
    }

    private fun describe(element: UiElement): String =
        if (element.label.isNotEmpty()) "\"${element.label}\"" else element.className
}
