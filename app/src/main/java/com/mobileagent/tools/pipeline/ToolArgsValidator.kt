package com.mobileagent.tools.pipeline

import com.mobileagent.tools.AgentTool
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 工具参数**保守校验**（P1.1 工具流水线，2026-11-07）——执行前的最后一道"模型手滑"防线。
 *
 * ## 校验什么 / 不校验什么
 *
 * 只做"模型明显写错"的检查，宁可少拦也不误杀（弱模型本来就会白试一轮，错误文案必须让它一步改对）：
 * - 拦：`argumentsJson` 不是合法 JSON / 不是 JSON 对象（执行体只会静默当成空对象，模型永远不知道错在哪）；
 * - 拦：schema 里声明 `required` 的字段缺失（或显式 `null`）；
 * - 拦：schema 里声明 `enum` 的**必填**字段值不在允许集合（把允许值列出来，模型能直接改）；
 * - 放：`number` / `integer` 被写成字符串（`"3"`）——KAI 工具读取层本来就兼容（见 `Tool.kt` 的 `int()`），
 *   模型经常把数字写成字符串，这里不该拦；
 * - 放：未知多余字段——schema 是开放的（模型多传说明不算错，工具自己忽略）；
 * - 放：未声明 `required` 的字段——不查存在性，也不查 enum（schema 是开放的，工具常自己兜底）；
 * - 不看：嵌套结构（`items` / 子对象）——本校验器只理解顶层 `type`/`properties`/`required`/`enum` 子集。
 *
 * ## fail-open（关键）
 *
 * `parameters` 结构超出本校验器理解（不是 object、`required` 不是字符串数组、`enum` 不是原始值数组、
 * 某个属性 schema 不是对象……）→ **整体放行**。绝不能因为 schema 写得怪就把所有调用都拒了。
 * 同理，校验器自身任何意外异常也放行。
 *
 * ## 回滚
 *
 * [enabled] 是 `@Volatile` 开关：线上类问题可在不改调用点的情况下立即关掉（接线方每次调用都读它）。
 *
 * ## 文案
 *
 * 统一格式：`[参数不合法] 工具 <name>：<具体问题>。请修正后重试。`
 * 中文、可操作、不暴露内部实现（不出现类名/字段名之外的实现细节）。
 */
object ToolArgsValidator {

    /**
     * 校验开关（默认开）。
     *
     * `@Volatile`：接线方在工具执行线程读、运维/测试线程可能写，避免读到缓存的旧值。
     */
    @Volatile
    var enabled: Boolean = true

    /**
     * 便捷入口：用工具自己的 `name` + `parameters` 校验它的参数。
     *
     * @return null = 放行；非 null = 可直接 `return ToolResult.error(...)` 的中文错误。
     */
    fun validate(tool: AgentTool, argumentsJson: String): String? =
        validate(tool.name, tool.parameters, argumentsJson)

    /**
     * 校验一次工具调用的参数。
     *
     * @param toolName 工具名（只用于错误文案，帮助模型定位是在哪个调用上改）
     * @param parameters 工具声明给模型的 JSON Schema（[AgentTool.parameters]）
     * @param argumentsJson 模型这次实际给的参数 JSON 字符串
     * @return null = 放行；非 null = 可直接回给模型的中文错误文案
     */
    fun validate(toolName: String, parameters: JsonObject, argumentsJson: String): String? {
        if (!enabled) return null
        return runCatching { check(toolName, parameters, argumentsJson) }
            // fail-open：校验器自身出意外不能挡住工具调用（S11：宁可漏拦，不可误杀）
            .getOrElse { null }
    }

    private fun check(toolName: String, parameters: JsonObject, argumentsJson: String): String? {
        // schema 结构超出理解 → 整体放行（fail-open）。放在最前面：schema 不支持时连参数 JSON
        // 都不该由本类下结论（执行入口自己会报 JSON 错）。
        val shape = parseSchema(parameters) ?: return null

        // 空参数与执行入口同口径：ToolRegistry.executeBuiltin 把 blank 当 "{}"；
        // 语法错误 / 不是对象 → 返回可操作文案。
        val args: JsonObject = parseArguments(argumentsJson)
            ?: return jsonProblem(toolName, argumentsJson)

        val problems = ArrayList<String>(2)

        // ① 必填字段缺失（显式 null 视同缺失：Required 字段给 null 对工具没有意义）
        val missing = shape.required.filter { field ->
            !args.containsKey(field) || args[field] is JsonNull
        }
        if (missing.isNotEmpty()) {
            problems += "缺少必填参数" + missing.joinToString("") { "「$it」" }
        }

        // ② 必填字段的 enum 取值（未声明 required 的字段不校验：schema 是开放的）
        shape.required.forEach { field ->
            val allowed = shape.enumOf[field] ?: return@forEach
            val value = args[field] ?: return@forEach
            if (value is JsonNull) return@forEach
            val actual = (value as? JsonPrimitive)?.content
            if (actual == null || actual !in allowed) {
                // 非原始值（对象/数组）也给同一个可操作结论：把允许值列出来
                val rendered = if (actual == null) "" else "「$actual」"
                problems += "参数「$field」的值${rendered}不在允许范围（" +
                    allowed.joinToString("、") + "）"
            }
        }

        if (problems.isEmpty()) return null
        return failure(toolName, problems.joinToString("；"))
    }

    /** 解析模型给的参数串；语法错误返回 null（由调用方生成文案）。 */
    private fun parseArguments(argumentsJson: String): JsonObject? {
        val raw = argumentsJson.trim()
        if (raw.isEmpty()) return JsonObject(emptyMap())
        val element = try {
            Json.parseToJsonElement(raw)
        } catch (_: Exception) {
            return null
        }
        return element as? JsonObject
    }

    /** 参数 JSON 的问题文案：区分"解析不了"与"是 JSON 但不是对象"（都能让模型一步改对）。 */
    private fun jsonProblem(toolName: String, argumentsJson: String): String {
        val raw = argumentsJson.trim()
        val isJsonButNotObject = runCatching { Json.parseToJsonElement(raw) }.isSuccess
        return if (isJsonButNotObject) {
            failure(toolName, "参数必须是 JSON 对象（形如 {\"key\": 值}）")
        } else {
            failure(toolName, "参数不是合法的 JSON（无法解析）")
        }
    }

    /**
     * 从 schema 里抽出本校验器理解的形状；遇到**不支持的结构**返回 null = 放行。
     *
     * 只消费顶层 `type` / `properties` / `required` / `enum` 四个键；其它键（`items`/`description`/
     * `format`/`additionalProperties`…）一律忽略，不影响放行。
     */
    private fun parseSchema(parameters: JsonObject): SchemaShape? {
        // type 缺省视为 object；显式声明成别的类型 = 不是我们能校验的 schema → 放行
        val type = (parameters["type"] as? JsonPrimitive)?.contentOrNull
        if (type != null && type != "object") return null

        val required: List<String> = when (val raw = parameters["required"]) {
            null -> emptyList()
            is JsonArray -> raw.map { element ->
                val primitive = element as? JsonPrimitive ?: return null
                if (!primitive.isString) return null
                primitive.content
            }
            else -> return null // required 不是数组 = 不支持
        }

        val properties: JsonObject = when (val raw = parameters["properties"]) {
            null -> JsonObject(emptyMap())
            is JsonObject -> raw
            else -> return null // properties 不是对象 = 不支持
        }

        val enumOf = LinkedHashMap<String, List<String>>()
        properties.forEach { (field, rawProperty) ->
            // 属性 schema 不是对象 = 不支持（整体放行，避免"只校验一半"给出误导性结论）
            val property = rawProperty as? JsonObject ?: return null
            val rawEnum = property["enum"] ?: return@forEach
            val enumArray = rawEnum as? JsonArray ?: return null
            val values = enumArray.map { element ->
                (element as? JsonPrimitive)?.content ?: return null
            }
            // 空 enum 不构成约束（Tool.kt 的 prop() 不会产出空 enum；这里当"未声明"处理）
            if (values.isNotEmpty()) enumOf[field] = values
        }

        return SchemaShape(required = required, enumOf = enumOf)
    }

    /** 统一失败文案（格式见类注释；问题本身不带句号，由这里补）。 */
    private fun failure(toolName: String, problem: String): String =
        "[参数不合法] 工具 $toolName：$problem。请修正后重试。"

    /** 本校验器理解的 schema 子集（顶层 required + 各属性 enum）。 */
    private class SchemaShape(
        val required: List<String>,
        val enumOf: Map<String, List<String>>,
    )
}
