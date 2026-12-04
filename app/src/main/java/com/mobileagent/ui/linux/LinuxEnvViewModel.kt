package com.mobileagent.ui.linux

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.execution.LinuxEnvInstaller
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * 内置 Linux 环境的界面状态（设置页与开箱向导共用）。
 * 真正的下载/解压逻辑在 [LinuxEnvInstaller]（应用级单例）——页面销毁不影响安装继续。
 */
@HiltViewModel
class LinuxEnvViewModel @Inject constructor(
    private val installer: LinuxEnvInstaller,
) : ViewModel() {

    val state: StateFlow<LinuxEnvInstaller.State> = installer.state

    init {
        installer.refresh()
    }

    fun install() {
        installer.install()
    }

    fun remove() {
        installer.remove()
    }

    override fun onCleared() {
        // 有意为空：安装跑在应用级 scope，切页面/退到后台都不中断（30MB 下载不能被界面生命周期掐掉）
        super.onCleared()
    }
}
