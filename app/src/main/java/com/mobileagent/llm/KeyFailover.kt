package com.mobileagent.llm

import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException

/**
 * 多 Key / 多渠道自动切换策略。
 *
 * 触发切换：401 / 402 / 403 / 408 / 429 / 5xx、连接或读取超时、上游静默、
 * 上游返回空内容、普通网络 IO。
 * **不切换**：400/422（参数/上下文错误）、内容过滤、任务取消。
 * 换渠道也救不了的错误换了只会掩盖真实原因，因此必须留在原地报错。
 */
object KeyFailoverPolicy {

    /** 429 冷却时长：冷却期内跳过该 Key，避免越切越被限流。 */
    const val COOLDOWN_429_MS = 60_000L

    fun shouldSwitch(error: Throwable): Boolean {
        if (error is CancellationException) return false
        val status = statusOf(error)
        if (status != null) {
            if (status in 400..499) {
                // 401/402/403/408 是"这个 Key/渠道不行"；其余 4xx 是请求本身的问题
                return status == 401 || status == 402 || status == 403 || status == 408 || status == 429
            }
            return status >= 500
        }
        return when (error) {
            is SocketTimeoutException, is InterruptedIOException,
            is ConnectException, is UnknownHostException -> true

            is LlmSilenceException, is LlmNoContentException,
            is LlmStreamIncompleteException, is LlmDeadlineException -> true
            // 普通网络 IO（连接被重置、读到一半断开）：换 Key/渠道或重试都可能恢复
            is IOException -> true
            else -> false
        }
    }

    fun isRateLimited(error: Throwable): Boolean = statusOf(error) == 429

    fun statusOf(error: Throwable): Int? {
        val reported = (error as? LlmException)?.httpStatus
        if (reported != null) return reported
        // 旧客户端只把状态码写在 "HTTP 401: ..." 文案里，这里兜底解析
        val text = error.message ?: return null
        return Regex("HTTP\\s+(\\d{3})").find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }
}

/**
 * 429 冷却的进程内记忆：跨任务生效（否则下一条消息又会立刻撞上刚被限流的 Key）。
 * 只存"截止时间"，不存 Key 本身——不涉及明文，也不落盘。
 *
 * slotId = "providerId#keyIndex"，多渠道时不同渠道的 Key 互不影响。
 */
object KeyCooldownStore {
    private val until = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun mark(slotId: String, now: Long = System.currentTimeMillis()) {
        if (slotId.isBlank()) return
        until[slotId] = now + KeyFailoverPolicy.COOLDOWN_429_MS
    }

    fun remainingMs(slotId: String, now: Long = System.currentTimeMillis()): Long {
        val at = until[slotId] ?: return 0L
        return (at - now).coerceAtLeast(0L)
    }

    fun clearForTest() {
        until.clear()
    }
}

/**
 * 一次任务内（一次 AgentLoop run）的切换状态。
 *
 * slots 是本次任务可用的调用路线（某个渠道的某把 Key）的稳定 id，按用户设置的
 * 渠道顺序展开。规则：粘住（成功用上的路线一直用，只有失败才换）；按顺序找下一个
 * 没试过、且不在冷却期的路线；都试完/都在冷却 → 返回 null（交回上层报错）。
 * 429 同时记入进程级 [KeyCooldownStore]，下一次任务也不会立刻再用它。
 */
class KeyFailoverSession(
    private val slots: List<String>,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    init {
        require(slots.isNotEmpty()) { "至少要有 1 个可用渠道" }
    }

    val keyCount: Int = slots.size

    var currentIndex: Int = 0
        private set

    /** 已经试过的路线下标（本次任务内不重复试，防止死循环）。 */
    private val attempted = mutableSetOf(0)

    /** 429 冷却截止时间（按路线下标，本任务内）。 */
    private val cooldownUntil = mutableMapOf<Int, Long>()

    var switchCount: Int = 0
        private set

    /**
     * 上报一次失败：该切则返回下一条路线下标，不该切/没得切返回 null。
     * [allowed] 非空时只允许切到这些下标（第三步：有图请求只切支持视觉的渠道；
     * 传空集合表示"没有可用视觉渠道"，此时保持当前渠道不切换）。
     * 调用方拿到下标后把 LlmConfig 换成这条路线并重发整轮（丢弃半截输出）。
     */
    fun onFailure(error: Throwable, allowed: Set<Int>? = null): Int? {
        if (!KeyFailoverPolicy.shouldSwitch(error)) return null
        if (KeyFailoverPolicy.isRateLimited(error)) {
            cooldownUntil[currentIndex] = clock() + KeyFailoverPolicy.COOLDOWN_429_MS
            KeyCooldownStore.mark(slots[currentIndex], clock())
        }
        val next = nextAvailable(allowed) ?: return null
        currentIndex = next
        attempted += next
        switchCount++
        return next
    }

    /**
     * 主动切到一条允许的路线（有图但当前模型不支持看图时用）。
     * 返回新下标；没有可切路线时返回 null（保持当前渠道）。
     */
    fun switchToAllowed(allowed: Set<Int>): Int? {
        if (allowed.isEmpty()) return null
        val next = nextAvailable(allowed) ?: return null
        currentIndex = next
        attempted += next
        switchCount++
        return next
    }

    private fun nextAvailable(allowed: Set<Int>? = null): Int? {
        val now = clock()
        for (step in 1..keyCount) {
            val index = (currentIndex + step) % keyCount
            if (allowed != null && index !in allowed) continue
            if (index in attempted) continue
            if ((cooldownUntil[index] ?: 0L) > now) continue
            // 上一次任务里 429 过的 Key，冷却期内也跳过（跨任务防越切越限）
            if (KeyCooldownStore.remainingMs(slots[index], now) > 0L) continue
            return index
        }
        return null
    }

    /** 供诊断/UI：这条路线是否处于 429 冷却（含跨任务记忆）。 */
    fun inCooldown(index: Int): Boolean =
        (cooldownUntil[index] ?: 0L) > clock() ||
            KeyCooldownStore.remainingMs(slots[index], clock()) > 0L
}
