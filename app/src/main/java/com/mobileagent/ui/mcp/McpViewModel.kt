package com.mobileagent.ui.mcp

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.data.db.McpServerEntity
import com.mobileagent.mcp.McpRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@HiltViewModel
class McpViewModel @Inject constructor(
    private val repository: McpRepository,
    private val installer: com.mobileagent.data.remote.RemoteInstaller,
    private val contentSync: com.mobileagent.data.repo.ContentSyncRepository,
) : ViewModel() {

    val servers: StateFlow<List<McpServerEntity>> = repository.servers()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** 内置预设：跟随云端下发（登录前为空列表，界面据此给提示）。 */
    val presets: StateFlow<List<com.mobileagent.mcp.McpPresets.Preset>> = contentSync.mcpPresets

    private val _busyId = MutableStateFlow<Long?>(null)
    val busyId: StateFlow<Long?> = _busyId

    private val _message = MutableSharedFlow<String>()
    val message: SharedFlow<String> = _message

    /** MCP 文件夹的绝对路径（一个服务器一个文件夹：mcp/<名字>/server.json）。 */
    private val _folder = MutableStateFlow("")
    val folder: StateFlow<String> = _folder

    init {
        viewModelScope.launch {
            _folder.value = repository.folderPath()
            val changed = repository.syncFromDisk()
            if (changed > 0) _message.emit("已从 MCP 文件夹同步 " + changed + " 项")
        }
    }

    /** 手动重新扫描 MCP 文件夹（手动放/改/删文件夹后点一下即可）。 */
    fun refreshFromDisk() {
        viewModelScope.launch {
            val changed = repository.syncFromDisk()
            _folder.value = repository.folderPath()
            _message.emit(if (changed > 0) "已同步 " + changed + " 项" else "MCP 文件夹没有变化")
        }
    }

    fun add(name: String, url: String, headersJson: String?, allowPrivate: Boolean) {
        viewModelScope.launch {
            repository.add(name, url, headersJson, allowPrivate).fold(
                onSuccess = { id ->
                    _message.emit("已添加，正在连接…")
                    sync(id)
                },
                onFailure = { _message.emit("添加失败：${it.message}") },
            )
        }
    }

    fun sync(id: Long) {
        viewModelScope.launch {
            _busyId.value = id
            repository.sync(id).fold(
                onSuccess = { count -> _message.emit("连接成功：${count} 个工具") },
                onFailure = { _message.emit("连接失败：${it.message}") },
            )
            _busyId.value = null
        }
    }

    fun toggle(id: Long, enabled: Boolean) {
        viewModelScope.launch { repository.setEnabled(id, enabled) }
    }

    fun remove(id: Long) {
        viewModelScope.launch {
            repository.remove(id)
            _message.emit("已删除")
        }
    }

    /** 从仓库 / 链接一键安装 MCP 服务器（压缩包内所有含 mcpServers 的 json）。 */
    fun installFromRemote(input: String, allowPrivate: Boolean) {
        viewModelScope.launch {
            _message.emit("正在下载…")
            try {
                val loaded = installer.load(input)
                val jsons = com.mobileagent.data.remote.RemotePackage.mcpJson(loaded.files)
                if (jsons.isEmpty()) {
                    _message.emit("下载成功（${loaded.files.size} 个文件），但没找到 mcpServers 配置")
                    return@launch
                }
                val added = ArrayList<String>()
                val skipped = ArrayList<String>()
                val errors = ArrayList<String>()
                jsons.forEach { json ->
                    val outcome = repository.importJson(json, allowPrivate)
                    added += outcome.added
                    skipped += outcome.skipped
                    errors += outcome.errors
                }
                val summary = buildString {
                    if (added.isNotEmpty()) append("已安装 ${added.size} 个：${added.joinToString("、")}")
                    if (skipped.isNotEmpty()) {
                        if (isNotEmpty()) append("；")
                        append("跳过 ").append(skipped.joinToString("；"))
                    }
                    if (errors.isNotEmpty()) {
                        if (isNotEmpty()) append("；")
                        append(errors.joinToString("；"))
                    }
                    if (isEmpty()) append("没有安装任何服务器")
                }
                _message.emit(summary)
            } catch (t: Throwable) {
                _message.emit("安装失败：" + (t.message ?: t.javaClass.simpleName))
            }
        }
    }

    /** 导入 mcp.json / Claude Desktop 配置格式。 */
    fun importJson(text: String, allowPrivate: Boolean) {
        viewModelScope.launch {
            val outcome = repository.importJson(text, allowPrivate)
            val summary = buildString {
                if (outcome.added.isNotEmpty()) {
                    append("已导入 ${outcome.added.size} 个：${outcome.added.joinToString("、")}")
                }
                if (outcome.skipped.isNotEmpty()) {
                    if (isNotEmpty()) append("；")
                    append("跳过 ").append(outcome.skipped.joinToString("；"))
                }
                if (outcome.errors.isNotEmpty()) {
                    if (isNotEmpty()) append("；")
                    append(outcome.errors.joinToString("；"))
                }
                if (isEmpty()) append("没有导入任何服务器")
            }
            _message.emit(summary)
        }
    }

    fun toolsOf(server: McpServerEntity) = repository.parseTools(server.toolsJson)
}
