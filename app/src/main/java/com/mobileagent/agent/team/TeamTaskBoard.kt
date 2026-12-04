package com.mobileagent.agent.team

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 团队任务板操作失败（消息已是用户/模型可读的中文；工具层直接回给模型）。 */
class TeamBoardException(message: String) : Exception(message)

/**
 * 团队共享任务板 / 成员信箱的**生产门面**（DSH `agent-team` 的 KAI 版，MIT）。
 *
 * 职责边界（S11：一个值只表达一个事实）：
 * - 纯逻辑（DAG 校验/CAS/ready/写范围重叠）在 [SharedTaskLogic]；
 * - 物理持久化（只追加 JSONL/fsync/半截行容忍）在 [TeamBoardLog]；
 * - 这里只做：**加载/缓存 + 每会话串行化的读-改-写 + 持久化失败不污染内存态**。
 *
 * 为什么按 conversationId 隔离：KAI 的"团队"总是挂在某个对话下（主对话=Lead），
 * 子代理与主对话共享同一个 conversationId（RunContextHolder），所以同一任务板天然跨子代理共享。
 *
 * 为什么 durability 优先：DSH 对任务变更的语义是"先落盘再返回"（持久化未确认时明确报错）。
 * 这里 append 失败就返回 failure、不改内存缓存——宁可本次操作失败，也不让"界面上有、
 * 重启后没有"的半提交状态出现。
 */
class TeamTaskBoard(private val dir: File) {

    private val log = TeamBoardLog(dir)

    private data class BoardState(
        val tasks: Map<Int, SharedTask>,
        val mails: List<TeamMail>,
    ) {
        fun withTask(task: SharedTask): BoardState = copy(tasks = tasks + (task.id to task))
        fun withMail(mail: TeamMail): BoardState = copy(mails = (mails + mail).takeLast(MAX_MAILS))
    }

    private val mutexes = ConcurrentHashMap<Long, Mutex>()
    private val cache = ConcurrentHashMap<Long, BoardState>()

    /**
     * 任务板文件版本/格式不认识（未来版本写入、或文件被替换）时标记：**只读不写**。
     * 与"磁盘写失败"分开上报（排查时不能把"版本不兼容"误判成"磁盘不可用"）。
     */
    private val incompatible = ConcurrentHashMap.newKeySet<Long>()

    private fun incompatibleFailure(): Result<Nothing> = Result.failure(
        TeamBoardException("任务板文件版本不兼容（可能由不同版本写入），本次未修改。可换一个新对话重新开始。"),
    )

    /**
     * 读-改-写串行化：同一会话同一时刻只允许一个变更（CAS 才有意义）。
     * 不同会话互不影响（团队按会话隔离）。
     */
    private fun mutexFor(conversationId: Long): Mutex =
        mutexes.getOrPut(conversationId) { Mutex() }

    /** 只读：任务板视图（按 id 升序、不含已删除）。读失败/不兼容返回空列表（旁路不能拖垮聊天）。 */
    suspend fun list(conversationId: Long): List<SharedTaskView> = withContext(Dispatchers.IO) {
        runCatching { SharedTaskLogic.views(state(conversationId).tasks) }.getOrDefault(emptyList())
    }

    /** 只读：单个任务视图（含已删除墓碑？不：删除后 get 返回 null，避免模型重开墓碑）。 */
    suspend fun get(conversationId: Long, id: Int): SharedTaskView? = withContext(Dispatchers.IO) {
        runCatching { SharedTaskLogic.get(state(conversationId).tasks, id) }.getOrNull()
    }

    /** 创建任务；成功返回 revision=1 的完整快照。 */
    suspend fun create(
        conversationId: Long,
        request: SharedTaskLogic.CreateRequest,
    ): Result<SharedTask> = withContext(Dispatchers.IO) {
        if (conversationId in incompatible) return@withContext incompatibleFailure()
        mutexFor(conversationId).withLock {
            val current = state(conversationId)
            when (val result = SharedTaskLogic.create(current.tasks, request)) {
                is SharedTaskLogic.CreateResult.Rejected -> Result.failure(TeamBoardException(result.message))
                is SharedTaskLogic.CreateResult.Ok -> {
                    if (!log.appendTask(conversationId, result.task, created = true)) {
                        return@withLock Result.failure(TeamBoardException("任务板写入失败（磁盘不可用），本次未创建。"))
                    }
                    cache[conversationId] = current.withTask(result.task)
                    Result.success(result.task)
                }
            }
        }
    }

    /** CAS 变更；失败返回带当前 revision 的冲突信息，模型可重新 list/get 后重试。 */
    suspend fun update(
        conversationId: Long,
        request: SharedTaskLogic.UpdateRequest,
    ): Result<SharedTask> = withContext(Dispatchers.IO) {
        if (conversationId in incompatible) return@withContext incompatibleFailure()
        mutexFor(conversationId).withLock {
            val current = state(conversationId)
            when (val result = SharedTaskLogic.update(current.tasks, request)) {
                is SharedTaskLogic.UpdateResult.Rejected -> Result.failure(TeamBoardException(result.message))
                is SharedTaskLogic.UpdateResult.Ok -> {
                    if (!log.appendTask(conversationId, result.task, created = false)) {
                        return@withLock Result.failure(
                            TeamBoardException("任务板写入失败（磁盘不可用），本次变更未生效。"),
                        )
                    }
                    cache[conversationId] = current.withTask(result.task)
                    Result.success(result.task)
                }
            }
        }
    }

    /** 发一条团队信箱消息（from/to 为成员名；to=null 表示广播）。 */
    suspend fun sendMail(
        conversationId: Long,
        from: String,
        to: String?,
        text: String,
    ): Result<TeamMail> = withContext(Dispatchers.IO) {
        val normalized = SharedTaskLogic.normalizeMailText(text)
            ?: return@withContext Result.failure(TeamBoardException("消息正文为空，未发送。"))
        if (conversationId in incompatible) return@withContext incompatibleFailure()
        val sender = from.trim().take(64).ifBlank { "lead" }
        val target = to?.trim()?.take(64)?.ifBlank { null }
        mutexFor(conversationId).withLock {
            val current = state(conversationId)
            val id = SharedTaskLogic.nextMailId(current.mails)
            val mail = TeamMail(id = id, from = sender, to = target, text = normalized, at = System.currentTimeMillis())
            if (!log.appendMail(conversationId, mail)) {
                return@withLock Result.failure(TeamBoardException("信箱写入失败（磁盘不可用），本次未发送。"))
            }
            cache[conversationId] = current.withMail(mail)
            Result.success(mail)
        }
    }

    /** 读最近 [limit] 条信箱消息（旧→新）；`to` 过滤（null=全部）。 */
    suspend fun readMail(conversationId: Long, limit: Int = 20, to: String? = null): List<TeamMail> =
        withContext(Dispatchers.IO) {
            runCatching {
                val mails = state(conversationId).mails
                val filtered = if (to == null) mails else mails.filter { it.to == null || it.to == to }
                filtered.takeLast(limit.coerceIn(1, MAX_MAILS))
            }.getOrDefault(emptyList())
        }

    /** 载入一次并缓存（缓存是写路径的读模型；下次进程启动从 JSONL 重放）。 */
    private fun state(conversationId: Long): BoardState =
        cache.getOrPut(conversationId) {
            val read = log.read(conversationId)
            if (read.incompatible) incompatible.add(conversationId)
            BoardState(
                tasks = read.tasks.associateBy { it.id },
                mails = read.mails,
            )
        }

    private companion object {
        /** 信箱保留上限（内存/读取侧；日志是证据不删）。 */
        const val MAX_MAILS = 200
    }
}
