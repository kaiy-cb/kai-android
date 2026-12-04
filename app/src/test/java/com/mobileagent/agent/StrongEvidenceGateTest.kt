package com.mobileagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 强验收判定（2026-11-10 完成判定加固）。
 *
 * 规则：read_file / list_dir / screenshot 等弱证据不再算验收；只有
 * accept_check 通过、构建/测试命令 exit 0、browser_assert 通过、ui_diff 明确一致才算。
 */
class StrongEvidenceGateTest {

    @Test
    fun `weak evidence never clears a write`() {
        val afterWrite = EvidenceGate.onTool(EvidenceGate.State(), "write_file", "{}", true, 1)
        assertTrue(EvidenceGate.needsStrongEvidence(afterWrite))

        val afterRead = EvidenceGate.onTool(afterWrite, "read_file", "{}", true, 2)
        assertTrue("读文件只是看过，不是验收", EvidenceGate.needsStrongEvidence(afterRead))

        val afterList = EvidenceGate.onTool(afterRead, "list_dir", "{}", true, 3)
        assertTrue("列目录也不是验收", EvidenceGate.needsStrongEvidence(afterList))

        val afterShot = EvidenceGate.onTool(afterList, "screenshot", "{}", true, 4)
        assertTrue("截图预览也不是强验收", EvidenceGate.needsStrongEvidence(afterShot))
    }

    @Test
    fun `accept check and browser assert are strong`() {
        val write = EvidenceGate.onTool(EvidenceGate.State(), "write_file", "{}", true, 1)
        val accept = EvidenceGate.onTool(write, "accept_check", "{}", true, 2)
        assertFalse(EvidenceGate.needsStrongEvidence(accept))

        val browser = EvidenceGate.onTool(write, "browser_assert", "{}", true, 2)
        assertFalse(EvidenceGate.needsStrongEvidence(browser))
    }

    @Test
    fun `build or test command exit zero is strong`() {
        val write = EvidenceGate.onTool(EvidenceGate.State(), "write_file", "{}", true, 1)
        val gradle = EvidenceGate.onTool(
            write, "run_shell", "{\"command\":\"gradle :app:testDebugUnitTest\"}", true, 2,
        )
        assertFalse(EvidenceGate.needsStrongEvidence(gradle))

        val pytest = EvidenceGate.onTool(
            write, "run_shell", "{\"command\":\"pytest -q\"}", true, 2,
        )
        assertFalse(EvidenceGate.needsStrongEvidence(pytest))
    }

    @Test
    fun `plain shell reads do not count as strong even when exit zero`() {
        val write = EvidenceGate.onTool(EvidenceGate.State(), "write_file", "{}", true, 1)
        val ls = EvidenceGate.onTool(write, "run_shell", "{\"command\":\"ls -la\"}", true, 2)
        assertTrue(EvidenceGate.needsStrongEvidence(ls))
        val version = EvidenceGate.onTool(write, "run_shell", "{\"command\":\"gradle --version\"}", true, 2)
        // --version 只证明工具装了，不证明这次改动可用；但命令含 gradle 会被当成构建信号，
        // 这里明确锁定"只有真的跑构建/测试才算"——见 EvidenceGate.STRONG_COMMAND 不含 --version。
        assertTrue(EvidenceGate.needsStrongEvidence(version))
    }

    @Test
    fun `ui diff only counts when it explicitly matches`() {
        val write = EvidenceGate.onTool(EvidenceGate.State(), "write_file", "{}", true, 1)
        val same = EvidenceGate.onTool(
            write, "ui_diff", "{}", true, 2,
            output = "结论：两张图基本一致（可能是尺寸/缩放不同，或改动不可见）。",
        )
        assertFalse(EvidenceGate.needsStrongEvidence(same))

        val changed = EvidenceGate.onTool(
            write, "ui_diff", "{}", true, 2,
            output = "结论：有可见变化，重点看热区图里标红的区域是否就是你要改的地方。",
        )
        assertTrue("有可见变化只说明改了，不说明改对了", EvidenceGate.needsStrongEvidence(changed))
    }

    @Test
    fun `failed strong-looking tools do not count`() {
        val write = EvidenceGate.onTool(EvidenceGate.State(), "write_file", "{}", true, 1)
        val failedBuild = EvidenceGate.onTool(
            write, "run_shell", "{\"command\":\"gradle assembleDebug\"}", false, 2,
        )
        assertTrue(EvidenceGate.needsStrongEvidence(failedBuild))

        val failedAssert = EvidenceGate.onTool(write, "browser_assert", "{}", false, 2)
        assertTrue(EvidenceGate.needsStrongEvidence(failedAssert))
    }

    @Test
    fun `a later write reopens the strong evidence gap`() {
        val write = EvidenceGate.onTool(EvidenceGate.State(), "write_file", "{}", true, 1)
        val verified = EvidenceGate.onTool(write, "accept_check", "{}", true, 2)
        assertFalse(EvidenceGate.needsStrongEvidence(verified))
        val rewrite = EvidenceGate.onTool(verified, "edit_file", "{}", true, 3)
        assertTrue("验证之后又改了东西，必须重新验收", EvidenceGate.needsStrongEvidence(rewrite))
    }

    @Test
    fun `strong instruction lists verifiable acceptance forms`() {
        val text = EvidenceGate.strongInstruction()
        assertTrue(text.contains("accept_check"))
        assertTrue(text.contains("exit 0"))
        assertTrue(text.contains("browser_assert"))
        assertTrue(text.contains("ui_diff"))
    }
}
