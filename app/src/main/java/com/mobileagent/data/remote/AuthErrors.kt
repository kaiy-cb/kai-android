package com.mobileagent.data.remote

/**
 * 账号接口的错误文案映射（纯函数，可单测）。
 *
 * 后端的报错是给机器看的（message + field code / 顶层 code），
 * 这里统一翻成用户一眼能懂的中文——登录页直接把返回值显示出来。
 */
object AuthErrors {

    /**
     * @param status HTTP 状态码
     * @param message 后端 message/error 字段（可能为空）
     * @param field 出问题的字段名（后端 data 下第一个对象字段，如 email / password）
     * @param code 错误码：字段级（validation_*）或顶层业务码（banned / agreement_required / …）
     */
    fun map(status: Int, message: String, field: String?, code: String?): String = when {
        // ---------- 顶层业务码 ----------
        code == "banned" -> "账号状态异常，暂时无法登录。如有疑问请联系客服"
        code == "registration_disabled" -> "当前未开放注册，请稍后再试"
        code == "agreement_required" -> "请先阅读并同意《用户协议》与《隐私政策》"
        code == "turnstile_required" || code == "turnstile_failed" -> "人机校验未通过，请重试"
        code == "email_taken" -> "这个邮箱已经注册过了，直接登录就行"
        code == "official_apk_required" ->
            "当前安装包未通过官方验证（可能被修改或重签名），请从官方渠道安装最新版本"
        // 2026-11-10：云端 sync 路由的 apk_claim 403（服务端 code=apk_not_official）。
        // 之前落到下面的 403 通用文案，用户只看到"操作被拒绝"，无法知道该重新装官方包。
        code == "apk_not_official" ->
            "当前安装包不在官方发布列表，云同步暂不可用；请从官方渠道安装最新版本后重试"
        code == "device_not_bound" ->
            "当前设备未绑定账号，请重新登录后再试"
        code == "app_update_required" -> "请更新到最新版本后再登录"
        code == "device_identity_mismatch" ->
            "当前安装包与设备授权不一致，请从官方渠道安装最新版本后重试"
        code == "identity_headers_required" -> "请更新到最新版本后再登录"
        code == "hw_signature_required" || code == "hw_signature_invalid" ||
            code == "hw_signature_replayed" || code == "hw_identity_required" ->
            "当前安装包未通过设备验证，请从官方渠道安装最新版本后重试"
        code == "hw_verify_unavailable" -> "安全校验暂时不可用，请稍后重试"
        // ---------- 字段级校验 ----------
        field == "email" && code == "validation_not_unique" -> "这个邮箱已经注册过了，直接登录就行"
        field == "email" && code == "validation_invalid_email" -> "邮箱格式不正确"
        field == "password" && code == "validation_length_min" -> "密码太短：至少 8 位"
        field == "passwordConfirm" && code == "validation_values_mismatch" -> "两次输入的密码不一致"
        // ---------- 其他 ----------
        message == "Failed to authenticate." -> "邮箱或密码不正确"
        message == "account disabled" -> "账号状态异常，暂时无法登录。如有疑问请联系客服"
        // 2026-10-31 真机：改密码页曾把服务端英文原文直接显示给用户（"old password is incorrect"）。
        // 账号相关的服务端报错统一在这里翻成中文。
        message.contains("old password", ignoreCase = true) -> "旧密码不正确"
        message.contains("password must be", ignoreCase = true) -> "新密码长度需为 8–72 位"
        message.contains("token rotation failed", ignoreCase = true) ->
            "暂时无法完成改密，请稍后重试（旧密码仍然有效）"
        message.contains("change failed", ignoreCase = true) -> "修改失败，请稍后重试"
        status == 403 -> "操作被拒绝，请稍后再试"
        status == 429 -> "操作太频繁，稍等片刻再试"
        status == 404 -> "App 版本过旧或服务地址异常，请更新到最新版本后重试"
        status >= 500 -> "服务器忙，请稍后再试"
        else -> message.ifBlank { "操作失败，请稍后再试" }
    }
}
