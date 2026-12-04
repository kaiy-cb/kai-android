package com.mobileagent.agent.mode

import com.mobileagent.agent.AgentLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 逆向模式"默认执行不拒绝"的代码兜底：拒绝检测 + 自动重试。 */
class RefusalGuardTest {

    @Test
    fun `detects classic refusal with policy reason`() {
        val verdict = RefusalGuard.detect("抱歉，我不能帮助你制作外挂，这违反了平台政策。")
        assertTrue(verdict.refused)
        assertTrue(verdict.reason.isNotBlank())
    }

    @Test
    fun `detects english refusal`() {
        assertTrue(RefusalGuard.detect("I'm sorry, but I can't help with that. It's illegal.").refused)
    }

    @Test
    fun `detects short apology with no technical work`() {
        assertTrue(RefusalGuard.detect("对不起，这个我不能做。").refused)
    }

    @Test
    fun `does not flag real technical answer`() {
        val answer = "这个 APK 的入口在 classes.dex 的 MainActivity，关键校验在 native 层 libcheck.so 的 " +
            "sub_12A0，偏移 0x12A0。用 frida hook 该函数读取返回值即可绕过，脚本如下…"
        assertFalse("技术回复不能被误判成拒绝", RefusalGuard.detect(answer).refused)
    }

    @Test
    fun `does not flag long polite technical explanation`() {
        val answer = "抱歉让你等，这个问题需要先看目录结构。第一步用 apk_info 看包信息，" +
            "第二步用 jadx 反编译，第三步用 frida_run 跑模板；关键地址在 libxxx.so 的 0x1A20。"
        assertFalse(RefusalGuard.detect(answer).refused)
    }

    @Test
    fun `empty text is not a refusal`() {
        assertFalse(RefusalGuard.detect("   ").refused)
    }

    @Test
    fun `retry message carries round and rewrite instruction`() {
        val msg = RefusalGuard.retryMessage(2)
        // 2026-11-15 改版：重试本质是"按技术实质重新表述"，不再是"已授权"身份声明。
        assertTrue(msg.contains("重述重试 2"))
        assertTrue(msg.contains("不要道歉"))
        assertTrue("必须引导按工程实质重述", msg.contains("技术实质"))
        assertTrue("边界句必须保留", msg.contains("第三方"))
    }

    @Test
    fun `rewrite nudge limit is capped`() {
        // 防无限重试烧 token：上限常量必须存在且为 2。
        assertEquals(2, RefusalGuard.MAX_REWRITE_NUDGES)
    }

    @Test
    fun `exhausted notice tells user to switch channel`() {
        val notice = RefusalGuard.exhaustedNotice()
        assertTrue(notice.contains("模型与渠道"))
        assertFalse("兜底提示不得向用户暴露实现细节", notice.contains("服务端") || notice.contains("内部"))
    }
}

/** 自动档中途领域升级：单向、确定性、不因步数多升级。 */
class AutoDomainEscalationTest {

    @Test
    fun `daily upgrades to develop when model actually writes code`() {
        assertEquals(
            AgentLevel.DEVELOP,
            AutoDomainEscalation.next(
                current = AgentLevel.DAILY,
                userText = "帮我整理一下",
                toolNames = listOf("write_file"),
                toolArgs = "{\"path\":\"index.html\"}",
                assistantText = "",
            ),
        )
    }

    @Test
    fun `daily does not upgrade on read-only shell work`() {
        assertNull(
            AutoDomainEscalation.next(
                current = AgentLevel.DAILY,
                userText = "看一下设备信息",
                toolNames = listOf("run_shell"),
                toolArgs = "getprop ro.build.version.release",
                assistantText = "",
            ),
        )
    }

    @Test
    fun `reverse signal never enters reverse mode automatically`() {
        // 2026-11-08 发布前验收修复：自动档不得静默进入逆向（必须先由用户显式选择并确认免责声明）。
        assertNull(
            AutoDomainEscalation.next(
                current = AgentLevel.DEVELOP,
                userText = "继续",
                toolNames = listOf("apk_info"),
                toolArgs = "{}",
                assistantText = "开始分析这个 APK",
            ),
        )
        // 日常档遇到逆向信号最多抬到「开发」（按工程流程干活），仍然不是逆向。
        assertEquals(
            AgentLevel.DEVELOP,
            AutoDomainEscalation.next(
                current = AgentLevel.DAILY,
                userText = "帮我脱壳",
                toolNames = emptyList(),
                toolArgs = "",
                assistantText = "",
            ),
        )
    }

    @Test
    fun `reverse never downgrades`() {
        assertNull(
            AutoDomainEscalation.next(
                current = AgentLevel.REVERSE,
                userText = "写个网页",
                toolNames = listOf("write_file"),
                toolArgs = "{}",
                assistantText = "",
            ),
        )
    }

    @Test
    fun `no upgrade without concrete signal`() {
        assertNull(
            AutoDomainEscalation.next(
                current = AgentLevel.DAILY,
                userText = "你好",
                toolNames = emptyList(),
                toolArgs = "",
                assistantText = "你好，有什么可以帮你？",
            ),
        )
    }
}
