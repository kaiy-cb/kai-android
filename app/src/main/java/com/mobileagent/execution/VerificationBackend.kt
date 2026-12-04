package com.mobileagent.execution

import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * **自适应验证通道**（2026-10-30 用户拍板）。
 *
 * 用户原话："有 root 走 root 增强方案、没 root 走无 root 方案；能力探测 + 失败自动降级，用户无感。"
 *
 * 通道矩阵（从强到弱）：
 *
 * | backend                | 需要            | 状态     | 说明 |
 * |------------------------|-----------------|----------|------|
 * | ROOT_MIRROR            | root            | POC 已实现 | root `screenrecord` H264 → App MediaCodec 解码到聊天卡（**虚拟屏打开后自动尝试**；失败自动降级 ROOT_VIRTUAL_DISPLAY，不重开） |
 * | ROOT_VIRTUAL_DISPLAY   | root            | 已实现   | 当前 root 虚拟屏直出（[VirtualDisplaySession.open]） |
 * | SHELL_VIRTUAL_DISPLAY  | shizuku/shell   | 已实现   | 无 root 但有 shell（Shizuku 授权）时同样走 [VirtualDisplaySession.open] |
 * | EMBEDDED_ACTIVITY      | Android 13+     | POC 已实现 | 官方跨应用嵌入（[EmbeddedActivityHost] 反射 ActivityView/TaskView；普通 App 预期被隐藏 API/平台签名拦住 → 失败自动降级）；宿主 API 探测通过才可尝试 |
 * | FOREGROUND_FALLBACK    | 无              | 兜底     | **不静默切前台**：只返回明确 message 让上层提示用户确认 |
 *
 * 选择/降级规则（纯逻辑在 [VerificationPlanner]，JVM 单测覆盖）：
 * - 有 root → 选中 ROOT_VIRTUAL_DISPLAY 打开虚拟屏；**打开成功后再尝试 ROOT_MIRROR 预览传输**：
 *   成功则本次 mode=ROOT_MIRROR（诊断可见），失败记录原因并降级 ROOT_VIRTUAL_DISPLAY（同一块虚拟屏，不重开）；
 * - 无 root 但有 shell → SHELL_VIRTUAL_DISPLAY；
 * - 无 root 无 shell → EMBEDDED_ACTIVITY（2026-10-30 POC：官方跨应用嵌入；不可用 → FOREGROUND_FALLBACK）；
 * - 每次失败记录 reason 并降一档，跳过错过的档；全部失败才落到前台兜底。
 *
 * 本文件的 companion 负责 Android 运行时部分：能力探测（root 2 秒超时 + 缓存）、
 * 打开包装、横屏适配、进程内状态与 [diagnostics]。
 */
enum class VerificationBackend(
    /** 给用户/日志看的中文名。 */
    val label: String,
    /** 是否需要 root。 */
    val needsRoot: Boolean,
    /** 是否需要 shell（Shizuku）身份。 */
    val needsShell: Boolean,
    /** 本轮是否已实现（未实现的档会被跳过并记录原因）。 */
    val implemented: Boolean,
) {
    ROOT_MIRROR("root 屏幕流镜像", needsRoot = true, needsShell = false, implemented = true),
    ROOT_VIRTUAL_DISPLAY("root 虚拟屏直出", needsRoot = true, needsShell = false, implemented = true),
    SHELL_VIRTUAL_DISPLAY("shell 虚拟屏直出", needsRoot = false, needsShell = true, implemented = true),
    EMBEDDED_ACTIVITY("Android 13+ 官方跨应用嵌入（POC）", needsRoot = false, needsShell = false, implemented = true),
    FOREGROUND_FALLBACK("前台兜底（需用户确认）", needsRoot = false, needsShell = false, implemented = true),
    ;

    /** 是否走"虚拟屏直出"这条路（本轮唯一已实现的通道族）。 */
    val usesVirtualDisplay: Boolean
        get() = this == ROOT_VIRTUAL_DISPLAY || this == SHELL_VIRTUAL_DISPLAY

    companion object {

        private const val TAG = "KAI_VERIFY_BACKEND"

        /** root 探测超时（用户拍板：2 秒；首次授权弹窗不能把验证流程卡 20 秒）。 */
        const val ROOT_PROBE_TIMEOUT_MS = 2_000L

        /** root 探测失败的负缓存时长：用户可能正在授权弹窗里，30 秒后允许重新探测。 */
        private const val NEGATIVE_CACHE_MS = 30_000L

        // ── 进程内状态（探测结果 / force 模拟 / 最近一次结果，供 diagnostics 与 DebugRunner）──
        @Volatile private var cachedActual: VerificationPlanner.Capabilities? = null
        @Volatile private var cachedAt = 0L
        /** 缓存里的嵌入宿主可用性是否已在"有 context"的情况下探测过（否则下次带 context 重探）。 */
        @Volatile private var cachedEmbeddedKnown = false
        @Volatile private var forceForDebug: VerificationBackend? = null
        @Volatile private var lastProbe: ProbeReport? = null
        @Volatile private var lastPlan: List<VerificationPlanner.Step> = emptyList()
        @Volatile private var lastAttempts: List<Attempt> = emptyList()
        @Volatile private var lastOutcome: OpenOutcome? = null
        @Volatile private var lastOrientationNote: String? = null
        /** ROOT_MIRROR 预览传输的最近一次尝试（成功/失败 + 原因；诊断可见）。 */
        @Volatile private var lastMirrorAttempt: Attempt? = null

        /** 一次能力探测的原始记录（诊断用；root 探测耗时能解释"为什么这轮没走 root"）。 */
        data class ProbeReport(
            val actual: VerificationPlanner.Capabilities,
            val effective: VerificationPlanner.Capabilities,
            val rootProbeMs: Long,
            val shizukuGranted: Boolean,
            val force: VerificationBackend?,
            /** 嵌入宿主探测（ActivityView/TaskView 类是否存在；null = 本进程还没探测过）。 */
            val embeddedHostApi: Boolean = false,
            val embeddedDetail: String = "",
        )

        /** 一次通道尝试（成功/失败 + 原因），按顺序记录 → 降级链证据。 */
        data class Attempt(
            val backend: VerificationBackend,
            val ok: Boolean,
            val detail: String,
        )

        /** 打开验证目标的结果（工具层据此生成给模型/用户的结论）。 */
        data class OpenOutcome(
            val ok: Boolean,
            /** 实际使用的通道；失败时 = [FOREGROUND_FALLBACK]（已降到底，只差用户点头）。 */
            val backend: VerificationBackend,
            /** 可读结论：成功时带通道/横屏说明；失败时带原因+建议，并明确"不会自动切前台"。 */
            val message: String,
            val attempts: List<Attempt> = emptyList(),
            /** true = 后台通道都不可用，只能前台验证；上层必须先提示用户确认。 */
            val needsUserConfirm: Boolean = false,
            /** 目标 App 是否横屏（null = 未判定）。 */
            val landscape: Boolean? = null,
            /** 横屏适配说明（给工具输出/诊断用）。 */
            val orientationNote: String? = null,
        )

        /**
         * 能力探测：root（`su -c id -u` == 0，2 秒超时）+ shell（Shizuku 授权；有 root 时天然覆盖）
         * + 官方跨应用嵌入宿主 API（[EmbeddedActivityHost.probe]，需要 context 才能查权限）。
         * 结果进程内缓存；root 失败只缓存 30 秒（用户可能刚补授权）。
         * force 只改"选择"，不改真实权限（真机模拟无 root 验证降级链用）。
         */
        suspend fun probeCapabilities(
            shell: ShellExecutor,
            context: Context? = null,
            refresh: Boolean = false,
        ): VerificationPlanner.Capabilities {
            val now = System.currentTimeMillis()
            val cached = cachedActual
            val cacheValid = !refresh && cached != null &&
                (cached.root || now - cachedAt < NEGATIVE_CACHE_MS) &&
                (context == null || cachedEmbeddedKnown)
            if (cacheValid) {
                return VerificationPlanner.applyForce(cached!!, forceForDebug)
            }
            val t0 = System.currentTimeMillis()
            val root = runCatching { shell.probeRoot(ROOT_PROBE_TIMEOUT_MS, force = refresh) }
                .getOrDefault(false)
            val rootMs = System.currentTimeMillis() - t0
            val shizukuGranted = runCatching { ShizukuChannel.permissionGranted() }.getOrDefault(false)
            // 2026-10-30：官方跨应用嵌入宿主探测（ActivityView/TaskView 反射；普通 App 预期不可用）。
            val embeddedProbe = context?.let { ctx ->
                runCatching { EmbeddedActivityHost.probe(ctx) }.getOrNull()
            }
            val embeddedHostApi = embeddedProbe?.let {
                it.availability == EmbeddedActivityLogic.Availability.AVAILABLE
            } ?: (cached?.embeddedHostApi ?: false)
            val actual = VerificationPlanner.Capabilities(
                root = root,
                shell = root || shizukuGranted,
                sdkInt = Build.VERSION.SDK_INT,
                embeddedHostApi = embeddedHostApi,
            ).normalized()
            cachedActual = actual
            cachedAt = System.currentTimeMillis()
            cachedEmbeddedKnown = embeddedProbe != null
            val effective = VerificationPlanner.applyForce(actual, forceForDebug)
            lastProbe = ProbeReport(
                actual = actual,
                effective = effective,
                rootProbeMs = rootMs,
                shizukuGranted = shizukuGranted,
                force = forceForDebug,
                embeddedHostApi = embeddedHostApi,
                embeddedDetail = embeddedProbe?.memberAccessDetail.orEmpty(),
            )
            Log.i(
                TAG,
                "能力探测：root=$root（${rootMs}ms） shell=$shizukuGranted sdk=${actual.sdkInt}" +
                    " embeddedHost=$embeddedHostApi force=${forceForDebug?.name ?: "-"}",
            )
            return effective
        }

        /** 当前选中的通道（测试/debug 用；真实打开走 [openWithFallback]）。 */
        suspend fun selected(shell: ShellExecutor): VerificationBackend =
            VerificationPlanner.select(probeCapabilities(shell))

        /** debug：设置 force（模拟能力；只影响选择链，不改变真实权限）。 */
        fun setForceForDebug(force: VerificationBackend?) {
            forceForDebug = force
        }

        /** debug：清能力缓存 / force / 最近状态（真机反复验证降级链用）。 */
        fun resetForDebug() {
            cachedActual = null
            cachedAt = 0L
            cachedEmbeddedKnown = false
            forceForDebug = null
            lastProbe = null
            lastPlan = emptyList()
            lastAttempts = emptyList()
            lastOutcome = null
            lastOrientationNote = null
            lastMirrorAttempt = null
            Log.i(TAG, "自适应验证通道状态已重置")
        }

        /**
         * **打开验证目标（自适应通道 + 自动降级）**：工具层唯一入口。
         *
         * 流程：能力探测 → 纯逻辑选择/降级链 → 逐档尝试（virtual display 用 [VirtualDisplaySession.open]，
         * EMBEDDED_ACTIVITY 用 [EmbeddedActivityHost.start]）→ 任一成功即停；全部失败返回
         * [OpenOutcome] 明确 message（**不静默切前台**）。
         * 虚拟屏成功后做横屏适配：预判/事后判定为横屏 → 虚拟屏切 1920×1080（消除 letterbox 黑边）。
         */
        suspend fun openWithFallback(
            session: VirtualDisplaySession,
            packageName: String,
            component: String? = null,
        ): OpenOutcome = withContext(Dispatchers.IO) {
            val context = session.backendContext
            val shell = session.backendShell
            val caps = probeCapabilities(shell, context)
            val plan = VerificationPlanner.plan(caps)
            lastPlan = plan
            val preferLandscape = runCatching {
                declaredLandscape(context, packageName, component) == true
            }.getOrDefault(false)
            val attempts = ArrayList<Attempt>()
            var lastError: String? = null
            for (step in plan.filter { it.attemptable }) {
                val backend = step.backend
                // ── ① 官方跨应用嵌入 POC（不经过虚拟屏；失败记录原因后继续降级）──
                if (backend == VerificationBackend.EMBEDDED_ACTIVITY) {
                    val embed = runCatching {
                        EmbeddedActivityHost.start(
                            context = context,
                            packageName = packageName,
                            component = component,
                        )
                    }.getOrElse { t ->
                        EmbeddedActivityHost.StartResult(
                            ok = false,
                            error = EmbeddedActivityLogic.Error.UNKNOWN,
                            message = "官方嵌入异常：" + (t.message ?: t.javaClass.simpleName),
                        )
                    }
                    if (embed.ok) {
                        attempts += Attempt(
                            backend,
                            true,
                            embed.message.lineSequence().firstOrNull().orEmpty(),
                        )
                        val outcome = OpenOutcome(
                            ok = true,
                            backend = VerificationBackend.EMBEDDED_ACTIVITY,
                            message = buildString {
                                append("后台验证通道：")
                                append(VerificationBackend.EMBEDDED_ACTIVITY.name)
                                append("（")
                                append(VerificationBackend.EMBEDDED_ACTIVITY.label)
                                append("）")
                                append("\n").append(embed.message)
                            },
                            attempts = attempts.toList(),
                        )
                        lastAttempts = attempts.toList()
                        lastOutcome = outcome
                        return@withContext outcome
                    }
                    lastError = embed.message
                    attempts += Attempt(
                        backend,
                        false,
                        "[" + embed.error.name + "] " +
                            embed.message.lineSequence().firstOrNull().orEmpty(),
                    )
                    continue
                }
                // ── ② 虚拟屏通道（root / shell）──
                if (!backend.usesVirtualDisplay) continue
                val problem = runCatching {
                    session.open(
                        packageName = packageName,
                        component = component,
                        preferredLandscape = preferLandscape,
                    )
                }.getOrElse { t -> "打开虚拟屏异常：" + (t.message ?: t.javaClass.simpleName) }
                if (problem == null) {
                    attempts += Attempt(backend, true, "虚拟屏打开成功（display=${session.displayId}）")
                    // 先做横屏适配（可能 resize 虚拟屏 → ROOT_MIRROR 的尺寸在起流时固定，必须在 resize 之后试）。
                    val (landscape, note) = adaptLandscape(context, shell, session, packageName, component)
                    lastOrientationNote = note
                    // 2026-10-30 ROOT_MIRROR POC：虚拟屏已经开好，再尝试把这个会话的**预览传输**
                    // 升级成 "root screenrecord H264 → App MediaCodec → 聊天卡 SurfaceView"。
                    // 成功 → 本次 mode=ROOT_MIRROR；失败 → 记原因并降级 ROOT_VIRTUAL_DISPLAY，
                    // 沿用同一块虚拟屏（不重开、不 force-stop 目标 App），用户无感。
                    var effective = backend
                    var mirrorThisCall: Attempt? = null
                    // 2026-11-01：特权通道（TRUSTED 虚拟屏）下 ROOT_MIRROR 用 root `screenrecord
                    // --display-id` 抓虚拟屏会被系统拒绝（真机实测：Invalid physical display ID），
                    // 每次尝试还白等 1.5s → 直接跳过；H264 全分辨率预览需要自研编码守护进程（待做）。
                    if (caps.root && backend.usesVirtualDisplay && !session.isPrivileged()) {
                        val mirrorProblem = runCatching { session.tryEnableRootMirror() }
                            .getOrElse { t -> "ROOT_MIRROR 启动异常：" + (t.message ?: t.javaClass.simpleName) }
                        if (mirrorProblem == null) {
                            val mirrorStats = session.rootMirrorStats()
                            val mirror = Attempt(
                                VerificationBackend.ROOT_MIRROR,
                                ok = true,
                                detail = "root 屏幕流镜像已启用（方式=" +
                                    (mirrorStats?.snapshot?.transport ?: "?") +
                                    "，首帧=" + (mirrorStats?.snapshot?.firstFrameLatencyMs ?: -1L) + "ms）",
                            )
                            mirrorThisCall = mirror
                            attempts += mirror
                            effective = VerificationBackend.ROOT_MIRROR
                        } else {
                            // 2026-11-01：卡片不可见（SurfaceView 还没建）不是"不可用"——保留 requested，
                            // 等用户打开聊天卡时 attachPreviewSurface 会自动起流（H264 全分辨率预览）。
                            val surfaceMissing = mirrorProblem.contains("看不到卡片") ||
                                mirrorProblem.contains("SurfaceView")
                            val mirror = Attempt(
                                VerificationBackend.ROOT_MIRROR,
                                ok = false,
                                detail = if (surfaceMissing) {
                                    "等待聊天卡可见后自动启用（$mirrorProblem）"
                                } else {
                                    mirrorProblem
                                },
                            )
                            mirrorThisCall = mirror
                            attempts += mirror
                            if (!surfaceMissing) {
                                session.disableRootMirror("ROOT_MIRROR 失败：$mirrorProblem")
                            }
                        }
                        lastMirrorAttempt = mirrorThisCall
                    }
                    val outcome = OpenOutcome(
                        ok = true,
                        backend = effective,
                        message = buildString {
                            append("后台验证通道：").append(effective.name).append("（").append(effective.label).append("）")
                            mirrorThisCall?.let { mirror ->
                                append("\n预览传输：ROOT_MIRROR ").append(if (mirror.ok) "已启用" else "不可用→已降级")
                                append(" —— ").append(mirror.detail)
                            }
                            if (note != null) append("\n").append(note)
                        },
                        attempts = attempts.toList(),
                        landscape = landscape,
                        orientationNote = note,
                    )
                    lastAttempts = attempts.toList()
                    lastOutcome = outcome
                    return@withContext outcome
                }
                lastError = problem
                attempts += Attempt(backend, false, problem)
            }
            val outcome = foregroundOutcome(plan, attempts, caps, lastError)
            lastAttempts = attempts.toList()
            lastOutcome = outcome
            outcome
        }

        /** 诊断快照（DebugRunner `verify_backend`）：会强制重新探测一次能力。 */
        suspend fun diagnostics(context: Context, shell: ShellExecutor): String = withContext(Dispatchers.IO) {
            val effective = probeCapabilities(shell, context, refresh = true)
            val probe = lastProbe
            val actual = probe?.actual ?: effective
            val plan = VerificationPlanner.plan(effective)
            val selected = VerificationPlanner.select(effective)
            val sb = StringBuilder()
            sb.appendLine("== 自适应验证通道诊断（verify_backend）==")
            sb.appendLine(
                "root=" + if (actual.root) {
                    "可用（su -c id -u = 0，探测 ${probe?.rootProbeMs ?: -1L}ms）"
                } else {
                    "不可用（su 不可用/未授权/超时 ${ROOT_PROBE_TIMEOUT_MS}ms）"
                },
            )
            sb.appendLine(
                "shell=" + when {
                    actual.root -> "root 已覆盖（root 通道本身就能执行 shell）"
                    actual.shell -> "可用（Shizuku 已授权，shell 身份）"
                    runCatching { ShizukuChannel.installed(context) }.getOrDefault(false) ->
                        "不可用（Shizuku 已安装，但服务未启动/未授权）"
                    else -> "不可用（未安装 Shizuku，也没有 root）"
                },
            )
            sb.appendLine(
                "sdk=${actual.sdkInt}" + when {
                    actual.sdkInt >= VerificationPlanner.EMBEDDED_MIN_SDK ->
                        "（≥13：满足官方嵌入版本门槛）"
                    else -> "（<13：EMBEDDED 不可用）"
                },
            )
            // 2026-10-30 官方跨应用嵌入 POC：宿主类/权限/可用性 + 当前状态（失败原因分类）。
            sb.appendLine(
                "embeddedHostApi=" + actual.embeddedHostApi +
                    "（ActivityView/TaskView 反射探测；详细 POC 状态见 embedded_test）",
            )
            if (actual.embeddedHostApi) {
                sb.appendLine("  宿主探测：" + EmbeddedActivityHost.probe(context).memberAccessDetail)
                val embeddedState = EmbeddedActivityHost.diagnostics(context).lineSequence()
                    .firstOrNull { it.startsWith("状态") }.orEmpty()
                if (embeddedState.isNotBlank()) {
                    sb.appendLine("  嵌入 POC：" + embeddedState.removePrefix("状态："))
                }
            } else {
                sb.appendLine(
                    "  宿主不可用原因：" + EmbeddedActivityLogic.errorLabel(
                        if (actual.sdkInt < VerificationPlanner.EMBEDDED_MIN_SDK) {
                            EmbeddedActivityLogic.Error.NOT_SUPPORTED_SDK
                        } else {
                            EmbeddedActivityLogic.Error.HOST_CLASS_MISSING
                        },
                    ),
                )
            }
            sb.appendLine(
                "force=" + (forceForDebug?.let {
                    "${it.name}（调试模拟：只改选择链，不改真实权限）"
                } ?: "-"),
            )
            sb.appendLine("生效能力：root=${effective.root} shell=${effective.shell} sdk=${effective.sdkInt}")
            sb.appendLine("候选链（按顺序；跳过 = 本轮不可用/未实现）：")
            plan.forEachIndexed { index, step ->
                sb.appendLine(
                    "  ${index + 1}. " + step.backend.name.padEnd(22) +
                        (if (step.attemptable) "可用" else "跳过") + " — " + step.reason,
                )
            }
            sb.appendLine("选中 backend=${selected.name}（${selected.label}）")
            // ROOT_MIRROR（root 屏幕流镜像）POC 状态：虚拟屏打开成功后自动尝试，失败自动降级。
            val mirror = lastMirrorAttempt
            if (mirror == null) {
                sb.appendLine(
                    "ROOT_MIRROR：本进程还没尝试过（有 root 时虚拟屏打开成功后自动尝试；" +
                        "失败自动降级 ROOT_VIRTUAL_DISPLAY，不重开虚拟屏）",
                )
            } else {
                sb.appendLine(
                    "ROOT_MIRROR：" + (if (mirror.ok) "已启用" else "失败→已降级 ROOT_VIRTUAL_DISPLAY") +
                        " — " + mirror.detail.take(300),
                )
            }
            lastOrientationNote?.let { sb.appendLine("横屏适配：$it") }
            val attempts = lastAttempts
            if (attempts.isEmpty()) {
                sb.appendLine("最近一次打开尝试：-（本进程还没走过打开流程）")
            } else {
                sb.appendLine("最近一次打开尝试：")
                attempts.forEach { a ->
                    sb.appendLine(
                        "  " + (if (a.ok) "成功" else "失败") + " " + a.backend.name +
                            " — " + a.detail.take(300),
                    )
                }
            }
            lastOutcome?.let { o ->
                sb.appendLine("最近结论：ok=${o.ok} backend=${o.backend.name} 需用户确认前台=${o.needsUserConfirm}")
                sb.appendLine("最近消息：" + o.message.lineSequence().firstOrNull().orEmpty())
            }
            sb.toString().trimEnd()
        }

        // ────────────────────────────────────────────────────────────────────
        // 横屏适配
        // ────────────────────────────────────────────────────────────────────

        /** 目标 App 启动 Activity 声明的方向是否横屏（ActivityInfo.screenOrientation）。null=无法判定。 */
        internal fun declaredLandscape(context: Context, packageName: String, component: String?): Boolean? {
            val info = runCatching { launchActivityInfo(context, packageName, component) }.getOrNull()
                ?: return null
            return VerificationPlanner.isLandscapeScreenOrientation(info.screenOrientation)
        }

        private fun launchActivityInfo(context: Context, packageName: String, component: String?): ActivityInfo? {
            val pm = context.packageManager
            val componentName: ComponentName? = if (!component.isNullOrBlank()) {
                ComponentName.unflattenFromString(component)
            } else {
                pm.getLaunchIntentForPackage(packageName)?.component
            }
            if (componentName == null) return null
            return pm.getActivityInfo(componentName, 0)
        }

        /** 运行时判定（声明方向无法判定时）：从 `dumpsys activity activities` 找目标包在虚拟屏上的配置。 */
        private suspend fun dumpsysLandscape(
            shell: ShellExecutor,
            packageName: String,
            displayId: Int,
        ): Boolean? {
            val cmd = "dumpsys activity activities 2>/dev/null | grep -E " +
                "'ActivityRecord|mLastReportedConfiguration|requestedOrientation|mDisplayId|displayId'"
            val r = runCatching { shell.exec(cmd, asRoot = true, timeoutMs = 15_000) }.getOrNull()
                ?: return null
            if (r.stdout.isBlank()) return null
            return VerificationPlanner.parseLandscapeFromDumpsys(r.stdout, packageName, displayId)
        }

        /**
         * 横屏适配主流程：判定方向 → 需要时 [VirtualDisplaySession.resizeVirtualDisplay] 到 1920×1080。
         * 任何一步失败都只记录原因、继续竖屏（不崩、不中断验证）。
         */
        private suspend fun adaptLandscape(
            context: Context,
            shell: ShellExecutor,
            session: VirtualDisplaySession,
            packageName: String,
            component: String?,
        ): Pair<Boolean?, String?> {
            val declared = runCatching { declaredLandscape(context, packageName, component) }.getOrNull()
            val landscape = declared ?: dumpsysLandscape(shell, packageName, session.displayId)
                ?: return Pair(null, null)
            if (!landscape) {
                return Pair(false, "竖屏 App → 虚拟屏保持 ${session.displaySizeText()}（无需调整）")
            }
            if (session.isLandscapeDisplay()) {
                return Pair(true, "横屏 App → 虚拟屏已是 ${session.displaySizeText()}（已消除 letterbox 黑边）")
            }
            val error = session.resizeVirtualDisplay(
                VirtualDisplaySession.LANDSCAPE_WIDTH,
                VirtualDisplaySession.LANDSCAPE_HEIGHT,
                VirtualDisplaySession.DEFAULT_DPI,
            )
            return if (error == null) {
                Pair(true, "横屏 App → 虚拟屏已切到 ${session.displaySizeText()}（已消除 letterbox 黑边）")
            } else {
                Pair(true, "横屏 App，但虚拟屏调整为横屏失败：$error（保持竖屏继续，不中断验证）")
            }
        }

        // ────────────────────────────────────────────────────────────────────
        // 失败结论（前台兜底：只给明确 message，绝不自动切前台）
        // ────────────────────────────────────────────────────────────────────

        private fun foregroundOutcome(
            plan: List<VerificationPlanner.Step>,
            attempts: List<Attempt>,
            caps: VerificationPlanner.Capabilities,
            lastError: String?,
        ): OpenOutcome {
            val sb = StringBuilder()
            sb.appendLine("后台验证通道均不可用（不会自动切到前台）：")
            plan.forEachIndexed { index, step ->
                val attempt = attempts.firstOrNull { it.backend == step.backend }
                val mark = when {
                    attempt != null && attempt.ok -> "成功"
                    attempt != null -> "失败"
                    step.attemptable -> "未尝试"
                    else -> "跳过"
                }
                val detail = attempt?.detail ?: step.reason
                sb.appendLine("${index + 1}. ${step.backend.name}：$mark — $detail")
            }
            if (lastError != null && attempts.lastOrNull()?.detail != lastError) {
                sb.appendLine("最后一次失败原因：$lastError")
            }
            sb.appendLine("建议：")
            if (!caps.root) {
                sb.appendLine("① 想要后台验证：安装 Shizuku 并授权 KAI（免 root 的 shell 身份），然后重试。")
            } else {
                sb.appendLine("① root 已检测到但通道仍失败：检查 root 授权（su -c id -u 是否返回 0）后重试。")
            }
            sb.appendLine(
                "② 如果刚看到 root / Shizuku 授权弹窗：完成授权后重试；" +
                    "能力探测有 ${NEGATIVE_CACHE_MS / 1000} 秒负缓存，可用 verify_backend --es reset 1 立即刷新。",
            )
            val embedAttempt = attempts.firstOrNull { it.backend == VerificationBackend.EMBEDDED_ACTIVITY }
            if (embedAttempt != null && !embedAttempt.ok) {
                sb.appendLine(
                    "③ 官方跨应用嵌入（POC）失败：" + embedAttempt.detail.take(240) +
                        "（普通 App 拿不到隐藏/平台签名 API 属预期结论，详见 EMBEDDED-ACTIVITY-POC 报告）",
                )
            }
            sb.appendLine("④ 也可以改用前台界面验证，但必须先征得用户同意（不要静默把 App 切到前台）。")
            return OpenOutcome(
                ok = false,
                backend = VerificationBackend.FOREGROUND_FALLBACK,
                message = sb.toString().trimEnd(),
                attempts = attempts.toList(),
                needsUserConfirm = true,
            )
        }
    }
}

/**
 * 自适应验证通道的**纯决策逻辑**（不依赖 Android 运行时 → JVM 单测直接覆盖）。
 *
 * 把"选哪条通道 / 失败后降哪一档 / force 怎么解释 / 横屏判定"从 Android 运行时里抽出来，
 * 保证这几条产品规则有测试锁住；真正的超时、su、dumpsys 留在 [VerificationBackend] companion。
 */
object VerificationPlanner {

    /** EMBEDDED_ACTIVITY（跨应用 Activity 嵌入）的最低 SDK。 */
    const val EMBEDDED_MIN_SDK = 33

    /** 设备能力快照（探测结果；force 模拟也用同一结构）。 */
    data class Capabilities(
        val root: Boolean = false,
        val shell: Boolean = false,
        val sdkInt: Int = 0,
        /**
         * 官方跨应用嵌入宿主 API 是否可用（2026-10-30 POC）：
         * SDK≥33 且反射能找到 android.app.ActivityView / TaskView（含成员可见性探测）。
         * 注意：只代表"能尝试"，不代表有权限——普通 App 大概率在 start 时被隐藏 API/权限拒绝，
         * 那正是 POC 要在诊断里留下的证据。
         */
        val embeddedHostApi: Boolean = false,
    ) {
        /** 有 root 天然覆盖 shell 能力（root 通道本身就能执行 shell）。 */
        fun normalized(): Capabilities = if (root && !shell) copy(shell = true) else this
    }

    /** 候选链中的一项：[attemptable]=false 表示本轮不可用/未实现，会被跳过并记录 [reason]。 */
    data class Step(
        val backend: VerificationBackend,
        val attemptable: Boolean,
        val reason: String,
    )

    // Android ActivityInfo.screenOrientation 的稳定常量值（不直接引用 Android 类 → 纯 JVM 可测）。
    private const val ORIENTATION_LANDSCAPE = 0
    private const val ORIENTATION_PORTRAIT = 1
    private const val ORIENTATION_SENSOR_LANDSCAPE = 6
    private const val ORIENTATION_SENSOR_PORTRAIT = 7
    private const val ORIENTATION_REVERSE_LANDSCAPE = 8
    private const val ORIENTATION_REVERSE_PORTRAIT = 9
    private const val ORIENTATION_USER_LANDSCAPE = 11
    private const val ORIENTATION_USER_PORTRAIT = 12

    private val LANDSCAPE_ORIENTATIONS = setOf(
        ORIENTATION_LANDSCAPE,
        ORIENTATION_SENSOR_LANDSCAPE,
        ORIENTATION_REVERSE_LANDSCAPE,
        ORIENTATION_USER_LANDSCAPE,
    )
    private val PORTRAIT_ORIENTATIONS = setOf(
        ORIENTATION_PORTRAIT,
        ORIENTATION_SENSOR_PORTRAIT,
        ORIENTATION_REVERSE_PORTRAIT,
        ORIENTATION_USER_PORTRAIT,
    )

    /**
     * 声明的屏幕方向 → 是否明确横屏。
     * 返回 null = UNSPECIFIED / SENSOR / USER 等"运行期才能确定"的方向（不要瞎猜）。
     */
    fun isLandscapeScreenOrientation(orientation: Int): Boolean? = when (orientation) {
        in LANDSCAPE_ORIENTATIONS -> true
        in PORTRAIT_ORIENTATIONS -> false
        else -> null
    }

    /**
     * 生成候选链（按尝试顺序，含被跳过的档与原因）。
     *
     * - 有 root：[ROOT_MIRROR(不单独占档：虚拟屏打开成功后自动尝试), ROOT_VIRTUAL_DISPLAY(可用), SHELL(跳过，被 root 覆盖), EMBEDDED(跳过), FOREGROUND]
     * - 无 root 有 shell：[ROOT_MIRROR(跳过), ROOT_VIRTUAL_DISPLAY(跳过), SHELL_VIRTUAL_DISPLAY(可用), EMBEDDED(跳过), FOREGROUND]
     * - 无 root 无 shell：只剩 EMBEDDED（未实现）/ FOREGROUND（兜底）
     */
    fun plan(caps: Capabilities): List<Step> {
        val c = caps.normalized()
        val steps = ArrayList<Step>(5)
        steps += Step(
            VerificationBackend.ROOT_MIRROR,
            attemptable = false,
            reason = if (c.root) {
                "已实现为预览传输增强：ROOT_VIRTUAL_DISPLAY 打开虚拟屏后自动尝试" +
                    "（成功则 mode=ROOT_MIRROR；失败自动降级、不重开虚拟屏）"
            } else {
                "无 root，跳过"
            },
        )
        steps += Step(
            VerificationBackend.ROOT_VIRTUAL_DISPLAY,
            attemptable = c.root,
            reason = if (c.root) {
                "有 root → root 虚拟屏直出（本轮已实现）"
            } else {
                "无 root（su -c id -u 不是 0），跳过"
            },
        )
        steps += Step(
            VerificationBackend.SHELL_VIRTUAL_DISPLAY,
            attemptable = !c.root && c.shell,
            reason = when {
                c.root -> "root 通道已覆盖 shell 能力（同一个 ShellExecutor 入口），跳过"
                c.shell -> "无 root 但有 shell（Shizuku 已授权）→ shell 虚拟屏直出"
                else -> "无 root 且无 shell（Shizuku 未安装/未授权），跳过"
            },
        )
        steps += Step(
            VerificationBackend.EMBEDDED_ACTIVITY,
            attemptable = c.sdkInt >= EMBEDDED_MIN_SDK && c.embeddedHostApi,
            reason = when {
                c.sdkInt <= 0 -> "需要 Android 13+（SDK 未知），跳过"
                c.sdkInt < EMBEDDED_MIN_SDK -> "需要 Android 13+（当前 SDK=${c.sdkInt}），跳过"
                c.embeddedHostApi ->
                    "Android ${c.sdkInt}：官方跨应用嵌入 POC 可尝试（ActivityView/TaskView 反射探测通过；" +
                        "目标仍需 opt-in，失败自动降级）"
                else ->
                    "Android ${c.sdkInt} 满足 13+，但官方嵌入宿主类不可用" +
                        "（ActivityView 在 Android 12+ 已移除；TaskView 需平台签名）→ 降级前台兜底"
            },
        )
        steps += Step(
            VerificationBackend.FOREGROUND_FALLBACK,
            attemptable = false,
            reason = "最后兜底：不静默切前台，只返回明确提示让用户确认",
        )
        return steps
    }

    /** 选择：候选链里第一个可尝试的档；一个都没有 = 前台兜底。 */
    fun select(caps: Capabilities): VerificationBackend {
        val steps = plan(caps)
        return steps.firstOrNull { it.attemptable }?.backend ?: VerificationBackend.FOREGROUND_FALLBACK
    }

    /**
     * 降级：返回 [failed] 之后第一个可尝试的档；null = 已降到底（只能前台兜底）。
     * 中间不可尝试的档（未实现/无权限）自动跳过。
     */
    fun nextAfter(failed: VerificationBackend, caps: Capabilities): VerificationBackend? {
        val steps = plan(caps)
        val index = steps.indexOfFirst { it.backend == failed }
        if (index < 0) return select(caps).takeIf { it != failed }
        return steps.drop(index + 1).firstOrNull { it.attemptable }?.backend
    }

    /**
     * force 解析（debug op `verify_backend --es force ...`）：
     * root / shell / embedded / foreground（大小写不敏感，也接受枚举名）。
     * 返回 null = 未指定或非法（调用方保留真实能力）。
     */
    fun parseForce(raw: String?): VerificationBackend? {
        val value = raw?.trim()?.lowercase()?.replace('-', '_').orEmpty()
        return when (value) {
            "root", "root_virtual_display", "root_virtual", "root_mirror" ->
                VerificationBackend.ROOT_VIRTUAL_DISPLAY
            "shell", "shell_virtual_display", "shell_virtual", "shizuku" ->
                VerificationBackend.SHELL_VIRTUAL_DISPLAY
            "embedded", "embedded_activity" -> VerificationBackend.EMBEDDED_ACTIVITY
            "foreground", "foreground_fallback", "fg" -> VerificationBackend.FOREGROUND_FALLBACK
            else -> null
        }
    }

    /** force → 模拟能力快照（只改选择链，不改真实权限；用来在真机上验证降级链）。 */
    fun forcedCapabilities(force: VerificationBackend, actual: Capabilities): Capabilities = when (force) {
        VerificationBackend.ROOT_MIRROR,
        VerificationBackend.ROOT_VIRTUAL_DISPLAY ->
            Capabilities(root = true, shell = true, sdkInt = actual.sdkInt, embeddedHostApi = actual.embeddedHostApi)

        VerificationBackend.SHELL_VIRTUAL_DISPLAY ->
            Capabilities(root = false, shell = true, sdkInt = actual.sdkInt, embeddedHostApi = actual.embeddedHostApi)

        VerificationBackend.EMBEDDED_ACTIVITY ->
            Capabilities(
                root = false,
                shell = false,
                sdkInt = maxOf(actual.sdkInt, EMBEDDED_MIN_SDK),
                // force=embedded 用"假装宿主 API 可用"来验证 POC 尝试与降级链，
                // 但真实权限不被伪造（真机上该失败还是会失败，这正是要看的证据）。
                embeddedHostApi = true,
            )

        VerificationBackend.FOREGROUND_FALLBACK ->
            Capabilities(root = false, shell = false, sdkInt = actual.sdkInt, embeddedHostApi = false)
    }.normalized()

    /** 应用 force 后的生效能力（force=null 时就是真实能力）。 */
    fun applyForce(actual: Capabilities, force: VerificationBackend?): Capabilities =
        if (force == null) actual.normalized() else forcedCapabilities(force, actual)

    // ────────────────────────────────────────────────────────────────────
    // 运行时方向判定（纯文本解析：dumpsys activity activities）
    // ────────────────────────────────────────────────────────────────────

    private val ORIENTATION_LANDSCAPE_PATTERNS = listOf(
        "SCREEN_ORIENTATION_LANDSCAPE",
        "SCREEN_ORIENTATION_SENSOR_LANDSCAPE",
        "SCREEN_ORIENTATION_REVERSE_LANDSCAPE",
        "SCREEN_ORIENTATION_USER_LANDSCAPE",
    )
    private val ORIENTATION_PORTRAIT_PATTERNS = listOf(
        "SCREEN_ORIENTATION_PORTRAIT",
        "SCREEN_ORIENTATION_SENSOR_PORTRAIT",
        "SCREEN_ORIENTATION_REVERSE_PORTRAIT",
        "SCREEN_ORIENTATION_USER_PORTRAIT",
    )

    /** 配置串里的方向 token（真机形如 `... long land finger qwerty ...` / `... port ...`）。 */
    private val CONFIG_ORIENTATION_TOKEN = Regex("""\b(land|port)\b""")

    /**
     * 从 `dumpsys activity activities` 判断目标包在指定虚拟屏上是否横屏。
     *
     * 只认 ActivityRecord 段内的可靠信号：`requestedOrientation=SCREEN_ORIENTATION_*` 或
     * `mLastReportedConfiguration={... land/port ...}`；同一包有多个记录时优先 `displayId=<虚拟屏>`。
     * 返回 null = 文本里没有可用信号（调用方按竖屏继续，不猜）。
     */
    fun parseLandscapeFromDumpsys(dump: String, packageName: String, displayId: Int): Boolean? {
        if (dump.isBlank() || packageName.isBlank()) return null
        val blocks = splitActivityRecordBlocks(dump)
        if (blocks.isEmpty()) return null
        val matching = blocks.filter { it.contains(packageName) }
        if (matching.isEmpty()) return null
        val onTargetDisplay = matching.filter { displayIdMatches(it, displayId) }
        val ordered = if (onTargetDisplay.isNotEmpty()) onTargetDisplay else matching
        for (block in ordered) {
            orientationHint(block)?.let { return it }
        }
        return null
    }

    private fun splitActivityRecordBlocks(dump: String): List<String> {
        val blocks = ArrayList<String>()
        val current = StringBuilder()
        for (line in dump.lineSequence()) {
            if (line.contains("ActivityRecord{")) {
                if (current.isNotEmpty()) blocks += current.toString()
                current.setLength(0)
            }
            current.appendLine(line)
        }
        if (current.isNotEmpty()) blocks += current.toString()
        return blocks
    }

    private fun displayIdMatches(block: String, displayId: Int): Boolean {
        if (displayId < 0) return false
        return Regex("""(?:mDisplayId|displayId)\s*=\s*$displayId\b""").containsMatchIn(block)
    }

    private fun orientationHint(block: String): Boolean? {
        if (ORIENTATION_LANDSCAPE_PATTERNS.any { block.contains(it) }) return true
        if (ORIENTATION_PORTRAIT_PATTERNS.any { block.contains(it) }) return false
        // 一个 ActivityRecord 可能打印多段配置：只认最后一段的 land/port token
        val lastToken = CONFIG_ORIENTATION_TOKEN.findAll(block).lastOrNull()?.value ?: return null
        return lastToken == "land"
    }
}
