package com.mobileagent.tools.web

import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 重定向守卫（network interceptor）在 2026-10-28 放松后的语义：
 * **不做任何地址安全判定**（私网/回环/明文都放行），只保留"跳转目标可解析"的兜底。
 * 跟随次数上限由 OkHttp 自身控制。
 */
class RedirectGuardTest {

    private fun responseFor(requestUrl: String, code: Int, location: String?): Response {
        val request = Request.Builder().url(requestUrl).build()
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("resp")
            .body("".toResponseBody(null))
        location?.let { builder.header("Location", it) }
        return builder.build()
    }

    private class OneHopChain(private val response: Response) : Interceptor.Chain {
        override fun request(): Request = response.request
        override fun proceed(request: Request): Response = response
        override fun connection() = null
        override fun call() = throw UnsupportedOperationException()
        override fun connectTimeoutMillis() = 0
        override fun withConnectTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
        override fun readTimeoutMillis() = 0
        override fun withReadTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
        override fun writeTimeoutMillis() = 0
        override fun withWriteTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
    }

    @Test
    fun redirectToLocalhostPassesThrough() {
        // 2026-10-28：本地预览/开发服务经常靠 302 跳到 127.0.0.1，不再拦
        val chain = OneHopChain(responseFor("https://example.com/x", 302, "http://127.0.0.1:8080/secret"))
        val response = RedirectGuard(allowPrivate = false).intercept(chain)
        assertEquals(302, response.code)
    }

    @Test
    fun redirectToPrivateRangePassesThrough() {
        val chain = OneHopChain(responseFor("https://example.com/x", 302, "http://192.168.1.1/admin"))
        val response = RedirectGuard(allowPrivate = false).intercept(chain)
        assertEquals(302, response.code)
    }

    @Test
    fun publicRedirectPassesThrough() {
        val chain = OneHopChain(responseFor("https://www.bing.com/search?q=x", 302, "https://cn.bing.com/search?q=x"))
        val response = RedirectGuard(allowPrivate = false).intercept(chain)
        assertEquals(302, response.code)
    }

    @Test
    fun relativeRedirectPassesThrough() {
        val chain = OneHopChain(responseFor("https://example.com/a/b", 302, "/next"))
        val response = RedirectGuard(allowPrivate = false).intercept(chain)
        assertEquals(302, response.code)
    }

    @Test
    fun redirectWithoutLocationPassesThrough() {
        val chain = OneHopChain(responseFor("https://example.com/x", 302, null))
        val response = RedirectGuard(allowPrivate = false).intercept(chain)
        assertEquals(302, response.code)
    }

    @Test
    fun localEntryUrlPassesThrough() {
        val chain = OneHopChain(responseFor("http://127.0.0.1:8080/", 200, null))
        val response = RedirectGuard(allowPrivate = false).intercept(chain)
        assertEquals(200, response.code)
    }

    @Test
    fun unparsableLocationGivesReadableError() {
        val chain = OneHopChain(responseFor("https://example.com/x", 302, "http://[::bad"))
        try {
            RedirectGuard(allowPrivate = false).intercept(chain)
            throw AssertionError("Location 解析失败时应抛出可读 IOException")
        } catch (e: IOException) {
            assertTrue("报错要说清是重定向目标问题：" + e.message, (e.message ?: "").contains("重定向"))
        }
    }
}
