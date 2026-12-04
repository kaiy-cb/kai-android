package com.mobileagent.execution

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.mobileagent.perception.DumpResult
import com.mobileagent.perception.ElementRegistry
import com.mobileagent.perception.UiElement
import com.mobileagent.service.PermissionKind
import com.mobileagent.service.PermissionRequestNotice
import com.mobileagent.service.AgentAccessibilityService
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.delay

/**
 * 界面操作的**通道选择器**：无障碍优先，没开无障碍就用 root，两条都不通才提示用户。
 *
 * 为什么这样排队：
 * - 无障碍已连接时它更快（dump 是内存里的节点树，毫秒级；root 的 uiautomator 要 1~2 秒），
 *   而且能直接对节点做 ACTION_CLICK / ACTION_SET_TEXT，所以能用就用；
 * - 无障碍没开但**有 root** 时完全不需要打扰用户 —— uiautomator / input / screencap / ime
 *   这套能力足以读屏、点按、滑动、截图、输入（含中文）；
 * - 只有「既没无障碍、又没 root」时这次操作才注定失败，此时才通过 [PermissionRequestNotice] 提示一次，
 *   而不是因为「权限没开」这个状态在聊天页常驻一条提示。
 *
 * 两个通道共用同一个 [ElementRegistry]：dump_screen 编号 → tap/input_text 引用编号的语义
 * 与走哪条通道无关，模型不需要知道底层换了实现。
 */
@Singleton
class DeviceUi @Inject constructor(
    private val a11y: AccessibilityExecutor,
    private val root: RootDevice,
) {

    /**
     * 通道选择规则（纯函数，便于单测）：
     * 无障碍优先；没开无障碍但**有 root** 就够用；两条都不通才返回 null（此时才提示用户）。
     */
    enum class Channel { A11Y, ROOT }

    companion object {
        internal fun choose(a11yReady: Boolean, rootReady: Boolean): Channel? = when {
            a11yReady -> Channel.A11Y
            rootReady -> Channel.ROOT
            else -> null
        }
    }

    private val missingChannelHint =
        "请到「设置 → 权限与引导」开启无障碍服务；手机已 root 的话，授权 root 后也可以完全不用无障碍；" +
            "没 root 的话，装 Shizuku 并授权后同样能免 root 操作界面。"

    val registry = ElementRegistry()

    /**
     * 挑一条能用的通道；都不行时提示一次再抛错。
     * [need] 会被拼进给用户看的那句话里（例如「读取屏幕」）。
     */
    private suspend fun pick(need: String) {
        if (choose(a11yReady = a11y.isReady(), rootReady = false) != null) return
        if (choose(a11yReady = false, rootReady = root.available()) != null) return
        val reason = "这次要${need}，但这台手机「无障碍未开启」且「root / Shizuku 都不可用」。"
        PermissionRequestNotice.request(PermissionKind.SCREEN_CONTROL, reason)
        throw ToolException("${reason}${missingChannelHint}")
    }

    /**
     * 无障碍开着、但这次执行失败了：能降级就降级到 root，
     * 降不了就把**真实原因**抛出来（不能反过来提示用户去开一个本来就开着的权限）。
     */
    private suspend fun requireRootAfterA11yFailure(a11yError: Throwable?, need: String) {
        if (root.available()) return
        val detail = a11yError?.message ?: "无障碍通道执行失败"
        throw ToolException("$detail（这次要$need，而 root 也不可用，没有可用的备选通道）")
    }

    /** 当前能力描述：给系统提示词与界面用。 */
    fun describe(): String {
        val a11yOn = a11y.isReady()
        val rootOn = root.cachedAvailability()
        val shizukuOn = ShizukuChannel.permissionGranted()
        return when {
            a11yOn && rootOn == true -> "无障碍已连接（界面操作首选），root 也可用作兜底"
            a11yOn -> "无障碍已连接；无 root（不影响界面操作）"
            rootOn == true -> "无障碍未开启，但 root 可用 —— 界面操作全部走 root，不需要无障碍"
            shizukuOn -> "无障碍未开启，但有 Shizuku（shell 身份）—— 界面操作走 Shizuku，不需要无障碍"
            rootOn == false -> "无障碍未开启、上次检测 root 不可用：屏幕工具会失败（失败时才提示用户；" +
                "装 Shizuku 并授权同样能免 root 操作）"
            else -> "无障碍未开启，root 还没检测过：第一次做屏幕操作时会自动尝试 root（会弹一次 root 授权——" +
                "Magisk / KernelSU / APatch 等，取决于你的 root 方案）"
        }
    }

    /** root 状态的同步快照（null = 还没检测过），给界面用，不触发授权弹窗。 */
    fun rootKnown(): Boolean? = root.cachedAvailability()

    /**
     * 界面操作通道是否**大概率可用**（不触发任何授权弹窗，供工具能力投影用）：
     * 无障碍已连 / Shizuku 已授权 / root 已确认可用，三者任一即可；
     * root 还没检测过（null）按"可能可用"处理——第一次真正操作时再探测，
     * 不能因为"没探测过"一上来就把界面工具藏了。
     */
    fun uiChannelLikelyAvailable(): Boolean =
        a11yConnected() || ShizukuChannel.permissionGranted() || rootKnown() != false

    fun a11yConnected(): Boolean = AgentAccessibilityService.isConnected()

    fun element(id: Int): UiElement = registry.get(id)
        ?: throw ToolException("元素编号 [$id] 不存在或已过期，请先调用 dump_screen 重新获取元素列表")

    // ---------- 感知 ----------

    suspend fun dumpScreen(): DumpResult {
        if (a11y.isReady()) {
            val attempt = runCatching { a11y.dumpScreen() }
            attempt.getOrNull()?.let { result ->
                registry.update(result.elements)
                return result
            }
            // 无障碍开着也读不出来（特殊界面 / rootInActiveWindow 为空）：有 root 就换通道重试
            requireRootAfterA11yFailure(attempt.exceptionOrNull(), "读取屏幕")
        } else {
            pick("读取屏幕")
        }
        val result = root.dumpScreen()
        registry.update(result.elements)
        return result
    }

    suspend fun screenshot(): Bitmap? {
        if (a11y.isReady()) {
            runCatching { AgentAccessibilityService.instance?.captureScreenshot() }
                .getOrNull()
                ?.let { return it }
        }
        if (root.available()) {
            return runCatching { root.screenshot() }.getOrNull()
        }
        return null
    }

    // ---------- 执行 ----------

    suspend fun clickElement(id: Int): String {
        val element = element(id)
        val node = element.payload as? AccessibilityNodeInfo
        var lastError: Throwable? = null
        if (node != null && a11y.isReady()) {
            val attempt = runCatching { a11y.clickElement(element) }
            attempt.getOrNull()?.let { return withId(id, it) }
            lastError = attempt.exceptionOrNull()
        }
        if (a11y.isReady()) {
            val attempt = runCatching { a11y.tap(element.cx, element.cy) }
            if (attempt.getOrDefault(false)) {
                delay(250)
                return "已点击 [$id] ${describe(element)}（无障碍·坐标点击）"
            }
            lastError = attempt.exceptionOrNull() ?: lastError
            requireRootAfterA11yFailure(lastError, "点按屏幕")
        } else {
            pick("点按屏幕")
        }
        if (root.tap(element.cx, element.cy)) {
            delay(250)
            return "已点击 [$id] ${describe(element)}（root·坐标点击）"
        }
        throw ToolException("点击 [$id] ${describe(element)} 失败：两条通道都没成功")
    }

    suspend fun tap(x: Int, y: Int): Boolean {
        if (a11y.isReady()) {
            if (runCatching { a11y.tap(x, y) }.getOrDefault(false)) return true
            requireRootAfterA11yFailure(null, "点按屏幕")
        } else {
            pick("点按屏幕")
        }
        return root.tap(x, y)
    }

    suspend fun swipe(direction: String, elementId: Int?, durationMs: Long): String {
        val dir = direction.lowercase().trim()
        if (dir !in listOf("up", "down", "left", "right")) {
            throw ToolException("direction 必须是 up/down/left/right，收到：$direction")
        }
        val element = elementId?.let { element(it) }
        if (a11y.isReady()) {
            val attempt = runCatching { a11y.swipe(dir, element, durationMs) }
            attempt.getOrNull()?.let { return it }
            requireRootAfterA11yFailure(attempt.exceptionOrNull(), "滑动屏幕")
        } else {
            pick("滑动屏幕")
        }
        val (screenW, screenH) = root.screenSizePx()
        var rect = Rect(0, 0, screenW, screenH)
        (element?.payload as? IntArray)?.let { b ->
            if (b.size >= 4 && b[2] - b[0] > 20 && b[3] - b[1] > 20) rect = Rect(b[0], b[1], b[2], b[3])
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
        if (!root.swipe(x1, y1, x2, y2, durationMs)) throw ToolException("滑动失败（root）")
        delay(250)
        return "已向 $dir 滑动（root）"
    }

    suspend fun inputText(elementId: Int?, text: String, submit: Boolean): String {
        val element = elementId?.let { element(it) }
        if (a11y.isReady()) {
            val attempt = runCatching { a11y.inputText(element, text, submit) }
            attempt.getOrNull()?.let { return it }
            requireRootAfterA11yFailure(attempt.exceptionOrNull(), "输入文本")
        } else {
            pick("输入文本")
        }
        // root 通道：先把输入框点聚焦（root 没有 ACTION_SET_TEXT，文本要落进有输入连接的地方）
        val target = element ?: registry.all().firstOrNull { "edit" in it.flags }
        if (target != null) {
            root.tap(target.cx, target.cy)
            delay(350)
        }
        if (text.all { it.code in 32..126 }) {
            if (!root.inputAsciiText(text)) throw ToolException("输入文本失败（root·input text）")
        } else {
            root.inputImeText(text)
        }
        var note = "（root）"
        if (submit) {
            runCatching { root.pressKey("enter") }
            note = "（root，并已按回车）"
        }
        delay(200)
        return "已输入文本$note"
    }

    suspend fun pressKey(key: String): String {
        if (a11y.isReady()) {
            val attempt = runCatching { a11y.pressKey(key) }
            attempt.getOrNull()?.let { return it }
            requireRootAfterA11yFailure(attempt.exceptionOrNull(), "按系统按键")
        } else {
            pick("按系统按键")
        }
        return root.pressKey(key)
    }

    private fun withId(id: Int, message: String): String =
        if (message.startsWith("已点击")) message.replaceFirst("已点击 ", "已点击 [$id] ") else message

    private fun describe(element: UiElement): String {
        val label = element.label.takeIf { it.isNotBlank() } ?: element.className
        return "${element.className} \"$label\""
    }
}
