package com.mobileagent.llm

/**
 * 模型能力推断：某个模型支持哪些推理强度档位。
 *
 * **优先使用官方声明**：新版 /models 接口会返回 `effort.supported_levels`
 * （如 DeepSeek 的 `["low","high","max"]`），这是权威来源，直接照搬。
 * 接口没有声明时，按模型族推断；仍然未知的模型不再隐藏入口，而是给出通用档位
 * （选择后会随请求发送，多数 OpenAI 兼容端点会接受或忽略）。
 *
 * 只有明确不支持的老模型（gpt-4 系、claude-3.5 及更早、gemini 1.x）才隐藏入口。
 */
object ModelCapabilities {

    /** 档位来源，用于在界面上说明"这些选项是哪来的"。 */
    enum class EffortSource { DECLARED, FAMILY, ASSUMED, UNSUPPORTED }

    /**
     * **这个模型能不能看图**（决定要不要把截图发给它）。
     *
     * 判据分层，与推理档位同一套思路：
     * 1. **官方声明优先**：/models 返回的 `input_modalities` 含 "image" → 能看；
     *    明确只声明了 text（非空且不含 image）→ 不能看（**这个否定是可信的**）。
     * 2. 接口没声明（空列表）→ 按模型名启发式兜底：
     *    已知带视觉的族给 true，其余给 **false**（保守：宁可让它继续读无障碍树，
     *    也不要因为猜错而给上游发一张图导致请求 400）。
     *
     * @param declared 官方声明的输入模态，空表示未声明
     */
    fun supportsVision(modelId: String, declared: List<String> = emptyList()): Boolean {
        if (declared.isNotEmpty()) {
            return declared.any { it.equals("image", ignoreCase = true) }
        }
        val id = modelId.lowercase()
        // 已知带视觉的模型族（保守列举，宁可漏判也不要误判成"能看"）
        val visionHints = listOf(
            "gpt-4o", "gpt-4.1", "gpt-4-turbo", "gpt-5", "o1", "o3", "o4",
            "claude-3", "claude-4", "claude-sonnet", "claude-opus", "claude-haiku",
            "gemini", "glm-4v", "glm-4.5v", "qwen-vl", "qwen2-vl", "qwen2.5-vl",
            "internvl", "llava", "pixtral", "step-1v", "yi-vision", "deepseek-vl",
            // DeepSeek 新版把视觉做进了主模型（deepseek-flash 等）；具体以接口声明为准，
            // 这里只是接口没声明时的兜底。
            "deepseek-flash", "deepseek-v4",
        )
        return visionHints.any { id.contains(it) }
    }

    /**
     * 该模型可选的强度档位。
     * @param declaredLevels 官方 /models 声明的档位（如 ["low","high","max"]），传空表示未知
     */
    fun effortsFor(modelId: String, declaredLevels: List<String> = emptyList()): List<ReasoningEffort> {
        // 1) 官方声明优先（容忍官方用词差异：minimal≈low、xhigh≈max、none 不映射）
        if (declaredLevels.isNotEmpty()) {
            val mapped = declaredLevels
                .mapNotNull { wire ->
                    val normalized = normalizeDeclaredLevel(wire) ?: return@mapNotNull null
                    ReasoningEffort.entries.firstOrNull {
                        it != ReasoningEffort.DEFAULT && it.wire.equals(normalized, ignoreCase = true)
                    }
                }
                .distinct()
            if (mapped.isNotEmpty()) return (listOf(ReasoningEffort.DEFAULT) + mapped)
        }

        val id = modelId.lowercase().trim()
        if (id.isEmpty()) return listOf(ReasoningEffort.DEFAULT)
        val bare = id.substringAfterLast('/')  // 去掉 openrouter 风格的 provider 前缀

        return when {
            // xAI Grok：官方只有 low / high
            bare.contains("grok") ->
                listOf(ReasoningEffort.DEFAULT, ReasoningEffort.LOW, ReasoningEffort.HIGH)

            // DeepSeek：官方取值域为 low / high / max（无 medium，与官方 /models 声明一致）
            bare.contains("deepseek") ->
                listOf(ReasoningEffort.DEFAULT, ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.MAX)

            // Claude：扩展思考预算（3.5 及更早不支持）
            isOldClaude(bare) -> listOf(ReasoningEffort.DEFAULT)
            bare.contains("claude") -> allLevels()

            // Gemini：2.5 起支持 thinkingBudget；3.x+ 用 thinkingLevel
            isOldGemini(bare) -> listOf(ReasoningEffort.DEFAULT)
            bare.contains("gemini") -> allLevels()

            // OpenAI 推理模型：gpt-5/6/7、o 系列、codex
            // 官方取值域为 none/minimal/low/medium/high/xhigh/max（随模型不同），
            // 这里给出 low..max，由用户按需选择（不支持的档位端点会报错提示）
            isOpenAiReasoning(bare) -> allLevels()

            // 明确不支持：老 GPT 系列
            isOldOpenAi(bare) -> listOf(ReasoningEffort.DEFAULT)

            // 其余（含智谱/Kimi/通义等未声明时）：显示通用档位而不隐藏，
            // 选择后会随请求发送，由端点自行接受或忽略
            else -> listOf(
                ReasoningEffort.DEFAULT,
                ReasoningEffort.LOW,
                ReasoningEffort.MEDIUM,
                ReasoningEffort.HIGH,
            )
        }
    }

    /** 官方声明档位名的同义词归一；返回 null 表示不映射到任何本地档位。 */
    private fun normalizeDeclaredLevel(wire: String): String? {
        val w = wire.trim().lowercase()
        return when (w) {
            "minimal" -> "low"      // GPT-5 系的 minimal 档映射为 low
            "xhigh" -> "max"        // codex-max 系的 xhigh 档映射为最高
            "none", "default" -> null
            else -> w
        }
    }

    fun effortSource(modelId: String, declaredLevels: List<String> = emptyList()): EffortSource {
        if (declaredLevels.isNotEmpty() &&
            declaredLevels.any { w -> ReasoningEffort.entries.any { it.wire.equals(w.trim(), true) && it != ReasoningEffort.DEFAULT } }
        ) {
            return EffortSource.DECLARED
        }
        val bare = modelId.lowercase().trim().substringAfterLast('/')
        if (bare.isEmpty()) return EffortSource.UNSUPPORTED
        return when {
            bare.contains("grok") || bare.contains("claude") || bare.contains("gemini") ||
                bare.contains("deepseek") || isOpenAiReasoning(bare) -> EffortSource.FAMILY

            isOldClaude(bare) || isOldGemini(bare) || isOldOpenAi(bare) -> EffortSource.UNSUPPORTED
            else -> EffortSource.ASSUMED
        }
    }

    fun isEffortSupported(modelId: String, effort: ReasoningEffort, declaredLevels: List<String> = emptyList()): Boolean =
        effort in effortsFor(modelId, declaredLevels)

    /** UI 是否需要展示强度入口（只有默认档就不展示）。 */
    fun hasEffortOptions(modelId: String, declaredLevels: List<String> = emptyList()): Boolean =
        effortsFor(modelId, declaredLevels).size > 1

    /** 通用档位（默认 + 低/中/高/最高）。 */
    private fun allLevels() = listOf(
        ReasoningEffort.DEFAULT,
        ReasoningEffort.LOW,
        ReasoningEffort.MEDIUM,
        ReasoningEffort.HIGH,
        ReasoningEffort.MAX,
    )

    /** 不含 max 的档位（用于已知上限为 high 的模型族，如 Grok）。 */
    private fun levelsUpToHigh() = listOf(
        ReasoningEffort.DEFAULT,
        ReasoningEffort.LOW,
        ReasoningEffort.MEDIUM,
        ReasoningEffort.HIGH,
    )

    private fun isOpenAiReasoning(bare: String): Boolean =
        Regex("^gpt-[5-9]").containsMatchIn(bare) ||
            Regex("^o[1-9]").containsMatchIn(bare) ||
            bare.contains("codex")

    private fun isOldOpenAi(bare: String): Boolean =
        Regex("^gpt-[1-4]").containsMatchIn(bare) || bare.contains("gpt-3")

    private fun isOldClaude(bare: String): Boolean =
        bare.contains("claude-1") || bare.contains("claude-2") ||
            bare.contains("claude-3-5") || bare.contains("claude-3.5") ||
            bare.contains("claude-3-")

    private fun isOldGemini(bare: String): Boolean =
        bare.contains("gemini-1") || bare.contains("gemini-pro-vision") ||
            bare.contains("gemini-2.0") // 2.0 无 thinking

    /**
     * OpenAI 风格端点实际发送的 `reasoning_effort` 值。
     * 返回 null 表示不该发送此字段（Claude/Gemini 走各自的 thinking 机制，或明确不支持的模型）。
     */
    fun wireEffortFor(modelId: String, effort: ReasoningEffort): String? {
        if (effort == ReasoningEffort.DEFAULT) return null
        val bare = modelId.lowercase().substringAfterLast('/')
        return when {
            bare.contains("grok") ->
                if (effort.ordinal >= ReasoningEffort.HIGH.ordinal) "high" else "low"

            // GPT/Codex 系：官方支持到 max（gpt-5.6+ / codex 系列），原样发送
            isOpenAiReasoning(bare) -> effort.wire

            // Claude / Gemini 用 thinking 预算或档位，不发 reasoning_effort
            bare.contains("claude") || bare.contains("gemini") -> null

            isOldClaude(bare) || isOldGemini(bare) || isOldOpenAi(bare) -> null

            // 未确认的模型：按用户选择原样发送（多数 OpenAI 兼容端点接受或忽略未知字段）
            else -> effort.wire
        }
    }

    /** Claude / Gemini 的 thinking 预算（token）；DEFAULT 返回 null 表示不开启。 */
    fun thinkingBudgetFor(modelId: String, effort: ReasoningEffort): Int? {
        if (effort == ReasoningEffort.DEFAULT) return null
        val bare = modelId.lowercase().substringAfterLast('/')
        val supports = bare.contains("claude") || bare.contains("gemini")
        if (!supports) return null
        if (isOldClaude(bare) || isOldGemini(bare)) return null
        // Gemini 3.x 起改用 thinkingLevel 枚举（旧参数会直接报错），不再返回预算数值
        if (bare.contains("gemini") && geminiUsesThinkingLevel(bare)) return null
        return when (effort) {
            ReasoningEffort.DEFAULT -> null
            ReasoningEffort.LOW -> 2048
            ReasoningEffort.MEDIUM -> 8192
            ReasoningEffort.HIGH -> 16384
            ReasoningEffort.MAX -> 32768
        }
    }

    /**
     * Gemini 3.x 及以后使用 `thinkingLevel` 枚举；2.5 用 `thinkingBudget` 数值。
     * 官方明确：3.5 起旧参数会返回用户错误。
     */
    fun geminiUsesThinkingLevel(modelId: String): Boolean {
        val bare = modelId.lowercase().substringAfterLast('/')
        if (!bare.contains("gemini")) return false
        return Regex("""gemini-(\d+)""").find(bare)
            ?.groupValues?.get(1)?.toIntOrNull()?.let { it >= 3 } == true
    }

    /** Gemini 的 thinkingLevel 取值（仅 3.x+ 使用）。 */
    fun geminiThinkingLevel(effort: ReasoningEffort): String? = when (effort) {
        ReasoningEffort.DEFAULT -> null
        ReasoningEffort.LOW -> "LOW"
        ReasoningEffort.MEDIUM -> "MEDIUM"
        ReasoningEffort.HIGH -> "HIGH"
        // thinkingLevel 枚举最高为 HIGH
        ReasoningEffort.MAX -> "HIGH"
    }

    // ------------------------------------------------------------------
    // 输出长度上限（2026-10 审计 P1-3）
    // ------------------------------------------------------------------

    /**
     * 单次请求的输出 token 上限（保守值）。
     *
     * 为什么需要：请求不带输出上限时完全依赖供应商默认值，长工具参数/长回答会被静默截断
     * （真机 2026-10 出现两次「工具参数不是合法 JSON」，就是参数被输出上限砍断）。
     * 这里宁小勿大：被截断时 AgentLoop 会按 `finish_reason=length` 走"从断点继续"。
     */
    fun maxOutputTokensFor(modelId: String): Int {
        val bare = modelId.lowercase().trim().substringAfterLast('/')
        if (bare.isEmpty()) return DEFAULT_MAX_OUTPUT_TOKENS
        return when {
            bare.contains("claude") -> 8192
            bare.contains("gemini") -> 8192
            isOpenAiReasoning(bare) -> 16_384
            bare.contains("deepseek") -> 8192
            bare.contains("grok") -> 8192
            bare.contains("glm") || bare.contains("qwen") || bare.contains("kimi") -> 4096
            else -> DEFAULT_MAX_OUTPUT_TOKENS
        }
    }

    /**
     * OpenAI 兼容端点里"输出上限"字段用哪个键：
     * - 推理模型（gpt-5/o 系/codex）只认 `max_completion_tokens`；
     * - 官方老 GPT 认 `max_tokens`；
     * - 第三方兼容端点（DeepSeek/GLM/Kimi/中转）**不主动发**，避免被不认识的字段拒绝。
     */
    fun openAiMaxTokensField(modelId: String): String? {
        val bare = modelId.lowercase().trim().substringAfterLast('/')
        return when {
            isOpenAiReasoning(bare) -> "max_completion_tokens"
            Regex("^gpt-3|^gpt-4|^chatgpt").containsMatchIn(bare) -> "max_tokens"
            else -> null
        }
    }

    /** 默认输出上限（未知模型/端点用）。 */
    const val DEFAULT_MAX_OUTPUT_TOKENS = 4096
}
