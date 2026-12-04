package com.mobileagent.tools.web

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * 重定向守卫（**network interceptor**，逐跳生效）。
 *
 * 2026-10-28 用户要求删掉网页风控：这里**不再做 SSRF/私网/明文校验**，
 * 只保留两件与安全无关、但影响稳定性的收尾：
 * - 3xx 的 `Location` 解析不出来时给出可读的 IOException（而不是让 OkHttp 抛难懂的错）；
 * - 跟随跳转的次数上限由 OkHttp 自身控制（默认 20 次），不再额外拦截。
 *
 * 保留类名是因为联网工具已经把它挂在 network interceptor 上；直接把实现改成"只做跳转目标解析"，
 * 这样旧调用方零改动，行为与 `followRedirects=true` 一致。
 */
class RedirectGuard(
    private val allowPrivate: Boolean = false,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if (!response.isRedirect) return response

        val location = response.header("Location")
        if (location.isNullOrBlank()) {
            // 3xx 没有 Location：交给 OkHttp 按正常流程处理（通常会报错）
            return response
        }
        val next = request.url.resolve(location)
        if (next == null) {
            response.close()
            throw IOException("重定向目标无法解析：$location")
        }
        // 目标可解析：原样返回 3xx，由 OkHttp 继续跟随（不再做地址安全判定）
        return response
    }
}
