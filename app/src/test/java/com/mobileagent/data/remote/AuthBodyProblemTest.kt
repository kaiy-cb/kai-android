package com.mobileagent.data.remote

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 登录/续期响应体的兜底校验（2026-10-29 真机内测 bug 的回归测试）。
 *
 * 真实故障：生产后端（旧版 main.pb.js）密码错误时返回 **HTTP 200 + 空 body**，
 * 旧客户端直接 `parseToJsonElement("")` → 用户看到
 * "Cannot read Json element because of unexpected end of the input at path: $ / JSON input: "。
 *
 * 这里锁住三条：
 * 1. 空 body 必须换成人话，且不能提到 JSON/解析这类技术词；
 * 2. 非 JSON（网关错误页/HTML）也要人话；
 * 3. 正常响应不能被误判成错误。
 */
class AuthBodyProblemTest {

    @Test
    fun emptySuccessBodyBecomesHumanMessage() {
        val msg = KaiAccountClient.authBodyProblem("")
        assertTrue("空 body 必须给可读原因：$msg", msg != null)
        assertTrue("要指出账号/密码或服务不可用：$msg", msg!!.contains("账号或密码"))
        assertTrue("不能把 JSON 解析异常文本抛给用户：$msg", !msg.contains("Json element"))
        // 带空白的空 body 同样处理
        assertTrue(KaiAccountClient.authBodyProblem("   \n ") != null)
    }

    @Test
    fun nonJsonBodyIsReportedAsFormatProblem() {
        val msg = KaiAccountClient.authBodyProblem("<html><body>502 Bad Gateway</body></html>")
        assertTrue("非 JSON 要提示格式异常：$msg", msg != null && msg.contains("格式异常"))
        assertTrue("续期场景文案要区分动作：$msg", KaiAccountClient.authBodyProblem("", "登录续期")!!.contains("登录续期"))
    }

    @Test
    fun validBodyWithTokenIsAccepted() {
        assertNull(
            KaiAccountClient.authBodyProblem(
                """{"token":"abc123","record":{"id":"u1","email":"a@b.c"}}""",
            ),
        )
    }

    @Test
    fun jsonWithoutTokenIsRejected() {
        val msg = KaiAccountClient.authBodyProblem("""{"record":{"id":"u1"}}""")
        assertTrue("没有 token 不能当成功：$msg", msg != null && msg.contains("没有返回凭据"))
    }
}
