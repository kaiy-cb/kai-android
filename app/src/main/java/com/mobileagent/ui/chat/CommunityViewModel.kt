
package com.mobileagent.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.data.repo.CommunityConfig
import com.mobileagent.data.repo.CommunityRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 欢迎页「交流与反馈」入口：先用默认值渲染，再后台读缓存/拉服务端最新配置（管理台改完即生效）。 */
@HiltViewModel
class CommunityViewModel @Inject constructor(
    private val repository: CommunityRepository,
) : ViewModel() {

    // 2026-11-10 性能：初值不再在主线程读 SharedPreferences + 解析 JSON（新建会话首帧会卡）；
    // 先用默认配置渲染，缓存与远端配置都放到 IO 线程再回填。
    private val _config = MutableStateFlow(CommunityConfig.DEFAULTS)
    val config: StateFlow<CommunityConfig> = _config

    init {
        viewModelScope.launch {
            val cached = withContext(Dispatchers.IO) { repository.cached() }
            _config.value = cached
            val latest = runCatching { repository.refresh() }.getOrDefault(cached)
            _config.value = latest
        }
    }
}
