package com.mobileagent.ui.auth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthFormTest {

    @Test
    fun `login enabled with email any password and agreed`() {
        assertTrue(
            AuthForm.submitEnabled("a@b.com", "x", "", registerMode = false, busy = false, agreed = true),
        )
    }

    @Test
    fun `login disabled without agreement`() {
        // 协议同意是提交前置（用户要求：不勾不能登录/注册）
        assertFalse(
            AuthForm.submitEnabled("a@b.com", "secret", "", registerMode = false, busy = false, agreed = false),
        )
    }

    @Test
    fun `register disabled without agreement even when form valid`() {
        assertFalse(
            AuthForm.submitEnabled("a@b.com", "12345678", "12345678", registerMode = true, busy = false, agreed = false),
        )
    }

    @Test
    fun `login disabled without at sign`() {
        assertFalse(
            AuthForm.submitEnabled("ab.com", "secret", "", registerMode = false, busy = false, agreed = true),
        )
    }

    @Test
    fun `login disabled with blank password`() {
        assertFalse(
            AuthForm.submitEnabled("a@b.com", "   ", "", registerMode = false, busy = false, agreed = true),
        )
    }

    @Test
    fun `register needs eight chars and matching confirm`() {
        assertTrue(
            AuthForm.submitEnabled("a@b.com", "12345678", "12345678", registerMode = true, busy = false, agreed = true),
        )
        assertFalse(
            AuthForm.submitEnabled("a@b.com", "1234567", "1234567", registerMode = true, busy = false, agreed = true),
        )
        assertFalse(
            AuthForm.submitEnabled("a@b.com", "12345678", "12345679", registerMode = true, busy = false, agreed = true),
        )
    }

    @Test
    fun `busy disables submit`() {
        assertFalse(
            AuthForm.submitEnabled("a@b.com", "secret", "", registerMode = false, busy = true, agreed = true),
        )
    }

    @Test
    fun `email is trimmed before check`() {
        assertTrue(
            AuthForm.submitEnabled("  a@b.com  ", "secret", "", registerMode = false, busy = false, agreed = true),
        )
    }
}
