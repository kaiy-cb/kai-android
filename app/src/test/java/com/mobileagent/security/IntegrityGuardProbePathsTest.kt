package com.mobileagent.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 正则回归：Frida 探针路径必须拼出目标用户常备的真实落点。
 *
 * 背景：release dex 里不能出现该工具名（`tools/audit_release.ps1` 硬失败项），
 * 所以二进制名在运行时拼接；这里锁住拼接结果等价于历史字面量。
 */
class IntegrityGuardProbePathsTest {

    @Test
    fun fridaProbePathsBuildRealToolLocations() {
        val paths = IntegrityGuard.fridaProbePaths()
        assertEquals(3, paths.size)
        assertEquals("/data/local/tmp/frida-server", paths[0])
        assertTrue(paths.all { it.startsWith("/data/local/tmp/") })
        assertEquals("路径不能重复", paths.size, paths.distinct().size)
    }
}
