package com.mobileagent.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * 运行时按需申请权限的通知对象（用户要求：不强制开权限，用到时弹窗说明）。
 *
 * 钉死三件事：请求会留下 pending、同一轮任务同类去重、界面消费后清空。
 */
class PermissionRequestNoticeTest {

    @Before
    fun reset() {
        PermissionRequestNotice.clearForTest()
    }

    @Test
    fun request_setsPendingWithKindAndReason() {
        PermissionRequestNotice.request(PermissionKind.SCREEN_CONTROL, "这次要读取屏幕")
        val pending = PermissionRequestNotice.pending
        assertNotNull(pending)
        assertEquals(PermissionKind.SCREEN_CONTROL, pending!!.kind)
        assertEquals("这次要读取屏幕", pending.reason)
    }

    @Test
    fun sameKindIsDedupedWithinOneRun_butDifferentKindStillReports() {
        PermissionRequestNotice.beginRun()
        PermissionRequestNotice.request(PermissionKind.FILE_ACCESS, "第一次")
        PermissionRequestNotice.consume()
        // 同类第二次：本轮已提示过，不再打扰
        PermissionRequestNotice.request(PermissionKind.FILE_ACCESS, "第二次")
        assertNull("同一轮任务内同类不应重复弹窗", PermissionRequestNotice.pending)

        // 换一类权限仍然要提示
        PermissionRequestNotice.request(PermissionKind.SCREEN_CONTROL, "需要控制屏幕")
        assertEquals(PermissionKind.SCREEN_CONTROL, PermissionRequestNotice.pending?.kind)
    }

    @Test
    fun beginRun_resetsDedupeForNextTask() {
        PermissionRequestNotice.beginRun()
        PermissionRequestNotice.request(PermissionKind.FILE_ACCESS, "任务1")
        PermissionRequestNotice.consume()

        PermissionRequestNotice.beginRun()
        PermissionRequestNotice.request(PermissionKind.FILE_ACCESS, "任务2")
        assertEquals("新任务应该重新允许提示", "任务2", PermissionRequestNotice.pending?.reason)
    }

    @Test
    fun consume_clearsPending() {
        PermissionRequestNotice.request(PermissionKind.SCREEN_CONTROL, "原因")
        PermissionRequestNotice.consume()
        assertNull(PermissionRequestNotice.pending)
    }

    @Test
    fun request_isDeliveredToCollectors_forUiDialog() = runBlocking {
        PermissionRequestNotice.clearForTest()
        PermissionRequestNotice.beginRun()
        val received = CompletableDeferred<PermissionRequest>()
        val job = launch { PermissionRequestNotice.requests.collect { received.complete(it) } }
        delay(150) // 等订阅建立（replay = 0）

        PermissionRequestNotice.request(PermissionKind.FILE_ACCESS, "任务需要读取文件")
        val request = withTimeout(2_000) { received.await() }
        assertEquals(PermissionKind.FILE_ACCESS, request.kind)
        assertEquals("任务需要读取文件", request.reason)
        assertEquals(request, PermissionRequestNotice.pending)
        job.cancel()
    }
}
