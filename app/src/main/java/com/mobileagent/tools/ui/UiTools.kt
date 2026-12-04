package com.mobileagent.tools.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import com.mobileagent.util.AgentNotifications
import com.mobileagent.MainActivity
import com.mobileagent.execution.AppLauncher
import com.mobileagent.execution.DeviceUi
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ApprovalMode
import com.mobileagent.tools.RunContextHolder
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.bool
import com.mobileagent.tools.int
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject

/**
 * 界面操作的敏感目标策略（审计 SEC-08 最小止血；纯逻辑，可单测）。
 *
 * 背景：tap / input_text / swipe 在「自动审核」档是免审直接执行的，对任何 App 一视同仁——
 * 网页/屏幕/通知里的注入文本可以让 Agent 在银行、支付、社交、系统设置里点按/输入，
 * 甚至无声把密码填进密码框（OWASP LLM06 Excessive Agency）。
 *
 * R2-P1 误伤收敛后的口径（既保留可用性，又堵住"零弹窗操作敏感 App"）：
 * - **密码框**（AccessibilityNodeInfo.isPassword / inputType 密码变体）→ AUTO 档必问；
 * - **一级敏感包**（银行/支付/密码管理器/系统设置，见 [CRITICAL_PACKAGES]）→ tap/input_text 都问；
 * - **二级敏感包**（社交/内容，见 [SOCIAL_PACKAGES]）→ 只在 input_text / 提交类 tap（发送/支付/确认）
 *   时问；滑动/滚动/纯导航不打扰（否则微信每个动作一个审批卡，用户会被逼去 YOLO）；
 * - 无法确认前台包名 → 对 tap/input_text 保守问一次（结果里仍如实标注）；
 * - 「逐次询问」档本来就会为界面操作弹审批卡，不重复问；「完全同意」档保持档位语义。
 *
 * "记住"不再写永久 `allow *` 规则：改为**会话内允许**（[rememberForSession]，30 分钟，
 * 不落 permissions.txt），避免一次点击变成永久放开一个 App。
 */
object UiSensitivePolicy {

    /**
     * 一级敏感包（银行 / 支付 / 密码管理器 / 系统设置）：点按/输入可能直接涉及转账、付款、
     * 改权限/锁屏/无障碍 → 不分动作，AUTO 档都要用户亲眼看一次。
     */
    val SENSITIVE_PACKAGES: Set<String> = setOf(
        // 系统设置：改权限/锁屏/无障碍等，Agent 不该无声操作
        "com.android.settings",
        // 支付/银行
        "com.eg.android.AlipayGphone", // 支付宝
        "com.unionpay",                // 云闪付
        "com.icbc",                    // 工商银行
        "com.chinamworld.bocmbci",     // 中国银行
        "com.android.bankabc",         // 农业银行
        "com.ccb.longjiLife",          // 建设银行
        "com.cmbchina",                // 招商银行
        "com.bankcomm",                // 交通银行
        "com.pingan.paces.ccms",       // 平安口袋银行
        "com.tenpay",                  // 微信/QQ 支付
        "com.paypal.android.p2pmobile",
        // 密码管理器
        "com.x8bit.bitwarden",         // Bitwarden
        "com.onepassword.android",
        "com.lastpass.lpandroid",
        "com.keepassdroid",
        // 社交（发消息/发帖/支付都在里面；微信同时是支付工具）
        "com.tencent.mm",              // 微信
        "com.tencent.mobileqq",        // QQ
        "com.sina.weibo",              // 微博
        "com.zhihu.android",
        "com.instagram.android",
        "com.facebook.katana",
        "com.twitter.android",
    )

    /**
     * 一级敏感包（银行 / 支付 / 密码管理器 / 系统设置）：这些 App 里的点按/输入可能直接涉及
     * 转账、付款、改权限/锁屏/无障碍 → 不分动作，AUTO 档都要用户亲眼看一次。
     */
    val CRITICAL_PACKAGES: Set<String> = setOf(
        "com.android.settings",
        "com.eg.android.AlipayGphone",
        "com.unionpay",
        "com.icbc",
        "com.chinamworld.bocmbci",
        "com.android.bankabc",
        "com.ccb.longjiLife",
        "com.cmbchina",
        "com.bankcomm",
        "com.pingan.paces.ccms",
        "com.tenpay",
        "com.paypal.android.p2pmobile",
        "com.x8bit.bitwarden",
        "com.onepassword.android",
        "com.lastpass.lpandroid",
        "com.keepassdroid",
    )

    /**
     * 二级敏感包（社交/内容）：只在 input_text 或"提交类 tap"（发送/支付/确认…）时确认；
     * 滚动、翻页、纯导航不打扰（否则微信每个动作一个审批卡，用户会被逼去 YOLO）。
     */
    val SOCIAL_PACKAGES: Set<String> = setOf(
        "com.tencent.mm",
        "com.tencent.mobileqq",
        "com.sina.weibo",
        "com.zhihu.android",
        "com.instagram.android",
        "com.facebook.katana",
        "com.twitter.android",
    )

    /** "会代替用户提交"的控件标签（发送/提交/支付/确认…）：二级敏感包里这类 tap 必须确认。 */
    private val COMMIT_WORDS = listOf(
        "发送", "提交", "支付", "付款", "确认", "购买", "转账", "下单", "删除", "授权", "领取", "充值",
    )

    // ---------- 会话内允许（R2-P1：保留"记住"，但不写永久规则） ----------

    private data class SessionAllow(
        val conversationId: Long?,
        val pkg: String,
        val tool: String,
        val at: Long,
    )

    private const val SESSION_ALLOW_TTL_MS = 30 * 60_000L

    private val sessionAllows =
        java.util.concurrent.CopyOnWriteArrayList<SessionAllow>()

    /** 记一次"本会话内允许对该 App 的这个动作不再问"（30 分钟，不写 permissions.txt）。 */
    fun rememberForSession(conversationId: Long?, packageName: String?, toolName: String) {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty() || toolName.isBlank()) return
        val now = System.currentTimeMillis()
        sessionAllows.removeAll { now - it.at > SESSION_ALLOW_TTL_MS }
        sessionAllows.add(SessionAllow(conversationId, pkg, toolName, now))
    }

    /** 本会话是否已允许对该 App 的这个动作。 */
    fun isSessionApproved(conversationId: Long?, packageName: String?, toolName: String): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty()) return false
        val now = System.currentTimeMillis()
        return sessionAllows.any {
            it.conversationId == conversationId && it.pkg == pkg && it.tool == toolName &&
                now - it.at <= SESSION_ALLOW_TTL_MS
        }
    }

    fun clearSessionAllowsForTest() {
        sessionAllows.clear()
    }

    /** 一级敏感包（银行/支付/密码管理器/系统设置）。 */
    fun isCriticalPackage(packageName: String?): Boolean = matches(CRITICAL_PACKAGES, packageName)

    /** 二级敏感包（社交/内容）。 */
    fun isSocialPackage(packageName: String?): Boolean = matches(SOCIAL_PACKAGES, packageName)

    /** 控件标签是否属于"会代替用户提交"的动作（发送/支付/确认…）。 */
    fun isCommitLabel(label: String?): Boolean {
        val text = label?.trim().orEmpty()
        if (text.isEmpty()) return false
        return COMMIT_WORDS.any { text.contains(it) }
    }

    private fun matches(packages: Set<String>, packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty()) return false
        return packages.any { pattern ->
            val p = pattern.lowercase()
            if (p.endsWith(".*")) pkg.startsWith(p.dropLast(1)) else pkg == p
        }
    }

    /** 包名是否敏感（精确匹配，或前缀规则 `com.bank.*`）。空白/未知包名返回 false。 */
    fun isSensitivePackage(packageName: String?): Boolean =
        matches(SENSITIVE_PACKAGES, packageName)

    /** inputType 是否属于密码变体（纯整数逻辑，不依赖 Android 运行时）。 */
    fun passwordInputType(inputType: Int): Boolean {
        val variation = inputType and android.text.InputType.TYPE_MASK_VARIATION
        val passwordVariations = intArrayOf(
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
            android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD,
        )
        return passwordVariations.any { (it and android.text.InputType.TYPE_MASK_VARIATION) == variation && variation != 0 }
    }

    /** 控件是否密码框（无障碍的 isPassword 是最可靠的判据，inputType 兜底）。 */
    fun isPasswordField(isPassword: Boolean, inputType: Int): Boolean =
        isPassword || passwordInputType(inputType)

    /**
     * 「自动审核」档下这次界面操作是否需要额外弹一次确认（R2-P1 误伤收敛后）。
     *
     * @param toolName tap / input_text（swipe 已不在敏感工具集里：滚动无副作用）
     * @param criticalPackage 一级敏感包（银行/支付/密码管理器/系统设置）→ 任何动作都问
     * @param commitLabel 控件标签是"发送/提交/支付/确认"这类提交动作 → 二级敏感包也要问
     * @param unknownPackage 无法确认前台包名（保守问一次；结果里会如实标注）
     */
    fun requiresAutoConfirmation(
        mode: ApprovalMode,
        passwordField: Boolean,
        sensitivePackage: Boolean,
        toolName: String = "tap",
        criticalPackage: Boolean = false,
        commitLabel: Boolean = false,
        unknownPackage: Boolean = false,
    ): Boolean {
        if (mode != ApprovalMode.AUTO) return false
        if (passwordField) return true
        if (criticalPackage) return true
        if (unknownPackage) return true
        if (!sensitivePackage) return false
        // 二级敏感包：只在"替用户说话/提交"时打扰（滚动/导航不弹，避免把用户逼去 YOLO）
        return toolName == "input_text" || commitLabel
    }

    /** 审批卡上的原因文案：让用户一眼看到"哪个 App、什么控件、为什么问"。 */
    fun autoConfirmReason(packageName: String?, passwordField: Boolean, label: String?): String = buildString {
        append("界面操作的目标")
        if (!packageName.isNullOrBlank()) append("在敏感应用 $packageName 里") else append("无法确认前台应用")
        if (passwordField) append("，且目标是**密码输入框**")
        if (!label.isNullOrBlank()) append("（控件：${label.take(60)}）")
        append("；自动审核档下界面操作默认不问，但敏感应用/密码框必须你亲眼看一次")
    }

    /**
     * dump_screen 的头部形如 `App: 微信 (com.tencent.mm) | 屏幕: 1080x2400px`；
     * 取最后一个"包名形态"的括号内容（标签里也可能带括号，取最后一个更稳）。
     */
    fun packageFromDumpHeader(text: String): String? {
        val header = text.lineSequence().firstOrNull()?.takeIf { it.contains("App:") } ?: return null
        return PACKAGE_IN_TEXT.findAll(header).lastOrNull()?.groupValues?.getOrNull(1)
    }

    /** open_app 的结果形如 `已启动「微信」（com.tencent.mm）`；不是启动成功返回 null。 */
    fun packageFromAppLaunchResult(text: String): String? {
        if (!text.startsWith("已启动")) return null
        return PACKAGE_IN_TEXT.findAll(text).lastOrNull()?.groupValues?.getOrNull(1)
    }

    private val PACKAGE_IN_TEXT = Regex(
        """[（(]([a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z0-9_]+)+)[）)]""",
    )

    /** 结果里的诚实标注：包名不可用时明确告诉模型"这次没做敏感应用校验"。 */
    fun unknownPackageNote(packageName: String?): String =
        if (packageName.isNullOrBlank()) {
            "\n（未能确认前台应用包名：本次界面操作没有做敏感应用校验。先 dump_screen 可以让后续操作有包名判断。）"
        } else {
            ""
        }

    /**
     * 敏感应用/密码框提示（2026-10-28）：完整说明已随工具描述搬到云端内容包，
     * 这里只留一句短兜底（也供 UiSensitivePolicyTest 断言"说明里提到密码框"）。
     */
    const val DESCRIPTION_NOTE: String = "敏感应用与密码框在自动审核档会先请用户确认。"
}

/** 手机操作类工具（感知 + 触控 + 应用启动）。 */
@Singleton
class UiTools @Inject constructor(
    private val device: DeviceUi,
    @ApplicationContext private val context: Context,
) {

    /**
     * 最近一次 dump_screen 看到的前台包名（**按会话隔离**，复审 P2）。
     *
     * 为什么需要缓存：root 通道的元素 payload 只有坐标（[IntArray]），拿不到 `packageName`；
     * 界面工具的调用顺序实务上是 dump_screen → tap/input_text，用最近一次 dump 的包名做
     * 敏感包判断是"最小止血"里成本最低、且不额外增加一次 1~2 秒 root dump 的做法。
     * 包名不可靠时（open_app/open_deep_link 之后没 dump）宁可为空并如实标注，不猜。
     *
     * 为什么按会话：多会话并行（最多 5 个任务）时，A 会话 dump 微信后再 dump 别的，
     * 会覆盖 B 会话的包名 → SEC-08 可能按错误的 App 判断（漏确认或误弹）。
     * 没有会话上下文（调试入口/子代理）时用 [KEYLESS_CONVERSATION] 哨兵。
     */
    private val lastDumpPackages = java.util.concurrent.ConcurrentHashMap<Long, String>()

    /** 没有会话上下文（调试入口/子代理）时的哨兵 key（ConcurrentHashMap 不收 null key）。 */
    private val KEYLESS_CONVERSATION = Long.MIN_VALUE

    private fun lastDumpPackage(conversationId: Long? = com.mobileagent.tools.RunContextHolder.conversationId): String? =
        lastDumpPackages[conversationId ?: KEYLESS_CONVERSATION]

    private fun setLastDumpPackage(pkg: String?, conversationId: Long? = com.mobileagent.tools.RunContextHolder.conversationId) {
        val key = conversationId ?: KEYLESS_CONVERSATION
        if (pkg.isNullOrBlank()) lastDumpPackages.remove(key) else lastDumpPackages[key] = pkg
    }

    /** 一次界面操作的目标信息（SEC-08：敏感包/密码框判定）。 */
    data class UiTargetInfo(
        val packageName: String?,
        val passwordField: Boolean,
        val label: String?,
    )

    /**
     * 只读检查目标控件（不执行任何动作）：
     * - 有 element_id → 从元素 payload 的 `AccessibilityNodeInfo` 拿包名/isPassword（无障碍通道最可靠）；
     * - 没有/拿不到 → 退回最近一次 dump_screen 的包名（root 通道的兜底）。
     */
    fun inspectTarget(elementId: Int?): UiTargetInfo {
        val element = elementId?.let { runCatching { device.element(it) }.getOrNull() }
        val node = element?.payload as? android.view.accessibility.AccessibilityNodeInfo
        val pkg = node?.packageName?.toString()?.takeIf { it.isNotBlank() } ?: lastDumpPackage()
        val password = node != null &&
            UiSensitivePolicy.isPasswordField(node.isPassword, node.inputType)
        val label = element?.label?.takeIf { it.isNotBlank() } ?: element?.className
        return UiTargetInfo(pkg, password, label)
    }

    /** 当前已知的前台包名（null = 不知道；调用方应如实标注而不是猜）。 */
    fun lastKnownPackage(): String? = lastDumpPackage()

    private fun withPackageNote(text: String, elementId: Int?): String =
        text + UiSensitivePolicy.unknownPackageNote(inspectTarget(elementId).packageName)

    /** 动作自证的最低变化阈值（纯逻辑在 [ScreenDiff] 里，可单测）。 */
    private val MIN_CHANGE_PERCENT = ScreenDiff.MIN_CHANGE_PERCENT

    /**
     * 截图落盘时回调（真实路径）。由 AgentLoop 注入：它把这张图**记成一条图片消息**，
     * 于是用户在聊天里直接看得到证据。工具本身不碰数据库（保持可测、可复用）。
     */
    private val screenshotHandlers = ScreenshotHandlerRegistry()

    /**
     * 「这一屏有没有变化」的轻量基准：只存 32x64 的灰度缩略图（2048 个采样点），
     * 不占内存、也不需要 OCR——模型问"刚才的操作生效了吗"时用 screenshot 的
     * compare_to_previous 参数就能拿到客观答案。
     */
    private data class ScreenFingerprint(val cells: IntArray)

    private val lastFingerprints = java.util.concurrent.ConcurrentHashMap<Long?, ScreenFingerprint>()

    private fun fingerprint(bitmap: Bitmap): ScreenFingerprint {
        val gw = 32
        val gh = 64
        val cells = IntArray(gw * gh)
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                val x = (bitmap.width - 1).coerceAtLeast(0) * gx / (gw - 1).coerceAtLeast(1)
                val y = (bitmap.height - 1).coerceAtLeast(0) * gy / (gh - 1).coerceAtLeast(1)
                val c = bitmap.getPixel(x, y)
                val luma = ((c shr 16 and 0xFF) * 299 + (c shr 8 and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
                cells[gy * gw + gx] = luma
            }
        }
        return ScreenFingerprint(cells)
    }

    /** 指纹表的键：没有会话上下文（如调试入口/子代理）时用哨兵值——ConcurrentHashMap 不接受 null 键。 */
    private fun fingerprintKey(): Long = RunContextHolder.conversationId ?: -1L

    /** @return 与上次截图的差异描述；首次截图返回"作为基准"。 */
    private fun compareWithPrevious(conversationId: Long?, bitmap: Bitmap): String {
        val fp = fingerprint(bitmap)
        val previous = lastFingerprints.put(conversationId ?: -1L, fp)
        if (previous == null || previous.cells.size != fp.cells.size) {
            return "\n对比基准：这是本轮第一次截图，已记为基准（再截一张可比较差异）。"
        }
        val gw = 32
        val gh = 64
        var changed = 0
        var minX = gw
        var minY = gh
        var maxX = -1
        var maxY = -1
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                val i = gy * gw + gx
                if (kotlin.math.abs(fp.cells[i] - previous.cells[i]) > 24) {
                    changed++
                    if (gx < minX) minX = gx
                    if (gy < minY) minY = gy
                    if (gx > maxX) maxX = gx
                    if (gy > maxY) maxY = gy
                }
            }
        }
        val pct = changed * 100 / (gw * gh)
        return if (changed == 0) {
            "\n对比上次截图：画面**没有变化**（0% 区域不同）。"
        } else {
            "\n对比上次截图：约 $pct% 的区域有变化；差异范围约 x=${minX * 100 / gw}%~${(maxX + 1) * 100 / gw}%、" +
                "y=${minY * 100 / gh}%~${(maxY + 1) * 100 / gh}%（相对屏幕百分比）。"
        }
    }

    /**
     * 动作自证（对标 mobile-harness 的「动作必须能自证」）。
     *
     * 问题：原来 tap/swipe/input_text 只回「已点击」，而 `input tap` 永远返回成功——
     * 点空了、元素不可点、页面没响应，模型都不知道，于是会盲目继续下几步。
     * 做法：动作前现拍一张"动作前"指纹，动作后等画面稳定再拍一张对比，
     * 把「画面变化百分比」直接写进工具结果；没有变化就明确警告并提示先用
     * dump_screen 复核，而不是让模型重复同一个动作。
     *
     * 真机教训：**不要复用上一次动作后的指纹当基准**——页面切换动画可能还没结束，
     * 会把"动画中间帧"当成基准，下一次动作误报"已生效 22~34%"（实测踩到）。
     * 每次动作前现拍一张，画面此时是静止的，对比才可信。代价是每个动作多一张截图。
     */
    /**
     * 动作后自证（0.1.76 性能改造）：用**无障碍界面树**做前后对比，不再每个动作都截两张图。
     * 优点：不产生图像 token、不等渲染、速度快；常规界面变化（文字/元素/页面）都能识别。
     * 只有截图本身失败/无障碍树不可用时，才提示模型用 dump_screen 复核。
     */
    private suspend fun uiTreeFingerprint(): String? = runCatching {
        val r = device.dumpScreen()
        r.elements.joinToString("|") { it.id.toString() + ":" + it.label } + "#" + r.totalNodes
    }.getOrNull()

    private suspend fun actionBaseline(): String? = uiTreeFingerprint()

    private suspend fun verifyAction(before: String?): String {
        if (before == null) {
            return "\n自证：界面树不可用，无法自动验证；需要确认请用 dump_screen。"
        }
        delay(250)
        var after = uiTreeFingerprint()
        if (after == null) {
            return "\n自证：操作后界面树读取失败；需要确认请用 dump_screen。"
        }
        if (after == before) {
            // 复核一次：可能是页面过渡/异步加载
            delay(400)
            after = uiTreeFingerprint()
        }
        return if (after != null && after != before) {
            "\n自证：界面已变化（无障碍树对比通过，无需再截图确认）。"
        } else {
            "\n自证：⚠ 未检测到界面变化——可能没点中、元素不可点或页面没响应。" +
                "下一步先 dump_screen 看当前状态，再换元素/坐标或换方式；不要重复同一个动作。"
        }
    }

    private fun bringKaiToForeground() {
        runCatching {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
    }

    /** 注册指定会话的截图回调；并行任务不会互相覆盖。 */
    fun setScreenshotHandler(
        conversationId: Long?,
        handler: suspend (path: String, caption: String) -> Unit,
    ) {
        screenshotHandlers.set(conversationId, handler)
    }

    fun clearScreenshotHandler(conversationId: Long?) {
        screenshotHandlers.clear(conversationId)
    }

    /**
     * 界面工具当前是否值得暴露给模型（工具能力投影）：
     * 无障碍/root/Shizuku 全不可用时，tap/screenshot 这类工具只会白调一轮。
     */
    fun availableForModel(): Boolean =
        runCatching { device.uiChannelLikelyAvailable() }.getOrDefault(true)

    /** 调试/兼容旧调用方的默认回调。 */
    var onScreenshot: (suspend (path: String, caption: String) -> Unit)?
        get() = screenshotHandlers.defaultHandler
        set(value) {
            screenshotHandlers.defaultHandler = value
        }

    fun all(): List<AgentTool> = listOf(
        DumpScreenTool(),
        TapTool(),
        SwipeTool(),
        InputTextTool(),
        PressKeyTool(),
        OpenAppTool(),
        OpenDeepLinkTool(),
        ListAppsTool(),
        WaitTool(),
        ScreenshotTool(),
    )

    inner class DumpScreenTool : AgentTool {
        override val name = "dump_screen"
        override val description =
            "读取当前屏幕的界面元素结构。"
        override val parameters = schemaObject()

        override suspend fun execute(args: JsonObject): ToolResult {
            // 读屏也属于"需要在目标界面取证"，先提醒用户不要切回 KAI
            AgentNotifications.notifyVerification(context, active = true)
            // 先正常读屏；失败时自动截图兜底（WebView/游戏/受保护页面常见于"树是空的"）
            val result = runCatching { device.dumpScreen() }.getOrNull()
            if (result != null) {
                // SEC-08：记住前台包名，供后续 tap/input_text/swipe 做敏感应用判断
                // （root 通道的元素 payload 只有坐标，拿不到 packageName）。
                setLastDumpPackage(UiSensitivePolicy.packageFromDumpHeader(result.text))
                AgentNotifications.notifyVerification(context, active = false)
                return ToolResult.ok(result.text)
            }
            setLastDumpPackage(null)
            val bitmap = runCatching { device.screenshot() }.getOrNull()
                ?: run {
                    AgentNotifications.notifyVerification(context, active = false)
                    return ToolResult.error(
                        "读屏与截图都失败了：当前界面可能禁止读取（支付/DRM/锁屏），" +
                            "或无障碍与 root 两条通道都不可用。可以请用户手动截图。",
                    )
                }
            val file = Screenshots.nextFile(context)
            val saved = runCatching {
                java.io.FileOutputStream(file).use { out ->
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                }
                true
            }.getOrDefault(false)
            val w = bitmap.width
            val h = bitmap.height
            runCatching { bitmap.recycle() }
            if (!saved) return ToolResult.error("读屏失败，且截图落盘失败：${file.absolutePath}")
            screenshotHandlers.resolve(RunContextHolder.conversationId)
                ?.invoke(file.absolutePath, "自动截图（这个界面读不到结构）")
            AgentNotifications.notifyVerification(context, active = false)
            return ToolResult.ok(
                "这个界面读不到结构（常见于 WebView / 小程序 / 游戏 / 受保护页面）。已自动截图：${file.absolutePath}（${w}x${h}）\n" +
                    "* 截图已作为消息展示给用户；但这张图**不会自动进入你当前轮的上下文**，" +
                    "所以不要凭它猜画面内容。\n" +
                    "* 需要画面证据：让用户看一眼（已展示），或再截一张带 compare_to_previous 看像素差异结论。",
            )
        }
    }

    inner class TapTool : AgentTool {
        override val name = "tap"
        override val description =
            "点击屏幕上的元素或坐标。"
        override val parameters = schemaObject(
            properties = mapOf(
                "element_id" to prop("integer"),
                "x" to prop("integer"),
                "y" to prop("integer"),
                "verify" to prop("boolean"),
            ),
        )
        override val risk = com.mobileagent.tools.ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            val verify = args.bool("verify") ?: true
            val id = args.int("element_id")
            if (id != null) {
                val before = if (verify) actionBaseline() else null
                val result = device.clickElement(id)
                return ToolResult.ok(withPackageNote(result + verifyAction(before), id))
            }
            val x = args.int("x")
            val y = args.int("y")
            if (x == null || y == null) {
                return ToolResult.error("需要 element_id，或同时提供 x 与 y 坐标")
            }
            val before = if (verify) actionBaseline() else null
            return if (device.tap(x, y)) {
                ToolResult.ok(withPackageNote("已在 ($x,$y) 点击" + verifyAction(before), null))
            } else {
                ToolResult.error("坐标点击失败")
            }
        }
    }

    inner class SwipeTool : AgentTool {
        override val name = "swipe"
        override val description =
            "滑动或滚动屏幕。"
        override val parameters = schemaObject(
            properties = mapOf(
                "direction" to prop("string", listOf("up", "down", "left", "right")),
                "element_id" to prop("integer"),
                "duration_ms" to prop("integer"),
                "verify" to prop("boolean"),
            ),
            required = listOf("direction"),
        )
        override val risk = com.mobileagent.tools.ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            val direction = args.str("direction")
                ?: return ToolResult.error("缺少 direction 参数（up/down/left/right）")
            val elementId = args.int("element_id")
            val duration = (args.int("duration_ms") ?: 300).toLong()
            val before = if (args.bool("verify") ?: true) actionBaseline() else null
            return ToolResult.ok(
                withPackageNote(device.swipe(direction, elementId, duration) + verifyAction(before), elementId),
            )
        }
    }

    inner class InputTextTool : AgentTool {
        override val name = "input_text"
        override val description =
            "向输入框输入文字。"
        override val parameters = schemaObject(
            properties = mapOf(
                "text" to prop("string"),
                "element_id" to prop("integer"),
                "submit" to prop("boolean"),
                "verify" to prop("boolean"),
            ),
            required = listOf("text"),
        )
        override val risk = com.mobileagent.tools.ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            val text = args.str("text") ?: return ToolResult.error("缺少 text 参数")
            val elementId = args.int("element_id")
            val submit = args.bool("submit") ?: false
            val before = if (args.bool("verify") ?: true) actionBaseline() else null
            return ToolResult.ok(
                withPackageNote(device.inputText(elementId, text, submit) + verifyAction(before), elementId),
            )
        }
    }

    inner class PressKeyTool : AgentTool {
        override val name = "press_key"
        override val description =
            "按下系统按键。"
        override val parameters = schemaObject(
            properties = mapOf(
                "key" to prop("string", listOf("back", "home", "recents", "notifications", "enter")),
                "verify" to prop("boolean"),
            ),
            required = listOf("key"),
        )
        override val risk = com.mobileagent.tools.ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            val key = args.str("key") ?: return ToolResult.error("缺少 key 参数")
            val before = if (args.bool("verify") ?: true) actionBaseline() else null
            return ToolResult.ok(device.pressKey(key) + verifyAction(before))
        }
    }

    inner class OpenAppTool : AgentTool {
        override val name = "open_app"
        override val description =
            "启动已安装的应用。"
        override val parameters = schemaObject(
            properties = mapOf(
                "query" to prop("string"),
            ),
            required = listOf("query"),
        )

        override suspend fun execute(args: JsonObject): ToolResult {
            val query = args.str("query") ?: return ToolResult.error("缺少 query 参数")
            val before = if (args.bool("verify") ?: true) actionBaseline() else null
            val result = AppLauncher.openApp(context, query)
            // 启动成功后目标 App 就是前台：直接记住包名，让紧随其后的 tap/input_text 也能
            // 做敏感应用判断（用户可能不先 dump_screen 就操作，比如"打开微信发一条消息"）。
            // 启动失败时保留上一次的包名（前台并没有变）。
            UiSensitivePolicy.packageFromAppLaunchResult(result)?.let { setLastDumpPackage(it) }
            delay(600)
            return ToolResult.ok(result + verifyAction(before))
        }
    }

    /**
     * open_deep_link（P0-4）：URI scheme 一步直达目标 App 页面。
     * 比「启动 App → 搜索 → 点击 → 等待」的 GUI 链路快数倍、更省 token、也更不易触发风控。
     */
    inner class OpenDeepLinkTool : AgentTool {
        override val name = "open_deep_link"
        override val description =
            "通过 URI deep link 直达应用页面。"
        override val parameters = schemaObject(
            properties = mapOf(
                "uri" to prop("string"),
            ),
            required = listOf("uri"),
        )
        override val risk = com.mobileagent.tools.ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            val uri = args.str("uri") ?: return ToolResult.error("缺少 uri 参数")
            val before = if (args.bool("verify") ?: true) actionBaseline() else null
            // 目标 App 由系统按 scheme 解析，工具侧无法可靠得知包名 → 清空缓存，
            // 宁可后续操作标注"未校验"，也不要拿上一个 App 的包名做错误判断。
            setLastDumpPackage(null)
            return ToolResult.ok(AppLauncher.openDeepLink(context, uri) + verifyAction(before))
        }
    }

    inner class ListAppsTool : AgentTool {
        override val name = "list_apps"
        override val description =
            "列出已安装的可启动应用。"
        override val parameters = schemaObject(
            properties = mapOf(
                "query" to prop("string"),
            ),
        )

        override suspend fun execute(args: JsonObject): ToolResult =
            ToolResult.ok(AppLauncher.listApps(context, args.str("query")))
    }

    /**
     * screenshot：把当前屏幕存成 PNG 文件。
     *
     * 为什么需要它（用户反馈："做出来的成品它自己不截图看一眼"）：
     * 模型是多模态的文字模型——**它看不见图**。所以这个工具的定位是
     * 「**取证给用户看 + 自己拿到客观信息**」：图片会作为一条消息出现在聊天里，
     * 用户一眼就知道现在屏幕上是什么样；模型自己只能拿到路径/尺寸/文件大小。
     *
     * 提示词里因此写死了一条纪律：看不见像素就不许说「做好了 / 很好看」，
     * 必须截图 + 请用户确认。这比让模型自己瞎猜要诚实，也确实能查出问题。
     */
    inner class ScreenshotTool : AgentTool {
        override val name = "screenshot"
        override val description =
            "截取屏幕并展示给用户。默认截整块手机屏幕；scope=virtual 时只截后台虚拟屏内容" +
                "（只含目标 App，不含手机状态栏/其他界面/弹窗——后台验收 App 时用这个）。"

        override val parameters = schemaObject(
            properties = mapOf(
                "caption" to prop("string"),
                "compare_to_previous" to prop("boolean"),
                "return_to_kai" to prop("boolean"),
                "scope" to prop("string", "screen=整块手机屏幕（默认）；virtual=只截后台虚拟屏内容"),
            ),
        )

        override suspend fun execute(args: JsonObject): ToolResult {
            // 2026-11-01 用户要求：后台虚拟屏里验证 App 时，截图必须是**虚拟屏内容本身**，
            // 不能拿整屏截图（会把 KAI 聊天、状态栏、其他 App 都截进去）。
            if (args.str("scope")?.equals("virtual", ignoreCase = true) == true) {
                val session = com.mobileagent.execution.VirtualDisplaySession.instance
                    ?: return ToolResult.error(
                        "后台虚拟屏还没创建：先用 backdisplay_open 打开目标 App，再 screenshot(scope=virtual)。",
                    )
                if (!session.isOpen()) {
                    return ToolResult.error(
                        "后台虚拟屏没打开：先用 backdisplay_open 打开目标 App，再 screenshot(scope=virtual)。",
                    )
                }
                val shot = session.screenshot()
                    ?: return ToolResult.error(
                        "截不到后台虚拟屏画面（可能还没渲染/进程已退出）。先 backdisplay_screenshot 排查。",
                    )
                val caption = args.str("caption")?.trim().orEmpty()
                screenshotHandlers.resolve(RunContextHolder.conversationId)
                    ?.invoke(shot.first, caption)
                val onDisplay = session.activityOnDisplay()
                return ToolResult.ok(
                    "已截取**后台虚拟屏内容**（只含目标 App，不含手机状态栏/其他界面）：" +
                        "${shot.first}（${shot.second}x${shot.third}）。\n" +
                        "目标窗口在虚拟屏上：$onDisplay\n" +
                        "（需要整块手机屏幕时再用 scope=screen。）",
                )
            }
            // 截图前提醒用户停在目标界面（别切回 KAI），结束后告诉他可以回来
            AgentNotifications.notifyVerification(context, active = true)
            val bitmap = device.screenshot()
                ?: run {
                    AgentNotifications.notifyVerification(context, active = false)
                    return ToolResult.error(
                        "截图失败：无障碍与 root 两条通道都不可用（或屏幕被系统保护，例如支付/DRM 界面）。" +
                            "可以先用 dump_screen 读结构，或请用户手动截图。",
                    )
                }
            val file = Screenshots.nextFile(context)
            val saved = runCatching {
                java.io.FileOutputStream(file).use { out ->
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                }
                true
            }.getOrDefault(false)
            val w = bitmap.width
            val h = bitmap.height
            // 每次截图都更新"这一屏"的基准；只有显式要求 compare_to_previous 时才输出差异。
            val compareResult = compareWithPrevious(RunContextHolder.conversationId, bitmap)
            val compareLine = if (args.bool("compare_to_previous") == true) compareResult else ""
            runCatching { bitmap.recycle() }
            if (!saved) return ToolResult.error("截图失败：写不进 " + file.absolutePath)
            val caption = args.str("caption")?.trim().orEmpty()
            screenshotHandlers.resolve(RunContextHolder.conversationId)
                ?.invoke(file.absolutePath, caption)
            AgentNotifications.notifyVerification(context, active = false)
            val willReturn = args.bool("return_to_kai") == true
            if (willReturn) bringKaiToForeground()
            val visionLine = if (willReturn) {
                "\n已把 KAI 切回前台，方便你继续看结果。"
            } else {
                ""
            }
            return ToolResult.ok(
                "已截图：${file.absolutePath}（${w}x${h}，已作为消息展示给用户）。\n" +
                    // 2026-10-29 修正：旧文案承诺"下一轮上下文会带上这张图"，但实际上
                    // 图片只在历史重建时（任务开始 / 压缩 / 用户插话）才会被挂上去，
                    // 任务中途截的图**不会**进下一次请求。模型以为看到了 → 对画面瞎下结论。
                    // 现在如实说明，并给出能真的拿到画面信息的手段。
                    "* 这张图**不会自动进入你当前轮的上下文**（只有在任务重新构建历史时才可能挂上）。\n" +
                    "* 不要对没看过的画面下结论。需要确认画面时用这几种能拿到证据的方式：\n" +
                    "  ① `dump_screen` 读结构（有没有某个控件/文字/坐标）；" +
                    "② 再截一张并带 `compare_to_previous=true`，看像素差异结论；" +
                    "③ 让用户看一眼（截图已经展示给用户了）。" +
                    compareLine + visionLine,
            )
        }
    }

    inner class WaitTool : AgentTool {
        override val name = "wait"
        override val description =
            "等待指定毫秒数。"
        override val parameters = schemaObject(
            properties = mapOf(
                "ms" to prop("integer"),
            ),
        )

        override suspend fun execute(args: JsonObject): ToolResult {
            val ms = (args.int("ms") ?: 1000).coerceIn(1, 10_000)
            delay(ms.toLong())
            return ToolResult.ok("已等待 ${ms}ms")
        }
    }
}
