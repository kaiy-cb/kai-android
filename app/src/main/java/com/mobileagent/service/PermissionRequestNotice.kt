package com.mobileagent.service

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/** 任务运行时真正缺的权限种类。 */
enum class PermissionKind(val title: String) {
    SCREEN_CONTROL("控制屏幕权限"),
    FILE_ACCESS("文件访问权限"),
    ;

    /** 给用户看的一句话：这个权限是干嘛的、能不能用别的替代。 */
    val why: String
        get() = when (this) {
            SCREEN_CONTROL -> "读屏、点按、滑动都靠它；有 root 或 Shizuku 授权也算可用。"
            FILE_ACCESS -> "读取/写入手机文件（下载、照片、微信文件等）需要它；有 root 也可代替。"
        }
}

/** 一次"任务缺权限"的请求：只在工具真实失败时产生，不做状态常驻提醒。 */
data class PermissionRequest(val kind: PermissionKind, val reason: String)

/**
 * 运行时按需申请权限（用户要求：不要开箱时强制开，用到再弹窗说明原因）。
 *
 * 规则：
 * 1. **只由真实失败触发**（工具执行时发现没权限），不提前猜、不因"没开权限"常驻提示；
 * 2. **同一任务内同类提示去重**（AgentLoop 每轮开始调用 [beginRun] 清空）；
 * 3. 跳过就让它继续失败，会话里保留真实错误，不伪装成功；
 * 4. 不落盘、不含明文。
 */
object PermissionRequestNotice {

    private val _requests = MutableSharedFlow<PermissionRequest>(
        replay = 0,
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    val requests: SharedFlow<PermissionRequest> = _requests

    /** 最近一次还没被界面消费的请求（任务跑完回到聊天页时用，保证提示不丢）。 */
    @Volatile
    var pending: PermissionRequest? = null
        private set

    /** 本轮任务已经提示过的种类（同类去重）。 */
    private val requestedKinds = mutableSetOf<PermissionKind>()

    /** 每次 AgentLoop 开始新任务时调用：恢复"同类只提示一次"。 */
    @Synchronized
    fun beginRun() {
        requestedKinds.clear()
    }

    /** 由工具层调用：这次操作真实失败，缺 [kind] 权限。同类在本轮内只提示一次。 */
    @Synchronized
    fun request(kind: PermissionKind, reason: String) {
        if (!requestedKinds.add(kind)) return
        val request = PermissionRequest(kind, reason)
        pending = request
        _requests.tryEmit(request)
    }

    /** 界面已经展示/用户处理过：清掉，避免重复弹窗。 */
    @Synchronized
    fun consume() {
        pending = null
    }

    @Synchronized
    fun clearForTest() {
        pending = null
        requestedKinds.clear()
    }
}
