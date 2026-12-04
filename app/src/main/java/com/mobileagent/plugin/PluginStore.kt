package com.mobileagent.plugin

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** 已安装插件（清单 + 启用状态 + 来源标记）。 */
@Serializable
data class PluginEntry(
    val manifest: PluginManifest,
    val enabled: Boolean = false,
    /** 内置插件（随 APK 分发）不可删除，只能禁用。 */
    val builtin: Boolean = false,
    val installedAt: Long = 0L,
    /** 导入来源（链接/文件/内置），仅用于展示与排查。 */
    val source: String = "",
)

/**
 * 插件持久化（纯文件读写，便于单测）：
 * - 存 `<filesDir>/plugins/plugins.json`；写入先写临时文件再原子替换，避免半截文件；
 * - 读取失败（文件损坏/旧格式）→ 返回空列表并保留原文件，不让 App 崩。
 */
class PluginStore(private val file: File) {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    fun load(): List<PluginEntry> {
        if (!file.isFile) return emptyList()
        val text = runCatching { file.readText() }.getOrElse { return emptyList() }
        if (text.isBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<PluginEntry>>(text) }.getOrElse { emptyList() }
    }

    fun save(entries: List<PluginEntry>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(PluginEntry.serializer()), entries))
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
    }
}
