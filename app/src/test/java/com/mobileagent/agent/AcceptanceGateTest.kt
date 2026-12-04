package com.mobileagent.agent

import com.mobileagent.tools.verify.TaskKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验收闸门：任务类型判定 + 闭环语义。
 *
 * 闭环由 [EvidenceGate] 的状态机承担（主循环贴着 JVM 64KB 方法上限，不能再加控制流）：
 * - `accept_check` 通过 → 一次真实验证；
 * - `accept_check` 失败 → 又改了东西（重新打开证据缺口 → 任务被打回）。
 *
 * 判错的两个方向风险：太松 → 回到"能跑就行"；太紧 → 反复打回烧钱。
 */
class AcceptanceGateTest {

    @Test
    fun kindDetectionCoversUserPhrasing() {
        assertEquals(TaskKind.WEB, AcceptanceGate.kindOf("帮我做个网页，展示商品列表"))
        // 游戏优先：浏览器里跑的游戏仍算游戏（要验胜负/音效）
        assertEquals(TaskKind.GAME, AcceptanceGate.kindOf("做个网页小游戏"))
        assertEquals(TaskKind.APP, AcceptanceGate.kindOf("做个安卓 App 记账"))
        // 纯问答/脚本/逆向不归验收闸门管
        assertNull(AcceptanceGate.kindOf("解释一下这段代码"))
        assertNull(AcceptanceGate.kindOf("帮我逆向这个 APK"))
        assertNull(AcceptanceGate.kindOf(""))
    }

    @Test
    fun acceptCheckFailureReopensEvidenceGap() {
        // 先改文件 → 有缺口
        var s = EvidenceGate.State()
        s = EvidenceGate.onTool(s, "write_file", "{\"path\":\"/a\"}", ok = true, step = 1)
        assertTrue("改完文件就该要求验证", EvidenceGate.needsEvidence(s))

        // 验收失败 → 仍然有缺口（而且比之前更晚的"改动"时间点）
        val failed = EvidenceGate.onTool(s, "accept_check", "{}", ok = false, step = 2)
        assertTrue("验收失败必须保持缺口（不能算验证过）", EvidenceGate.needsEvidence(failed))
        assertTrue("失败的验收要留痕", failed.acceptFailed)
        assertEquals(2, failed.lastMutationStep)

        // 整改后再验，通过 → 缺口关闭
        val passed = EvidenceGate.onTool(failed, "accept_check", "{}", ok = true, step = 3)
        assertFalse("验收通过后不该再要求验证", EvidenceGate.needsEvidence(passed))
        assertFalse("通过后要清掉失败标记", passed.acceptFailed)
        assertTrue("验收通过算 UI/网页验收证据", passed.uiVerified)
    }

    @Test
    fun acceptCheckFailureEvenWithoutPriorWritesStillCounts() {
        // 边界：模型直接跑 accept_check 并且失败（没改过文件）——这种任务本来就该继续修，
        // 不能因为"没改动"就放行。
        val s = EvidenceGate.onTool(EvidenceGate.State(), "accept_check", "{}", ok = false, step = 1)
        assertTrue(s.mutated)
        assertTrue(EvidenceGate.needsEvidence(s))
    }

    @Test
    fun gapProblemPointsToTheRightTool() {
        val web = AcceptanceGate.gapProblem(false, "做个网页")
        assertTrue("网页要指 browser_assert/open：$web", web.contains("browser_open") && web.contains("browser_assert"))
        assertTrue("要明确写出没通过机器验收", web.contains("没有通过机器验收"))

        val game = AcceptanceGate.gapProblem(false, "做个游戏")
        assertTrue("游戏要指 accept_check：$game", game.contains("accept_check"))
        assertTrue("要带 kind=game：$game", game.contains("kind=game"))

        val app = AcceptanceGate.gapProblem(false, "做个安卓 App")
        assertTrue(app.contains("kind=app"))

        // 非可判定任务：退回原来的措辞，不硬指工具
        val plain = AcceptanceGate.gapProblem(false, "解释这段代码")
        assertTrue(plain.contains("验证结果"))
        assertFalse(plain.contains("accept_check"))
        // UI 缺口但任务类型不明 → 保留旧措辞
        assertTrue(AcceptanceGate.gapProblem(true, "随便聊聊").contains("截图"))
    }

    @Test
    fun verificationInstructionTellsHowToActuallyVerify() {
        val hint = AcceptanceGate.acceptanceHint()
        listOf("browser_assert", "accept_check", "截图不算").forEach {
            assertTrue("验证指令缺少「$it」：$hint", hint.contains(it))
        }
        // 两个闸门指令都要带上这句（否则模型不知道"验收"具体怎么验）
        assertTrue(EvidenceGate.instruction().contains("accept_check"))
        assertTrue(EvidenceGate.uiInstruction().contains("browser_assert"))
    }
}
