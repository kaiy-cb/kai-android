package com.mobileagent.tools.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 抓包命令构造（端口/证书目录/代理切换/HAR/引号转义）。 */
class CaptureCommandsTest {

    @Test
    fun `start command runs mitmdump with confdir and log`() {
        val cmd = CaptureCommands.start(8080, "/sdcard/KAI/cases/x/capture/mitm", "/tmp/log.txt")
        assertTrue(cmd.contains("mitmdump --listen-port 8080"))
        assertTrue(cmd.contains("confdir='/sdcard/KAI/cases/x/capture/mitm'"))
        assertTrue(cmd.contains("> '/tmp/log.txt' 2>&1 &"))
    }

    @Test
    fun `proxy set and clear are symmetric`() {
        assertTrue(CaptureCommands.setProxy("127.0.0.1:8080").contains("settings put global http_proxy 127.0.0.1:8080"))
        assertTrue(CaptureCommands.clearProxy().contains("http_proxy :0"))
    }

    @Test
    fun `export converts flows to har`() {
        val cmd = CaptureCommands.exportHar("/tmp/flows", "/sdcard/out.har")
        assertTrue(cmd.contains("mitmdump -nr '/tmp/flows'"))
        assertTrue(cmd.contains("hardump='/sdcard/out.har'"))
    }

    @Test
    fun `quote escapes single quotes for shell flow paths`() {
        assertEquals("'a'\\''b'", CaptureCommands.quote("a'b"))
        val cmd = CaptureCommands.exportHar("x'; touch /tmp/pwn; '", "/sdcard/out.har")
        assertTrue("命令注入必须被转义", cmd.contains("x'\\''; touch /tmp/pwn; '\\''"))
        assertTrue(cmd.contains("hardump='/sdcard/out.har'"))
    }
}
