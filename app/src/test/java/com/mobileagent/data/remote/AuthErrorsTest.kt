package com.mobileagent.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthErrorsTest {

    @Test
    fun `wrong password maps to friendly chinese`() {
        assertEquals("邮箱或密码不正确", AuthErrors.map(400, "Failed to authenticate.", null, null))
    }

    @Test
    fun `banned account is explained clearly`() {
        val msg = AuthErrors.map(403, "account disabled", null, "banned")
        assertTrue(msg, msg.contains("无法登录"))
    }

    @Test
    fun `registration disabled is explained`() {
        val msg = AuthErrors.map(403, "", null, "registration_disabled")
        assertTrue(msg, msg.contains("未开放注册"))
    }

    @Test
    fun `agreement required is explained`() {
        val msg = AuthErrors.map(400, "", null, "agreement_required")
        assertTrue(msg, msg.contains("同意"))
    }

    @Test
    fun `turnstile failure is explained`() {
        val a = AuthErrors.map(400, "", null, "turnstile_required")
        val b = AuthErrors.map(400, "", null, "turnstile_failed")
        assertTrue(a, a.contains("人机校验"))
        assertEquals(a, b)
    }

    @Test
    fun `top level email_taken points to login`() {
        assertEquals("这个邮箱已经注册过了，直接登录就行", AuthErrors.map(409, "", null, "email_taken"))
    }

    @Test
    fun `duplicate email points to login`() {
        assertEquals(
            "这个邮箱已经注册过了，直接登录就行",
            AuthErrors.map(400, "Failed to create record.", "email", "validation_not_unique"),
        )
    }

    @Test
    fun `invalid email format`() {
        assertEquals("邮箱格式不正确", AuthErrors.map(400, "", "email", "validation_invalid_email"))
    }

    @Test
    fun `short password follows backend rule`() {
        assertEquals("密码太短：至少 8 位", AuthErrors.map(400, "", "password", "validation_length_min"))
    }

    @Test
    fun `duplicate email wins over generic create message`() {
        // 后端重复注册的 message 是泛化的 "Failed to create record."，
        // 必须靠字段级 code 才能给出真正有用的提示
        val mapped = AuthErrors.map(400, "Failed to create record.", "email", "validation_not_unique")
        assertTrue(mapped, mapped.contains("注册过"))
    }

    @Test
    fun `change password backend errors are localized`() {
        assertEquals("旧密码不正确", AuthErrors.map(400, "old password is incorrect", null, null))
        assertTrue(AuthErrors.map(400, "password must be 8-72 characters", null, null).contains("8–72"))
        assertTrue(AuthErrors.map(500, "token rotation failed", null, null).contains("旧密码仍然有效"))
        assertTrue(AuthErrors.map(400, "change failed", null, null).contains("修改失败"))
    }

    @Test
    fun `server error is friendly without exposing http code`() {
        val msg = AuthErrors.map(502, "", null, null)
        assertTrue(msg, msg.contains("服务器忙"))
        assertTrue("用户不该看到 502 之类的内部代号", !msg.contains("502"))
    }

    @Test
    fun `official apk mismatch gives actionable message`() {
        val msg = AuthErrors.map(403, "official app required", null, "apk_not_official")
        assertTrue(msg, msg.contains("官方"))
        assertTrue("不能落到通用 403 文案", msg != "操作被拒绝，请稍后再试")
    }

    @Test
    fun `device not bound tells user to sign in again`() {
        val msg = AuthErrors.map(403, "device not bound", null, "device_not_bound")
        assertTrue(msg, msg.contains("重新登录"))
    }

    @Test
    fun `unknown backend message passes through`() {
        assertEquals("some backend text", AuthErrors.map(400, "some backend text", null, null))
    }

    @Test
    fun `empty message gets friendly fallback without status code`() {
        val msg = AuthErrors.map(400, "", null, null)
        assertTrue(msg, msg.contains("操作失败"))
        assertTrue("用户不该看到 400 之类的内部代号", !msg.contains("400"))
    }
}
