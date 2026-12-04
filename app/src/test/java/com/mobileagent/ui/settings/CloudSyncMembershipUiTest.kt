package com.mobileagent.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「数据与同步」页的会员门禁 UI 状态映射（纯逻辑，JVM 可单测）。
 *
 * 页面渲染不用再测像素：这里锁住"非会员长什么样/能不能点"的语义即可。
 */
class CloudSyncMembershipUiTest {

    @Test
    fun `non member sees lock card with actionable texts`() {
        val view = CloudSyncMembershipUi.lockView(entitled = false)
        assertTrue(view.locked)
        assertEquals("云同步是会员功能", view.title)
        assertTrue("要说明不会上传数据", view.desc.contains("不会上传"))
        assertTrue("提示要能引导开通", view.hint.contains("开通会员"))
        assertEquals("去开通", CloudSyncMembershipUi.OPEN_MEMBERSHIP)
    }

    @Test
    fun `member sees no lock`() {
        val view = CloudSyncMembershipUi.lockView(entitled = true)
        assertFalse(view.locked)
        assertTrue(view.title.isEmpty())
        assertTrue(view.desc.isEmpty())
        assertTrue(view.hint.isEmpty())
    }

    @Test
    fun `non member can turn switches off but never on`() {
        assertFalse(
            "非会员不能打开任何云同步开关",
            CloudSyncMembershipUi.shouldAllowToggle(entitled = false, enabling = true),
        )
        assertTrue(
            "非会员要能关闭历史遗留的开关（清理旧状态）",
            CloudSyncMembershipUi.shouldAllowToggle(entitled = false, enabling = false),
        )
        assertTrue(CloudSyncMembershipUi.shouldAllowToggle(entitled = true, enabling = true))
        assertTrue(CloudSyncMembershipUi.shouldAllowToggle(entitled = true, enabling = false))
    }

    @Test
    fun `manual sync requires member any category and idle`() {
        assertTrue(CloudSyncMembershipUi.canStartManualSync(entitled = true, anyCategory = true, busy = false))
        assertFalse(
            "非会员：立即同步不可点",
            CloudSyncMembershipUi.canStartManualSync(entitled = false, anyCategory = true, busy = false),
        )
        assertFalse(
            "没开任何类别：不可点",
            CloudSyncMembershipUi.canStartManualSync(entitled = true, anyCategory = false, busy = false),
        )
        assertFalse(
            "正在同步：不可重复点",
            CloudSyncMembershipUi.canStartManualSync(entitled = true, anyCategory = true, busy = true),
        )
    }
}
