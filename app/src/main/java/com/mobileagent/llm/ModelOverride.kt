package com.mobileagent.llm

import kotlinx.serialization.Serializable

/**
 * 单个模型的用户级配置覆盖（设置模型别名、上下文窗口等）。
 * key 形如 "providerId::modelId"。
 */
@Serializable
data class ModelOverride(
    /** 显示别名（用于在界面上替代原始模型 id） */
    val displayName: String? = null,
    /** 手动指定的上下文窗口（token）；空则用接口返回或供应商默认 */
    val contextWindow: Int? = null,
    /**
     * 窗口值是不是**自动识别**出来的（2026-11-20）：上游报错里读到真实上限后写入。
     * 仅用于界面如实标注来源；用户手动填写时必须置 false。
     */
    val contextWindowAuto: Boolean = false,
    /** 该模型的推理强度偏好（low/high/max 等）；空表示不发送 */
    val reasoningEffort: String? = null,
) {
    val isEmpty: Boolean
        get() = displayName.isNullOrBlank() && contextWindow == null && reasoningEffort.isNullOrBlank()

    companion object {
        fun key(providerId: String, modelId: String): String = "$providerId::$modelId"
    }
}

/** 推理强度的可选项（不同供应商支持程度不同，留空表示不发送该参数）。 */
enum class ReasoningEffort(val wire: String, val label: String) {
    DEFAULT("", "默认"),
    LOW("low", "低"),
    MEDIUM("medium", "中"),
    HIGH("high", "高"),
    MAX("max", "最高"),
    ;

    companion object {
        fun fromWire(wire: String?): ReasoningEffort =
            entries.firstOrNull { it.wire.equals(wire ?: "", ignoreCase = true) } ?: DEFAULT
    }
}
