package com.mobileagent.service

import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.mobileagent.MainActivity
import com.mobileagent.agent.RunCoordinator
import com.mobileagent.agent.RunRegistry
import com.mobileagent.data.settings.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 执行浮层 v3「顶部小岛」（2026-11-10 用户指定）：
 *
 * v2 是一个可拖动的大卡片，用户反馈「太挡视野」。v3 改成灵动岛式：
 * - 平时只是屏幕顶部中间的一条小黑胶囊（KAI 标 + 当前动作 + 秒数 + 小进度环）；
 * - 点一下展开成一张卡片（当前动作 / 最近输出 / 进度 / 停止 / 打开 KAI），
 *   点「收起」或 12 秒无操作自动收回（2026-11-18 起不再支持点外部收起：为规避
 *   后台输入通道引发的「no focused window」ANR，窗口已去掉 WATCH_OUTSIDE_TOUCH）；
 * - 拖动放在胶囊或展开卡片自身，不使用 FLAG_WATCH_OUTSIDE_TOUCH；位置会记住，
 *   横竖屏切换后按屏幕比例恢复并限制在可见范围内；
 * - 只在「KAI 不在前台 + 有任务在跑 + 开关开 + 有悬浮窗权限」时出现（v2 规则不变）；
 *   权限被拒时静默，不影响任何其他功能。
 *
 * 实现说明：系统不允许 App 自定义状态栏，TYPE_APPLICATION_OVERLAY 也位于状态栏之下，
 * 所以胶囊贴在状态栏下面那一行（挖孔/透明区），视觉上像「长在状态栏里」。
 */
@Singleton
class OverlayController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsRepository,
    private val runCoordinator: RunCoordinator,
    private val runRegistry: RunRegistry,
    private val approvalGate: com.mobileagent.tools.ApprovalGate,
    private val questionGate: com.mobileagent.tools.QuestionGate,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var started = false
    private var enabled = false

    /** 整个浮层窗口（FrameLayout 里放折叠胶囊 / 展开卡片两个子 View）。 */
    private var view: FrameLayout? = null
    private var windowParams: WindowManager.LayoutParams? = null

    private var pill: View? = null
    private var card: View? = null

    private var pillTitle: TextView? = null
    private var pillMeta: TextView? = null
    private var pillRing: ProgressRing? = null

    private var cardTitle: TextView? = null
    private var cardSub: TextView? = null
    private var cardActionLabel: TextView? = null
    private var cardAction: TextView? = null
    private var cardRecentLabel: TextView? = null
    private var cardRecent: TextView? = null
    private var cardProgressRow: View? = null
    private var cardBar: ProgressBar? = null
    private var cardCount: TextView? = null

    private var expanded = false
    private var collapseJob: Job? = null
    private var showingConversationId: Long? = null
    private var configCallbacks: ComponentCallbacks? = null
    private var dragState: DragState? = null

    private data class DragState(
        val downRawX: Float,
        val downRawY: Float,
        val startX: Int,
        val startY: Int,
        var moved: Boolean = false,
    )

    private val positionPrefs by lazy {
        context.getSharedPreferences("overlay_position", Context.MODE_PRIVATE)
    }
    private val touchSlop by lazy {
        ViewConfiguration.get(context).scaledTouchSlop
    }

    /** debug：强制显示一段文字（不动真实运行状态），用于真机窗口验证。 */
    @Volatile
    private var forcedText: String? = null

    /** debug：强制展示一条带进度/计划的假内容，用于真机视觉验收。 */
    @Volatile
    private var forcedContent: OverlayContent.Content? = null

    /** 最近一次动作轨迹（debug 展示）。 */
    @Volatile
    var lastAction: String? = null
        private set

    fun canDraw(): Boolean = android.provider.Settings.canDrawOverlays(context)

    /** App 启动时调一次：开始观察运行状态。 */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            settings.settings.collect { s ->
                enabled = s.overlayEnabled
                refresh()
            }
        }
        scope.launch {
            runRegistry.running.collect { refresh() }
        }
        scope.launch {
            com.mobileagent.util.AppForeground.foreground.collect { refresh() }
        }
        // 运行秒数每秒走一次（只更新文字，不动窗口本身）
        scope.launch {
            while (true) {
                delay(1_000)
                if (view != null) refresh()
            }
        }
        // 横竖屏切换：胶囊宽度/位置要跟着重新算（旋转不常见，重建窗口可接受）
        if (configCallbacks == null) {
            val cb = object : ComponentCallbacks {
                override fun onConfigurationChanged(newConfig: Configuration) {
                    if (view != null) {
                        hide()
                        refresh()
                    }
                }

                override fun onLowMemory() = Unit
            }
            runCatching { context.registerComponentCallbacks(cb) }
            configCallbacks = cb
        }
    }

    /** debug 入口：强制显示 [text]，[seconds] 秒后自动收回（全程在主线程，窗口操作必须）。 */
    fun showDebugDemo(seconds: Int = 30) {
        scope.launch {
            forcedContent = OverlayContent.Content(
                title = "正在执行 run_shell: ls /sdcard/Download · 3s",
                plan = "正在做：整理下载目录（3/7）",
                recent = "最近输出：已找到 12 个文件，正在按类型归类…",
                done = 3,
                total = 7,
                elapsedSec = 3,
            )
            refresh()
            delay(seconds * 1_000L)
            forcedContent = null
            refresh()
        }
    }

    fun showForDebug(text: String, seconds: Int = 20) {
        scope.launch {
            forcedText = text
            refresh()
            delay(seconds * 1_000L)
            forcedText = null
            refresh()
        }
    }

    fun isVisible(): Boolean = view != null

    private fun refresh() {
        val demo = forcedContent
        if (demo != null) {
            // F1-7（2026-11-04）：debug 强制内容也必须遵守「总开关 + 悬浮窗权限」，
            // 不能因为走 forced 分支就提前 return 绕过用户开关。
            if (!enabled || !canDraw()) {
                hide()
                return
            }
            show(demo, conversationId = null)
            return
        }
        val forced = forcedText
        if (forced != null) {
            if (!enabled || !canDraw()) {
                hide()
                return
            }
            show(
                OverlayContent.Content("（浮层验证）$forced", null),
                conversationId = null,
            )
            return
        }
        val runningIds = runRegistry.running.value
        // v2 核心规则：KAI 在前台时不显示（有底部状态行，浮层只会挡消息——v1 的教训）
        if (!enabled || !canDraw() || com.mobileagent.util.AppForeground.isForeground) {
            hide()
            return
        }
        // 有审批/提问在等用户：优先显示提醒（点击小岛展开，再点「打开 KAI」处理）
        val approval = approvalGate.pending.value
        val question = questionGate.pending.value
        if (approval != null || question != null) {
            show(
                OverlayContent.pending(
                    approval?.summary ?: question?.question.orEmpty(),
                    "点一下展开，再点「打开 KAI」处理",
                ),
                conversationId = approval?.conversationId ?: question?.conversationId,
            )
            return
        }
        if (runningIds.isEmpty()) {
            hide()
            return
        }
        val id = runningIds.first()
        val state = runCoordinator.state(id).value
        if (!state.running) {
            hide()
            return
        }
        val elapsed = if (state.startAt > 0) (System.currentTimeMillis() - state.startAt) / 1000 else 0
        val recent = state.live?.steps?.lastOrNull()?.let { s ->
            s.text.trim().ifBlank { s.thinking.trim() }.takeLast(120)
        }?.takeIf { it.isNotBlank() }
        val content = OverlayContent.build(
            status = state.status,
            todos = state.todos,
            elapsedSec = elapsed,
            runningCount = runningIds.size,
            recent = recent,
        )
        show(content, conversationId = id)
    }

    private fun show(content: OverlayContent.Content, conversationId: Long?) {
        showingConversationId = conversationId
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        if (view == null) {
            val root = buildView()
            root.alpha = 0f
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                },
                // 2026-11-18 ANR 修复：去掉 FLAG_WATCH_OUTSIDE_TOUCH。它会让用户在其他
                // App 里的每一次触摸都以 ACTION_OUTSIDE 送进本进程，浮层因此频繁成为
                // InputDispatcher 记账里的「touched window」；当前台应用崩溃、系统转移
                // 焦点时，这类后台输入通道会让本 App 更容易被记「no focused window」ANR
                // （实测 trace：dist/evidence/kai-anr-20261118.trace，KAI 全线程 idle 仍被记）。
                // 去掉后浮层只接收直接点在胶囊/卡片上的触摸（这才是它需要的），
                // 「展开卡片点外部收起」由 12 秒自动收起 + 显式「收起」按钮覆盖。
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT,
            ).apply {
                // x 是相对屏幕中心的偏移，y 是从顶部算起的偏移；拖动后 x/y 会更新并持久化。
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                x = 0
                y = dp(6)
            }
            windowParams = params
            val added = runCatching { wm.addView(root, params); true }.getOrDefault(false)
            if (!added) {
                lastAction = "addView failed（权限被撤？）"
                return
            }
            view = root
            root.post {
                if (view === root) {
                    restorePosition()
                    root.alpha = 1f
                }
            }
            lastAction = "shown"
        }
        render(content)
    }

    private fun render(c: OverlayContent.Content) {
        pillTitle?.text = OverlayContent.compactTitle(c.title)
        pillMeta?.text = buildString {
            append(c.elapsedSec).append('s')
            if (c.total > 0) append(" · ").append(c.done).append('/').append(c.total)
        }
        pillRing?.setFraction(OverlayContent.progressFraction(c.done, c.total))
        pillRing?.setAlert(c.title.startsWith("需要你确认"))

        cardTitle?.text = c.title
        cardSub?.text = if (c.total > 0) "第 ${c.done}/${c.total} 步" else "执行中"
        val plan = c.plan.orEmpty()
        cardActionLabel?.visibility = if (plan.isBlank()) View.GONE else View.VISIBLE
        cardAction?.let { tv ->
            tv.text = plan
            tv.visibility = if (plan.isBlank()) View.GONE else View.VISIBLE
        }
        val recent = c.recent.orEmpty()
        cardRecentLabel?.visibility = if (recent.isBlank()) View.GONE else View.VISIBLE
        cardRecent?.let { tv ->
            tv.text = recent
            tv.visibility = if (recent.isBlank()) View.GONE else View.VISIBLE
        }
        cardProgressRow?.visibility = if (c.total > 0) View.VISIBLE else View.GONE
        cardBar?.let { bar ->
            val f = OverlayContent.progressFraction(c.done, c.total)
            bar.max = 100
            bar.progress = (f * 100f).toInt()
        }
        cardCount?.text = if (c.total > 0) "${c.done}/${c.total}" else ""
    }

    private fun hide() {
        val v = view ?: return
        persistPosition()
        collapseJob?.cancel()
        collapseJob = null
        expanded = false
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        runCatching { wm?.removeView(v) }
        view = null
        windowParams = null
        pill = null
        card = null
        pillTitle = null
        pillMeta = null
        pillRing = null
        cardTitle = null
        cardSub = null
        cardActionLabel = null
        cardAction = null
        cardRecentLabel = null
        cardRecent = null
        cardProgressRow = null
        cardBar = null
        cardCount = null
        showingConversationId = null
        lastAction = "hidden"
    }

    // ============================== 视图 ==============================

    private fun buildView(): FrameLayout {
        val root = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        val pillView = buildPill()
        val cardView = buildCard()
        cardView.visibility = View.GONE
        root.addView(pillView)
        root.addView(cardView)
        pill = pillView
        card = cardView
        // 2026-11-18：不再注册 ACTION_OUTSIDE 监听（窗口旗标已去掉
        // FLAG_WATCH_OUTSIDE_TOUCH，见 show() 内注释）。展开态的收起由
        // 「收起」按钮 + 12 秒自动收起覆盖。
        return root
    }

    private fun buildPill(): View {
        val pillView = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(10), dp(6))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xF20B101C.toInt(), 0xF2050812.toInt()),
            ).apply {
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), 0x33FFFFFF)
            }
            elevation = dp(10).toFloat()
        }
        installDragGesture(pillView) { toggleExpanded(true) }
        val brand = TextView(context).apply {
            text = "KAI"
            setTextColor(0xFF151A24.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            setTypeface(Typeface.create("sans-serif-black", Typeface.NORMAL))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(0xFFE8A642.toInt())
                cornerRadius = dp(6).toFloat()
            }
            setPadding(dp(5), dp(2), dp(5), dp(2))
        }
        pillView.addView(brand)
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val title = TextView(context).apply {
            setTextColor(0xF5FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(168)
            text = "KAI 正在执行…"
        }
        pillTitle = title
        col.addView(title)
        val meta = TextView(context).apply {
            setTextColor(0xFF9AA6BC.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            maxLines = 1
            text = "0s"
        }
        pillMeta = meta
        col.addView(meta)
        pillView.addView(col, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(7) })
        val ring = ProgressRing(context).apply {
            setFraction(0f)
        }
        pillRing = ring
        pillView.addView(ring, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginStart = dp(9) })
        return pillView
    }

    private fun buildCard(): View {
        val expandWidth = min(
            context.resources.displayMetrics.widthPixels - dp(32),
            dp(360),
        )
        val cardView = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xF2131B2C.toInt(), 0xF20A0F1B.toInt()),
            ).apply {
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), 0x3DFFFFFF)
            }
            elevation = dp(12).toFloat()
            layoutParams = FrameLayout.LayoutParams(expandWidth, FrameLayout.LayoutParams.WRAP_CONTENT)
        }
        // 明确的拖动抓手：展开后仍可挪走，不依赖用户猜哪里能拖。
        val dragBar = FrameLayout(context).apply {
            contentDescription = "拖动浮层"
            setPadding(0, dp(2), 0, dp(8))
        }
        val dragHandle = View(context).apply {
            background = GradientDrawable().apply {
                setColor(0x66FFFFFF)
                cornerRadius = dp(3).toFloat()
            }
        }
        dragBar.addView(
            dragHandle,
            FrameLayout.LayoutParams(dp(42), dp(4), Gravity.CENTER_HORIZONTAL),
        )
        installDragGesture(dragBar)
        cardView.addView(
            dragBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        // 头部：KAI 标 + 标题 + 收起
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brand = TextView(context).apply {
            text = "KAI"
            setTextColor(0xFF151A24.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTypeface(Typeface.create("sans-serif-black", Typeface.NORMAL))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(0xFFE8A642.toInt())
                cornerRadius = dp(7).toFloat()
            }
            setPadding(dp(7), dp(3), dp(7), dp(3))
        }
        installDragGesture(brand)
        header.addView(brand)
        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val title = TextView(context).apply {
            setTextColor(0xF5FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = expandWidth - dp(110)
            text = "KAI 正在执行…"
        }
        cardTitle = title
        titleCol.addView(title)
        val sub = TextView(context).apply {
            setTextColor(0xFF8D99AE.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            text = "执行中"
        }
        cardSub = sub
        titleCol.addView(sub)
        installDragGesture(titleCol)
        header.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
        val collapse = TextView(context).apply {
            text = "收起"
            setTextColor(0xFF7DABF7.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(8), dp(4), dp(2), dp(4))
            setOnClickListener { toggleExpanded(false) }
        }
        header.addView(collapse)
        cardView.addView(header)

        // 正在做
        val actionLabel = TextView(context).apply {
            text = "正在做"
            setTextColor(0xFF60A5FA.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding(0, dp(12), 0, dp(3))
            visibility = View.GONE
        }
        cardActionLabel = actionLabel
        cardView.addView(actionLabel)
        val action = TextView(context).apply {
            setTextColor(0xFFECF1F8.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        cardAction = action
        cardView.addView(action)

        // 最近输出
        val recentLabel = TextView(context).apply {
            text = "最近输出"
            setTextColor(0xFF60A5FA.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding(0, dp(10), 0, dp(3))
            visibility = View.GONE
        }
        cardRecentLabel = recentLabel
        cardView.addView(recentLabel)
        val recent = TextView(context).apply {
            setTextColor(0xFFAEB9CC.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        cardRecent = recent
        cardView.addView(recent)

        // 进度
        val progressRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        cardProgressRow = progressRow
        val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = false
            val bg = GradientDrawable().apply {
                setColor(0x2BFFFFFF)
                cornerRadius = dp(3).toFloat()
            }
            val fg = GradientDrawable().apply {
                setColor(0xFF60A5FA.toInt())
                cornerRadius = dp(3).toFloat()
            }
            progressDrawable = android.graphics.drawable.LayerDrawable(
                arrayOf(
                    bg,
                    android.graphics.drawable.ClipDrawable(fg, Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL),
                ),
            )
        }
        cardBar = bar
        progressRow.addView(bar, LinearLayout.LayoutParams(0, dp(4), 1f))
        val count = TextView(context).apply {
            setTextColor(0xFF9AA6BC.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            setPadding(dp(8), 0, 0, 0)
        }
        cardCount = count
        progressRow.addView(count)
        cardView.addView(progressRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))

        // 按钮
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, 0)
        }
        val stop = TextView(context).apply {
            text = "■  停止"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFFFF7076.toInt(), 0xFFE5484D.toInt()),
            ).apply { cornerRadius = dp(18).toFloat() }
            setPadding(dp(18), dp(8), dp(18), dp(8))
            setOnClickListener {
                showingConversationId?.let { id ->
                    lastAction = "stop pressed conv=$id"
                    // F1-6 ANR 修复（2026-11-04）：stop() 会同步取 SessionTaskController 的锁，
                    // 点停止时任务收尾可能正持有该锁；浮层点击跑在主线程，必须丢到 IO 线程。
                    scope.launch(Dispatchers.IO) {
                        runCatching { runCoordinator.stop(id) }
                    }
                    toggleExpanded(false)
                }
            }
        }
        buttons.addView(stop)
        val open = TextView(context).apply {
            text = "打开 KAI"
            gravity = Gravity.CENTER
            setTextColor(0xFFD6DEEB.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = GradientDrawable().apply {
                setColor(0xFF1E2940.toInt())
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), 0x4DFFFFFF)
            }
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { openKai() }
        }
        buttons.addView(open, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(10) })
        cardView.addView(buttons)
        return cardView
    }

    /**
     * 拖动和点击共用一个触摸监听，不增加 WATCH_OUTSIDE_TOUCH：
     * - 手指移动超过系统 touchSlop 才算拖动；
     * - 未移动就按原有点击动作处理；
     * - 每次拖动都限制在屏幕可见范围内，松手后保存相对屏幕中心的位置。
     */
    private fun installDragGesture(target: View, onClick: (() -> Unit)? = null) {
        if (onClick != null) target.setOnClickListener { onClick() }
        target.setOnTouchListener { clicked, event ->
            val root = view ?: return@setOnTouchListener false
            val params = windowParams ?: return@setOnTouchListener false
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    collapseJob?.cancel()
                    dragState = DragState(
                        downRawX = event.rawX,
                        downRawY = event.rawY,
                        startX = params.x,
                        startY = params.y,
                    )
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val drag = dragState ?: return@setOnTouchListener false
                    val dx = (event.rawX - drag.downRawX).toInt()
                    val dy = (event.rawY - drag.downRawY).toInt()
                    if (!drag.moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        drag.moved = true
                    }
                    if (drag.moved) {
                        val dm = context.resources.displayMetrics
                        val next = OverlayPositionMath.clampWindowOffset(
                            windowX = drag.startX + dx,
                            windowY = drag.startY + dy,
                            viewWidth = root.width,
                            viewHeight = root.height,
                            screenWidth = dm.widthPixels,
                            screenHeight = dm.heightPixels,
                            edgeMarginPx = dp(4),
                        )
                        params.x = next.x
                        params.y = next.y
                        runCatching { wm.updateViewLayout(root, params) }
                        lastAction = "dragging x=${params.x} y=${params.y}"
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    val drag = dragState
                    dragState = null
                    if (drag?.moved == true) {
                        persistPosition()
                        lastAction = "drag saved x=${params.x} y=${params.y}"
                        if (expanded) scheduleAutoCollapse()
                    } else {
                        clicked.performClick()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    val moved = dragState?.moved == true
                    dragState = null
                    if (moved) persistPosition()
                    if (expanded && moved) scheduleAutoCollapse()
                    true
                }

                else -> false
            }
        }
    }

    private fun restorePosition() {
        val root = view ?: return
        val params = windowParams ?: return
        val x = positionPrefs.getFloat(KEY_X_FRACTION, DEFAULT_X_FRACTION)
            .takeIf { it.isFinite() } ?: DEFAULT_X_FRACTION
        val y = positionPrefs.getFloat(KEY_Y_FRACTION, DEFAULT_Y_FRACTION)
            .takeIf { it.isFinite() } ?: DEFAULT_Y_FRACTION
        applyAnchor(OverlayAnchor(x, y), root, params)
    }

    private fun persistPosition() {
        val root = view ?: return
        val params = windowParams ?: return
        if (root.width <= 0 || root.height <= 0) return
        val dm = context.resources.displayMetrics
        val current = OverlayPositionMath.anchor(
            windowX = params.x,
            windowY = params.y,
            viewWidth = root.width,
            viewHeight = root.height,
            screenWidth = dm.widthPixels,
            screenHeight = dm.heightPixels,
        )
        positionPrefs.edit()
            .putFloat(KEY_X_FRACTION, current.xFraction)
            .putFloat(KEY_Y_FRACTION, current.yFraction)
            .apply()
    }

    private fun applyAnchor(anchor: OverlayAnchor, root: View, params: WindowManager.LayoutParams) {
        if (root.width <= 0 || root.height <= 0) return
        val dm = context.resources.displayMetrics
        val next = OverlayPositionMath.windowOffset(
            anchor = anchor,
            viewWidth = root.width,
            viewHeight = root.height,
            screenWidth = dm.widthPixels,
            screenHeight = dm.heightPixels,
            edgeMarginPx = dp(4),
        )
        params.x = next.x
        params.y = next.y
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        runCatching { wm.updateViewLayout(root, params) }
    }

    private fun toggleExpanded(expand: Boolean) {
        if (view == null) return
        if (expanded == expand) return
        expanded = expand
        if (expand) {
            expanded = true
            applyState(animate = true)
            scheduleAutoCollapse()
        } else {
            expanded = false
            collapseJob?.cancel()
            collapseJob = null
            applyState(animate = true)
        }
        lastAction = if (expanded) "expanded" else "collapsed"
    }

    /** 切换折叠/展开两个子 View 的可见性，并给目标做一次「长大」动画。 */
    private fun applyState(animate: Boolean) {
        val p = pill ?: return
        val c = card ?: return
        val root = view ?: return
        val params = windowParams ?: return
        val dm = context.resources.displayMetrics
        val keep = OverlayPositionMath.anchor(
            windowX = params.x,
            windowY = params.y,
            viewWidth = root.width,
            viewHeight = root.height,
            screenWidth = dm.widthPixels,
            screenHeight = dm.heightPixels,
        )
        val target = if (expanded) c else p
        val other = if (expanded) p else c
        other.visibility = View.GONE
        other.alpha = 1f
        other.scaleX = 1f
        other.scaleY = 1f
        target.visibility = View.VISIBLE
        if (animate) {
            target.alpha = 0f
            target.scaleX = if (expanded) 0.96f else 0.9f
            target.scaleY = if (expanded) 0.92f else 0.9f
            target.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(if (expanded) 180L else 140L)
                .start()
        } else {
            target.alpha = 1f
            target.scaleX = 1f
            target.scaleY = 1f
        }
        // 折叠/展开后尺寸会变；保持视觉中心不跳，并重新限制在屏幕内。
        target.post {
            if (view === root) applyAnchor(keep, root, params)
        }
    }

    private fun scheduleAutoCollapse() {
        collapseJob?.cancel()
        collapseJob = scope.launch {
            delay(AUTO_COLLAPSE_MS)
            if (expanded) {
                expanded = false
                applyState(animate = true)
                lastAction = "auto-collapsed"
            }
        }
    }

    private fun openKai() {
        runCatching {
            context.startActivity(
                MainActivity.signInternal(
                    context,
                    Intent(context, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                ),
            )
        }
    }

    private class ProgressRing(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val stroke = 2.2f * density
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x33FFFFFF
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
        }
        private val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF60A5FA.toInt()
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
        }
        private val rect = RectF()
        private var fraction = 0f

        fun setFraction(value: Float) {
            val v = value.coerceIn(0f, 1f)
            if (v == fraction) return
            fraction = v
            invalidate()
        }

        fun setAlert(alert: Boolean) {
            val color = if (alert) 0xFFFF8A8A.toInt() else 0xFF60A5FA.toInt()
            if (fg.color != color) {
                fg.color = color
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val inset = stroke / 2f + 1f
            rect.set(inset, inset, width - inset, height - inset)
            canvas.drawArc(rect, 0f, 360f, false, track)
            if (fraction > 0f) {
                canvas.drawArc(rect, -90f, 360f * fraction, false, fg)
            }
        }
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    /** debug 文本：状态一览。 */
    fun debugReport(): String = buildString {
        appendLine("canDrawOverlays=${canDraw()}")
        appendLine("enabled(settings)=$enabled")
        appendLine("appForeground=${com.mobileagent.util.AppForeground.isForeground}")
        appendLine("visible=${view != null}")
        appendLine("expanded=$expanded")
        windowParams?.let {
            appendLine("position x=${it.x} y=${it.y}")
        }
        appendLine(
            "positionAnchor=" +
                runCatching {
                    val root = view
                    val params = windowParams
                    val dm = context.resources.displayMetrics
                    if (root != null && params != null) {
                        OverlayPositionMath.anchor(
                            params.x,
                            params.y,
                            root.width,
                            root.height,
                            dm.widthPixels,
                            dm.heightPixels,
                        ).toString()
                    } else {
                        "none"
                    }
                }.getOrDefault("none"),
        )
        appendLine("showingConversationId=$showingConversationId")
        appendLine("runningIds=${runRegistry.running.value}")
        appendLine("lastAction=$lastAction")
    }.trimEnd()

    private companion object {
        const val AUTO_COLLAPSE_MS = 12_000L
        const val KEY_X_FRACTION = "x_fraction"
        const val KEY_Y_FRACTION = "y_fraction"
        const val DEFAULT_X_FRACTION = 0.5f
        const val DEFAULT_Y_FRACTION = 0.04f
    }
}
