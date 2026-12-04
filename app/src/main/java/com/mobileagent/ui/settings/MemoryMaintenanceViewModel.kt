package com.mobileagent.ui.settings

import androidx.lifecycle.ViewModel
import com.mobileagent.memory.MemoryConsolidator
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/**
 * 记忆自动整理的应用级触发（2026-11-02）。
 *
 * App 打开时（[onAppOpen]）交给自己管理的一次性任务：到期就后台整理，最多一天一次；
 * 失败静默、不弹窗、不影响任何任务（整理只是"越用越准"的保养，不是关键路径）。
 */
@HiltViewModel
class MemoryMaintenanceViewModel @Inject constructor(
    private val consolidator: MemoryConsolidator,
) : ViewModel() {

    private var triggered = false

    fun onAppOpen() {
        if (triggered) return
        triggered = true
        consolidator.maybeRunDaily()
    }
}
