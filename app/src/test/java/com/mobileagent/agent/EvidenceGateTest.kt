package com.mobileagent.agent

import com.mobileagent.data.repo.AgentPack
import com.mobileagent.data.repo.CloudPackStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvidenceGateTest {

    private fun run(
        state: EvidenceGate.State,
        name: String,
        args: String = "{}",
        ok: Boolean = true,
        step: Int = 1,
        fileChanged: Boolean = false,
    ) = EvidenceGate.onTool(state, name, args, ok, step, fileChanged)

    @Test
    fun `write without verify needs evidence`() {
        val s = run(EvidenceGate.State(), "write_file", "{\"path\":\"/a.txt\",\"content\":\"x\"}")
        assertTrue(EvidenceGate.needsEvidence(s))
    }

    @Test
    fun `read back clears evidence requirement`() {
        var s = run(EvidenceGate.State(), "write_file", "{}", step = 1)
        s = run(s, "read_file", "{\"path\":\"/a.txt\"}", step = 2)
        assertFalse(EvidenceGate.needsEvidence(s))
    }

    @Test
    fun `verify before change does not count`() {
        var s = run(EvidenceGate.State(), "read_file", "{}", step = 1)
        s = run(s, "write_file", "{}", step = 2)
        assertTrue(EvidenceGate.needsEvidence(s))
    }

    @Test
    fun `test command counts as verification`() {
        // 改动用写文件造成（真实改动），验证用跑测试——这条链路必须成立
        var s = run(EvidenceGate.State(), "write_file", "{}", step = 1)
        assertTrue(EvidenceGate.needsEvidence(s))
        s = run(s, "run_shell", "{\"command\":\"pytest -q\"}", step = 2)
        assertFalse(EvidenceGate.needsEvidence(s))
    }

    @Test
    fun `install command no longer counts as mutation`() {
        // 2026-10-27 整改（P0-4b）：环境安装不再触发"必须验证"。
        // 旧实现把 apt install / mkdir / cp 都当"改了东西"，导致纯查询任务也被提示
        // 「本轮改动没有留下验收证据」。改动判定现在只认写文件工具与检查点真实变化。
        val s = run(EvidenceGate.State(), "run_shell", "{\"command\":\"apt-get install -y jq\"}", step = 1)
        assertFalse(EvidenceGate.needsEvidence(s))
    }

    @Test
    fun `read only shell does not trigger`() {
        var s = run(EvidenceGate.State(), "run_shell", "{\"command\":\"ls -la /sdcard\"}", step = 1)
        s = run(s, "run_shell", "{\"command\":\"cat /sdcard/a.txt\"}", step = 2)
        assertFalse(EvidenceGate.needsEvidence(s))
    }

    @Test
    fun `failed mutation does not count`() {
        val s = run(EvidenceGate.State(), "write_file", "{}", ok = false)
        assertFalse(EvidenceGate.needsEvidence(s))
    }

    @Test
    fun `apply draft counts as a real file change`() {
        // apply_draft 是把子代理草稿一步落到目标路径的**写盘工具**（ShellTools.apply_draft）。
        // 2026-10-29 之前它既不在 EvidenceGate.MUTATING_TOOLS、也不在 AgentLoop.FILE_MUTATING_TOOLS 里，
        // 于是"草稿落盘了但闸门以为没改动" —— 不验收就能收尾。这条锁住它必须触发验证。
        val s = run(
            EvidenceGate.State(),
            "apply_draft",
            "{\"files\":[{\"staged_path\":\"/tmp/d/a.kt\",\"target_path\":\"/sdcard/p/a.kt\"}]}",
            step = 1,
        )
        assertTrue("草稿落盘必须要求验收证据", EvidenceGate.needsEvidence(s))
    }

    @Test
    fun `screenshot counts as verification`() {
        var s = run(EvidenceGate.State(), "tap", "{}", step = 1)
        s = run(s, "screenshot", "{}", step = 2)
        assertFalse(EvidenceGate.needsEvidence(s))
    }

    @Test
    fun `UI operations alone do not trigger evidence gate`() {
        var s = run(EvidenceGate.State(), "open_app", "{}", step = 1)
        s = run(s, "tap", "{}", step = 2)
        s = run(s, "input_text", "{}", step = 3)
        assertFalse(EvidenceGate.needsEvidence(s))
    }

    @Test
    fun `file change still requires verification after UI actions`() {
        var s = run(EvidenceGate.State(), "open_app", "{}", step = 1)
        s = run(s, "write_file", "{}", step = 2)
        assertTrue(EvidenceGate.needsEvidence(s))
        s = run(s, "read_file", "{}", step = 3)
        assertFalse(EvidenceGate.needsEvidence(s))
    }

    // ---------- Wave2-A：接入 RunCheckpointStore 的真实文件变化 ----------

    @Test
    fun `real checkpoint file change marks mutation even for unknown tool`() {
        // 通过第三方工具/插件间接写盘时工具名不在任何白名单里，但检查点清单新增了文件 → 必须算改动
        val s = run(EvidenceGate.State(), "mcp_call", "{}", step = 1, fileChanged = true)
        assertTrue(EvidenceGate.needsEvidence(s))
    }

    @Test
    fun `fileChanged only counts when tool succeeded`() {
        val s = run(EvidenceGate.State(), "write_file", "{}", ok = false, fileChanged = true)
        assertFalse(EvidenceGate.needsEvidence(s))
    }

    @Test
    fun `preview_html counts as UI verification`() {
        var s = run(EvidenceGate.State(), "write_file", "{}", step = 1)
        assertTrue(EvidenceGate.needsUiEvidence(s))
        s = run(s, "preview_html", "{}", step = 2)
        assertFalse("本地 HTML 离屏渲染出的 PNG 应算看过效果", EvidenceGate.needsUiEvidence(s))
        assertFalse(EvidenceGate.needsEvidence(s))
    }

    @Test
    fun `ui instruction mentions preview_html as an offline evidence route`() {
        val text = EvidenceGate.uiInstruction()
        assertTrue("UI 打回提示必须让模型知道 preview_html 可用", text.contains("preview_html"))
        assertTrue(text.contains("screenshot"))
    }

    @Test
    fun `gate wording comes from cloud pack with short fallback`() {
        // 2026-10-28 方法论上云：闸门提示正文走云端内容包，本地只留短兜底。
        val fallbackUi = EvidenceGate.uiInstruction()
        val fallbackGeneric = EvidenceGate.instruction()
        assertTrue(fallbackGeneric.contains("证据闸门"))
        assertTrue(fallbackUi.contains("screenshot") || fallbackUi.contains("preview_html"))

        CloudPackStore.install(
            AgentPack(
                version = 1,
                prompts = mapOf(
                    "gate.evidence_ui" to "云端·UI 验收闸门",
                    "gate.evidence" to "云端·通用证据闸门",
                ),
            ),
        )
        try {
            // 云端正文必须**原样**出现在最前面（正文归云端）。
            // 2026-10-29 起末尾追加一句「结构提示」：告诉模型验收具体用哪个工具
            // （browser_assert / accept_check）—— 这属于结构，不属于方法论正文，
            // 否则每次改工具名都要去云端改文案。
            val ui = EvidenceGate.uiInstruction()
            val generic = EvidenceGate.instruction()
            assertTrue("云端 UI 正文要原样在最前：$ui", ui.startsWith("云端·UI 验收闸门"))
            assertTrue("云端通用正文要原样在最前：$generic", generic.startsWith("云端·通用证据闸门"))
            assertTrue("结构提示要带验收工具：$ui", ui.contains("browser_assert"))
            assertTrue("结构提示要带验收工具：$generic", generic.contains("accept_check"))
        } finally {
            CloudPackStore.clear()
        }
    }
}
