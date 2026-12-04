package com.mobileagent.security

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log

/** DEBUG-ONLY：验证 native 反代理校验（Ed25519 验签 / endpoint 校验）是否真的在设备上工作。 */
class DebugSecurityReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pub = intent.getStringExtra("pub").orEmpty()
        val msgDirect = intent.getStringExtra("msg")
        val msg = msgDirect ?: runCatching {
            Base64.decode(intent.getStringExtra("msg_b64").orEmpty(), Base64.DEFAULT).decodeToString()
        }.getOrDefault("")
        val sig = intent.getStringExtra("sig").orEmpty()
        val verified = if (pub.isNotBlank() && msg.isNotBlank() && sig.isNotBlank()) {
            KaiNative.verifyEd25519(pub, msg, sig)
        } else null
        // 篡改检测：改动一个字节必须验签失败
        val tampered = if (msg.isNotEmpty()) msg.substring(0, msg.length - 1) + (if (msg.last() == '}') ' ' else '}') else ""
        val tamperOk = if (pub.isNotBlank() && tampered.isNotBlank() && sig.isNotBlank()) {
            KaiNative.verifyEd25519(pub, tampered, sig)
        } else null
        // native 只做通用校验（https + host 非空 + 端口合法）；具体 host 白名单在 Kotlin 层。
        val endpointOk = KaiNative.validateKaiEndpoint("https", "debug.local", 443)
        val badHttp = KaiNative.validateKaiEndpoint("http", "debug.local", 443)
        val emptyHost = KaiNative.validateKaiEndpoint("https", "", 443)
        Log.i("KAI_SELFTEST", "ed25519=$verified tampered=$tamperOk endpoint_https=$endpointOk http=$badHttp empty_host=$emptyHost")
    }
}
