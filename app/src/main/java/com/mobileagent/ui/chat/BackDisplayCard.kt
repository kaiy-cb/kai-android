package com.mobileagent.ui.chat

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mobileagent.execution.VirtualDisplaySession
import com.mobileagent.ui.components.KaiColors
import com.mobileagent.ui.theme.Space
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 虚拟屏"手机画框"底色：虚拟屏内容不在本 App 的 View 树里，这里固定用深色画框
 * （浅色主题下也保持"一块屏幕"的观感），所以不是主题色；其余颜色一律走 colorScheme。
 */
private val ScreenFrameBackdrop = Color(0xFF0B1220)

/**
 * 在可用区域里按虚拟屏纵横比等比适配（放大/缩小都保持完整画面，不裁切、不拉伸）。
 * 2026-11-01 用户反馈：横屏游戏（1920x1080）在聊天卡里没有等比缩小、显示不全。
 * 纯函数，单测覆盖横屏/竖屏两种。
 */
internal fun fitPreviewSize(availW: Float, availH: Float, aspect: Float): Pair<Float, Float> {
    if (availW <= 0f || availH <= 0f || aspect <= 0f) return availW to availH
    val heightIfFullWidth = availW / aspect
    return if (heightIfFullWidth <= availH) {
        availW to heightIfFullWidth
    } else {
        (availH * aspect) to availH
    }
}

/** 放大弹窗外框占屏幕宽度的比例（2026-11-01 审计 P1-3：原 AlertDialog 窄，横屏放大反而更小）。 */
internal const val ENLARGED_DIALOG_WIDTH_FRACTION = 0.92f

/** 放大弹窗外框占屏幕高度的比例（再与 [ENLARGED_DIALOG_MAX_HEIGHT_DP] 取小）。 */
internal const val ENLARGED_DIALOG_HEIGHT_FRACTION = 0.72f

/** 放大弹窗外框高度上限（dp）：横屏手机上高度不是瓶颈，别把弹窗顶到整屏。 */
internal const val ENLARGED_DIALOG_MAX_HEIGHT_DP = 560f

/**
 * "放大查看"弹窗外框尺寸（宽, 高，单位 dp）：
 * 宽 = 屏宽 × [ENLARGED_DIALOG_WIDTH_FRACTION]（≈92%）；
 * 高 = min(屏高 × [ENLARGED_DIALOG_HEIGHT_FRACTION], [ENLARGED_DIALOG_MAX_HEIGHT_DP])。
 *
 * 为什么不再用 AlertDialog 的默认宽度 + 固定 420dp 高：
 * - `AlertDialog` 宽度受平台对话框默认尺寸限制（比聊天卡的全屏宽度窄），横屏 1920×1080 时
 *   `fitPreviewSize` 只能按宽度缩 → 高度预算 420dp 完全用不上，画面比聊天卡里的还小；
 * - 改成大尺寸 Dialog 后横竖屏都能拿到接近全屏的画面，竖屏也只会比原来更大。
 *
 * 纯函数，单测覆盖横屏/竖屏/极窄/大屏/非法值（`BackDisplayFitTest`）。
 */
internal fun enlargedDialogFrame(screenWidthDp: Float, screenHeightDp: Float): Pair<Float, Float> {
    if (!screenWidthDp.isFinite() || !screenHeightDp.isFinite()) return 0f to 0f
    if (screenWidthDp <= 0f || screenHeightDp <= 0f) return 0f to 0f
    val width = screenWidthDp * ENLARGED_DIALOG_WIDTH_FRACTION
    val height = minOf(screenHeightDp * ENLARGED_DIALOG_HEIGHT_FRACTION, ENLARGED_DIALOG_MAX_HEIGHT_DP)
    return width to height
}

/**
 * 聊天里的**后台虚拟屏卡片**（2026-10-30 用户需求："虚拟屏也放到聊天流里面"）。
 *
 * 2026-10-30 用户拍板"虚拟屏要像真机一样流畅（60fps、点按跟手）"后改成本形态：
 * - 内容区是一块 **SurfaceView**，虚拟屏会话把 `VirtualDisplay.setSurface` 指到它 —— 画面由
 *   SurfaceFlinger 直接合成，不经过 Bitmap 解码，所以能跑满帧；
 * - 某台机器上接不上/3 秒无帧时，会话自动回退旧 ImageReader 帧泵（≈8fps），卡片这里自动改回
 *   位图渲染：用户看不到开关，也看不到白屏；
 * - 两个 SurfaceView 宿主：卡片一块、放大弹窗一块；弹窗打开时输出切到弹窗，关闭还原卡面。
 *   弹窗通道不通就退化成"打开时抓一张快照"（静态但能放大看）。
 *
 * 手势（点按= tap 注入、拖动= swipe 注入、双击=放大）不再依赖 Bitmap 尺寸，直接按虚拟屏
 * 真实像素尺寸（[VirtualDisplaySession.UiState.displayWidth] / displayHeight）换算。
 */
@Composable
fun BackDisplayCard(
    modifier: Modifier = Modifier,
    conversationId: Long = 0L,
    onShown: () -> Unit = {},
) {
    // ToolRegistry 是懒加载的：卡片自己轮询单例引用，避免"session 刚创建但 UI 不知道"
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            tick++
        }
    }
    val session = remember(tick) { VirtualDisplaySession.instance } ?: return
    val state by session.uiState.collectAsState()
    if (!state.open) return
    // 2026-10-30 真机：收尾竞态可能留下 open=true 但 displayId=-1 的残影，卡片一律不渲染。
    if (state.displayId < 0) return
    // 2026-10-30：多会话并行时虚拟屏卡片只属于创建它的会话（owner=0/未知时保持旧行为）。
    if (state.ownerConversationId > 0 && conversationId > 0 && state.ownerConversationId != conversationId) return
    // 卡片首次出现（消息流末尾）→ 自动滚到底，用户立刻能看到后台画面
    LaunchedEffect(Unit) { onShown() }

    var preview by remember(state.updatedAt, state.displayId) {
        mutableStateOf<ImageBitmap?>(state.preview?.asImageBitmap())
    }
    var fullscreen by remember { mutableStateOf(false) }
    var dialogSnapshot by remember { mutableStateOf<ImageBitmap?>(null) }
    val scope = rememberCoroutineScope()

    // 画面纵横比：虚拟屏真实尺寸（1080x1920）。内容框按它等比 → SurfaceView 的"洞"正好是整块屏幕，
    // 手势坐标一比一映射，不再需要用 Bitmap 尺寸反算 Fit 的 letterbox。
    val displayW = state.displayWidth.coerceAtLeast(1)
    val displayH = state.displayHeight.coerceAtLeast(1)
    val screenAspect = displayW.toFloat() / displayH.toFloat()

    /** 画面坐标映射：内容框尺寸 → 虚拟屏像素坐标（画面和内容框同比例，直接线性换算）。 */
    fun mapPoint(pos: Offset, w: Int, h: Int): Pair<Int, Int>? {
        if (w <= 0 || h <= 0) return null
        val x = (pos.x / w * displayW).toInt()
        val y = (pos.y / h * displayH).toInt()
        return if (x in 0 until displayW && y in 0 until displayH) x to y else null
    }

    var dragStart by remember { mutableStateOf<Offset?>(null) }
    var dragLast by remember { mutableStateOf<Offset?>(null) }

    PreviewCardSurface(modifier = modifier) {
        PreviewCardHeader(
            icon = Icons.Default.PhoneAndroid,
            title = "后台虚拟屏" + if (state.packageName.isNotBlank()) "：${state.packageName}" else "",
            subtitle = if (state.error != null) {
                "虚拟屏错误：" + state.error
            } else {
                "点按画面=操作目标 App · 拖动=滑动 · 双击放大"
            },
            subtitleColor = if (state.error != null) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            accent = KaiColors.accentAi,
            status = {
                // display id 是排障信息，收进小徽标，不再挤占"怎么操作"那行提示
                PreviewStatusBadge(
                    text = "预览中",
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            actions = {
                PreviewIconAction(
                    icon = Icons.Default.ZoomIn,
                    contentDescription = "放大虚拟屏（可点按操作）",
                    onClick = { fullscreen = true },
                    tint = MaterialTheme.colorScheme.primary,
                )
                PreviewIconAction(
                    icon = Icons.Default.Stop,
                    contentDescription = "停止后台虚拟屏",
                    onClick = { scope.launch { runCatching { session.close() } } },
                )
            },
        )
        // 深色"手机画框"：深底 + 按虚拟屏比例居中的画面区（与网页卡同一个凹槽圆角/描边）
        // 2026-10-30 用户反馈"展示不全/太小"：原来固定 260dp 高，1080×1920 竖屏塞进去只有
        // 146dp 宽的一条。现在按屏幕高度自适应（卡片占用合理高度，竖屏画面尽量大且完整）。
        val screenHeightDp = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp
        val panelHeight = (screenHeightDp * 0.46f).coerceIn(320.dp, 560.dp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Space.s, end = Space.s, bottom = Space.s),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(panelHeight)
                    .clip(PreviewPanelShape)
                    .background(ScreenFrameBackdrop)
                    .border(
                        1.dp,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
                        PreviewPanelShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                // 画面区（整块 = 虚拟屏屏幕）：手势挂在这里，SurfaceView 直出 / 位图兜底都画在这块里。
                // 2026-11-01：横屏（1920x1080）时必须按宽度等比缩小；旧写法先 fillMaxHeight
                // 会让画面超出画框宽度被裁切（用户反馈“显示不全”）。这里先算可用区域再等比适配。
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(Space.xs),
                    contentAlignment = Alignment.Center,
                ) {
                    val (fitW, fitH) = fitPreviewSize(maxWidth.value, maxHeight.value, screenAspect)
                    Box(
                        modifier = Modifier
                            .size(fitW.dp, fitH.dp)
                            .pointerInput(state.displayId, state.previewMode, displayW, displayH) {
                                detectTapGestures(
                                    onDoubleTap = { fullscreen = true },
                                    onTap = { pos ->
                                        mapPoint(pos, size.width, size.height)?.let { (x, y) ->
                                            scope.launch { runCatching { session.tap(x, y) } }
                                        }
                                    },
                                )
                            }
                            .pointerInput(state.displayId, state.previewMode, displayW, displayH) {
                                detectDragGestures(
                                    onDragStart = { o -> dragStart = o; dragLast = o },
                                    onDrag = { change, _ -> dragLast = change.position; change.consume() },
                                    onDragEnd = {
                                        val start = dragStart
                                        val end = dragLast
                                        if (start != null && end != null) {
                                            val startPt = mapPoint(start, size.width, size.height)
                                            val endPt = mapPoint(end, size.width, size.height)
                                            if (startPt != null && endPt != null) {
                                                scope.launch {
                                                    runCatching {
                                                        session.swipe(
                                                            startPt.first, startPt.second,
                                                            endPt.first, endPt.second, 300,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                        dragStart = null
                                        dragLast = null
                                    },
                                    onDragCancel = { dragStart = null; dragLast = null },
                                )
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                    // 没被判定回退时先挂上 SurfaceView 宿主：surfaceCreated 就会把虚拟屏输出切过来。
                    if (!state.surfaceFallback) {
                        VirtualDisplayPreviewSurface(
                            session = session,
                            role = VirtualDisplaySession.PreviewRole.CARD,
                            displayW = displayW,
                            displayH = displayH,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    // 直出真正生效前用帧泵位图盖住（否则 SurfaceView 还是空 buffer，会看到黑块）；
                    // 直出生效后撤掉，画面就是 SurfaceView 的实时输出（不再有 Bitmap 参与的 8fps 上限）。
                    if (state.previewMode != VirtualDisplaySession.MODE_SURFACE) {
                        val bmp = preview
                        if (bmp != null) {
                            Image(
                                bitmap = bmp,
                                contentDescription = "后台虚拟屏画面",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = KaiColors.accentAi,
                                )
                                Spacer(Modifier.height(Space.s))
                                Text(
                                    "正在获取画面…",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.White.copy(alpha = 0.7f),
                                )
                            }
                        }
                    }
                    }
                }
                // 错误态：画框内一行提示（正常情况下 error 只随 open=false 发布，属兜底）
                state.error?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(Space.xs),
                    )
                }
            }
        }
    }

    if (fullscreen) {
        // 打开弹窗：清掉上次"弹窗直出失败"标记（让它再试一次第二块 SurfaceView），
        // 同时抓一张快照 —— 直出接上之前/接不上时用静态图兜底，用户永远看到画面。
        LaunchedEffect(state.displayId) { session.beginDialogPreview() }
        LaunchedEffect(fullscreen, state.displayId, state.previewMode) {
            if (fullscreen && state.previewMode == VirtualDisplaySession.MODE_SURFACE) {
                dialogSnapshot = session.previewBitmapForDialog()?.asImageBitmap()
                    ?: state.preview?.asImageBitmap()
                // 2026-10-30：弹窗不再挂第二块 SurfaceView（黑块/卡死），静态快照要"半实时"：
                // 每 ~1.1s 抓一帧（surface 模式临时切 reader，抓完立即切回），让点按/滑动看得见效果。
                while (fullscreen && session.isOpen()) {
                    kotlinx.coroutines.delay(1_100)
                    runCatching { session.previewBitmapForDialog() }.getOrNull()?.let {
                        dialogSnapshot = it.asImageBitmap()
                    }
                }
            } else {
                // 2026-11-01 审计 P1：位图模式下弹窗直接跟 state.preview（帧泵约 8fps）。
                // 旧实现不管哪种模式都每 1.1s 调 previewBitmapForDialog() —— 它会 drain 同一个
                // ImageReader 与帧泵抢帧，弹窗一开聊天卡反而掉帧，与"放大不卡"的目标相反。
                dialogSnapshot = null
            }
        }
        fun refreshDialogSoon() {
            scope.launch {
                kotlinx.coroutines.delay(250)
                // 位图模式：画面由帧泵推给 state.preview，不要再抢 ImageReader（见上）。
                if (state.previewMode == VirtualDisplaySession.MODE_SURFACE) {
                    runCatching { session.previewBitmapForDialog() }.getOrNull()?.let {
                        dialogSnapshot = it.asImageBitmap()
                    }
                }
            }
        }
        // 2026-11-01 审计 P1-3：原来用 AlertDialog（内容固定 420dp 高 + 平台对话框默认宽度较窄），
        // 横屏 1920×1080 时高度预算完全用不上，画面反而比聊天卡里还小。改成**大尺寸 Dialog**：
        // 外框 = 屏宽×92%、屏高×72%（上限 560dp），内部仍用 fitPreviewSize 等比 → 横竖屏都完整，
        // 竖屏也比原来的 420dp 更大。尺寸计算是纯函数（enlargedDialogFrame，单测覆盖）。
        val cfg = androidx.compose.ui.platform.LocalConfiguration.current
        val (enlargedW, enlargedH) = enlargedDialogFrame(
            cfg.screenWidthDp.toFloat(),
            cfg.screenHeightDp.toFloat(),
        )
        Dialog(
            onDismissRequest = { fullscreen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Surface(
                    modifier = Modifier.size(enlargedW.dp, enlargedH.dp),
                    shape = PreviewPanelShape,
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 3.dp,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(Space.s),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "后台虚拟屏",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            PreviewIconAction(
                                icon = Icons.Default.Close,
                                contentDescription = "关闭大图",
                                onClick = { fullscreen = false },
                            )
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .padding(top = Space.xs)
                                .clip(PreviewPanelShape)
                                .background(ScreenFrameBackdrop)
                                .border(
                                    1.dp,
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
                                    PreviewPanelShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                    // 2026-10-30 用户真机：放大弹窗里第二块 SurfaceView 出现下半黑 + App 卡死。
                    // 根因是"打开弹窗时把 VirtualDisplay 输出切到 Dialog 的 Surface"，这条路径与
                    // 截图/输入存在竞态、且 Dialog 窗口里 SurfaceView 合成不可靠。
                    // 立即回退：放大弹窗只显示"打开时抓的静态快照"（可点按注入），
                    // 聊天内联卡继续走实时 GPU 直出，不受影响。
                    val useDialogSurface = false
                    val dialogLive = false
                    var dlgDragStart by remember { mutableStateOf<Offset?>(null) }
                    var dlgDragLast by remember { mutableStateOf<Offset?>(null) }
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(Space.xs),
                        contentAlignment = Alignment.Center,
                    ) {
                    val (dlgW, dlgH) = fitPreviewSize(maxWidth.value, maxHeight.value, screenAspect)
                    Box(
                        modifier = Modifier
                            .size(dlgW.dp, dlgH.dp)
                            .pointerInput(state.displayId, dialogLive, displayW, displayH) {
                                detectTapGestures { pos ->
                                    mapPoint(pos, size.width, size.height)?.let { (x, y) ->
                                        scope.launch {
                                            runCatching { session.tap(x, y) }
                                            kotlinx.coroutines.delay(220)
                                            // 位图模式跟帧泵的 state.preview，不再抢 ImageReader。
                                            if (state.previewMode == VirtualDisplaySession.MODE_SURFACE) {
                                                runCatching { session.previewBitmapForDialog() }.getOrNull()?.let {
                                                    dialogSnapshot = it.asImageBitmap()
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            .pointerInput(state.displayId, dialogLive, displayW, displayH) {
                                detectDragGestures(
                                    onDragStart = { o -> dlgDragStart = o; dlgDragLast = o },
                                    onDrag = { change, _ -> dlgDragLast = change.position; change.consume() },
                                    onDragEnd = {
                                        val s = dlgDragStart
                                        val e = dlgDragLast
                                        if (s != null && e != null) {
                                            val sp = mapPoint(s, size.width, size.height)
                                            val ep = mapPoint(e, size.width, size.height)
                                            if (sp != null && ep != null) {
                                                scope.launch {
                                                    runCatching {
                                                        session.swipe(sp.first, sp.second, ep.first, ep.second, 300)
                                                    }
                                                    kotlinx.coroutines.delay(280)
                                                    // 位图模式跟帧泵的 state.preview，不再抢 ImageReader。
                                                    if (state.previewMode == VirtualDisplaySession.MODE_SURFACE) {
                                                        runCatching { session.previewBitmapForDialog() }.getOrNull()?.let {
                                                            dialogSnapshot = it.asImageBitmap()
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        dlgDragStart = null
                                        dlgDragLast = null
                                    },
                                    onDragCancel = { dlgDragStart = null; dlgDragLast = null },
                                )
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        // 优先第二块 SurfaceView：直出时弹窗里也是实时画面（放大后依然流畅）。
                        if (useDialogSurface) {
                            VirtualDisplayPreviewSurface(
                                session = session,
                                role = VirtualDisplaySession.PreviewRole.DIALOG,
                                displayW = displayW,
                                displayH = displayH,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        // 还没切到弹窗 Surface / 弹窗直出不可用 → 显示快照或实时位图。
                        if (!dialogLive) {
                            // 2026-11-01 用户反馈“放大查看好卡”：位图帧泵模式下直接跟 state.preview
                            // （约 8fps 更新），不要每 1.1 秒才抓一张快照。
                            val bmp = if (state.previewMode != VirtualDisplaySession.MODE_SURFACE) {
                                preview ?: dialogSnapshot
                            } else {
                                dialogSnapshot ?: preview
                            }
                            if (bmp != null) {
                                Image(
                                    bitmap = bmp,
                                    contentDescription = "后台虚拟屏大图",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                Text(
                                    "画面还没准备好",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.White.copy(alpha = 0.7f),
                                )
                            }
                        }
                    }
                    }
                    Text(
                        if (dialogLive) "点按画面即可操作目标 App"
                        else if (state.previewMode != VirtualDisplaySession.MODE_SURFACE) "点按/滑动可操作目标 App · 画面实时刷新"
                        else "点按/滑动可操作目标 App · 画面约 1 秒刷新",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.65f),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(Space.xs),
                    )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 一块作为虚拟屏输出宿主的 SurfaceView（GPU 直通预览）。
 *
 * 只做两件事：surfaceCreated 把 Surface 交给会话（`VirtualDisplay.setSurface`）、
 * surfaceDestroyed/onRelease 还回去。能不能直出、要不要回退由会话自己判定，
 * 这里不猜、也不画任何内容（画面是 SurfaceFlinger 直接合成进这块 Surface 的）。
 */
@Composable
private fun VirtualDisplayPreviewSurface(
    session: VirtualDisplaySession,
    role: VirtualDisplaySession.PreviewRole,
    displayW: Int,
    displayH: Int,
    modifier: Modifier = Modifier,
) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SurfaceView(ctx).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        // 单一尺寸源：会话 open() 固定 1080×1920，并通过 UiState 上报。
                        // 这里按上报尺寸对齐 buffer，保证不裁切不黑块（不再各自写死数字）。
                        runCatching { holder.setFixedSize(displayW.coerceAtLeast(1), displayH.coerceAtLeast(1)) }
                        session.attachPreviewSurface(holder.surface, role)
                    }

                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) = Unit

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        session.detachPreviewSurface(holder.surface, role)
                    }
                })
            }
        },
        onRelease = { view ->
            // 宿主被 Compose 回收（滚动出屏/弹窗关闭/换会话）时兜底还回去，
            // 否则虚拟屏会一直往一块没人显示的 Surface 上画。
            runCatching { session.detachPreviewSurface(view.holder.surface, role) }
        },
    )
}
