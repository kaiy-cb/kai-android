package com.mobileagent.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 包名校验：用于把包名拼进 root shell 之前的安全检查。 */
class PackageNamesTest {

    @Test
    fun validPackageNames() {
        listOf(
            "com.example.app",
            "com.KAI.ai",
            "a.b_c.d1",
            "com.android.systemui",
        ).forEach { assertTrue("应允许：$it", PackageNames.isSafe(it)) }
    }

    @Test
    fun shellMetacharactersAreRejected() {
        listOf(
            "com.x; rm -rf /",
            "com.x && reboot",
            "com.x || reboot",
            "com.x|sh",
            "com.x$(id)",
            "com.x`id`",
            "com.x\nreboot",
            "com.x y",
            "'com.x'",
            "com.x/../../data",
        ).forEach { assertFalse("必须拒绝：$it", PackageNames.isSafe(it)) }
    }

    @Test
    fun singleSegmentOrEmptyIsRejected() {
        assertFalse(PackageNames.isSafe("settings"))
        assertFalse(PackageNames.isSafe("com"))
        assertFalse(PackageNames.isSafe(""))
        assertFalse(PackageNames.isSafe(null))
    }
}
