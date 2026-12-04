package com.mobileagent.tools.cloud

import com.mobileagent.tools.RunContextHolder
import com.mobileagent.tools.StreamedAgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import com.mobileagent.tools.bool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * 通用云端任务工具（2026-11-09 通用能力平台）：
 * 能力 id/输入输出由云端 `cloud_env` 清单决定；客户端只负责上传/排队/进度/下载/确认删除。
 *
 * 注意：不接收任意命令；每个能力在服务端是固定适配器。
 * 新增工具只需服务端上架能力，客户端不需要再加一个工具类。
 */
class CloudRunTool(
    private val cloud: CloudBuildTool,
) : StreamedAgentTool {

    override val name: String = "cloud_run"

    override val description: String =
        "在云端环境执行一个能力（编译/构建/逆向分析等）。capability 先用 cloud_env 查 id 与上限；" +
            "path 是手机上的项目/源码目录（分析时目录里放样本即可）。云端按能力自动选工具链，" +
            "不接受任意命令；会上传源码/样本，任务结束后云端删除。" +
            "失败会自动下载完整日志到会话目录 cloud-logs/ 并给根因窗口：先读日志再改，同一个问题两次修不好就停下问用户。" +
            "产物是 zip（报告在 report/ 下）或 APK（install=true 可拉起安装）。" +
            "超过单文件上限会在上传前直接拒绝并给替代方案：不要反复重试同一个大文件，" +
            "改用更轻的能力（如 native_analysis 先摸底）或缩小样本。"

    override val parameters: JsonObject = schemaObject(
        properties = mapOf(
            "capability" to prop("string", "云能力 id（必须先 cloud_env 查询）：reverse_pipeline（一键逆向流水线，APK 直接扔上来）/ android_build / native_build / apk_analysis / native_analysis / binary_analysis / pcap_analysis / protocol_analysis / unity_analysis / ue_analysis / dotnet_analysis / binary_exec / godot_build / dev_build"),
            "path" to prop("string", "项目/源码目录：绝对路径，或相对当前工作区的路径"),
            "install" to prop("boolean", "产物是 APK 时，成功后是否拉起系统安装方式选择（默认 true）"),
            "mode" to prop("string", "部分能力使用：exe=可执行文件，shared=.so（默认 shared，仅 native_build）"),
            "output_name" to prop("string", "部分能力使用：产物文件名（可选）"),
            "options" to prop("object", "能力专用参数：binary_analysis → ghidra_mode/ghidra_targets/ghidra_full_mb/ghidra_chunk_size；binary_exec → exec_target/exec_args/exec_timeout；protocol_analysis → protocol_hint；unity_analysis → il2cpp_so/il2cpp_metadata；ue_analysis → ue_unpack；godot_build → godot_preset/godot_output；dev_build → dev_target/dev_command"),
        ),
        required = listOf("capability", "path"),
    )

    override val risk: ToolRisk = ToolRisk.MEDIUM
    override val timeoutMs: Long = 60 * 60 * 1000L
    override val concurrencySafe: Boolean = false

    override suspend fun execute(args: JsonObject): ToolResult = executeWithStream(args) {}

    override suspend fun executeWithStream(
        args: JsonObject,
        onOutput: suspend (String) -> Unit,
    ): ToolResult = withContext(Dispatchers.IO) {
        val capability = args.str("capability")?.trim()?.lowercase().orEmpty()
        if (capability.isBlank()) {
            return@withContext ToolResult.error("缺少 capability：先调用 cloud_env 查询云端可用能力")
        }
        val path = args.str("path")?.trim().orEmpty()
        if (path.isBlank()) return@withContext ToolResult.error("缺少 path：请传项目/源码目录")
        val install = args.bool("install") ?: true
        val mode = args.str("mode")?.trim()?.lowercase()?.ifBlank { "shared" } ?: "shared"
        val outputName = args.str("output_name")?.trim()?.takeIf { it.isNotBlank() }
        val extra = args["options"] as? JsonObject
        cloud.runCloudTask(capability, path, install, mode, outputName, extra, onOutput)
    }
}
