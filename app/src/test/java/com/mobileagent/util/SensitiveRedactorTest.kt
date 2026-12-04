package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SensitiveRedactorTest {

    @Test
    fun redactsOpenAiStyleKeys() {
        val out = SensitiveRedactor.redact("export KEY=sk-proj-abcdef1234567890abcdef")!!
        assertFalse(out.contains("sk-proj-abcdef1234567890abcdef"))
        assertTrue(out.contains(SensitiveRedactor.MASK))
    }

    @Test
    fun redactsBearerTokensKeepPrefix() {
        val out = SensitiveRedactor.redact("Authorization: Bearer abcdef1234567890abcdef")!!
        assertFalse(out.contains("abcdef1234567890abcdef"))
        assertTrue(out.contains("Bearer "))
    }

    @Test
    fun redactsPasswordAssignmentsButKeepsFieldName() {
        val out = SensitiveRedactor.redact("""{"password":"hunter2hunter2"}""")!!
        assertFalse(out.contains("hunter2hunter2"))
        assertTrue(out.contains("password"))
        assertTrue(out.contains(SensitiveRedactor.MASK))
    }

    @Test
    fun redactsAwsGithubGoogleAndJwt() {
        val aws = SensitiveRedactor.redact("AKIAIOSFODNN7EXAMPLE")!!
        assertFalse(aws.contains("AKIAIOSFODNN7EXAMPLE"))
        val gh = SensitiveRedactor.redact("ghp_abcdefghijklmnopqrstuvwxyz0123456789")!!
        assertFalse(gh.contains("ghp_abcdefghijklmnopqrstuvwxyz0123456789"))
        val google = SensitiveRedactor.redact("AIzaSyA1234567890abcdefghijklmnopqrstu")!!
        assertFalse(google.contains("AIzaSyA1234567890abcdefghijklmnopqrstu"))
        val jwt = SensitiveRedactor.redact("eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0In0.abcdefghijklmnop")!!
        assertFalse(jwt.contains("eyJhbGciOiJIUzI1NiJ9"))
    }

    @Test
    fun redactsProviderMaskedKeyAndRequestId() {
        val raw = "HTTP 401: Authentication Fails, Your api key: ****107a is invalid " +
            "[request_id: b3ffe465-10b2-43f2-a661-46b855b7d6f8]"
        val out = SensitiveRedactor.redact(raw)!!
        assertFalse("半遮罩 Key 不能保留", out.contains("****107a"))
        assertFalse("request id 不能保留", out.contains("b3ffe465"))
        assertTrue(out.contains(SensitiveRedactor.MASK))
    }

    @Test
    fun leavesNormalCommandsUntouched() {
        val cmd = "ls -la /sdcard/Download && echo done"
        assertEquals(cmd, SensitiveRedactor.redact(cmd))
        val chat = "帮我把微信里张三的未读消息读一下"
        assertEquals(chat, SensitiveRedactor.redact(chat))
    }

    @Test
    fun doesNotOverRedactShortValues() {
        val text = "password: 1234abcd but also token count 42"
        // 8 位以上才当凭据处理；字段名保留
        assertTrue(SensitiveRedactor.redact(text)!!.contains("password"))
    }

    @Test
    fun nullAndEmptyStayAsIs() {
        assertEquals(null, SensitiveRedactor.redact(null))
        assertEquals("", SensitiveRedactor.redact(""))
        assertEquals("", SensitiveRedactor.redactArguments(null))
        assertEquals("", SensitiveRedactor.redactOutput(null))
    }
}
