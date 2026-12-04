package com.mobileagent.agent

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 任务清单的会话级归属与生命周期（纯逻辑，可单测）。
 *
 * 背景（Bug 1 修复）：清单只在「该会话确实有任务在跑」时有意义。
 * 旧实现只在「任务被取消」这一条路径上清空清单，于是模型拒绝任务之后，
 * 清单连同 in_progress 的转圈一直留在界面上；切走再切回还会复活。
 *
 * 规则：
 * - todo_write 更新 → 记录到对应会话，**同时落一份"中断快照"到磁盘**；
 * - 任务以任何方式终止（完成 / 失败 / 取消）→ 清空内存清单 **并删掉快照**
 *   （所以正常结束不会留下脏面板）；
 * - 进程被杀（退出软件 / 被系统回收）→ 快照留着 → 下次启动恢复，界面继续显示清单
 *   （用户反馈：跑着任务退出再进，"继续"的时候清单应该还在）；
 * - 会话被删除 / 一键清空历史 → 一并清理。
 */
class TodoStore(private val dir: File? = null) {

    private val byConversation = ConcurrentHashMap<Long, List<TodoItem>>()

    /** todo_write 产生的清单更新。 */
    fun onUpdate(conversationId: Long, items: List<TodoItem>) {
        if (items.isEmpty()) {
            byConversation.remove(conversationId)
            deleteSnapshot(conversationId)
        } else {
            byConversation[conversationId] = items
            saveSnapshot(conversationId, items)
        }
    }

    /** 某会话当前清单（没有则空）。 */
    fun forConversation(conversationId: Long?): List<TodoItem> =
        conversationId?.let { byConversation[it] }.orEmpty()

    /**
     * 任务终止（完成 / 未完成 / 失败 / 取消都会调用）。
     *
     * 2026-11-10：不再无条件清空。只有真正完成（status=="completed"）才删；
     * partial / failed / cancelled 保留本轮清单，用户发「继续」时还能看到哪些没做完。
     */
    fun onRunEnded(conversationId: Long, status: String = "completed") {
        if (status == "completed") {
            byConversation.remove(conversationId)
            deleteSnapshot(conversationId)
        }
    }

    /** 会话被删除时清理。 */
    fun clear(conversationId: Long) {
        byConversation.remove(conversationId)
        deleteSnapshot(conversationId)
    }

    fun clearAll() {
        byConversation.clear()
        runCatching { com.mobileagent.util.SafeFiles.listFiles(dir)?.forEach { it.delete() } }
    }

    /**
     * 恢复上次进程被杀时留下的快照（正常结束的不会有快照）。
     * 返回 会话 id → 清单，调用方用它把界面上的清单补回来。
     */
    fun restoreInterrupted(): Map<Long, List<TodoItem>> {
        val out = LinkedHashMap<Long, List<TodoItem>>()
        val files = runCatching { com.mobileagent.util.SafeFiles.listFiles(dir) }.getOrNull() ?: return out
        files.filter { it.isFile && it.name.startsWith("todo-") && it.name.endsWith(".txt") }.forEach { f ->
            val id = f.name.removePrefix("todo-").removeSuffix(".txt").toLongOrNull() ?: return@forEach
            val items = runCatching {
                f.readLines().mapNotNull { line ->
                    val tab = line.indexOf('\t')
                    if (tab <= 0) null
                    else TodoItem(
                        text = line.substring(tab + 1),
                        status = normalizeTodoStatus(line.substring(0, tab)),
                    )
                }
            }.getOrDefault(emptyList())
            if (items.isEmpty()) {
                runCatching { f.delete() }
            } else {
                byConversation[id] = items
                out[id] = items
            }
        }
        return out
    }

    private fun fileOf(conversationId: Long): File? =
        dir?.let { d -> runCatching { if (!d.exists()) d.mkdirs() }.let { File(d, "todo-$conversationId.txt") } }

    private fun saveSnapshot(conversationId: Long, items: List<TodoItem>) {
        runCatching {
            fileOf(conversationId)?.writeText(items.joinToString("\n") { it.status + "\t" + it.text })
        }
    }

    private fun deleteSnapshot(conversationId: Long) {
        runCatching { fileOf(conversationId)?.takeIf { it.exists() }?.delete() }
    }
}

/** 清单行的展示状态。 */
enum class TodoRowState { DONE, RUNNING, PENDING }

/**
 * 把「清单条目 + 任务是否在运行」映射为界面状态（UI 兜底）。
 *
 * 即使因为某种意外清单没有被及时清掉，只要任务不在运行，
 * in_progress 也只会显示成待办圆圈，而不是永远转圈——保证"已结束就不该有加载动画"。
 */
fun todoRowState(item: TodoItem, running: Boolean): TodoRowState = when {
    item.isDone -> TodoRowState.DONE
    item.isInProgress && running -> TodoRowState.RUNNING
    else -> TodoRowState.PENDING
}