package com.mobileagent.agent

/**
 * 按任务裁剪工具 schema（2026-11-08 P0 单步固定开销）。
 *
 * 真机数据：复杂任务每步请求约 27k tokens，其中一大块是"全量核心工具 schema"。
 * 逆向/开发任务大多数时候根本不用 UI 自动化/浏览器/后台虚拟屏，但每一步都付这些 schema。
 * 这里做**纯函数判定**：任务没提界面/网页信号时，从本轮 schema 里隐藏这些重工具；
 * 需要时模型仍可用 `use_tools` 启用对应组（工具本身没被删，只是默认不发 schema）。
 */
object ToolScopePolicy {

    /** 界面/设备自动化信号：命中则不隐藏 UI 工具。 */
    private val UI_SIGNALS = listOf(
        "界面", "ui", "截图", "截屏", "屏幕", "点击", "滑动", "输入框", "按钮", "app", "应用", "游戏",
        "自动化", "模拟操作", "抖音", "快手", "微信", "小红书", "b站", "视频", "直播", "无障碍",
    )

    /** 网页/前端信号：命中则不隐藏浏览器/预览工具。 */
    private val WEB_SIGNALS = listOf(
        "网页", "web", "html", "css", "前端", "浏览器", "browser", "url", "http", "localhost",
        "网站", "页面", "react", "vue", "javascript", "typescript",
    )

    /** 默认隐藏的重 schema 工具（需要时 use_tools 可启用对应组）。 */
    private val HEAVY_UI_TOOLS = setOf(
        "dump_screen", "screenshot", "tap", "swipe", "input_text", "open_app", "press_key",
        "backdisplay_open", "backdisplay_screenshot",
    )

    private val HEAVY_WEB_TOOLS = setOf(
        "preview_html", "browser_open", "browser_snapshot", "browser_screenshot",
    )

    /**
     * 返回本轮应从 schema 中隐藏的工具名集合（空集=不裁剪）。
     * 只对开发/逆向档生效；日常档已有 domainHiddenTools 的裁剪。
     */
    fun hiddenFor(level: AgentLevel, text: String): Set<String> {
        if (level != AgentLevel.DEVELOP && level != AgentLevel.REVERSE) return emptySet()
        val t = text.lowercase()
        val uiTask = UI_SIGNALS.any { t.contains(it) }
        val webTask = WEB_SIGNALS.any { t.contains(it) }
        val hidden = HashSet<String>()
        if (!uiTask) hidden += HEAVY_UI_TOOLS
        if (!webTask) hidden += HEAVY_WEB_TOOLS
        // 纯逆向/开发（两者都不是）时，连"后台虚拟屏验收"也一起省掉。
        return hidden
    }
}
