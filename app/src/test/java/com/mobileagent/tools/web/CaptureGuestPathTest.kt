package com.mobileagent.tools.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 复审 P1-1：抓包脚本里的路径必须按 guest 可见路径传入，且要正确 shell 引用
 * （案件目录名可能带中文/引号；旧实现用单引号裸拼会破）。
 */
class CaptureGuestPathTest {

    @Test
    fun `start command quotes guest confdir and log path`() {
        val confdir = "/sdcard/KAI/cases/1/capture/mitm"
        val log = "/sdcard/KAI/cases/1/capture/mitmdump.log"
        val cmd = CaptureCommands.start(8080, confdir, log)
        assertTrue(cmd.contains("--set confdir=" + CaptureCommands.quote(confdir)))
        assertTrue(cmd.contains(CaptureCommands.quote(log)))
    }

    @Test
    fun `paths with a single quote are escaped not broken`() {
        val confdir = "/sdcard/KAI/cases/a'b/mitm"
        val cmd = CaptureCommands.start(8080, confdir, "/sdcard/log.txt")
        // 单引号必须变成 '\''（否则整个 --set 参数被提前闭合，脚本被注入）
        assertTrue(cmd.contains("a'\\''b"))
        assertTrue(cmd.contains("--set confdir=" + CaptureCommands.quote(confdir)))
    }

    @Test
    fun `export command quotes flow and har paths`() {
        val flow = "/sdcard/KAI/cases/1/capture/flows.mitm"
        val har = "/sdcard/KAI/cases/1/capture/out.har"
        val cmd = CaptureCommands.exportHar(flow, har)
        assertTrue(cmd.contains(CaptureCommands.quote(flow)))
        assertTrue(cmd.contains("hardump=" + CaptureCommands.quote(har)))
        assertFalse("不能出现未引用的宿主 /storage 路径", cmd.contains("/storage/emulated"))
    }
}
