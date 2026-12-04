package com.mobileagent.data.remote

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * 全局"账号已被封禁"信号。
 *
 * 为什么需要：封禁可能在任意一次云端请求中暴露（403 code=banned），
 * 不能只依赖 60 秒一次的 /me 心跳——某个请求先撞上封禁时，UI 也应立刻弹窗。
 * 客户端在识别到 banned 时 emit，账号守护 VM 收到后置 banned=true。
 */
@Singleton
class BannedSignal @Inject constructor() {
    private val _events = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val events: SharedFlow<Unit> = _events.asSharedFlow()

    fun emit() {
        // UI 没在监听时也不能丢：extraBufferCapacity=1 会保留最近一次。
        _events.tryEmit(Unit)
    }
}
