package com.mobileagent.mcp

/**
 * MCP 服务预设（一键添加）。
 *
 * 内容不再随 APK 分发（用户要求：拆包能拿到的东西不进安装包）——登录成功后经
 * `/api/kai/content/mcp_presets` 下发，本地缓存见 `ContentSyncRepository.mcpPresets`；
 * 服务器增删改 → 用户下次登录/心跳自动同步。APK 里只剩这份"接收与清洗"的规则。
 *
 * 收录标准（服务端种子的口径，客户端照此再守一道）：
 * - 只收**远程 HTTPS + 公网地址**的服务：本机/局域网地址在手机上连不通；
 * - 本机 stdio 进程型 MCP（IDA / x64dbg / 本地文件服务那类）本 App 根本不支持，一律不收。
 */
object McpPresets {

    data class Preset(
        val name: String,
        val url: String,
        val note: String,
    )

    /**
     * 收到云端预设先过一遍闸（零信任：服务器可能配错，客户端仍要守底线）：
     * 只留 https、名字非空；按地址去重；长度截断。
     */
    fun sanitize(raw: List<Preset>): List<Preset> = raw
        .map {
            Preset(
                name = it.name.trim().take(40),
                url = it.url.trim().take(300),
                note = it.note.trim().take(200),
            )
        }
        .filter { it.name.isNotEmpty() && it.url.startsWith("https://") }
        .distinctBy { it.url.trimEnd('/').lowercase() }

    /** 这个地址是不是给定预设集合之一（地址被改过就不算；末尾斜杠不算差异）。 */
    fun isBuiltin(url: String, presets: List<Preset>): Boolean {
        val normalized = url.trim().trimEnd('/')
        return presets.any { it.url.trim().trimEnd('/') == normalized }
    }
}
