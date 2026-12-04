package com.mobileagent.data.legal

/**
 * 协议版本候选（修复"勾了同意仍提示请先阅读"）。
 *
 * 背景：线上历史数据里同一个协议出现过两种写法——`v1-2026-10-17`（旧客户端常量）
 * 和 `2026-10-17`（云端 legal_docs 的 version）。服务端 login 钩子按字符串精确比较，
 * 版本前缀不一致就会返回 `agreement_required`，而客户端只重试一次旧常量，照样失败。
 *
 * 这里生成"同一版本的所有等价写法"，登录时逐个尝试（服务端记录哪种就用哪种），
 * 避免用户因为版本号格式差异被锁在登录页外。
 */
object AgreementVersions {

    private val LEGACY_PREFIX = Regex("^v\\d*-", RegexOption.IGNORE_CASE)

    /** 生成候选顺序：原样 → 去掉 vN- 前缀 → 补 v1- 前缀 → 内置旧常量；去重、去空。 */
    fun variants(version: String): List<String> {
        val raw = version.trim()
        val out = LinkedHashSet<String>()
        if (raw.isNotEmpty()) out.add(raw)
        val stripped = raw.replace(LEGACY_PREFIX, "").trim()
        if (stripped.isNotEmpty()) {
            out.add(stripped)
            out.add("v1-$stripped")
        }
        out.add(LegalVersionFallback.LEGACY)
        out.remove("")
        return out.toList()
    }
}
