package com.mobileagent.tools.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 上传前容量预判（2026-11-20 用户要求）：
 * "几百 MB 的 SO 传上去是不是太为难服务器？受不了就别分析，白浪费用户时间。"
 *
 * 规则：用「最大的单个文件」跟服务端下发的 limits.max_input_mb 比；
 * 超限时给出可执行的替代方案，而不是只丢一句"太大"。
 */
class CloudInputGuardTest {

    private fun stats(largestMb: Long, name: String = "libgame.so") = CloudInputStats(
        largestName = name,
        largestBytes = largestMb * 1024 * 1024,
        totalBytes = largestMb * 1024 * 1024,
        fileCount = 1,
    )

    @Test
    fun `rejects sample above capability limit`() {
        val reason = cloudInputRejectReason(
            capabilityId = "binary_analysis",
            capabilityName = "二进制深度逆向分析",
            maxInputMb = 120,
            stats = stats(320, "libmetasec.so"),
        )
        assertNotNull(reason)
        val text = reason!!
        assertTrue("要说明上限", text.contains("120MB"))
        assertTrue("要说明实际大小", text.contains("libmetasec.so") && text.contains("320MB"))
        assertTrue("要给替代方案", text.contains("native_analysis"))
        assertTrue("要让用户知道没有白传", text.contains("上传前"))
    }

    @Test
    fun `allows sample within limit`() {
        assertNull(
            cloudInputRejectReason("binary_analysis", "二进制深度逆向分析", 120, stats(52)),
        )
    }

    @Test
    fun `allows exactly at limit`() {
        assertNull(
            cloudInputRejectReason("binary_analysis", "二进制深度逆向分析", 120, stats(120)),
        )
    }

    @Test
    fun `no declared limit means no client side rejection`() {
        assertNull(
            cloudInputRejectReason("android_build", "Android 应用编译", null, stats(900)),
        )
    }

    @Test
    fun `suggestion is actionable per capability`() {
        assertTrue(cloudInputSuggestion("binary_analysis").contains("ghidra_mode=targeted"))
        assertTrue(cloudInputSuggestion("reverse_pipeline").contains("APK"))
        assertTrue(cloudInputSuggestion("native_analysis").contains(".so"))
        assertTrue(cloudInputSuggestion("apk_analysis").contains("APK"))
        assertTrue(cloudInputSuggestion("unknown_cap").isNotBlank())
    }

    @Test
    fun `large but allowed sample gets a heads up`() {
        val notice = cloudInputLargeNotice("二进制深度逆向分析", 120, stats(100))
        assertNotNull(notice)
        assertTrue(notice!!.contains("100MB"))
        assertNull("小样本不要提示", cloudInputLargeNotice("二进制深度逆向分析", 120, stats(10)))
        assertNull("没上限不提示", cloudInputLargeNotice("二进制深度逆向分析", null, stats(900)))
    }

    @Test
    fun `packed stats mirror packing result`() {
        val file = java.io.File("build/tmp/not-a-real-file.zip")
        val packed = PackedCloudInput(
            file = file,
            largestName = "lib/arm64-v8a/libil2cpp.so",
            largestBytes = 64L * 1024 * 1024,
            totalBytes = 65L * 1024 * 1024,
            fileCount = 3,
        )
        assertEquals("lib/arm64-v8a/libil2cpp.so", packed.stats.largestName)
        assertEquals(64L * 1024 * 1024, packed.stats.largestBytes)
        assertEquals(3, packed.stats.fileCount)
    }
}
