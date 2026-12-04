package com.mobileagent.tools.pipeline

import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ToolArgsValidator] 的契约测试（P1.1，2026-11-07）。
 *
 * 重点锁住「保守」二字：只拦模型明显写错的三类（JSON 不像样 / 必填缺失 / 必填 enum 非法），
 * 其余一律放行（数字写成字符串、未知字段、未声明 required 的字段、怪 schema、嵌套结构）。
 * 误杀一个合法调用 = 让模型白绕一轮，比漏拦更贵。
 */
class ToolArgsValidatorTest {

    @After
    fun tearDown() {
        // 全局开关，别让用例互相污染
        ToolArgsValidator.enabled = true
    }

    private fun validate(tool: AgentTool, argumentsJson: String): String? =
        ToolArgsValidator.validate(tool, argumentsJson)

    // ==================================================================================
    // 1. 回滚开关
    // ==================================================================================

    @Test
    fun `disabled switch lets everything through`() {
        ToolArgsValidator.enabled = false
        // 连非法 JSON 都不拦：回滚开关必须"立刻等于旧行为"（执行体自己会报 JSON 错）
        assertNull(validate(runShellTool, "not-json"))
        assertNull(validate(runShellTool, "{}"))
        ToolArgsValidator.enabled = true
        assertNotNull("重新打开后必须恢复校验", validate(runShellTool, "{}"))
    }

    // ==================================================================================
    // 2. 参数 JSON 本身的问题
    // ==================================================================================

    @Test
    fun `invalid json is rejected with actionable message`() {
        val error = validate(runShellTool, """{"command":"ls"""")
        assertNotNull(error)
        // 统一文案格式：[参数不合法] 工具 <name>：<具体问题>。请修正后重试。
        assertTrue(error!!.startsWith("[参数不合法] 工具 run_shell："))
        assertTrue(error!!.endsWith("。请修正后重试。"))
        assertTrue("要说清是 JSON 写坏了：$error", error!!.contains("JSON"))
    }

    @Test
    fun `non object json is rejected`() {
        listOf(
            """["ls"]""",
            """ "ls" """,
            """42""",
            """null""",
            """true""",
        ).forEach { raw ->
            val error = validate(runShellTool, raw)
            assertNotNull("非对象 JSON 必须拦：$raw", error)
            assertTrue("要说明参数必须是 JSON 对象：$error", error!!.contains("JSON 对象"))
        }
    }

    @Test
    fun `blank arguments are treated as empty object like the executor does`() {
        // ToolRegistry.executeBuiltin 把 blank 当 "{}"；校验器同口径，避免"空参数合法调用"被误杀
        val noArgTool = FakeTool("screenshot", schemaObject())
        assertNull(validate(noArgTool, ""))
        assertNull(validate(noArgTool, "   "))
        // 有必填字段时，空参数 = 缺必填（这一步仍要拦，但理由是"缺参数"而不是"JSON 坏了"）
        val error = validate(runShellTool, "")
        assertNotNull(error)
        assertTrue(error!!.contains("缺少必填参数"))
    }

    // ==================================================================================
    // 3. 必填字段
    // ==================================================================================

    @Test
    fun `missing required field is reported by name`() {
        val error = validate(runShellTool, """{"timeout_ms":30000}""")
        assertNotNull(error)
        assertTrue(
            "要指名缺哪个字段（模型才能一步改对）：$error",
            error!!.contains("缺少必填参数「command」"),
        )
    }

    @Test
    fun `explicit null required field counts as missing`() {
        val error = validate(runShellTool, """{"command":null}""")
        assertNotNull(error)
        assertTrue(error!!.contains("缺少必填参数「command」"))
    }

    @Test
    fun `present required field passes`() {
        assertNull(validate(runShellTool, """{"command":"ls -la /sdcard"}"""))
        // 未知多余字段放行（schema 是开放的）
        assertNull(validate(runShellTool, """{"command":"ls","who_knows":true,"nested":{"a":1}}"""))
    }

    @Test
    fun `missing plus invalid enum are reported together`() {
        val error = validate(planTool, """{"action":"delete"}""")
        assertNotNull(error)
        assertTrue("缺 id 要报：$error", error!!.contains("缺少必填参数「id」"))
        assertTrue("enum 非法也要报：$error", error!!.contains("不在允许范围"))
        assertTrue("多个问题用分号连接：$error", error!!.contains("；"))
    }

    // ==================================================================================
    // 4. enum（只校验 required 声明的字段）
    // ==================================================================================

    @Test
    fun `valid required enum value passes`() {
        assertNull(validate(planTool, """{"action":"create","id":"step-1"}"""))
        assertNull(validate(planTool, """{"action":"update","id":"step-1"}"""))
    }

    @Test
    fun `invalid required enum lists allowed values`() {
        val error = validate(planTool, """{"action":"delete","id":"step-1"}""")
        assertNotNull(error)
        assertTrue(
            "要把允许值列出来（可操作）：$error",
            error!!.contains("参数「action」的值「delete」不在允许范围"),
        )
        assertTrue(error!!.contains("create"))
        assertTrue(error!!.contains("update"))
        assertTrue(error!!.contains("show"))
    }

    @Test
    fun `non primitive value for required enum is rejected`() {
        val error = validate(planTool, """{"action":{"nested":"create"},"id":"step-1"}""")
        assertNotNull(error)
        assertTrue(error!!.contains("参数「action」的值不在允许范围"))
    }

    @Test
    fun `optional enum field is not validated`() {
        // 任务约束「未声明 required 的字段不校验」：status 是可选字段，写错也放行（工具自己兜底）
        assertNull(validate(planTool, """{"action":"create","id":"step-1","status":"bogus"}"""))
    }

    // ==================================================================================
    // 5. 容忍 / 放行（误杀防护）
    // ==================================================================================

    @Test
    fun `number and integer written as strings are tolerated`() {
        // KAI 工具读取层本来就兼容（Tool.kt 的 int()/bool()）：模型把数字写成字符串不该拦
        assertNull(validate(runShellTool, """{"command":"ls","timeout_ms":"30000"}"""))
        assertNull(validate(runShellTool, """{"command":"ls","timeout_ms":"abc"}"""))
        assertNull(validate(runShellTool, """{"command":"ls","as_root":"true"}"""))
    }

    @Test
    fun `unknown extra fields pass`() {
        assertNull(validate(runShellTool, """{"command":"ls","impact":"","whatever":[1,2,3]}"""))
    }

    @Test
    fun `empty required list means nothing to enforce`() {
        val tool = FakeTool(
            "ask_user",
            schemaObject(
                properties = mapOf("question" to prop("string")),
                required = emptyList(),
            ),
        )
        assertNull(validate(tool, "{}"))
        assertNull(validate(tool, """{"question":123}"""))
    }

    // ==================================================================================
    // 6. schema 怪 → fail-open（绝不能因为 schema 不支持就把所有调用拒了）
    // ==================================================================================

    @Test
    fun `unsupported schema structures fail open`() {
        val badSchemas = listOf(
            // type 不是 object
            buildJsonObject { put("type", "array") },
            // required 不是数组
            buildJsonObject { put("type", "object"); put("required", "command") },
            // required 里不是字符串
            buildJsonObject {
                put("type", "object")
                putJsonArray("required") { add(JsonPrimitive(1)) }
            },
            // properties 不是对象
            buildJsonObject { put("type", "object"); put("properties", "oops") },
            // 属性 schema 不是对象
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") { put("command", "oops") }
            },
            // enum 不是数组
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("action") {
                        put("type", "string")
                        put("enum", "create")
                    }
                }
                putJsonArray("required") { add(JsonPrimitive("action")) }
            },
            // enum 里不是原始值
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("action") {
                        put("type", "string")
                        putJsonArray("enum") { add(buildJsonObject { put("nested", 1) }) }
                    }
                }
                putJsonArray("required") { add(JsonPrimitive("action")) }
            },
        )
        badSchemas.forEachIndexed { index, schema ->
            val tool = FakeTool("weird_$index", schema)
            // 即使参数连必填都不满足、enum 也不合法，也必须放行（schema 超出理解 = 不校验）
            assertNull("怪 schema 必须 fail-open（#${index + 1}）：$schema", validate(tool, "{}"))
            assertNull(validate(tool, """{"action":"whatever"}"""))
        }
    }

    @Test
    fun `schema fail open wins over malformed arguments`() {
        // 顺序契约：schema 不支持时本类不做任何结论（连 JSON 语法错也不归它管，执行入口会报）
        val unsupported = FakeTool("weird_first", buildJsonObject { put("type", "array") })
        assertNull(validate(unsupported, "not-json"))
    }

    @Test
    fun `empty enum array is treated as no constraint`() {
        val tool = FakeTool(
            "weird_enum",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("action") {
                        put("type", "string")
                        putJsonArray("enum") { }
                    }
                }
                putJsonArray("required") { add(JsonPrimitive("action")) }
            },
        )
        assertNull(validate(tool, """{"action":"anything"}"""))
    }

    @Test
    fun `nested structures are ignored but top level required still enforced`() {
        // 生产里的 ask_user 就有 items/子对象：嵌套不校验，但顶层 required 要照常
        val tool = FakeTool(
            "ask_user_like",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("options") {
                        put("type", "array")
                        putJsonObject("items") {
                            put("type", "object")
                            putJsonObject("properties") {
                                putJsonObject("label") { put("type", "string") }
                            }
                            putJsonArray("required") { add(JsonPrimitive("label")) }
                        }
                    }
                }
                putJsonArray("required") { add(JsonPrimitive("options")) }
            },
        )
        // 嵌套里缺 label 也放行（本校验器只理解顶层）
        assertNull(validate(tool, """{"options":[{"description":"no label"}]}"""))
        // 顶层缺 required 仍然要拦
        val error = validate(tool, """{"question":"hi"}""")
        assertNotNull(error)
        assertTrue(error!!.contains("缺少必填参数「options」"))
    }

    @Test
    fun `schema with production helpers validates like production`() {
        // 用 Tool.kt 的真实 schema 构造函数重建，确认没有"只在手写 JSON 上成立"的假绿
        val tool = FakeTool(
            "write_file_test",
            schemaObject(
                properties = mapOf(
                    "path" to prop("string"),
                    "content" to prop("string"),
                ),
                required = listOf("path", "content"),
            ),
        )
        assertNull(validate(tool, """{"path":"/sdcard/a.txt","content":"hi"}"""))
        val error = validate(tool, """{"path":"/sdcard/a.txt"}""")
        assertNotNull(error)
        assertTrue(error!!.contains("缺少必填参数「content」"))
    }

    @Test
    fun `name only entry point behaves the same`() {
        // ToolArgsValidator.validate(name, parameters, json) 与 validate(tool, json) 同一实现
        val byTool = validate(runShellTool, "{}")
        val byName = ToolArgsValidator.validate("run_shell", runShellTool.parameters, "{}")
        assertNotNull(byTool)
        assertNotNull(byName)
        assertTrue(byTool!!.contains("缺少必填参数「command」"))
        assertTrue(byName!!.contains("缺少必填参数「command」"))
    }

    // ==================================================================================
    // 测试替身 / 生产同构 schema
    // ==================================================================================

    private class FakeTool(
        override val name: String,
        override val parameters: JsonObject,
    ) : AgentTool {
        override val description: String = "test tool"
        override suspend fun execute(args: JsonObject): ToolResult = ToolResult.ok("unused")
    }

    /** run_shell 的 schema 形状（与 ShellTools.RunShellTool.parameters 同构）。 */
    private val runShellTool = FakeTool(
        "run_shell",
        schemaObject(
            properties = mapOf(
                "command" to prop("string"),
                "workdir" to prop("string"),
                "timeout_ms" to prop("integer"),
                "as_root" to prop("boolean"),
                "impact" to prop("string"),
            ),
            required = listOf("command"),
        ),
    )

    /** plan 的 schema 形状（与 PlanTool.parameters 同构：action 必填 + enum；status 可选 + enum）。 */
    private val planTool = FakeTool(
        "plan",
        schemaObject(
            properties = mapOf(
                "action" to prop("string", "", listOf("create", "update", "show")),
                "id" to prop("string"),
                "status" to prop("string", "", listOf("pending", "in_progress", "done", "failed")),
            ),
            required = listOf("action", "id"),
        ),
    )
}
