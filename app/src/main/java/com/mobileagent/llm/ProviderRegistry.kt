package com.mobileagent.llm

import kotlinx.serialization.Serializable

/**
 * 供应商协议类型：决定用哪个客户端与请求/响应格式。
 * 大多数国内供应商（DeepSeek/智谱/Kimi/通义/硅基流动/OpenRouter/Ollama）都走 OpenAI 兼容协议，
 * Claude（Anthropic）与 Gemini 是各自独立的格式，需要原生 adapter。
 * OPENAI_RESPONSES 是 OpenAI 新一代接口（/v1/responses，Codex CLI 使用的同一协议）。
 */
@Serializable
enum class ProviderProtocol {
    OPENAI,
    OPENAI_RESPONSES,
    ANTHROPIC,
    GEMINI,
    /** Gemini CLI 订阅账号：Code Assist 包装协议（请求/响应各包一层）。 */
    GEMINI_CODE_ASSIST,
}

/** 供应商的认证方式：API Key，或"订阅账号登录"（OAuth，凭证与刷新由订阅账号模块管理）。 */
enum class ProviderAuth {
    API_KEY,
    /** Claude Code 订阅账号（Pro/Max）OAuth。 */
    CLAUDE_OAUTH,
    /** ChatGPT / Codex 订阅账号（设备码登录，走 Codex 后端）。 */
    CHATGPT_OAUTH,
    /** GitHub Copilot 订阅账号（GitHub 设备码登录，走 api.githubcopilot.com）。 */
    COPILOT_OAUTH,
    /** Gemini CLI 订阅账号（Google 账号 + loopback OAuth，走 Code Assist）。 */
    GEMINI_OAUTH,
}

/**
 * 供应商预设。
 *
 * defaultModel 只是起步值；设置页的「从官方同步模型列表」会实时拉取 /models
 * 并用启发式选出最新对话模型，因此不必担心默认值过期。
 */
data class ProviderPreset(
    val id: String,
    val label: String,
    /** 为空表示订阅/自建端点：模型名由用户从官方文档复制，或点同步拉取。 */
    val baseUrl: String,
    val defaultModel: String,
    val consoleUrl: String,
    val docsUrl: String,
    val keyHint: String = "",
    val protocol: ProviderProtocol = ProviderProtocol.OPENAI,
    /** 该端点是否支持自动拉取模型列表 */
    val supportsModelList: Boolean = true,
    /**
     * 订阅套餐类供应商（OpenCode Go / GLM Coding Plan / Kimi Code 等）：
     * 账号与订阅由用户自行提供，服务商条款、额度与封号风险由用户自行承担。
     */
    val subscription: Boolean = false,
    /**
     * 认证方式：默认 API Key；CLAUSE_OAUTH 表示"订阅账号登录"（详情页显示登录/额度/退出，
     * 不再填 Key）。凭证在 `ClaudeAccountRepository`，这里只做标记。
     */
    val authKind: ProviderAuth = ProviderAuth.API_KEY,
)

object ProviderRegistry {

    val presets: List<ProviderPreset> = listOf(
        // ---------- 国际主流 ----------
        ProviderPreset(
            id = "anthropic",
            label = "Claude（Anthropic 官方）",
            baseUrl = "https://api.anthropic.com",
            defaultModel = "claude-sonnet-4-5",
            consoleUrl = "https://console.anthropic.com/settings/keys",
            docsUrl = "https://docs.anthropic.com/en/docs/about-claude/models",
            keyHint = "在 console.anthropic.com 创建 Key（sk-ant- 开头）",
            protocol = ProviderProtocol.ANTHROPIC,
        ),
        ProviderPreset(
            id = "claude_code",
            label = "Claude Code（订阅账号）",
            baseUrl = "https://api.anthropic.com",
            defaultModel = "claude-sonnet-4-5",
            consoleUrl = "https://platform.claude.com",
            docsUrl = "https://docs.anthropic.com/en/docs/claude-code/overview",
            keyHint = "用 Claude Pro/Max 订阅账号登录（不需要 API Key）。账号由你自行提供；" +
                "服务商条款与封号风险由你承担。登录后按订阅额度计费。",
            protocol = ProviderProtocol.ANTHROPIC,
            supportsModelList = false,
            subscription = true,
            authKind = ProviderAuth.CLAUDE_OAUTH,
        ),
        ProviderPreset(
            id = "chatgpt_codex",
            label = "ChatGPT / Codex（订阅账号）",
            baseUrl = "https://chatgpt.com/backend-api/codex",
            defaultModel = "gpt-5.1-codex",
            consoleUrl = "https://chatgpt.com",
            docsUrl = "https://developers.openai.com/siwc",
            keyHint = "用 ChatGPT Plus/Pro 订阅账号登录（设备码，不需要 API Key）。账号由你自行提供；" +
                "服务商条款与封号风险由你承担。登录后按订阅额度计费。",
            protocol = ProviderProtocol.OPENAI_RESPONSES,
            supportsModelList = false,
            subscription = true,
            authKind = ProviderAuth.CHATGPT_OAUTH,
        ),
        ProviderPreset(
            id = "copilot",
            label = "GitHub Copilot（订阅账号）",
            baseUrl = "https://api.githubcopilot.com",
            defaultModel = "gpt-4.1",
            consoleUrl = "https://github.com/settings/copilot",
            docsUrl = "https://docs.github.com/en/copilot",
            keyHint = "用 GitHub 账号登录（设备码，不需要 API Key；需已有 Copilot 订阅）。" +
                "账号由你自行提供；服务商条款与封号风险由你承担。",
            protocol = ProviderProtocol.OPENAI,
            supportsModelList = false,
            subscription = true,
            authKind = ProviderAuth.COPILOT_OAUTH,
        ),
        ProviderPreset(
            id = "gemini_cli",
            label = "Gemini CLI（订阅账号）",
            baseUrl = "https://cloudcode-pa.googleapis.com/v1internal",
            defaultModel = "gemini-2.5-pro",
            consoleUrl = "https://github.com/google-gemini/gemini-cli",
            docsUrl = "https://github.com/google-gemini/gemini-cli",
            keyHint = "用 Google 账号登录（浏览器授权，不需要 API Key；需有 Gemini 订阅/免费额度）。" +
                "账号由你自行提供；服务商条款与封号风险由你承担。",
            protocol = ProviderProtocol.GEMINI_CODE_ASSIST,
            supportsModelList = false,
            subscription = true,
            authKind = ProviderAuth.GEMINI_OAUTH,
        ),
        ProviderPreset(
            id = "openai",
            label = "OpenAI 官方（GPT）",
            baseUrl = "https://api.openai.com/v1",
            defaultModel = "gpt-5.2",
            consoleUrl = "https://platform.openai.com/api-keys",
            docsUrl = "https://platform.openai.com/docs/models",
            keyHint = "在 platform.openai.com 创建 Key（sk- 开头）",
        ),
        ProviderPreset(
            id = "gemini",
            label = "Google Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            defaultModel = "gemini-2.5-pro",
            consoleUrl = "https://aistudio.google.com/app/apikey",
            docsUrl = "https://ai.google.dev/gemini-api/docs/models",
            keyHint = "在 Google AI Studio 创建 Key",
            protocol = ProviderProtocol.GEMINI,
        ),
        ProviderPreset(
            id = "xai",
            label = "xAI Grok",
            baseUrl = "https://api.x.ai/v1",
            defaultModel = "grok-4",
            consoleUrl = "https://console.x.ai",
            docsUrl = "https://docs.x.ai/docs/models",
            keyHint = "在 console.x.ai 创建 Key",
        ),
        // ---------- 国内主流 ----------
        ProviderPreset(
            id = "deepseek",
            label = "DeepSeek 深度求索",
            baseUrl = "https://api.deepseek.com/v1",
            defaultModel = "deepseek-v4-pro",
            consoleUrl = "https://platform.deepseek.com/api_keys",
            docsUrl = "https://api-docs.deepseek.com/zh-cn/quick_start/pricing",
            keyHint = "在 platform.deepseek.com 创建 Key",
        ),
        ProviderPreset(
            id = "zhipu",
            label = "智谱 GLM",
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            defaultModel = "glm-5.3",
            consoleUrl = "https://bigmodel.cn/usercenter/apikeys",
            docsUrl = "https://docs.bigmodel.cn/cn/guide/start/model-overview",
            keyHint = "在 bigmodel.cn 创建 Key",
        ),
        ProviderPreset(
            id = "moonshot",
            label = "Moonshot Kimi",
            baseUrl = "https://api.moonshot.cn/v1",
            defaultModel = "kimi-latest",
            consoleUrl = "https://platform.moonshot.cn/console/api-keys",
            docsUrl = "https://platform.moonshot.cn/docs/intro",
            keyHint = "在 platform.moonshot.cn 创建 Key",
        ),
        ProviderPreset(
            id = "dashscope",
            label = "阿里通义千问",
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            defaultModel = "qwen-plus",
            consoleUrl = "https://bailian.console.aliyun.com/?apiKey=1",
            docsUrl = "https://help.aliyun.com/zh/model-studio/models",
            keyHint = "在百炼控制台创建 Key",
        ),
        ProviderPreset(
            id = "siliconflow",
            label = "硅基流动",
            baseUrl = "https://api.siliconflow.cn/v1",
            defaultModel = "deepseek-ai/DeepSeek-V3",
            consoleUrl = "https://cloud.siliconflow.cn/account/ak",
            docsUrl = "https://cloud.siliconflow.cn/models",
            keyHint = "在 cloud.siliconflow.cn 创建 Key",
        ),
        // ---------- 订阅套餐（API Key 形式；账号/额度由用户自行提供，条款与风险自担） ----------
        ProviderPreset(
            id = "opencode_go",
            label = "OpenCode Go（订阅制）",
            baseUrl = "https://opencode.ai/inference/go/v1",
            defaultModel = "",
            consoleUrl = "https://opencode.ai/console",
            docsUrl = "https://opencode.ai/go",
            keyHint = "在 opencode.ai 控制台创建 Key（oc_sk_ 开头）。Go 订阅按模型分别计额度，" +
                "每 5 小时释放月额度 20%、每周 50%、每月 100%；模型名可点同步拉取或从控制台复制。",
            subscription = true,
        ),
        ProviderPreset(
            id = "opencode_zen",
            label = "OpenCode Zen（按量付费）",
            baseUrl = "https://opencode.ai/inference/v1",
            defaultModel = "",
            consoleUrl = "https://opencode.ai/console",
            docsUrl = "https://opencode.ai/v2/docs/console/api/",
            keyHint = "在 opencode.ai 控制台创建 Key（oc_sk_ 开头），按量计费；模型名可点同步拉取。",
            subscription = true,
        ),
        ProviderPreset(
            id = "glm_coding",
            label = "智谱 GLM Coding Plan（订阅制）",
            baseUrl = "https://open.bigmodel.cn/api/anthropic",
            defaultModel = "",
            consoleUrl = "https://bigmodel.cn/claude-code",
            docsUrl = "https://docs.bigmodel.cn/cn/coding-plan/quick-start",
            keyHint = "先订阅 GLM Coding Plan，再在智谱控制台创建 API Key；" +
                "模型名从订阅文档复制或点同步拉取（Anthropic 兼容端点）。",
            protocol = ProviderProtocol.ANTHROPIC,
            subscription = true,
        ),
        ProviderPreset(
            id = "kimi_code",
            label = "Kimi Code（订阅制）",
            baseUrl = "https://api.kimi.com/coding/",
            defaultModel = "",
            consoleUrl = "https://www.kimi.com/coding",
            docsUrl = "https://www.kimi.com/help/kimi-code/faq",
            keyHint = "Kimi Code 会员权益必须用 Kimi Code 控制台创建的 Key（不是开放平台 Key）；" +
                "模型名从文档复制或点同步拉取（Anthropic 兼容端点）。",
            protocol = ProviderProtocol.ANTHROPIC,
            subscription = true,
        ),
        // ---------- 本地与自定义 ----------
        ProviderPreset(
            id = "ollama",
            label = "Ollama（电脑本地/局域网）",
            baseUrl = "http://<你电脑的局域网IP>:11434/v1",
            defaultModel = "qwen3:8b",
            consoleUrl = "https://ollama.com/download",
            docsUrl = "https://ollama.com/library",
            keyHint = "无需 Key。地址必须换成你电脑的局域网 IP（同 Wi-Fi 下：Windows 用 ipconfig 看 IPv4，" +
                "Mac/Linux 用 ifconfig；或用 adb reverse tcp:11434 tcp:11434 后填 http://127.0.0.1:11434/v1）",
        ),
        ProviderPreset(
            id = "custom",
            label = "自定义（可对接第三方中转站）",
            baseUrl = "",
            defaultModel = "",
            consoleUrl = "",
            docsUrl = "",
            keyHint = "填写中转站/自建端点地址，并在下方选择接口协议（OpenAI 兼容 / OpenAI Responses / Anthropic / Gemini）。Codex 同款中转站选 OpenAI Responses",
        ),
    )

    /** 非本机部署的供应商必须填 Key 才能发送。 */
    val providersAllowingEmptyKey = setOf("ollama", "custom")

    /** 自定义配置（中转站/自建端点）的基准 id。 */
    const val CUSTOM_ID = "custom"

    /**
     * 是不是「自定义配置」。允许存在多份：custom、custom_2、custom_3…
     * 这样用户可以把多个中转站分别存下来，而不是新的覆盖旧的。
     */
    fun isCustomId(id: String): Boolean = id == CUSTOM_ID || id.startsWith(CUSTOM_ID + "_")

    /** 是否需要 API Key（自定义端点/本地部署不强制）。 */
    fun allowsEmptyKey(id: String): Boolean = id in providersAllowingEmptyKey || isCustomId(id)

    /** 下一个可用的自定义配置 id。 */
    fun nextCustomId(existing: Set<String>): String {
        if (CUSTOM_ID !in existing) return CUSTOM_ID
        var n = 2
        while (CUSTOM_ID + "_" + n in existing) n++
        return CUSTOM_ID + "_" + n
    }

    /** 未知 id（含 custom_2 这类）一律按「自定义」预设处理。 */
    fun byId(id: String): ProviderPreset = presets.firstOrNull { it.id == id } ?: presets.last()

    /**
     * 某家供应商**实际该用**的协议。
     *
     * 已知预设（DeepSeek / OpenAI / Claude / Gemini / Kimi…）的协议是**事实**：
     * DeepSeek 只实现 OpenAI 兼容（chat/completions），把它设成 Responses 只会把请求打到
     * 一个它不认识的路径上。真机事故就是这么来的：provider=deepseek + protocol=OPENAI_RESPONSES
     * → 请求发到 https://api.deepseek.com/v1/responses → 上游既不返回也不报错 →
     * 聊天页「正在思考…」卡 100 多秒，看起来像模型慢，其实是配置错了。
     *
     * 所以：**非自定义供应商一律用预设协议**，存储里的历史值不参与（读到就自动纠正）；
     * 只有自定义配置（custom / custom_2…，中转站/自建端点）才允许用户自己选协议。
     */
    fun effectiveProtocol(providerId: String, stored: ProviderProtocol): ProviderProtocol =
        if (isCustomId(providerId)) stored else byId(providerId).protocol
}
