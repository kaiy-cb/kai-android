package com.mobileagent.tools

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 2026-11-19 多技能加载（用户反馈"想同时调用多个 skills"）：
 * use_skill 的 name 参数支持分隔符传多个名字。
 * 2026-11-20 用户拍板删掉"最多 3 个"的个数限制（原来的 batchError 硬顶删掉了）：
 * 一次传多少个由模型判断，正文体积成本交给上下文预算（工具结果超限会落文件，模型可按需再读）。
 * 因此本测试里的"上限"断言改为"不限个数"断言，覆盖面不减。
 *
 * SkillRepository 是重依赖无法在 JVM 测试里构造，这里锁纯函数语义；
 * 查找/拼接路径由模拟器 E2E 覆盖。
 */
class SkillToolBatchTest {

    @Test
    fun `single name parses to itself`() {
        assertEquals(listOf("frida-workflow"), SkillTool.parseSkillNames("frida-workflow"))
        assertEquals(listOf("抓包与协议还原"), SkillTool.parseSkillNames("抓包与协议还原"))
    }

    @Test
    fun `multiple names split by any separator`() {
        assertEquals(
            listOf("frida-workflow", "抓包与协议还原", "apk-triage"),
            SkillTool.parseSkillNames("frida-workflow，抓包与协议还原、apk-triage"),
        )
        assertEquals(
            listOf("a", "b"),
            SkillTool.parseSkillNames("a; b"),
        )
    }

    @Test
    fun `dedupes blanks and strips slash prefix`() {
        assertEquals(listOf("a", "b"), SkillTool.parseSkillNames("/a, , a，/b"))
        assertEquals(emptyList<String>(), SkillTool.parseSkillNames(" , ，、"))
    }

    @Test
    fun `batch count is unlimited`() {
        assertEquals(
            listOf("a", "b", "c", "d", "e", "f"),
            SkillTool.parseSkillNames("a,b,c,d,e,f"),
        )
        assertEquals(
            (1..10).map { "s$it" },
            SkillTool.parseSkillNames((1..10).joinToString(",") { "s$it" }),
        )
        // 去重仍然生效（传 12 个名字只保留 10 个唯一）
        assertEquals(
            (1..10).map { "s$it" },
            SkillTool.parseSkillNames((1..10).joinToString(",") { "s$it" } + ",s1,s2"),
        )
    }
}
