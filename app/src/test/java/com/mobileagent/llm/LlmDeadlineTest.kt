package com.mobileagent.llm

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 单步模型调用的整体死线：慢速吐字节的坏连接不能无限拖住任务。 */
class LlmDeadlineTest {

    @Test
    fun `slow stream is cut with readable error`() = runBlocking {
        val stream = flow<StreamEvent> {
            delay(5_000)
            emit(StreamEvent.Completed("", emptyList(), "stop"))
        }.withOverallDeadline(100)
        try {
            stream.toList()
            fail("超过整体死线应该抛异常")
        } catch (e: LlmDeadlineException) {
            assertTrue("错误要说清超时秒数：" + e.message, (e.message ?: "").contains("秒"))
        }
    }

    @Test
    fun `fast stream passes`() = runBlocking {
        val events = flow<StreamEvent> { emit(StreamEvent.Heartbeat) }
            .withOverallDeadline(5_000)
            .toList()
        assertEquals(1, events.size)
    }
}
