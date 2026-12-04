package com.mobileagent.agent

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 「进行中的目标」的文字覆盖（每会话一份，存 `files/goals/conv-<会话id>.json`）。
 *
 * 为什么需要它（2026-11-02 用户反馈）：目标条上显示的应该是**用户自己输入的目标/提示词**，
 * 而不是模型建计划时改写的 goal（模型会把它扩写成一大段，用户看不懂在完成哪个目标）；
 * 而用户点「编辑」改目标文字时，也需要一个地方把改后的文字持久化下来。
 *
 * 展示优先级（见 ChatViewModel.refreshGoal）：
 *   1) 用户编辑过的目标（本 store）
 *   2) 该会话最近一条用户消息
 *   3) 计划文件里的 goal（兜底）
 *
 * 用户发来新消息时覆盖会被清掉（新消息 = 新目标），见 ChatViewModel 的消息流。
 * 设计同 PlanStore：一个会话一个 JSON、`@Synchronized`、先写 `.tmp` 再原子替换、`*In(dir)` 可单测。
 */
@Serializable
data class GoalRecord(
    val conversationId: Long,
    val text: String,
    val updatedAt: Long = 0L,
)

object GoalStore {

    /** 存放目标文件的目录名（在 `context.filesDir` 下）。 */
    const val DIR_NAME = "goals"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun dirOf(context: Context): File = File(context.filesDir, DIR_NAME)

    fun fileOf(dir: File, conversationId: Long): File = File(dir, "conv-$conversationId.json")

    fun fileOf(context: Context, conversationId: Long): File =
        fileOf(dirOf(context), conversationId)

    fun load(context: Context, conversationId: Long): GoalRecord? =
        loadFrom(dirOf(context), conversationId)

    fun save(context: Context, record: GoalRecord) = saveTo(dirOf(context), record)

    fun clear(context: Context, conversationId: Long) = clearIn(dirOf(context), conversationId)

    fun loadFrom(dir: File, conversationId: Long): GoalRecord? = runCatching {
        val file = fileOf(dir, conversationId)
        if (!file.isFile) return null
        json.decodeFromString<GoalRecord>(file.readText())
    }.getOrNull()

    @Synchronized
    fun saveTo(dir: File, record: GoalRecord) {
        if (!dir.isDirectory) dir.mkdirs()
        val target = fileOf(dir, record.conversationId)
        val tmp = File(dir, target.name + ".tmp")
        tmp.writeText(json.encodeToString(record))
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }

    @Synchronized
    fun clearIn(dir: File, conversationId: Long) {
        runCatching { fileOf(dir, conversationId).delete() }
    }
}
