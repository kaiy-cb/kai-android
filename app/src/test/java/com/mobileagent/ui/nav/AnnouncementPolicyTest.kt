package com.mobileagent.ui.nav

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnouncementPolicyTest {

    @Test
    fun `old version update notice is stale`() {
        assertTrue(
            AnnouncementPolicy.isStaleVersionNotice(
                title = "📢 KAI 0.1.147 版本更新",
                body = "KAI 0.1.147 更新：修复若干问题。",
                currentVersionName = "0.1.150",
            ),
        )
        assertTrue(
            AnnouncementPolicy.isStaleVersionNotice(
                title = "版本更新",
                body = "KAI 0.1.148 更新：稳定性优化。",
                currentVersionName = "0.1.150",
            ),
        )
    }

    @Test
    fun `same or newer version notice is shown`() {
        assertFalse(
            AnnouncementPolicy.isStaleVersionNotice(
                "KAI 0.1.150 版本更新",
                "更新内容",
                "0.1.150",
            ),
        )
        assertFalse(
            AnnouncementPolicy.isStaleVersionNotice(
                "KAI 0.1.151 版本更新",
                "更新内容",
                "0.1.150",
            ),
        )
    }

    @Test
    fun `non version announcements are not filtered`() {
        assertFalse(AnnouncementPolicy.isStaleVersionNotice("欢迎使用 KAI", "这是欢迎公告", "0.1.150"))
        assertFalse(AnnouncementPolicy.isStaleVersionNotice("活动通知", "KAI 0.1.100 版本回顾", "0.1.150"))
        assertFalse(AnnouncementPolicy.isStaleVersionNotice("KAI 更新", "没有版本号", "0.1.150"))
    }
}
