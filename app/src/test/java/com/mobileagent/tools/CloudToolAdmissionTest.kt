package com.mobileagent.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云端编译开关的**工具暴露**逻辑（2026-11-09 用户要求）：
 * 关掉开关后模型不能再看到/调用 cloud_run、cloud_env，本地工具不受影响。
 */
class CloudToolAdmissionTest {

    @Test
    fun `cloud tools hidden when switch is off`() {
        assertFalse(cloudToolAdmitted("cloud_run", cloudBuildEnabled = false))
        assertFalse(cloudToolAdmitted("cloud_env", cloudBuildEnabled = false))
        // 2026-11-12 新增的会话式工作台也属于云端能力：开关关闭时同样不许暴露
        assertFalse(cloudToolAdmitted("cloud_ide", cloudBuildEnabled = false))
    }

    @Test
    fun `cloud tools visible when switch is on`() {
        assertTrue(cloudToolAdmitted("cloud_run", cloudBuildEnabled = true))
        assertTrue(cloudToolAdmitted("cloud_env", cloudBuildEnabled = true))
        assertTrue(cloudToolAdmitted("cloud_ide", cloudBuildEnabled = true))
    }

    @Test
    fun `local build tools are never affected by the switch`() {
        assertTrue(cloudToolAdmitted("android_build", cloudBuildEnabled = false))
        assertTrue(cloudToolAdmitted("apply_draft", cloudBuildEnabled = false))
        assertTrue(cloudToolAdmitted("run_shell", cloudBuildEnabled = false))
        assertTrue(cloudToolAdmitted("write_file", cloudBuildEnabled = false))
    }
}
