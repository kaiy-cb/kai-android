package com.mobileagent.util

import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-28 守卫放松后：`GuardedDns` 退化为**纯透传**（不再做 DNS rebinding / 私网 / 解析失败拦截）。
 *
 * 保留类名是因为共享 OkHttpClient 在 di/AppModule 里已经挂了它；实现改成透传后，
 * 全局网络栈不会再因为"域名解析到私网/解析失败"被自家守卫拦掉。
 */
class GuardedDnsTest {

    private fun address(ip: String): InetAddress = InetAddress.getByName(ip)

    @Test
    fun delegateResultIsReturnedUnchanged() {
        val delegate = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(address("8.8.4.4"), address("1.1.1.1"))
        }
        assertEquals(listOf(address("8.8.4.4"), address("1.1.1.1")), GuardedDns(delegate).lookup("dns.example"))
    }

    @Test
    fun privateAndLoopbackResultsPassThrough() {
        val local = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(address("127.0.0.1"))
        }
        assertEquals(listOf(address("127.0.0.1")), GuardedDns(local).lookup("evil.example"))

        val lan = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(address("192.168.1.10"))
        }
        assertEquals(listOf(address("192.168.1.10")), GuardedDns(lan).lookup("ollama.local"))
    }

    @Test
    fun resolverFailureIsPropagatedAsIsNotWrappedAsSecurityPolicy() {
        val failing = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                throw UnknownHostException("simulated resolver failure")
        }
        try {
            GuardedDns(failing).lookup("example.com")
            throw AssertionError("解析失败应该原样抛给调用方")
        } catch (e: UnknownHostException) {
            assertTrue("错误信息原样透传（不再包装成安全拒绝）", (e.message ?: "").contains("resolver"))
        }
    }

    @Test
    fun systemDnsConstructorWorksForLiteralAddress() {
        // 纯字面量不查网络；证明默认构造仍可用
        val addresses = GuardedDns().lookup("1.1.1.1")
        assertEquals(1, addresses.size)
    }
}
