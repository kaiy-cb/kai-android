package com.mobileagent.data.sessionlog

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SessionEventRecorderTest {

    private lateinit var dir: File
    private lateinit var log: SessionEventLog
    private lateinit var recorder: SessionEventRecorder

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("kai-session-recorder").toFile()
        log = SessionEventLog(dir)
        recorder = SessionEventRecorder(log)
    }

    @After
    fun tearDown() {
        recorder.close()
        dir.deleteRecursively()
    }

    @Test
    fun `records events in order and flush drains the queue`() = runBlocking {
        repeat(50) { i ->
            recorder.record(
                1,
                SessionEventType.USER_MESSAGE,
                buildJsonObject { put("i", i) },
            )
        }
        assertTrue(recorder.flush())

        val read = log.read(1)
        assertEquals(50, read.events.size)
        assertEquals((1L..50L).toList(), read.events.map { it.seq })
        assertEquals(
            (0..49).toList(),
            read.events.map { it.payload["i"]?.toString()?.toInt() },
        )
        assertNull(recorder.lastError)
        assertEquals(0L, recorder.droppedCount)
    }

    @Test
    fun `multiple conversations stay isolated`() = runBlocking {
        recorder.record(1, SessionEventType.USER_MESSAGE)
        recorder.record(2, SessionEventType.ASSISTANT_MESSAGE)
        recorder.record(1, SessionEventType.TOOL_RESULT)
        assertTrue(recorder.flush())

        assertEquals(2, log.read(1).events.size)
        assertEquals(1, log.read(2).events.size)
    }

    @Test
    fun `disabled recorder is a safe no-op`() {
        val disabled = SessionEventRecorder.disabled()
        assertFalse(disabled.enabled)
        disabled.record(1, SessionEventType.USER_MESSAGE)
        runBlocking { assertTrue(disabled.flush()) }
        assertEquals(0L, disabled.droppedCount)
    }
}
