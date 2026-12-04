package com.mobileagent.agent

import com.mobileagent.tools.RunContextHolder
import java.util.concurrent.ConcurrentHashMap

/**
 * 路线闸门（代码级，不靠提示词自觉）。
 *
 * 背景：真机 A/B 证明"在提示词里写路线门槛"对弱模型无效——它会在 10 秒内直接装 matplotlib。
 * 所以把停车线写进工具返回值：一轮任务里第一次出现昂贵动作时，AgentLoop 不执行，
 * 而是要求模型先用 confirm_route 给出候选方案并经用户确认；用户确认（或本轮说过"你定"）后放行。
 *
 * 研究门槛（2026-10 复审 P0-4②）：confirm_route 前要求"本轮先做过一次外部核实"。
 * 什么算核实：
 * - `web_search` / `web_fetch` / `http_request` / 任意 `browser_*` / `mcp_call` / `mcp_list_tools`
 *   **成功一次**即可（MCP exa 之类的搜索以前不算，导致反复被打回）；
 * - 上述网络工具尝试过但**全部失败/超时**（离线、被墙、域名不可达）→ 自动视为离线，不再卡；
 * - 模型在 reason 里明说"离线/超时/连不上/被墙…"也放行（用户端看不到内部的联网状态）。
 *
 * 状态按会话隔离：最多 5 个会话并发跑任务，不能互相放行。
 */
object RouteGate {

    private data class State(
        var confirmed: Boolean,
        var exempt: Boolean,
        var researchCount: Int = 0,
        /** 网络类研究工具的尝试次数 / 其中失败次数：全失败 = 自动判定离线。 */
        var webAttempts: Int = 0,
        var webFailures: Int = 0,
    )

    /** 研究门槛内部统计（给单测/诊断用，不对外暴露 State）。 */
    data class ResearchStats(
        val researchCount: Int,
        val webAttempts: Int,
        val webFailures: Int,
    )

    private val states = ConcurrentHashMap<Long, State>()
    private val lock = Any()

    /** 会话 id 可能为 null（单测/工具直调）；ConcurrentHashMap 不接受 null key，统一映射到 0。 */
    private fun key(conversationId: Long?): Long = conversationId ?: 0L

    private val EXEMPT_WORDS = listOf("你定", "你看着办", "直接做", "不用问", "别问", "随意")

    /** 会真的去外部取信息的工具：任一成功即算"做过核实"。 */
    private val RESEARCH_TOOLS = setOf(
        "web_search", "web_fetch", "http_request", "mcp_call", "mcp_list_tools",
    )

    /** 其中走公网、可能因网络/被墙失败的工具（用于自动判定离线）。 */
    private fun isWebResearch(toolName: String): Boolean =
        toolName == "web_search" || toolName == "web_fetch" ||
            toolName == "http_request" || toolName.startsWith("browser_")

    private fun isResearchTool(toolName: String): Boolean =
        toolName in RESEARCH_TOOLS || toolName.startsWith("browser_")

    private val OFFLINE_WORDS = listOf(
        "离线", "无法联网", "不联网", "不用查", "无需查", "没有网络", "无网络",
        "超时", "超时失败", "失败", "连不上", "连接失败", "被墙", "无法访问", "网络不可用",
        "offline", "timeout",
    )

    /** 每次用户新一轮任务开始时重置。 */
    fun begin(conversationId: Long?, userText: String?) {
        states[key(conversationId)] = State(confirmed = false, exempt = isExempt(userText))
    }

    /** 运行中用户插话若明确说"你定/直接做"，也放行本轮的昂贵动作。 */
    fun allowByGuidance(conversationId: Long?, text: String?) {
        if (isExempt(text)) states[key(conversationId)]?.exempt = true
    }

    /** confirm_route 成功（用户已选择）后放行。 */
    fun markConfirmed(conversationId: Long? = RunContextHolder.conversationId) {
        states[key(conversationId)]?.confirmed = true
    }

    fun isExempt(conversationId: Long? = RunContextHolder.conversationId): Boolean =
        states[key(conversationId)]?.exempt == true

    fun isConfirmed(conversationId: Long? = RunContextHolder.conversationId): Boolean =
        states[key(conversationId)]?.confirmed == true

    /**
     * 记录一次联网工具调用（供 confirm_route 校验"先调研再定方案"）。
     *
     * @param ok 这次调用是否成功；网络类工具连续/全部失败会被 auto 视为离线。
     */
    fun noteToolCall(conversationId: Long?, toolName: String, ok: Boolean = true) {
        if (!isResearchTool(toolName)) return
        synchronized(lock) {
            states[key(conversationId)]?.let { state ->
                if (isWebResearch(toolName)) {
                    state.webAttempts += 1
                    if (!ok) state.webFailures += 1
                }
                if (ok) state.researchCount += 1
            }
        }
    }

    fun researchCount(conversationId: Long? = RunContextHolder.conversationId): Int =
        states[key(conversationId)]?.researchCount ?: 0

    /** 研究门槛统计（纯读，供单测/诊断）。 */
    fun researchStats(conversationId: Long? = RunContextHolder.conversationId): ResearchStats? {
        val state = states[key(conversationId)] ?: return null
        return synchronized(lock) { ResearchStats(state.researchCount, state.webAttempts, state.webFailures) }
    }

    /**
     * 研究门槛是否已满足：
     * - 用户已确认 / 说过"你定"；
     * - 本轮有过一次成功的外部信息工具（含 MCP/http/browser）；
     * - 或网络类研究工具**尝试过但全部失败**（离线/被墙/超时）→ 自动降级放行。
     */
    fun researchSatisfied(conversationId: Long? = RunContextHolder.conversationId): Boolean {
        val state = states[key(conversationId)] ?: return false
        return synchronized(lock) {
            state.confirmed || state.exempt || state.researchCount > 0 ||
                (state.webAttempts >= 2 && state.webFailures >= state.webAttempts)
        }
    }

    /**
     * 路线确认前的外部核实闸门：本轮还没做有效核实、也没有证据说明离线时，要求先查一次。
     * 离线/用户明确说不用查时允许豁免（写进 reason 即可）。
     */
    fun researchError(conversationId: Long?, reason: String): String? {
        val state = states[key(conversationId)] ?: return null
        if (researchSatisfied(conversationId)) return null
        // 模型在 reason 里明说离线/失败原因：放行（这是用户看不到的网络状态）
        if (OFFLINE_WORDS.any { reason.contains(it, ignoreCase = true) }) return null
        // 双保险：state 里其实已有过联网尝试但都失败 → 放行
        synchronized(lock) {
            if (state.webAttempts >= 2 && state.webFailures >= state.webAttempts) return null
        }
        // 2026-10-28：提示正文搬云端（gate.route_research），本地只留短兜底。
        return CloudText.text(
            "gate.route_research",
            "先做一次外部核实再提交方案；无法联网请在 reason 说明。",
        )
    }

    /**
     * 工具执行前调用：返回非 null 表示这次调用必须被拦下（内容为给模型的停车指令）。
     *
     * 2026-10-27 整改（P0-3）：**闸门关闭**。
     * 真机实测：23 轮里拦 10 次、逼出 7 张确认卡、用户纯等待 107 秒；且"必须先 web_search
     * 才能提交方案"这条会额外制造一轮搜索（模型为了过闸而搜，不是为了办事）。
     * 现在改为「事后提示」：动作照常执行，AgentLoop 在工具结果尾部追加一行说明。
     * 保留本文件与全部状态方法（begin/noteToolCall 等），便于灰度回滚。
     */
    fun blockReason(
        conversationId: Long?,
        toolName: String,
        argsJson: String,
    ): String? = null

    /**
     * 事后提示（替代硬拦截）：昂贵动作执行后给模型一句事实，供它在总结里向用户说明。
     * 返回 null 表示这个动作不需要提示。
     */
    fun postNotice(
        conversationId: Long?,
        toolName: String,
        argsJson: String,
    ): String? {
        val action = HeavyActionDetector.label(toolName, argsJson) ?: return null
        // 2026-10-28：事后提示正文搬云端（gate.heavy_notice），本地只留短兜底。
        return CloudText.text(
            "gate.heavy_notice",
            "（已完成一次「<action>」操作，如改变设备状态请在总结说明。）",
            "action" to action,
        )
    }

    /**
     * 把事后提示拼到工具结果尾部 —— **AgentLoop 回灌工具结果前必须过这一层**。
     *
     * 为什么要有这个函数：2026-10-27 把路线闸门从「硬拦截」降级成「事后提示」，
     * 但 `postNotice()` 加完之后一直没有调用方（只有单测在调），结果 apt/pip 安装、
     * `git clone`、`pm install`、`mount` 这类动作既不拦也不提示 —— 设计只落地了一半。
     * 收敛到这一个纯函数，AgentLoop 只需调一次，也方便单测锁住"别再漏接线"。
     *
     * 规则：只有成功的调用才追加（失败已经在错误里说清楚了）；命不中昂贵动作原样返回。
     */
    fun withNotice(
        conversationId: Long?,
        toolName: String,
        argsJson: String,
        output: String,
        ok: Boolean,
    ): String {
        if (!ok) return output
        val notice = postNotice(conversationId, toolName, argsJson) ?: return output
        if (output.contains(notice)) return output
        return if (output.isEmpty()) notice else output + "\n" + notice
    }

    private fun isExempt(text: String?): Boolean {
        val t = text.orEmpty()
        return EXEMPT_WORDS.any { t.contains(it) }
    }
}
