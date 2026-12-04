package com.mobileagent.ui.plugins

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.plugin.PluginEntry
import com.mobileagent.plugin.PluginImportIo
import com.mobileagent.plugin.PluginImportSource
import com.mobileagent.plugin.PluginMarket
import com.mobileagent.plugin.PluginRepository
import com.mobileagent.plugin.code.CodePluginManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class PluginsViewModel @Inject constructor(
    private val repository: PluginRepository,
    private val codePluginManager: CodePluginManager,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    val plugins: StateFlow<List<PluginEntry>> = repository.plugins
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** 本地代码插件（试验）：安装示例后可启用，工具会出现在 Agent 工具表里。 */
    val codePlugins: StateFlow<List<com.mobileagent.plugin.code.CodePluginMeta>> =
        codePluginManager.plugins
    val codePluginBusy: StateFlow<Boolean> = codePluginManager.busy
    val codeInstallProgress: StateFlow<com.mobileagent.plugin.code.CodePluginInstallState> =
        codePluginManager.installProgress

    private val _message = MutableSharedFlow<String>()
    val message: SharedFlow<String> = _message

    /** 精选插件目录（服务端下发；拉不到就隐藏精选区块，不影响本地功能）。 */
    private val _market = MutableStateFlow<PluginMarket.State>(PluginMarket.State.Loading)
    val market: StateFlow<PluginMarket.State> = _market.asStateFlow()

    init {
        viewModelScope.launch { repository.ensureLoaded() }
        refreshMarket()
    }

    /** 进页/下拉刷新精选目录；离线或服务端异常静默降级为 Unavailable。 */
    fun refreshMarket() {
        viewModelScope.launch {
            val catalogUrl = PluginMarket.CATALOG_URL
            if (catalogUrl.isBlank()) {
                // 开源版默认没有服务端：精选区直接隐藏，不发起请求、不打失败日志。
                _market.value = PluginMarket.State.Unavailable
                return@launch
            }
            _market.value = PluginMarket.State.Loading
            val fetched = runCatching { fetchUrl(catalogUrl) }
                .onFailure { android.util.Log.w("KAI_MARKET", "精选目录拉取失败", it) }
                .getOrNull()
            val catalog = fetched?.let { PluginMarket.decode(it) }
            android.util.Log.i(
                "KAI_MARKET",
                "目录 fetchLen=" + (fetched?.length ?: -1) + " entries=" + (catalog?.plugins?.size ?: -1),
            )
            _market.value = if (catalog != null && catalog.plugins.isNotEmpty()) {
                PluginMarket.State.Ready(catalog.plugins)
            } else {
                PluginMarket.State.Unavailable
            }
        }
    }

    /** 精选一键安装：复用现有安装链（数据插件走 manifest 校验；代码插件装完仍需风险确认再启用）。 */
    fun installMarketEntry(entry: PluginMarket.Entry) {
        when (entry.type) {
            "code" -> installCodePluginFromUrl(entry.url)
            else -> installFromUrl(entry.url)
        }
    }

    fun setEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch {
            repository.setEnabled(id, enabled)
                .onSuccess { _message.emit(if (enabled) "已启用插件" else "已停用插件") }
                .onFailure { _message.emit(it.message ?: "操作失败") }
        }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            repository.delete(id)
                .onSuccess { _message.emit("已删除插件") }
                .onFailure { _message.emit(it.message ?: "删除失败") }
        }
    }

    /** 粘贴 JSON 导入。 */
    fun installJson(text: String) {
        if (text.isBlank()) return
        viewModelScope.launch {
            repository.installJson(text, "粘贴导入")
                .onSuccess { _message.emit("已安装：" + it.manifest.name) }
                .onFailure { _message.emit(it.message ?: "安装失败") }
        }
    }

    /** 从链接导入：支持 KAI 插件 JSON 直链；GitHub 仓库会尝试 raw plugin.json 并给出明确错误。 */
    fun installFromUrl(url: String) {
        if (url.isBlank()) return
        viewModelScope.launch {
            val candidates = PluginImportSource.candidates(url)
            if (candidates.isEmpty()) {
                _message.emit("只支持 https 链接")
                return@launch
            }
            var lastError: String? = null
            for (candidate in candidates) {
                val text = try {
                    fetchUrl(candidate)
                } catch (t: Throwable) {
                    lastError = importErrorMessage(t)
                    null
                } ?: continue
                if (PluginImportSource.isHtml(text)) {
                    lastError = "链接返回的是网页，不是插件 JSON"
                    continue
                }
                val result = repository.installJson(text, "链接导入")
                if (result.isSuccess) {
                    _message.emit("已安装：" + result.getOrNull()?.manifest?.name)
                    return@launch
                }
                lastError = result.exceptionOrNull()?.message ?: "安装失败"
            }
            _message.emit(lastError ?: PluginImportSource.importHint(url))
        }
    }

    fun installSampleCodePlugin() {
        viewModelScope.launch {
            codePluginManager.installSample()
                .onSuccess { _message.emit("已安装示例代码插件，打开开关即可使用") }
                .onFailure { _message.emit(it.message ?: "安装失败") }
        }
    }

    fun installCodePluginFromUrl(url: String) {
        if (url.isBlank()) return
        viewModelScope.launch {
            codePluginManager.installFromUrl(url)
                .onSuccess { _message.emit("代码插件已安装，确认后再启用") }
                .onFailure { _message.emit(it.message ?: "安装失败") }
        }
    }

    fun setCodePluginEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch {
            codePluginManager.setEnabled(id, enabled)
                .onSuccess { _message.emit(if (enabled) "代码插件已启用" else "代码插件已停用") }
                .onFailure { _message.emit(it.message ?: "操作失败") }
        }
    }

    fun removeCodePlugin(id: String) {
        viewModelScope.launch {
            codePluginManager.remove(id)
                .onSuccess { _message.emit("已删除代码插件") }
                .onFailure { _message.emit(it.message ?: "删除失败") }
        }
    }

    /** 从文件导入（用户自己选文件）。 */
    fun installFromFile(uri: Uri) {
        viewModelScope.launch {
            val text = runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        PluginImportIo.readUtf8(input)
                    } ?: error("无法读取文件")
                }
            }.getOrElse {
                _message.emit("文件读取失败：" + importErrorMessage(it))
                return@launch
            }
            repository.installJson(text, "文件导入")
                .onSuccess { _message.emit("已安装：" + it.manifest.name) }
                .onFailure { _message.emit(it.message ?: "安装失败") }
        }
    }

    private suspend fun fetchUrl(raw: String): String = withContext(Dispatchers.IO) {
        require(raw.startsWith("https://")) { "只支持 https 链接" }
        val conn = URL(raw).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Accept", "application/json, text/plain, */*")
        try {
            if (conn.responseCode !in 200..299) error("HTTP " + conn.responseCode)
            conn.inputStream.use(PluginImportIo::readUtf8)
        } finally {
            conn.disconnect()
        }
    }

    private fun importErrorMessage(t: Throwable): String = when (t) {
        is OutOfMemoryError -> "设备可用内存不足，无法读取这么大的插件"
        else -> t.message ?: "未知错误"
    }
}
