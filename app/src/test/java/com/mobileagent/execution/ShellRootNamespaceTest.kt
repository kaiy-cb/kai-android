package com.mobileagent.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 2026-11-10 真机：`su -c` 继承 App 自己的 mount namespace，root 也看不到 /data 下其他目录；
 * 模型把这一限制如实告诉了用户（「root 在隔离命名空间」）→ 用户质疑。
 * 修法：root 通道优先全局挂载命名空间（Magisk `su -mm` → `nsenter` 进 init），
 * 仅在前两者不可用时回退普通 `su -c`；用户命令进 nsenter 前做单引号转义。
 */
class ShellRootNamespaceTest {

    @Test
    fun `shellQuote escapes single quotes`() {
        assertEquals("'id -u'", shellQuote("id -u"))
        assertEquals("'a'\\''b'", shellQuote("a'b"))
    }

    @Test
    fun `root channel prefers global mount namespace`() {
        val src = listOf(
            File("src/main/java/com/mobileagent/execution/ShellExecutor.kt"),
            File("app/src/main/java/com/mobileagent/execution/ShellExecutor.kt"),
        ).firstOrNull { it.isFile }
        assertTrue("找不到 ShellExecutor.kt（工作目录不对？）", src != null)
        val text = src!!.readText()
        assertTrue("Magisk 必须优先 su -mm", text.contains("\"su\", \"-mm\", \"-c\""))
        assertTrue("无 -mm 时必须用 nsenter 进全局命名空间", text.contains("nsenter -t 1 -m"))
        assertTrue("必须保留普通 su -c 回退", text.contains("else -> listOf(\"su\", \"-c\", tagged)"))
    }
}
