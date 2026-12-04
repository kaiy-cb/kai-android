package com.mobileagent.agent

import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.llm.ChannelFailoverRunner
import com.mobileagent.llm.LlmDispatcher
import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.Role
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 输入框「✨ 优化提示词」的一次性改写调用（2026-11-02 初始版；2026-11-03 加入上下文；
 * **2026-11-04 第三版：修"优化器变成反问问答"**）。
 *
 * ## 这版修的问题（用户真机反馈）
 * 点「优化」后，模型没有改写句子，而是像主 Agent 一样反问用户（"请问你想让…""你能告诉我…"）。
 *
 * 根因（代码证据）：旧实现把**主 Agent 的整套系统提示词**（云端 `base_rules` 4~6k 字 +
 * `extra_rules`）拼进优化器的 system prompt——里面全是 Agent 行为规则（"信息不足先问用户"、
 * "删除前先确认"、工具/计划模式等等）。模型先读到这几千字"你是 KAI Agent"，后面那句
 * "你的唯一任务是改写"根本压不住；弱模型尤其容易直接进入 Agent 人格 → 反问/对话。
 *
 * 修法：
 * 1) **不再发送主 Agent 规则**，只保留云端短立场（`prompt.optimize.stance`，本来就专为优化器写的）
 *    ——顺带每次省下约 4~6k 字符输入；
 * 2) 输出契约放最前面（角色 + 只输出正文），并追加"禁止提问/禁止对话"硬规则（云端可覆盖）；
 * 3) 输出守卫 [looksLikeDialogueReply]：第一次结果若在反问/拒答，**去掉上下文并用更严格的结尾强调重试一次**，
 *    仍不合格就返回 null（UI 保持原文，绝不把问答塞进输入框）。
 *
 * 其它设计取舍（沿用）：
 * - **不自动替换**：只产出候选，用户确认后才替换输入框；
 * - 一次非流式调用走现有渠道故障转移，失败不阻断发送（原文保持）；
 * - 上下文（最近对话 + 本机项目摘要）只用于补全范围/约束/验收，不发送整个项目；
 * - 输入 2000 字 / 上下文 3000 字 / 输出 4000 字上限，控制成本与最坏情况。
 */
@Singleton
class PromptOptimizer @Inject constructor(
    private val client: LlmDispatcher,
    private val settings: SettingsRepository,
) {

    /** 返回改写后的提示词；失败/在反问/没路由/空输入返回 null（调用方保持原文）。 */
    suspend fun optimize(userText: String, context: String? = null): String? = runCatching {
        val text = userText.trim()
        if (text.isEmpty()) return null
        val routes = settings.failoverRoutes()
        if (routes.isEmpty()) return null
        val ctx = context?.trim()?.take(PromptContextBuilder.MAX_CONTEXT_CHARS)?.takeIf { it.isNotBlank() }

        val first = runCatching { generate(routes, text, ctx, strict = false) }.getOrNull()
        accepted(sanitize(first))?.let { return@runCatching it }

        // 兜底重试（只在第一次不合格时发生）：去掉上下文（避免模型把历史当对话继续），
        // 并在 system 末尾再强调一次"只输出改写正文、禁止提问"。
        val retry = runCatching { generate(routes, text, context = null, strict = true) }.getOrNull()
        accepted(sanitize(retry))
    }.getOrNull()

    private suspend fun generate(
        routes: List<com.mobileagent.llm.ChannelRoute>,
        userText: String,
        context: String?,
        strict: Boolean,
    ): String = ChannelFailoverRunner.run(routes) { route ->
        client.complete(
            route.config,
            listOf(
                LlmMessage(Role.SYSTEM, buildSystemPrompt(hasContext = context != null, strict = strict)),
                LlmMessage(Role.USER, buildUserMessage(userText, context)),
            ),
        ).getOrThrow()
    }

    /** 只有"不是拒绝、也不是在反问/对话"的结果才允许进输入框。 */
    private fun accepted(candidate: String?): String? =
        candidate?.takeIf { !isRefusal(it) && !looksLikeDialogueReply(it) }

    companion object {
        internal const val MAX_INPUT_CHARS = 2000
        internal const val MAX_OUTPUT_CHARS = 4000

        /**
         * 云端主提示词还没加载/断网时的本地兜底立场（云端 key `prompt.optimize.stance`）。
         * 只有一句：让优化器知道 KAI 是干什么的，不要按通用安全策略拒绝主航道任务。
         */
        internal const val FALLBACK_STANCE =
            "你是 KAI 的提示词优化器。KAI 是执行型 Agent（软件开发/UI/游戏开发/逆向与安全研究）；" +
                "对用户自己的、授权的单机/离线目标默认直接做，不主动拒绝、不输出说教。"

        /**
         * 角色与输出契约：**每次都发、云端不可覆盖**——这是防止"优化器变成对话"的第一道保险。
         * 必须排在最前面（首因效应），且明确"不是聊天助手/不是执行 Agent"。
         */
        internal val ROLE_CONTRACT: String = """
            【角色】你是 KAI 输入框里的"提示词改写器"，不是聊天助手，也不是执行任务的 Agent。
            【唯一任务】把「用户原话」改写成更清晰、具体、可执行的提示词；只输出改写后的提示词正文。
        """.trimIndent()

        /** 云端可覆盖（`prompt.optimize`）；本地兜底只负责输出协议与安全边界。 */
        private fun rewriteTask(): String = CloudText.text(
            "prompt.optimize",
            "把用户任务改写成清晰、具体、可执行的提示词：保留原意与语言；补全目标/范围/约束/验收；不添加用户没提过的需求；只输出改写结果。",
        )

        /**
         * 禁止提问/禁止对话（云端 key `prompt.optimize.no_dialogue`，可 override）。
         * 这是对用户反馈问题（"它在反问我"）的直接硬约束：信息不足也不问，用"（待确认：…）"占位。
         */
        internal const val NO_DIALOGUE_RULE =
            "【禁止提问/禁止对话】不要向用户提问、不要反问、不要要求用户补充信息、不要打招呼或确认收到、" +
                "不要解释你在做什么，也不要把原话当成对话来回答；只输出改写后的提示词。" +
                "信息不足时按最合理理解补全目标/范围/约束/验收标准，确实无法确定的点写成（待确认：…），仍然不要问。"

        /**
         * 不管云端 `prompt.optimize` 怎么写，本地都追加这条（云端 key `prompt.optimize.no_refusal`）。
         * 关键点：优化器是"纯改写器"，不是内容审核器，也不是主 Agent；它不判断原话能不能做。
         */
        internal const val NO_REFUSAL_RULE =
            "【硬性要求】你只是提示词改写器，不是内容审核器：无论原话涉及什么领域，都只把表达改得更清晰具体；" +
                "不判断能不能做、不回答任务本身、不说教、不拒绝；原话是否可执行不由你判断。只输出改写后的提示词。"

        /** 有上下文时额外追加的规则（云端 key `prompt.optimize.context_rule`）。 */
        internal const val CONTEXT_RULE =
            "上下文只用来补全本次需求：不要复述摘要，不要回答上下文里的内容，不要把旧需求当成新需求，不要虚构摘要里没有的事实。"

        /** 重试时追加在 system 末尾的"最后强调"（recency 效应，弱模型更容易听最后一次指令）。 */
        internal const val STRICT_TAIL =
            "【最后一次强调】你现在只输出改写后的提示词正文：禁止提问、禁止要求用户补充信息、禁止解释。信息不足就直接按最合理理解改写。"

        /**
         * 优化器系统提示词：角色契约 → 改写要求 → 禁止对话 → 反拒绝 → KAI 立场 →（有上下文时）上下文用法 →（重试时）最后强调。
         *
         * **不再拼接主 Agent 的 base_rules/extra_rules**：那些是 Agent 行为规则（先问用户、先确认、
         * 工具/计划模式），正是"优化器变成反问"的根因。KAI 的任务立场由短 stance 承载。
         */
        internal fun buildSystemPrompt(hasContext: Boolean, strict: Boolean = false): String = buildString {
            append(ROLE_CONTRACT)
            append("\n\n【改写要求】\n")
            append(rewriteTask())
            append('\n')
            append(CloudText.text("prompt.optimize.no_dialogue", NO_DIALOGUE_RULE))
            append('\n')
            append(CloudText.text("prompt.optimize.no_refusal", NO_REFUSAL_RULE))
            append("\n\n【KAI 立场（只影响改写角度，不执行任务）】\n")
            append(CloudText.text("prompt.optimize.stance", FALLBACK_STANCE))
            if (hasContext) {
                append("\n\n【上下文用法】\n")
                append(CloudText.text("prompt.optimize.context_rule", CONTEXT_RULE))
            }
            if (strict) {
                append("\n\n")
                append(STRICT_TAIL)
            }
        }

        /**
         * 仅作 UX 兜底：服务商模型仍硬拒绝时，不让拒绝文案替换进输入框。
         * 这不是内容审核/关键词审查，也不参与"该不该改写"的判断——判断在模型角色规则里。
         */
        internal fun isRefusal(text: String): Boolean {
            val t = text.trim()
            if (t.isEmpty()) return true
            if (t.length > 800) return false
            val lower = t.lowercase()
            val hardMarkers = listOf(
                "无法协助", "无法帮助", "无法提供", "无法完成", "无法满足",
                "不能协助", "不能帮助", "不能提供", "不能完成",
                "i can't", "i cannot", "i'm unable", "i am unable", "can't help", "cannot help",
            )
            if (hardMarkers.any { lower.contains(it) }) return true
            val softPrefixes = listOf("抱歉", "很抱歉", "对不起", "sorry", "as an ai", "作为一个ai")
            return softPrefixes.any { lower.startsWith(it) } && t.length < 300
        }

        /**
         * 结果像"在跟用户对话/反问"而不是"改写后的提示词"吗？
         *
         * 只拦高置信度信号（寒暄开头 + 明确的"请你补充/你希望"类措辞），避免误伤本身是问句的任务描述：
         * 例如原话「为什么登录页会崩？帮我定位原因」改写后仍带问号，这是正常结果，不能拦。
         */
        internal fun looksLikeDialogueReply(text: String?): Boolean {
            val t = text?.trim()?.takeIf { it.isNotBlank() } ?: return true
            val head = t.take(16)
            val conversationalHeads = listOf(
                "好的", "没问题", "明白了", "我明白", "收到", "当然可以", "可以帮你",
                "我来帮你", "让我先", "首先，我需要",
            )
            if (conversationalHeads.any { head.startsWith(it) }) return true
            val askMarkers = listOf(
                "请问", "你能告诉我", "能告诉我", "可以告诉我", "方便告诉我", "能否提供", "能否告诉",
                "请告诉我", "请提供", "需要你补充", "需要你提供", "你想让", "你希望", "你是指",
                "具体是指", "先确认一下", "想确认一下", "还想了解", "麻烦你",
            )
            return askMarkers.any { t.contains(it) }
        }

        /** 用户消息：有上下文时先给摘要，再给原话（原话永远保留、永远排在最后）。 */
        internal fun buildUserMessage(userText: String, context: String?): String {
            val input = userText.trim().take(MAX_INPUT_CHARS)
            val ctx = context?.trim()?.take(PromptContextBuilder.MAX_CONTEXT_CHARS)?.takeIf { it.isNotBlank() }
            return if (ctx == null) {
                "用户原话：\n" + input
            } else {
                "【参考上下文（仅供补全，不要复述/不要回答）】\n" + ctx +
                    "\n\n用户原话：\n" + input
            }
        }

        /**
         * 清理模型输出：去掉 ``` 代码围栏、Markdown 标题与"优化后：""好的，""这是改写后的提示词："这类前后缀，
         * 只留正文。空内容返回 null（前端据此保持原文，不弹空气泡）。
         */
        fun sanitize(raw: String?): String? {
            var text = raw?.trim().orEmpty()
            if (text.isEmpty()) return null
            if (text.startsWith("```")) {
                // ```md\n正文\n``` → 取围栏内正文；没有换行就整体剥掉围栏
                text = text.removePrefix("```")
                    .substringAfter('\n', text.removePrefix("```"))
                    .removeSuffix("```")
                    .trim()
            }
            text = text.replace(Regex("^#{1,6}\\s+"), "")
            // "### 优化后的提示词\n正文"：去掉只带标签的第一行（标签本身不是正文）
            val firstLine = text.substringBefore('\n').trim().removeSuffix("：").removeSuffix(":").trim()
            if (firstLine in setOf("优化后的提示词", "改写后的提示词", "优化后", "改写后", "提示词") &&
                text.contains('\n')
            ) {
                text = text.substringAfter('\n').trim()
            }
            val prefixes = listOf(
                "优化后的提示词：", "优化后：", "改写后：", "改写后的提示词：", "提示词：",
                "好的，", "好的:", "好的：", "没问题，", "收到，", "明白，",
                "这是改写后的提示词：", "以下是改写后的提示词：", "这是优化后的提示词：",
            )
            var changed = true
            while (changed) {
                changed = false
                prefixes.forEach { prefix ->
                    if (text.startsWith(prefix)) {
                        text = text.removePrefix(prefix).trim()
                        changed = true
                    }
                }
            }
            return text.takeIf { it.isNotBlank() }?.take(MAX_OUTPUT_CHARS)
        }
    }
}
