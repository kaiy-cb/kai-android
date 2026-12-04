package com.mobileagent.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TodoToolTest {

    @Test
    fun `completed alias is counted as done`() = runBlocking {
        // 真机（0.1.10）：模型写 completed 而不是 done，旧代码当成待办 →
        // 清单显示 0/6 但第二步已在转圈。
        val args = Json.parseToJsonElement(
            """
            {"todos":[
              {"text":"第一步","status":"completed"},
              {"text":"第二步","status":"in_progress"},
              {"text":"第三步","status":"pending"}
            ]}
            """.trimIndent(),
        ) as JsonObject
        val result = TodoTool().execute(args)
        assertTrue(result.ok)
        assertTrue("完成数应按 done 统计：" + result.output, result.output.contains("1/3"))
        assertTrue(result.output.contains("[x] 第一步"))
        assertTrue(result.output.contains("[>] 第二步"))
    }

    @Test
    fun `multiple in progress are demoted to one`() = runBlocking {
        val args = Json.parseToJsonElement(
            """
            {"todos":[
              {"text":"第一步","status":"in_progress"},
              {"text":"第二步","status":"in_progress"},
              {"text":"第三步","status":"pending"}
            ]}
            """.trimIndent(),
        ) as JsonObject
        val result = TodoTool().execute(args)
        assertTrue(result.ok)
        assertTrue("应提示已降级：" + result.output, result.output.contains("改回待办"))
        assertEquals(1, "[>]".toRegex().findAll(result.output).count())
    }

    @Test
    fun `single step plan is discouraged`() = runBlocking {
        val args = Json.parseToJsonElement("""{"todos":[{"text":"只有一个步骤","status":"pending"}]}""") as JsonObject
        val result = TodoTool().execute(args)
        assertTrue(result.ok)
        assertTrue("应提示单步任务不需要清单：" + result.output, result.output.contains("单步任务不需要清单"))
    }
}