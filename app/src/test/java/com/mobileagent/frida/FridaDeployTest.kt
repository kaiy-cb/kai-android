package com.mobileagent.frida

import com.mobileagent.guides.GuidePackPayload
import com.mobileagent.guides.GuidePackRuntime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Frida 部署失败分类 + 端口探测。
 *
 * 防拆包（2026-10-26）：分类标签留在本机（诊断逻辑）；**建议长文本来自云端 Guide Pack**
 * （`toolHints["frida_failure"]`），未加载时给中性短提示。
 */
class FridaDeployTest {

    @After
    fun tearDown() {
        GuidePackRuntime.install(null)
    }

    @Test
    fun `classifies linker version mismatch`() {
        val d = FridaFailure.classify("CANNOT LINK EXECUTABLE: library \"libc.so\" not found")
        assertEquals("linker/版本不匹配", d?.category)
        assertEquals("linker", d?.adviceKey)
    }

    @Test
    fun `classifies permission selinux and port busy`() {
        assertEquals("权限/SELinux", FridaFailure.classify("sh: /data/local/tmp/frida-server: Permission denied")?.category)
        assertEquals("端口被占用", FridaFailure.classify("bind: Address already in use")?.category)
    }

    @Test
    fun `classifies anti-debug spawn failure`() {
        assertEquals("spawn 失败", FridaFailure.classify("Failed to spawn: unable to find process")?.category)
        assertEquals("环境/检测", FridaFailure.classify("zygisk detected, denied")?.category)
    }

    @Test
    fun `unknown errors return null`() {
        assertNull(FridaFailure.classify("all good"))
        assertNull(FridaFailure.classify(""))
    }

    @Test
    fun `advice comes from the cloud pack and falls back to neutral`() {
        val diag = FridaFailure.classify("bind: Address already in use")!!
        // 未加载：中性短提示，不含业务文案
        assertEquals(FridaFailure.NEUTRAL_ADVICE, FridaFailure.advice(diag))
        assertFalse(FridaFailure.advice(diag).contains("ps -A"))

        GuidePackRuntime.install(
            GuidePackPayload(
                toolHints = mapOf("frida_failure" to mapOf("port_busy" to "CLOUD-PORT-ADVICE")),
            ),
            packVersion = 2,
        )
        assertEquals("CLOUD-PORT-ADVICE", FridaFailure.advice(diag))
    }

    @Test
    fun `port probe finds listening 27042 in proc net tcp`() {
        val tcp = """
              sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
               0: 00000000:69A2 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 12345
               1: 0100007F:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 12346
        """.trimIndent()
        assertTrue(PortProbe.isListening(tcp, 27042))
        assertTrue(!PortProbe.isListening(tcp, 27043))
    }

    @Test
    fun `port probe ignores non listen sockets`() {
        val tcp = "  0: 00000000:69A2 0100007F:1F90 01 00000000:00000000 00:00000000 00000000 0 0 1"
        assertTrue(!PortProbe.isListening(tcp, 27042))
    }
}
