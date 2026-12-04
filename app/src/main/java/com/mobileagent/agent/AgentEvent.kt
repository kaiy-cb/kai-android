package com.mobileagent.agent

sealed interface AgentEvent {    /** 模型输出的文本增量（按 step 分组，一个 step = 一次模型回复） */
    data class TextDelta(val step: Int, val delta: String) : AgentEvent

    /** 模型的思考增量（reasoning），实时展示在可折叠的思考卡里 */
    data class ThinkingDelta(val step: Int, val delta: String) : AgentEvent

    data class ToolStarted(
        val step: Int,
        val callId: String,
        val name: String,
        val args: String,
    ) : AgentEvent

    data class ToolFinished(
        val step: Int,
        val callId: String,
        val ok: Boolean,
        val outputPreview: String,
        val elapsedMs: Long,
    ) : AgentEvent

    /** 工具运行中的增量输出（run_shell stdout 实时流式展示） */
    data class ToolOutput(val callId: String, val chunk: String) : AgentEvent

    data class StepFinished(val step: Int) : AgentEvent

    /** 工具截了一张图（已落盘）：记成一条图片消息，用户能直接看到这个证据。 */
    data class ScreenshotTaken(val path: String, val caption: String) : AgentEvent

    /**
     * 过程中的自愈提示（例如"上游无响应，正在重连"）。
     * 刻意**不是** RunFailed：它是"我遇到了问题正在自己解决"，任务还在跑，
     * 不该让用户看到一条像终止一样的错误。
     */
    data class RunNotice(val message: String) : AgentEvent

    /**
     * 运行阶段（2026-11-10 A5：让"正在思考"变成可感知的阶段明细）。
     *
     * 只用于运行状态行/输入卡片的文案（"已读取技能 / 已准备工具 / 模型响应中"），
     * 不承载业务数据、不改耗时；老客户端忽略未知事件即可（additive）。
     */
    data class Stage(val text: String) : AgentEvent

    /** 任务清单更新（来自 todo_write），供输入框上方的清单面板展示。 */
    data class TodoUpdated(val items: List<TodoItem>) : AgentEvent

    /**
     * 计划模式：本轮已产出计划（只读探查结束），等用户确认后再执行。
     * UI 据此显示「计划已生成 · 开始执行」确认条（2026-11-02 计划模式改造）。
     */
    data class PlanReady(val goal: String, val steps: List<String>) : AgentEvent

    /** 每次模型请求后上报的上下文用量 */
    data class ContextUsage(
        val promptTokens: Int,
        val completionTokens: Int?,
        val contextWindow: Int,
        /** 命中缓存的 token 数；端点未提供时为 null（不显示缓存率） */
        val cachedTokens: Int? = null,
    ) : AgentEvent

    /**
     * 运行中的上下文压力投影（移植自 DSH `ContextPressureProjection` 的展示语义，MIT）。
     *
     * - [pressureTokens]：最近一次真实请求的 prompt 体积（唯一真值锚点）；
     * - [projectedTokens]：预计**下一次**请求的 prompt 体积 = 真值 + 之后新增内容的启发式估算；
     * - 两者为 null = 本轮还没拿到过真实 usage（不瞎猜）；
     * - [contextWindow]：模型窗口（来自设置，可能和锚点不是同一时刻，所以单独给）。
     *
     * **只是参考值**：不做计费依据、不做压缩/发送门禁（门禁另有硬性判断，见 ContextBudget）。
     * 与 [ContextUsage] 分开是因为"一条真实用量"和"一条估算"是两个正交事实，
     * 混进同一个事件会让消费方分不清哪个数字能当账单（S11：一个值只表达一个事实）。
     */
    data class ContextPressureEstimate(
        val pressureTokens: Int?,
        val projectedTokens: Int?,
        val contextWindow: Int,
    ) : AgentEvent

    data class CompactionStarted(
        /** 压缩前对“可压缩历史”的估算（内部诊断用；不要单独当“当前上下文用量”展示）。 */
        val estimatedTokens: Int,
        /** 触发时的上下文用量/压缩线/窗口（来自主循环唯一口径，便于界面说人话）。 */
        val usedTokens: Int = 0,
        val thresholdTokens: Int = 0,
        val contextWindow: Int = 0,
        /** ratio / overflow / precompact */
        val reason: String = "ratio",
    ) : AgentEvent

    data class CompactionDone(val summarisedCount: Int, val preview: String) : AgentEvent

    data class CompactionFailed(val message: String) : AgentEvent

    data class RunCompleted(val finalText: String?) : AgentEvent

    /**
     * 本轮结束但**没有真正完成**（2026-11-10 完成判定加固）。
     *
     * 触发条件：计划还有未收口步骤 / 本轮建过的 todo 还有 pending/in_progress /
     * 有写入但缺少强验收。此时 journal 落 "partial"（不写 completed），聊天里落一条持久
     * NOTICE，并发送本事件；老客户端忽略未知事件即可（additive）。
     */
    data class RunIncomplete(
        /** 给用户看的一句话（与持久 NOTICE 同文）。 */
        val message: String,
        val planOpen: Int = 0,
        val todoOpen: Int = 0,
        val missingAcceptance: Boolean = false,
    ) : AgentEvent

    data class RunFailed(val message: String) : AgentEvent

    /**
     * 本轮执行深度的解析结果（自动档 = 实际选中的档；中途升档会再发一次 escalated=true）。
     *
     * 为什么要单独一个事件：RunNotice 只是"状态行的一闪而过"，会被下一条
     * "正在执行 xxx" 覆盖；用户反馈自动档看不出当前到底用哪档。
     * UI 把这份数据放在运行状态行常驻显示，任务跑完也不丢（模式面板可看上一轮实际档位）。
     */
    data class LevelResolved(
        val requested: AgentLevel,
        val effective: AgentLevel,
        /** 自动档中途升档到专家。 */
        val escalated: Boolean = false,
        /** 自动档调研结束后降回标准。 */
        val downgraded: Boolean = false,
    ) : AgentEvent

    /** 长任务提示（安全阀触发；只提示，不中断） */
    data class LongRunWarning(val step: Int) : AgentEvent
}
