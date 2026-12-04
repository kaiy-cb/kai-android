package com.mobileagent.agent.token

import com.mobileagent.util.TokenEstimator

/**
 * 一次请求的提供方真实用量（来自消息表 / `usage` 字段）。
 *
 * 为什么单独建模而不是直接用 `Int`：三者是一份**同一次请求**的观测，
 * 绑在一起传，调用方不会出现"只拿到 prompt、却把别处的 cached 拼进来"的错配。
 *
 * @param promptTokens 提供方报告的 prompt 大小（**含缓存读写**，即 OpenAI 的 `prompt_tokens` /
 *   Anthropic 的 `input + cache_read + cache_creation`）。这是唯一真实的上下文体积证据。
 * @param completionTokens 本次生成的 token 数。上下文压力**不用**它——它不回灌进下一轮 prompt。
 * @param cachedTokens prompt 中命中缓存的部分（prompt 的子集）；只影响成本，不影响体积。
 */
data class UsageSample(
    val promptTokens: Int,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
)

/**
 * 上下文压力投影（对标 DeepSeek Harness 的 ContextPressureProjection）。
 *
 * 三个值**不是同一时刻的原子观测**，DSH 明确说明它只是给用户看的参考值，
 * 不做计费依据、也不做"能不能发下一条"的门禁依据（门禁另有硬性判断）：
 * - [pressureTokens]：最近一次真实请求的 prompt 大小（T0 时刻的提供方真值）；
 * - [projectedTokens]：按"之后发生了什么"向前推的预计 prompt 大小（T0 + 启发式增量）；
 * - [contextWindow]：模型窗口（来自模型配置，可能刚换过模型，和 T0 无关）。
 *
 * 三处来源不同，所以 UI 上要如实呈现"参考值"，不能拿来当账单或硬阈值。
 */
data class ContextPressure(
    val pressureTokens: Int?,
    val projectedTokens: Int?,
    val contextWindow: Int?,
)

/**
 * 一条消息的**启发式**特征（不是协议模型）。
 *
 * 为什么只留 `(role, text, imageCount)`：
 * 协议细节（tool_calls / thinking 块 / providerState）由 `LlmMessage` 持有，
 * 这个模块要纯逻辑、可单测、不依赖协议实现；调用方把内容拍平成文本再传进来即可。
 * `role` 目前**不参与权重**：按角色加权是假精度（同一段工具结果和同一段用户文本
 * 在真实 tokenizer 里差不了几 token），真正决定体积的是文本长度与图片张数。
 */
data class MessageEstimate(val role: String, val text: String, val imageCount: Int = 0)

/**
 * Token 计量（移植自 DSH 的 token-meter 设计），纯函数、无状态、线程安全。
 *
 * 设计来源：DeepSeek Harness（MIT）的 token-meter / ContextPressureProjection；
 * 本文件是按 KAI 场景重写的**独立实现**，没有复制其源码（无第三方依赖）。
 *
 * 定位：**估算 / 展示**，不是计费。真实数字只有提供方的 `usage` 能给（tokenizer 各家不同、
 * 图片按分辨率折算、工具 schema 每次请求都不同），所以这里的启发式只用于回答
 * "我现在离上下文上限大概还有多远"。
 *
 * 为什么不在这里打日志、不读数据库、不依赖 Android：
 * 计量逻辑会被主循环、状态栏、单测同时调用；一旦引入副作用，测试就不再可重复，
 * 而且会在高频路径上制造 I/O。所有输入由调用方给，输出只是数据。
 */
object TokenMeter {

    /**
     * 每条消息的固定开销（role 标记、分隔符等）。与 `TokenEstimator.estimateMessages` 的
     * 4 token/条保持同一口径，避免两个估算入口给出互相打架的数字。
     */
    private const val MESSAGE_OVERHEAD_TOKENS = 4L

    /**
     * 每张图片折算的 token 数。
     *
     * 取 1000（DSH 口径）：真实值随图片分辨率浮动（几十到几千），
     * 但对"上下文还剩多少"这种展示场景，宁可用一个稳定的中位数；
     * 压缩路径（`TokenEstimator`）用更保守的 1500，是为了**提前**触发压缩——
     * 两处目的不同，数值不同是刻意的，不是不一致的 bug。
     */
    private const val IMAGE_TOKENS = 1_000L

    /** 百分比上限：占用可以超过窗口（压缩前），但展示不能超过 100%。 */
    private const val PERCENT_MAX = 100L

    /**
     * 计算上下文压力。
     *
     * @param lastUsage 最近一次**成功**的提供方用量（null = 还没拿到过真实 usage）。
     * @param deltaSinceUsage 自那次请求之后上下文净增的启发式 token（可正可负：
     *   新增消息为正，压缩/裁剪为负）。
     * @param contextWindow 模型窗口（null / <= 0 视为未知）。
     *
     * 规则：
     * - `lastUsage == null` → `pressure` / `projected` 都是 null（没有真值锚点，不瞎猜）；
     * - `pressure = max(0, lastUsage.promptTokens)`；
     * - `projected = max(0, pressure + deltaSinceUsage)`；
     * - `contextWindow`：null / <= 0 → null。
     *
     * 为什么 projected 只估算 **delta**、而不是把整个 prompt 重新估一遍：
     * 1) 提供方刚给过的 prompt 大小是唯一真值，重估整段 prompt 会把它替换成启发式结果，
     *    准确度反而下降，且误差会随步数累积；
     * 2) 手机端每步都全量遍历历史（大工具输出动辄几十万字符）是可见的 CPU 成本；
     * 3) 增量语义天然覆盖"压缩后变少"（delta 为负），这正是 DSH 用增量投影的原因。
     *
     * 内部用 Long 再饱和回 Int：prompt + delta 在极端输入下会超出 Int，
     * 直接回绕会变负，界面就会出现"上下文 -2147483648"这种吓人的假数字。
     */
    fun contextPressure(
        lastUsage: UsageSample?,
        deltaSinceUsage: Int,
        contextWindow: Int?,
    ): ContextPressure {
        // 窗口单独归一：它不是每次请求都有，且 <=0（例如"未知"用 0 表示）不能当真值。
        val window = contextWindow?.takeIf { it > 0 }
        if (lastUsage == null) {
            // 没有真实 usage 就没有锚点：窗口可以单独返回，压力/投影保持未知。
            return ContextPressure(
                pressureTokens = null,
                projectedTokens = null,
                contextWindow = window,
            )
        }
        val pressure = lastUsage.promptTokens.toLong().coerceAtLeast(0L)
        val projected = (pressure + deltaSinceUsage.toLong()).coerceAtLeast(0L)
        return ContextPressure(
            pressureTokens = pressure.toIntSaturated(),
            projectedTokens = projected.toIntSaturated(),
            contextWindow = window,
        )
    }

    /**
     * 启发式估算一条文本的 token 数。
     *
     * 直接复用工程内既有的 [TokenEstimator]（CJK 约 1 token/字，ASCII 约 4 字符/token）：
     * 口径必须和压缩阈值、历史窗口保持一份，否则同一个对话会在用量页显示一个数、
     * 在压缩判断里用另一个数。**没有**另写一套"UTF-8 字节 / 4"的近似，
     * 因为两份估算规则迟早会漂移。
     *
     * 空串返回 0；结果保证非负（对异常输入也不返回负数）。
     */
    fun estimateTextTokens(text: String): Int = TokenEstimator.estimate(text).coerceAtLeast(0)

    /**
     * 从消息列表估算 token（用于"自上次 usage 之后新增了什么"）。
     *
     * 每条消息 = 固定开销 + 文本估算 + 图片张数 × [IMAGE_TOKENS]。
     * 图片按张而不是按 base64 字符数：base64 长度和信息量无关（同一张图重新编码长度就变），
     * 按字符估会把图片估成几十万 token，直接把压力条撑爆。
     *
     * 返回 Int 前用 Long 累计再饱和：整个历史的总量可能超过 Int（尤其图片多、工具输出大），
     * 溢出成负数会让 UI 显示"负数 token"。
     */
    fun estimateMessages(messages: List<MessageEstimate>): Int {
        val total = messages.sumOf { message ->
            MESSAGE_OVERHEAD_TOKENS +
                estimateTextTokens(message.text).toLong() +
                // 负的图片数没有语义（脏数据 / 调用方算错），按 0 处理，不能让它抵扣文本。
                message.imageCount.coerceAtLeast(0).toLong() * IMAGE_TOKENS
        }
        return total.coerceAtLeast(0L).toIntSaturated()
    }

    /**
     * 上下文占用百分比（0..100 的 Int，**向下取整**）。
     *
     * @param tokens 当前/投影的 prompt 大小（null = 未知）
     * @param contextWindow 模型窗口（null / <= 0 = 未知）
     * @return 未知输入返回 null；已知时截断到 0..100。
     *
     * 为什么超出要截断到 100 而不是报 120%：占用已经超过窗口时，
     * 展示层唯一有用的信息是"满了"；120% 只会让用户以为还有更精确的剩余量。
     * 为什么向下取整：四舍五入会把 69.9% 显示成 70%（正好是压缩线），让用户误以为
     * 已经开始压缩；向下取整保证"显示到线"时确实已经到线，和压力是参考值的定位一致。
     * 用 Long 乘 100：`tokens * 100` 在 Int 下会回绕（几十万 token 就会）。
     */
    fun usagePercent(tokens: Int?, contextWindow: Int?): Int? {
        val window = contextWindow?.takeIf { it > 0 } ?: return null
        val value = tokens ?: return null
        val percent = value.toLong().coerceAtLeast(0L) * 100L / window.toLong()
        return percent.coerceIn(0L, PERCENT_MAX).toInt()
    }

    /** Long → Int 的饱和转换：超过上限就钉在 [Int.MAX_VALUE]，绝不回绕成负数。 */
    private fun Long.toIntSaturated(): Int = coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
}
