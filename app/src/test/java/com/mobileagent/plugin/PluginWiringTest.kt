package com.mobileagent.plugin

import com.mobileagent.agent.SystemPrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 插件注入与接线守卫（2026-11-08）：
 * - 启用的插件提示词/关联技能/MCP 必须出现在系统提示词里；
 * - AgentLoop 必须真的把插件片段传给 SystemPrompt（不是只调仓库）；
 * - 内置插件资产必须随 APK 打包（5 个常用插件）；
 * - 「我的」页与导航必须能进入插件页。
 */
class PluginWiringTest {

    private fun source(relative: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/" + relative),
            File("app/src/main/java/com/mobileagent/" + relative),
        )
        val found = candidates.firstOrNull { it.isFile }
            ?: error("找不到 $relative（工作目录=${File(".").absolutePath}）")
        return found.readText()
    }

    private fun assetsDir(): File {
        val candidates = listOf(
            File("src/main/assets/plugins"),
            File("app/src/main/assets/plugins"),
        )
        return candidates.firstOrNull { it.isDirectory } ?: error("找不到 assets/plugins")
    }

    @Test
    fun `enabled plugin prompt is injected into system prompt`() {
        val prompt = SystemPrompt.build(
            deviceInfo = "设备：测试机",
            cloudBaseRules = "## 云端规则\n" + "规则正文。".repeat(30),
            plugins = listOf(
                PluginPromptBlock(
                    name = "测试插件",
                    prompt = "当用户输入「插件注入测试」时只回复 PLUGIN-OK。",
                    skillRefs = listOf("frida-workflow"),
                    mcpPresets = listOf(PluginMcpPreset("demo", "https://mcp.example.com/mcp", "")),
                    builtin = false,
                ),
            ),
        )
        assertTrue(prompt.contains("### 已启用插件"))
        assertTrue(prompt.contains("测试插件"))
        assertTrue(prompt.contains("PLUGIN-OK"))
        assertTrue(prompt.contains("关联技能：frida-workflow"))
        assertTrue(prompt.contains("插件 MCP：demo https://mcp.example.com/mcp"))
    }

    @Test
    fun `no plugins means no plugin section`() {
        val prompt = SystemPrompt.build(
            deviceInfo = "设备：测试机",
            cloudBaseRules = "## 云端规则\n" + "规则正文。".repeat(30),
        )
        assertFalse(prompt.contains("### 已启用插件"))
    }

    @Test
    fun `agent loop passes plugin blocks to prompt build`() {
        val src = source("agent/AgentLoop.kt")
        assertTrue("AgentLoop 必须注入 PluginRepository", src.contains("pluginRepository: com.mobileagent.plugin.PluginRepository"))
        assertTrue("必须读取启用插件片段", src.contains("pluginRepository.promptBlocks()"))
        assertTrue("必须传给 SystemPrompt.build", src.contains("plugins = pluginPromptBlocks,"))
    }

    @Test
    fun `builtin plugin assets are bundled`() {
        val dir = assetsDir()
        val ids = dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
            .mapNotNull { PluginManifestCodec.decode(it.readText()).getOrNull()?.id }
        listOf("kai.reverse-toolbox", "kai.anti-cheat-kit", "kai.game-cheat-pack", "kai.web-reverse-pack", "kai.dev-delivery")
            .forEach { assertTrue("缺少内置插件：" + it + "（现有 " + ids + "）", it in ids) }
    }

    @Test
    fun `plugin screen copy does not expose internal implementation`() {
        val src = source("ui/plugins/PluginsScreen.kt")
        listOf("核心策略仍在云端", "不执行插件代码", "云端下发", "服务端校验", "\"id \" + entry.manifest.id")
            .forEach { bad -> assertFalse("插件页不应出现内部实现文案：" + bad, src.contains(bad)) }
        // 2026-11-18 重设计：页头免责墙砍掉（用户要求好好设计；首屏直接见内容），
        // 用户可理解的安全说明移到代码插件区块——守护语义不变，锚点文案随之更新。
        assertTrue("应保留代码插件的用户安全说明", src.contains("会运行第三方代码"))
        assertTrue("应保留精选区说明", src.contains("官方维护"))
        assertTrue("插件列表不再显示内部 id", !src.contains("entry.manifest.id + \" · v\""))
        assertFalse("不再显示版本/关联能力等冗余文案", src.contains(" · 关联能力 "))
    }

    @Test
    fun `plugin screen is reachable from my page`() {
        assertTrue(source("ui/my/MyScreen.kt").contains("MyDestination.Plugins"))
        assertTrue(source("ui/nav/AppNav.kt").contains("Routes.PLUGINS"))
        assertTrue(source("ui/nav/AppNav.kt").contains("PluginsScreen(onBack"))
    }

    @Test
    fun `data plugin import has no fixed byte or json char cap`() {
        val viewModel = source("ui/plugins/PluginsViewModel.kt")
        assertTrue(viewModel.contains("PluginImportIo.readUtf8"))
        assertFalse(viewModel.contains("256 * 1024"))
        assertFalse(viewModel.contains("MAX_BYTES"))

        val manifest = source("plugin/PluginManifest.kt")
        assertFalse(manifest.contains("MAX_JSON_CHARS"))
        assertFalse(manifest.contains("MAX_PROMPT_CHARS"))
    }

    @Test
    fun `builtin plugins inject before user plugins`() {
        fun entry(id: String, builtin: Boolean, enabled: Boolean, at: Long) = PluginEntry(
            manifest = PluginManifest(id = id, name = id, prompt = "p"),
            enabled = enabled,
            builtin = builtin,
            installedAt = at,
        )

        val ordered = orderEnabledPluginsForPrompt(
            listOf(
                entry("user-new", builtin = false, enabled = true, at = 20),
                entry("disabled", builtin = false, enabled = false, at = 0),
                entry("builtin-b", builtin = true, enabled = true, at = 30),
                entry("user-old", builtin = false, enabled = true, at = 10),
                entry("builtin-a", builtin = true, enabled = true, at = 40),
            ),
        )

        assertEquals(
            listOf("builtin-b", "builtin-a", "user-old", "user-new"),
            ordered.map { it.manifest.id },
        )
    }
}
