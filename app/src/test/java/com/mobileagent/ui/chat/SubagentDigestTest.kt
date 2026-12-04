package com.mobileagent.ui.chat

import com.mobileagent.agent.ToolCard
import com.mobileagent.agent.ToolStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 子代理过程解析（聊天页「子代理」面板的数据源）。 */
class SubagentDigestTest {

    @Test
    fun parsesStreamingProcess() {
        val output = """
            ▶ [子代理1] 检查登录
            [子代理1] 调用 read_file {"path":"/sdcard/a.md"}
            [子代理1] 结果：内容是 hello
            [子代理1] 完成（3 步 / 2 次工具调用）
            
            ▶ [子代理2] 查版本
            [子代理2] 调用 web_search {"query":"android 15"}
            [子代理2] 工具失败：网络错误
            [子代理2] 子代理失败：网络错误
        """.trimIndent()
        val tasks = SubagentDigest.parse(output, ToolStatus.RUNNING)
        assertEquals(2, tasks.size)
        assertEquals("检查登录", tasks[0].title)
        assertEquals(ToolStatus.OK, tasks[0].status)
        assertTrue(tasks[0].lines.any { it.contains("read_file") })
        assertEquals("查版本", tasks[1].title)
        assertEquals(ToolStatus.FAILED, tasks[1].status)
    }

    @Test
    fun parsesFinalReportWithDetails() {
        val output = """
            子代理并行完成：2 个任务（成功 1 / 失败 1），总用时 12.3s
            
            ## 任务 1：检查登录【完成】
            步数 3 / 工具 2
            登录流程在 a.md 第 12 行
            
            <details><summary>子代理对话记录</summary>
            [子代理1] 回复：查到了
            </details>
            
            ## 任务 2：查版本【失败】
            错误：网络错误
        """.trimIndent()
        val tasks = SubagentDigest.parse(output, ToolStatus.OK)
        assertEquals(2, tasks.size)
        assertEquals("检查登录", tasks[0].title)
        assertEquals(ToolStatus.OK, tasks[0].status)
        assertTrue(tasks[0].lines.any { it.contains("a.md") })
        // details 里的过程记录也要能点开看到
        assertTrue(tasks[0].lines.any { it.contains("回复") })
        assertEquals(ToolStatus.FAILED, tasks[1].status)
        assertTrue(tasks[1].lines.any { it.contains("网络错误") })
    }

    @Test
    fun extractsFromToolCardsAndIgnoresOthers() {
        val cards = listOf(
            ToolCard("c1", "read_file", "{}", ToolStatus.OK, "x", 1),
            ToolCard("c2", "spawn_agents", "{}", ToolStatus.OK, "## 任务 1：A【完成】\n摘要A", 1),
        )
        val tasks = SubagentDigest.fromToolCards(cards)
        assertEquals(1, tasks.size)
        assertEquals("A", tasks[0].title)
        assertTrue(tasks[0].lines.any { it.contains("摘要A") })
    }

    @Test
    fun subagentTitleFallsBackToInputTasksWhenStreamHeadIsLost() {
        // 2026-10-28 用户真机反馈：界面显示"任务1/任务2"，不知道子代理在干什么。
        // 即使流式首行丢失，也要从 spawn_agents 的参数里取回可读标题。
        val args = """
            {"tasks":[
              {"title":"调研 edge-to-edge 适配","task":"查 Android 15 edge-to-edge 文档"},
              {"task":"检查现有布局在折叠屏上的问题","acceptance":"列出 3 个问题"}
            ]}
        """.trimIndent()
        val output = "[子代理1] 调用 web_search {\"query\":\"edge to edge\"}\n" +
            "[子代理2] 调用 read_file {\"path\":\"res/layout/main.xml\"}\n"
        val cards = listOf(
            ToolCard("c1", "spawn_agents", args, ToolStatus.RUNNING, output, 10),
        )
        val tasks = SubagentDigest.fromToolCards(cards)
        assertEquals(2, tasks.size)
        assertEquals("调研 edge-to-edge 适配", tasks[0].title)
        assertEquals("检查现有布局在折叠屏上的问题", tasks[1].title)
        assertTrue(tasks[0].title != "任务1")
        assertTrue(tasks[1].title != "任务2")
    }

    @Test
    fun emptyWhenNoSubagentCard() {
        assertTrue(SubagentDigest.fromToolCards(emptyList()).isEmpty())
        assertTrue(SubagentDigest.parse("", ToolStatus.OK).isEmpty())
    }
}
