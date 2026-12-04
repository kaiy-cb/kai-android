package com.mobileagent.tools

import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * `apply_draft` 的纯逻辑：解析参数 + 校验"草稿路径必须在会话的 subagent-drafts/ 下"。
 *
 * 背景：`spawn_agents(mode=draft)` 让子代理并行起草文件，草稿只写进会话暂存区；
 * 主 Agent 用这个工具把草稿**一步**落到目标路径（仍走审批/检查点/回滚），
 * 避免"read_file 读全文 → write_file 重写"这种容易只落一半的两步操作。
 */
object ApplyDraftSpec {

    data class Entry(
        val stagedPath: String,
        val targetPath: String,
        val overwrite: Boolean,
    )

    data class Parsed(
        val entries: List<Entry>,
        val error: String? = null,
    )

    /** 一次最多应用多少个草稿（防止一个工具调用里塞几十个写操作）。 */
    const val MAX_FILES = 12

    fun parse(args: JsonObject): Parsed {
        val raw = args["files"]
        val array = raw as? JsonArray
            ?: return Parsed(emptyList(), "files 必须是数组：[{\"staged_path\":\"…\",\"target_path\":\"…\"}]")
        if (array.isEmpty()) return Parsed(emptyList(), "files 不能为空")
        if (array.size > MAX_FILES) return Parsed(emptyList(), "一次最多应用 $MAX_FILES 个文件（收到 ${array.size} 个）")
        val entries = ArrayList<Entry>(array.size)
        array.forEachIndexed { index, element ->
            val obj = element as? JsonObject ?: return@forEachIndexed
            val staged = (obj["staged_path"] as? JsonPrimitive)?.content?.trim().orEmpty()
            val target = (obj["target_path"] as? JsonPrimitive)?.content?.trim().orEmpty()
            if (staged.isEmpty() || target.isEmpty()) {
                return Parsed(emptyList(), "第 ${index + 1} 项缺少 staged_path 或 target_path")
            }
            if (!staged.startsWith("/")) {
                return Parsed(emptyList(), "staged_path 必须是绝对路径（来自 spawn_agents 报告里的草稿路径）：$staged")
            }
            if (!target.startsWith("/") && !target.startsWith("~")) {
                return Parsed(
                    emptyList(),
                    "target_path 应该是绝对路径或 ~/ 开头（工作区/家目录）：$target",
                )
            }
            val overwrite = when (val flag = obj["overwrite"]) {
                is JsonPrimitive -> flag.content.equals("true", ignoreCase = true)
                else -> false
            }
            entries += Entry(staged, target, overwrite)
        }
        if (entries.isEmpty()) return Parsed(emptyList(), "没有可应用的草稿（每个条目都要有 staged_path 和 target_path）")
        return Parsed(entries)
    }

    /**
     * 草稿必须真的来自本会话的 `subagent-drafts/` 目录（防止主 Agent 用任意文件当草稿，
     * 绕开"子代理只读"的边界）。canonical 路径比较，防 `..`/符号链接。
     */
    fun isInsideDraftsRoot(draftsRoot: File, stagedPath: String): Boolean {
        val root = runCatching { draftsRoot.canonicalPath }.getOrNull() ?: return false
        val staged = runCatching { File(stagedPath).canonicalPath }.getOrNull() ?: return false
        val prefix = if (root.endsWith(File.separator)) root else root + File.separator
        return staged.startsWith(prefix)
    }
}
