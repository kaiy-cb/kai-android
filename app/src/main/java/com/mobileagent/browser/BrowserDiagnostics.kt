package com.mobileagent.browser

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * 内置浏览器的「可读诊断」：控制台、网络失败、页面结构探针、声明式断言结果。
 *
 * 为什么要有这一层（2026-10-29 用户反馈"验收全靠截图，太垃圾"）：
 * - 截图给模型看是**概率性**的（模型可能看错），而且一张 1080p 图进上下文很贵；
 * - 但"页面有没有报错、按钮在不在、文字有没有溢出、图片是不是 404 了"这些是**确定性**的，
 *   用 DOM/console/网络这些结构化真值去判，既准又便宜。
 *
 * 本文件只放**纯数据与纯解析**（可单测）；真正跑 JS / 读 WebView 的在
 * [BrowserSession] 与 [com.mobileagent.tools.browser.BrowserTools]。
 */

/** 控制台一条消息。level 统一小写：log/info/warn/error/debug。 */
data class ConsoleEntry(
    val level: String,
    val message: String,
    val source: String = "",
    val line: Int = 0,
) {
    val isError: Boolean get() = level.equals("error", ignoreCase = true)

    /** 给模型看的一行（带来源，便于定位）。 */
    fun render(maxLen: Int = 300): String = buildString {
        append("[").append(level).append("] ")
        append(message.take(maxLen))
        if (source.isNotBlank()) {
            append("　(").append(source.substringAfterLast('/'))
            if (line > 0) append(":").append(line)
            append(")")
        }
    }
}

/** 网络层失败。status=0 表示资源加载失败（不是 HTTP 错误，例如被拦截/CORS/断网）。 */
data class NetworkError(
    val url: String,
    val status: Int = 0,
    val kind: String = "http",
) {
    val isHttpError: Boolean get() = status >= 400

    fun render(maxLen: Int = 200): String {
        val tag = if (status > 0) "HTTP $status" else "加载失败"
        return "$tag $kind ${url.take(maxLen)}"
    }
}

/** 页面结构探针（一次 JS 采集，全部是确定性指标）。 */
data class WebProbe(
    val title: String = "",
    val url: String = "",
    val viewportWidth: Int = 0,
    val viewportHeight: Int = 0,
    val docWidth: Int = 0,
    val docHeight: Int = 0,
    val nodeCount: Int = 0,
    val clickableCount: Int = 0,
    val imageCount: Int = 0,
    /** 加载失败/0 宽度的图片地址（常见于 404、防盗链、路径写错）。 */
    val brokenImages: List<String> = emptyList(),
    /** 内容撑破容器的元素描述（水平溢出的根因）。 */
    val overflowing: List<String> = emptyList(),
    /** 可点元素小于 44x44dp 等价像素的数量（移动端可点性问题）。 */
    val smallTapTargets: Int = 0,
    val textLength: Int = 0,
    /**
     * 页面是否声明了 `<meta name="viewport">`。
     *
     * 2026-10-29 真机内测补充：AI 生成的页面经常忘了写 viewport，WebView 会把内容
     * 整体缩到能放下（shrink-to-fit），**不出现横向溢出但整页缩小**，手机上字小难点。
     */
    val hasViewportMeta: Boolean = true,
    /** `visualViewport.scale`：< 1 = 页面被整体缩小（缩放/缩到适配）。 */
    val visualScale: Double = 1.0,
    val devicePixelRatio: Double = 1.0,
) {
    /** 页面比视口宽 = 出现横向滚动条（手机上几乎一定是布局问题）。 */
    val horizontalOverflow: Boolean
        get() = viewportWidth > 0 && docWidth > viewportWidth + 2

    /** 页面被整体缩小（手机上看会字小、可点元素实际更小）。 */
    val shrunkToFit: Boolean
        get() = visualScale in 0.01..0.85

    /** 空白页判定：既没文字也没可点元素。 */
    val looksEmpty: Boolean
        get() = textLength < 10 && clickableCount == 0 && imageCount == 0
}

/** 一条声明式断言的执行结果。 */
data class AssertionResult(
    val index: Int,
    val passed: Boolean,
    val detail: String = "",
)

/** 断言项（模型通过 browser_assert 声明，**不接受任意 JS**）。 */
data class AssertSpec(
    val type: String,
    val selector: String = "",
    val text: String = "",
    val min: Int? = null,
    val max: Int? = null,
)

/** 探针/断言的纯解析与渲染（可单测）。 */
object BrowserDiagnostics {

    private val json = Json { ignoreUnknownKeys = true }

    /** 支持的断言类型（拼 JS 时用白名单，模型写错类型会明确报错而不是静默通过）。 */
    val ASSERT_TYPES: Set<String> = setOf(
        "selector_exists",
        "selector_visible",
        "text_contains",
        "element_count",
        "no_horizontal_overflow",
        "images_loaded",
        "tap_target_min",
        // 这两类是原生侧判定（控制台/网络），JS 不参与
        "no_console_errors",
        "no_network_errors",
    )

    /** 只在原生侧判定的类型（不要塞进 JS 模板）。 */
    val NATIVE_ONLY_TYPES: Set<String> = setOf("no_console_errors", "no_network_errors")

    fun parseProbe(raw: String?): WebProbe? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text == "null") return null
        return runCatching {
            val root = json.parseToJsonElement(text) as? JsonObject ?: return null
            fun str(key: String): String = root[key]?.jsonPrimitive?.content.orEmpty()
            fun int(key: String): Int = root[key]?.jsonPrimitive?.intOrNull ?: 0
            fun strList(key: String): List<String> =
                (root[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
            WebProbe(
                title = str("title"),
                url = str("url"),
                viewportWidth = int("vw"),
                viewportHeight = int("vh"),
                docWidth = int("dw"),
                docHeight = int("dh"),
                nodeCount = int("nodes"),
                clickableCount = int("clickables"),
                imageCount = int("imgs"),
                brokenImages = strList("brokenImgs"),
                overflowing = strList("overflowing"),
                smallTapTargets = int("smallTaps"),
                textLength = int("textLen"),
                hasViewportMeta = root["hasViewportMeta"]?.jsonPrimitive?.booleanOrNull ?: true,
                visualScale = root["scale"]?.jsonPrimitive?.doubleOrNull ?: 1.0,
                devicePixelRatio = root["dpr"]?.jsonPrimitive?.doubleOrNull ?: 1.0,
            )
        }.getOrNull()
    }

    fun parseAssertResults(raw: String?, expected: Int): List<AssertionResult> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text == "null") return emptyList()
        return runCatching {
            val arr = json.parseToJsonElement(text) as? JsonArray ?: return emptyList()
            arr.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val index = obj["index"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                val pass = obj["pass"]?.jsonPrimitive?.booleanOrNull ?: false
                val detail = obj["detail"]?.jsonPrimitive?.content.orEmpty()
                AssertionResult(index, pass, detail)
            }
        }.getOrDefault(emptyList())
    }

    /** 解析模型给的断言列表（JSON 数组）；格式错时返回 null + 可读原因。 */
    fun parseSpecs(raw: String?): Pair<List<AssertSpec>?, String?> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null to "checks 为空"
        return runCatching {
            val arr = json.parseToJsonElement(text) as? JsonArray
                ?: return null to "checks 必须是 JSON 数组，例如 " +
                    """[{"type":"selector_exists","selector":"#start"}]"""
            val specs = arr.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                AssertSpec(
                    type = obj["type"]?.jsonPrimitive?.content?.trim().orEmpty(),
                    selector = obj["selector"]?.jsonPrimitive?.content.orEmpty(),
                    text = obj["text"]?.jsonPrimitive?.content.orEmpty(),
                    min = obj["min"]?.jsonPrimitive?.intOrNull,
                    max = obj["max"]?.jsonPrimitive?.intOrNull,
                )
            }
            val bad = specs.firstOrNull { it.type !in ASSERT_TYPES }
            if (bad != null) {
                return null to "不支持的断言类型：${bad.type}。可用：" + ASSERT_TYPES.joinToString(", ")
            }
            specs to null
        }.getOrDefault(null to "checks 解析失败（不是合法 JSON 数组）")
    }

    /** 把一条断言渲染成人话（结果里用）。 */
    fun describe(spec: AssertSpec): String = when (spec.type) {
        "selector_exists" -> "存在元素 ${spec.selector}"
        "selector_visible" -> "元素可见 ${spec.selector}"
        "text_contains" -> "「${spec.selector.ifBlank { "页面" }}」包含文字「${spec.text}」"
        "element_count" -> "元素数 ${spec.selector} ∈ [${spec.min ?: 0}, ${spec.max ?: "∞"}]"
        "no_horizontal_overflow" -> "无横向溢出（不出现左右滚动）"
        "images_loaded" -> "图片全部加载成功"
        "tap_target_min" -> "可点元素不小于 ${spec.min ?: 44}px"
        "no_console_errors" -> "控制台无 error"
        "no_network_errors" -> "无网络失败（4xx/5xx/资源加载失败）"
        else -> spec.type
    }

    /** 默认网页验收清单（模型不传 checks 时用这一套）。 */
    fun defaultSpecs(): List<AssertSpec> = listOf(
        AssertSpec("no_console_errors"),
        AssertSpec("no_network_errors"),
        AssertSpec("no_horizontal_overflow"),
        AssertSpec("images_loaded"),
        AssertSpec("tap_target_min", min = 44),
    )

    /**
     * 原生侧断言（控制台/网络）——JS 拿不到这些，只能由客户端缓冲区判定。
     *
     * @return 非原生类型返回 null（调用方去用 JS 结果）
     */
    fun nativeVerdict(
        spec: AssertSpec,
        consoleErrors: List<ConsoleEntry>,
        networkErrors: List<NetworkError>,
    ): AssertionResult? = when (spec.type) {
        "no_console_errors" -> AssertionResult(
            index = -1,
            passed = consoleErrors.isEmpty(),
            detail = if (consoleErrors.isEmpty()) {
                "控制台无 error"
            } else {
                consoleErrors.size.toString() + " 条 error，首条：" +
                    consoleErrors.first().render(120)
            },
        )

        "no_network_errors" -> AssertionResult(
            index = -1,
            passed = networkErrors.isEmpty(),
            detail = if (networkErrors.isEmpty()) {
                "无网络失败"
            } else {
                networkErrors.size.toString() + " 条网络失败，首条：" +
                    networkErrors.first().render(120)
            },
        )

        else -> null
    }

    /**
     * 渲染一次页面体检报告（给模型看的事实文本，不是给用户看的）。
     *
     * 设计原则：先给"结论"，再给证据；证据有上限（每类最多 5 条），防止撑爆上下文。
     */
    fun renderProbe(
        probe: WebProbe,
        consoleErrors: List<ConsoleEntry> = emptyList(),
        networkErrors: List<NetworkError> = emptyList(),
        warnings: List<ConsoleEntry> = emptyList(),
    ): String = buildString {
        val problems = ArrayList<String>()
        if (consoleErrors.isNotEmpty()) problems.add("控制台 ${consoleErrors.size} 条 error")
        if (networkErrors.isNotEmpty()) problems.add("${networkErrors.size} 条网络失败")
        if (probe.horizontalOverflow) problems.add("存在横向溢出")
        if (probe.shrunkToFit) problems.add("整页被缩小到 ${"%.2f".format(probe.visualScale)}x（手机上字小/难点）")
        if (!probe.hasViewportMeta) problems.add("缺少 viewport meta（移动端布局不可控）")
        if (probe.brokenImages.isNotEmpty()) problems.add("${probe.brokenImages.size} 张图片加载失败")
        if (probe.looksEmpty) problems.add("页面近乎空白")
        if (probe.smallTapTargets > 0) problems.add("${probe.smallTapTargets} 个可点元素过小")

        appendLine("页面体检：${probe.title.ifBlank { "(无标题)" }}")
        appendLine("地址：${probe.url}")
        appendLine("尺寸：视口 ${probe.viewportWidth}x${probe.viewportHeight}，文档 ${probe.docWidth}x${probe.docHeight}" +
            (if (probe.horizontalOverflow) "（⚠ 文档比视口宽 → 出现横向滚动）" else "（无横向溢出）"))
        if (probe.visualScale < 0.999 || !probe.hasViewportMeta) {
            appendLine(
                "缩放：" + "%.2f".format(probe.visualScale) + "x · DPR " + probe.devicePixelRatio +
                    (if (probe.hasViewportMeta) " · 有 viewport meta" else " · ⚠ 无 viewport meta"),
            )
        }
        appendLine(
            "结构：节点 ${probe.nodeCount} · 可点 ${probe.clickableCount} · 图片 ${probe.imageCount} " +
                "· 文本 ${probe.textLength} 字",
        )
        appendLine(
            if (problems.isEmpty()) {
                "结论：未发现结构性问题（美观/视觉层次仍需截图或人眼判断）"
            } else {
                "结论：发现 " + problems.size + " 类问题 —— " + problems.joinToString("；")
            },
        )
        if (probe.brokenImages.isNotEmpty()) {
            appendLine("坏图（最多 5 条）：")
            probe.brokenImages.take(5).forEach { appendLine("  - " + it) }
        }
        if (probe.overflowing.isNotEmpty()) {
            appendLine("撑破容器的元素（最多 5 条）：")
            probe.overflowing.take(5).forEach { appendLine("  - " + it) }
        }
        if (consoleErrors.isNotEmpty()) {
            appendLine("console error（最多 5 条）：")
            consoleErrors.take(5).forEach { appendLine("  - " + it.render(200)) }
        } else if (warnings.isNotEmpty()) {
            appendLine("console warn（最多 3 条，只提示不算失败）：")
            warnings.take(3).forEach { appendLine("  - " + it.render(160)) }
        }
        if (networkErrors.isNotEmpty()) {
            appendLine("网络失败（最多 5 条）：")
            networkErrors.take(5).forEach { appendLine("  - " + it.render(160)) }
        }
        // 给出可执行的整改建议（模型不用再猜"缺 viewport 怎么补"）
        if (!probe.hasViewportMeta) {
            appendLine("整改建议：在 <head> 里加 " +
                """<meta name="viewport" content="width=device-width, initial-scale=1">""")
        }
        if (probe.shrunkToFit) {
            appendLine("整改建议：去掉固定大宽度（如 width:1200px），改用 max-width:100% / 响应式单位，并加 viewport meta")
        }
    }.trimEnd()

    /** 渲染断言结果（PASS/FAIL 列表 + 总结论）。 */
    fun renderAssertions(
        specs: List<AssertSpec>,
        results: List<AssertionResult?>,
    ): String = buildString {
        var passed = 0
        val failed = ArrayList<String>()
        specs.forEachIndexed { i, spec ->
            val r = results.getOrNull(i)
            val ok = r?.passed == true
            if (ok) passed++
            else failed.add(describe(spec) + (r?.detail?.takeIf { it.isNotBlank() }?.let { " —— $it" } ?: ""))
            appendLine((if (ok) "✅ " else "❌ ") + describe(spec) +
                (r?.detail?.takeIf { it.isNotBlank() }?.let { "（$it）" } ?: ""))
        }
        appendLine()
        if (failed.isEmpty()) {
            append("总结论：全部通过（" + passed + "/" + specs.size + "）。")
        } else {
            appendsummary(this, passed, specs.size, failed)
        }
    }.trimEnd()

    private fun appendsummary(sb: StringBuilder, passed: Int, total: Int, failed: List<String>) {
        sb.append("总结论：未通过（").append(passed).append('/').append(total).append("）。需整改：\n")
        failed.take(8).forEach { sb.append("- ").append(it).append('\n') }
    }
}
