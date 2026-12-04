package com.mobileagent.agent

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 多话题并行运行的注册表：会话级隔离的任务状态，供聊天页与会话列表共享。
 *
 * 语义（对齐 Codex 的多任务体验）：
 * - 每个会话可以独立跑任务，互不干扰（running 集合）；
 * - 会话列表里运行中的会话显示转圈；
 * - 任务完成且用户不在该会话页时记为「完成未读」（蓝点），点进会话即清除。
 */
@Singleton
class RunRegistry @Inject constructor() {

    private val _running = MutableStateFlow<Set<Long>>(emptySet())
    val running: StateFlow<Set<Long>> = _running

    private val _doneUnseen = MutableStateFlow<Set<Long>>(emptySet())
    val doneUnseen: StateFlow<Set<Long>> = _doneUnseen

    fun markRunning(id: Long) {
        _running.value = _running.value + id
        _doneUnseen.value = _doneUnseen.value - id
    }

    fun markDone(id: Long, userViewing: Boolean) {
        _running.value = _running.value - id
        if (!userViewing) {
            _doneUnseen.value = _doneUnseen.value + id
        }
    }

    fun clearUnseen(id: Long) {
        _doneUnseen.value = _doneUnseen.value - id
    }

    fun isRunning(id: Long?): Boolean = id != null && id in _running.value
}
