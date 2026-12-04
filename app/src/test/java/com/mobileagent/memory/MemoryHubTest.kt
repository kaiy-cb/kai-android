package com.mobileagent.memory

import com.mobileagent.experience.Experience
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 记忆中心（合并 + 检索）的单测。
 *
 * 锁的是这次改造要解决的两个真实问题：
 * 1. 三处记忆写重复内容时不能重复占上下文；
 * 2. 记忆多了以后，注入的应该是**跟本轮任务相关**的条目，而不是"文件开头几条"。
 */
class MemoryHubTest {

    private val experience = Experience(
        preferences = listOf("回答用中文", "下载文件放到 Download/KAI"),
        corrections = listOf("不要再给前端项目加 Node 依赖"),
    )

    private val longTerm = """
        # KAI 长期记忆

        - 2026-11-01：用户主力机是 TestDevice
        - 2026-11-02：回答用中文！
        - 2026-11-03：做逆向任务先只读取证
    """.trimIndent()

    @Test
    fun `三处记忆合并成一个列表且带来源`() {
        val entries = MemoryHub.merge(experience, longTerm)
        // 偏好 2 + 纠正 1 + 长期 3，其中「回答用中文」与长期记忆里那条重复 → 合并后 5 条
        assertEquals(5, entries.size)
        assertEquals(MemoryHub.SOURCE_CORRECTION, entries.first().source)
        assertTrue(entries.any { it.source == MemoryHub.SOURCE_PREFERENCE && it.text == "回答用中文" })
        assertTrue(entries.any { it.source == MemoryHub.SOURCE_LONGTERM })
    }

    @Test
    fun `跨来源重复条目只保留一条且优先纠正_偏好`() {
        // "回答用中文" 在偏好和长期记忆里各有一份（长期那条带日期和感叹号）
        val entries = MemoryHub.merge(experience, longTerm)
        val same = entries.filter { it.text.replace("！", "").startsWith("回答用中文") }
        assertEquals("重复内容只应保留一条", 1, same.size)
        assertEquals("应保留偏好来源（优先级高于长期）", MemoryHub.SOURCE_PREFERENCE, same.first().source)
    }

    @Test
    fun `合并时空值与空行被忽略`() {
        val entries = MemoryHub.merge(Experience(preferences = listOf("", "  "), corrections = listOf("  ")), null)
        assertTrue(entries.isEmpty())
    }

    @Test
    fun `检索按任务词排序_相关条目排在前面`() {
        val entries = MemoryHub.merge(experience, longTerm)
        val picked = MemoryHub.retrieve(entries, "帮我做个逆向分析，先看这个 so 文件", budgetChars = 10_000)
        // 与"逆向"相关的长期记忆应该在结果里，且位于前面部分
        val idx = picked.indexOfFirst { it.text.contains("逆向") }
        assertTrue("相关条目必须被选中", idx >= 0)
        val idxUnrelated = picked.indexOfFirst { it.text.contains("TestDevice") }
        assertTrue("相关条目应排在不相关的前面（idx=$idx vs $idxUnrelated）", idx < idxUnrelated)
    }

    @Test
    fun `检索不会因为预算小就完全丢弃记忆`() {
        val entries = MemoryHub.merge(experience, longTerm)
        val picked = MemoryHub.retrieve(entries, "", budgetChars = 60)
        assertTrue("预算再小也要留几条常驻记忆", picked.isNotEmpty())
    }

    @Test
    fun `检索结果不超出预算`() {
        val many = (1..60).map { "这是一条比较长的记忆内容编号$it，用来测试预算裁剪是否生效" }
        val entries = MemoryHub.merge(Experience(preferences = many), null)
        val picked = MemoryHub.retrieve(entries, "编号 3", budgetChars = 500)
        val chars = picked.sumOf { it.text.length + 8 }
        assertTrue("总字符 $chars 不得超过预算 500", chars <= 500)
    }

    @Test
    fun `任务词提取支持中文滑窗与英文单词`() {
        val tokens = MemoryHub.tokensOf("帮我 build 一个 apk 并下载文件")
        assertTrue(tokens.contains("下载"))
        assertTrue(tokens.contains("文件"))
        assertTrue(tokens.contains("build"))
        assertTrue(tokens.contains("apk"))
        assertTrue("过短文本不产词", MemoryHub.tokensOf("好").isEmpty())
    }

    @Test
    fun `检索词为空时仍返回最近若干条`() {
        val entries = MemoryHub.merge(experience, longTerm)
        val picked = MemoryHub.retrieve(entries, "", budgetChars = 10_000)
        assertEquals("没有任务词时应全部注入（在预算内）", entries.size, picked.size)
    }

    @Test
    fun `还原成注入格式保持原有两段结构`() {
        val entries = MemoryHub.merge(experience, longTerm)
        val exp = MemoryHub.asExperience(entries)
        assertEquals(2, exp.preferences.size)
        assertEquals(1, exp.corrections.size)
        assertNotNull(exp.render())

        val longText = MemoryHub.asLongTermText(entries)
        assertNotNull(longText)
        assertTrue(longText!!.contains("TestDevice"))
        assertFalse("长期文本里不该混入偏好条目", longText.contains("下载文件放到 Download/KAI"))
    }

    @Test
    fun `界面搜索空查询返回全部_有查询按相关度过滤`() {
        val entries = MemoryHub.merge(experience, longTerm)
        assertEquals(entries.size, MemoryHub.search(entries, "").size)
        val hits = MemoryHub.search(entries, "逆向")
        assertTrue(hits.isNotEmpty())
        assertTrue(hits.all { it.text.contains("逆向") || it.text.contains("取证") })
        assertTrue("无匹配时应为空", MemoryHub.search(entries, "量子力学").isEmpty())
    }

    @Test
    fun `逐条删除按来源定位`() {
        val entries = MemoryHub.merge(experience, longTerm)
        val long = entries.first { it.source == MemoryHub.SOURCE_LONGTERM }
        val afterRemove = com.mobileagent.memory.MemoryFormat.removeEntry(longTerm, long.text)
        assertFalse(afterRemove.contains(long.text.substringAfter('：')))
        assertNull(MemoryHub.asLongTermText(emptyList()))
    }
}
