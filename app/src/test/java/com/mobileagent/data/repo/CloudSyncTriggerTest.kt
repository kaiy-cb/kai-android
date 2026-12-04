package com.mobileagent.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自动同步"何时该跑一轮"的纯逻辑判定。
 *
 * 为什么值得单独测：这几个时间窗写错就会变成两类事故——
 *  - 窗太松/没窗：同步自己写库的回声把同步再次触发，网络/耗电循环；
 *  - 窗太紧/判定写反：用户改了东西却一直不自动备份（只剩手动同步）。
 * 判定不依赖 Android/Room，所以用纯 JUnit 覆盖边界即可。
 */
class CloudSyncTriggerTest {

    /** 线上同一份默认窗口：2 秒防抖 / 5 秒静默 / 5 分钟安全网 / 60 秒失败重试 / 15 秒最小间隔。 */
    private val policy = CloudSyncTrigger.Policy()
    private val now = 10_000_000L

    private fun decide(
        enabled: Boolean = true,
        lastChangeAt: Long = 0L,
        lastSyncAt: Long = 0L,
        lastSyncFailed: Boolean = false,
    ): CloudSyncTrigger.Decision = CloudSyncTrigger.evaluate(
        enabled = enabled,
        now = now,
        lastChangeAt = lastChangeAt,
        lastSyncAt = lastSyncAt,
        policy = policy,
        lastSyncFailed = lastSyncFailed,
    )

    // ---------- 开关 ----------

    @Test
    fun allSwitchesOffNeverSyncs() {
        // 四个开关全关：即使有待处理变化也绝不自动同步（零网络；触发层连数据库都不订阅）
        val decision = decide(enabled = false, lastChangeAt = now - 10_000, lastSyncAt = now - 60_000)
        assertFalse(decision.sync)
        assertEquals("全关时睡满空闲窗口只等设置 Flow", policy.idleMs, decision.waitMs)
        assertFalse(
            CloudSyncTrigger.shouldSync(
                enabled = false,
                now = now,
                lastChangeAt = now - 10_000,
                lastSyncAt = now - 60_000,
            ),
        )
    }

    @Test
    fun switchesAnyReflectsEachCategory() {
        assertFalse("默认全关", CloudSyncTrigger.Switches().any)
        assertTrue(CloudSyncTrigger.Switches(skills = true).any)
        assertTrue(CloudSyncTrigger.Switches(mcp = true).any)
        assertTrue(CloudSyncTrigger.Switches(memory = true).any)
        assertTrue(CloudSyncTrigger.Switches(conversations = true).any)
    }

    // ---------- 防抖 ----------

    @Test
    fun changeInsideDebounceWindowWaits() {
        // 变化才过 0.5 秒 < 2 秒防抖：连续改动要合并，不能改一下传一下
        val decision = decide(lastChangeAt = now - 500, lastSyncAt = now - 60_000)
        assertFalse(decision.sync)
        assertEquals("应等满防抖窗口", policy.debounceMs - 500, decision.waitMs)
    }

    // ---------- 静默窗口（同步自己写库的回声） ----------

    @Test
    fun changeInsideQuietWindowWaits() {
        // 变化已过 2 秒防抖，但上一轮同步结束才 3 秒（静默窗口 5 秒内）：
        // 这种变化大概率是"同步自己写库"的回声，先别触发（旧实现靠指纹没变识别，这里靠时间戳）
        val decision = decide(lastChangeAt = now - 2_500, lastSyncAt = now - 3_000)
        assertFalse(decision.sync)
        assertEquals(policy.quietMs - 3_000, decision.waitMs)
        // 静默窗口过了、也没被最小间隔限速 → 真的该同步了
        assertTrue(decide(lastChangeAt = now - 2_500, lastSyncAt = now - 16_000).sync)
    }

    // ---------- 正常触发 ----------

    @Test
    fun settledChangeTriggersSync() {
        // 变化已过防抖、上一轮同步也早就结束 → 立刻同步
        val decision = decide(lastChangeAt = now - 3_000, lastSyncAt = now - 60_000)
        assertTrue(decision.sync)
        assertEquals(0L, decision.waitMs)
        // 从没同步过（lastSyncAt=0）也应立即同步：首次启动由 syncOnLaunch 兜，但用户改动不能等
        assertTrue(decide(lastChangeAt = now - 3_000, lastSyncAt = 0L).sync)
    }

    @Test
    fun recentAutoSyncIsRateLimited() {
        // 已过防抖、静默窗口也过了，但离上次同步只有 8 秒 < 最小间隔 15 秒：
        // 聊天/长任务期间消息不断，必须限速，否则每条消息都打一次接口
        val limited = decide(lastChangeAt = now - 2_000, lastSyncAt = now - 8_000)
        assertFalse(limited.sync)
        assertEquals(policy.minIntervalMs - 8_000, limited.waitMs)
        // 过了最小间隔就该跑
        assertTrue(decide(lastChangeAt = now - 2_000, lastSyncAt = now - 16_000).sync)
    }

    @Test
    fun alreadySyncedChangeDoesNotTriggerAgain() {
        // 变化发生在上一轮同步之前（已被那轮同步消费）→ 不能重复触发，只能等安全网
        val decision = decide(lastChangeAt = now - 60_000, lastSyncAt = now - 30_000)
        assertFalse(decision.sync)
        assertEquals(policy.safetyNetMs - 30_000, decision.waitMs)
    }

    // ---------- 安全网 ----------

    @Test
    fun safetyNetTriggersWithoutAnyChange() {
        // 没有任何变化事件（notes/experience 是文件不是数据库，听不到变化）→ 5 分钟兜底一轮
        assertTrue(decide(lastChangeAt = 0L, lastSyncAt = now - policy.safetyNetMs - 1).sync)
        // 刚同步完 1 分钟：等剩下的安全网时间，不要刚同步完又同步
        val early = decide(lastChangeAt = 0L, lastSyncAt = now - 60_000)
        assertFalse(early.sync)
        assertEquals(policy.safetyNetMs - 60_000, early.waitMs)
        // 进程刚起来还没同步过：等一个安全网周期（首次同步由 syncOnLaunch/心跳负责，这里不抢跑）
        val never = decide(lastChangeAt = 0L, lastSyncAt = 0L)
        assertFalse(never.sync)
        assertEquals(policy.safetyNetMs, never.waitMs)
    }

    // ---------- 失败重试节流 ----------

    @Test
    fun failedSyncIsRetriedButThrottled() {
        // 失败后重新标记"待处理变化"，10 秒时不能重试（否则断网时每 5 秒狂打接口）
        val throttled = decide(
            lastChangeAt = now - 9_000,
            lastSyncAt = now - 10_000,
            lastSyncFailed = true,
        )
        assertFalse(throttled.sync)
        assertEquals(policy.failureRetryMs - 10_000, throttled.waitMs)
        // 过了重试节流就该再试
        assertTrue(
            decide(
                lastChangeAt = now - 60_000,
                lastSyncAt = now - 61_000,
                lastSyncFailed = true,
            ).sync,
        )
    }

    // ---------- 不变量 ----------

    @Test
    fun waitForDecisionIsAlwaysPositive() {
        // 主循环用 waitMs 睡觉：返回 0/负数会变成忙等（烧 CPU 和电）
        val decisions = listOf(
            decide(enabled = false),
            decide(lastChangeAt = now - 100, lastSyncAt = now - 60_000),
            decide(lastChangeAt = now - 3_000, lastSyncAt = now - 1_000),
            decide(lastChangeAt = now - 2_000, lastSyncAt = now - 8_000),
            decide(lastChangeAt = 0L, lastSyncAt = now - 60_000),
            decide(lastChangeAt = 0L, lastSyncAt = 0L),
            decide(lastChangeAt = now - 9_000, lastSyncAt = now - 10_000, lastSyncFailed = true),
        )
        decisions.forEach { assertFalse("这些状态都不该立刻同步", it.sync) }
        decisions.forEach { assertTrue("等待时间必须为正：${it.waitMs}", it.waitMs > 0L) }
    }
}
