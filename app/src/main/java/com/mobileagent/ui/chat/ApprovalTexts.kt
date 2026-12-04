package com.mobileagent.ui.chat

/**
 * 审批卡标题的人话化（2026-11-16 体验审计 P0）：标题不再直接显示内部工具名（`run_shell`），
 * 而是告诉用户**这是要干什么**；run_shell 追加命令首词（如「要在手机上运行命令 · pm」），
 * 用户不看详情也能大致判断。纯函数，可单测。
 */
object ApprovalTexts {

    private val LABELS: Map<String, String> = mapOf(
        "run_shell" to "要在手机上运行命令",
        "write_file" to "要写入文件",
        "edit_file" to "要修改文件",
        "apply_patch" to "要应用代码补丁",
        "apply_draft" to "要落盘子代理写的草稿",
        "download_file" to "要下载文件",
        "frida_run" to "要向目标 App 注入脚本",
        "frida_deploy" to "要部署/启动 Frida 服务",
        "mem_ops" to "要读写其他应用的内存",
        "apk_repack_lab" to "要重打包/修改 APK",
        "dex_dump" to "要从运行中的 App 提取代码",
        "android_build" to "要构建 APK",
        "git_commit" to "要提交代码",
        "git_checkpoint" to "要创建回滚检查点",
        "http_request" to "要向外部服务器发请求",
        "terminal_run" to "要在终端里执行命令",
        "tap" to "要点按屏幕",
        "swipe" to "要滑动屏幕",
        "input_text" to "要输入文字",
        "press_key" to "要按系统按键",
        "open_app" to "要打开应用",
        "browser_click" to "要在网页上点击",
        "browser_input" to "要在网页里输入",
        "spawn_agent" to "要派出子代理",
        "spawn_agents" to "要并行派出多个子代理",
        "schedule" to "要创建定时任务",
        "pm_install" to "要安装应用",
    )

    fun title(toolName: String, summary: String): String {
        val base = LABELS[toolName] ?: "要执行操作：$toolName"
        if (toolName != "run_shell") return base
        // 2026-11-18 体验修正：模型命令几乎都以 cd/echo/变量赋值/for 开头，
        // 取第一个词会显示「· cd」「· echo /sdcard」——用户看不出风险在哪（真机密度
        // 测试实测标题清一色 cd/echo/for）。按 token 扫描：铺垫词**连它的第一个参数
        // 一起跳过**（cd /sdcard、echo ---），VAR= 赋值跳过，运算符/标点跳过，
        // 剩下的第一个词就是实质命令（pm/su/rm/cp/…）。
        // 带参数的铺垫：连第一个参数一起跳（cd /sdcard、echo ---、for t）
        val fillerWithArg = setOf(
            "cd", "echo", "export", "printf", "local", "set", "unset",
            "for", "while", "if", "test",
        )
        // 纯语法词：只跳自己（in/then/fi…后面跟的不是它的"参数"）
        val fillerSelf = setOf(
            "in", "then", "else", "fi", "done", "do",
            "[", "[[", "true", "false", "return", "exit",
        )
        val tokens = summary.lineSequence()
            .flatMap { it.split(Regex("\\s+")) }
            .map { it.trim(';', '(', ')', '{', '}', '\"', '\'') }
            .filter { it.isNotEmpty() }
            .toList()
        var i = 0
        var word: String? = null
        while (i < tokens.size) {
            val t = tokens[i]
            when {
                t in fillerWithArg -> i += 2
                t in fillerSelf -> i += 1
                t.contains('=') -> i += 1
                t.any { !it.isLetterOrDigit() && it !in ".-_/" } -> i += 1 // && || > ; | 等运算符
                t.startsWith("/") -> i += 1 // 绝对路径（参数，不是命令名）
                else -> { word = t.take(16); break }
            }
        }
        return word?.let { "$base · $it" } ?: base
    }
}
