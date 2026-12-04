package com.mobileagent.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自适应验证通道的**纯决策逻辑**测试（JVM，不依赖 Android 运行时）。
 *
 * 锁住三条产品规则：
 * 1) 有 root → root 虚拟屏（ROOT_MIRROR 作为预览传输增强）；无 root 有 shell → shell 虚拟屏；
 *    都没有 → 官方嵌入 POC（宿主 API 可用时）/ 前台兜底（不静默切前台）。
 * 2) 失败逐级降级、跳过不能用的档；未实现的档永远不可尝试。
 * 3) force 解析与能力模拟（真机验证降级链），以及横屏判定（ActivityInfo 常量 + dumpsys 文本）。
 */
class VerificationBackendTest {

    private fun caps(
        root: Boolean = false,
        shell: Boolean = false,
        sdk: Int = 35,
        embeddedHostApi: Boolean = false,
    ) = VerificationPlanner.Capabilities(
        root = root,
        shell = shell,
        sdkInt = sdk,
        embeddedHostApi = embeddedHostApi,
    )

    private fun step(c: VerificationPlanner.Capabilities, backend: VerificationBackend) =
        VerificationPlanner.plan(c).first { it.backend == backend }

    private fun backends(c: VerificationPlanner.Capabilities) =
        VerificationPlanner.plan(c).map { it.backend }

    // ── 通道选择（产品规则） ───────────────────────────────────────────────

    @Test
    fun rootSelectsRootVirtualDisplayAndSkipsUnimplementedMirror() {
        val c = caps(root = true)
        assertEquals(
            listOf(
                VerificationBackend.ROOT_MIRROR,
                VerificationBackend.ROOT_VIRTUAL_DISPLAY,
                VerificationBackend.SHELL_VIRTUAL_DISPLAY,
                VerificationBackend.EMBEDDED_ACTIVITY,
                VerificationBackend.FOREGROUND_FALLBACK,
            ),
            backends(c),
        )
        // ROOT_MIRROR 未实现 → 不可尝试（自动降级到 ROOT_VIRTUAL_DISPLAY）
        assertFalse(step(c, VerificationBackend.ROOT_MIRROR).attemptable)
        assertTrue(step(c, VerificationBackend.ROOT_VIRTUAL_DISPLAY).attemptable)
        assertEquals(VerificationBackend.ROOT_VIRTUAL_DISPLAY, VerificationPlanner.select(c))
    }

    @Test
    fun rootCoversShellSoShellTierIsSkipped() {
        val c = caps(root = true)
        val shellStep = step(c, VerificationBackend.SHELL_VIRTUAL_DISPLAY)
        assertFalse(shellStep.attemptable)
        // 降级：root 虚拟屏失败后没有别的可尝试档 → 前台兜底（null）
        assertNull(VerificationPlanner.nextAfter(VerificationBackend.ROOT_VIRTUAL_DISPLAY, c))
    }

    @Test
    fun noRootWithShellUsesShellVirtualDisplay() {
        val c = caps(shell = true)
        assertEquals(VerificationBackend.SHELL_VIRTUAL_DISPLAY, VerificationPlanner.select(c))
        assertFalse(step(c, VerificationBackend.ROOT_VIRTUAL_DISPLAY).attemptable)
        // shell 虚拟屏失败后 → 没有可尝试档 → 前台兜底
        assertNull(VerificationPlanner.nextAfter(VerificationBackend.SHELL_VIRTUAL_DISPLAY, c))
    }

    @Test
    fun noRootNoShellFallsBackToForeground() {
        val c = caps()
        assertEquals(VerificationBackend.FOREGROUND_FALLBACK, VerificationPlanner.select(c))
        assertTrue(VerificationPlanner.plan(c).none { it.attemptable })
        assertEquals(VerificationBackend.FOREGROUND_FALLBACK, step(c, VerificationBackend.FOREGROUND_FALLBACK).backend)
    }

    @Test
    fun tiersWithoutHostApiOrConfirmationAreNeverAutoAttempted() {
        for (root in listOf(false, true)) {
            for (shell in listOf(false, true)) {
                for (sdk in listOf(0, 32, 33, 35)) {
                    // 默认 embeddedHostApi=false：本机没有可用的官方嵌入宿主类
                    val c = caps(root = root, shell = shell, sdk = sdk)
                    assertFalse(step(c, VerificationBackend.ROOT_MIRROR).attemptable)
                    assertFalse(step(c, VerificationBackend.EMBEDDED_ACTIVITY).attemptable)
                    // 前台兜底永远不是"自动尝试"的档（必须用户确认）
                    assertFalse(step(c, VerificationBackend.FOREGROUND_FALLBACK).attemptable)
                }
            }
        }
    }

    @Test
    fun embeddedRequiresAndroid13AndHostApi() {
        val old = caps(sdk = 32, embeddedHostApi = true)
        val oldReason = step(old, VerificationBackend.EMBEDDED_ACTIVITY).reason
        assertTrue(oldReason.contains("13+"))
        assertFalse(step(old, VerificationBackend.EMBEDDED_ACTIVITY).attemptable)

        // SDK 35 但宿主类不可用（本机 API 35：ActivityView 已移除）→ 跳过 → FOREGROUND
        val modern = caps(sdk = 35)
        val modernReason = step(modern, VerificationBackend.EMBEDDED_ACTIVITY).reason
        assertTrue(modernReason.contains("宿主类不可用"))
        assertEquals(VerificationBackend.FOREGROUND_FALLBACK, VerificationPlanner.select(modern))

        // 宿主 API 可用（反射探测通过）：EMBEDDED 成为可尝试档，无 root 无 shell 时选中它
        val withHost = caps(sdk = 35, embeddedHostApi = true)
        assertTrue(step(withHost, VerificationBackend.EMBEDDED_ACTIVITY).attemptable)
        assertEquals(VerificationBackend.EMBEDDED_ACTIVITY, VerificationPlanner.select(withHost))
    }

    @Test
    fun embeddedPocDoesNotOutrankRootOrShell() {
        // 有 root：root 虚拟屏仍优先（POC 只在无 root 路线兜底）
        assertEquals(
            VerificationBackend.ROOT_VIRTUAL_DISPLAY,
            VerificationPlanner.select(caps(root = true, sdk = 35, embeddedHostApi = true)),
        )
        // 无 root 有 shell：shell 虚拟屏优先
        assertEquals(
            VerificationBackend.SHELL_VIRTUAL_DISPLAY,
            VerificationPlanner.select(caps(shell = true, sdk = 35, embeddedHostApi = true)),
        )
    }

    @Test
    fun rootImpliesShellCapability() {
        assertEquals(caps(root = true, shell = true), caps(root = true).normalized())
        // 有 root 时即使探测不到 Shizuku，也按"shell 能力可用"归一（同一个 ShellExecutor 入口）
        assertTrue(caps(root = true).normalized().shell)
    }

    @Test
    fun nextAfterSkipsPlaceholderTiers() {
        // 从 ROOT_MIRROR（不单独占档：作为虚拟屏预览传输增强）往后找：第一个可尝试的是 ROOT_VIRTUAL_DISPLAY
        assertEquals(
            VerificationBackend.ROOT_VIRTUAL_DISPLAY,
            VerificationPlanner.nextAfter(VerificationBackend.ROOT_MIRROR, caps(root = true)),
        )
        // 无 shell / 无嵌入宿主时从 EMBEDDED 往后没有可尝试档
        assertNull(VerificationPlanner.nextAfter(VerificationBackend.EMBEDDED_ACTIVITY, caps()))
    }

    // ── force 解析 / 能力模拟 ─────────────────────────────────────────────

    @Test
    fun parseForceAcceptsDocumentedValuesAndRejectsUnknown() {
        assertEquals(VerificationBackend.ROOT_VIRTUAL_DISPLAY, VerificationPlanner.parseForce("root"))
        assertEquals(VerificationBackend.ROOT_VIRTUAL_DISPLAY, VerificationPlanner.parseForce(" ROOT "))
        assertEquals(VerificationBackend.ROOT_VIRTUAL_DISPLAY, VerificationPlanner.parseForce("root_virtual_display"))
        assertEquals(VerificationBackend.SHELL_VIRTUAL_DISPLAY, VerificationPlanner.parseForce("shell"))
        assertEquals(VerificationBackend.SHELL_VIRTUAL_DISPLAY, VerificationPlanner.parseForce("shizuku"))
        assertEquals(VerificationBackend.EMBEDDED_ACTIVITY, VerificationPlanner.parseForce("embedded"))
        assertEquals(VerificationBackend.FOREGROUND_FALLBACK, VerificationPlanner.parseForce("foreground"))
        assertEquals(VerificationBackend.FOREGROUND_FALLBACK, VerificationPlanner.parseForce("foreground-fallback"))
        assertNull(VerificationPlanner.parseForce(null))
        assertNull(VerificationPlanner.parseForce(""))
        assertNull(VerificationPlanner.parseForce("bogus"))
    }

    @Test
    fun forceShellSimulatesRootlessDevice() {
        val actual = caps(root = true, shell = true, sdk = 35)
        val forced = VerificationPlanner.forcedCapabilities(VerificationBackend.SHELL_VIRTUAL_DISPLAY, actual)
        assertFalse(forced.root)
        assertTrue(forced.shell)
        assertEquals(VerificationBackend.SHELL_VIRTUAL_DISPLAY, VerificationPlanner.select(forced))
    }

    @Test
    fun forceRootSimulatesRootDeviceEvenWithoutRealRoot() {
        val actual = caps(root = false, shell = false, sdk = 35)
        val forced = VerificationPlanner.forcedCapabilities(VerificationBackend.ROOT_VIRTUAL_DISPLAY, actual)
        assertTrue(forced.root)
        assertEquals(VerificationBackend.ROOT_VIRTUAL_DISPLAY, VerificationPlanner.select(forced))
    }

    @Test
    fun forceEmbeddedStartsPocThenFallsBackToForeground() {
        val actual = caps(root = true, sdk = 35)
        val embedded = VerificationPlanner.forcedCapabilities(VerificationBackend.EMBEDDED_ACTIVITY, actual)
        // force=embedded：假装宿主 API 可用 → 选中 EMBEDDED POC；真实权限不伪造（真机仍会失败）
        assertTrue(embedded.embeddedHostApi)
        assertTrue(embedded.sdkInt >= VerificationPlanner.EMBEDDED_MIN_SDK)
        assertEquals(VerificationBackend.EMBEDDED_ACTIVITY, VerificationPlanner.select(embedded))
        // POC 失败后没有任何可尝试档 → 前台兜底
        assertNull(VerificationPlanner.nextAfter(VerificationBackend.EMBEDDED_ACTIVITY, embedded))

        val foreground = VerificationPlanner.forcedCapabilities(VerificationBackend.FOREGROUND_FALLBACK, actual)
        assertFalse(foreground.root)
        assertFalse(foreground.shell)
        assertEquals(VerificationBackend.FOREGROUND_FALLBACK, VerificationPlanner.select(foreground))
    }

    @Test
    fun applyForceWithoutForceKeepsActualCapabilitiesNormalized() {
        val actual = caps(root = true, shell = false)
        assertEquals(caps(root = true, shell = true), VerificationPlanner.applyForce(actual, null))
    }

    // ── 横屏判定：ActivityInfo.screenOrientation 常量 ─────────────────────

    @Test
    fun declaredLandscapeOrientations() {
        // LANDSCAPE / SENSOR_LANDSCAPE / REVERSE_LANDSCAPE / USER_LANDSCAPE
        assertTrue(VerificationPlanner.isLandscapeScreenOrientation(0) == true)
        assertTrue(VerificationPlanner.isLandscapeScreenOrientation(6) == true)
        assertTrue(VerificationPlanner.isLandscapeScreenOrientation(8) == true)
        assertTrue(VerificationPlanner.isLandscapeScreenOrientation(11) == true)
        // PORTRAIT / SENSOR_PORTRAIT / REVERSE_PORTRAIT / USER_PORTRAIT
        assertTrue(VerificationPlanner.isLandscapeScreenOrientation(1) == false)
        assertTrue(VerificationPlanner.isLandscapeScreenOrientation(7) == false)
        assertTrue(VerificationPlanner.isLandscapeScreenOrientation(9) == false)
        assertTrue(VerificationPlanner.isLandscapeScreenOrientation(12) == false)
        // UNSPECIFIED / SENSOR / USER / FULL_SENSOR：运行期才能确定，不猜
        assertNull(VerificationPlanner.isLandscapeScreenOrientation(-1))
        assertNull(VerificationPlanner.isLandscapeScreenOrientation(2))
        assertNull(VerificationPlanner.isLandscapeScreenOrientation(4))
        assertNull(VerificationPlanner.isLandscapeScreenOrientation(10))
    }

    // ── 横屏判定：dumpsys activity activities 文本解析 ─────────────────────

    private val packageName = "com.example.game"

    private fun activityBlock(
        pkg: String,
        activity: String,
        configOrientation: String,
        displayId: Int,
        requested: String? = null,
    ): String = buildString {
        appendLine("  * ActivityRecord{abc123 u0 $pkg/$activity t18}")
        appendLine("    mLastReportedConfiguration={1.0 [zh_CN] ldltr sw891dp w891dp h411dp 420dpi nrml long $configOrientation finger}")
        requested?.let { appendLine("    requestedOrientation=$it") }
        appendLine("    mDisplayId=$displayId")
    }

    @Test
    fun dumpsysLandscapeConfigurationIsDetected() {
        val dump = activityBlock(packageName, ".MainActivity", "land", displayId = 1)
        assertEquals(true, VerificationPlanner.parseLandscapeFromDumpsys(dump, packageName, 1))
    }

    @Test
    fun dumpsysPortraitConfigurationIsDetected() {
        val dump = activityBlock(packageName, ".MainActivity", "port", displayId = 1)
        assertEquals(false, VerificationPlanner.parseLandscapeFromDumpsys(dump, packageName, 1))
    }

    @Test
    fun dumpsysRequestedOrientationIsDetected() {
        // 部分版本不打印 mLastReportedConfiguration 的 land/port token，但会打印 requestedOrientation
        val dump = buildString {
            appendLine("  * ActivityRecord{def456 u0 com.example.video/.Player t3}")
            appendLine("    requestedOrientation=SCREEN_ORIENTATION_SENSOR_LANDSCAPE")
            appendLine("    mDisplayId=1")
        }
        assertEquals(
            true,
            VerificationPlanner.parseLandscapeFromDumpsys(dump, "com.example.video", 1),
        )
    }

    @Test
    fun dumpsysPrefersActivityRecordOnTargetVirtualDisplay() {
        val dump = activityBlock(packageName, ".PortraitActivity", "port", displayId = 0) +
            activityBlock(packageName, ".LandscapeActivity", "land", displayId = 1)
        // 主屏上的同名包是竖屏，虚拟屏（display=1）上才是横屏 → 按 displayId 取正确记录
        assertEquals(true, VerificationPlanner.parseLandscapeFromDumpsys(dump, packageName, 1))
        assertEquals(false, VerificationPlanner.parseLandscapeFromDumpsys(dump, packageName, 0))
    }

    @Test
    fun dumpsysWithoutReliableSignalReturnsNull() {
        val dump = buildString {
            appendLine("  * ActivityRecord{abc u0 $packageName/.MainActivity t2}")
            appendLine("    intent={act=android.intent.action.MAIN}")
            appendLine("    mDisplayId=1")
        }
        assertNull(VerificationPlanner.parseLandscapeFromDumpsys(dump, packageName, 1))
        // 空文本 / 包里没有目标 App / 不是 activity dump
        assertNull(VerificationPlanner.parseLandscapeFromDumpsys("", packageName, 1))
        assertNull(VerificationPlanner.parseLandscapeFromDumpsys(dump, "com.other.app", 1))
        assertNull(VerificationPlanner.parseLandscapeFromDumpsys("some unrelated dump text", packageName, 1))
    }
}
