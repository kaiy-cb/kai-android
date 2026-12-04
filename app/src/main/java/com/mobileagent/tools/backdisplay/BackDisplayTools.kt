package com.mobileagent.tools.backdisplay

import android.content.Context
import com.mobileagent.execution.EmbeddedActivityHost
import com.mobileagent.execution.VerificationBackend
import com.mobileagent.execution.VirtualDisplaySession
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.int
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject

/**
 * **后台虚拟屏工具组**（2026-10-30 用户需求）。
 *
 * 用户原话："验证的话就默认启动那个虚拟屏……尽量不要离开我这个聊天界面，
 * 包括逆向游戏啊、破解软件啊，想验证目标的话都尽量别离开当前聊天界面。"
 *
 * 这一组工具让 Agent 在**自己的虚拟屏**里启动/操作其它 App：
 *   backdisplay_open      → 建屏 + 把目标 App 启动上去（后台，不切前台）
 *   backdisplay_screenshot→ 截虚拟屏（后台截图，落盘给证据）
 *   backdisplay_tap/swipe → 往虚拟屏注入输入
 *   backdisplay_close     → 停目标 App + 释放虚拟屏
 *
 * 权限要求：启动/输入必须 root 或 Shizuku（shell 通道）；建屏和截图本身不需要权限。
 * 没有权限时会明确返回"需要 root/Shizuku"，绝不假装成功。
 *
 * 2026-10-30 自适应验证通道：打开统一走 [VerificationBackend.openWithFallback]——先探测能力
 * （root 2 秒超时 / Shizuku shell），按 root→虚拟屏、shell→虚拟屏的顺序自动降级；全部不可用时
 * **只返回明确提示，不静默把目标 App 切到前台**（切前台必须先让用户确认）。
 */
class BackDisplayTools(
    private val context: Context,
    private val session: VirtualDisplaySession,
    // 2026-10-30：这两项已标记为"实验测试版本、默认关闭"——关闭时必须硬拒绝，不能偷偷用。
    private val settings: com.mobileagent.data.settings.SettingsRepository,
) {

    fun all(): List<AgentTool> = listOf(
        OpenTool(),
        ScreenshotTool(),
        TapTool(),
        SwipeTool(),
        CloseTool(),
    )

    private suspend fun backgroundVerifyEnabled(): Boolean =
        runCatching { settings.settings.first().backgroundAppVerify }.getOrDefault(false)

    private val disabledMessage =
        "后台虚拟屏验收未开启（实验功能，默认关闭）。请到 设置 → 工具与终端环境 → 预览与验收位置 打开后再用；" +
            "关闭时不会启动虚拟屏，也不会自动切前台。"

    private val openHint = "虚拟屏还没打开。先调用 backdisplay_open（需要 root 或 Shizuku）。"

    inner class OpenTool : AgentTool {
        override val name = "backdisplay_open"
        override val description =
            "在**后台虚拟屏**打开另一个 App（不切换 KAI 前台；验证别的 App/游戏时优先用它）。" +
                "需要 root 或 Shizuku。之后用 backdisplay_screenshot / backdisplay_tap 在后台操作与取证。"
        override val parameters = schemaObject(
            properties = mapOf(
                "package" to prop("string", "目标 App 包名，例如 com.example.game"),
                "component" to prop("string", "可选：Activity 组件（package/Activity）"),
                "width" to prop("integer", "兼容保留：尺寸由方向自动决定（竖屏 1080×1920 / 横屏 1920×1080）"),
                "height" to prop("integer", "兼容保留：尺寸由方向自动决定（竖屏 1080×1920 / 横屏 1920×1080）"),
            ),
            required = listOf("package"),
        )
        override val risk = ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            if (!backgroundVerifyEnabled()) return ToolResult.error(disabledMessage)
            val pkg = args.str("package")?.trim().orEmpty()
            if (pkg.isEmpty()) return ToolResult.error("缺少 package 参数")
            // 自适应验证通道（2026-10-30）：能力探测 → root/shell 路由 → 失败自动降级。
            // 全部通道失败时只返回明确 message，绝不静默切前台（切前台必须先征得用户同意）。
            val outcome = VerificationBackend.openWithFallback(
                session = session,
                packageName = pkg,
                component = args.str("component")?.trim()?.takeIf { it.isNotEmpty() },
            )
            if (!outcome.ok) return ToolResult.error(outcome.message)
            // 2026-10-30 官方跨应用嵌入 POC：成功时目标窗口在 KAI 自己的浮层容器里，
            // 不是虚拟屏（displayId=-1），所以截图/注入工具暂不适用 —— 必须如实说明。
            if (outcome.backend == VerificationBackend.EMBEDDED_ACTIVITY) {
                return ToolResult.ok(
                    "已用**官方跨应用嵌入**（EMBEDDED_ACTIVITY，POC）在 KAI 界面内显示 $pkg。\n" +
                        "验证通道：${outcome.backend.label}（${outcome.backend.name}）\n" +
                        outcome.message + "\n" +
                        "注意：这是 POC —— backdisplay_screenshot / backdisplay_tap / backdisplay_swipe " +
                        "暂时无法作用于嵌入窗口（它们只支持虚拟屏）；目标画面是否真的出来请肉眼确认。\n" +
                        "结束用 backdisplay_close（会停掉嵌入窗口）。",
                )
            }
            // 2026-11-01：个别 App 在虚拟屏上启动几秒内就会原生崩溃（真机 com.zc.warfare/Vulkan）。
            // 不能"窗口还在"就报成功：多等 2 秒确认进程存活，并如实写进回复。
            kotlinx.coroutines.delay(2_000)
            val alive = session.targetAlive()
            val shot = session.screenshot()
            val onDisplay = session.activityOnDisplay()
            val aliveNote = if (alive) {
                ""
            } else {
                "⚠ 目标 App 进程已退出（原生崩溃/被系统结束）；虚拟屏画面会停在最后一帧，" +
                    "不能当实时画面。该 App 可能无法在虚拟屏上运行。\n"
            }
            val blankWarn = shot?.let { blankScreenshotWarning(it) }.orEmpty()
            return ToolResult.ok(
                "已在后台虚拟屏（display=${session.displayId}）启动 $pkg。\n" +
                    "验证通道：${outcome.backend.label}（${outcome.backend.name}）\n" +
                    // 2026-11-01 通用方案：让模型/日志能看出走的是特权受信任虚拟屏还是旧普通建屏。
                    (if (session.isPrivileged()) {
                        "显示通道：特权受信任虚拟屏（root/Shizuku，所有 App/游戏通用）\n"
                    } else {
                        "显示通道：普通 App 虚拟屏（旧通道，部分游戏可能无法渲染）\n"
                    }) +
                    (outcome.orientationNote?.let { "$it\n" } ?: "") +
                    "前台没有变化（KAI 仍在你当前界面）。\n" +
                    "活动窗口在虚拟屏上：$onDisplay\n" +
                    "目标进程存活：$alive\n" +
                    aliveNote +
                    blankWarn +
                    (session.lastOpenWarning?.let { "⚠ $it\n" } ?: "") +
                    (shot?.let { "首屏截图：${it.first}（${it.second}x${it.third}）\n" } ?: "") +
                    "下一步：backdisplay_screenshot 看画面；backdisplay_tap/swipe 操作；" +
                    "验收用 accept_check（包名 $pkg）配合；结束后 backdisplay_close。",
            )
        }
    }

    inner class ScreenshotTool : AgentTool {
        override val name = "backdisplay_screenshot"
        override val description =
            "截取后台虚拟屏的**内容本身**（只含目标 App，不含手机状态栏/KAI 聊天/其他 App），" +
                "落盘 PNG 并返回路径；不需要 MediaProjection。" +
                "FLAG_SECURE 内容无法截图（银行/DRM 等），会返回空。"
        override val parameters = schemaObject()
        override val risk = ToolRisk.LOW

        override suspend fun execute(args: JsonObject): ToolResult {
            if (!backgroundVerifyEnabled()) return ToolResult.error(disabledMessage)
            if (!session.isOpen()) return ToolResult.error(openHint)
            val shot = session.screenshot()
                ?: return ToolResult.error(
                    "截不到虚拟屏画面（可能还没渲染/被 FLAG_SECURE 保护/屏幕正在切换）。" +
                        "稍等 1~2 秒再试；仍失败就用前台界面验证并说明原因。",
                )
            val onDisplay = session.activityOnDisplay()
            val blankWarn = blankScreenshotWarning(shot).orEmpty()
            return ToolResult.ok(
                "后台截图：${shot.first}\n尺寸：${shot.second}x${shot.third}\n" +
                    "目标窗口在虚拟屏上：$onDisplay\n" +
                    blankWarn +
                    (session.lastOpenWarning?.let { "⚠ $it\n" } ?: "") +
                    "（这张图不会自动进入你当前轮的上下文；" +
                    "需要看得见画面请让用户查看文件，或用 accept_check 的机器检查项）",
            )
        }
    }

    inner class TapTool : AgentTool {
        override val name = "backdisplay_tap"
        override val description = "向后台虚拟屏注入点击（坐标为虚拟屏像素坐标，需要 root/Shizuku）。"
        override val parameters = schemaObject(
            properties = mapOf(
                "x" to prop("integer"),
                "y" to prop("integer"),
            ),
            required = listOf("x", "y"),
        )
        override val risk = ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            if (!backgroundVerifyEnabled()) return ToolResult.error(disabledMessage)
            if (!session.isOpen()) return ToolResult.error(openHint)
            val x = args.int("x") ?: return ToolResult.error("缺少 x")
            val y = args.int("y") ?: return ToolResult.error("缺少 y")
            val problem = session.tap(x, y)
            if (problem != null) return ToolResult.error(problem)
            return ToolResult.ok("已向虚拟屏（display=${session.displayId}）点击 ($x,$y)。用 backdisplay_screenshot 确认效果。")
        }
    }

    inner class SwipeTool : AgentTool {
        override val name = "backdisplay_swipe"
        override val description = "向后台虚拟屏注入滑动（需要 root/Shizuku）。"
        override val parameters = schemaObject(
            properties = mapOf(
                "from_x" to prop("integer"),
                "from_y" to prop("integer"),
                "to_x" to prop("integer"),
                "to_y" to prop("integer"),
                "duration_ms" to prop("integer", "默认 300"),
            ),
            required = listOf("from_x", "from_y", "to_x", "to_y"),
        )
        override val risk = ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            if (!backgroundVerifyEnabled()) return ToolResult.error(disabledMessage)
            if (!session.isOpen()) return ToolResult.error(openHint)
            val fx = args.int("from_x") ?: return ToolResult.error("缺少 from_x")
            val fy = args.int("from_y") ?: return ToolResult.error("缺少 from_y")
            val tx = args.int("to_x") ?: return ToolResult.error("缺少 to_x")
            val ty = args.int("to_y") ?: return ToolResult.error("缺少 to_y")
            val problem = session.swipe(fx, fy, tx, ty, args.int("duration_ms") ?: 300)
            if (problem != null) return ToolResult.error(problem)
            return ToolResult.ok("已向虚拟屏（display=${session.displayId}）滑动 ($fx,$fy)→($tx,$ty)。")
        }
    }

    inner class CloseTool : AgentTool {
        override val name = "backdisplay_close"
        override val description = "关闭后台虚拟屏（会先停掉目标 App，避免它被系统迁回主屏）。"
        override val parameters = schemaObject()
        override val risk = ToolRisk.LOW

        override suspend fun execute(args: JsonObject): ToolResult {
            val parts = ArrayList<String>()
            // 2026-10-30 官方嵌入 POC：嵌入窗口不在虚拟屏里，收尾要把两条通道都清掉。
            if (EmbeddedActivityHost.isActive()) {
                parts += EmbeddedActivityHost.stop("工具 backdisplay_close")
            }
            if (session.isOpen()) parts += session.close()
            if (parts.isEmpty()) return ToolResult.ok("后台验证窗口当前没打开。")
            return ToolResult.ok(parts.joinToString("\n"))
        }
    }

    /**
     * 2026-11-01：旧通道对少数 Vulkan 游戏只产出纯色/黑屏，PNG 只有 ~10KB。
     * 不能把这种图当"验证成功画面"：按"字节数 / 像素数"粗判并给出可读警告
     * （用户要求：最后实在渲染不出来就如实报错，再走前台截图验证）。
     */
    private fun blankScreenshotWarning(shot: Triple<String, Int, Int>): String? {
        val f = java.io.File(shot.first)
        if (!f.isFile || shot.second <= 0 || shot.third <= 0) return null
        val pixels = shot.second.toLong() * shot.third.toLong()
        // 1080p 黑屏 PNG ≈10KB；正常画面 ≥100KB。阈值 0.02 字节/像素（1080p ≈ 41KB）。
        val tooSmall = f.length() < (pixels * 0.02).toLong()
        if (!tooSmall) return null
        return "⚠ 截图画面疑似空白/黑屏（${f.length()} 字节，${shot.second}x${shot.third}）：" +
            "该 App 可能无法在当前显示通道渲染。可改用前台截图验证（先征得用户同意，勿静默切前台）。\n"
    }

}
