package com.mobileagent.util

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * F2-4（2026-11-04）：多会话后台完成时，「任务完成」通知不能互相覆盖。
 *
 * 旧实现所有会话共用固定 id [AgentNotifications.ID_DONE]，后完成的会话会把前一条整个顶掉
 * （用户只看到最后一个完成）。现在按会话 tag 隔离：每个会话一条，同一会话再完成才覆盖自己。
 *
 * 这里用 Robolectric 走真实的 NotificationManager（不是假实现），断言系统里真的留下几条通知。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], manifest = Config.NONE)
class AgentNotificationsDoneTest {

    private val context = RuntimeEnvironment.getApplication()
    private val nm = context.getSystemService(NotificationManager::class.java)

    private fun activeByTag() = nm.activeNotifications.associateBy { it.tag }

    private fun doneText(tag: String): String? =
        activeByTag()[tag]?.notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    @Test
    fun `completions from two conversations keep two independent notices`() {
        AgentNotifications.notifyDone(context, 11L, "对话A", "结果A")
        AgentNotifications.notifyDone(context, 22L, "对话B", "结果B")

        val tagA = AgentNotifications.doneTag(11L)
        val tagB = AgentNotifications.doneTag(22L)
        val active = activeByTag()
        assertEquals("两个会话应各留一条完成通知", 2, active.size)
        assertEquals(AgentNotifications.ID_DONE, active[tagA]?.id)
        assertEquals(AgentNotifications.ID_DONE, active[tagB]?.id)
        assertTrue("A 的文案不能丢", doneText(tagA)?.contains("对话A") == true)
        assertTrue("B 的文案不能丢", doneText(tagB)?.contains("对话B") == true)
    }

    @Test
    fun `same conversation completing twice only updates its own notice`() {
        AgentNotifications.notifyDone(context, 11L, "对话A", "第一次")
        AgentNotifications.notifyDone(context, 22L, "对话B", "结果B")
        AgentNotifications.notifyDone(context, 11L, "对话A", "第二次")

        val active = activeByTag()
        assertEquals("同一会话再次完成只更新自己，不新增", 2, active.size)
        assertTrue(
            "同会话应显示最新一条",
            doneText(AgentNotifications.doneTag(11L))?.contains("第二次") == true,
        )
    }

    @Test
    fun `cancelDone removes only that conversation notice`() {
        AgentNotifications.notifyDone(context, 11L, "对话A", "结果A")
        AgentNotifications.notifyDone(context, 22L, "对话B", "结果B")

        AgentNotifications.cancelDone(context, 11L)

        val active = activeByTag()
        assertNull("点进 A 后 A 的通知应消失", active[AgentNotifications.doneTag(11L)])
        assertNotNull("B 未查看，通知必须保留", active[AgentNotifications.doneTag(22L)])
        assertEquals(1, active.size)
    }
}
