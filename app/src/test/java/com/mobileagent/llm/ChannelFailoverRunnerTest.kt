package com.mobileagent.llm

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 非流式辅助请求（压缩 / 子代理 / 标题）的渠道切换测试。
 * 不碰网络：用假 attempt 模拟不同错误。
 */
class ChannelFailoverRunnerTest {

    private fun route(provider: String, key: Int = 0): ChannelRoute = ChannelRoute(
        providerId = provider,
        label = provider,
        model = "m",
        keyIndex = key,
        keyCount = 1,
        config = LlmConfig(baseUrl = "http://127.0.0.1", apiKey = "k", model = "m"),
    )

    private fun http(code: Int): Throwable = LlmException("HTTP $code: boom", httpStatus = code)

    @Test
    fun authErrorOnFirstChannel_fallsBackToSecondChannel() = runBlocking {
        KeyCooldownStore.clearForTest()
        val tried = mutableListOf<String>()
        val result = ChannelFailoverRunner.run(
            listOf(route("a"), route("b")),
        ) { r ->
            tried += r.providerId
            if (r.providerId == "a") throw http(401)
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(listOf("a", "b"), tried)
    }

    @Test
    fun rateLimitedChannel_isSkippedOnNextCall_duringCooldown() = runBlocking {
        KeyCooldownStore.clearForTest()
        val tried = mutableListOf<String>()
        val routes = listOf(route("a"), route("b"))
        val first = ChannelFailoverRunner.run(routes) { r ->
            tried += r.providerId
            if (r.providerId == "a") throw http(429)
            "ok"
        }
        assertEquals("ok", first)
        assertTrue(KeyCooldownStore.remainingMs(routes[0].slotId) > 0L)

        // 冷却期内下一条辅助请求会跳过 a，直接从 b 开始
        val second = ChannelFailoverRunner.run(routes) { r ->
            tried += r.providerId
            "ok2"
        }
        assertEquals("ok2", second)
        assertEquals(listOf("a", "b", "b"), tried)
        KeyCooldownStore.clearForTest()
    }

    @Test
    fun parameterError_isNotSwitched_andBubblesImmediately() = runBlocking {
        KeyCooldownStore.clearForTest()
        val tried = mutableListOf<String>()
        var thrown: Throwable? = null
        try {
            ChannelFailoverRunner.run(listOf(route("a"), route("b"))) { r ->
                tried += r.providerId
                throw http(400)
            }
        } catch (t: Throwable) {
            thrown = t
        }
        assertEquals(400, (thrown as LlmException).httpStatus)
        assertEquals("400 不该换渠道", listOf("a"), tried)
    }

    @Test
    fun allChannelsFail_returnsLastError() = runBlocking {
        KeyCooldownStore.clearForTest()
        var thrown: Throwable? = null
        try {
            ChannelFailoverRunner.run(listOf(route("a"), route("b"))) { r ->
                throw http(if (r.providerId == "a") 401 else 503)
            }
        } catch (t: Throwable) {
            thrown = t
        }
        assertEquals("应报最后一个渠道的错误", 503, (thrown as LlmException).httpStatus)
    }

    @Test
    fun allChannelsCoolingDown_stillTriesOnce_insteadOfFailingImmediately() = runBlocking {
        KeyCooldownStore.clearForTest()
        val routes = listOf(route("a"))
        KeyCooldownStore.mark(routes[0].slotId)
        var attempts = 0
        val result = ChannelFailoverRunner.run(routes) {
            attempts++
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(1, attempts)
        KeyCooldownStore.clearForTest()
    }
}
