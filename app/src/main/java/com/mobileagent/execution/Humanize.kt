package com.mobileagent.execution

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * 事件拟人化（P2-13）：给界面操作加上"人的手"的特征——
 * - tap 坐标 ±2px 抖动（真人手指不可能像素级精确）；
 * - 滑动轨迹插值（不是完美直线，中间带轻微横向偏差）；
 * - 操作前 50~150ms 随机延迟（毫秒级均匀的间隔是脚本特征）。
 *
 * 动机（调研教训）：豆包手机助手的手机端能力被超级 App 风控封禁，
 * 操作特征太"机器"是直接被点名的原因之一。这是**防风控**的工程手段，不是伪装：
 * 界面工具照常调用，只是发出的手势不再像机器。
 *
 * 随机源可注入（单测给固定种子锁边界）；数值范围全部收口在这里。
 */
object Humanize {

    /** tap 抖动幅度（像素）：±2。 */
    const val TAP_JITTER_PX = 2

    /** 操作前随机延迟范围（毫秒）。 */
    const val DELAY_MIN_MS = 50L
    const val DELAY_MAX_MS = 150L

    /** 把坐标抖到 [v-2, v+2]；不产生负数坐标。 */
    fun jitter(v: Int, random: Random = Random.Default): Int =
        (v + random.nextInt(-TAP_JITTER_PX, TAP_JITTER_PX + 1)).coerceAtLeast(0)

    /** 操作前的随机延迟（50~150ms）。 */
    fun jitterDelayMs(random: Random = Random.Default): Long =
        DELAY_MIN_MS + random.nextLong(DELAY_MAX_MS - DELAY_MIN_MS + 1)

    /**
     * 滑动轨迹插值：把 (x1,y1)→(x2,y2) 拆成 [steps] 个途中点。
     *
     * - 首尾点**原样保留**（起手与落点由调用方先做抖动）；
     * - 中间点在连线法线方向带最多约 2% 行程的随机偏差（人滑不出直线）；
     * - steps 限制在 2..8：再密也只是像素级差异，徒增路径构建成本。
     */
    fun swipeWaypoints(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        steps: Int = 4,
        random: Random = Random.Default,
    ): List<Pair<Float, Float>> {
        val n = steps.coerceIn(2, 8)
        val dx = (x2 - x1).toDouble()
        val dy = (y2 - y1).toDouble()
        val length = sqrt(dx * dx + dy * dy)
        // 法线方向（垂直于滑动方向）：偏差加在它上面
        val nx = if (length > 0) -dy / length else 0.0
        val ny = if (length > 0) dx / length else 0.0
        val maxWobble = (length * 0.02).coerceIn(1.0, 12.0)
        val out = ArrayList<Pair<Float, Float>>(n + 1)
        for (i in 0..n) {
            val t = i.toDouble() / n
            if (i == 0 || i == n) {
                out.add((x1 + dx * t).toFloat() to (y1 + dy * t).toFloat())
                continue
            }
            val wobble = random.nextDouble(-maxWobble, maxWobble)
            out.add(
                (x1 + dx * t + nx * wobble).toFloat() to (y1 + dy * t + ny * wobble).toFloat(),
            )
        }
        return out
    }

    /** 滑动时长抖动：±10%（[coerceIn] 后返回整型毫秒，供 input swipe 用）。 */
    fun jitterDurationMs(durationMs: Long, random: Random = Random.Default): Long {
        val delta = (durationMs * 0.1).toLong().coerceAtLeast(5L)
        return (durationMs + random.nextLong(-delta, delta + 1)).coerceIn(50L, 3_000L)
    }

    /** 单测/调试用：点到直线 (x1,y1)-(x2,y2) 的距离。 */
    fun distanceToLine(px: Float, py: Float, x1: Int, y1: Int, x2: Int, y2: Int): Double {
        val dx = (x2 - x1).toDouble()
        val dy = (y2 - y1).toDouble()
        val len = sqrt(dx * dx + dy * dy)
        if (len == 0.0) return sqrt((px - x1) * (px - x1) + (py - y1).toDouble() * (py - y1))
        return abs(dy * px - dx * py + x2.toDouble() * y1 - y2.toDouble() * x1) / len
    }

    /**
     * debug 展示：把抖动 / 延迟 / 轨迹的取值边界打成人能核对的一段文本。
     * **固定种子**——展示要可复现，不需要真随机。
     */
    fun sampleReport(): String {
        val random = Random(20261015)
        val sb = StringBuilder()
        sb.appendLine("== tap 抖动（基准 540,1200，取 10 次）==")
        repeat(10) {
            val jx = jitter(540, random)
            val jy = jitter(1200, random)
            sb.appendLine("  ($jx,$jy) 偏移=(${jx - 540},${jy - 1200})")
        }
        sb.appendLine("== 操作间延迟（取 8 次，应为 50~150ms）==")
        sb.appendLine("  " + (1..8).joinToString(" ") { jitterDelayMs(random).toString() })
        sb.appendLine("== 滑动轨迹插值（(100,800)→(100,300)）==")
        val pts = swipeWaypoints(100, 800, 100, 300, random = random)
        pts.forEachIndexed { i, p ->
            val dist = distanceToLine(p.first, p.second, 100, 800, 100, 300)
            sb.appendLine("  [$i] (${p.first.toInt()},${p.second.toInt()}) 离直线 ${"%.1f".format(dist)}px")
        }
        sb.appendLine("== 滑动时长抖动（基准 500ms，取 6 次）==")
        sb.appendLine("  " + (1..6).joinToString(" ") { jitterDurationMs(500, random).toString() })
        return sb.toString().trimEnd()
    }
}
