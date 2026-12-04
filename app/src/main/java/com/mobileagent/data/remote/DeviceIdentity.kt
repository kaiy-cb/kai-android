package com.mobileagent.data.remote

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 设备标识（用于服务端设备绑定，P0-2）。
 *
 * 值来自 `Settings.Secure.ANDROID_ID`：同一设备同一 App 签名下稳定；恢复出厂/换机后变化。
 * 它**不是**安全凭据（可被 root 用户改/伪造），只用于"一台设备的大致识别 + 设备上限计数"；
 * 真正的授权仍由服务端 token/权益判定——不要把它当密钥用。
 */
@Singleton
class DeviceIdentity @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    /** 延迟取值：首次用到才读系统设置；读不到时用 "unknown"（不阻塞请求）。 */
    val id: String by lazy {
        runCatching {
            @SuppressLint("HardwareIds")
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty().ifBlank { "unknown" }
    }
}
