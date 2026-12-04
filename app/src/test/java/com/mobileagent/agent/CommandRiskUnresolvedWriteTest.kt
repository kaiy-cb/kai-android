package com.mobileagent.agent

import com.mobileagent.tools.shell.CommandRisk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 复审 P1-6：写动词的目标带 shell 展开（`$VAR` / `$(...)` / 反引号）时，
 * 静态目标解析看不到真实落点（`F=/data/.../files; cp payload $F/bin/x` 可以绕过 marker 判定），
 * 必须至少 DANGEROUS（ASK/AUTO 都会问）。纯字面量命令不能被误伤。
 */
class CommandRiskUnresolvedWriteTest {

    @Test
    fun `variable write target is unresolved and becomes dangerous`() {
        val cmd = "F=/data/user/0/com.KAI.ai/files; cp payload \$F/bin/kai"
        assertTrue(CommandRisk.hasUnresolvedWriteTarget(cmd))
        assertTrue(
            "变量目标不能判 SAFE",
            CommandRisk.assess(cmd, null).level != CommandRisk.RiskLevel.SAFE,
        )
    }

    @Test
    fun `command substitution and backticks are unresolved write targets`() {
        assertTrue(CommandRisk.hasUnresolvedWriteTarget("cp payload \$(echo /tmp)/x"))
        assertTrue(CommandRisk.hasUnresolvedWriteTarget("cp payload `echo /tmp`/y"))
        assertTrue(CommandRisk.hasUnresolvedWriteTarget("echo hi > \"\$F\" >> \${LOG}"))
        assertTrue(CommandRisk.hasUnresolvedWriteTarget("dd if=/sdcard/payload of=\$D/bin/k"))
        assertTrue(CommandRisk.hasUnresolvedWriteTarget("sed -i 's/a/b/' \$CONF"))
    }

    @Test
    fun `literal writes are not treated as unresolved`() {
        assertFalse(CommandRisk.hasUnresolvedWriteTarget("cp payload /sdcard/out.txt"))
        assertFalse(CommandRisk.hasUnresolvedWriteTarget("echo hi > /sdcard/log.txt"))
        // sed 不原地写就不算写操作
        assertFalse(CommandRisk.hasUnresolvedWriteTarget("sed -n '1p' /sdcard/x"))
        assertFalse(CommandRisk.hasUnresolvedWriteTarget("ls -la /sdcard"))
        // 变量只是 URL/输入而不是写入目标时不该误判（避免把所有带 $ 的 curl 都升级）
        assertFalse(CommandRisk.hasUnresolvedWriteTarget("curl -o /sdcard/x.zip \"\$URL\""))
        assertFalse(CommandRisk.hasUnresolvedWriteTarget("git clone \"\$REPO\" /sdcard/repo"))
    }

    @Test
    fun `variable redirect target is at least dangerous`() {
        val a = CommandRisk.assess("echo x > \"\$OUT\"", null)
        assertTrue(a.level != CommandRisk.RiskLevel.SAFE)
        assertEquals(CommandRisk.RiskLevel.DANGEROUS, a.level)
    }
}
