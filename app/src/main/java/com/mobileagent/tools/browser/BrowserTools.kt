package com.mobileagent.tools.browser

import android.content.Context
import com.mobileagent.browser.BrowserSession
import com.mobileagent.browser.BrowserScripts
import com.mobileagent.browser.BrowserUrl
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.RunContextHolder
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.bool
import com.mobileagent.tools.int
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import com.mobileagent.tools.ui.ScreenshotHandlerRegistry
import com.mobileagent.tools.ui.Screenshots
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * 内置浏览器工具集（对标 Cline/OpenHands 的 browser 工具、Eta/AiCode 的内置浏览器）。
 *
 * 定位：`web_fetch` 只适合**公开静态页面**；需要登录、翻页、点按钮、填表、看渲染结果时，
 * 用这套工具在 App 内自带 WebView 里操作——用户能看见，也能随时接管。
 *
 * 与手机界面工具的区别：界面工具操作的是**别的 App**（无障碍/root）；
 * 浏览器工具操作的是 **KAI 自己的 WebView**，不需要无障碍、不受风控影响。
 */
@Singleton
class BrowserTools @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: com.mobileagent.data.settings.SettingsRepository,
) {

    private val handlers = ScreenshotHandlerRegistry()

    fun all(): List<AgentTool> = listOf(
        OpenTool(),
        SnapshotTool(),
        ProbeTool(),
        AssertTool(),
        ClickTool(),
        InputTool(),
        ScrollTool(),
        ScreenshotTool(),
        CloseTool(),
    )

    fun setScreenshotHandler(conversationId: Long?, handler: suspend (String, String) -> Unit) {
        handlers.set(conversationId, handler)
    }

    fun clearScreenshotHandler(conversationId: Long?) {
        handlers.clear(conversationId)
    }

    private val notOpenHint =
        "浏览器还没打开。先调用 browser_open（页面会显示在聊天的内联预览卡里），再操作页面。"

    inner class OpenTool : AgentTool {
        override val name = "browser_open"
        override val description =
            "在内置浏览器打开网址（本地页面直接写 127.0.0.1:端口 也可）。" +
                "页面总是显示在聊天里的内联预览卡中（**不会跳转全屏**）；fullscreen 参数已废弃/忽略，" +
                "用户想大屏会自己点卡片上的放大按钮。"
        override val parameters = schemaObject(
            properties = mapOf(
                "url" to prop("string"),
                "fullscreen" to prop(
                    "boolean",
                    "已废弃：无论传什么都不会切全屏（聊天内联预览优先）",
                ),
            ),
            required = listOf("url"),
        )

        override suspend fun execute(args: JsonObject): ToolResult {
            val raw = args.str("url")?.trim() ?: return ToolResult.error("缺少 url 参数")
            // 2026-10-28：无协议地址按本机/内网补 http，其它补 https（本地预览服务必须是 http）
            val url = BrowserUrl.complete(raw)
                ?: return ToolResult.error(
                    "网址为空或不是网页地址：$raw。示例：http://127.0.0.1:8080/game、https://example.com，本地 HTML 可用 file:///sdcard/KAI/xxx.html",
                )
            // 2026-10-30：预览位置由设置决定（设置 → 工具与终端环境 → 预览与验收位置），
            // 不写死在提示词里。开 = 聊天内内联（不跳转）；关 = 旧的全屏浏览器。
            val inline = runCatching { settings.settings.first().inlineBrowserPreview }.getOrDefault(true)
            val openProblem = if (inline) {
                BrowserSession.ensureOpenResult(context)
            } else {
                BrowserSession.ensureFullscreenResult(context)
            }
            if (openProblem != null) return ToolResult.error(openProblem)
            val loadProblem = BrowserSession.loadResult(url)
            if (loadProblem != null) return ToolResult.error(loadProblem)
            val snap = BrowserSession.snapshot()
            val title = snap?.title?.ifBlank { null } ?: "(无标题)"
            val current = snap?.url ?: url
            // 2026-10-30 用户真机反馈：模型自己传 fullscreen=true 就把浏览器切到全屏，打断聊天。
            // 这是工具把"要不要切屏"的决定权交给了模型——不对。代码级约束：
            // 聊天内联可见时**永远不切全屏**，fullscreen 参数被忽略；用户点卡片"放大"才是唯一入口。
            val wantFullscreen = args.bool("fullscreen") == true
            val where = when {
                wantFullscreen && inline ->
                    "已显示在聊天里的内联预览卡（已忽略 fullscreen：不自动切屏；需大屏请用户点卡片放大）"
                inline -> "已显示在聊天里的内联预览卡（不跳全屏；用户点卡片可放大）"
                else -> "已在全屏浏览器中打开（设置里关闭了「网页在聊天里预览」，旧行为）"
            }
            return ToolResult.ok(
                "已在内置浏览器打开：$title\n地址：$current\n$where\n" +
                    "下一步用 browser_snapshot 读取页面元素；要留证据可调 browser_screenshot。",
            )
        }
    }

    inner class SnapshotTool : AgentTool {
        override val name = "browser_snapshot"
        override val description =
            "读取内置浏览器当前页面的结构与元素编号。"
        override val parameters = schemaObject()

        override suspend fun execute(args: JsonObject): ToolResult {
            if (!BrowserSession.isOpen()) return ToolResult.error(notOpenHint)
            // 页面刚打开/跳转时先等一下，避免模型拿到空结构就下错结论
            BrowserSession.awaitReady(timeoutMs = 4_000)
            val snap = BrowserSession.snapshot()
                ?: return ToolResult.error(
                    "读不到页面内容（可能还在加载、被站点拦截，或页面是空白）。" +
                        "可先 browser_open 或等 1~2 秒再试。",
                )
            return ToolResult.ok(BrowserScripts.renderSnapshot(snap))
        }
    }

    inner class ClickTool : AgentTool {
        override val name = "browser_click"
        override val description =
            "点击内置浏览器页面上的元素。"
        override val parameters = schemaObject(
            properties = mapOf(
                "ref" to prop("integer"),
            ),
            required = listOf("ref"),
        )
        override val risk = ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            if (!BrowserSession.isOpen()) return ToolResult.error(notOpenHint)
            val ref = args.int("ref") ?: return ToolResult.error("缺少 ref 参数（先 browser_snapshot 拿编号）")
            val result = BrowserSession.click(ref)
            return when (result) {
                "OK" -> ToolResult.ok("已点击 [$ref]。用 browser_snapshot 看页面变化。")
                "NOT_FOUND" -> ToolResult.error("元素 [$ref] 不存在或页面已变化。重新 browser_snapshot 拿最新编号。")
                else -> ToolResult.error("点击失败：$result")
            }
        }
    }

    inner class InputTool : AgentTool {
        override val name = "browser_input"
        override val description =
            "向内置浏览器页面的输入框输入文字。"
        override val parameters = schemaObject(
            properties = mapOf(
                "ref" to prop("integer"),
                "text" to prop("string"),
                "submit" to prop("boolean"),
            ),
            required = listOf("ref", "text"),
        )
        override val risk = ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            if (!BrowserSession.isOpen()) return ToolResult.error(notOpenHint)
            val ref = args.int("ref") ?: return ToolResult.error("缺少 ref 参数")
            val text = args.str("text") ?: return ToolResult.error("缺少 text 参数")
            val submit = args.bool("submit") ?: false
            val result = BrowserSession.input(ref, text, submit)
            return when (result) {
                "OK" -> ToolResult.ok("已输入到 [$ref]" + if (submit) "，并触发回车。用 browser_snapshot 看结果。" else "。")
                "NOT_FOUND" -> ToolResult.error("输入框 [$ref] 不存在或页面已变化。重新 browser_snapshot 拿最新编号。")
                else -> ToolResult.error("输入失败：$result")
            }
        }
    }

    inner class ScrollTool : AgentTool {
        override val name = "browser_scroll"
        override val description =
            "滚动内置浏览器页面。"
        override val parameters = schemaObject(
            properties = mapOf(
                "direction" to prop("string", listOf("up", "down")),
            ),
            required = listOf("direction"),
        )

        override suspend fun execute(args: JsonObject): ToolResult {
            if (!BrowserSession.isOpen()) return ToolResult.error(notOpenHint)
            val direction = args.str("direction")?.lowercase() ?: return ToolResult.error("缺少 direction")
            if (direction !in setOf("up", "down")) return ToolResult.error("direction 只能是 up/down")
            return ToolResult.ok("已向 $direction 滚动（${BrowserSession.scroll(direction)}）。用 browser_snapshot 看更多内容。")
        }
    }

    inner class ScreenshotTool : AgentTool {
        override val name = "browser_screenshot"
        override val description =
            "截取内置浏览器页面为图片。"
        override val parameters = schemaObject(
            properties = mapOf(
                "caption" to prop("string"),
            ),
        )

        override suspend fun execute(args: JsonObject): ToolResult {
            if (!BrowserSession.isOpen()) return ToolResult.error(notOpenHint)
            // 2026-10-31 真机：聊天页不在组合树（用户在别的页面 / 页面还没挂载）时
            // 内联预览卡不存在 → WebView 未布局（0x0）→ 截图必然失败。
            // 先等最多 1.2 秒（刚打开时的瞬时窗口），仍不可用就给可执行解释，
            // 避免模型连试两次截图再绕 3 个工具（实测 11 步里浪费 3 步）。
            if (!BrowserSession.awaitHostLaidOut()) {
                return ToolResult.error(
                    "截图不可用：网页预览目前没有挂到屏幕上（可能用户切到了其它页面，" +
                        "或聊天页/预览卡还没加载出来），拿不到画面。" +
                        "改用 browser_snapshot 读正文 / browser_probe 看结构；" +
                        "不要重复调 browser_screenshot，等聊天页出现预览卡后再截。",
                )
            }
            // 页面还在加载时先等一会儿（最多 5 秒），避免截到空白页；失败给明确原因
            if (!BrowserSession.awaitReady()) {
                val reason = BrowserSession.loadErrorOrNull()
                return ToolResult.error(
                    if (!reason.isNullOrBlank()) {
                        "页面还没加载成功，暂时不能截图：$reason。可先 browser_open 重新打开。"
                    } else {
                        "页面还没加载完成（等待 5 秒仍无内容）。等 1~2 秒重试，或先 browser_open 打开页面。"
                    },
                )
            }
            val bitmap = BrowserSession.screenshot()
                ?: return ToolResult.error("截图失败：WebView 还没渲染出内容（页面可能空白或尺寸为 0）。等页面加载完再试。")
            val file = Screenshots.nextFile(context)
            val saved = runCatching {
                withContext(Dispatchers.IO) {
                    java.io.FileOutputStream(file).use { out ->
                        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                    }
                }
                true
            }.getOrDefault(false)
            val w = bitmap.width
            val h = bitmap.height
            runCatching { bitmap.recycle() }
            if (!saved) return ToolResult.error("截图落盘失败：${file.absolutePath}")
            handlers.resolve(RunContextHolder.conversationId)
                ?.invoke(file.absolutePath, args.str("caption")?.trim().orEmpty())
            return ToolResult.ok(
                "已截图：${file.absolutePath}（${w}x${h}，已作为消息展示给用户）。\n" +
                    "* 这张图**不会自动进入你当前轮的上下文**（只有任务重建历史时才可能挂上）；" +
                    "不要对没看过的画面下结论。要结构/布局证据请用 browser_probe；" +
                    "要判断页面是否达标请用 browser_assert。",
            )
        }
    }

    /**
     * 页面结构体检（2026-10-29 新增）：不发截图，给**确定性证据**。
     *
     * 解决的用户痛点："验收调试全靠截图看图片，太垃圾"。
     * 这个工具回答的是可判定的问题：有没有横向滚动、图片是不是 404 了、
     * console 有没有 error、接口有没有 500、可点元素是不是太小、页面是不是空白。
     */
    inner class ProbeTool : AgentTool {
        override val name = "browser_probe"
        override val description =
            "读取当前网页的**结构化体检**（不发截图）：console error、网络失败(4xx/5xx/资源加载失败)、" +
                "页面尺寸与横向溢出、加载失败的图片、过小的可点元素、页面是否空白。" +
                "做网页验收时先用它——比截图准，也不花图片 token。"
        override val parameters = schemaObject(
            properties = mapOf(
                "clear_console" to prop("boolean"),
            ),
        )

        override suspend fun execute(args: JsonObject): ToolResult {
            if (!BrowserSession.isOpen()) return ToolResult.error(notOpenHint)
            if (!BrowserSession.awaitReady()) {
                return ToolResult.error("页面还没加载完成（等待 5 秒仍无内容）。等 1~2 秒重试，或先 browser_open。")
            }
            if (args.bool("clear_console") == true) BrowserSession.resetDiagnostics()
            val probe = BrowserSession.probe()
                ?: return ToolResult.error("探针取不到结果（页面可能还在加载、是空白页，或被站点拦截）。")
            val report = com.mobileagent.browser.BrowserDiagnostics.renderProbe(
                probe = probe,
                consoleErrors = BrowserSession.consoleErrors(),
                networkErrors = BrowserSession.networkErrors(),
                warnings = BrowserSession.consoleEntries().filter { !it.isError && it.level == "warn" },
            )
            // 预览宿主不可见时 viewport=0x0，尺寸/缩放类结论不可信（实测会误报"整页缩到 0.25x"）。
            val hostNote = if (!BrowserSession.awaitHostLaidOut()) {
                "\n\n⚠️ 网页预览目前没有挂到屏幕上（可能用户切到了其它页面，或聊天页还没加载完）：" +
                    "尺寸/缩放/可点区域这些**布局类指标不可信**；" +
                    "DOM/文字/console 类结论仍有效。看正文用 browser_snapshot，不要重复体检。"
            } else {
                ""
            }
            return ToolResult.ok(report + hostNote)
        }
    }

    /**
     * 声明式网页验收（2026-10-29 新增）：跑一组断言，返回逐条 PASS/FAIL。
     *
     * 安全：只接受白名单断言类型（存在/可见/包含文字/数量/溢出/图片/可点尺寸/console/网络），
     * **不接受任意 JS** —— 否则等于给网页开了一个可以读本机数据的口子。
     */
    inner class AssertTool : AgentTool {
        override val name = "browser_assert"
        override val description =
            "对当前网页跑一组**声明式断言**做验收，逐条返回 PASS/FAIL。" +
                "不传 checks 时用默认清单（console 无 error、无网络失败、无横向溢出、图片全加载、可点元素≥44px）。" +
                "支持类型：selector_exists / selector_visible / text_contains / element_count / " +
                "no_horizontal_overflow / images_loaded / tap_target_min / no_console_errors / no_network_errors。" +
                "断言失败说明还没做完，先修再验。"
        override val parameters = schemaObject(
            properties = mapOf(
                "checks" to prop("string"),
                "clear_console" to prop("boolean"),
            ),
        )

        override suspend fun execute(args: JsonObject): ToolResult {
            if (!BrowserSession.isOpen()) return ToolResult.error(notOpenHint)
            if (!BrowserSession.awaitReady()) {
                return ToolResult.error("页面还没加载完成（等待 5 秒仍无内容）。等 1~2 秒重试，或先 browser_open。")
            }
            if (args.bool("clear_console") == true) BrowserSession.resetDiagnostics()

            val rawChecks = args.str("checks")?.trim().orEmpty()
            val specs: List<com.mobileagent.browser.AssertSpec>
            if (rawChecks.isEmpty()) {
                specs = com.mobileagent.browser.BrowserDiagnostics.defaultSpecs()
            } else {
                val (parsed, error) = com.mobileagent.browser.BrowserDiagnostics.parseSpecs(rawChecks)
                if (parsed == null) return ToolResult.error(error ?: "checks 解析失败")
                specs = parsed
            }
            if (specs.isEmpty()) return ToolResult.error("checks 为空：至少给一条断言。")

            val jsResults = BrowserSession.runAssertions(specs)
            val consoleErrors = BrowserSession.consoleErrors()
            val networkErrors = BrowserSession.networkErrors()
            // 原生类型（console/网络）用缓冲区判，其余用 JS 结果
            val results = specs.mapIndexed { i, spec ->
                com.mobileagent.browser.BrowserDiagnostics.nativeVerdict(spec, consoleErrors, networkErrors)
                    ?: jsResults.getOrNull(i)
            }
            val report = com.mobileagent.browser.BrowserDiagnostics.renderAssertions(specs, results)
            val allPassed = results.all { it?.passed == true }
            val probe = BrowserSession.probe()
            val extra = if (allPassed && probe != null) {
                "\n\n（附：页面体检——" + com.mobileagent.browser.BrowserDiagnostics.renderProbe(
                    probe,
                    consoleErrors = consoleErrors,
                    networkErrors = networkErrors,
                ).lines().firstOrNull().orEmpty() + "）"
            } else {
                ""
            }
            return if (allPassed) {
                ToolResult.ok(report + extra)
            } else {
                // 失败用 error 返回：让证据闸门/模型都能看出"没验过"
                ToolResult.error(report + extra)
            }
        }
    }

    inner class CloseTool : AgentTool {
        override val name = "browser_close"
        override val description = "关闭内置浏览器窗口。"
        override val parameters = schemaObject()

        override suspend fun execute(args: JsonObject): ToolResult {
            if (!BrowserSession.isOpen()) return ToolResult.ok("浏览器当前没打开。")
            BrowserSession.requestClose()
            return ToolResult.ok("已请求关闭内置浏览器。")
        }
    }
}
