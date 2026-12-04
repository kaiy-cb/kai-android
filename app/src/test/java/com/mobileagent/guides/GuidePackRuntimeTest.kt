package com.mobileagent.guides

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 运行时只读视图 + 缓存规则的回归：
 * - 未加载时全部中性兜底（不阻塞、不泄露业务文案）；
 * - 安装/清空即时生效（线程可见性由 @Volatile 保证）；
 * - 版本/sha 缓存决策（什么时候刷新、收不收这次下发）。
 */
class GuidePackRuntimeTest {

    @After
    fun tearDown() {
        GuidePackRuntime.install(null)
    }

    private fun samplePack(version: Int = 5): GuidePackPayload = GuidePackPayload(
        playbooks = listOf(
            Playbook(id = "reverse-apk", title = "T", steps = listOf("s")),
            Playbook(id = "android-dev", title = "A", steps = listOf("a")),
        ),
        caseTemplate = CaseTemplate(summaryHeading = "## 云端摘要", evidenceHeading = "## 云端记录"),
        domainHints = listOf(DomainHint("逆向/游戏安全", "CLOUD-REVERSE")),
        toolHints = mapOf(
            "playbook" to mapOf("header" to "## {title}", "closing" to "END"),
            "frida_failure" to mapOf("linker" to "ADV"),
        ),
    )

    // ---------------------------------------------------------------- 运行时

    @Test
    fun `not loaded means neutral fallbacks only`() {
        GuidePackRuntime.install(null)
        assertFalse(GuidePackRuntime.isLoaded())
        assertEquals(0, GuidePackRuntime.loadedVersion())
        assertTrue(GuidePackRuntime.playbooks().isEmpty())
        assertNull(GuidePackRuntime.playbookById("reverse-apk"))
        assertNull(GuidePackRuntime.domainHint("逆向/游戏安全"))
        assertNull(GuidePackRuntime.toolHint("playbook", "header"))
        assertTrue(GuidePackRuntime.toolHints("playbook").isEmpty())
        // 报告模板：极简中性标题，不含业务文案
        val tpl = GuidePackRuntime.caseTemplate()
        assertEquals(CaseTemplate.FALLBACK.summaryHeading, tpl.summaryHeading)
        assertFalse(tpl.footer.contains("案件工作台"))
    }

    @Test
    fun `install exposes pack and clear resets`() {
        GuidePackRuntime.install(samplePack(), packVersion = 5)
        assertTrue(GuidePackRuntime.isLoaded())
        assertEquals(5, GuidePackRuntime.loadedVersion())
        assertEquals(2, GuidePackRuntime.playbooks().size)
        assertEquals("T", GuidePackRuntime.playbookById("REVERSE-APK")?.title)
        assertEquals("CLOUD-REVERSE", GuidePackRuntime.domainHint("逆向/游戏安全"))
        assertEquals("## {title}", GuidePackRuntime.toolHint("playbook", "header"))
        assertEquals("ADV", GuidePackRuntime.toolHint("frida_failure", "linker"))
        assertEquals("## 云端摘要", GuidePackRuntime.caseTemplate().summaryHeading)
        // 云端缺的字段逐项落到中性兜底
        assertEquals(CaseTemplate.FALLBACK.conclusionHeading, GuidePackRuntime.caseTemplate().conclusionHeading)

        GuidePackRuntime.install(null)
        assertFalse(GuidePackRuntime.isLoaded())
        assertNull(GuidePackRuntime.currentForTest())
    }

    // ---------------------------------------------------------------- 缓存规则

    @Test
    fun `refresh rule uses cache validity and staleness`() {
        val now = 10_000_000L
        assertTrue("没有缓存必须刷新", GuidePackCacheRules.shouldRefresh(now, 0L, hasValidCache = false, force = false))
        assertTrue("强制刷新", GuidePackCacheRules.shouldRefresh(now, now, hasValidCache = true, force = true))
        assertTrue(
            "过期的缓存要刷新",
            GuidePackCacheRules.shouldRefresh(now + GuidePackCacheRules.STALE_MS, now, hasValidCache = true, force = false),
        )
        assertFalse(
            "新鲜缓存不重复拉",
            GuidePackCacheRules.shouldRefresh(now + 60_000, now, hasValidCache = true, force = false),
        )
        assertTrue("fetchedAt 异常（0/负数）要刷新", GuidePackCacheRules.shouldRefresh(now, 0L, hasValidCache = true, force = false))
    }

    @Test
    fun `accept rule checks version and sha`() {
        val sha1 = "a".repeat(64)
        val sha2 = "b".repeat(64)
        // 无缓存 → 接受（版本必须 >= 1）
        assertTrue(GuidePackCacheRules.shouldAccept(1, sha1, 0, "", hasValidCache = false))
        assertFalse("版本 0 = 服务端停用，不能覆盖旧缓存", GuidePackCacheRules.shouldAccept(0, sha1, 3, sha2, hasValidCache = true))
        assertFalse(GuidePackCacheRules.shouldAccept(0, sha1, 0, "", hasValidCache = false))
        // sha 相同 → 跳过（省落盘）
        assertFalse(GuidePackCacheRules.shouldAccept(3, sha1, 3, sha1, hasValidCache = true))
        // 版本更高 → 接受
        assertTrue(GuidePackCacheRules.shouldAccept(4, sha2, 3, sha1, hasValidCache = true))
        // 同版本内容修正（运维没升版本）→ 接受
        assertTrue(GuidePackCacheRules.shouldAccept(3, sha2, 3, sha1, hasValidCache = true))
        // 非法 sha → 拒绝
        assertFalse(GuidePackCacheRules.shouldAccept(4, "abc", 3, sha1, hasValidCache = true))
        assertFalse(GuidePackCacheRules.shouldAccept(4, "", 3, sha1, hasValidCache = true))
    }
}
