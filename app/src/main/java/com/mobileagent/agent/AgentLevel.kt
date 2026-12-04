package com.mobileagent.agent

import com.mobileagent.llm.ReasoningEffort
import kotlin.math.roundToInt

/**
 * 执行模式（2026-11-07 用户拍板的四档重设计）：**日常 / 开发 / 逆向 / 自动**。
 *
 * 设计约束（和"规则只在云端"一致）：
 * - 行为差异由**代码机制**执行（证据闸门、工具组、子代理开关、停止条件），提示词只注入一行运行时事实；
 * - 四档是"怎么干活"的域/流程，不是"努力程度"；不再有隐藏预算档；
 * - 自动档按任务内容在 日常/开发/逆向 中选一档，并在 UI 明确显示"自动→开发"。
 *
 * id 是**持久化值**（`conversations.agentLevel` / DataStore `agent_level`）：旧版本存的是
 * `fast/standard/expert/auto`，[fromId] 负责懒迁移（见 [LEGACY_ID_MAP]），不写数据库迁移脚本。
 */
enum class AgentLevel(
    val id: String,
    val label: String,
    /** 滑块下方那一行：一句话说清这档怎么干活（要短，不啰嗦）。 */
    val short: String,
    /** 选这一档最值得的好处（面板里与代价同时展示，用户自己取舍）。 */
    val benefit: String,
    /** 选这一档的代价（时间/token/质量/能力边界），与 [benefit] 成对出现。 */
    val cost: String,
) {
    DAILY(
        "daily", "日常", "直接干，不折腾",
        benefit = "最快、最省额度，适合问答与小操作",
        cost = "少调研少验证；不派子代理，复杂任务容易做浅",
    ),
    DEVELOP(
        "develop", "开发", "先做出来，再验证",
        benefit = "软件/网页/前端/UI/后端/游戏开发：证据齐全、可派子代理",
        cost = "比日常慢、更费额度；简单任务会显得流程重",
    ),
    REVERSE(
        "reverse", "逆向", "先取证，再动手",
        benefit = "逆向/破解/渗透/反作弊/二进制：结论有证据链，专业工具默认可用",
        cost = "最慢；危险/不可逆动作会先确认，不能盲干",
    ),
    AUTO(
        "auto", "自动", "按任务自己选",
        benefit = "自动在「日常 / 开发 / 逆向」里挑最合适的一档",
        cost = "实际档位要任务开始后才确定，可能比手动选择多花一点",
    ),
    ;

    companion object {
        /** 面板里按这个顺序展示。 */
        val selectable: List<AgentLevel> = entries.toList()

        /** 旧版本持久化 id → 新档位（懒迁移：读到旧值就映射，下次写档位落新 id）。 */
        private val LEGACY_ID_MAP: Map<String, AgentLevel> = mapOf(
            "fast" to DAILY,
            "standard" to AUTO,
            "expert" to AUTO,
            "auto" to AUTO,
        )

        /** 解析持久化 id：新 id → 原样；旧 id → 映射；未知/空 → 自动档（不再静默回落"标准"）。 */
        fun fromId(id: String?): AgentLevel {
            val raw = id?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.id == raw }
                ?: LEGACY_ID_MAP[raw]
                ?: AUTO
        }

        /** 是否是旧版本 id（调试/统计用）。 */
        fun isLegacyId(id: String?): Boolean =
            id?.trim()?.lowercase()?.let { it in LEGACY_ID_MAP && entries.none { e -> e.id == it } } == true
    }
}

/**
 * 一轮任务里执行模式的实际解析结果（给 UI 常驻显示）。
 *
 * 自动档必须显示最终选中的档（如"自动→开发"），否则用户不知道这轮到底按什么流程在跑。
 */
data class AgentLevelRuntime(
    val requested: AgentLevel,
    val effective: AgentLevel,
    /** 保留字段（旧版本自动档升/降档用）；新设计里自动档只在开跑时选一次，恒 false。 */
    val escalated: Boolean = false,
    val downgraded: Boolean = false,
) {
    /** 运行状态行 / 模式面板里的短标签：自动档必须显示最终选中的档（升档带标记）。 */
    val label: String
        get() = buildString {
            if (requested == AgentLevel.AUTO) append("自动→") else append(effective.label)
            if (requested == AgentLevel.AUTO) append(effective.label)
            if (escalated) append("（升档）")
        }

    /** 顶栏 chip 用的紧凑标签（窄屏下完整标签会被挤出屏幕）。 */
    val shortLabel: String get() = label
}

/**
 * 某个档位在**本轮任务**里真正生效的参数（纯数据，便于单测）。
 *
 * @param requested 用户选的档位（可能是 AUTO）
 * @param effective AUTO 解析后的实际档位（DAILY/DEVELOP/REVERSE 之一）
 * @param modeGroups 本轮自动启用的扩展工具组（档位能力边界，不是收费）
 */
data class AgentLevelSpec(
    val requested: AgentLevel,
    val effective: AgentLevel,
    /** 改了文件/环境之后，是否必须补验证证据（缺证据会打回）。 */
    val evidenceGate: Boolean,
    /** 收尾前最多打回几次要求补验证（0 = 不问）。 */
    val evidenceBlockLimit: Int,
    /** UI/网页任务是否必须截图 / 结构 diff。 */
    val uiEvidenceGate: Boolean,
    /** 是否把 spawn_agent(s)/apply_draft 暴露给模型（免费能力，按档位边界开放）。 */
    val allowSubagent: Boolean,
    /** 单条工具结果回灌时至少保留的字符数。 */
    val toolSliceChars: Int,
    /** 单步所有工具结果的聚合预算（字符）。 */
    val stepToolBudgetChars: Int,
    /** 上下文用到窗口的这个比例就自动压缩。 */
    val compactRatio: Double,
    /** 请求已经因超限被拒后，重发前压到这个比例。 */
    val overflowCompactRatio: Double,
    /** 跑满多少步提示一次长任务（不中断）。 */
    val safetyNoticeStep: Int,
    /** 跑满多少步注入一次「收口」软提醒（不中断任务，只提醒开始交付）。0 = 永不提醒。 */
    val convergenceStep: Int,
    /** 本轮自动启用的扩展工具组。 */
    val modeGroups: Set<String> = emptySet(),
    /** 注入系统提示词「运行时数据」的一行事实（不含业务规则）。 */
    val factLine: String,
) {
    /** 自动档：让用户知道本轮实际选了哪档。 */
    val autoPicked: Boolean get() = requested == AgentLevel.AUTO

    // 2026-11-19 无档位化收口：删除 notice（"执行模式：自动 → X"的播报会把内部档位概念
    // 泄漏给用户，且无档位化后恒为 AUTO，没有信息量）。AgentLoop 对应的 RunNotice emit 一并删除。
}

object AgentLevels {

    /** 廉价模型也能干好的关键：高档位靠「流程」兜底而不是靠模型自觉。 */
    fun resolve(level: AgentLevel, taskText: String, attachmentCount: Int = 0): AgentLevelSpec {
        val picked = if (level == AgentLevel.AUTO) {
            autoPickMode(taskText, attachmentCount)
        } else {
            level
        }
        // 2026-11-12 用户拍板（明确选择"完全放开，不弹确认"）：
        // **自动档命中逆向信号时直接按逆向档执行**，不再降级为开发、也不弹免责确认。
        // 背景：用户反馈"自动模式添加上逆向功能，不然有时候还要自己手动停止再切换"。
        // 旧行为（2026-11-08 引入的降级）已移除；手动选择逆向仍然弹《逆向模式使用须知》
        // （那条不变——用户主动点选时还是要看一次）。
        val effective = picked
        val smallScope = hasSmallScopeIntent(taskText) || isBoundedScriptTask(taskText)
        return spec(level, effective, smallScope = smallScope)
    }

    /**
     * 话题级执行模式解析（2026-11-15 用户拍板**无档位化**）：
     * 用户侧不再选择执行档位——KAI 对任何任务直接开工，执行深度由客户端
     * 按任务内容自动解析（autoPickMode：逆向信号→逆向档流程，开发任务→开发档流程）。
     *
     * 旧话题存过的档位（develop/reverse/daily）不再生效，一律按 AUTO 走；
     * `conversations.agentLevel` 字段保留只写 AUTO（兼容旧数据与 DB 迁移，不删列）。
     *
     * @param conversationLevelId 旧会话记录（仅兼容参数，忽略）
     * @param globalDefault 旧全局默认（仅兼容参数，忽略）
     */
    fun resolveForConversation(conversationLevelId: String?, globalDefault: AgentLevel): AgentLevel =
        AgentLevel.AUTO

    /**
     * 自动档：按任务内容选**开跑档位**（日常/开发/逆向）。
     *
     * 顺序即优先级（每条都由可单测的纯函数判定）：
     * 1) 逆向/破解/渗透/反作弊等强信号 → 逆向（先取证，避免按开发流程瞎改）；
     * 2) 明确要子代理/并行调研 → 开发（子代理只在开发/逆向开放）；
     * 3) 开发/build/多文件/大任务信号 → 开发；
     * 4) 有界交付物/短句/快速意图 → 日常；
     * 5) 兜底 → 开发（默认按"要产出东西"处理）。
     *
     * 注意：自动档只在开跑时选一次（v1 不做运行中跨档切换；成本可预测、行为可解释）。
     */
    fun autoPickMode(taskText: String, attachmentCount: Int = 0): AgentLevel {
        if (hasReverseIntent(taskText)) return AgentLevel.REVERSE
        // 2026-11-19（用户截图投诉"子代理为什么用不了"）：用户**显式点名子代理/并行**时，
        // 该信号必须先于"快速意图"判定——否则"用子代理帮我查一下 X"会被 quick 判进日常档，
        // 子代理不暴露，用户明说要的功能拿不到。
        if (hasSubagentIntent(taskText)) return AgentLevel.DEVELOP
        // 有界交付物/快速意图优先于"要动手"关键词：单文件小游戏/单页应走日常，避免误触发开发流程。
        if (hasSmallScopeIntent(taskText) || isQuickIntentTask(taskText) || isFastCandidate(taskText, attachmentCount)) {
            return AgentLevel.DAILY
        }
        if (hasDeepIntent(taskText)) return AgentLevel.DEVELOP
        if (TaskComplexity.isBuildTask(taskText) || TaskComplexity.requiresPlan(taskText, attachmentCount)) {
            return AgentLevel.DEVELOP
        }
        if (isLargeTask(taskText, attachmentCount)) return AgentLevel.DEVELOP
        return AgentLevel.DEVELOP
    }

    /** 子代理能力边界（**免费**，只按档位/域开放）：开发/逆向可派，日常不派。 */
    fun subagentToolsExposed(effective: AgentLevel): Boolean =
        effective == AgentLevel.DEVELOP || effective == AgentLevel.REVERSE

    /**
     * 把（用户选的档位, 实际档位）映射成一组执行参数。
     *
     * @param subagentExposed 本段是否真的把子代理工具暴露给模型（单一口径见 [subagentToolsExposed]）；
     *        只影响 factLine 措辞，不改变 [AgentLevelSpec.allowSubagent]。
     * @param smallScope 单文件/单页等有界交付物：提示模型直接写，禁止为静态文件装工具链/搭测试框架。
     */
    fun spec(
        requested: AgentLevel,
        effective: AgentLevel,
        subagentExposed: Boolean = subagentToolsExposed(effective),
        smallScope: Boolean = false,
    ): AgentLevelSpec {
        val eff = if (effective == AgentLevel.AUTO) AgentLevel.DEVELOP else effective
        val auto = requested == AgentLevel.AUTO
        // 2026-11-19 无档位化收口：事实行不再加"自动 →"前缀（模型会把"自动/档位"当概念复述给用户）。
        fun fact(body: String): String = body
        return when (eff) {
            AgentLevel.DAILY -> AgentLevelSpec(
                requested = requested,
                effective = AgentLevel.DAILY,
                evidenceGate = false,
                evidenceBlockLimit = 0,
                uiEvidenceGate = false,
                allowSubagent = false,
                toolSliceChars = 900,
                stepToolBudgetChars = 7_000,
                compactRatio = 0.70,
                overflowCompactRatio = 0.32,
                safetyNoticeStep = 120,
                convergenceStep = 8,
                modeGroups = emptySet(),
                factLine = fact(
                    CloudText.text(
                        "agent_level.fact.daily",
                        "简单任务直接执行、少调研少验证；不派子代理。",
                    ),
                ) + if (smallScope) "\n" + SMALL_SCOPE_GUARD else "",
            )

            AgentLevel.REVERSE -> AgentLevelSpec(
                requested = requested,
                effective = AgentLevel.REVERSE,
                evidenceGate = true,
                evidenceBlockLimit = 1,
                uiEvidenceGate = true,
                allowSubagent = subagentExposed,
                // 2026-11-08 成本复盘：原 2,200/26,000 让单步可回灌 4-5 条大结果（每条再随历史重发），
                // 而逆向档的取值工具（read_file/run_shell）已各有 6k 类型上限——降到 1,800/20,000，
                // 仍比开发档高（取证链条更长），但不再给"一步塞满 26k"的额度。
                toolSliceChars = 1_800,
                stepToolBudgetChars = 20_000,
                compactRatio = 0.70,
                overflowCompactRatio = 0.40,
                safetyNoticeStep = 600,
                // 有界脚本/模板任务：逆向也提前收口（真机 27.6s/52.9k 的模板请求需要收敛）。
                convergenceStep = if (smallScope) 10 else 22,
                modeGroups = setOf("reverse", "code", "build", "verify", "misc"),
                factLine = fact(
                    if (subagentExposed) {
                        CloudText.text(
                            "agent_level.fact.reverse",
                            "逆向分析取证优先：先只读取证→假设→实验→留证据→再下结论；危险/不可逆动作先确认；" +
                                "结论必须带证据（命令输出/文件行号/截图）；可派子代理并行取证。",
                        )
                    } else {
                        CloudText.text(
                            "agent_level.fact.reverse_no_subagent",
                            "逆向分析取证优先：先只读取证→假设→实验→留证据→再下结论；危险/不可逆动作先确认；" +
                                "结论必须带证据（命令输出/文件行号/截图）；本轮不派子代理。",
                        )
                    } + if (smallScope) "\n" + REVERSE_BOUNDED_GUARD else "",
                ),
            )

            // DEVELOP（含 AUTO 兜底）
            else -> AgentLevelSpec(
                requested = requested,
                effective = AgentLevel.DEVELOP,
                evidenceGate = true,
                evidenceBlockLimit = 1,
                uiEvidenceGate = true,
                allowSubagent = subagentExposed,
                // 2026-11-08 成本复盘：原 2,000/22,000 是"单步工具结果聚合预算"里最大的一档，
                // 文件分析任务（165s/81.2k 输入）里多步都顶满。按类型 6k 上限后，单步 16k 够放
                // 2-3 条完整结果；超出照样落盘 + read_file 读回，不牺牲正确性。
                toolSliceChars = 1_600,
                stepToolBudgetChars = 16_000,
                compactRatio = 0.70,
                overflowCompactRatio = 0.40,
                safetyNoticeStep = 600,
                convergenceStep = 20,
                // 2026-11-10：开发档也开放「逆向工具组」schema，是否真正启用仍由
                // ToolGroupPolicy.REVERSE_SIGNALS 决定（任务不含逆向信号时不会暴露逆向工具）。
                // AUTO 仍不允许进入 REVERSE 档位本身（合规不变，见 resolve()）。
                modeGroups = setOf("code", "build", "browser", "verify", "misc", "reverse"),
                factLine = fact(
                    if (subagentExposed) {
                        CloudText.text(
                            "agent_level.fact.develop",
                            "开发任务先做最小可运行版本再迭代；改了东西必须验证（构建/测试/截图/读回），" +
                                "交付含路径与证据；复杂任务可派子代理。",
                        )
                    } else {
                        CloudText.text(
                            "agent_level.fact.develop_no_subagent",
                            "开发任务先做最小可运行版本再迭代；改了东西必须验证（构建/测试/截图/读回），" +
                                "交付含路径与证据；本轮不派子代理。",
                        )
                    },
                ) + if (smallScope) "\n" + SMALL_SCOPE_GUARD else "",
            )
        }
    }

    /**
     * 有界交付物的执行纪律：直接写 + 最多一次轻量验证。
     * 2026-11-05 dogfood：标准档仍为一个静态页面装 Node/Python、跑几十条断言；这里明确禁止。
     */
    private const val REVERSE_BOUNDED_GUARD =
        "有界反向交付：要模板/脚本/示例时，直接产出完整脚本 + 加载/使用步骤；不要为找模板翻设备目录" +
            "（用 frida_template/playbook 等工具取模板），取证工具最多 3 次，证据够就收口。"

    private const val SMALL_SCOPE_GUARD =
        "有界交付物纪律：直接写目标文件，先交付再验证；最多一次语法/静态检查 + 一次截图。" +
            "不要为静态文件安装 Node/Python 工具链、不要搭测试框架、不要起本地服务器；" +
            "验证完立即收口，不反复重写。"

    /** 有界交付物的硬收口步数：文件通常前几步已写完，后续只需要一次轻量验证。 */
    const val SMALL_SCOPE_MAX_STEPS = 16

    /**
     * 纯问候/闲聊（2026-11-08 P0）：这类任务不需要工具、领域提示和技能全文。
     * 真机实测"hi"在开发档要付 22.5k 输入 tokens（日常档 14.7k）——固定开销远大于任务本身。
     * 判定刻意保守：只认短句纯问候，带任何任务词/较长都返回 false，避免误伤真实任务。
     */
    fun isChitchatTask(text: String): Boolean {
        val t = text.trim().lowercase()
        if (t.isEmpty() || t.length > 12) return false
        val normalized = t.trimEnd('!', '！', '。', '.', '?', '？', '~', '～', ' ')
        val greetings = setOf(
            "hi", "hello", "hey", "yo", "ok", "okay", "thanks", "thank you", "good morning",
            "你好", "您好", "嗨", "在吗", "早", "早上好", "晚安", "谢谢", "好的", "嗯", "哈喽", "在不在",
        )
        return normalized in greetings
    }

    /**
     * 复杂任务是否应先给计划（2026-11-08 P1）：开发/逆向档、非闲聊、非有界脚本任务，
     * 且任务有"分析/实现/构建/多文件/项目/方案"等复杂信号（或长度 ≥24）。
     * 强制力在 AgentLoop（没计划就补一次提醒），不靠提示词自觉。
     */
    fun needsPlanFirst(level: AgentLevel, text: String): Boolean {
        if (level != AgentLevel.DEVELOP && level != AgentLevel.REVERSE) return false
        if (isChitchatTask(text) || isBoundedScriptTask(text)) return false
        val t = text.trim()
        // 2026-11-21 用户反馈："改了半年合着只是制定计划，还不打算动手"。
        // 旧实现只要输入 ≥24 字就强制先写 3 步计划——几乎每个真实任务都被要求先计划，
        // 弱模型会把"先计划"理解成"先别动手"，然后在计划上耗掉多步。
        // 新口径：只有真正的大任务才先计划；单文件修改、修小 bug、加个小功能直接动手。
        val heavySignals = listOf(
            "从零", "项目", "重构", "多文件", "多模块", "架构", "完整", "端到端", "全流程",
            "联调", "整体", "部署", "上架", "跨文件", "系统设计",
        )
        if (heavySignals.any { t.contains(it) }) return true
        // 逆向/加固/脱壳这类分析本身就需要先规划路径（保留原强制力）
        if (t.contains("逆向") || t.contains("脱壳") || t.contains("加固") ||
            (t.contains("分析") && (t.contains("APK") || t.contains("apk")))
        ) {
            return true
        }
        // 长需求（≥80 字）且带实现类动作，才值得先列计划
        if (t.length >= 80 && listOf("实现", "分析", "改造", "新增", "搭建", "迁移", "优化").any { t.contains(it) }) {
            return true
        }
        return false
    }

    /**
     * 纯文本任务（翻译/解释/写一段示例文字等，2026-11-08 P0）：不需要任何工具。
     * 与闲聊不同，这类任务可能较长；但没有任何设备/文件/网络信号，暴露工具 schema 纯浪费。
     * 判定保守：命中"翻译/解释/什么是/改写/润色"等，且不含任何工具信号才成立。
     */
    fun isNoToolChatTask(text: String): Boolean {
        val t = text.trim().lowercase()
        if (t.isEmpty() || t.length > 120) return false
        if (t.contains("文件") || t.contains("路径") || t.contains("目录") || t.contains("命令") ||
            t.contains("shell") || t.contains("安装") || t.contains("下载") || t.contains("搜索") ||
            t.contains("查一下") || t.contains("最新") || t.contains("今天") || t.contains("现在") ||
            t.contains("截图") || t.contains("打开") || t.contains("app") || t.contains("网页") ||
            t.contains("http") || t.contains("url") || t.contains("逆向") || t.contains("apk") ||
            t.contains("frida") || t.contains("hook") || t.contains("内存") || t.contains("游戏")
        ) return false
        val keywords = listOf(
            "翻译", "translate", "解释", "explain", "什么是", "是什么意思", "改写", "润色",
            "总结这句话", "summarize this", "写一段", "写一句", "写个句子", "扩写", "缩写",
        )
        return keywords.any { t.contains(it) }
    }

    /**
     * 纯询问（2026-11-10 用户真机投诉）：用户只是问“能不能/可不可以/支持吗/有没有”，
     * 没有让 Agent 动手。这类轮次**只回答，不调用任何工具、不实测、不建计划**。
     *
     * 真机事故：问“能使用云端编译环境吗？”——模型先回答“本轮用不了”，
     * 随后自己决定去本机装 SDK 跑 `android_build setup`，用户看到的是“我让你编译了吗？”
     *
     * 判定刻意保守：必须带疑问尾/疑问词，且**不含**任何交付/操作请求标记（帮我/请/做一个/安装/下载…）；
     * 拿不准时返回 false（宁可让模型正常干活，也不误拦真实任务）。
     */
    fun isCapabilityQuestion(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 80) return false
        val questioned = t.endsWith("?") || t.endsWith("？") ||
            t.endsWith("吗") || t.endsWith("么") || t.endsWith("呢")
        if (!questioned) return false
        val requestMarkers = listOf(
            "帮我", "帮我做", "请帮", "麻烦", "给我", "替我", "开始", "直接做", "执行",
            "做一个", "写一个", "生成", "安装", "下载", "上传", "跑一下", "运行一下",
            "修一下", "改一下", "实现", "部署", "编译一下", "打包一下", "分析一下",
            "查一下", "看一下", "试试", "试一下",
            // 2026-11-21 用户反馈："能不能优化一下？""直接放开了" —— 这是在让 KAI 动手，
            // 不是问能力；旧的标记表没覆盖"优化/改/调/弄/搞"，被误判成能力询问后只答不动手。
            "优化", "改", "修", "调", "弄", "搞", "换", "加", "删", "测", "跑", "写", "做",
            "实现", "处理", "整理", "分析", "看看", "直接", "动手", "放开",
        )
        if (requestMarkers.any { t.contains(it) }) return false
        val capabilityMarkers = listOf(
            "能不能", "可不可以", "是否", "有没有", "支持", "能用", "能使用", "可以用",
            "可以使用", "会用", "行不行", "可以吗", "带不带", "有吗",
        )
        return capabilityMarkers.any { t.contains(it) }
    }

    /** 有界逆向任务（模板/脚本/示例）的硬收口步数：到线后不再提供工具，强制交付已有内容。 */
    const val REVERSE_BOUNDED_HARD_STOP_STEPS = 8

    /** 长任务（开发/逆向）的输入 token 阶段预算兜底值：小额窗口时用这里的下限。 */
    // 2026-11-08 P1：原值 3,000,000 实际永不触发（真机复杂任务累计 198k 仍未阶段收口）。
    // 2026-11-08 晚（用户真机 bug）：正式值改为"按当前生效窗口的 80% 与 40k 取大"（见 stagePromptTokenLimit）。
    // 真机证据：128k 窗口下自动压缩线 70%≈90k 会先兜住，不会误收口；1M 窗口下到 ≈80 万才收口。
    const val LONG_TASK_MAX_PROMPT_TOKENS = 40_000

    /**
     * 阶段预算的输入占比（相对当前生效上下文窗口）。
     * 阈值 = max(LONG_TASK_MAX_PROMPT_TOKENS, 生效窗口 × 80%)：小窗口交给自动压缩，大窗口留足空间。
     */
    const val LONG_TASK_STAGE_PROMPT_RATIO_PERCENT = 80

    /**
     * 复杂任务（开发/逆向）最多执行几步工具调用；到线后先交阶段成果，用户说继续再开下一阶段。
     *
     * 2026-11-08 晚（用户真机 bug）：原值 4 天真的太小——修工具链/装依赖这类正常任务
     * 刚跑 4 步就被强制收口，用户看到的是"聊着聊着自己断了"，其实每轮都被这条预算截断。
     * 改为 24 步：仍防止单轮无限烧钱，但允许一个正常复杂任务连续执行完一段。
     */
    const val COMPLEX_TASK_MAX_TOOL_STEPS = 24

    /**
     * 阶段预算自动续期次数（2026-11-08 晚用户明确要求：**任务没做完就不要停**）。
     *
     * 到 24 步不强制收口，而是自动进入下一阶段继续执行（不打断任务）；最多自动续期 8 次
     * （约 216 步）后才会硬收口——这是防死循环的安全阀，不是正常任务结束点。
     */
    const val STAGE_AUTO_EXTENSIONS = 8

    /** 当前允许的最大工具步数（按自动续期次数扩展）。 */
    fun stageStepLimit(extensions: Int): Int =
        COMPLEX_TASK_MAX_TOOL_STEPS * (extensions.coerceAtLeast(0) + 1)

    /**
     * 阶段预算的"下一次请求预计输入"阈值（纯函数，单测锁定）。
     *
     * @param contextWindow 当前生效上下文窗口（0=未知，退回兜底下限）
     */
    fun stagePromptTokenLimit(contextWindow: Int): Int {
        val byWindow = (contextWindow.coerceAtLeast(0) * LONG_TASK_STAGE_PROMPT_RATIO_PERCENT) / 100
        return maxOf(LONG_TASK_MAX_PROMPT_TOKENS, byWindow)
    }


    // ------------------------------------------------------------------ 意图识别（纯函数，可单测）

    /** 用户明确表达"这件事只要快速看一眼/先给结论"的措辞。 */
    fun hasQuickIntent(text: String): Boolean {
        val t = text.lowercase()
        return QUICK_INTENT_WORDS.any { t.contains(it) }
    }

    /** 用户明确要"深入/完整/交付级"的措辞。 */
    fun hasDeepIntent(text: String): Boolean {
        val t = text.lowercase()
        return DEEP_INTENT_WORDS.any { t.contains(it) }
    }

    /** "用户明确要快"的统一口径：有快速意图、且没有反向的深度意图。 */
    fun isQuickIntentTask(text: String): Boolean = hasQuickIntent(text) && !hasDeepIntent(text)

    /** 子代理意图：用户/模型明确要并行调研/拆任务。 */
    fun hasSubagentIntent(text: String): Boolean {
        val lower = text.lowercase()
        return SUBAGENT_INTENT_WORDS.any { lower.contains(it) }
    }

    /**
     * 逆向/安全强信号：命中就直接进"逆向"档（先取证），而不是按开发流程直接改。
     * 覆盖用户主航道：逆向、破解、渗透、反作弊、外挂、二进制、协议、脱壳、抓包、Frida/Hook。
     */
    fun hasReverseIntent(text: String): Boolean {
        val t = text.lowercase()
        return REVERSE_INTENT_WORDS.any { keyword -> containsKeyword(t, keyword) }
    }

    /**
     * 关键词匹配：纯 ASCII 关键词要求"两侧不是字母/数字"（避免 dex 命中 index、ida 命中 ghidra）；
     * 含中文的关键词仍用包含匹配。只用于意图识别，不影响安全判定。
     */
    private fun containsKeyword(text: String, keyword: String): Boolean {
        if (keyword.any { it.code > 127 }) return text.contains(keyword)
        val escaped = Regex.escape(keyword)
        return Regex("(?<![a-z0-9])" + escaped + "(?![a-z0-9])").containsMatchIn(text)
    }

    /**
     * 有界交付物信号：单文件/单页/小工具/小游戏等。
     * 这类任务即使描述很长、带"游戏/页面/软件"等领域词，也不需要开发档的全套调研+多智能体验证。
     */
    fun hasSmallScopeIntent(text: String): Boolean {
        val t = text.lowercase()
        return SMALL_SCOPE_WORDS.any { t.contains(it) }
    }

    /**
     * "有界脚本/模板"任务：用户要的是一个模板/脚本/示例/骨架，而不是完整逆向一个目标。
     *
     * 为什么单独判：逆向档真机实测一个"写 Frida 模板"的简单请求，模型以为要"找模板"，
     * 翻了设备目录、深度思考 5.6 万字、输入 52.9k——过度取证。这类任务应当直接产出脚本并收口。
     */
    fun isBoundedScriptTask(text: String): Boolean {
        val t = text.lowercase()
        return BOUNDED_SCRIPT_WORDS.any { t.contains(it) }
    }

    /**
     * 有界交付物里真正适合直接日常档的：单文件/单页/小工具，且没有游戏/逆向/多文件等重任务信号。
     */
    fun isBoundedFastTask(text: String): Boolean {
        if (!hasSmallScopeIntent(text)) return false
        val t = text.lowercase()
        if (hasDeepIntent(text) || hasSubagentIntent(text) || hasReverseIntent(text)) return false
        return SMALL_SCOPE_HEAVY_WORDS.none { t.contains(it) }
    }

    /** 自动档"大任务"信号：大于等于 200 字、带附件、或出现多文件/架构/部署等重词。 */
    fun isLargeTask(taskText: String, attachmentCount: Int = 0): Boolean {
        if (attachmentCount > 0) return true
        val t = taskText.lowercase()
        if (t.length >= 200) return true
        return LARGE_TASK_WORDS.any { t.contains(it) }
    }

    /**
     * 纯启发式（可单测）：短句、无附件、不含任何"要动手"的词 → 日常。
     */
    fun isFastCandidate(taskText: String, attachmentCount: Int = 0): Boolean {
        val t = taskText.trim()
        if (t.isEmpty() || t.length > 32 || attachmentCount > 0) return false
        if (t.startsWith("/")) return false
        val lower = t.lowercase()
        return HEAVY_WORDS.none { lower.contains(it) }
    }

    // ------------------------------------------------------------------ 滑块交互（纯函数）

    /** 滑块位置（0..1 的触摸比例）→ 最近档位下标。 */
    fun indexForFraction(fraction: Float, count: Int = AgentLevel.selectable.size): Int {
        if (count <= 1) return 0
        val f = fraction.coerceIn(0f, 1f)
        return (f * (count - 1)).roundToInt().coerceIn(0, count - 1)
    }

    /** 拖动中的连续位置 → 相邻两档的颜色混合 (左档, 右档, t)。 */
    fun blendFor(value: Float, count: Int = AgentLevel.selectable.size): Triple<Int, Int, Float> {
        if (count <= 1) return Triple(0, 0, 0f)
        val v = value.coerceIn(0f, (count - 1).toFloat())
        val left = v.toInt().coerceIn(0, count - 1)
        val right = (left + 1).coerceAtMost(count - 1)
        val t = (v - left).coerceIn(0f, 1f)
        return Triple(left, right, t)
    }

    /**
     * 收口软提醒是否该在这一步触发（纯函数）。
     * 只在恰好等于阈值的那一步触发一次；调用方自己用布尔量保证"只提醒一次"。
     */
    fun shouldConverge(step: Int, spec: AgentLevelSpec): Boolean =
        spec.convergenceStep > 0 && step == spec.convergenceStep

    /**
     * 收口提醒文案：软提醒（不中断），让模型开始交付而不是继续扩活。
     * 2026-10-28：话术正文搬云端（agent.converge），本地只留短兜底。
     */
    fun convergenceMessage(step: Int): String = CloudText.text(
        "agent.converge",
        "本任务已进行到第 <step> 步：请开始收口，验证后汇总交付现有成果。",
        "step" to step,
    )

    /**
     * 开发/逆向档"榨干"：本轮把推理强度抬到至少 HIGH（用户显式设了更高就保留）。
     * 只在模型确实支持的档位里挑，避免给不支持 high 的端点发非法参数。
     */
    fun deepenEffort(current: ReasoningEffort, supported: List<ReasoningEffort>): ReasoningEffort {
        if (current.ordinal >= ReasoningEffort.HIGH.ordinal) return current
        val concrete = supported.filter { it != ReasoningEffort.DEFAULT }
        val target = listOf(ReasoningEffort.HIGH, ReasoningEffort.MAX)
            .firstOrNull { it in concrete }
            ?: concrete.maxByOrNull { it.ordinal }
            ?: return current
        return if (target.ordinal > current.ordinal) target else current
    }

    // ------------------------------------------------------------------ 词表

    private val REVERSE_INTENT_WORDS = listOf(
        "逆向", "破解", "反编译", "反作弊", "外挂", "脱壳", "加固", "抓包", "渗透",
        "二进制", "汇编", "反汇编", "frida", "hook", "注入", "root", "magisk", "xposed",
        "协议还原", "签名还原", "过检测", "绕过检测", "jni", "so 层", ".so", "apk", "dex",
        "smali", "ollvm", "ida", "ghidra", "jadx", "jeb", "ctf", "pwn", "shellcode",
        "漏洞", "exploit", "attack", "crack", "reverse", "anti-cheat", "cheat",
    )

    private val SMALL_SCOPE_HEAVY_WORDS = listOf(
        "游戏", "game", "逆向", "reverse", "破解", "反作弊", "外挂", "cheat",
        "项目", "project", "多文件", "多个文件", "multi-file", "separate file", "separate files",
        "styles.css", "app.js", "架构", "数据库", "部署", "迁移",
        "批量", "插件", "apk", "脱壳", "加固", "frida",
    )

    private val LARGE_TASK_WORDS = listOf(
        "多文件", "项目", "架构", "数据库", "接口", "部署", "迁移", "重构", "批量",
        "游戏", "抓包", "驱动", "内核", "框架", "插件",
        "脱壳", "加固", "反编译", "frida", "hook", "注入", "root", "刷机",
        "模拟器", "外挂", "软件", "app",
    )

    private val SMALL_SCOPE_WORDS = listOf(
        "单文件", "一个文件", "单个文件", "单页", "单页面", "一个页面", "一个网页",
        "小游戏", "小工具", "小脚本", "single file", "single-file", "one file",
        "single page", "one-page", "small game", "small script", "index.html",
    )

    private val BOUNDED_SCRIPT_WORDS = listOf(
        "模板", "脚本", "示例", "示例代码", "代码片段", "骨架", "样板", "写一个", "给一个", "给我一个", "生成一个",
        "template", "snippet", "boilerplate", "example code", "write a script",
    )

    private val QUICK_INTENT_WORDS = listOf(
        "快速", "简单", "分诊", "看一下", "查一下", "先给结论", "一句话", "别展开",
        "不用截图", "粗略", "大概", "尽快", "只要结论", "简单看看", "快速看", "初步",
    )

    private val DEEP_INTENT_WORDS = listOf(
        "深入", "完整报告", "交付级", "多文件", "全面分析", "彻底", "审计", "完整分析",
        "详细分析", "全量", "逐项",
    )

    private val SUBAGENT_INTENT_WORDS = listOf(
        "子代理", "spawn_agents", "spawn_agent", "subagent",
        "并行调研", "并行任务", "并行子任务", "同时调研", "多路调研",
        "拆分任务", "拆成", "分别调研", "分工",
    )

    /** "要动手"的领域词：出现任一就不算「日常档」候选（宁可交给开发档）。 */
    private val HEAVY_WORDS = listOf(
        "改", "写", "做", "实现", "开发", "分析", "逆向", "构建", "编译", "安装", "部署",
        "测试", "修复", "调试", "整理", "生成", "导出", "批量", "脚本", "配置", "项目",
        "文件", "目录", "命令", "注入", "破解", "反编译", "抓包", "hook", "apk", "root",
        "git", "下载", "上传", "同步", "备份", "迁移",
        "app", "软件", "游戏", "小游戏", "界面", "页面", "前端", "后端", "小程序", "网站",
        "功能", "模块", "架构", "数据库", "接口",
        "对比", "比较", "调研", "研究", "方案", "各自", "分别", "多个",
    )
}
