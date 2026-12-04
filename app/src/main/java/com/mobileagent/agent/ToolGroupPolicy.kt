package com.mobileagent.agent

/**
 * 按任务自动启用的工具组（2026-11-08 P0 单步固定开销）。
 *
 * 现状：开发档默认自动开 code/build/browser/verify/misc 五组，逆向档再额外开 reverse 组，
 * 加上核心工具与子代理，一次请求 schema 可达数十个；但简单任务（读文件/跑一条命令）根本用不到。
 * 这里按任务信号裁剪：明显用不到的组不自动开，模型需要时仍可 `use_tools` 启用。
 *
 * 纯函数，便于单测；接线在 AgentLoop.prepareToolScope。
 */
object ToolGroupPolicy {

    private val BUILD_SIGNALS = listOf(
        "构建", "编译", "打包", "apk", "gradle", "android", "安卓", "compose", "kotlin", "项目",
        "build", "compile", "assemble", "install", "安装", "签名", "release",
        // 2026-11-10 真机：用户说「帮我开发一个APP」不含上面任何词，build 组首轮没自动开，
        // 模型先看到本机 android_build、先走本地 setup。补软件类任务信号。
        "开发", "编程", "软件", "写个", "做一个", "做个", "制作", "应用", "客户端", "app", "ui",
        "前端", "后端",
    )

    private val REVERSE_SIGNALS = listOf(
        "逆向", "反编译", "脱壳", "加固", "frida", "hook", "smali", "dex", "so ", "jni", "ida",
        "jadx", "apk", "抓包", "协议", "签名算法", "反作弊", "外挂", "内存", "注入",
    )

    private val CODE_SIGNALS = listOf("git", "提交", "commit", "分支", "diff", "仓库", "代码", "补丁", "patch")

    private val MISC_SIGNALS = listOf(
        "http", "接口", "api", "下载", "深链", "deeplink", "应用列表", "安装包列表", "崩溃", "crash",
        "等待", "wait", "自检", "预览", "网页", "html", "浏览器", "browser", "url",
    )

    /**
     * @param modeGroups 档位默认组（[AgentLevelSpec.modeGroups]）
     * @param hasWorkspace 是否有工作区（有工作区才自动开 git/code 组）
     */
    fun groupsFor(
        modeGroups: Set<String>,
        userText: String,
        hasWorkspace: Boolean,
    ): Set<String> {
        if (modeGroups.isEmpty()) return modeGroups
        val t = userText.lowercase()
        fun hit(words: List<String>) = words.any { t.contains(it) }
        val keep = LinkedHashSet<String>()
        // verify（验收契约）便宜且兜底，保留。
        if ("verify" in modeGroups) keep += "verify"
        if ("reverse" in modeGroups && hit(REVERSE_SIGNALS)) keep += "reverse"
        // 构建组：只在构建/Android 项目信号或已有工作区时自动开。
        if ("build" in modeGroups && (hit(BUILD_SIGNALS) || hasWorkspace)) keep += "build"
        // 代码工作流：有工作区或明确 git 相关才开。
        if ("code" in modeGroups && (hasWorkspace || hit(CODE_SIGNALS))) keep += "code"
        // 浏览器：只有网页/浏览器信号才自动开（其余会被 ToolScopePolicy 隐藏 UI/浏览器 schema）。
        if ("browser" in modeGroups && hit(MISC_SIGNALS)) keep += "browser"
        // misc 组：只有明确对应的能力信号才开。
        if ("misc" in modeGroups && hit(MISC_SIGNALS)) keep += "misc"
        return keep
    }
}
