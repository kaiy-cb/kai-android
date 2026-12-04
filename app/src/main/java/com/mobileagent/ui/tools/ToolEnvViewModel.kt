package com.mobileagent.ui.tools

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.execution.DeviceUi
import com.mobileagent.execution.LinuxEnvInstaller
import com.mobileagent.execution.ShellExecutor
import com.mobileagent.execution.ShizukuChannel
import com.mobileagent.tools.Toolbox
import com.mobileagent.util.walkSafe
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * 「工具与终端环境」页（替代原来那个点了没反应的死按钮）。
 *
 * 只读诊断 + Linux 环境安装/删除：不改变任何权限、不偷偷弹权限请求；
 * 用户想看"我现在的执行通道是什么、Linux 环境装没装、工具文件在哪"时有个正经页面。
 */
@HiltViewModel
class ToolEnvViewModel @Inject constructor(
    private val deviceUi: DeviceUi,
    private val shell: ShellExecutor,
    private val installer: LinuxEnvInstaller,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    data class EnvState(
        val loading: Boolean = true,
        val a11y: Boolean = false,
        val root: Boolean = false,
        val shizuku: Boolean = false,
        val uiChannel: Boolean = false,
        val describe: String = "",
        val toolPath: String = "",
        val toolFiles: Int = 0,
    )

    private val _env = MutableStateFlow(EnvState())
    val env: StateFlow<EnvState> = _env

    val linuxState: StateFlow<LinuxEnvInstaller.State> = installer.state

    init {
        refresh()
        installer.refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val root = runCatching { shell.hasRoot() }.getOrDefault(false)
            val shizuku = runCatching { ShizukuChannel.permissionGranted() }.getOrDefault(false)
            val toolRoot = runCatching { Toolbox.root(context) }.getOrNull()
            val files = if (toolRoot != null) {
                runCatching { walkSafe(toolRoot).count { it.isFile } }.getOrDefault(0)
            } else {
                0
            }
            _env.value = EnvState(
                loading = false,
                a11y = runCatching { deviceUi.a11yConnected() }.getOrDefault(false),
                root = root,
                shizuku = shizuku,
                uiChannel = runCatching { deviceUi.uiChannelLikelyAvailable() }.getOrDefault(false),
                describe = runCatching { deviceUi.describe() }.getOrDefault(""),
                toolPath = toolRoot?.absolutePath.orEmpty(),
                toolFiles = files,
            )
            installer.refresh()
        }
    }

    fun installLinux() = installer.install()

    fun removeLinux() = installer.remove()
}


