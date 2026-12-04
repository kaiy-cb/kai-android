package com.mobileagent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用户权限规则表。
 *
 * 核心痛点：点"允许"只管这一次，下次同样的命令还要再点 —— 点多了人就麻木，
 * 麻木之后真正危险那条也照点，防护等于没有。
 *
 * 判定顺序（不能反）：**deny → ask → allow → 交给风险表**。
 */
class PermissionRulesTest {

    private fun rules(text: String) = PermissionRules.parse(text).rules

    @Test
    fun parsesBasicRules() {
        val p = PermissionRules.parse(
            """
            # 注释行要忽略
            allow run_shell pm list *
            deny  run_shell pm disable *
            allow download_file domain:github.com
            """.trimIndent(),
        )
        assertEquals(3, p.rules.size)
        assertTrue("注释行不该被当成坏行", p.badLines.isEmpty())
        assertEquals(PermissionRules.Action.ALLOW, p.rules[0].action)
        assertEquals("run_shell", p.rules[0].tool)
        assertEquals("pm list *", p.rules[0].pattern)
    }

    @Test
    fun badLinesAreReportedNotSilentlyDropped() {
        // 写错了必须告诉用户，不能静默忽略（否则他以为规则生效了，其实没有）
        // 三行**都不合法**：① 缺模式 ② 不是规则 ③ 动作名不认（"maybe"）
        val p = PermissionRules.parse("allow run_shell\n这不是规则\nmaybe run_shell ls")
        assertEquals("一条有效规则都没有", 0, p.rules.size)
        assertEquals("三行都要报出来，不能静默丢", 3, p.badLines.size)
    }

    @Test
    fun denyBeatsAllow() {
        // ★ 最重要的一条：deny 优先于 allow。
        // 反过来的话，一条宽泛的 allow 会悄悄打开危险入口。
        val r = rules(
            """
            allow run_shell *
            deny run_shell pm disable *
            """.trimIndent(),
        )
        val d = PermissionRules.decide(r, "run_shell", "pm disable com.topjohnwu.magisk")
        assertEquals(PermissionRules.Action.DENY, d.action)
    }

    @Test
    fun askBeatsAllow() {
        // 用户明确要求"这类每次都问"，不能被 allow 吞掉
        val r = rules(
            """
            allow run_shell rm *
            ask run_shell rm -rf *
            """.trimIndent(),
        )
        assertEquals(PermissionRules.Action.ASK, PermissionRules.decide(r, "run_shell", "rm -rf /sdcard/x").action)
    }

    @Test
    fun noRuleMeansAskSoRiskTableStillDecides() {
        val d = PermissionRules.decide(emptyList(), "run_shell", "ls")
        assertEquals(PermissionRules.Action.ASK, d.action)
        assertNull("没有命中任何规则时不该有 rule", d.rule)
    }

    @Test
    fun commandPrefixMatchingWorks() {
        val r = rules("allow run_shell pm list *")
        assertEquals(PermissionRules.Action.ALLOW, PermissionRules.decide(r, "run_shell", "pm list packages").action)
        assertEquals(PermissionRules.Action.ALLOW, PermissionRules.decide(r, "run_shell", "pm list packages -3").action)
        // 但别的前缀不能命中
        assertEquals(PermissionRules.Action.ASK, PermissionRules.decide(r, "run_shell", "pm disable x").action)
        assertEquals(PermissionRules.Action.ASK, PermissionRules.decide(r, "run_shell", "pm listx").action)
    }

    @Test
    fun toolNameIsMatched() {
        val r = rules("allow run_shell ls *")
        assertEquals(PermissionRules.Action.ALLOW, PermissionRules.decide(r, "run_shell", "ls -la").action)
        // 别的工具不该被这条规则放行
        assertEquals(PermissionRules.Action.ASK, PermissionRules.decide(r, "write_file", "ls -la").action)
    }

    @Test
    fun starToolMatchesEverything() {
        val r = rules("deny * *")
        assertEquals(PermissionRules.Action.DENY, PermissionRules.decide(r, "run_shell", "ls").action)
        assertEquals(PermissionRules.Action.DENY, PermissionRules.decide(r, "tap", "x=1").action)
    }

    @Test
    fun domainRulesMatchExactlyNotBySuffix() {
        val r = rules("allow download_file domain:github.com")
        // 精确匹配
        assertEquals(
            PermissionRules.Action.ALLOW,
            PermissionRules.decide(r, "download_file", "https://github.com/a/b.zip").action,
        )
        // ★ 关键安全点：evil-github.com **不能**匹配 github.com
        assertEquals(
            PermissionRules.Action.ASK,
            PermissionRules.decide(r, "download_file", "https://evil-github.com/a.zip").action,
        )
        assertEquals(
            PermissionRules.Action.ASK,
            PermissionRules.decide(r, "download_file", "https://github.com.evil.net/a.zip").action,
        )
    }

    @Test
    fun domainWildcardMatchesSubdomainsOnly() {
        val r = rules("allow download_file domain:*.example.com")
        assertEquals(
            PermissionRules.Action.ALLOW,
            PermissionRules.decide(r, "download_file", "https://cdn.example.com/a.zip").action,
        )
        assertEquals(
            PermissionRules.Action.ALLOW,
            PermissionRules.decide(r, "download_file", "https://example.com/a.zip").action,
        )
        assertEquals(
            PermissionRules.Action.ASK,
            PermissionRules.decide(r, "download_file", "https://notexample.com/a.zip").action,
        )
    }

    @Test
    fun suggestsSensiblePatternForCommands() {
        // 弹窗上"以后这类不再问"用它生成模式：要抓住"这一类"，而不是整条命令
        assertEquals("pm list *", PermissionRules.suggestPattern("run_shell", "pm list packages -3"))
        assertEquals("ls *", PermissionRules.suggestPattern("run_shell", "ls -la /sdcard"))
        // 选项不该混进模式（-la 不是"这一类"的特征）
        assertTrue(PermissionRules.suggestPattern("run_shell", "ls -la /sdcard").startsWith("ls"))
    }

    @Test
    fun suggestsInterpreterPatternForInterpreterCommands() {
        // 2026-11-17 解释器感知：解释器命令/链按解释器建议（用户心智里的"这一类"
        // 是"用 python3 跑脚本"），而不是取前两个词得出 `cd /sdcard *`——换个目录、
        // 换种拼接就失效，等于没记住（真机一个任务连问 4 次的根因）。
        assertEquals(
            "python3 *",
            PermissionRules.suggestPattern(
                "run_shell",
                "cd /sdcard/Download && python3 - <<'EOF'\nimport re\nEOF",
            ),
        )
        assertEquals("python3 *", PermissionRules.suggestPattern("run_shell", "python3 script.py"))
        assertEquals("node *", PermissionRules.suggestPattern("run_shell", "node -e \"console.log(1)\""))
    }

    @Test
    fun suggestsPatternFromSubstantiveSegmentOfChain() {
        // 2026-11-17 链式取实质段：第一段几乎总是 cd，用它生成规则（`cd /storage *`）
        // 只放行导航段，链里的实质命令（sed 写入）每条照问。跳过 cd 段取实质段。
        assertEquals("ls *", PermissionRules.suggestPattern("run_shell", "cd /sdcard && ls -l"))
        assertEquals(
            "sed *",
            PermissionRules.suggestPattern("run_shell", "cd /data/x && sed 's/a/b/' f > g"),
        )
        // 全是 cd 段的链：退回对整条取词（cd /sdcard）
        assertEquals("cd /sdcard *", PermissionRules.suggestPattern("run_shell", "cd /sdcard"))
    }

    @Test
    fun suggestsDomainForDownloads() {
        assertEquals(
            "domain:github.com",
            PermissionRules.suggestPattern("download_file", "https://github.com/a/b.zip"),
        )
    }

    @Test
    fun actionAliasesInChineseWork() {
        val r = rules("允许 run_shell ls *\n禁止 run_shell rm *")
        assertEquals(PermissionRules.Action.ALLOW, r[0].action)
        assertEquals(PermissionRules.Action.DENY, r[1].action)
    }
}
