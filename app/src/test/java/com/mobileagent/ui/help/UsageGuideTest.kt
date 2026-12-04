package com.mobileagent.ui.help

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「使用说明」内容契约（2026-11-03 用户要求：只保留一份文档式介绍，不搞互动引导）。
 *
 * 单测保证：核心功能都写到了、快速开始/示例/FAQ 不缺、每条都有"是什么 + 怎么用"。
 */
class UsageGuideTest {

    private fun fullText(): String = buildString {
        append(UsageGuide.INTRO)
        UsageGuide.quickStart.forEach { appendLine(it) }
        UsageGuide.sections.forEach { section ->
            appendLine(section.title)
            appendLine(section.intro)
            section.entries.forEach { entry ->
                appendLine(entry.title + entry.what + entry.how)
            }
            section.notes.forEach { appendLine(it) }
        }
        UsageGuide.faq.forEach { appendLine(it.title + it.what + it.how) }
        UsageGuide.exampleGroups.forEach { group ->
            appendLine(group.title)
            group.examples.forEach { appendLine(it) }
        }
    }

    @Test
    fun `guide mentions every required topic`() {
        val text = fullText()
        UsageGuide.requiredTopics.forEach { topic ->
            assertTrue("使用说明缺少核心功能：$topic", text.contains(topic))
        }
    }

    @Test
    fun `guide has quick start examples and faq`() {
        assertTrue("快速开始至少 3 步", UsageGuide.quickStart.size >= 3)
        assertTrue("功能章节不能为空", UsageGuide.sections.isNotEmpty())
        assertTrue("示例任务不能为空", UsageGuide.exampleGroups.isNotEmpty())
        assertTrue("FAQ 至少 3 条", UsageGuide.faq.size >= 3)
        UsageGuide.exampleGroups.forEach { group ->
            assertTrue(group.title.isNotBlank())
            assertTrue(group.examples.isNotEmpty())
            group.examples.forEach { assertTrue(it.isNotBlank()) }
        }
    }

    @Test
    fun `every entry explains what and how`() {
        UsageGuide.sections.flatMap { it.entries }.forEach { entry ->
            assertTrue("条目缺标题", entry.title.isNotBlank())
            assertTrue("条目缺说明", entry.what.isNotBlank())
            assertTrue("条目缺怎么用", entry.how.isNotBlank())
        }
        UsageGuide.faq.forEach { item ->
            assertTrue(item.title.isNotBlank() && item.what.isNotBlank() && item.how.isNotBlank())
        }
    }
}
