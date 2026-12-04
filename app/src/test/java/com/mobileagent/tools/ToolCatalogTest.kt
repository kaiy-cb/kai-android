package com.mobileagent.tools

import com.mobileagent.data.repo.AgentPack
import com.mobileagent.data.repo.CloudPackStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具按需加载（[ToolCatalog] + [UseToolsTool]）的契约测试。
 *
 * 背景：2026-10-27 整改把"每轮 68 个工具全暴露"改成"核心 22 个常驻 + 扩展组按需启用"，
 * 真机实测请求体从 62,292 字符降到 27,019 字符（−57%）。
 *
 * 这里锁住三件最容易回归的事：
 * 1. 核心工具永远可见（否则基本能力会凭空消失）；
 * 2. 未启用的扩展组确实不可见（否则省 token 就白做了）；
 * 3. **无法归类的工具默认可见**（fail-open，新增工具不会被误藏）。
 */
class ToolCatalogTest {

    @Test
    fun `core tools are always exposed`() {
        listOf("run_shell", "read_file", "write_file", "edit_file", "web_search", "screenshot", "use_tools")
            .forEach { name ->
                assertTrue("核心工具 $name 必须常驻", ToolCatalog.isExposed(name, emptySet()))
            }
    }

    @Test
    fun `extension tools stay hidden until their group is enabled`() {
        // 逆向组：默认不可见
        assertFalse(ToolCatalog.isExposed("apk_analyze", emptySet()))
        assertFalse(ToolCatalog.isExposed("frida_run", emptySet()))
        // 启用 reverse 后可见
        assertTrue(ToolCatalog.isExposed("apk_analyze", setOf("reverse")))
        assertTrue(ToolCatalog.isExposed("frida_run", setOf("reverse")))
        // 启用别的组不影响 reverse
        assertFalse(ToolCatalog.isExposed("apk_analyze", setOf("build")))
    }

    @Test
    fun `subagent group is gated`() {
        assertFalse(ToolCatalog.isExposed("spawn_agents", emptySet()))
        assertTrue(ToolCatalog.isExposed("spawn_agents", setOf("subagent")))
    }

    @Test
    fun `unknown tool defaults to visible`() {
        // fail-open：以后新增工具忘了归类，也不能让能力凭空消失
        assertTrue(ToolCatalog.isExposed("brand_new_tool_2027", emptySet()))
    }

    @Test
    fun `no tool is left unclassified`() {
        // 所有已知组里的工具都能反查到组；同时确认核心与组不重叠（重叠不算错，但会浪费预算）
        val grouped = ToolCatalog.GROUPS.values.flatten()
        assertEquals("同一个工具不应出现在两个组里", grouped.size, grouped.distinct().size)
        val dup = grouped.filter { it in ToolCatalog.CORE }
        assertTrue("组内不应重复包含核心工具：$dup", dup.isEmpty())
    }

    @Test
    fun `tools are not monetized anymore`() {
        // 2026-11-07 用户拍板：除云同步外全部免费 —— 工具不再挂任何付费功能点。
        // 保留空映射只是给未来"运营开关/灰度"留接口，不允许再当收费门禁用（云同步不走工具层）。
        assertTrue("工具功能点映射必须为空", ToolCatalog.FEATURE_OF_TOOL.isEmpty())
        listOf("apk_analyze", "frida_run", "android_build", "spawn_agents", "run_shell", "read_file", "screenshot")
            .forEach { name -> assertNull("$name 不应再受商业功能点约束", ToolCatalog.featureOf(name)) }
    }

    @Test
    fun `feature labels cover every monetized feature`() {
        val used = ToolCatalog.FEATURE_OF_TOOL.values.toSet()
        used.forEach { f ->
            assertNotNull("功能点 $f 缺少中文名", ToolCatalog.FEATURE_LABELS[f])
        }
    }

    @Test
    fun `resolve group accepts names aliases and tool names`() {
        assertEquals("reverse", ToolCatalog.resolveGroup("reverse"))
        assertEquals("reverse", ToolCatalog.resolveGroup("REVERSE"))
        assertEquals("reverse", ToolCatalog.resolveGroup("逆向"))
        assertEquals("reverse", ToolCatalog.resolveGroup("frida"))
        assertEquals("reverse", ToolCatalog.resolveGroup("apk_analyze"))
        assertEquals("build", ToolCatalog.resolveGroup("构建"))
        assertEquals("browser", ToolCatalog.resolveGroup("browser"))
        assertEquals("subagent", ToolCatalog.resolveGroup("子代理"))
        assertNull(ToolCatalog.resolveGroup("不存在的组"))
        assertNull(ToolCatalog.resolveGroup(""))
    }

    @Test
    fun `catalog text lists every group with usage hint`() {
        val text = ToolCatalog.catalogText()
        ToolCatalog.GROUPS.keys.forEach { group ->
            assertTrue("目录里缺少组 $group", text.contains(group))
        }
        assertTrue("必须告诉模型怎么用", text.contains("use_tools"))
    }

    @Test
    fun `catalog wording comes from cloud pack with short fallback`() {
        // 2026-10-28 方法论上云：目录的"怎么做"与组说明走云端内容包，本地只有短兜底。
        val fallback = ToolCatalog.catalogText()
        assertTrue("未加载时必须有组说明兜底", fallback.contains("APK 分析/逆向/Frida/Linux 工具链"))
        assertTrue("未加载时用法兜底仍要含 use_tools", fallback.contains("use_tools"))

        CloudPackStore.install(
            AgentPack(
                version = 1,
                prompts = mapOf(
                    "catalog.intro" to "### 云端·扩展能力",
                    "catalog.group.reverse" to "云端·逆向组说明",
                    "catalog.usage" to "云端·用法说明",
                ),
            ),
        )
        try {
            val text = ToolCatalog.catalogText()
            assertTrue(text.contains("### 云端·扩展能力"))
            assertTrue(text.contains("云端·逆向组说明"))
            assertTrue(text.contains("云端·用法说明"))
            // 组名与工具样例是结构（本地），云端只给正文
            assertTrue(text.contains("`reverse`"))
            assertTrue(text.contains("apk_info"))
            assertTrue("未配置的组仍用本地短兜底", text.contains("构建/原生编译/云端工具") && text.contains("cloud_run"))
        } finally {
            CloudPackStore.clear()
        }
    }

    @Test
    fun `catalog text says when to use each group`() {
        val text = ToolCatalog.catalogText()
        ToolCatalog.GROUPS.keys.forEach { group ->
            val line = text.lineSequence().firstOrNull { it.contains("`$group`") }
            assertNotNull("目录里缺少组 $group", line)
            assertTrue("组 $group 缺少「何时用」：$line", line!!.contains("；何时用："))
        }
        assertTrue("逆向组的何时用要具体", text.contains("改 APK/SO、脱壳加固"))
        assertTrue("必须说明工具组只在同一轮有效", text.contains("工具组只在同一轮有效"))
    }

    @Test
    fun `catalog hides cloud tools when cloud env is off`() {
        val on = ToolCatalog.catalogText(cloudEnabled = true)
        assertTrue("云端开启时目录保留 cloud_run", on.contains("cloud_run"))
        val off = ToolCatalog.catalogText(cloudEnabled = false)
        assertFalse("云端关闭时不能列 cloud_run", off.contains("cloud_run"))
        assertFalse("云端关闭时不能列 cloud_env", off.contains("cloud_env"))
        assertTrue("build 组改成本机说明", off.contains("构建/原生编译（本机）"))
        assertTrue("其他组不受影响", off.contains("apk_info"))
    }

    @Test
    fun `use_tools mcp prefix enables through the bridge`() = kotlinx.coroutines.runBlocking {
        val calls = ArrayList<String>()
        McpEnableBridge.handler = { name ->
            calls.add(name)
            McpEnableResult(true, "已在本会话启用 MCP 服务器「$name」。", name)
        }
        RunContextHolder.enter(777L, null, null)
        ToolScopeState.begin(777L)
        try {
            val result = UseToolsTool().execute(
                kotlinx.serialization.json.buildJsonObject {
                    put("group", kotlinx.serialization.json.JsonPrimitive("mcp:demo"))
                },
            )
            assertTrue(result.ok)
            assertEquals(listOf("demo"), calls)
            assertTrue(result.output.contains("mcp:demo"))
            assertTrue(result.output.contains("mcp_call"))
            assertEquals(emptySet<String>(), ToolScopeState.groups(777L))
        } finally {
            McpEnableBridge.handler = null
            ToolScopeState.clear(777L)
            RunContextHolder.clear()
        }
    }

    @Test
    fun `use_tools reports mcp rejection`() = kotlinx.coroutines.runBlocking {
        McpEnableBridge.handler = { name -> McpEnableResult(false, "已取消启用 MCP 服务器「$name」。") }
        RunContextHolder.enter(778L, null, null)
        try {
            val result = UseToolsTool().execute(
                kotlinx.serialization.json.buildJsonObject {
                    put("group", kotlinx.serialization.json.JsonPrimitive("mcp:demo"))
                },
            )
            assertFalse(result.ok)
            assertTrue(result.output.contains("已取消启用"))
        } finally {
            McpEnableBridge.handler = null
            RunContextHolder.clear()
        }
    }

    @Test
    fun `use_tools reports missing bridge instead of silently connecting`() = kotlinx.coroutines.runBlocking {
        McpEnableBridge.handler = null
        val result = UseToolsTool().execute(
            kotlinx.serialization.json.buildJsonObject {
                put("group", kotlinx.serialization.json.JsonPrimitive("mcp:demo"))
            },
        )
        assertFalse("没有网关处理器时必须失败，不能假装启用", result.ok)
        assertTrue(result.output.contains("未就绪"))
    }

    @Test
    fun `use_tools reports which tools became available`() = kotlinx.coroutines.runBlocking {
        // 单测环境没有 RunContext（conversationId=null），ToolScopeState 会落到 key=0，
        // 所以这里断言 null 这条通道——生产里由 RunContextHolder 提供真实会话 id。
        ToolScopeState.begin(null)
        val tool = UseToolsTool()
        val result = tool.execute(
            kotlinx.serialization.json.buildJsonObject {
                put("group", kotlinx.serialization.json.JsonPrimitive("reverse"))
            },
        )
        assertTrue(result.ok)
        assertTrue("要明确告诉模型能用什么", result.output.contains("apk_analyze"))
        assertEquals(setOf("reverse"), ToolScopeState.groups(null))
        ToolScopeState.clear(null)
    }

    @Test
    fun `use_tools list returns the catalog for expert level`() = kotlinx.coroutines.runBlocking {
        RunContextHolder.enter(4242L, null, null)
        AgentRunLevelHolder.set(4242L, com.mobileagent.agent.AgentLevel.REVERSE)
        try {
            val tool = UseToolsTool()
            val result = tool.execute(
                kotlinx.serialization.json.buildJsonObject {
                    put("group", kotlinx.serialization.json.JsonPrimitive("list"))
                },
            )
            assertTrue(result.ok)
            assertTrue(result.output.contains("reverse"))
            assertTrue(result.output.contains("subagent"))
        } finally {
            ToolScopeState.clear(4242L)
            AgentRunLevelHolder.clear(4242L)
            RunContextHolder.clear()
        }
    }

    @Test
    fun `subagent group is hidden and rejected outside develop-reverse levels`() = kotlinx.coroutines.runBlocking {
        // 2026-10-28 用户真机反馈：快速/开发档不能有子代理（付费能力），
        // 也不能让模型通过 use_tools 把子代理"开"出来。
        RunContextHolder.enter(4243L, null, null)
        AgentRunLevelHolder.set(4243L, com.mobileagent.agent.AgentLevel.DAILY)
        try {
            val tool = UseToolsTool()
            val list = tool.execute(
                kotlinx.serialization.json.buildJsonObject {
                    put("group", kotlinx.serialization.json.JsonPrimitive("list"))
                },
            )
            assertTrue(list.ok)
            assertFalse("日常档的目录里不能出现 subagent 组", list.output.contains("`subagent`"))

            val denied = tool.execute(
                kotlinx.serialization.json.buildJsonObject {
                    put("group", kotlinx.serialization.json.JsonPrimitive("subagent"))
                },
            )
            assertFalse(denied.ok)
            assertTrue(denied.output.contains("日常"))
            assertFalse("子代理已免费，不能再出现付费/会员话术", denied.output.contains("付费"))
            assertFalse(denied.output.contains("会员"))
        } finally {
            ToolScopeState.clear(4243L)
            AgentRunLevelHolder.clear(4243L)
            RunContextHolder.clear()
        }
    }

    @Test
    fun `verification and web tools are always exposed without use_tools`() {
        // 2026-10-28 四档调优（真机 A/B）：这 4 个工具每档都要用，藏在扩展组里
        // 会白付一整轮 use_tools（约 15~30s）——直接常驻暴露。
        val expected = setOf(
            "preview_html",
            "browser_open",
            "browser_snapshot",
            "browser_screenshot",
            // 2026-10-30：用户要求"验证默认走后台虚拟屏、不要离开聊天界面"，
            // open/screenshot 常驻（否则模型要多付一轮 use_tools）。
            "backdisplay_open",
            "backdisplay_screenshot",
        )
        assertEquals(expected, ToolCatalog.ALWAYS_EXPOSED)
        expected.forEach { name ->
            assertTrue("$name 应常驻暴露（无需启用组）", ToolCatalog.isExposed(name, emptySet()))
        }
        // 其余浏览器交互工具仍走 browser 组按需启用（省 schema）
        listOf("browser_click", "browser_input", "browser_scroll", "browser_close").forEach { name ->
            assertFalse("$name 仍应需要启用 browser 组", ToolCatalog.isExposed(name, emptySet()))
            assertTrue(ToolCatalog.isExposed(name, setOf("browser")))
        }
    }

    @Test
    fun `use_tools rejects unknown group with actionable message`() = kotlinx.coroutines.runBlocking {
        val tool = UseToolsTool()
        val result = tool.execute(
            kotlinx.serialization.json.buildJsonObject {
                put("group", kotlinx.serialization.json.JsonPrimitive("nonsense"))
            },
        )
        assertFalse(result.ok)
        assertNotNull(result.output)
        assertTrue("失败也要给出可执行的下一步", result.output.contains("use_tools"))
    }
}
