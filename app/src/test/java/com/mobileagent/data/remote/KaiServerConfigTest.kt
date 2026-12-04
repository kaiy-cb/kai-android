package com.mobileagent.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 开源版默认配置的行为契约。
 *
 * 没有注入 `-PkaiServerBase` 时：
 * - 不得声明"已配置服务端"；
 * - 网络层仍要拿到一个**可解析**的地址（空串会让 OkHttp 抛 IllegalArgumentException 崩调用方），
 *   且这个地址必须是本机 discard 端口，不产生任何外部流量；
 * - 账号客户端不得指向任何私有域名。
 */
class KaiServerConfigTest {

    @Test
    fun `默认构建未配置服务端`() {
        assertEquals("", KaiServerConfig.configuredBaseUrl)
        assertFalse(KaiServerConfig.isConfigured)
        assertEquals("", KaiServerConfig.host)
    }

    @Test
    fun `未配置时网络层用本机 discard 地址`() {
        assertEquals("http://127.0.0.1:9", KaiServerConfig.effectiveBaseUrl)
        assertFalse(KaiServerConfig.isHttps)
    }

    @Test
    fun `账号客户端在未配置时只指向本机 discard 端口`() {
        assertEquals("http://127.0.0.1:9", KaiAccountClient.BASE_URL)
        assertEquals(KaiServerConfig.effectiveBaseUrl, KaiAccountClient.BASE_URL)
        assertFalse(KaiAccountClient.BASE_URL.startsWith("https://"))
    }
}
