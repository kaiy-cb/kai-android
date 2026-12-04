package com.mobileagent.execution

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * **官方跨应用 Activity 嵌入 POC（EMBEDDED_ACTIVITY）** —— 2026-10-30 第二轮。
 *
 * 背景（task-10 真机 probe 证据）：虚拟屏无法被系统级抓屏/录屏工具抓取
 * （`screencap -d <虚拟屏 id>` → Status -2；`screenrecord --display-id` → Invalid physical
 * display ID；`dumpsys SurfaceFlinger --display-id` 只有物理屏）→ ROOT_MIRROR 的 shell 方案
 * 被设备否掉。于是验证"无 root 时用 Android 官方跨应用嵌入，把目标 Activity 直接嵌进 KAI
 * 自己的窗口"这条路。
 *
 * 可行性结论（基于 AOSP / 官方文档核实，报告里有出处）：
 * 1. Android 13+ 的官方"跨应用 Activity 嵌入"对普通 App 的入口是 WindowManager 分屏规则
 *    （SplitPairRule/ActivityFilter）+ 目标 App 显式 opt-in（`android:allowUntrustedActivityEmbedding`
 *    或 `android:knownActivityEmbeddingCerts`），它是**系统任务窗口分屏**，不是聊天卡里的 ViewGroup；
 * 2. 能嵌进 ViewGroup 的历史 API 是 `android.app.ActivityView`（Android 10，@SystemApi）；
 *    Android 12 起它被 `android.app.TaskView` 取代，两者都是隐藏/平台签名 API
 *    （TaskView 需要 `MANAGE_ACTIVITY_TASKS`，signature|privileged，普通 App 拿不到）；
 * 3. 所以本 POC 用**反射**依次尝试 ActivityView → TaskView，把失败原因分类上报；失败时由
 *    自适应通道自动降级（→ 前台提示），绝不静默切前台、不崩溃、不挂死。
 *
 * 设计约束：
 * - 纯决策部分（状态机 / 错误分类 / 包名校验 / 可用性判定 / debug 参数解析）在
 *   [EmbeddedActivityLogic]，不依赖 Android 运行时 → JVM 单测覆盖；
 * - 所有失败路径都有超时与清理（ready 回调 3 秒上限、视图/浮层/release 统一清理）；
 * - 同一时刻只允许一个嵌入窗口，换目标先停旧的（与虚拟屏语义一致）。
 */
object EmbeddedActivityLogic {

    /** 官方跨应用嵌入最低版本：Android 13（API 33）。 */
    const val MIN_SDK = 33

    /** 等宿主类 `onActivityViewReady/onTaskViewReady` 回调的上限。 */
    const val READY_TIMEOUT_MS = 3_000L

    /** 包名长度上限（拼进 Intent / 日志前做白名单校验）。 */
    const val MAX_PACKAGE_LENGTH = 200

    private val PACKAGE_REGEX = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$""")

    enum class Phase { IDLE, AWAITING_READY, RUNNING, STOPPED, FAILED }

    enum class Action { START, READY, STOP, FAILED }

    /** POC 失败分类（既给工具/诊断看，也决定自适应通道怎么降级）。 */
    enum class Error {
        NONE,
        NOT_SUPPORTED_SDK,
        HOST_CLASS_MISSING,
        HIDDEN_API_DENIED,
        PERMISSION_DENIED,
        TARGET_NOT_EMBEDDABLE,
        NO_OVERLAY_PERMISSION,
        CONTAINER_NOT_ATTACHED,
        NO_LAUNCH_INTENT,
        INVALID_PACKAGE,
        ALREADY_RUNNING,
        CALLBACK_TIMEOUT,
        EMBEDDING_REJECTED,
        UNKNOWN,
    }

    /** 宿主 API 可用性判定（probe 用）。 */
    enum class Availability { AVAILABLE, SDK_TOO_LOW, HOST_CLASS_MISSING }

    /** debug op `embedded_test --es action start|stop|stats`。 */
    enum class DebugAction { START, STOP, STATS, INVALID }

    /** 会话状态机（纯数据 + reduce，JVM 单测锁住非法迁移）。 */
    data class SessionState(
        val phase: Phase = Phase.IDLE,
        val error: Error = Error.NONE,
    ) {
        fun reduce(action: Action, newError: Error = Error.NONE): SessionState = when (action) {
            Action.START -> when (phase) {
                Phase.IDLE, Phase.STOPPED, Phase.FAILED ->
                    SessionState(Phase.AWAITING_READY, Error.NONE)
                else -> copy(error = Error.ALREADY_RUNNING)
            }

            Action.READY ->
                if (phase == Phase.AWAITING_READY) SessionState(Phase.RUNNING, Error.NONE) else this

            Action.STOP ->
                if (phase == Phase.IDLE || phase == Phase.STOPPED) this
                else SessionState(Phase.STOPPED, Error.NONE)

            Action.FAILED -> SessionState(
                Phase.FAILED,
                if (newError == Error.NONE) Error.UNKNOWN else newError,
            )
        }
    }

    fun availability(sdkInt: Int, activityViewPresent: Boolean, taskViewPresent: Boolean): Availability = when {
        sdkInt < MIN_SDK -> Availability.SDK_TOO_LOW
        activityViewPresent || taskViewPresent -> Availability.AVAILABLE
        else -> Availability.HOST_CLASS_MISSING
    }

    fun isValidPackageName(raw: String): Boolean {
        val value = raw.trim()
        return value.isNotEmpty() && value.length <= MAX_PACKAGE_LENGTH && PACKAGE_REGEX.matches(value)
    }

    fun parseDebugAction(raw: String?): DebugAction = when (raw?.trim()?.lowercase()) {
        null, "", "stats" -> DebugAction.STATS
        "start" -> DebugAction.START
        "stop" -> DebugAction.STOP
        else -> DebugAction.INVALID
    }

    /** 状态是否"占着窗口"（start 时若为此状态先自动停止旧会话）。 */
    fun isActive(phase: Phase): Boolean =
        phase == Phase.AWAITING_READY || phase == Phase.RUNNING

    /** 文本 → 错误分类（反射/系统异常消息五花八门，统一归到 POC 的档位）。 */
    fun classifyFailureText(text: String?): Error {
        val t = text.orEmpty().lowercase()
        if (t.isBlank()) return Error.UNKNOWN
        return when {
            t.contains("permission denial") || t.contains("requires android.permission") ||
                t.contains("manage_activity_tasks") -> Error.PERMISSION_DENIED

            t.contains("allowuntrusted") || t.contains("allow_untrusted") ||
                t.contains("allowembedded") || t.contains("not allowed to embed") ||
                t.contains("does not allow embedding") || t.contains("doesn't allow embedding") ->
                Error.TARGET_NOT_EMBEDDABLE

            t.contains("hidden api") || t.contains("accessing hidden") ||
                t.contains("no such method") || t.contains("no such field") ||
                t.contains("illegalaccess") || t.contains("not accessible") ->
                Error.HIDDEN_API_DENIED

            t.contains("not attached to a window") || t.contains("window token") ->
                Error.CONTAINER_NOT_ATTACHED

            t.contains("timeout") || t.contains("timed out") -> Error.CALLBACK_TIMEOUT
            t.contains("no launch intent") -> Error.NO_LAUNCH_INTENT
            t.contains("invalid package") || t.contains("包名不合法") -> Error.INVALID_PACKAGE
            t.contains("already running") -> Error.ALREADY_RUNNING
            t.contains("embedding rejected") || t.contains("embed rejected") -> Error.EMBEDDING_REJECTED
            else -> Error.UNKNOWN
        }
    }

    /** 异常 → 错误分类（驱动降级；InvocationTargetException 取真实 cause）。 */
    fun classify(t: Throwable): Error {
        var cur: Throwable? = t
        var guard = 0
        while (cur != null && guard++ < 5) {
            if (cur is InvocationTargetException) {
                cur = cur.targetException ?: cur.cause
                continue
            }
            break
        }
        val real = cur ?: t
        val message = (real.message ?: "").lowercase()
        return when {
            // SecurityException 两种来源要分开：权限拒绝 vs 目标 App 不允许嵌入
            real is SecurityException -> if (message.contains("embed")) {
                Error.TARGET_NOT_EMBEDDABLE
            } else {
                Error.PERMISSION_DENIED
            }
            real is NoSuchMethodException || real is IllegalAccessException ||
                real is NoClassDefFoundError || real is ClassNotFoundException ||
                real is NoSuchFieldException -> Error.HIDDEN_API_DENIED
            real is IllegalStateException && message.contains("not attached") ->
                Error.CONTAINER_NOT_ATTACHED
            else -> classifyFailureText(real.javaClass.simpleName + " " + message)
        }
    }

    fun errorLabel(error: Error): String = when (error) {
        Error.NONE -> "无错误"
        Error.NOT_SUPPORTED_SDK -> "系统版本不支持（需要 Android 13+）"
        Error.HOST_CLASS_MISSING -> "官方宿主类不存在（ActivityView 在 Android 12+ 已移除；TaskView 为平台签名 API）"
        Error.HIDDEN_API_DENIED -> "宿主类存在，但成员被隐藏 API 限制（普通 App 不可访问）"
        Error.PERMISSION_DENIED -> "缺少系统权限（MANAGE_ACTIVITY_TASKS 为 signature|privileged，普通 App 拿不到）"
        Error.TARGET_NOT_EMBEDDABLE ->
            "目标 Activity 不允许被嵌入（需 allowUntrustedActivityEmbedding / knownActivityEmbeddingCerts）"
        Error.NO_OVERLAY_PERMISSION -> "没有「显示在其他应用上层」权限，无法创建 POC 浮层容器"
        Error.CONTAINER_NOT_ATTACHED -> "容器尚未挂到窗口上"
        Error.NO_LAUNCH_INTENT -> "找不到可启动的 Activity（目标没有 LAUNCHER，或需要显式 component）"
        Error.INVALID_PACKAGE -> "包名不合法"
        Error.ALREADY_RUNNING -> "已有嵌入窗口在运行（先 stop 再换目标）"
        Error.CALLBACK_TIMEOUT -> "宿主类 3 秒内没有 ready 回调（窗口/权限拒绝）"
        Error.EMBEDDING_REJECTED -> "系统拒绝嵌入（安全模型/窗口类型限制）"
        Error.UNKNOWN -> "未知错误（见错误详情）"
    }
}

object EmbeddedActivityHost {

    private const val TAG = "KAI_EMBED_POC"
    private const val CLASS_ACTIVITY_VIEW = "android.app.ActivityView"
    private const val CLASS_TASK_VIEW = "android.app.TaskView"
    private const val PERMISSION_MANAGE_ACTIVITY_TASKS = "android.permission.MANAGE_ACTIVITY_TASKS"
    private const val OVERLAY_HEIGHT_FRACTION = 0.55f
    private const val OVERLAY_BACKGROUND = "#E6000000"

    /** probe：宿主类/权限/可用性快照（DebugRunner 与诊断用）。 */
    data class ProbeReport(
        val sdkInt: Int,
        val activityViewPresent: Boolean,
        val taskViewPresent: Boolean,
        val manageActivityTasksGranted: Boolean,
        val availability: EmbeddedActivityLogic.Availability,
        val memberAccessDetail: String,
    ) {
        fun toText(): String = buildString {
            appendLine("SDK=$sdkInt")
            appendLine("ActivityView 类存在=$activityViewPresent")
            appendLine("TaskView 类存在=$taskViewPresent")
            appendLine(
                "MANAGE_ACTIVITY_TASKS 授予=$manageActivityTasksGranted" +
                    "（signature|privileged；普通 App 预期 false）",
            )
            appendLine("可用性=${availability.name}")
            appendLine("成员访问探测：$memberAccessDetail")
        }
    }

    /** start 结果：ok=false 时 error/message 直接给工具层/自适应通道做降级与解释。 */
    data class StartResult(
        val ok: Boolean,
        val error: EmbeddedActivityLogic.Error,
        val message: String,
        val hostClass: String? = null,
    )

    // ── 进程内状态（读侧 volatile，写侧主线程）───────────────────────────────
    @Volatile private var state = EmbeddedActivityLogic.SessionState()
    @Volatile private var errorDetail: String = ""
    @Volatile private var lastCallbackEvent: String = ""
    @Volatile private var hostClassUsed: String? = null
    @Volatile private var targetPackage: String = ""
    @Volatile private var targetComponent: String? = null
    @Volatile private var startedAt = 0L
    @Volatile private var ownerConversationId = 0L
    @Volatile private var lastStopReason: String = ""
    @Volatile private var currentActivity: WeakReference<Activity>? = null
    @Volatile private var callbacksInstalled = false

    // 主线程对象
    private var embeddedView: View? = null
    private var pendingReady: CompletableDeferred<Boolean>? = null
    private var overlayWindowView: FrameLayout? = null

    fun parseDebugAction(raw: String?): EmbeddedActivityLogic.DebugAction =
        EmbeddedActivityLogic.parseDebugAction(raw)

    fun isActive(): Boolean = EmbeddedActivityLogic.isActive(state.phase)

    fun isRunning(): Boolean = state.phase == EmbeddedActivityLogic.Phase.RUNNING

    /**
     * 反射探测：宿主类是否存在 + 成员访问是否被隐藏 API 限制 + 权限是否授予。
     * 不创建窗口、不改状态，可任意线程调用。
     */
    fun probe(context: Context? = null): ProbeReport {
        val sdk = Build.VERSION.SDK_INT
        val activityView = classPresent(CLASS_ACTIVITY_VIEW)
        val taskView = classPresent(CLASS_TASK_VIEW)
        val availability = EmbeddedActivityLogic.availability(sdk, activityView, taskView)
        val granted = context?.let {
            runCatching {
                it.checkSelfPermission(PERMISSION_MANAGE_ACTIVITY_TASKS) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        } ?: false
        val memberDetail = when {
            sdk < EmbeddedActivityLogic.MIN_SDK -> "SDK=$sdk < 33：官方跨应用嵌入不可用"
            activityView -> probeMembers(CLASS_ACTIVITY_VIEW)
            taskView -> probeMembers(CLASS_TASK_VIEW)
            else -> "ActivityView / TaskView 均不在框架中（ActivityView 自 Android 12 起被移除）"
        }
        return ProbeReport(sdk, activityView, taskView, granted, availability, memberDetail)
    }

    /** 目标 App 的"允许嵌入"静态线索（隐藏字段不可读时如实说明，不编造结论）。 */
    fun targetEmbeddingHint(context: Context, packageName: String, component: String? = null): String {
        val pkg = packageName.trim()
        if (!EmbeddedActivityLogic.isValidPackageName(pkg)) return "包名不合法，无法检查"
        val pm = context.packageManager
        val componentName: ComponentName? = if (!component.isNullOrBlank()) {
            ComponentName.unflattenFromString(component)
        } else {
            pm.getLaunchIntentForPackage(pkg)?.component
        }
        if (componentName == null) return "找不到启动 Activity（没有 LAUNCHER），请用 --es component 显式指定"
        val info = runCatching { pm.getActivityInfo(componentName, 0) }.getOrNull()
            ?: return "读取 ActivityInfo 失败（${componentName.flattenToShortString()}）"
        val hints = listOf("allowUntrustedActivityEmbedding", "knownActivityEmbeddingCerts").mapNotNull { field ->
            runCatching { "$field=" + info.javaClass.getField(field).get(info) }.getOrNull()
        }
        return if (hints.isEmpty()) {
            "无法通过公开 API 判定目标是否 opt-in（allowUntrustedActivityEmbedding 是隐藏字段；" +
                "默认值 false → 普通第三方 App 默认不允许被嵌入）"
        } else {
            hints.joinToString("；")
        }
    }

    /**
     * 启动官方跨应用嵌入（任意线程调用，内部切主线程）。
     *
     * @param container 可选：由 UI 提供的 ViewGroup（未来聊天卡用）；null 时 POC 自建浮层窗口容器。
     * @param onStatus 可选状态回调（主线程）：进入 AWAITING_READY 时 result=null；结束（RUNNING/FAILED）时带结果。
     *   供 UI/调试层刷新状态；回调异常被吞掉，不影响 POC 主流程。
     * @return 成功 = 宿主类已 ready 且 startActivity 已下发（画面是否真的画出需肉眼/后续验证）。
     *   失败 = error 分类 + 可读 message（调用方据此降级，不静默切前台）。
     */
    suspend fun start(
        context: Context,
        container: ViewGroup? = null,
        packageName: String,
        component: String? = null,
        onStatus: ((EmbeddedActivityLogic.Phase, StartResult?) -> Unit)? = null,
    ): StartResult = withContext(Dispatchers.Main.immediate) {
        notifyStatus(onStatus, EmbeddedActivityLogic.Phase.AWAITING_READY, null)
        val result = startInternal(context, container, packageName, component)
        notifyStatus(
            onStatus,
            if (result.ok) EmbeddedActivityLogic.Phase.RUNNING else EmbeddedActivityLogic.Phase.FAILED,
            result,
        )
        result
    }

    private fun notifyStatus(
        onStatus: ((EmbeddedActivityLogic.Phase, StartResult?) -> Unit)?,
        phase: EmbeddedActivityLogic.Phase,
        result: StartResult?,
    ) {
        runCatching { onStatus?.invoke(phase, result) }
    }

    private suspend fun startInternal(
        context: Context,
        container: ViewGroup?,
        packageName: String,
        component: String?,
    ): StartResult = withContext(Dispatchers.Main.immediate) {
        val appContext = context.applicationContext
        ensureActivityTracker(appContext)
        val pkg = packageName.trim()
        if (!EmbeddedActivityLogic.isValidPackageName(pkg)) {
            return@withContext fail(
                EmbeddedActivityLogic.Error.INVALID_PACKAGE,
                "包名不合法：$pkg（应为 com.example.app 形式）",
            )
        }
        if (Build.VERSION.SDK_INT < EmbeddedActivityLogic.MIN_SDK) {
            return@withContext fail(
                EmbeddedActivityLogic.Error.NOT_SUPPORTED_SDK,
                "官方跨应用嵌入需要 Android 13+（本机 SDK=${Build.VERSION.SDK_INT}）",
            )
        }
        // 换目标先停旧窗口（与虚拟屏 open 换目标的语义一致）
        if (isActive()) stopInternal("换目标前停止旧的嵌入窗口")
        val report = probe(appContext)
        if (report.availability != EmbeddedActivityLogic.Availability.AVAILABLE) {
            return@withContext fail(
                EmbeddedActivityLogic.Error.HOST_CLASS_MISSING,
                EmbeddedActivityLogic.errorLabel(EmbeddedActivityLogic.Error.HOST_CLASS_MISSING) +
                    "；" + report.memberAccessDetail,
            )
        }
        val intent = resolveLaunchIntent(appContext, pkg, component) ?: return@withContext fail(
            EmbeddedActivityLogic.Error.NO_LAUNCH_INTENT,
            "找不到可启动的 Activity：$pkg" +
                if (component.isNullOrBlank()) "（没有 LAUNCHER Activity，试试显式 component）" else "（component=$component）",
        )
        // 先做"宿主类实例化"预检：普通 App 在隐藏 API 限制下会在这里就失败。
        // 预检放在创建浮层容器之前 → 失败时不会闪一下黑窗口，也不会留残留窗口。
        val preflightViews = ArrayList<Pair<String, View>>()
        val preflightDetails = ArrayList<String>()
        var lastError = EmbeddedActivityLogic.Error.UNKNOWN
        for (className in hostCandidates(report)) {
            val cls = runCatching { Class.forName(className) }.getOrNull()
            if (cls == null) {
                preflightDetails += "$className：Class.forName 失败（类不存在/被移除）"
                lastError = EmbeddedActivityLogic.Error.HOST_CLASS_MISSING
                continue
            }
            val view = try {
                instantiateView(cls, appContext)
            } catch (t: Throwable) {
                val error = EmbeddedActivityLogic.classify(t)
                lastError = error
                preflightDetails += "$className：实例化失败：" + describe(t) +
                    " → " + EmbeddedActivityLogic.errorLabel(error)
                continue
            }
            preflightViews += className to view
        }
        if (preflightViews.isEmpty()) {
            state = state.reduce(EmbeddedActivityLogic.Action.FAILED, lastError)
            errorDetail = preflightDetails.joinToString(" | ")
            Log.w(TAG, "官方嵌入不可用（预检失败）：$errorDetail")
            return@withContext StartResult(
                ok = false,
                error = lastError,
                message = "官方跨应用嵌入不可用：" + EmbeddedActivityLogic.errorLabel(lastError) +
                    "\n预检记录：" + preflightDetails.joinToString(" | "),
            )
        }
        val resolvedContainer = container ?: resolveOverlayContainer(appContext)
        if (resolvedContainer == null) {
            preflightViews.forEach { (_, view) -> releaseView(view) }
            return@withContext fail(
                EmbeddedActivityLogic.Error.NO_OVERLAY_PERMISSION,
                EmbeddedActivityLogic.errorLabel(EmbeddedActivityLogic.Error.NO_OVERLAY_PERMISSION) +
                    "（POC 用浮层窗口做容器；请先授予 KAI「显示在其他应用上层」权限，或由 UI 传入 container）",
            )
        }
        if (!resolvedContainer.isAttachedToWindow) {
            preflightViews.forEach { (_, view) -> releaseView(view) }
            return@withContext fail(
                EmbeddedActivityLogic.Error.CONTAINER_NOT_ATTACHED,
                "容器还没有挂到窗口上（POC 浮层 addView 失败）",
            )
        }
        state = state.reduce(EmbeddedActivityLogic.Action.START)
        val attemptDetails = ArrayList(preflightDetails)
        for ((className, view) in preflightViews) {
            val (error, detail) = prepareAndStart(resolvedContainer, className, view, intent)
            attemptDetails += "$className：$detail"
            if (error == null) {
                hostClassUsed = className
                targetPackage = pkg
                targetComponent = component
                startedAt = System.currentTimeMillis()
                ownerConversationId = com.mobileagent.tools.RunContextHolder.conversationId ?: 0L
                errorDetail = ""
                state = state.reduce(EmbeddedActivityLogic.Action.READY)
                Log.i(TAG, "官方嵌入窗口已启动：class=$className pkg=$pkg（POC 浮层容器）")
                return@withContext StartResult(
                    ok = true,
                    error = EmbeddedActivityLogic.Error.NONE,
                    message = "官方跨应用嵌入已启动（POC）：宿主类=$className，目标=$pkg；" +
                        "窗口是 KAI 进程内的浮层容器（没有切换前台）。",
                    hostClass = className,
                )
            }
            lastError = error
            errorDetail = detail
            cleanupEmbeddedView()
        }
        // 兜底：按文本再分类一次（反射异常 message 可能只在 attemptDetails 里更清楚）
        if (lastError == EmbeddedActivityLogic.Error.UNKNOWN) {
            lastError = EmbeddedActivityLogic.classifyFailureText(attemptDetails.joinToString(" | "))
        }
        state = state.reduce(EmbeddedActivityLogic.Action.FAILED, lastError)
        errorDetail = attemptDetails.joinToString(" | ")
        cleanupAll()
        Log.w(TAG, "官方嵌入失败（$lastError）：$errorDetail")
        StartResult(
            ok = false,
            error = lastError,
            message = "官方跨应用嵌入失败：" + EmbeddedActivityLogic.errorLabel(lastError) +
                "\n尝试记录：" + attemptDetails.joinToString(" | "),
        )
    }

    /** 停止嵌入窗口（幂等；清理视图/浮层/release）。 */
    suspend fun stop(reason: String = "手动停止"): String = withContext(Dispatchers.Main.immediate) {
        if (state.phase == EmbeddedActivityLogic.Phase.IDLE ||
            state.phase == EmbeddedActivityLogic.Phase.STOPPED
        ) {
            return@withContext "当前没有正在运行的嵌入窗口（phase=${state.phase.name}）"
        }
        stopInternal(reason)
    }

    /** 多会话收尾：只停本会话的嵌入窗口。owner=0（未知）时保持旧行为（停）。 */
    suspend fun stopIfOwnedBy(conversationId: Long, reason: String = "会话收尾"): Boolean =
        withContext(Dispatchers.Main.immediate) {
            if (!isActive()) return@withContext false
            if (ownerConversationId != 0L && ownerConversationId != conversationId) return@withContext false
            stopInternal(reason)
            true
        }

    /** 诊断快照（DebugRunner `embedded_test --es action stats` / VerificationBackend.diagnostics）。 */
    fun diagnostics(context: Context? = null): String {
        val report = probe(context)
        val now = System.currentTimeMillis()
        return buildString {
            appendLine("== 官方跨应用嵌入 POC（EMBEDDED_ACTIVITY）==")
            appendLine("状态：phase=${state.phase.name} error=${state.error.name}")
            append(report.toText())
            if (targetPackage.isNotBlank()) {
                appendLine("目标：$targetPackage" + (targetComponent?.let { "（$it）" } ?: ""))
            }
            hostClassUsed?.let { appendLine("使用宿主类=$it") }
            if (startedAt > 0 && isActive()) {
                appendLine("已运行：${(now - startedAt) / 1000} 秒")
            }
            if (lastCallbackEvent.isNotBlank()) appendLine("最近回调：$lastCallbackEvent")
            if (errorDetail.isNotBlank()) appendLine("错误详情：$errorDetail")
            if (lastStopReason.isNotBlank()) appendLine("最近停止原因：$lastStopReason")
            appendLine(
                "结论：" + when {
                    report.availability != EmbeddedActivityLogic.Availability.AVAILABLE ->
                        "本机不存在可用的官方宿主类（POC 预期失败 → 自适应通道降级前台提示）"
                    state.phase == EmbeddedActivityLogic.Phase.RUNNING ->
                        "嵌入窗口已启动（POC）；是否有真实画面需肉眼确认"
                    state.error == EmbeddedActivityLogic.Error.PERMISSION_DENIED ||
                        state.error == EmbeddedActivityLogic.Error.HIDDEN_API_DENIED ->
                        "宿主类存在，但普通 App 无访问权限（平台签名限制；POC 结论：不可用）"
                    else -> "未运行（可执行 embedded_test start 验证）"
                },
            )
            appendLine(
                "前置条件：① SDK≥33 ② 宿主类可被反射访问（ActivityView 于 Android 12 移除；" +
                    "TaskView 为 @SystemApi 且需 MANAGE_ACTIVITY_TASKS=signature|privileged）",
            )
            appendLine(
                "          ③ 目标 Activity 需 allowUntrustedActivityEmbedding 或 " +
                    "knownActivityEmbeddingCerts 含 KAI 证书（默认 false）④ resizeableActivity=true",
            )
        }.trimEnd()
    }

    // ────────────────────────────────────────────────────────────────────
    // 内部实现
    // ────────────────────────────────────────────────────────────────────

    private fun hostCandidates(report: ProbeReport): List<String> = buildList {
        if (report.activityViewPresent) add(CLASS_ACTIVITY_VIEW)
        if (report.taskViewPresent) add(CLASS_TASK_VIEW)
    }

    private fun fail(error: EmbeddedActivityLogic.Error, message: String): StartResult {
        state = state.reduce(EmbeddedActivityLogic.Action.FAILED, error)
        errorDetail = message
        return StartResult(false, error, message)
    }

    private fun stopInternal(reason: String): String {
        val was = state.phase
        cleanupAll()
        state = state.reduce(EmbeddedActivityLogic.Action.STOP)
        errorDetail = ""
        lastCallbackEvent = ""
        hostClassUsed = null
        startedAt = 0L
        lastStopReason = reason
        Log.i(TAG, "嵌入窗口已停止：$reason（原状态=${was.name}）")
        return "嵌入窗口已停止（$reason；原状态=${was.name}）"
    }

    /** 只清理嵌入的 View（换宿主类失败时用，浮层容器保留）。 */
    private fun cleanupEmbeddedView() {
        pendingReady = null
        val view = embeddedView
        embeddedView = null
        if (view != null) {
            runCatching { (view.parent as? ViewGroup)?.removeView(view) }
            releaseView(view)
        }
    }

    /** 清理嵌入 View + 自建浮层窗口（stop / 整体失败时用）。 */
    private fun cleanupAll() {
        cleanupEmbeddedView()
        overlayWindowView?.let { overlay ->
            runCatching {
                val wm = overlay.context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                wm?.removeView(overlay)
            }
        }
        overlayWindowView = null
    }

    private fun releaseView(view: View) {
        runCatching {
            val method = view.javaClass.methods.firstOrNull {
                it.name == "release" && it.parameterTypes.isEmpty()
            }
            method?.invoke(view)
        }
    }

    private fun resolveLaunchIntent(context: Context, packageName: String, component: String?): Intent? {
        if (!component.isNullOrBlank()) {
            val cn = ComponentName.unflattenFromString(component) ?: return null
            return Intent().apply { this.component = cn }
        }
        return runCatching { context.packageManager.getLaunchIntentForPackage(packageName) }.getOrNull()
    }

    /**
     * POC 容器：KAI 自己的**系统浮层窗口**（TYPE_APPLICATION_OVERLAY，与灵动岛同一套权限）。
     * 好处：不需要 UI 改代码、不需要前台 Activity；目标画面浮在 KAI 聊天界面上方。
     * 需要「显示在其他应用上层」权限；没有权限 → 返回 null（由上层降级）。
     */
    private fun resolveOverlayContainer(context: Context): FrameLayout? {
        if (!Settings.canDrawOverlays(context)) return null
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return null
        val metrics = context.resources.displayMetrics
        val width = metrics.widthPixels
        val height = (metrics.heightPixels * OVERLAY_HEIGHT_FRACTION).toInt().coerceAtLeast(320)
        val container = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor(OVERLAY_BACKGROUND))
            addView(
                TextView(context).apply {
                    text = "KAI 官方嵌入 POC（目标画面在下方）"
                    setTextColor(Color.WHITE)
                    textSize = 12f
                },
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START,
                ).apply { setMargins(16, 8, 16, 8) },
            )
        }
        val params = WindowManager.LayoutParams(
            if (width > 0) width else WindowManager.LayoutParams.MATCH_PARENT,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.BOTTOM }
        val added = runCatching { wm.addView(container, params); true }.getOrDefault(false)
        if (!added) return null
        overlayWindowView = container
        return container
    }

    /**
     * 准备单个宿主类并尝试启动（实例化已在预检阶段做过）：
     * setCallback(StateCallback 动态代理) → addView → 等 ready（3 秒超时）→ startActivity。
     *
     * @return Pair(错误分类；null=成功, 人读详情)
     */
    private suspend fun prepareAndStart(
        container: ViewGroup,
        className: String,
        view: View,
        intent: Intent,
    ): Pair<EmbeddedActivityLogic.Error?, String> {
        val cls = runCatching { Class.forName(className) }.getOrNull()
            ?: return EmbeddedActivityLogic.Error.HOST_CLASS_MISSING to "Class.forName 失败（类不存在/被移除）"
        embeddedView = view
        val callbackError = runCatching {
            val callbackClass = cls.declaredClasses.firstOrNull { it.simpleName == "StateCallback" }
                ?: throw NoSuchMethodException("StateCallback 接口不可见（隐藏 API 限制）")
            val proxy = Proxy.newProxyInstance(
                cls.classLoader,
                arrayOf(callbackClass),
                InvocationHandler { _, method, _ ->
                    onHostCallback(method.name)
                    defaultReturn(method)
                },
            )
            val setCallback = cls.methods.firstOrNull {
                it.name == "setCallback" && it.parameterTypes.size == 1
            } ?: throw NoSuchMethodException("setCallback 不可见（隐藏 API 限制）")
            setCallback.invoke(view, proxy)
        }.exceptionOrNull()
        if (callbackError != null) {
            val error = EmbeddedActivityLogic.classify(callbackError)
            cleanupEmbeddedView()
            return error to ("setCallback 失败：" + describe(callbackError) +
                " → " + EmbeddedActivityLogic.errorLabel(error))
        }
        val addError = runCatching {
            view.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            container.addView(view)
        }.exceptionOrNull()
        if (addError != null) {
            cleanupEmbeddedView()
            return EmbeddedActivityLogic.classify(addError) to ("addView 失败：" + describe(addError))
        }
        pendingReady = CompletableDeferred()
        val ready = withTimeoutOrNull(EmbeddedActivityLogic.READY_TIMEOUT_MS) {
            pendingReady?.await() ?: false
        } ?: false
        pendingReady = null
        if (!ready) {
            cleanupEmbeddedView()
            return EmbeddedActivityLogic.Error.CALLBACK_TIMEOUT to
                ("${EmbeddedActivityLogic.READY_TIMEOUT_MS}ms 内没有收到 ready 回调（窗口/权限拒绝）")
        }
        val startError = invokeStartActivity(view, intent)
        if (startError != null) {
            val error = EmbeddedActivityLogic.classify(startError)
            cleanupEmbeddedView()
            return error to ("startActivity 失败：" + describe(startError) +
                " → " + EmbeddedActivityLogic.errorLabel(error))
        }
        return null to "ready + startActivity 均已成功"
    }

    /** 反射实例化：优先 (Context)，其次 (Context, AttributeSet)=null。 */
    private fun instantiateView(cls: Class<*>, context: Context): View {
        val constructors = cls.constructors
        if (constructors.isEmpty()) throw NoSuchMethodException("没有可见构造函数（隐藏 API 限制）")
        val oneArg = constructors.firstOrNull {
            it.parameterTypes.size == 1 && it.parameterTypes[0].isAssignableFrom(context.javaClass)
        }
        if (oneArg != null) {
            return oneArg.newInstance(context) as? View
                ?: throw IllegalStateException("嵌入对象不是 View")
        }
        val twoArg = constructors.firstOrNull {
            it.parameterTypes.size == 2 && it.parameterTypes[0].isAssignableFrom(context.javaClass)
        } ?: throw NoSuchMethodException("没有 (Context[, AttributeSet]) 构造函数（隐藏 API 限制）")
        return twoArg.newInstance(context, null) as? View
            ?: throw IllegalStateException("嵌入对象不是 View")
    }

    private fun invokeStartActivity(view: View, intent: Intent): Throwable? {
        val methods = view.javaClass.methods.filter {
            it.name == "startActivity" &&
                it.parameterTypes.isNotEmpty() &&
                it.parameterTypes[0].isAssignableFrom(Intent::class.java)
        }
        val method = methods.minByOrNull { it.parameterTypes.size }
            ?: return NoSuchMethodException("startActivity(Intent) 不可见（隐藏 API 限制）")
        val args = arrayOfNulls<Any?>(method.parameterTypes.size)
        args[0] = intent
        return runCatching { method.invoke(view, *args) }.exceptionOrNull()
    }

    private fun onHostCallback(methodName: String) {
        lastCallbackEvent = methodName + "@" + System.currentTimeMillis()
        when {
            methodName.endsWith("Ready") -> pendingReady?.complete(true)
            methodName.contains("Destroyed") -> pendingReady?.complete(false)
        }
    }

    private fun defaultReturn(method: Method): Any? = when (method.returnType) {
        java.lang.Void.TYPE -> null
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        else -> null
    }

    private fun describe(t: Throwable): String {
        var cur: Throwable? = t
        var guard = 0
        while (cur != null && guard++ < 5) {
            if (cur is InvocationTargetException) {
                cur = cur.targetException ?: cur.cause
                continue
            }
            break
        }
        val real = cur ?: t
        return real.javaClass.simpleName + ": " + (real.message ?: "（无 message）")
    }

    private fun classPresent(name: String): Boolean = runCatching { Class.forName(name) }.isSuccess

    private fun probeMembers(name: String): String {
        val cls = runCatching { Class.forName(name) }.getOrNull() ?: return "class 不可加载"
        return runCatching {
            val constructors = cls.constructors
            if (constructors.isEmpty()) {
                "类存在，但构造函数不可见（隐藏 API 限制：普通 App 不可实例化）"
            } else {
                "类存在，可见构造函数 ${constructors.size} 个；是否可实例化需实测"
            }
        }.getOrElse {
            "类存在，但成员访问异常：" + it.javaClass.simpleName + ": " + (it.message ?: "")
        }
    }

    /** 记录当前前台 Activity（只用于诊断/未来 UI 集成；POC 默认走系统浮层容器）。 */
    private fun ensureActivityTracker(context: Context) {
        if (callbacksInstalled) return
        callbacksInstalled = true
        val app = context.applicationContext as? android.app.Application ?: return
        runCatching {
            app.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityStarted(activity: Activity) = Unit
                override fun onActivityResumed(activity: Activity) {
                    currentActivity = WeakReference(activity)
                }

                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivityStopped(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) {
                    if (currentActivity?.get() === activity) currentActivity = null
                }
            })
        }
    }

    /** 前台 Activity 的 content 容器（当前 POC 默认走系统浮层；保留给未来 UI 集成）。 */
    fun currentActivityContainer(): ViewGroup? {
        val activity = currentActivity?.get() ?: return null
        return runCatching { activity.findViewById<ViewGroup>(android.R.id.content) }.getOrNull()
            ?.takeIf { it.isAttachedToWindow }
    }
}
