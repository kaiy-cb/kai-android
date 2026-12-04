package com.mobileagent.data.repo

import com.mobileagent.data.remote.KaiAccountClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 权益快照的本地缓存（2026-11-04，与 [MembershipCacheCodec] 一起解决冷启动竞态）。
 *
 * 冷启动还没拉到 `/ent/snapshot` 时，`canUseExpertModes()` 会因为快照缺失把会员降成标准档
 * （真机现象：自动档刚建话题那几秒显示未解锁/子代理不可用）。这里把上次快照落盘，
 * 启动时先当"新鲜"摆出来，网络刷新后覆盖；真正的付费动作仍由服务端判定。
 */
internal object EntitlementSnapshotCodec {

    const val MAX_AGE_MS = 7L * 24 * 3600 * 1000

    fun encode(snapshot: EntitlementRepository.Snapshot, atMs: Long = snapshot.fetchedAtMs): String =
        buildJsonObject {
            put("at", atMs)
            put("plan", snapshot.plan)
            put("planExpires", snapshot.planExpires)
            put("ttlMs", snapshot.ttlMs)
            putJsonObject("features") {
                snapshot.features.forEach { (name, f) ->
                    putJsonObject(name) {
                        put("ok", f.ok)
                        put("reason", f.reason)
                        put("quotaLeft", f.quotaLeft)
                        put("quotaLimit", f.quotaLimit)
                    }
                }
            }
        }.toString()

    fun decode(raw: String?, nowMs: Long = System.currentTimeMillis()): EntitlementRepository.Snapshot? {
        if (raw.isNullOrBlank()) return null
        val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        val at = root["at"]?.jsonPrimitive?.longOrNull ?: return null
        if (nowMs - at > MAX_AGE_MS || at > nowMs + 5 * 60_000L) return null
        val featuresRoot = root["features"] as? JsonObject ?: JsonObject(emptyMap())
        val features = featuresRoot.mapValues { (_, el) ->
            val o = el as? JsonObject ?: return@mapValues KaiAccountClient.EntFeature(false, "offline", -1, 0)
            KaiAccountClient.EntFeature(
                ok = o["ok"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false,
                reason = o["reason"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                quotaLeft = o["quotaLeft"]?.jsonPrimitive?.intOrNull ?: -1,
                quotaLimit = o["quotaLimit"]?.jsonPrimitive?.intOrNull ?: 0,
            )
        }
        return EntitlementRepository.Snapshot(
            plan = root["plan"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            planExpires = root["planExpires"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            features = features,
            // 注意：cache 载入时把 fetchedAt 当成"现在"，保证 isFresh 为 true；
            // 真实拉取时间由调用方记录，并在后台刷新后覆盖（见 EntitlementRepository.init）。
            fetchedAtMs = nowMs,
            ttlMs = root["ttlMs"]?.jsonPrimitive?.longOrNull ?: 300_000L,
        )
    }
}
