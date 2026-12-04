package com.mobileagent.security

import android.text.InputType
import com.mobileagent.tools.ApprovalMode
import com.mobileagent.tools.ui.UiSensitivePolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SEC-08（审计 P1）：界面操作对敏感 App / 密码框必须"默认 ASK"，
 * 不能在同一套 tap/input_text 里对所有 App 无差别免审。
 *
 * 纯逻辑：包名分级、密码 inputType 判定、审批触发条件、包名解析、结果标注。
 * （真正的审批在 ToolRegistry.riskGate；这里锁的是它依赖的判定口径。）
 */
class UiSensitivePolicyTest {

    @After
    fun tearDown() {
        UiSensitivePolicy.clearSessionAllowsForTest()
    }

    @Test
    fun sensitivePackagesAreRecognized() {
        assertTrue("微信 = 社交 + 支付", UiSensitivePolicy.isSensitivePackage("com.tencent.mm"))
        assertTrue("微信/支付类：一级敏感", UiSensitivePolicy.isCriticalPackage("com.tenpay"))
        assertTrue("支付宝 = 支付", UiSensitivePolicy.isSensitivePackage("com.eg.android.AlipayGphone"))
        assertTrue("系统设置", UiSensitivePolicy.isSensitivePackage("com.android.settings"))
        assertTrue("大小写不敏感", UiSensitivePolicy.isSensitivePackage("COM.TENCENT.MM"))
        assertTrue("前后空白不算包名内容", UiSensitivePolicy.isSensitivePackage("  com.tencent.mm  "))
        assertFalse("普通 App 不该被误伤", UiSensitivePolicy.isSensitivePackage("com.example.notes"))
        assertFalse(UiSensitivePolicy.isSensitivePackage(null))
        assertFalse(UiSensitivePolicy.isSensitivePackage(""))
    }

    @Test
    fun sensitiveTiersAreSplitForFewerInterruptions() {
        // 一级：银行/支付/密码管理器/系统设置 → 任何动作都要确认
        assertTrue(UiSensitivePolicy.isCriticalPackage("com.android.settings"))
        assertTrue(UiSensitivePolicy.isCriticalPackage("com.eg.android.AlipayGphone"))
        assertTrue(UiSensitivePolicy.isCriticalPackage("com.x8bit.bitwarden"))
        // 二级：社交 → 只有输入/提交类动作才确认，滚动/导航不打扰
        assertTrue(UiSensitivePolicy.isSocialPackage("com.tencent.mm"))
        assertFalse("社交不是一级（tap 导航不该弹）", UiSensitivePolicy.isCriticalPackage("com.tencent.mm"))
        assertTrue("发送按钮 = 提交类动作", UiSensitivePolicy.isCommitLabel("发送"))
        assertTrue("确认支付", UiSensitivePolicy.isCommitLabel("确认支付"))
        assertFalse("普通控件标签不算", UiSensitivePolicy.isCommitLabel("返回"))
        assertFalse(UiSensitivePolicy.isCommitLabel(null))
    }

    @Test
    fun sessionAllowIsConversationScoped() {
        // R2-P1：点"记住"不再写永久 `allow *`，而是会话内允许（30 分钟）
        assertFalse(UiSensitivePolicy.isSessionApproved(7L, "com.tencent.mm", "input_text"))
        UiSensitivePolicy.rememberForSession(7L, "com.tencent.mm", "input_text")
        assertTrue(UiSensitivePolicy.isSessionApproved(7L, "com.tencent.mm", "input_text"))
        assertFalse("别的会话不继承", UiSensitivePolicy.isSessionApproved(8L, "com.tencent.mm", "input_text"))
        assertFalse("别的动作不继承", UiSensitivePolicy.isSessionApproved(7L, "com.tencent.mm", "tap"))
        assertFalse("别的 App 不继承", UiSensitivePolicy.isSessionApproved(7L, "com.tencent.mobileqq", "input_text"))
        assertFalse("空包名不记录", UiSensitivePolicy.isSessionApproved(7L, null, "tap"))
    }

    @Test
    fun passwordInputTypesAreDetected() {
        assertTrue(
            UiSensitivePolicy.passwordInputType(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            ),
        )
        assertTrue(
            "可见密码（显示明文）同样是密码框",
            UiSensitivePolicy.passwordInputType(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            ),
        )
        assertTrue(
            "WebView 里的密码框",
            UiSensitivePolicy.passwordInputType(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            ),
        )
        assertTrue(
            "纯数字密码（PIN）",
            UiSensitivePolicy.passwordInputType(
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
            ),
        )
        assertFalse(
            "普通文本输入不是密码框",
            UiSensitivePolicy.passwordInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL),
        )
        assertFalse(UiSensitivePolicy.passwordInputType(0))
    }

    @Test
    fun nodeLevelPasswordFlagWins() {
        assertTrue(UiSensitivePolicy.isPasswordField(isPassword = true, inputType = 0))
        assertFalse(UiSensitivePolicy.isPasswordField(isPassword = false, inputType = 0))
    }

    @Test
    fun autoModeForcesConfirmationForSensitiveTargets() {
        assertTrue(
            "自动审核档 + 一级敏感包（银行/支付/设置）→ 必须问",
            UiSensitivePolicy.requiresAutoConfirmation(
                ApprovalMode.AUTO, passwordField = false, sensitivePackage = true, criticalPackage = true,
            ),
        )
        assertTrue(
            "自动审核档 + 密码框 → 必须问",
            UiSensitivePolicy.requiresAutoConfirmation(ApprovalMode.AUTO, passwordField = true, sensitivePackage = false),
        )
        assertTrue(
            "自动审核档 + 无法确认前台包名 → 保守问一次",
            UiSensitivePolicy.requiresAutoConfirmation(
                ApprovalMode.AUTO, passwordField = false, sensitivePackage = false, unknownPackage = true,
            ),
        )
        assertTrue(
            "二级敏感包 + input_text（替用户说话）→ 问",
            UiSensitivePolicy.requiresAutoConfirmation(
                ApprovalMode.AUTO, passwordField = false, sensitivePackage = true, toolName = "input_text",
            ),
        )
        assertTrue(
            "二级敏感包 + 提交类 tap（发送/支付）→ 问",
            UiSensitivePolicy.requiresAutoConfirmation(
                ApprovalMode.AUTO, passwordField = false, sensitivePackage = true, toolName = "tap", commitLabel = true,
            ),
        )
        assertFalse(
            "二级敏感包 + 纯导航 tap → 不打扰（R2-P1 误伤收敛）",
            UiSensitivePolicy.requiresAutoConfirmation(
                ApprovalMode.AUTO, passwordField = false, sensitivePackage = true, toolName = "tap",
            ),
        )
        assertFalse(
            "逐次询问档本来就会弹卡，不重复问",
            UiSensitivePolicy.requiresAutoConfirmation(ApprovalMode.ASK, passwordField = true, sensitivePackage = true),
        )
        assertFalse(
            "完全同意档保持『全部直接执行』的档位语义",
            UiSensitivePolicy.requiresAutoConfirmation(ApprovalMode.YOLO, passwordField = true, sensitivePackage = true),
        )
        assertFalse(
            "自动审核档的普通 App 普通控件保持免审（不破坏日常可用性）",
            UiSensitivePolicy.requiresAutoConfirmation(ApprovalMode.AUTO, passwordField = false, sensitivePackage = false),
        )
    }

    @Test
    fun packageIsParsedFromDumpHeader() {
        assertEquals(
            "com.tencent.mm",
            UiSensitivePolicy.packageFromDumpHeader("App: 微信 (com.tencent.mm) | 屏幕: 1080x2400px"),
        )
        assertEquals(
            "com.tencent.mm",
            UiSensitivePolicy.packageFromDumpHeader("App: 微信 (com.tencent.mm) | 屏幕: 1x1 | 通道: root"),
        )
        assertEquals(
            "标签里带括号时取最后一个包名形态",
            "com.android.settings",
            UiSensitivePolicy.packageFromDumpHeader("App: 设置 (Beta) (com.android.settings) | 屏幕: 1080x2400px"),
        )
        assertNull("没有 App 头部就不是 dump 结果", UiSensitivePolicy.packageFromDumpHeader("目录 /sdcard："))
        assertNull(UiSensitivePolicy.packageFromDumpHeader(""))
    }

    @Test
    fun packageIsParsedFromLaunchResult() {
        assertEquals(
            "com.tencent.mm",
            UiSensitivePolicy.packageFromAppLaunchResult("已启动「微信」（com.tencent.mm）"),
        )
        assertNull(
            "启动失败时不能猜包名",
            UiSensitivePolicy.packageFromAppLaunchResult("未找到名为「不存在」的应用。"),
        )
        assertNull(
            "候选列表不是启动成功",
            UiSensitivePolicy.packageFromAppLaunchResult("「微信」匹配到多个应用，请改用其中一个准确名称：\n- 微信（com.tencent.mm）"),
        )
    }

    @Test
    fun unknownPackageIsHonestlyAnnotated() {
        val note = UiSensitivePolicy.unknownPackageNote(null)
        assertTrue(note.contains("没有做敏感应用校验"))
        assertEquals("", UiSensitivePolicy.unknownPackageNote("com.tencent.mm"))
    }

    @Test
    fun confirmationReasonExplainsAppAndControl() {
        val reason = UiSensitivePolicy.autoConfirmReason("com.tencent.mm", passwordField = true, label = "密码")
        assertTrue(reason.contains("com.tencent.mm"))
        assertTrue(reason.contains("密码输入框"))
        assertNotNull(UiSensitivePolicy.DESCRIPTION_NOTE)
        assertTrue(UiSensitivePolicy.DESCRIPTION_NOTE.contains("密码框"))
    }
}
