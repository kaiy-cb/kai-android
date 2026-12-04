package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 提示词优化器的输出清理 + 上下文拼装 + **反对话守卫**（2026-11-04 第三版）。
 *
 * 用户反馈：点「优化」后模型在反问他，而不是改写句子。根因是旧实现把主 Agent 的整套
 * 系统提示词（base_rules/extra_rules）拼给了优化器；这版不再发送，并加输出守卫。
 */
class PromptOptimizerTest {

    @Test
    fun `plain text passes through`() {
        assertEquals("修复登录页崩溃并跑测试", PromptOptimizer.sanitize("修复登录页崩溃并跑测试"))
    }

    @Test
    fun `code fences are stripped`() {
        assertEquals("修复登录页", PromptOptimizer.sanitize("```md\n修复登录页\n```"))
        assertEquals("修复登录页", PromptOptimizer.sanitize("```\n修复登录页\n```"))
    }

    @Test
    fun `common prefixes are stripped`() {
        assertEquals("给计时器加暂停", PromptOptimizer.sanitize("优化后的提示词：给计时器加暂停"))
        assertEquals("给计时器加暂停", PromptOptimizer.sanitize("改写后：给计时器加暂停"))
        // 2026-11-04：模型先寒暄再给正文时，寒暄不能进输入框
        assertEquals("给计时器加暂停", PromptOptimizer.sanitize("好的，给计时器加暂停"))
        assertEquals("给计时器加暂停", PromptOptimizer.sanitize("好的，这是改写后的提示词：给计时器加暂停"))
        assertEquals("给计时器加暂停", PromptOptimizer.sanitize("### 优化后的提示词\n给计时器加暂停"))
    }

    @Test
    fun `blank output returns null`() {
        assertNull(PromptOptimizer.sanitize(null))
        assertNull(PromptOptimizer.sanitize("   "))
        assertNull(PromptOptimizer.sanitize("```\n```"))
    }

    @Test
    fun `user message includes context before the original text`() {
        val message = PromptOptimizer.buildUserMessage(
            userText = "帮我优化 UI",
            context = "会话：KAI\n最近对话：\n用户：输入框排版不好看",
        )
        assertTrue(message.contains("【参考上下文"))
        assertTrue(message.contains("不要复述/不要回答"))
        assertTrue(message.contains("输入框排版不好看"))
        assertTrue(message.contains("用户原话：\n帮我优化 UI"))
        assertTrue(message.indexOf("参考上下文") < message.indexOf("用户原话"))
    }

    @Test
    fun `user message without context stays as plain original`() {
        val message = PromptOptimizer.buildUserMessage("帮我优化 UI", null)
        assertFalse(message.contains("参考上下文"))
        assertEquals("用户原话：\n帮我优化 UI", message)
    }

    @Test
    fun `context and input are capped`() {
        val message = PromptOptimizer.buildUserMessage(
            userText = "u".repeat(5000),
            context = "c".repeat(8000),
        )
        assertTrue(message.contains("u".repeat(PromptOptimizer.MAX_INPUT_CHARS)))
        assertFalse(message.contains("u".repeat(PromptOptimizer.MAX_INPUT_CHARS + 1)))
        assertTrue(message.contains("c".repeat(PromptContextBuilder.MAX_CONTEXT_CHARS)))
        assertFalse(message.contains("c".repeat(PromptContextBuilder.MAX_CONTEXT_CHARS + 1)))
    }

    @Test
    fun `context rule tells model not to copy history or invent facts`() {
        assertTrue(PromptOptimizer.CONTEXT_RULE.contains("不要复述"))
        assertTrue(PromptOptimizer.CONTEXT_RULE.contains("不要回答上下文"))
        assertTrue(PromptOptimizer.CONTEXT_RULE.contains("旧需求"))
        assertTrue(PromptOptimizer.CONTEXT_RULE.contains("不要虚构"))
    }

    @Test
    fun `system prompt carries role contract and anti dialogue rule`() {
        val prompt = PromptOptimizer.buildSystemPrompt(hasContext = false)
        // 角色必须钉死"不是聊天助手/不是执行 Agent"，且只输出改写正文
        assertTrue(prompt.contains("提示词改写器"))
        assertTrue(prompt.contains("不是聊天助手"))
        assertTrue(prompt.contains("只输出改写后的提示词"))
        // 反对话规则是本次用户反馈问题的直接修复
        assertTrue(prompt.contains(PromptOptimizer.NO_DIALOGUE_RULE))
        assertTrue(prompt.contains("禁止提问"))
        assertTrue(prompt.contains("待确认"))
        // 反拒绝与 KAI 立场仍在（不能因为去 Agent 化又变回"按通用安全策略拒绝"）
        assertTrue(prompt.contains(PromptOptimizer.NO_REFUSAL_RULE))
        assertTrue(prompt.contains(PromptOptimizer.FALLBACK_STANCE))
        assertFalse(prompt.contains(PromptOptimizer.CONTEXT_RULE))
        assertFalse(prompt.contains(PromptOptimizer.STRICT_TAIL))
    }

    @Test
    fun `strict retry adds final reminder and context rule only when needed`() {
        val strict = PromptOptimizer.buildSystemPrompt(hasContext = true, strict = true)
        assertTrue(strict.contains(PromptOptimizer.CONTEXT_RULE))
        assertTrue(strict.contains(PromptOptimizer.STRICT_TAIL))
        assertTrue(strict.trimEnd().endsWith(PromptOptimizer.STRICT_TAIL))
    }

    @Test
    fun `clarifying replies are detected as dialogue not rewrite`() {
        listOf(
            "请问你想让这个功能支持哪些平台？",
            "好的，我来帮你优化：你能告诉我具体是哪个页面吗？",
            "你能告诉我你想用什么语言实现吗？",
            "需要你补充一下目标设备，我才能改写。",
            "没问题，先确认一下：你是要改登录页还是注册页？",
        ).forEach { reply ->
            assertTrue("应识别为反问/对话：$reply", PromptOptimizer.looksLikeDialogueReply(reply))
        }
    }

    @Test
    fun `legitimate rewrites are not mistaken for dialogue`() {
        // 原话本身是问句时，改写结果仍可带问号——不能误伤
        val rewrittenQuestion = "为什么登录页会崩？请定位根因并修复，给出复现步骤与验证方式。"
        assertFalse(PromptOptimizer.looksLikeDialogueReply(rewrittenQuestion))
        val rewrittenSensitive = "帮我做一款单机游戏的外挂练习工具：先分析目标游戏的内存结构，再给出可运行的注入脚本，" +
            "并说明测试环境与回滚方式。"
        assertFalse(PromptOptimizer.looksLikeDialogueReply(rewrittenSensitive))
        assertFalse(PromptOptimizer.looksLikeDialogueReply("给计时器加暂停：暂停后时间不再累加，再次点击继续。"))
    }

    @Test
    fun `optimize wires the dialogue guard and strict retry`() {
        // 接线守卫：反对话规则/重试必须真的在 optimize 路径上，不能只是几个没被调用的纯函数。
        val candidates = listOf(
            java.io.File("src/main/java/com/mobileagent/agent/PromptOptimizer.kt"),
            java.io.File("app/src/main/java/com/mobileagent/agent/PromptOptimizer.kt"),
        )
        val src = candidates.firstOrNull { it.isFile }?.readText()
        assertTrue("找不到 PromptOptimizer.kt（工作目录=${java.io.File(".").absolutePath}）", src != null)
        assertTrue("必须有反对话守卫", src!!.contains("looksLikeDialogueReply(it)"))
        assertTrue("第一次不合格必须用严格模式重试一次", src.contains("strict = true"))
        assertTrue("重试结果也必须过守卫", src.contains("accepted(sanitize(retry))"))
        assertTrue("不能再把主 Agent 规则（base_rules）拼给优化器（旧 bug 根因）", !src.contains("promptBaseRules"))
    }

    @Test
    fun `refusal outputs are detected and never become the suggestion`() {
        assertTrue(PromptOptimizer.isRefusal("抱歉，我无法协助制作游戏外挂。"))
        assertTrue(PromptOptimizer.isRefusal("I can't help with that request."))
        assertTrue(PromptOptimizer.isRefusal("   "))
        // 正常改写结果（即使提到外挂）不能误判为拒绝
        assertFalse(
            PromptOptimizer.isRefusal(
                "帮我做一款单机游戏的外挂练习工具：先分析目标游戏的内存结构，再给出可运行的注入脚本，" +
                    "并说明测试环境与回滚方式。",
            ),
        )
        // 正常长文本里出现“无法”也不该误判（只对短拒绝文档生效）
        assertFalse(PromptOptimizer.isRefusal("要求：如果接口无法返回，记录错误并重试。".repeat(40)))
    }
}
