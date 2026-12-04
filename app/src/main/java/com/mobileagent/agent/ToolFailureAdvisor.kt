package com.mobileagent.agent

/**
 * 工具失败分类与换路建议（2026-11-08 P1：失败重试系统化）。
 *
 * 现状：连续失败 2 次才统一提醒"重规划"，但模型往往继续用同一条死路（再超时/再被拒）。
 * 这里按错误文本分五类，给**针对性**的下一步建议；每类每轮任务只提示一次，避免刷屏和烧钱。
 * 纯函数，便于单测；真机接线在 AgentLoop.saveToolResult。
 */
object ToolFailureAdvisor {

    enum class Kind {
        /** 权限 / root / SELinux / 只读文件系统。 */
        PERMISSION,

        /** 超时 / 无响应 / cancelled。 */
        TIMEOUT,

        /** 文件/目录/命令/包不存在。 */
        NOT_FOUND,

        /** 参数非法 / JSON / 缺少必填项。 */
        BAD_ARGS,

        /** 网络/DNS/TLS/HTTP 错误。 */
        NETWORK,

        /** 其它（不提示，交给原有重规划逻辑）。 */
        UNKNOWN,
    }

    fun classify(toolName: String, output: String): Kind {
        val t = output.lowercase()
        return when {
            listOf("permission denied", "eperm", "operation not permitted", "not permitted",
                "selinux", "read-only file system", "root required", "requires root", "权限", "无权限",
                "not allowed to").any { t.contains(it) } -> Kind.PERMISSION
            listOf("timed out", "timeout", "超时", "deadline exceeded", "cancelled", "取消").any { t.contains(it) } ->
                Kind.TIMEOUT
            listOf("no such file", "not found", "does not exist", "不存在", "cannot find", "command not found",
                "package not found", "no such").any { t.contains(it) } -> Kind.NOT_FOUND
            listOf("invalid argument", "invalid json", "bad request", "missing required", "参数", "格式错误",
                "unexpected token", "json parse").any { t.contains(it) } -> Kind.BAD_ARGS
            listOf("network", "dns", "econnrefused", "connection refused", "ssl", "tls", "http 4", "http 5",
                "unreachable", "网络", "connect").any { t.contains(it) } -> Kind.NETWORK
            else -> Kind.UNKNOWN
        }
    }

    /** 针对性建议（null=不提示）。只写"换路方法"，不重复工具说明。 */
    fun advice(kind: Kind, toolName: String): String? = when (kind) {
        Kind.PERMISSION ->
            "【客户端·失败换路】" + toolName + " 被权限拒绝：不要重复同一条命令。优先换到 root/已授权通道，" +
                "或改用用户可读的替代路径；仍然不行就明确告诉用户需要什么授权，再继续可行的部分。"
        Kind.TIMEOUT ->
            "【客户端·失败换路】" + toolName + " 超时：缩小范围（单文件/单目录/加过滤/减少输出），" +
                "或换更快工具；不要原样重试。"
        Kind.NOT_FOUND ->
            "【客户端·失败换路】" + toolName + " 目标不存在：先 list_dir/查包名/确认路径，再重试；" +
                "不要猜路径。"
        Kind.BAD_ARGS ->
            "【客户端·失败换路】" + toolName + " 参数不合法：按工具说明重写参数（必填项/JSON 格式），" +
                "一次只改一个变量再跑。"
        Kind.NETWORK ->
            "【客户端·失败换路】" + toolName + " 网络失败：换镜像/重试一次/改用本地已有资料，" +
                "并把结论标注为未联网验证。"
        Kind.UNKNOWN -> null
    }
}
