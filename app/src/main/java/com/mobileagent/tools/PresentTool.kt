package com.mobileagent.tools

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** 一条声明的交付（DSH `PresentedFile` 的 KAI 版：文件当前内容仍在原路径）。 */
data class PresentedFile(
    /** 绝对路径（相对工作区的输入已解析）。 */
    val path: String,
    /** 模型给的说明（可选，≤200 字）。 */
    val description: String? = null,
)

/**
 * 本轮交付物登记表（内存、按会话隔离）。
 *
 * 移植自 DSH `deliverables/tool-present`（MIT）：
 * 模型通过 `present` 工具声明"这一轮交付了什么文件"，供 UI 渲染交付卡片 / 后续证据链使用。
 * 不复制文件内容、不做快照——文件留在原路径（与 DSH 的 `PresentedFile` 语义一致）。
 */
object DeliverablesStore {

    private val byConversation = ConcurrentHashMap<Long, MutableList<PresentedFile>>()

    fun register(conversationId: Long, files: List<PresentedFile>): List<PresentedFile> {
        val list = byConversation.computeIfAbsent(conversationId) {
            java.util.Collections.synchronizedList(ArrayList())
        }
        list.addAll(files)
        return list.toList()
    }

    fun list(conversationId: Long): List<PresentedFile> =
        byConversation[conversationId]?.toList().orEmpty()

    fun clear(conversationId: Long) {
        byConversation.remove(conversationId)
    }

    /** 测试用。 */
    fun clearAll() {
        byConversation.clear()
    }
}

/**
 * `present` 工具：声明本轮交付文件（移植自 DSH `tool-present`，MIT）。
 *
 * - 输入：`{"files":[{"path":"...","description":"..."}]}`（1~20 个）；
 * - 路径：绝对路径，或相对当前工作区的路径（`WorkspaceHolder.workspace`）；
 * - 校验：文件必须存在且可读（**不许假交付**）；不合格的文件进"未登记"列表而不是静默失败；
 * - 结果：写入 [DeliverablesStore]（按会话隔离），工具结果回显已登记清单。
 */
class PresentTool : AgentTool {

    override val name = "present"

    override val description = "声明本轮交付给用户的文件（相对工作区或绝对路径），供界面展示交付清单。"

    override val risk: ToolRisk = ToolRisk.LOW

    override val parameters = schemaObject(
        properties = mapOf(
            "files" to buildJsonObject {
                put("type", "array")
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("path") { put("type", "string") }
                        putJsonObject("description") { put("type", "string") }
                    }
                    putJsonArray("required") { add(JsonPrimitive("path")) }
                }
            },
        ),
        required = listOf("files"),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val conversationId = RunContextHolder.conversationId
            ?: return ToolResult.error("当前不在会话中，无法登记交付物")
        val array = args["files"] as? JsonArray
            ?: return ToolResult.error("缺少 files 数组")
        if (array.isEmpty()) return ToolResult.error("files 不能为空")
        if (array.size > MAX_FILES) return ToolResult.error("一次最多声明 $MAX_FILES 个交付文件")

        val workspace = WorkspaceHolder.workspace
        val accepted = ArrayList<PresentedFile>()
        val problems = ArrayList<String>()

        for (element in array) {
            val obj = element as? JsonObject
            if (obj == null) {
                problems += "非对象元素"
                continue
            }
            val rawPath = (obj["path"] as? JsonPrimitive)?.content?.trim().orEmpty()
            if (rawPath.isBlank()) {
                problems += "path 为空"
                continue
            }
            val resolved = resolve(workspace, rawPath)
            if (resolved == null) {
                problems += "$rawPath（文件不存在或不可读）"
                continue
            }
            val description = (obj["description"] as? JsonPrimitive)?.content
                ?.trim()
                ?.take(MAX_DESCRIPTION_CHARS)
                ?.ifBlank { null }
            accepted += PresentedFile(resolved, description)
        }

        if (accepted.isEmpty()) {
            return ToolResult.error("没有可登记的交付文件：" + problems.joinToString("；"))
        }
        DeliverablesStore.register(conversationId, accepted)
        val text = buildString {
            append("已登记 ").append(accepted.size).append(" 个交付文件：")
            accepted.forEach { file ->
                append("\n- ").append(file.path)
                file.description?.let { append("（").append(it).append("）") }
            }
            if (problems.isNotEmpty()) append("\n未登记：").append(problems.joinToString("；"))
        }
        return ToolResult.ok(text)
    }

    private fun resolve(workspace: String?, raw: String): String? {
        val candidate = if (File(raw).isAbsolute) File(raw) else {
            val root = workspace?.trim().takeUnless { it.isNullOrBlank() } ?: return null
            File(root, raw)
        }
        val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        if (!canonical.isFile) return null
        // 2026-11-08 真机：write_file 走 root 兜底时，App 可能读不到自己刚写的文件（/storage FUSE 权限），
        // canRead()=false 会让 present 把真实交付误判为"不存在"，模型只能道歉。
        // 现在放宽为：可读，或文件确实存在且有大小（元数据可 stat）。仍然拒绝目录/不存在/0 字节不可读文件。
        if (!canonical.canRead() && canonical.length() <= 0) return null
        return canonical.absolutePath
    }

    private companion object {
        const val MAX_FILES = 20
        const val MAX_DESCRIPTION_CHARS = 200
    }
}
