package com.mobileagent.plugin

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** 注入系统提示词的插件片段（只含启用中的插件）。 */
data class PluginPromptBlock(
    val name: String,
    val prompt: String,
    val skillRefs: List<String>,
    val mcpPresets: List<PluginMcpPreset>,
    val builtin: Boolean,
)

/** 内置在前、用户在后；用户插件之间按安装顺序。纯函数供单测与注入共同使用。 */
internal fun orderEnabledPluginsForPrompt(entries: List<PluginEntry>): List<PluginEntry> =
    entries
        .filter { it.enabled }
        .sortedWith(compareBy<PluginEntry> { if (it.builtin) 0 else 1 }.thenBy { it.installedAt })

/**
 * 插件仓库（数据型插件）：
 * - 内置插件随 APK `assets/plugins` 目录下的 JSON 分发，首次启动自动登记（默认禁用，用户手动开）；
 * - 用户可通过链接/JSON/文件导入；支持启用/禁用/删除（内置只能禁用）；
 * - 只做提示词/技能名/MCP 预设的注入数据，不执行任何插件代码（安全 + 防拆包）；
 * - 用户自己导入并启用的插件优先于云端普通规则和内置插件；唯一不能覆盖的是
 *   KAI 自身防破坏底线与代码级安全门禁（2026-11-21 用户拍板）。
 */
@Singleton
class PluginRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val store = PluginStore(File(context.filesDir, "plugins/plugins.json"))
    private val mutex = Mutex()

    /** 代码插件提示词提供者（由 CodePluginManager 注册；null=没有代码插件）。 */
    @Volatile
    var codePromptProvider: (() -> List<PluginPromptBlock>)? = null

    private val _plugins = MutableStateFlow<List<PluginEntry>>(emptyList())
    val plugins: StateFlow<List<PluginEntry>> = _plugins.asStateFlow()

    @Volatile
    private var loaded = false

    suspend fun ensureLoaded(): List<PluginEntry> = mutex.withLock { ensureLoadedLocked() }

    private suspend fun ensureLoadedLocked(): List<PluginEntry> {
        if (loaded) return _plugins.value
        val stored = store.load()
        val merged = seedBuiltins(stored)
        if (merged != stored) store.save(merged)
        _plugins.value = merged
        loaded = true
        return merged
    }

    /** 逐个补齐缺失的内置插件（不覆盖用户改动/已装同 id 的版本）。 */
    private fun seedBuiltins(stored: List<PluginEntry>): List<PluginEntry> {
        val ids = stored.map { it.manifest.id }.toSet()
        val added = builtinManifests()
            .filterNot { it.id in ids }
            .map {
                PluginEntry(
                    manifest = it,
                    enabled = false,
                    builtin = true,
                    installedAt = System.currentTimeMillis(),
                    source = "内置",
                )
            }
        return stored + added
    }

    private fun builtinManifests(): List<PluginManifest> {
        val names = runCatching { context.assets.list("plugins")?.toList().orEmpty() }
            .getOrDefault(emptyList())
        return names.filter { it.endsWith(".json") }.mapNotNull { name ->
            val text = runCatching {
                context.assets.open("plugins/" + name).bufferedReader().use { it.readText() }
            }.getOrNull() ?: return@mapNotNull null
            PluginManifestCodec.decode(text).getOrNull()
        }
    }

    /**
     * 安装/升级插件。
     * @param source 来源描述（内置/链接/文件/粘贴）
     */
    suspend fun installJson(text: String, source: String): Result<PluginEntry> = mutex.withLock {
        val current = ensureLoadedLocked().toMutableList()
        val incoming = PluginManifestCodec.decode(text).getOrElse { failure ->
            // 原始解析异常只进日志；界面只看可行动的一句话。
            Log.w("KAI_PLUGIN", "插件解析/校验失败", failure)
            return Result.failure(failure)
        }
        if (incoming.minAppVersion > com.mobileagent.BuildConfig.VERSION_CODE) {
            return Result.failure(
                IllegalArgumentException("这个插件需要更新版本的 App，请先更新 App 后再安装"),
            )
        }
        val index = current.indexOfFirst { it.manifest.id == incoming.id }
        if (index >= 0) {
            val old = current[index]
            if (old.builtin) {
                return Result.failure(
                    IllegalArgumentException("这个插件与内置插件冲突，无法安装。请换一个插件文件后再试"),
                )
            }
            if (incoming.version < old.manifest.version) {
                return Result.failure(
                    IllegalArgumentException("已安装更高版本（v" + old.manifest.version + "），不能降级到 v" + incoming.version),
                )
            }
            current[index] = old.copy(
                manifest = incoming,
                installedAt = System.currentTimeMillis(),
                source = source,
            )
        } else {
            val userCount = current.count { !it.builtin }
            if (userCount >= 30) return Result.failure(IllegalArgumentException("已安装插件过多（上限 30 个）"))
            current += PluginEntry(
                manifest = incoming,
                enabled = false,
                builtin = false,
                installedAt = System.currentTimeMillis(),
                source = source,
            )
        }
        store.save(current)
        _plugins.value = current
        return Result.success(current.first { it.manifest.id == incoming.id })
    }

    suspend fun setEnabled(id: String, enabled: Boolean): Result<Unit> = mutex.withLock {
        val current = ensureLoadedLocked().toMutableList()
        val index = current.indexOfFirst { it.manifest.id == id }
        if (index < 0) return Result.failure(IllegalArgumentException("这个插件已不存在，可能已被删除，请刷新后重试"))
        current[index] = current[index].copy(enabled = enabled)
        store.save(current)
        _plugins.value = current
        Result.success(Unit)
    }

    suspend fun delete(id: String): Result<Unit> = mutex.withLock {
        val current = ensureLoadedLocked().toMutableList()
        val index = current.indexOfFirst { it.manifest.id == id }
        if (index < 0) return Result.failure(IllegalArgumentException("这个插件已不存在，可能已被删除，请刷新后重试"))
        if (current[index].builtin) {
            return Result.failure(IllegalArgumentException("内置插件只能禁用，不能删除"))
        }
        current.removeAt(index)
        store.save(current)
        _plugins.value = current
        Result.success(Unit)
    }

    /** 本轮启用的插件片段（注入系统提示词；空则提示词不出现插件段）。 */
    suspend fun promptBlocks(): List<PluginPromptBlock> {
        val data = orderEnabledPluginsForPrompt(ensureLoaded())
            .map {
                PluginPromptBlock(
                    name = it.manifest.name,
                    prompt = it.manifest.prompt.trim(),
                    skillRefs = it.manifest.skillRefs,
                    mcpPresets = it.manifest.mcpPresets,
                    builtin = it.builtin,
                )
            }
        return data + (codePromptProvider?.invoke() ?: emptyList())
    }

}
