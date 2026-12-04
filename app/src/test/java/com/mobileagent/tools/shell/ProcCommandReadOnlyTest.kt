package com.mobileagent.tools.shell

import com.mobileagent.tools.ApprovalMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 只读判定的**分段**语义。
 *
 * 真机误拦（用户截图原样）：`which python3 python node 2>&1; echo "--- PATH:"; echo $PATH`
 * 被弹窗问"可能改动系统或数据"——它其实纯只读。原因有三：
 * ① `echo` 不在白名单；② `2>&1` 被当成重定向；③ 兜底里那句裸的 `contains(">")`。
 *
 * 注：本文件里的美元符号写法是为绕开 Kotlin 模板插值的转义（少写一个都会编译不过，
 * 我在这上面栽过两次）。
 */
class ProcCommandReadOnlyTest {

    private fun level(cmd: String) = CommandRisk.assess(cmd).level

    private fun asks(cmd: String) =
        CommandRisk.needsApproval(CommandRisk.assess(cmd), ApprovalMode.AUTO)

    private val usd = 36.toChar().toString()          // $
    private val tick = 96.toChar().toString()

    @Test
    fun theExactCommandThatWasWronglyBlockedIsNowSafe() {
        val cmd = "which python3 python node 2>&1; echo \"--- PATH:\"; echo " + usd + "PATH"
        assertEquals(CommandRisk.RiskLevel.SAFE, level(cmd))
        assertFalse("这条纯诊断命令不该弹窗", asks(cmd))
    }

    @Test
    fun harmlessFdRedirectionIsNotAFileWrite() {
        assertEquals(CommandRisk.RiskLevel.SAFE, level("which python3 2>&1"))
        assertEquals(CommandRisk.RiskLevel.SAFE, level("ls /sdcard >&2"))
        assertEquals(CommandRisk.RiskLevel.SAFE, level("cat /sdcard/a.txt 2>/dev/null"))
    }

    @Test
    fun realFileRedirectIsStillCaught() {
        // 2026-11-18 AUTO 智能放行：用户空间内的写重定向不再问（可重来）；
        // 系统分区写入仍 SEVERE 仍问。
        assertEquals(CommandRisk.RiskLevel.DANGEROUS, level("echo data > /sdcard/out.txt"))
        assertFalse(asks("echo data > /sdcard/out.txt"))
        assertEquals(CommandRisk.RiskLevel.SEVERE, level("echo data > /system/etc/hosts"))
        assertTrue(asks("echo x >> /system/etc/hosts"))
    }

    @Test
    fun chainedReadonlyCommandsAreStillSafe() {
        assertEquals(CommandRisk.RiskLevel.SAFE, level("find /sdcard -name '*.jpg' | head -20"))
        assertEquals(CommandRisk.RiskLevel.SAFE, level("pm list packages | grep -i magisk"))
        assertEquals(CommandRisk.RiskLevel.SAFE, level("ls -la /sdcard && df -h"))
        assertEquals(CommandRisk.RiskLevel.SAFE, level("echo " + usd + "PATH; echo " + usd + "HOME"))
    }

    @Test
    fun dangerousSegmentInAChainStillAsks() {
        assertTrue("串联里的 rm 要问", asks("ls /sdcard && rm -rf /sdcard/Download"))
        assertTrue("管道里的删除要问", asks("echo hi | rm -rf /sdcard/x"))
        assertTrue("串联里的卸载要问", asks("ls; pm uninstall com.example"))
    }

    @Test
    fun dangerousLookingTextInsideQuotesStillAsks() {
        // 我原来期望"引号里是数据、该放行"，**那是错的**：`sh -c "rm -rf /"` 的载荷也在引号里，
        // 静态分不清"数据"还是"要执行的代码"。安全侧取舍：宁可误报一次，也不能漏掉真删除。
        assertTrue(asks("echo \"警告：不要执行 rm -rf /\""))
    }

    @Test
    fun harmlessSubstitutionIsAllowedButDangerousOneIsNot() {
        // 修正过的期望（我原来写错了）：`ls `pwd`` **无害，不该问** —— 用户反对的正是"什么都问"。
        assertFalse("pwd 无害，不该弹窗", asks("ls " + tick + "pwd" + tick))
        // 但替换体里是会改状态的命令，就必须拦（危险在替换体里，不在外层）
        assertTrue("替换体里的 rm 要问", asks("echo " + tick + "rm -rf /sdcard/x" + tick))
        assertTrue("替换体里的卸载要问", asks("echo " + tick + "pm uninstall com.x" + tick))
    }

    @Test
    fun echoIsAllowedButItsDangerousFormsAreNot() {
        assertEquals(CommandRisk.RiskLevel.SAFE, level("echo hello"))
        assertEquals(CommandRisk.RiskLevel.SAFE, level("echo " + usd + "PATH"))
        // 2026-11-18 AUTO 智能放行：echo 写用户文件不问；写系统路径仍问
        assertFalse(asks("echo x > /sdcard/a.txt"))
        assertTrue(asks("echo x > /data/local/tmp/a.txt"))
    }
}
