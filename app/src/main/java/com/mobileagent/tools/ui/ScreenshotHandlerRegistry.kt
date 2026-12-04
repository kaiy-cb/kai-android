package com.mobileagent.tools.ui

import java.util.concurrent.ConcurrentHashMap

internal typealias ScreenshotHandler = suspend (path: String, caption: String) -> Unit

/** Session callbacks and the optional debug/default callback have separate storage. */
internal class ScreenshotHandlerRegistry {
    private val sessions = ConcurrentHashMap<Long, ScreenshotHandler>()

    // ConcurrentHashMap rejects null keys even when Kotlin's key type is nullable.
    @Volatile
    var defaultHandler: ScreenshotHandler? = null

    fun set(conversationId: Long?, handler: ScreenshotHandler) {
        if (conversationId == null) defaultHandler = handler else sessions[conversationId] = handler
    }

    fun clear(conversationId: Long?) {
        if (conversationId == null) defaultHandler = null else sessions.remove(conversationId)
    }

    fun resolve(conversationId: Long?): ScreenshotHandler? =
        conversationId?.let { sessions[it] } ?: defaultHandler
}
