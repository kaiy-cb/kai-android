package com.mobileagent

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 出厂内容体检：这个 App 是给别人用的，任何只对某台机器成立的东西都不能进包。
 *
 * 真实踩过的坑：提示词里写过「没有 apt / 没有 ~」，内置技能里带过个人工程路径，
 * 技能里写过「本机曾实测 clang 21.1.8」。这些会让别人的 Agent 做出错误判断，用测试钉死。
 */
class ShippedContentAuditTest {

    private val srcMain = File("src/main")

    @Test
    fun noPersonalPathsOrIdentifiersInShippedFiles() {
        // 只查"绝不可能是通用内容"的东西：
        // - D:\ 盘路径：出厂文件里永远不该出现（真实事故：imgui 技能里写了某人的工程路径）；
        // - C:\ 故意**不查**：逆向技能里的 `C:\Windows\System32\...`、Tesseract 路径是代码示例，
        //   提示词里还有一条"把电脑路径映射到手机目录"的规则，都是合理的。
        val bad = listOf(
            "D:" + chr(92) + chr(92),
            "qxjni", "ue-sdk", "apocalua", "an0ym",
        )
        val hits = ArrayList<String>()
        walk(srcMain).filter { it.extension in setOf("kt", "md", "json", "yaml", "xml") }.forEach { f ->
            val text = runCatching { f.readText() }.getOrDefault("")
            bad.forEach { token -> if (text.contains(token)) hits.add(f.path + " 含 " + token) }
        }
        assertTrue("出厂文件里不该有个人路径/标识：" + hits.joinToString(" | "), hits.isEmpty())
    }

    @Test
    fun noDeviceSpecificClaims() {
        // 出厂文案里不允许出现"某台机器的实测结论"这类个人化表述（具体机型已从仓库脱敏）。
        val bad = listOf("本机曾实测", "我这台手机")
        val hits = ArrayList<String>()
        walk(srcMain).filter { it.extension in setOf("kt", "md") }.forEach { f ->
            val text = runCatching { f.readText() }.getOrDefault("")
            bad.forEach { token -> if (text.contains(token)) hits.add(f.path + " 含 " + token) }
        }
        assertTrue("不该把某台机器的实测结论写出厂：" + hits.joinToString(" | "), hits.isEmpty())
    }

    @Test
    fun promptBodyIsNotShippedInApk() {
        // 开源版口径：没有云端完整规则时只注入「最小系统提示」（环境事实 + 几条注意事项），
        // 不内置完整商业规则正文；完整规则仍只从云端下发。
        val prompt = com.mobileagent.agent.SystemPrompt.build(deviceInfo = "test-device")
        assertTrue("最小提示不应为空（否则单机不可用）", prompt.isNotEmpty())
        assertTrue("不应内置完整规则正文（应远小于云端包）", prompt.length < 3000)
    }

    private fun walk(dir: File): List<File> =
        dir.listFiles()
            // .mimosa 是安全扫描工具自己的状态目录（git 已忽略），里面存的是本机绝对路径，
            // 不属于出厂内容；不排除会误判成「个人路径进包」。
            ?.filterNot { it.name == ".mimosa" }
            ?.flatMap { if (it.isDirectory) walk(it) else listOf(it) }
            ?: emptyList()

    private fun chr(code: Int): Char = code.toChar()
}
