package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 输入框 `/技能` 命令解析与重写（2026-11-20 用户要求：加号 → 技能 改成圆圈多选、可叠加）。
 *
 * 锁死三件事：① 多技能写法（空格/逗号）都能解析；② 正文不能被吃掉（回填输入框用）；
 * ③ 「再次打开多选器继续追加」不会覆盖已选，上限 3 个。
 */
class SkillInvocationTest {

    @Test
    fun `single skill`() {
        assertEquals(listOf("frida-workflow"), SkillInvocation.parseNames("/frida-workflow"))
    }

    @Test
    fun `multiple skills separated by space`() {
        assertEquals(
            listOf("frida-workflow", "apk-triage"),
            SkillInvocation.parseNames("/frida-workflow /apk-triage"),
        )
    }

    @Test
    fun `multiple skills with trailing natural language`() {
        assertEquals(
            listOf("frida-workflow", "apk-triage"),
            SkillInvocation.parseNames("/frida-workflow /apk-triage 帮我看看这个游戏的外挂怎么做"),
        )
    }

    @Test
    fun `comma separated after single slash`() {
        assertEquals(
            listOf("python", "testing"),
            SkillInvocation.parseNames("/python,testing 写一个带测试的模块"),
        )
        assertEquals(listOf("python", "testing"), SkillInvocation.parseNames("/python，testing"))
    }

    @Test
    fun `unlimited count and dedupe`() {
        // 2026-11-20 用户拍板删掉个数上限
        assertEquals(listOf("a", "b", "c", "d", "e"), SkillInvocation.parseNames("/a /b /c /d /e"))
        assertEquals(listOf("python"), SkillInvocation.parseNames("/python /python"))
    }

    @Test
    fun `plain chat and bare slash are not skill commands`() {
        assertTrue(SkillInvocation.parseNames("帮我看一下这个 APK").isEmpty())
        assertTrue(SkillInvocation.parseNames("/").isEmpty())
        assertTrue(SkillInvocation.parseNames("/ 帮我分析").isEmpty())
        assertTrue(SkillInvocation.parseNames(null).isEmpty())
        assertTrue(SkillInvocation.parseNames("").isEmpty())
    }

    // ---------- 正文保留 / 回填（输入框多选器用） ----------

    @Test
    fun `parse keeps the body after command area`() {
        val parsed = SkillInvocation.parse("/python /testing 帮我写一个带测试的模块")
        assertEquals(listOf("python", "testing"), parsed.names)
        assertEquals("帮我写一个带测试的模块", parsed.rest)
        // 没有命令区时：正文原样
        assertEquals("帮我写代码", SkillInvocation.parse("帮我写代码").rest)
    }

    @Test
    fun `applySelection rewrites only the prefix`() {
        // 已有命令区：替换成新选择，正文保留
        assertEquals(
            "/python /testing 写一个模块",
            SkillInvocation.applySelection("/python 写一个模块", listOf("python", "testing")),
        )
        // 没有命令区：直接把选择放到开头
        assertEquals(
            "/python /testing 写一个模块",
            SkillInvocation.applySelection("写一个模块", listOf("python", "testing")),
        )
        // 清空选择：只去掉前缀
        assertEquals("写一个模块", SkillInvocation.applySelection("/python 写一个模块", emptyList()))
        // 空输入：给出可直接继续输入的前缀
        assertEquals("/python ", SkillInvocation.applySelection("", listOf("python")))
        // 去重（不限制个数）
        assertEquals(
            "/a /b /c /d 正文",
            SkillInvocation.applySelection("正文", listOf("a", "b", "a", "c", "d")),
        )
    }

    @Test
    fun `skill names with spaces round trip via encoding`() {
        assertEquals("APK%20静态侦查", SkillInvocation.encodeName("APK 静态侦查"))
        val text = SkillInvocation.applySelection("", listOf("APK 静态侦查", "android-reverse"))
        assertEquals("/APK%20静态侦查 /android-reverse ", text)
        assertEquals(listOf("APK 静态侦查", "android-reverse"), SkillInvocation.parseNames(text))
    }

    @Test
    fun `toggle appends removes and respects max`() {
        // 追加：第二次打开多选器继续选，不能把前面已选的顶掉
        assertEquals(
            listOf("python", "testing"),
            SkillInvocation.toggle(listOf("python"), "testing"),
        )
        // 再点一次：取消
        assertEquals(
            listOf("python"),
            SkillInvocation.toggle(listOf("python", "testing"), "testing"),
        )
        // 不限个数：继续追加
        assertEquals(
            listOf("a", "b", "c", "d"),
            SkillInvocation.toggle(listOf("a", "b", "c"), "d"),
        )
        // 大小写/前缀容错：点已选中的同一个（大小写不同、带 /）视为取消
        assertEquals(emptyList<String>(), SkillInvocation.toggle(listOf("Python"), "/python"))
    }
}
