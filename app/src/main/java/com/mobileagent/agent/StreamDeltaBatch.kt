package com.mobileagent.agent

/**
 * 流式事件合批的数据类型与纯函数（2026-11-10 性能优化）。
 *
 * 背景：模型流式输出时 TextDelta、思考增量、工具输出（云端上传/编译日志）到达频率很高。
 * 如果每个增量都写一次 StateFlow，界面层（18 路 combine + 列表合并 + Markdown 全文解析）
 * 会被按字重算，长回答/长历史/低端机上表现为「一顿一顿」。
 *
 * 这里只保留纯数据与纯函数，方便单测；调度与 48ms 合批在 [RunCoordinator] 内完成。
 */
internal sealed interface StreamDelta {
    /** 文本所属的步骤号；工具输出用 -1（按 callId 在现有步骤里找运行中的卡片）。 */
    val step: Int

    data class Text(override val step: Int, var text: String) : StreamDelta

    data class Thinking(override val step: Int, var text: String) : StreamDelta

    data class ToolOutput(override val step: Int = -1, val callId: String, var chunk: String) : StreamDelta
}

/**
 * 把一批增量按到达顺序应用到 [steps] 上，返回新的步骤列表（不修改入参）。
 *
 * 规则与旧实现一致：
 * - 文本/思考按 `step` 找最后一条，命中就追加，否则新建一条 stepping；
 * - 工具输出从后往前找该 callId 仍在 RUNNING 的卡片，追加后只保留最后 8000 字符；
 * - 找不到对应卡片（工具已结束）时丢弃该段输出，避免污染历史。
 */
internal fun applyStreamDeltas(steps: List<LiveStep>, deltas: List<StreamDelta>): List<LiveStep> {
    if (deltas.isEmpty()) return steps
    val out = steps.toMutableList()
    for (delta in deltas) {
        when (delta) {
            is StreamDelta.Text -> {
                val last = out.lastOrNull()
                if (last != null && last.step == delta.step) {
                    out[out.size - 1] = last.copy(text = last.text + delta.text)
                } else {
                    out.add(LiveStep(delta.step, delta.text, "", emptyList()))
                }
            }

            is StreamDelta.Thinking -> {
                val last = out.lastOrNull()
                if (last != null && last.step == delta.step) {
                    out[out.size - 1] = last.copy(thinking = last.thinking + delta.text)
                } else {
                    out.add(LiveStep(delta.step, "", delta.text, emptyList()))
                }
            }

            is StreamDelta.ToolOutput -> {
                var applied = false
                for (i in out.indices.reversed()) {
                    val step = out[i]
                    val idx = step.tools.indexOfLast { it.key == delta.callId && it.status == ToolStatus.RUNNING }
                    if (idx >= 0) {
                        val card = step.tools[idx]
                        val merged = ((card.output ?: "") + delta.chunk).takeLast(8000)
                        out[i] = step.copy(
                            tools = step.tools.toMutableList().also { it[idx] = card.copy(output = merged) },
                        )
                        applied = true
                        break
                    }
                }
                // applied=false：工具已结束或卡片已被移除，直接丢弃这段迟到的输出。
            }
        }
    }
    return out
}
