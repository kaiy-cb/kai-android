package com.mobileagent.execution

import java.lang.reflect.InvocationTargetException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 官方跨应用嵌入 POC 的**纯逻辑**测试（JVM，不依赖 Android 运行时）。
 *
 * 锁住四件事：
 * 1) 状态机迁移（重复 start → ALREADY_RUNNING；stop 幂等；失败后可重试）；
 * 2) 错误分类（权限拒绝 / 隐藏 API / 目标不允许嵌入 / 容器未挂载 / 超时）；
 * 3) 能力判定（SDK<33 / 宿主类缺失 / 可用）；
 * 4) debug 参数解析与包名校验（`embedded_test` 的真机操作入口）。
 */
class EmbeddedActivityHostTest {

    private val logic = EmbeddedActivityLogic

    // ── 状态机 ───────────────────────────────────────────────────────────

    @Test
    fun idleStartMovesToAwaitingReadyThenRunning() {
        val started = EmbeddedActivityLogic.SessionState().reduce(EmbeddedActivityLogic.Action.START)
        assertEquals(EmbeddedActivityLogic.Phase.AWAITING_READY, started.phase)
        assertEquals(EmbeddedActivityLogic.Error.NONE, started.error)

        val ready = started.reduce(EmbeddedActivityLogic.Action.READY)
        assertEquals(EmbeddedActivityLogic.Phase.RUNNING, ready.phase)
        assertEquals(EmbeddedActivityLogic.Error.NONE, ready.error)
    }

    @Test
    fun startWhileRunningReportsAlreadyRunningWithoutLosingSession() {
        val running = EmbeddedActivityLogic.SessionState(EmbeddedActivityLogic.Phase.RUNNING, EmbeddedActivityLogic.Error.NONE)
        val again = running.reduce(EmbeddedActivityLogic.Action.START)
        // 不覆盖正在跑的会话，只打个"已在运行"的标记（调用方据此提示/先 stop）
        assertEquals(EmbeddedActivityLogic.Phase.RUNNING, again.phase)
        assertEquals(EmbeddedActivityLogic.Error.ALREADY_RUNNING, again.error)
    }

    @Test
    fun stopIsIdempotentAndResetsError() {
        val running = EmbeddedActivityLogic.SessionState(EmbeddedActivityLogic.Phase.RUNNING, EmbeddedActivityLogic.Error.PERMISSION_DENIED)
        val stopped = running.reduce(EmbeddedActivityLogic.Action.STOP)
        assertEquals(EmbeddedActivityLogic.Phase.STOPPED, stopped.phase)
        assertEquals(EmbeddedActivityLogic.Error.NONE, stopped.error)
        // 再 stop 一次不该把状态改回别的
        assertEquals(EmbeddedActivityLogic.Phase.STOPPED, stopped.reduce(EmbeddedActivityLogic.Action.STOP).phase)
        // 从未启动过时 stop 也是安全的
        assertEquals(EmbeddedActivityLogic.Phase.IDLE, EmbeddedActivityLogic.SessionState().reduce(EmbeddedActivityLogic.Action.STOP).phase)
    }

    @Test
    fun failurePhaseCanBeRestartedAfterFix() {
        val failed = EmbeddedActivityLogic.SessionState(EmbeddedActivityLogic.Phase.FAILED, EmbeddedActivityLogic.Error.HIDDEN_API_DENIED)
        val restarted = failed.reduce(EmbeddedActivityLogic.Action.START)
        assertEquals(EmbeddedActivityLogic.Phase.AWAITING_READY, restarted.phase)
        assertEquals(EmbeddedActivityLogic.Error.NONE, restarted.error)
    }

    @Test
    fun failedActionDefaultsToUnknownWhenNoErrorGiven() {
        val failed = EmbeddedActivityLogic.SessionState(EmbeddedActivityLogic.Phase.AWAITING_READY).reduce(EmbeddedActivityLogic.Action.FAILED)
        assertEquals(EmbeddedActivityLogic.Phase.FAILED, failed.phase)
        assertEquals(EmbeddedActivityLogic.Error.UNKNOWN, failed.error)
        val failed2 = EmbeddedActivityLogic.SessionState(EmbeddedActivityLogic.Phase.AWAITING_READY)
            .reduce(EmbeddedActivityLogic.Action.FAILED, EmbeddedActivityLogic.Error.TARGET_NOT_EMBEDDABLE)
        assertEquals(EmbeddedActivityLogic.Error.TARGET_NOT_EMBEDDABLE, failed2.error)
    }

    @Test
    fun isActiveOnlyCoversInFlightAndRunning() {
        assertTrue(logic.isActive(EmbeddedActivityLogic.Phase.AWAITING_READY))
        assertTrue(logic.isActive(EmbeddedActivityLogic.Phase.RUNNING))
        assertFalse(logic.isActive(EmbeddedActivityLogic.Phase.IDLE))
        assertFalse(logic.isActive(EmbeddedActivityLogic.Phase.STOPPED))
        assertFalse(logic.isActive(EmbeddedActivityLogic.Phase.FAILED))
    }

    // ── 错误分类 ─────────────────────────────────────────────────────────

    @Test
    fun classifiesPermissionDenialFromSystemMessages() {
        assertEquals(
            EmbeddedActivityLogic.Error.PERMISSION_DENIED,
            logic.classifyFailureText("Permission Denial: requires android.permission.MANAGE_ACTIVITY_TASKS"),
        )
        assertEquals(
            EmbeddedActivityLogic.Error.PERMISSION_DENIED,
            logic.classify(SecurityException("Permission Denial: requires MANAGE_ACTIVITY_TASKS")),
        )
    }

    @Test
    fun classifiesHiddenApiRestrictions() {
        assertEquals(
            EmbeddedActivityLogic.Error.HIDDEN_API_DENIED,
            logic.classifyFailureText("Accessing hidden method Landroid/app/TaskView;-><init> (hidden api)"),
        )
        assertEquals(
            EmbeddedActivityLogic.Error.HIDDEN_API_DENIED,
            logic.classify(NoSuchMethodException("TaskView.<init> not accessible")),
        )
    }

    @Test
    fun classifiesTargetOptInMissing() {
        assertEquals(
            EmbeddedActivityLogic.Error.TARGET_NOT_EMBEDDABLE,
            logic.classifyFailureText(
                "Activity is not allowed to embed: target activity does not set allowUntrustedActivityEmbedding",
            ),
        )
        // SecurityException 也可能是"目标不允许嵌入"（而不是缺权限），要区分
        assertEquals(
            EmbeddedActivityLogic.Error.TARGET_NOT_EMBEDDABLE,
            logic.classify(SecurityException("activity is not allowed to embed")),
        )
    }

    @Test
    fun classifiesContainerAndTimeoutProblems() {
        assertEquals(
            EmbeddedActivityLogic.Error.CONTAINER_NOT_ATTACHED,
            logic.classifyFailureText("View is not attached to a window"),
        )
        assertEquals(
            EmbeddedActivityLogic.Error.CALLBACK_TIMEOUT,
            logic.classifyFailureText("ready callback timeout after 3000ms"),
        )
        assertEquals(
            EmbeddedActivityLogic.Error.INVALID_PACKAGE,
            logic.classifyFailureText("包名不合法：bad pkg"),
        )
    }

    @Test
    fun classifiesInvocationTargetExceptionByRealCause() {
        val wrapped = InvocationTargetException(SecurityException("Permission Denial: MANAGE_ACTIVITY_TASKS"))
        assertEquals(EmbeddedActivityLogic.Error.PERMISSION_DENIED, logic.classify(wrapped))
    }

    @Test
    fun unknownTextOrExceptionStaysUnknown() {
        assertEquals(EmbeddedActivityLogic.Error.UNKNOWN, logic.classifyFailureText(null))
        assertEquals(EmbeddedActivityLogic.Error.UNKNOWN, logic.classifyFailureText("   "))
        assertEquals(EmbeddedActivityLogic.Error.UNKNOWN, logic.classifyFailureText("some random failure"))
        assertEquals(
            EmbeddedActivityLogic.Error.UNKNOWN,
            logic.classify(RuntimeException("some random failure")),
        )
    }

    @Test
    fun everyErrorHasAReadableLabel() {
        for (error in EmbeddedActivityLogic.Error.values()) {
            assertNotEquals("", logic.errorLabel(error).trim())
        }
    }

    // ── 能力判定 ─────────────────────────────────────────────────────────

    @Test
    fun availabilityRespectsSdkAndHostClasses() {
        assertEquals(EmbeddedActivityLogic.Availability.SDK_TOO_LOW, logic.availability(32, true, true))
        assertEquals(EmbeddedActivityLogic.Availability.HOST_CLASS_MISSING, logic.availability(33, false, false))
        assertEquals(EmbeddedActivityLogic.Availability.AVAILABLE, logic.availability(33, true, false))
        assertEquals(EmbeddedActivityLogic.Availability.AVAILABLE, logic.availability(35, false, true))
        assertEquals(EmbeddedActivityLogic.Availability.AVAILABLE, logic.availability(35, true, true))
    }

    // ── 包名校验 / debug 参数 ────────────────────────────────────────────

    @Test
    fun packageNameValidation() {
        assertTrue(logic.isValidPackageName("com.android.settings"))
        assertTrue(logic.isValidPackageName("com.example.game_2"))
        assertFalse(logic.isValidPackageName(""))
        assertFalse(logic.isValidPackageName("nodots"))
        assertFalse(logic.isValidPackageName("com..double"))
        assertFalse(logic.isValidPackageName("com.example.app; rm -rf /"))
        assertFalse(logic.isValidPackageName("1com.example"))
        assertFalse(logic.isValidPackageName("a".repeat(logic.MAX_PACKAGE_LENGTH + 1)))
    }

    @Test
    fun parseDebugActionDefaultsToStats() {
        assertEquals(EmbeddedActivityLogic.DebugAction.STATS, logic.parseDebugAction(null))
        assertEquals(EmbeddedActivityLogic.DebugAction.STATS, logic.parseDebugAction(""))
        assertEquals(EmbeddedActivityLogic.DebugAction.STATS, logic.parseDebugAction(" stats "))
        assertEquals(EmbeddedActivityLogic.DebugAction.START, logic.parseDebugAction("START"))
        assertEquals(EmbeddedActivityLogic.DebugAction.STOP, logic.parseDebugAction(" stop "))
        assertEquals(EmbeddedActivityLogic.DebugAction.INVALID, logic.parseDebugAction("restart"))
        assertEquals(EmbeddedActivityLogic.DebugAction.INVALID, logic.parseDebugAction("bogus"))
    }
}
