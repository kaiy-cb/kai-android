package com.mobileagent.tools

import android.content.Context

/**
 * 审批前的**规则表检查**：让用户定的规则真正生效。
 *
 * 三种结果：
 * - [Outcome.Allowed] 命中 allow → **直接执行，不打扰用户**（这是规则表的主要价值：
 *   常干的事只用同意一次）
 * - [Outcome.Denied]  命中 deny  → 直接拒绝，连问都不问（用户写过"永不允许"）
 * - [Outcome.Ask]     没命中      → 交给原有风险表判（行为与加规则表之前完全一致）
 */
object RuleGate {

    sealed interface Outcome {
        data object Allowed : Outcome
        data object Denied : Outcome
        data object Ask : Outcome
    }

    /**
     * @param argument 用来匹配规则的字符串：命令类传命令，下载类传 url
     */
    fun check(
        context: Context,
        toolName: String,
        argument: String,
    ): Outcome {
        val parsed = PermissionRules.load(context)
        return when (PermissionRules.decide(parsed.rules, toolName, argument).action) {
            PermissionRules.Action.ALLOW -> Outcome.Allowed
            PermissionRules.Action.DENY -> Outcome.Denied
            PermissionRules.Action.ASK -> Outcome.Ask
        }
    }

    /**
     * 生成「以后这类不再问」要写的规则行，并**立刻落盘**。
     *
     * 只允许写 allow —— 不做"记住拒绝"：拒绝一次通常是因为**这一次的后果不合适**，
     * 不代表"这类永远不做"。要永不许，用户自己去 permissions.txt 写 deny（那里更明确）。
     */
    suspend fun rememberAllow(context: Context, toolName: String, argument: String): String {
        val pattern = PermissionRules.suggestPattern(toolName, argument)
        val line = "allow " + toolName + " " + pattern
        PermissionRules.append(context, line)
        return line
    }
}
