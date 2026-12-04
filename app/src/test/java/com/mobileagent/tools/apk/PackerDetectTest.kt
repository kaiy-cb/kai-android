package com.mobileagent.tools.apk

import com.mobileagent.guides.GuidePackPayload
import com.mobileagent.guides.GuidePackRuntime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 加固特征识别 + 脱壳/重打包计划。
 *
 * 防拆包（2026-10-26）：加固特征表（技术标识）留在本机；**计划正文来自云端 Guide Pack**，
 * 未加载时只给中性短提示（不臆造流程）。
 */
class PackerDetectTest {

    @After
    fun tearDown() {
        GuidePackRuntime.install(null)
    }

    @Test
    fun `detects common packers from zip entries`() {
        assertEquals(listOf("360加固"), PackerDetect.detect(listOf("lib/arm64-v8a/libjiagu.so", "classes.dex")))
        assertEquals(listOf("腾讯乐固"), PackerDetect.detect(listOf("lib/armeabi/libshella.so")))
        val multi = PackerDetect.detect(listOf("libjiagu.so", "libsecexe.so"))
        assertTrue(multi.contains("360加固") && multi.contains("梆梆加固"))
    }

    @Test
    fun `unprotected apk has no packer`() {
        assertTrue(PackerDetect.detect(listOf("classes.dex", "AndroidManifest.xml", "lib/arm64-v8a/libapp.so")).isEmpty())
    }

    @Test
    fun `plan uses cloud template with placeholders`() {
        GuidePackRuntime.install(
            GuidePackPayload(
                toolHints = mapOf(
                    "apk_unpack_check" to mapOf(
                        "plan_packed" to "PACKED[{packers}] pkg={pkg}",
                        "plan_clean" to "CLEAN pkg={pkg}",
                    ),
                ),
            ),
            packVersion = 1,
        )
        assertEquals(
            "PACKED[360加固、梆梆加固] pkg=/sdcard/x.apk",
            PackerDetect.plan(listOf("360加固", "梆梆加固"), "/sdcard/x.apk"),
        )
        assertEquals("CLEAN pkg=com.example.app", PackerDetect.plan(emptyList(), "com.example.app"))
    }

    @Test
    fun `missing pack returns neutral short hint and no business copy`() {
        val plan = PackerDetect.plan(listOf("360加固"), "com.example.app")
        assertTrue(plan.contains("联网"))
        // 兜底里不能出现领域流程正文
        assertFalse(plan.contains("frida-dexdump"))
        assertFalse(plan.contains("apktool"))
        assertFalse(plan.contains("GET_SIGNING_CERTIFICATES"))
        assertEquals(PackerDetect.NEUTRAL_PLAN, plan)
    }
}
