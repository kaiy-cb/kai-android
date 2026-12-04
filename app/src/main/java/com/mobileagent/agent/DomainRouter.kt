package com.mobileagent.agent

import com.mobileagent.guides.GuidePackRuntime

/**
 * 领域路由（纯逻辑，可单测）：按本轮用户原话判断任务属于哪个主领域，
 * 只注入一小段"该用哪些技能/工具/验收方式"的提示，避免把全部领域规则
 * 常驻在系统提示词里（每步都付费）。
 *
 * 防拆包（2026-10-26）：领域提示**长文本全部来自云端 Guide Pack**（[GuidePackRuntime]），
 * APK 里只保留路由关键词（纯逻辑、无业务文案）；文案未加载时返回 null（不注入，保持通用行为）。
 *
 * 优先级：逆向/安全 > 游戏开发 > Android/前端/后端。
 */
object DomainRouter {

    data class Hint(val label: String, val text: String)

    // 路由关键词（纯检测逻辑，不是业务文案；保留在本机避免每次任务都要等云端）
    private val REVERSE = listOf(
        "逆向", "破解", "外挂", "辅助", "反作弊", "反调试", "反检测", "hook", "frida",
        "xposed", "magisk", "zygisk", "il2cpp", "apk", "dex", "smali", "so文件", ".so",
        "脱壳", "加固", "dll注入", "代码注入", "进程注入", "内存修改", "内存扫描", "抓包", "协议还原", "签名还原",
        "cheat engine", "ce修改", "unity逆向", "ue4逆向", "ue5逆向", "游戏安全",
        "js逆向", "web逆向", "反混淆", "wasm", "签名算法", "补环境", "风控字段",
    )
    private val PENTEST = listOf(
        "渗透", "漏洞", "sql注入", "xss", "ssrf", "csrf", "rce", "越权", "提权",
        "信息收集", "端口扫描", "pdfff", "nuclei", "burp", "api安全", "安全评估",
        "攻击面", "红队", "ctf",
    )
    private val GAME_DEV = listOf(
        "游戏开发", "unity", "unreal", "虚幻", "godot", "cocos", "游戏引擎", "shader",
        "渲染", "关卡", "gameobject", "prefab", "动画状态机", "网络同步", "帧同步",
    )
    private val FRONTEND = listOf(
        "前端", "react", "vue", "next.js", "typescript", "javascript", "css", "tailwind",
        "页面", "组件", "样式", "布局", "web ui", "浏览器",
    )
    private val BACKEND = listOf(
        "后端", "服务端", "api", "接口", "数据库", "sql", "redis", "微服务", "鉴权",
        "jwt", "部署", "docker", "nginx", "并发", "队列",
    )
    private val ANDROID_DEV = listOf(
        "android 开发", "安卓开发", "kotlin", "compose", "gradle", "android studio",
        "apk 开发", "android native",
    )

    /** 领域标签（与云端 `domainHints[].label` 一一对应）。 */
    const val LABEL_REVERSE = "逆向/游戏安全"
    const val LABEL_PENTEST = "渗透/安全"
    const val LABEL_GAME_DEV = "游戏开发"
    const val LABEL_FRONTEND = "前端"
    const val LABEL_BACKEND = "后端"
    const val LABEL_ANDROID_DEV = "Android 开发"

    /**
     * @return 命中的领域 + 云端下发的提示文本；未命中领域、或云端文案未加载时返回 null
     *         （调用方不注入任何提示，绝不臆造流程）。
     */
    fun hintFor(userText: String): Hint? {
        val t = userText.lowercase()
        if (t.isBlank()) return null
        val label = labelFor(t) ?: return null
        val text = GuidePackRuntime.domainHint(label)?.takeIf { it.isNotBlank() } ?: return null
        return Hint(label, text)
    }

    /** 纯路由：只判领域 label，不依赖云端文案（可单测）。 */
    internal fun labelFor(lowerText: String): String? = when {
        REVERSE.any { lowerText.contains(it) } -> LABEL_REVERSE
        PENTEST.any { lowerText.contains(it) } -> LABEL_PENTEST
        GAME_DEV.any { lowerText.contains(it) } -> LABEL_GAME_DEV
        FRONTEND.any { lowerText.contains(it) } -> LABEL_FRONTEND
        BACKEND.any { lowerText.contains(it) } -> LABEL_BACKEND
        ANDROID_DEV.any { lowerText.contains(it) } -> LABEL_ANDROID_DEV
        else -> null
    }
}
