package com.mobileagent.skills

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 技能内容库治理守卫（2026-11-08 用户拍板）：
 * - 低价值的"流程话术类"技能已删除（不再随内容包分发）；
 * - 逆向/开发主航道新增 4 个领域技能；
 * - 这些属于**服务端内容资产**，由服务端打包下发。
 *
 * 开源版只包含 Android 客户端源码，`server/skill-content` 不在仓库内：
 * 找不到内容目录时本测试跳过（assumeTrue），而不是误报失败。
 * 自建后端并把内容目录放回仓库时，本测试会自动生效。
 */
class SkillContentCurationTest {

    private fun assetsDir(): File? = listOf(
        File("../server/skill-content/assets"),
        File("server/skill-content/assets"),
        File("../../server/skill-content/assets"),
    ).firstOrNull { it.isDirectory }

    private fun requireAssetsDir(): File {
        val dir = assetsDir()
        assumeTrue(
            "服务端技能内容不在开源仓库（server/ 未开源），跳过内容库治理检查",
            dir != null,
        )
        return dir!!
    }

    @Test
    fun `new domain skills exist with valid frontmatter`() {
        val dir = requireAssetsDir()
        listOf("frida-workflow", "apk-triage", "anti-cheat-response", "game-cheat-dev").forEach { name ->
            val file = File(dir, "$name/SKILL.md")
            assertTrue("缺少新技能：$name", file.isFile)
            val text = file.readText()
            assertTrue("$name 缺少 frontmatter name", text.contains("name: $name"))
            assertTrue("$name 缺少 description", text.contains("description:"))
            assertTrue("$name 正文太短，可能是占位", text.length > 900)
        }
    }

    @Test
    fun `low value process skills are pruned`() {
        val dir = requireAssetsDir()
        val pruned = listOf(
            "brainstorming", "code-simplifier", "codebase-design", "context-compression",
            "context-degradation", "context-optimization", "context7", "deep-interview",
            "define-goal", "executing-plans", "filesystem-context", "karpathy-guidelines",
            "ponytail", "receiving-code-review", "technical-documentation", "tutorial-research",
            "writing-plans",
        )
        pruned.forEach { name ->
            assertFalse("低价值技能应已删除：$name", File(dir, name).exists())
        }
    }

    @Test
    fun `core reverse and develop skills are kept`() {
        val dir = requireAssetsDir()
        listOf(
            "android-reverse", "game-hacking", "anti-cheat-analysis", "reverse-engineering",
            "mobile-security", "penetration-flow", "android-memory", "phone-toolchain",
            "android-native-dev", "frontend", "ui-craft",
            "fullstack-dev", "api-design", "backend-testing", "testing", "code-review",
            "verification-before-completion", "systematic-debugging", "git-workflow",
        ).forEach { name ->
            assertTrue("核心技能被误删：$name", File(dir, "$name/SKILL.md").isFile)
        }
    }
}
