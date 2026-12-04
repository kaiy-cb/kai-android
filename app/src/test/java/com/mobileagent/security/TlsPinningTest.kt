package com.mobileagent.security

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 开源版请求拦截验收（JVM 侧证据）：
 * - 未配置后端时，KAI 接口请求在发出前就被拦截（服务端 0 请求）；
 * - BYOK 的普通模型接口请求不受拦截器影响。
 *
 * 说明：原项目的"自签证书 MITM + SPKI pinning"用例依赖线上域名与固定 pin，
 * 开源版默认 PIN_SPECS 为空（不做证书固定），该用例已随功能一起移除。
 */
class TlsPinningTest {

    @Test
    fun `未配置后端时 KAI 请求发出前被拒绝`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("{}"))
        server.start()
        try {
            val client = OkHttpClient.Builder()
                .addInterceptor(KaiEndpointGuard.interceptor)
                .build()
            val url = "http://127.0.0.1:${server.port}/api/kai/me"
            val err = assertThrows(IOException::class.java) {
                client.newCall(Request.Builder().url(url).build()).execute().close()
            }
            assertTrue(
                "错误信息应说明地址校验失败: " + err.message,
                err.message?.contains("服务端地址校验失败") == true,
            )
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `BYOK 主机请求不被拦截`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("{}"))
        server.start()
        try {
            val client = OkHttpClient.Builder()
                .addInterceptor(KaiEndpointGuard.interceptor)
                .build()
            val url = "http://127.0.0.1:${server.port}/v1/chat/completions"
            client.newCall(Request.Builder().url(url).build()).execute().use { assertEquals(200, it.code) }
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }
}
