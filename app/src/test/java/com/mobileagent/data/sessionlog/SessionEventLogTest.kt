package com.mobileagent.data.sessionlog

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SessionEventLogTest {

    private lateinit var dir: File
    private lateinit var log: SessionEventLog

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("kai-session-log").toFile()
        log = SessionEventLog(dir)
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun payload(text: String) = buildJsonObject { put("text", text) }

    /** 从 JSON payload 取回原始文本（JsonPrimitive.content 负责反转义）。 */
    private fun JsonObject.text(): String? = (this["text"] as? JsonPrimitive)?.content

    @Test
    fun `append then read keeps header order and monotonic seq`() {
        assertTrue(log.append(7, SessionEventType.USER_MESSAGE, payload("你好")))
        assertTrue(log.append(7, SessionEventType.ASSISTANT_MESSAGE, payload("收到")))
        assertTrue(log.append(7, SessionEventType.TOOL_RESULT, payload("ok")))

        val read = log.read(7)
        assertEquals(SESSION_EVENT_FORMAT, read.header?.format)
        assertEquals(SESSION_EVENT_VERSION, read.header?.version)
        assertEquals(7L, read.header?.conversationId)
        assertEquals(listOf(1L, 2L, 3L), read.events.map { it.seq })
        assertEquals(
            listOf(
                SessionEventType.USER_MESSAGE,
                SessionEventType.ASSISTANT_MESSAGE,
                SessionEventType.TOOL_RESULT,
            ),
            read.events.map { it.type },
        )
        assertEquals("你好", read.events[0].payload.text())
        assertFalse(read.trailingPartialDropped)
        assertFalse(read.incompatible)
    }

    @Test
    fun `new instance resumes seq from existing file`() {
        assertTrue(log.append(1, SessionEventType.USER_MESSAGE, payload("a")))
        assertTrue(log.append(1, SessionEventType.USER_MESSAGE, payload("b")))

        // 模拟进程重启：新实例没有内存缓存，应从文件恢复 seq
        val restarted = SessionEventLog(dir)
        assertTrue(restarted.append(1, SessionEventType.USER_MESSAGE, payload("c")))

        val read = restarted.read(1)
        assertEquals(listOf(1L, 2L, 3L), read.events.map { it.seq })
    }

    @Test
    fun `crash partial trailing line is ignored`() {
        assertTrue(log.append(2, SessionEventType.USER_MESSAGE, payload("ok-1")))
        assertTrue(log.append(2, SessionEventType.USER_MESSAGE, payload("ok-2")))

        // 模拟写到一半被杀：没有换行结尾的半截 JSON
        FileOutputStream(log.fileFor(2), true).use { out ->
            out.write("""{"v":1,"seq":3,"ts":0,"type":"user_mess""".toByteArray(Charsets.UTF_8))
        }

        val read = log.read(2)
        assertEquals(2, read.events.size)
        assertTrue(read.trailingPartialDropped)

        // 半截尾巴之后仍能继续追加：新事件 seq 接在已提交事件之后
        assertTrue(log.append(2, SessionEventType.USER_MESSAGE, payload("ok-3")))
        assertEquals(listOf(1L, 2L, 3L), log.read(2).events.map { it.seq })
    }

    @Test
    fun `future format version is incompatible and never written`() {
        val file = log.fileFor(3)
        FileOutputStream(file, false).use { out ->
            out.write(
                """{"format":"kai-session-events","version":99,"conversationId":3,"createdAt":0}"""
                    .toByteArray(Charsets.UTF_8),
            )
            out.write("\n".toByteArray())
        }
        val before = file.length()

        val read = log.read(3)
        assertTrue(read.incompatible)
        assertTrue(read.events.isEmpty())

        assertFalse(log.append(3, SessionEventType.USER_MESSAGE, payload("x")))
        assertEquals(before, log.fileFor(3).length())
    }

    @Test
    fun `conversations are isolated`() {
        assertTrue(log.append(11, SessionEventType.USER_MESSAGE, payload("c11")))
        assertTrue(log.append(22, SessionEventType.USER_MESSAGE, payload("c22")))

        assertEquals(1, log.read(11).events.size)
        assertEquals(1, log.read(22).events.size)
        assertEquals("c11", log.read(11).events[0].payload.text())
        assertEquals(listOf(11L, 22L), log.listConversationIds())
    }

    @Test
    fun `unicode payload round trips`() {
        val text = "带 emoji 😀 和换行\n第二行"
        assertTrue(log.append(5, SessionEventType.ASSISTANT_MESSAGE, payload(text)))
        val read = log.read(5)
        assertEquals(text, read.events[0].payload.text())
    }

    @Test
    fun `clipEventText caps long text and marks truncation`() {
        val longText = "x".repeat(SESSION_EVENT_TEXT_CAP + 100)
        val clipped = clipEventText(longText)!!
        assertTrue(clipped.length > SESSION_EVENT_TEXT_CAP)
        assertTrue(clipped.contains("[truncated 100]"))
        assertNull(clipEventText(null))
        assertEquals("short", clipEventText("short"))
    }

    @Test
    fun `empty file read returns empty result`() {
        val read = log.read(999)
        assertNull(read.header)
        assertTrue(read.events.isEmpty())
        assertNotNull(log.fileFor(999).parentFile)
    }
}
