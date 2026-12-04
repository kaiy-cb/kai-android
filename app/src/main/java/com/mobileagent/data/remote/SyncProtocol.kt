package com.mobileagent.data.remote

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Wire parsing shared by sync requests and focused protocol regressions. */
internal object SyncProtocol {
    fun nextCursor(root: JsonObject): String? = (root["next_cursor"] as? JsonPrimitive)?.contentOrNull

    fun appliedRevisions(root: JsonObject): Map<String, Int> = buildMap {
        (root["applied"] as? JsonArray)?.forEach { element ->
            val item = element as? JsonObject ?: return@forEach
            val key = (item["key"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
            val rev = (item["rev"] as? JsonPrimitive)?.content?.toIntOrNull() ?: return@forEach
            if (key.isNotEmpty() && rev > 0) put(key, rev)
        }
    }
}
