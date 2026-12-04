package com.mobileagent.ui.chat

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 审批卡人话标题（2026-11-16 体验审计 P0）+ 记住规则可查看/撤销。 */
class ApprovalTextsTest {

    @Test
    fun `titles are human readable not internal tool names`() {
        assertEquals("要在手机上运行命令 · pm", ApprovalTexts.title("run_shell", "pm install -r /x.apk"))
        assertEquals("要写入文件", ApprovalTexts.title("write_file", "/sdcard/a.txt"))
        assertEquals("要读写其他应用的内存", ApprovalTexts.title("mem_ops", "write 0x1"))
        assertEquals("要重打包/修改 APK", ApprovalTexts.title("apk_repack_lab", "patch"))
        // 未映射的工具退化为「要执行操作：名字」，不能显示裸工具名给用户猜
        assertEquals("要执行操作：some_new_tool", ApprovalTexts.title("some_new_tool", "x"))
    }

    @Test
    fun `run shell title picks first command word from multiline summary`() {
        assertEquals(
            "要在手机上运行命令 · am",
            ApprovalTexts.title("run_shell", "\n  am start -n x/y\nsleep 2"),
        )
        // 空命令回退到基础标题
        assertEquals("要在手机上运行命令", ApprovalTexts.title("run_shell", "  \n"))
    }

    @Test
    fun `approval card uses human title not raw tool name`() {
        val chat = File("src/main/java/com/mobileagent/ui/chat/ChatScreen.kt").readText()
        assertTrue("审批卡标题应走 ApprovalTexts", chat.contains("ApprovalTexts.title(pending.toolName, pending.summary)"))
    }

    @Test
    fun `permission settings page lists and revokes remembered rules`() {
        val page = File("src/main/java/com/mobileagent/ui/settings/SettingsMorePages.kt").readText()
        assertTrue("权限页应列出已记住规则", page.contains("rememberedLines"))
        assertTrue("每条规则要有撤销按钮", page.contains("removeLine"))
        assertTrue("权限 API 应提供列出/删除", File("src/main/java/com/mobileagent/tools/PermissionRules.kt").readText().contains("fun removeLine"))
    }
}
