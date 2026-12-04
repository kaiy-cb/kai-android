package com.mobileagent.data.repo

import com.mobileagent.data.remote.KaiAccountClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 会员状态的本地缓存（2026-11-04 用户反馈：打开软件快速新建话题时，专家/自动档偶发显示未解锁，
 * 过一会儿才恢复——因为会员状态只在内存里，冷启动必须等网络）。
 *
 * 只用于**冷启动时先把上次已知的会员状态摆出来**（UI 不晃锁、自动档不因"未识别"被降级）；
 * 权威判定仍以服务端为准，随后台刷新覆盖。缓存超过 [MAX_AGE_MS] 或已过期则不再视为会员。
 */
internal object MembershipCacheCodec {

    /** 缓存最长可用期：超过就当没有（避免长期离线还显示会员）。 */
    const val MAX_AGE_MS = 7L * 24 * 3600 * 1000

    fun encode(info: KaiAccountClient.MembershipInfo, atMs: Long): String = buildJsonObject {
        put("at", atMs)
        put("plan", info.plan)
        put("planExpires", info.planExpires)
        put("isMember", info.isMember)
        put("daysLeft", info.daysLeft)
        put("cardUrl", info.cardUrl)
        put("priceNote", info.priceNote)
        put("benefits", kotlinx.serialization.json.JsonArray(info.benefits.map { kotlinx.serialization.json.JsonPrimitive(it) }))
        put("redeemEnabled", info.redeemEnabled)
        put("contact", info.contact)
        put("freeMode", info.freeMode)
        put("freeModeLabel", info.freeModeLabel)
        put("freeModeMode", info.freeModeMode)
        put("freeModeExpires", info.freeModeExpires)
        put("freeModeNote", info.freeModeNote)
    }.toString()

    /** 解码；格式坏/超期/已过期返回 null（调用方回退到"等网络"）。 */
    fun decode(raw: String?, nowMs: Long = System.currentTimeMillis()): Pair<KaiAccountClient.MembershipInfo, Long>? {
        if (raw.isNullOrBlank()) return null
        val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        val at = root["at"]?.jsonPrimitive?.longOrNull ?: return null
        if (nowMs - at > MAX_AGE_MS || at > nowMs + 5 * 60_000L) return null
        val freeMode = root["freeMode"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        val isMemberStored = root["isMember"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        // 过期即失效：付费到期 / 免费模式到期都不能再显示会员
        val planExpires = root["planExpires"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val freeExpires = root["freeModeExpires"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val expired = when {
            freeMode && freeExpires.isNotBlank() -> isPast(freeExpires, nowMs)
            !freeMode && planExpires.isNotBlank() -> isPast(planExpires, nowMs)
            else -> false
        }
        return KaiAccountClient.MembershipInfo(
            plan = root["plan"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            planExpires = planExpires,
            isMember = isMemberStored && !expired,
            daysLeft = root["daysLeft"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
            cardUrl = root["cardUrl"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            priceNote = root["priceNote"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            benefits = (root["benefits"] as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
            redeemEnabled = root["redeemEnabled"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true,
            contact = root["contact"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            freeMode = freeMode && !expired,
            freeModeLabel = root["freeModeLabel"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            freeModeMode = root["freeModeMode"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            freeModeExpires = freeExpires,
            freeModeNote = root["freeModeNote"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        ) to at
    }

    private fun isPast(iso: String, nowMs: Long): Boolean {
        val instant = runCatching { java.time.Instant.parse(iso.trim()) }.getOrNull() ?: return false
        return instant.toEpochMilli() <= nowMs
    }
}
