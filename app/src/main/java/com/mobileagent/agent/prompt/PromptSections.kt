package com.mobileagent.agent.prompt

/**
 * 系统提示词「有序段落」与渲染器（P1.2，思路参考 DeepSeek Harness 的
 * `PromptSection` / `PromptContext` 设计——MIT，未复制其代码，按 KAI 场景重写）。
 *
 * 为什么要有这一层（而不是继续一个几百行的 `buildString`）：
 * 1. **可插拔**：每段有稳定的 `name` / `order`，未来云端片段或插件可以按顺序插进空档，
 *    渲染逻辑不用改；同名段注册是错误（直接失败，不会悄悄覆盖）。
 * 2. **缓存可算**：STABLE 段是跨轮稳定前缀；[AssembledPrompt.stablePrefixChars] 给出
 *    "这段稳定前缀有多少字符"的显式口径，为 prompt cache / 未来把易变段（STEP）移出 system、
 *    改放消息尾部运行时快照留出结构。
 * 3. **字节可验**：渲染是纯函数（排序确定、空行节奏统一），迁移前后可用 SHA-256 黄金基线逐字节对账。
 *
 * 纪律：**文案一个字都不在这里改**。段落化只改变"块与块之间怎么连接"，渲染结果必须与
 * 旧 `buildString` 逐字节一致（由 `SystemPromptParityTest` 的黄金基线锁定）。
 */
enum class PromptStability {
    /**
     * 跨轮稳定前缀：整轮任务内不变、跨轮也（基本）不变。
     * 必须连续出现在最前面——[PromptAssembler] 会校验；缓存断点优先落在这个前缀里。
     */
    STABLE,

    /** 每轮任务内固定、下一轮可能变（设备/模式/技能/工作区/能力目录…）。 */
    RUN,

    /** 轮内可能变（历史省略条数、当前时间…）。放最尾，未来可整体移出 system 改成消息尾部快照。 */
    STEP,
}

/**
 * 一段系统提示词。
 *
 * @property name 稳定契约名（日志/测试/未来按名字过滤替换都依赖它；不要随文案改）。
 * @property order 升序拼接；同 order 按 [name] 字典序，保证渲染确定性。建议以 100 为步长留空档。
 * @property stability 稳定度分级，见 [PromptStability]；STABLE 必须排在最前且连续。
 * @property text 段落原文。**允许（且有时必须）以换行结尾**：渲染是逐字节保真的，
 *   这里不做任何 trim；段间空行由 [PromptAssembler] 统一负责。
 */
data class PromptSection(
    val name: String,
    val order: Int,
    val stability: PromptStability,
    val text: String,
)

/**
 * 一次装配的结果。
 *
 * @property rendered 最终 system prompt 文本（段间空一行、结尾一个换行；无段时为空串）。
 * @property stablePrefixChars [rendered] 开头由连续 STABLE 段贡献的字符数（含 STABLE 段之间的分隔符）。
 *   注意：**不含**最后一个 STABLE 段之后的分隔符/文档结尾换行——前缀口径只认"段自己的渲染量"。
 * @property sections 实际参与渲染的段（已丢弃空段、已按 order/name 排序）。
 *   未来"把 STEP 段移出 system"可直接 `sections.filter { it.stability != STEP }` 再交给
 *   [PromptAssembler.assemble]，不需要新的渲染入口。
 */
data class AssembledPrompt(
    val rendered: String,
    val stablePrefixChars: Int,
    val sections: List<PromptSection>,
) {
    /** 稳定前缀本体（`rendered` 的前 [stablePrefixChars] 个字符）；跨轮应逐字节不变。 */
    val stablePrefix: String get() = rendered.substring(0, stablePrefixChars)
}

/**
 * 把有序段落渲染成 system prompt 的唯一入口。
 *
 * 渲染规则（全部是硬契约，黄金基线锁死）：
 * - 空段（[PromptSection.text] 只有空白）丢弃；
 * - 按 order 升序，相同 order 按 name 字典序（不依赖传入顺序 → 确定性）；
 * - 同名段抛 [IllegalArgumentException]（注册/装配错误，不静默覆盖）；
 * - 段间分隔符为 [SEPARATOR]（两个换行 = 一个空行），文档结尾一个 [TERMINATOR] 换行；
 * - STABLE 段必须连续出现在最前面，否则抛 [IllegalArgumentException]（否则稳定前缀没有意义）。
 */
object PromptAssembler {

    /** 段间分隔符：两个换行 = 一个空行（与旧 `buildString` 的 `appendLine(); appendLine(...)` 节奏一致）。 */
    const val SEPARATOR: String = "\n\n"

    /** 文档结尾换行：旧 `buildString` 最后一次调用必是 `appendLine`，输出总以单个换行结尾。 */
    private const val TERMINATOR: String = "\n"

    fun assemble(sections: List<PromptSection>): AssembledPrompt {
        // 1) 同名段是装配错误：直接失败（DSH 同约定），不能静默保留其中一个。
        val seenNames = HashSet<String>(sections.size)
        for (section in sections) {
            require(seenNames.add(section.name)) { "系统提示词段落名称重复：${section.name}" }
        }
        // 2) 空段丢弃（text 只有空白 = 没有内容，不应产生空行）。
        val effective = sections.filter { it.text.isNotBlank() }
        // 3) 确定性排序：order 升序；相同 order 按 name 字典序。
        val sorted = effective.sortedWith(compareBy<PromptSection> { it.order }.thenBy { it.name })
        // 4) 稳定前缀必须连续：一旦出现 RUN/STEP，后面不允许再有 STABLE。
        var unstableSeen = false
        for (section in sorted) {
            if (section.stability == PromptStability.STABLE) {
                require(!unstableSeen) {
                    "STABLE 段必须连续出现在最前面：${section.name} 排在了 RUN/STEP 段之后"
                }
            } else {
                unstableSeen = true
            }
        }
        // 5) 渲染：段间一个空行，结尾一个换行；无有效段时为空串（不加结尾换行）。
        val rendered = if (sorted.isEmpty()) {
            ""
        } else {
            sorted.joinToString(SEPARATOR) { it.text } + TERMINATOR
        }
        return AssembledPrompt(rendered, leadingStableLength(sorted), sorted)
    }

    /** 开头连续 STABLE 段的渲染长度（段文本 + STABLE 段之间的分隔符；不含任何后续分隔符）。 */
    private fun leadingStableLength(sorted: List<PromptSection>): Int {
        var chars = 0
        var count = 0
        for (section in sorted) {
            if (section.stability != PromptStability.STABLE) break
            if (count > 0) chars += SEPARATOR.length
            chars += section.text.length
            count++
        }
        return chars
    }
}
