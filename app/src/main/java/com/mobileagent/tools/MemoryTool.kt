package com.mobileagent.tools

import android.content.Context
import com.mobileagent.memory.LongTermMemory
import com.mobileagent.memory.MemoryFormat
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject

/**
 * 长期记忆写入工具（对标 Eta/OpenClaw 的 memory_write）。
 *
 * 与 remember_preference 的分工：
 * - remember_preference：记**用户纠正与偏好**（experience/，注入预算 2400 字，自动去重/上限）；
 * - memory_write（本工具）：记**长期事实/项目约定/工作习惯**（MEMORY.md，用户可编辑的 markdown，
 *   按预算注入、超预算部分模型自己 read_file）。
 *
 * 只在「记忆」开关打开时可用（ToolRegistry 统一拦），避免"默认关还偷偷写"。
 */
@Singleton
class MemoryTool @Inject constructor(
    @ApplicationContext private val context: Context,
) : AgentTool {

    override val name = "memory_write"
    override val description =
        "向长期记忆 MEMORY.md 追加一条事实。"
    override val parameters = schemaObject(
        properties = mapOf(
            "content" to prop("string"),
        ),
        required = listOf("content"),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val content = args.str("content")?.trim().orEmpty()
        if (content.isEmpty()) return ToolResult.error("缺少 content 参数（要记的那一句话）")
        if (content.length > MemoryFormat.MAX_ENTRY_CHARS) {
            return ToolResult.error("这条太长了（${content.length} 字），请压到一句话再记。")
        }
        val saved = LongTermMemory.append(context, content)
            ?: return ToolResult.error("写入长期记忆失败（磁盘不可写）。")
        val raw = LongTermMemory.read(context)
        return ToolResult.ok(
            "已记入长期记忆（MEMORY.md，共 ${MemoryFormat.countEntries(raw)} 条）。\n" +
                "文件：${LongTermMemory.pathForModel(context)}",
        )
    }
}
