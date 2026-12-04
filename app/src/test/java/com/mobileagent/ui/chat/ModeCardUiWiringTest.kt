package com.mobileagent.ui.chat

import com.mobileagent.agent.AgentLevel
import com.mobileagent.agent.AgentLevels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 无档位化接线守卫（2026-11-15 用户拍板：用户侧不再选择执行档位）。
 *
 * 旧守卫（2026-11-07）：卡片面板 + 逆向免责弹窗——已随 `ExecutionModeCards` 整体移除。
 * 新守卫：选择入口必须删干净、只读展示必须在、档位解析必须恒自动。
 */
class ModeCardUiWiringTest {

    private fun chatScreenSource(): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/ui/chat/ChatScreen.kt"),
            File("app/src/main/java/com/mobileagent/ui/chat/ChatScreen.kt"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 ChatScreen.kt（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }

    @Test
    fun `mode picker is removed from model sheet`() {
        val src = chatScreenSource()
        assertFalse("旧卡片选择面板函数必须整体移除", src.contains("private fun ExecutionModeCards"))
        assertFalse("旧卡片选择面板调用必须移除", src.contains("ExecutionModeCards(level ="))
        assertFalse("逆向免责弹窗必须移除（无档位选择即无免责流程）", src.contains("逆向模式使用须知"))
        assertFalse("档位选择回调必须删除", src.contains("onPickAgentLevel"))
        assertFalse("会员档位解锁参数必须删除", src.contains("expertModesUnlocked = expertModesUnlocked"))
    }

    @Test
    fun `no tier UI remains anywhere in chat screen`() {
        val src = chatScreenSource()
        // 2026-11-15 用户拍板：档位概念从用户界面彻底消失（不只是选择入口，展示也不留）。
        assertFalse("运行档位细条必须删除", src.contains("本轮 · ") || src.contains("下轮 · "))
        assertFalse("执行模式菜单项必须删除", src.contains("执行模式："))
        assertFalse("面板只读执行深度行必须删除", src.contains("本轮执行深度："))
        assertFalse("档位强调色函数必须删除", src.contains("agentLevelAccent"))
    }

    @Test
    fun `conversation level resolution is always auto`() {
        // 旧话题存过的档位（reverse/develop/fast…）一律按自动走：不再有"话题记住档位"的语义。
        assertEquals(AgentLevel.AUTO, AgentLevels.resolveForConversation("reverse", AgentLevel.DAILY))
        assertEquals(AgentLevel.AUTO, AgentLevels.resolveForConversation("fast", AgentLevel.AUTO))
        assertEquals(AgentLevel.AUTO, AgentLevels.resolveForConversation(null, AgentLevel.DEVELOP))
        assertEquals(AgentLevel.AUTO, AgentLevels.resolveForConversation("", AgentLevel.REVERSE))
    }
}
