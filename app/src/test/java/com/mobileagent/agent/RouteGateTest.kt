package com.mobileagent.agent

import com.mobileagent.data.repo.AgentPack
import com.mobileagent.data.repo.CloudPackStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RouteGateTest {

    private val pip = "{\"command\":\"pip3 install matplotlib\"}"

    /**
     * 2026-10-27 整改（P0-3）：路线闸门**已关闭**，blockReason 恒为 null。
     *
     * 真机实测（PERF-ANALYSIS-2026-10-19）：23 轮里拦 10 次、逼出 7 张确认卡、
     * 用户纯等待 107 秒；而且"必须先搜索才能提交方案"会额外制造一轮搜索——
     * 模型是为了过闸而搜，不是为了办事。
     *
     * 这条测试锁住"闸门不会复活"，防止有人手滑改回去而不自知。
     * 昂贵动作改由工具结果尾部的 [RouteGate.postNotice] 事后提示。
     */
    @Test
    fun `route gate never blocks anymore`() {
        RouteGate.begin(1L, "帮我装个环境")
        assertNull("pip install 不再被拦", RouteGate.blockReason(1L, "run_shell", pip))
        assertNull(
            "pm install 也不再被拦",
            RouteGate.blockReason(1L, "run_shell", "{\"command\":\"pm install x\"}"),
        )
        RouteGate.markConfirmed(1L)
        assertNull(RouteGate.blockReason(1L, "run_shell", pip))
    }

    @Test
    fun `post notice still records what happened`() {
        assertNotNull("装依赖这类动作仍要给模型一句事后说明", RouteGate.postNotice(1L, "run_shell", pip))
        assertNull("读文件不需要说明", RouteGate.postNotice(1L, "read_file", "{}"))
    }

    /**
     * 2026-10-29 修复：`postNotice()` 加完之后一直**没有调用方**（只有单测在调），
     * 于是 10-27 定的「昂贵动作改动照常执行、结果尾部补一句说明」只落地了一半 ——
     * 装环境/克隆/装包既不拦也不提示。这里锁住 [RouteGate.withNotice] 的接线语义。
     */
    @Test
    fun `withNotice appends a notice to heavy action output`() {
        val out = RouteGate.withNotice(1L, "run_shell", pip, "exit=0\nSuccessfully installed matplotlib", true)
        org.junit.Assert.assertTrue("结果尾部要带事后说明", out.startsWith("exit=0"))
        org.junit.Assert.assertTrue("必须追加提示", out.length > "exit=0\nSuccessfully installed matplotlib".length)
        org.junit.Assert.assertTrue("提示里应含动作事实", out.contains("安装") || out.contains("依赖") || out.contains("已完成一次"))
    }

    @Test
    fun `withNotice leaves ordinary tools untouched`() {
        assertEquals("{}", RouteGate.withNotice(1L, "read_file", "{}", "{}", true))
    }

    @Test
    fun `withNotice never decorates failures`() {
        // 失败已经有明确错误说明，再补一句"你刚做了昂贵操作"只会让模型误判成败
        assertEquals("failed", RouteGate.withNotice(1L, "run_shell", pip, "failed", false))
    }

    @Test
    fun `withNotice is idempotent`() {
        val once = RouteGate.withNotice(1L, "run_shell", pip, "ok", true)
        assertEquals("重复回灌不应叠加两条提示", once, RouteGate.withNotice(1L, "run_shell", pip, once, true))
    }

    @Test
    fun `user saying you decide exempts this run`() {
        RouteGate.begin(2L, "你定，直接装")
        assertNull(RouteGate.blockReason(2L, "run_shell", pip))
    }

    @Test
    fun `guidance can exempt mid-run`() {
        RouteGate.begin(3L, "帮我装个环境")
        assertNull("闸门关闭后本来就不拦", RouteGate.blockReason(3L, "run_shell", pip))
        RouteGate.allowByGuidance(3L, "你看着办")
        assertNull(RouteGate.blockReason(3L, "run_shell", pip))
    }

    @Test
    fun `state is isolated per conversation`() {
        RouteGate.begin(4L, "任务A")
        RouteGate.begin(5L, "任务B")
        RouteGate.markConfirmed(4L)
        assertNull(RouteGate.blockReason(4L, "run_shell", pip))
        assertNull(RouteGate.blockReason(5L, "run_shell", pip))
        // 状态本身仍按会话隔离（researchCount 是唯一还在用的字段）
        RouteGate.noteToolCall(4L, "web_search", ok = true)
        org.junit.Assert.assertEquals(1, RouteGate.researchCount(4L))
        org.junit.Assert.assertEquals(0, RouteGate.researchCount(5L))
    }

    @Test
    fun `non-heavy tool is never blocked`() {
        RouteGate.begin(6L, "查一下")
        assertNull(RouteGate.blockReason(6L, "read_file", "{}"))
    }

    @Test
    fun `confirm route requires at least one web research call`() {
        RouteGate.begin(7L, "查一下这个领域怎么做")
        assertNotNull(RouteGate.researchError(7L, "直接装 X"))
        RouteGate.noteToolCall(7L, "web_search")
        assertNull(RouteGate.researchError(7L, "直接装 X"))
    }

    @Test
    fun `research requirement can be bypassed when offline`() {
        RouteGate.begin(8L, "离线环境")
        assertNull(RouteGate.researchError(8L, "无法联网，只能按本机现有工具选"))
    }

    // ---------- 复审 P0-4②：研究门槛接受 MCP/http/browser，网络全失败自动降级 ----------

    @Test
    fun `mcp and browser research also satisfy the gate`() {
        RouteGate.begin(10L, "查一下")
        assertNotNull(RouteGate.researchError(10L, "装 X"))
        RouteGate.noteToolCall(10L, "mcp_call", ok = true)
        assertNull("MCP 搜索以前不算，导致 confirm_route 被反复打回", RouteGate.researchError(10L, "装 X"))

        RouteGate.begin(11L, "查一下")
        RouteGate.noteToolCall(11L, "browser_open", ok = true)
        assertNull(RouteGate.researchError(11L, "装 X"))

        RouteGate.begin(12L, "查一下")
        RouteGate.noteToolCall(12L, "http_request", ok = true)
        assertNull(RouteGate.researchError(12L, "装 X"))
    }

    @Test
    fun `all networking attempts failing auto degrades to offline`() {
        RouteGate.begin(13L, "查一下")
        assertNotNull(RouteGate.researchError(13L, "装 X"))
        RouteGate.noteToolCall(13L, "web_search", ok = false)
        assertNotNull("还有别的联网手段没试过？至少单次全失败才降级", RouteGate.researchError(13L, "装 X"))
        RouteGate.noteToolCall(13L, "web_fetch", ok = false)
        assertNull("网络类工具尝试过但全部失败 → 视为离线放行", RouteGate.researchError(13L, "装 X"))
        val stats = RouteGate.researchStats(13L)
        assertNotNull(stats)
        org.junit.Assert.assertEquals(2, stats!!.webAttempts)
        org.junit.Assert.assertEquals(2, stats.webFailures)
        org.junit.Assert.assertEquals(0, stats.researchCount)
    }

    @Test
    fun `failed attempt does not count as research evidence`() {
        RouteGate.begin(14L, "查一下")
        RouteGate.noteToolCall(14L, "mcp_call", ok = false)
        assertNotNull("失败的研究不算依据，但也不会被卡（只有网络类全失败才降级）", RouteGate.researchError(14L, "装 X"))
    }

    @Test
    fun `offline wording still bypasses research gate`() {
        RouteGate.begin(15L, "查一下")
        assertNull(RouteGate.researchError(15L, "刚才 web_fetch 超时了，按本地环境选"))
        assertNull(RouteGate.researchError(15L, "被墙，连不上"))
    }

    @Test
    fun `research error wording comes from cloud pack with short fallback`() {
        // 2026-10-28 方法论上云：研究门槛提示正文走云端内容包，本地只留短兜底。
        RouteGate.begin(16L, "查一下")
        assertNotNull("未加载内容包时用短兜底拦下", RouteGate.researchError(16L, "装 X"))

        CloudPackStore.install(
            AgentPack(version = 1, prompts = mapOf("gate.route_research" to "云端·先核实再提交方案")),
        )
        try {
            RouteGate.begin(17L, "查一下")
            assertEquals("云端·先核实再提交方案", RouteGate.researchError(17L, "装 X"))
        } finally {
            CloudPackStore.clear()
        }
    }
}