package com.mobileagent.tools

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 用户提问闸门（对应 ask_user 工具）。
 *
 * 与 [ApprovalGate] 的区别：审批是「允许/拒绝」二选一，提问是「从选项里选一个」或「自由输入」。
 * Agent 挂起等待；用户点选项或在输入框回文字即唤醒。
 */
@Singleton
class QuestionGate @Inject constructor() {

    data class Option(val label: String, val description: String)

    /**
     * 一次提问的结果。
     *
     * [answered] 必须显式区分"用户真的答了"与"系统替它结束的"：
     * - 任务被停止 → `"（任务已取消，用户未作答）"`，answered=false；
     * - 被新问题取代 → `"（上一个问题已被新问题取代）"`，answered=false。
     * 调用方（例如 confirm_route）不能用"拿到一段文字"就当成用户同意
     * （2026-10 复审 P0-4③：用户取消路线确认却把昂贵动作放行了）。
     */
    data class Answer(val text: String, val answered: Boolean)

    /**
     * 多题模式里的一道题。
     *
     * [multiple] 多选：用户可选多个（"要哪些功能"），单选用于互斥选择（"做哪种类型"）。
     * [defaultLabel] 默认值：用户点"跳过"时用它；也用来在界面上标"推荐"。
     */
    data class Question(
        val title: String,
        val options: List<Option>,
        val multiple: Boolean = false,
        val defaultLabel: String? = null,
    )

    data class Pending(
        val id: Long,
        val question: String,
        val options: List<Option>,
        val conversationId: Long? = null,
        /**
         * 非空 = 多题模式：UI 应该在卡片内分页展示（左右切换），
         * 用户答完一次性提交（[QuestionGate.answer] 收一段拼好的文本）。
         * 为空 = 老的单题模式，[question]/[options] 就是全部内容。
         */
        val questions: List<Question> = emptyList(),
    )

    private val lock = Any()
    private var counter = 0L
    private data class Waiter(val id: Long, val completion: CompletableDeferred<Answer>)
    private val deferred = HashMap<Long?, Waiter>()

    private val _pending = MutableStateFlow<Pending?>(null)
    val pending: StateFlow<Pending?> = _pending
    private val _pendingByConversation = MutableStateFlow<Map<Long?, Pending>>(emptyMap())
    val pendingByConversation: StateFlow<Map<Long?, Pending>> = _pendingByConversation.asStateFlow()

    /** 挂起等待用户作答；返回用户选择的选项文案或自由输入内容（兼容旧调用方）。 */
    suspend fun ask(
        question: String,
        options: List<Option>,
        conversationId: Long? = RunContextHolder.conversationId,
    ): String = askForAnswer(question, options, conversationId).text

    /** 同 [ask]，但显式告诉调用方"用户到底有没有作答"（取消/被取代时 answered=false）。 */
    suspend fun askForAnswer(
        question: String,
        options: List<Option>,
        conversationId: Long? = RunContextHolder.conversationId,
        questions: List<Question> = emptyList(),
    ): Answer {
        val completion = CompletableDeferred<Answer>()
        val (id, replaced) = synchronized(lock) {
            counter += 1
            val newId = counter
            val pending = Pending(newId, question, options, conversationId, questions)
            val previous = deferred.put(conversationId, Waiter(newId, completion))
            _pendingByConversation.update { it + (conversationId to pending) }
            refreshGlobalPendingLocked()
            newId to previous
        }
        replaced?.completion?.complete(Answer("（上一个问题已被新问题取代）", answered = false))
        return try {
            completion.await()
        } finally {
            synchronized(lock) {
                val current = deferred[conversationId]
                if (current?.id == id && current.completion === completion) {
                    deferred.remove(conversationId)
                    if (_pendingByConversation.value[conversationId]?.id == id) {
                        _pendingByConversation.update { it - conversationId }
                    }
                    refreshGlobalPendingLocked()
                }
            }
        }
    }

    /**
     * 多题一次性呈现（2026-10-27）。
     *
     * 与 [ask] 的区别：卡片里一次展示全部问题（左右切换），用户答完**一次提交**，
     * 之后任务视为已确认，不再逐题追问。
     *
     * 返回的 [Answer.text] 是拼好的多行文本（"Q1 …：答案"），直接塞给模型即可。
     */
    suspend fun askMany(
        questions: List<Question>,
        intro: String = "",
        conversationId: Long? = RunContextHolder.conversationId,
    ): Answer {
        if (questions.isEmpty()) return Answer("", answered = true)
        if (questions.size == 1) {
            val q = questions.first()
            return askForAnswer(q.title, q.options, conversationId)
        }
        return askForAnswer(
            question = intro.ifBlank { questions.first().title },
            options = questions.first().options,
            conversationId = conversationId,
            questions = questions,
        )
    }

    /** 用户回答了（点选项或输入自由文本）。 */
    fun answer(text: String, conversationId: Long? = _pending.value?.conversationId, requestId: Long? = null): Boolean =
        synchronized(lock) {
            val waiter = deferred[conversationId] ?: return@synchronized false
            if (requestId != null && waiter.id != requestId) return@synchronized false
            waiter.completion.complete(Answer(text, answered = true))
        }

    /** 任务被取消时唤醒等待者，避免永久挂起（answered=false：这不是用户的回答）。 */
    fun cancelAll(conversationId: Long? = null) {
        val cancelled = synchronized(lock) {
            if (conversationId == null) {
                val all = deferred.values.toList()
                deferred.clear()
                _pending.value = null
                _pendingByConversation.value = emptyMap()
                all
            } else {
                val removed = deferred.remove(conversationId)
                if (removed != null && _pendingByConversation.value[conversationId]?.id == removed.id) {
                    _pendingByConversation.update { it - conversationId }
                }
                refreshGlobalPendingLocked()
                listOfNotNull(removed)
            }
        }
        cancelled.forEach { it.completion.complete(Answer("（任务已取消，用户未作答）", answered = false)) }
    }

    private fun refreshGlobalPendingLocked() {
        _pending.value = _pendingByConversation.value.values.maxByOrNull { it.id }
    }
}
