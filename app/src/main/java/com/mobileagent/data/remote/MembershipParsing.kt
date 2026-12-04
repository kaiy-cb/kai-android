package com.mobileagent.data.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 会员接口的**纯解析 / 错误映射**（2026-10-28 会员体系，契约见
 * `docs/MEMBERSHIP-DESIGN-2026-10-28.md` §2.1）。
 *
 * 为什么单独抽出来：网络调用没法在 JVM 单测里跑，但字段口径是 UI 直接读的契约
 * （plan/plan_expires/is_member/days_left/card_url/...），解析错了会让整页显示空白。
 * 这里不碰网络与 Android，测试直接用契约 JSON 断言。
 *
 * 容错原则：
 * - 字段缺失一律给安全默认值（字符串空、数字 0、布尔 false），不抛异常；
 * - 顶层可能直接是字段，也可能包一层 `payload`（服务端两种风格都出现过），两种都认；
 * - 只有"响应根本不是 JSON 对象"才算格式异常。
 */
internal object MembershipParsing {

    /** 顶层对象或 `payload` 子对象（兼容两种返回风格）。 */
    private fun JsonObject.objectOrPayload(): JsonObject =
        (this["payload"] as? JsonObject) ?: this

    private fun JsonObject.string(key: String): String =
        (this[key] as? JsonPrimitive)?.content.orEmpty()

    /** 数字字段：服务端可能给 3 / 3.0 / "3"，统一按 Double 收窄。 */
    private fun JsonObject.int(key: String): Int {
        val raw = (this[key] as? JsonPrimitive)?.content ?: return 0
        return raw.toDoubleOrNull()?.toInt() ?: raw.toIntOrNull() ?: 0
    }

    private fun JsonObject.bool(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false

    /** `GET /api/kai/ent/membership` 的解析。 */
    fun parseMembership(json: Json, text: String): KaiAccountClient.MembershipInfo {
        val root = parseObject(json, text)
        val o = root.objectOrPayload()
        val benefits = (o["benefits"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { s -> s.isNotBlank() } }
            .orEmpty()
        return KaiAccountClient.MembershipInfo(
            plan = o.string("plan").ifBlank { "free" },
            planExpires = o.string("plan_expires"),
            isMember = o.bool("is_member"),
            daysLeft = o.int("days_left"),
            cardUrl = o.string("card_url"),
            priceNote = o.string("price_note"),
            benefits = benefits,
            redeemEnabled = o.bool("redeem_enabled"),
            contact = o.string("contact"),
            freeMode = o.bool("free_mode"),
            freeModeLabel = o.string("free_mode_label").ifBlank { "免费模式" },
            freeModeMode = o.string("free_mode_mode"),
            freeModeExpires = o.string("free_mode_expires"),
            freeModeNote = o.string("free_mode_note"),
        )
    }

    /** `POST /api/kai/ent/redeem` 的成功响应（`ok` 字段 + 结果字段）。 */
    data class RedeemEnvelope(
        val ok: Boolean,
        val result: KaiAccountClient.RedeemResult,
    )

    fun parseRedeem(json: Json, text: String): RedeemEnvelope {
        val root = parseObject(json, text)
        val o = root.objectOrPayload()
        return RedeemEnvelope(
            // 契约里成功响应带 ok:true；老服务端可能省略 → 有 plan/days_left 就视为成功
            ok = (o["ok"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
                ?: (o.string("plan").isNotBlank()),
            result = KaiAccountClient.RedeemResult(
                plan = o.string("plan"),
                planExpires = o.string("plan_expires"),
                daysLeft = o.int("days_left"),
                durationLabel = o.string("duration_label"),
            ),
        )
    }

    /**
     * 兑换失败的用户可读文案。
     *
     * 服务端约定：错误统一 `400 {error:"invalid_or_used"}`（**不泄露**具体是"不存在/已用完/已过期"），
     * 所以客户端也不能猜，只能给一句包含三种可能的中性文案。
     */
    fun redeemErrorMessage(json: Json, status: Int, body: String): String {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val code = (root?.get("error") as? JsonPrimitive)?.content
            ?: (root?.get("code") as? JsonPrimitive)?.content
            ?: (root?.get("message") as? JsonPrimitive)?.content
        return when (code) {
            "invalid_or_used" -> "兑换码无效、已使用或已过期"
            "redeem_disabled" -> "兑换功能暂未开放"
            "rate_limited" -> "操作太频繁，稍等片刻再试"
            "unauthenticated", "unauthorized" -> "请先登录后再兑换"
            else -> when {
                status == 401 -> "登录已过期，请重新登录"
                status == 429 -> "操作太频繁，稍等片刻再试"
                status >= 500 -> "服务器忙，请稍后再试"
                else -> "兑换失败，请检查兑换码后重试"
            }
        }
    }

    private fun parseObject(json: Json, text: String): JsonObject =
        json.parseToJsonElement(text) as? JsonObject
            ?: throw IllegalArgumentException("服务器返回格式异常")
}
