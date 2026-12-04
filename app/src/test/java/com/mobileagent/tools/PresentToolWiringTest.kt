package com.mobileagent.tools

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 交付登记校验回归（2026-11-08）：
 * write_file 走 root 兜底时文件存在但 App 不可读；present 不能因此把真实交付误判为"不存在"。
 * 允许条件 = 可读，或（是普通文件且大小 > 0）。
 */
class PresentToolWiringTest {

    @Test
    fun `present accepts root written files by existence and size`() {
        val src = listOf(
            File("src/main/java/com/mobileagent/tools/PresentTool.kt"),
            File("app/src/main/java/com/mobileagent/tools/PresentTool.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("找不到 PresentTool.kt")
        assertTrue("必须先确认是普通文件", src.contains("if (!canonical.isFile) return null"))
        assertTrue(
            "不可读文件只有 0 字节时才拒绝（允许 root 写入的真实交付）",
            src.contains("if (!canonical.canRead() && canonical.length() <= 0) return null"),
        )
    }
}
