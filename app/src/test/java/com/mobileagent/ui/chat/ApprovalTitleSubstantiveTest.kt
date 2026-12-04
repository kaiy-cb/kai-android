package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 审批卡标题「实质命令」提取（2026-11-18 体验修正）：
 * 模型命令几乎都以 cd/echo/变量赋值开头，旧实现取第一个词 → 标题清一色「· cd」「· echo」，
 * 用户看不出风险在哪（真机密度测试实测）。锁新语义：跳过铺垫取第一个实质命令。
 */
class ApprovalTitleSubstantiveTest {

    @Test
    fun `skips filler words and assignments to show substantive command`() {
        assertEquals(
            "要在手机上运行命令 · pm",
            ApprovalTexts.title("run_shell", "cd /sdcard && pm disable com.x"),
        )
        assertEquals(
            "要在手机上运行命令 · su",
            ApprovalTexts.title("run_shell", "echo --- && su -c id"),
        )
        assertEquals(
            "要在手机上运行命令 · rm",
            ApprovalTexts.title("run_shell", "F=/sdcard/a.txt\nrm -f \"\$F\""),
        )
        assertEquals(
            "要在手机上运行命令 · cp",
            ApprovalTexts.title("run_shell", "cd /data/x && cp a b"),
        )
    }

    @Test
    fun `multiline commands find first substantive word across lines`() {
        // 多行验收链：第一行全是赋值，第二行才是命令
        assertEquals(
            "要在手机上运行命令 · grep",
            ApprovalTexts.title("run_shell", "B=84\nS=1080x1920\ngrep -q x /sdcard/f && echo PASS"),
        )
        // for 循环开头：跳过 for 后取循环体外的实质词（这里 in 后第一个词是变量——继续跳）
        val t = ApprovalTexts.title("run_shell", "for t in jadx apktool; do command -v \$t; done")
        assertEquals("要在手机上运行命令 · jadx", t)
    }

    @Test
    fun `fallback when nothing substantive`() {
        // 全是铺垫：退回基础标题（不带误导性的词）
        assertEquals(
            "要在手机上运行命令",
            ApprovalTexts.title("run_shell", "cd /sdcard && echo hi"),
        )
    }

    @Test
    fun `non shell tools unchanged`() {
        assertEquals("要写入文件", ApprovalTexts.title("write_file", "/sdcard/a.txt"))
    }
}
