package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskComplexityTest {

    @Test
    fun `simple one-liners never require plan`() {
        assertFalse(TaskComplexity.requiresPlan("打开微信"))
        assertFalse(TaskComplexity.requiresPlan("看一下现在几点了"))
        assertFalse(TaskComplexity.requiresPlan("发消息给妈妈说我晚点回家"))
        assertFalse(TaskComplexity.requiresPlan("把这句话翻译成英文"))
        assertFalse(TaskComplexity.requiresPlan("查一下电量"))
    }

    @Test
    fun `complex multi-step work requires plan`() {
        assertTrue(
            TaskComplexity.requiresPlan(
                "帮我把这个项目的登录流程重构成新的架构，然后补测试并跑一遍构建",
            ),
        )
        assertTrue(
            TaskComplexity.requiresPlan(
                "把手机里所有截图批量导出到电脑，再按日期分目录整理",
            ),
        )
    }

    @Test
    fun `skill calls and short helpers skip plan`() {
        assertFalse(TaskComplexity.requiresPlan("/android-reverse 帮我看看这个 apk"))
        assertFalse(TaskComplexity.requiresPlan("帮我截图"))
    }

    @Test
    fun `attachment tasks may require plan`() {
        assertTrue(
            TaskComplexity.requiresPlan(
                "根据这个附件里的需求文档，先把页面改好，然后补测试并验证一遍",
                attachmentCount = 1,
            ),
        )
    }

    @Test
    fun `short build tasks are complex even without length`() {
        // 真机反馈：「帮我开发个游戏APP」只有 10 个字，旧逻辑判简单 → 自动档没有子代理/验证。
        assertTrue(TaskComplexity.isBuildTask("帮我开发个游戏APP"))
        assertTrue(TaskComplexity.requiresPlan("帮我开发个游戏APP"))
        assertTrue(TaskComplexity.requiresPlan("给我做一个软件APP"))
        assertTrue(TaskComplexity.requiresPlan("帮我写一个 Android 项目"))
        // 不是开发任务的短句仍不误判
        assertFalse(TaskComplexity.isBuildTask("帮我写一个笑话"))
        assertFalse(TaskComplexity.requiresPlan("帮我写一个笑话"))
        assertFalse(TaskComplexity.requiresPlan("打开计算器"))
        // 英文开发任务同样识别
        assertTrue(TaskComplexity.requiresPlan("Help me develop a small Android game app"))
        assertTrue(TaskComplexity.isBuildTask("Please build a game app for me"))
    }
}
