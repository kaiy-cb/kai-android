package com.mobileagent.ui.auth

/**
 * 登录/注册表单的纯逻辑（可单测）：什么时候能点提交。
 *
 * 注册密码标准与后端一致（至少 8 位）+ 两次输入一致；登录不设标准、非空即可
 * （老账号的密码可能是任何历史形态，前端不该用新规则把人拦在外面）。
 * **协议同意是两者的共同前置**（用户要求：不勾不能登录/注册）。
 */
object AuthForm {

    /** 注册密码最短长度（与后端 users 集合的校验一致）。 */
    const val MIN_PASSWORD = 8

    fun submitEnabled(
        email: String,
        password: String,
        confirm: String,
        registerMode: Boolean,
        busy: Boolean,
        agreed: Boolean,
    ): Boolean {
        if (busy) return false
        if (!agreed) return false
        if (!email.trim().contains("@")) return false
        return if (registerMode) {
            password.length >= MIN_PASSWORD && confirm == password
        } else {
            password.isNotBlank()
        }
    }
}
