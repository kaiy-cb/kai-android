package com.mobileagent.ui.chat

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DataUsage
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.TrackChanges
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.agent.AgentLevel
import com.mobileagent.agent.AgentLevels
import com.mobileagent.agent.SkillInvocation
import com.mobileagent.agent.AgentTeamStore
import com.mobileagent.agent.ChatMode
import com.mobileagent.data.repo.CommunityConfig
import com.mobileagent.agent.QueuedMessage
import com.mobileagent.agent.TodoItem
import com.mobileagent.agent.ToolCard
import com.mobileagent.agent.ToolStatus
import com.mobileagent.agent.TodoRowState
import com.mobileagent.agent.todoRowState
import com.mobileagent.llm.ModelInfo
import com.mobileagent.llm.ReasoningEffort
import com.mobileagent.tools.ApprovalMode
import com.mobileagent.ui.KaiHaptics
import com.mobileagent.ui.YoloConfirmDialog
import com.mobileagent.ui.components.KaiColors
import com.mobileagent.ui.components.KaiTag
import com.mobileagent.ui.components.KaiTopBar
import com.mobileagent.ui.components.KaiRunningDot
import com.mobileagent.ui.components.kaiPressable
import com.mobileagent.ui.theme.KaiMotion
import com.mobileagent.ui.theme.LocalKaiMotionEnabled
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.membership.MembershipViewModel
import com.mobileagent.ui.membership.isMembershipOnly
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import java.io.File

/**
 * 待发送图片：base64 只留在内存（发送时需要），**落盘路径**用于跨重建恢复。
 * 旧实现把 base64 直接放进 rememberSaveable → 4 张截图可超过 1MB Bundle 上限，
 * 后台/分屏保存状态时可能 TransactionTooLargeException（审计 P1-2）。现在 Bundle 只存路径。
 */
private data class PendingImage(
    val base64: String,
    val bitmap: ImageBitmap,
    /** cacheDir/pending-attachments 下的压缩图路径；未落盘（旧数据/异常）时为 null，不参与持久化。 */
    val path: String? = null,
)

/** 聊天里图片显示的最长边上限：原图直接解码在高端机上也可能吃几十 MB（一张 4000x3000 图 ≈ 48MB）。 */
private const val MAX_IMAGE_SIDE_PX = 1600

private fun decodeBase64Image(b64: String): ImageBitmap? = try {
    val bytes = Base64.decode(b64, Base64.DEFAULT)
    // 先只读尺寸，再按 2 的幂采样解码（inSampleSize）——多张图同时展示时内存差一个数量级
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
    while (maxSide > 0 && maxSide / sample > MAX_IMAGE_SIDE_PX) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
} catch (t: Throwable) {
    null
}

/** 内容区最大宽度（平板/横屏时居中，避免一行拉得太长）。 */
private val CONTENT_MAX_WIDTH = 780.dp

// ---------- 待发送附件的落盘 / 恢复（纯逻辑抽成 internal，便于单测） ----------

private const val PENDING_ATTACHMENT_DIR = "pending-attachments"

/** 残留附件文件保留 24h（用户选图后直接退出页面时靠它兜底清理）。 */
private const val PENDING_ATTACHMENT_TTL_MS = 24L * 60 * 60 * 1000

/** 只有真的写过盘的附件才进 Saver：Bundle 里只存路径，不存 base64。 */
internal fun pendingAttachmentPathsToPersist(paths: List<String?>): List<String> =
    paths.filterNotNull().filter { it.isNotBlank() }.distinct()

/** 恢复前筛选：路径仍存在才还原（缓存被清/文件被删时静默丢弃，避免坏条目）。 */
internal fun pendingAttachmentPathsToRestore(
    saved: List<String>,
    exists: (String) -> Boolean,
): List<String> = saved.filter { it.isNotBlank() && exists(it) }

private fun pendingAttachmentDir(context: Context): File =
    File(context.cacheDir, PENDING_ATTACHMENT_DIR).apply { runCatching { mkdirs() } }

/** 把压缩后的图片（base64）写到 cacheDir，返回路径；失败返回 null（图仍可发，只是不跨重建）。 */
private fun writePendingImageFile(context: Context, base64: String, index: Int): String? = runCatching {
    val file = File(pendingAttachmentDir(context), "img-${System.currentTimeMillis()}-$index.jpg")
    file.writeBytes(Base64.decode(base64, Base64.DEFAULT))
    file.absolutePath
}.getOrNull()

/** 从落盘路径恢复 PendingImage（重新 base64 编码，供发送使用）。 */
private fun readPendingImageFile(path: String): PendingImage? = runCatching {
    val bitmap = decodeImagePathCached(path) ?: return@runCatching null
    val bytes = File(path).readBytes()
    PendingImage(Base64.encodeToString(bytes, Base64.NO_WRAP), bitmap, path)
}.getOrNull()

/** 选图/回填时创建附件（IO 线程调用）：解码缩略图 + 落盘。 */
private fun createPendingImage(context: Context, base64: String, index: Int = 0): PendingImage? {
    val bitmap = decodeBase64Image(base64) ?: return null
    val path = writePendingImageFile(context, base64, index)
    return PendingImage(base64, bitmap, path)
}

private fun deletePendingAttachmentFiles(paths: List<String?>) {
    paths.forEach { p -> p?.let { runCatching { File(it).delete() } } }
}

/** 进聊天页清一次 24h 前的残留附件文件（用户选了图然后直接退出页面的场景）。 */
private fun prunePendingAttachmentDir(context: Context) {
    runCatching {
        val dir = pendingAttachmentDir(context)
        val cutoff = System.currentTimeMillis() - PENDING_ATTACHMENT_TTL_MS
        dir.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
    }
}

/**
 * 待发送图片的 Saveable：**只存落盘路径**（几十字节），恢复时按路径解码。
 * 不再把 base64 塞进 Bundle，避免 4 张截图触发 TransactionTooLargeException（审计 P1-2）。
 */
private val PendingImageListSaver = listSaver<SnapshotStateList<PendingImage>, String>(
    save = { list -> pendingAttachmentPathsToPersist(list.map { it.path }) },
    restore = { paths ->
        mutableStateListOf<PendingImage>().apply {
            pendingAttachmentPathsToRestore(paths) { path -> File(path).isFile }
                .forEach { path -> readPendingImageFile(path)?.let { add(it) } }
        }
    },
)

/**
 * 待发送文件附件的 Saveable：只存元数据（name / path / size）。
 * 内联文本内容（≤256KB）不跨重建保存——路径仍在，重新发送时模型依旧可以 read_file。
 */
private val FileAttachmentListSaver =
    listSaver<SnapshotStateList<com.mobileagent.data.repo.FileAttachment>, String>(
        save = { list ->
            list.map { f ->
                listOf(f.name, f.path.orEmpty(), f.size.toString()).joinToString("\u001F")
            }
        },
        restore = { encoded ->
            mutableStateListOf<com.mobileagent.data.repo.FileAttachment>().apply {
                encoded.forEach { row ->
                    val parts = row.split("\u001F")
                    val name = parts.getOrNull(0).orEmpty()
                    if (name.isNotBlank()) {
                        add(
                            com.mobileagent.data.repo.FileAttachment(
                                name = name,
                                path = parts.getOrNull(1)?.takeIf { it.isNotBlank() },
                                size = parts.getOrNull(2)?.toLongOrNull() ?: 0L,
                            ),
                        )
                    }
                }
            }
        },
    )

/**
 * 2026-11-20 性能：输入框文字从 ChatScreen 提升到独立状态持有者。
 *
 * 之前 `input` 直接放在 ChatScreen 里，每敲一个字都会让整个 ChatScreen 重组
 * （聊天列表、工具卡、运行状态、各个对话框全部跟着过一遍），低端机上就是"打字/点按钮都卡"。
 * 现在只有真正读它的输入卡片/内联补全重组。
 */
internal class ComposerTextState(initial: String = "") {
    var text by mutableStateOf(initial)
}

private val ComposerTextSaver = androidx.compose.runtime.saveable.Saver<ComposerTextState, String>(
    save = { it.text },
    restore = { ComposerTextState(it) },
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    onOpenSettings: () -> Unit,
    onOpenConversations: () -> Unit,
    onOpenPermissions: () -> Unit = {},
    /** 会员页入口（当前只在云同步入口使用；档位已无会员锁）。 */
    onOpenMembership: () -> Unit = {},
    /** 「使用说明」入口（2026-11-03 用户要求：只保留一份像文档一样的介绍）。 */
    onOpenGuide: () -> Unit = {},
    /** 宽屏双栏由外部指定宽度；手机上保持 fill。 */
    modifier: Modifier = Modifier,
    viewModel: ChatViewModel = hiltViewModel(),
    membershipViewModel: MembershipViewModel = hiltViewModel(),
    // 2026-10-30：实验开关关闭时，聊天里不再渲染对应的预览/虚拟屏卡片（功能未开启 = 不可用）
    settingsViewModel: com.mobileagent.ui.settings.SettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.ui.collectAsStateWithLifecycle()
    val lastRunStopped by viewModel.lastRunStopped.collectAsStateWithLifecycle()
    // 智能体团队工作台的实时状态：由 spawn_agents 工具在本地运行时写入。
    val teamRuns by AgentTeamStore.runs.collectAsStateWithLifecycle()
    val teamRun = state.conversationId?.let { teamRuns[it] }
    val settingsForm by settingsViewModel.form.collectAsStateWithLifecycle()
    // 会员状态：只用于界面引导（🔒 徽标 / 点未解锁档位跳会员页 / 权益失效回落标准档）。
    // 2026-11-15 无档位化：档位会员锁（expertUnlocked）已随选择入口移除；
    // 会员状态只在会员页/云同步等处消费。进入聊天页时补拉一次会员状态（失败不阻塞聊天）。
    LaunchedEffect(Unit) { membershipViewModel.refreshIfUnknown() }
    val pendingPlan by viewModel.pendingPlan.collectAsStateWithLifecycle()
    // 回到聊天页时，把当前话题拉回它自己的模型（设置页配中转站/改全局默认不会污染已有话题）
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                viewModel.enforceCurrentConversationModel()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val pendingApproval by viewModel.pendingApproval.collectAsStateWithLifecycle()
    val pendingQuestion by viewModel.pendingQuestion.collectAsStateWithLifecycle()
    val todos by viewModel.todos.collectAsStateWithLifecycle()
    // 计划模式：计划已生成、等用户确认才开始执行（2026-11-02 模式改造）
    val planReady by viewModel.planReady.collectAsStateWithLifecycle()
    // 目标模式：输入框上方常驻条（当前目标 + 计划进度，2026-11-02 用户要求）
    val goalUi by viewModel.goal.collectAsStateWithLifecycle()
    // 提示词优化（2026-11-02）：请求中转圈 + 候选结果（确认后才替换输入框）
    val promptOptimizing by viewModel.promptOptimizing.collectAsStateWithLifecycle()
    val promptSuggestion by viewModel.promptSuggestion.collectAsStateWithLifecycle()
    val promptOptimizeUsedContext by viewModel.promptOptimizeUsedContext.collectAsStateWithLifecycle()
    // 「能做什么」里点了示例任务 → 放进输入框（取走即清，不自动发送）
    LaunchedEffect(Unit) { viewModel.applyPendingCapabilityIdea() }
    val queued by viewModel.queued.collectAsStateWithLifecycle()
    val draft by viewModel.draft.collectAsStateWithLifecycle()
    val runningStatus by viewModel.runningStatus.collectAsStateWithLifecycle()
    val runStartAt by viewModel.runStartAt.collectAsStateWithLifecycle()
    // 本轮实际执行模式（自动档=解析后的档，如"自动→开发"）
    // 断点续跑：上次任务被进程打断时提示（只在没运行时显示）
    val pendingResume by viewModel.pendingResume.collectAsStateWithLifecycle()
    // P0.3 轮末「交付/改动」卡片：数据只来自 ViewModel 的单一读取路径（仓库内存优先、事件兜底）。
    // 运行中不显示；切会话时 ViewModel 已立刻清空，这里拿到的永远属于当前会话。
    val turnArtifacts by viewModel.turnArtifactsFlow.collectAsStateWithLifecycle()
    // 工具卡 diff 里的「回滚此文件」：把当前会话的回滚函数接到 UI 总线上
    androidx.compose.runtime.DisposableEffect(viewModel) {
        FileRollbackBus.handler = { path -> viewModel.rollbackFile(path) }
        onDispose { FileRollbackBus.handler = null }
    }

    // ---- 与 audit-message（Wave2 并行任务）的 ViewModel 契约（已在 ChatViewModel 落地）----
    //   ChatUiState.cancelling / ChatUiState.exportedFile（消费后 clearExportedFile()）
    //   DisplayItem.AssistantMsg.evidenceImages（本机路径）
    //   DraftMessage(text, images, files)（viewModel.draft 的类型，append 到草稿）
    val cancelling = state.cancelling
    val exportedFile = state.exportedFile

    // 「编辑重发」确认弹窗的待确认目标：messageId to 其后消息条数（删多少要如实告诉用户）
    var editResendTarget by remember { mutableStateOf<Pair<Long, Int>?>(null) }
    // 导出完成弹窗：从 VM 契约取到路径后**立即消费**（清空 VM），弹窗只由本地状态驱动——
    // 这样离开页面再回来不会重复弹（审计 P2-17）。
    var pendingExportPath by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(exportedFile) {
        exportedFile?.takeIf { it.isNotBlank() }?.let { path ->
            pendingExportPath = path
            viewModel.clearExportedFile()
        }
    }

    val listState = rememberLazyListState()

    // 告诉运行层「用户此刻真的在这个会话页面上」——任务完成时据此决定是否提醒
    // （本页被销毁 = 离开了聊天页，onDispose 会把标记清掉）
    DisposableEffect(state.conversationId) {
        viewModel.markViewing(state.conversationId)
        onDispose { viewModel.markViewing(null) }
    }

    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    // 预览卡（网页/后台虚拟屏）首次出现时滚到底：它们插在消息流末尾，
    // 不滚的话新 item 在屏幕外，用户会以为"没反应"（2026-10-30 真机反馈）。
    // 2026-11-01 审计 P2-2：改成**每个会话 + 每种卡片只自动滚一次**。卡片是 LazyColumn item，
    // 滚出视口会被销毁、滚回来会重新组合并再次触发 onShown；旧实现每次都把列表拽到底，
    // 用户开着预览卡时没法往上翻历史。rememberSaveable：旋转/恢复后也不会重复拽。
    val previewAutoScroll = rememberSaveable(
        state.conversationId,
        saver = PreviewAutoScrollSaver,
    ) { PreviewAutoScroll() }
    val scrollToPreviewOnce: (String) -> Unit = { kind ->
        val convId = state.conversationId ?: 0L
        if (previewAutoScroll.shouldScroll(kind, convId)) {
            scope.launch {
                // 首次组合时 LazyColumn 可能还没把这一帧的 item 计入 layoutInfo（total=0）：
                // 短暂等到布局就绪再滚，避免"闸门消费了但没滚"。delay 放在 runCatching 外面，
                // 免得上层取消（CancellationException）被当成"滚动失败"吞掉。
                var total = listState.layoutInfo.totalItemsCount
                val deadline = System.currentTimeMillis() + 1_000L
                while (total == 0 && System.currentTimeMillis() < deadline) {
                    delay(16)
                    total = listState.layoutInfo.totalItemsCount
                }
                if (total > 0) {
                    runCatching {
                        listState.scrollToItem(total - 1)
                        if (listState.canScrollForward) listState.scrollBy(200_000f)
                    }.onFailure { previewAutoScroll.release(kind, convId) }
                } else {
                    // 没滚成：退还这次机会，下次卡片重新出现时再试（不丢"首次滚到卡片"的体验）。
                    previewAutoScroll.release(kind, convId)
                }
            }
        }
    }
    // 2026-11-01：后台虚拟屏打开时自动滚到卡片 —— 卡片里的 SurfaceView 只有**被组合出来**时
    // 才会把宿主 Surface 交给会话（ROOT_MIRROR/H264 高分辨率预览依赖它；否则只能退回位图帧泵）。
    // 同时用户也能立刻看到后台画面。轮询比强依赖 session 单例更稳（ToolRegistry 懒加载）。
    LaunchedEffect(Unit) {
        var wasOpen = false
        while (true) {
            val st = com.mobileagent.execution.VirtualDisplaySession.instance?.uiState?.value
            val convId = state.conversationId ?: 0L
            val open = st != null && st.open && st.displayId >= 0 &&
                (st.ownerConversationId == 0L || convId == 0L || st.ownerConversationId == convId)
            if (open && !wasOpen) scrollToPreviewOnce("backdisplay")
            wasOpen = open
            delay(500)
        }
    }
    val context = LocalContext.current
    // 智能体团队快照挂在 filesDir：进入聊天页时初始化一次，重启后仍能回看上一轮团队。
    // 2026-11-10 性能：attach 会同步读取所有团队快照文件，放 IO 线程，避免拖慢新会话首帧。
    LaunchedEffect(context) {
        withContext(Dispatchers.IO) { AgentTeamStore.attach(context) }
    }
    val keyboard = LocalSoftwareKeyboardController.current
    // 2026-11-20 性能：输入文字状态从 ChatScreen 提升到独立状态持有者——
    // 每次敲字只重组输入卡片（以及内联补全），不再让整个 ChatScreen 跟着重组。
    val composerText = rememberSaveable(saver = ComposerTextSaver) { ComposerTextState() }
    // ✨ 优化提示词：点击后输入框先清空（用户要求），把原文暂存这里；
    // 失败/取消会原样放回，成功则用优化结果替换。
    var optimizeSource by rememberSaveable { mutableStateOf<String?>(null) }
    var showContextDialog by remember { mutableStateOf(false) }
    var modelSheet by remember { mutableStateOf(false) }
    var showNewConversation by remember { mutableStateOf(false) }
    // 本轮任务级回滚提示：任务结束后显示「本轮改动了 N 个文件 · 回滚」
    val rollbackInfo by viewModel.rollbackInfo.collectAsStateWithLifecycle()
    var showRollbackDialog by remember { mutableStateOf(false) }
    var confirmRegenerate by remember { mutableStateOf(false) }
    LaunchedEffect(state.running) {
        if (!state.running) viewModel.refreshRollback()
    }
    var forceScroll by remember { mutableStateOf(false) }
    // 附件选择跨重建不丢：Bundle 只存落盘路径（详见 PendingImageListSaver），恢复时按路径解码。
    val attachments = rememberSaveable(saver = PendingImageListSaver) { mutableStateListOf<PendingImage>() }
    val fileChips = rememberSaveable(saver = FileAttachmentListSaver) {
        mutableStateListOf<com.mobileagent.data.repo.FileAttachment>()
    }
    // 清理 24h 前的残留附件文件（用户选图后直接退出页面的场景）
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { prunePendingAttachmentDir(context) }
    }
    // 删图片时顺手删落盘文件，避免 cacheDir 里堆过期图
    val removeAttachment: (Int) -> Unit = { index ->
        attachments.getOrNull(index)?.path?.let { path ->
            runCatching { File(path).delete() }
        }
        if (index in attachments.indices) attachments.removeAt(index)
    }

    // 「编辑重发」回填：文本 + 附件（DraftMessage 契约：**append** 到用户已输入的草稿，
    // 不覆盖用户正在写的内容——审计 P2-15）
    LaunchedEffect(draft) {
        draft?.let { d ->
            composerText.text = when {
                d.text.isBlank() -> composerText.text
                composerText.text.isBlank() -> d.text
                else -> "${composerText.text} ${d.text}"
            }
            val restored = withContext(Dispatchers.IO) {
                d.images.mapIndexedNotNull { index, b64 ->
                    if (attachments.any { it.base64 == b64 }) null else createPendingImage(context, b64, index)
                }
            }
            restored.forEach { attachments.add(it) }
            d.files.forEach { f -> if (fileChips.none { it.name == f.name }) fileChips.add(f) }
            viewModel.consumeDraft()
        }
    }

    // 语音输入（内置离线识别，Vosk 中文小模型；不依赖系统/厂商识别服务）
    val voiceState by viewModel.voiceState.collectAsStateWithLifecycle()
    val voiceAmplitude by viewModel.voiceAmplitude.collectAsStateWithLifecycle()
    val voiceFinal by viewModel.voiceFinal.collectAsStateWithLifecycle()
    val ttsSpeaking by viewModel.ttsSpeaking.collectAsStateWithLifecycle()
    val ttsAvailable by viewModel.ttsAvailable.collectAsStateWithLifecycle()
    val restoreQueued by viewModel.restoreQueued.collectAsStateWithLifecycle()
    // 编辑排队消息 → 整条放回输入框（含附件）
    LaunchedEffect(restoreQueued) {
        restoreQueued?.let { item ->
            composerText.text = if (composerText.text.isBlank()) item.text else "${composerText.text} ${item.text}"
            val restored = withContext(Dispatchers.IO) {
                item.images.mapIndexedNotNull { index, b64 ->
                    if (attachments.any { it.base64 == b64 }) null else createPendingImage(context, b64, index)
                }
            }
            restored.forEach { attachments.add(it) }
            item.files.forEach { f -> if (fileChips.none { it.name == f.name }) fileChips.add(f) }
            viewModel.consumeRestoredQueued()
        }
    }
    val micPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            viewModel.startVoiceInput()
        } else {
            Toast.makeText(context, "需要「麦克风」权限才能使用语音输入", Toast.LENGTH_LONG).show()
        }
    }
    val startVoice: () -> Unit = {
        if (voiceState is com.mobileagent.voice.VoiceInputController.State.Listening) {
            viewModel.stopVoice()
        } else {
            // 用户开口说话 → 先停掉正在播报的回答（否则麦克风会把 TTS 声音也录进去）
            viewModel.stopSpeaking()
            micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
        }
    }
    // 一句话识别完成 → 追加到输入框（消费后调 consumeVoiceFinal，避免重入页面重复注入）
    LaunchedEffect(voiceFinal) {
        voiceFinal?.let { (seq, text) ->
            viewModel.consumeVoiceFinal(seq)
            if (settingsForm.continuousVoice && text.isNotBlank()) {
                // 连续语音（用户显式开启）：说完直接发，省掉"点发送"这一步
                viewModel.send(text)
                // 与键盘发送同款：新消息发出强制贴底（2026-11-19 补——此前语音路径漏了）
                forceScroll = true
            } else {
                composerText.text = if (composerText.text.isBlank()) text else "${composerText.text} $text"
            }
        }
    }

    // 一轮任务结束：可选自动朗读 + 连续语音自动重新聆听（2026-11-11）
    var prevRunning by remember { mutableStateOf(state.running) }
    LaunchedEffect(state.running) {
        val justFinished = prevRunning && !state.running
        prevRunning = state.running
        if (!justFinished) return@LaunchedEffect
        if (settingsForm.ttsEnabled && settingsForm.ttsAutoSpeak) {
            val lastText = state.items
                .lastOrNull { it is DisplayItem.AssistantMsg }
                ?.let { (it as DisplayItem.AssistantMsg).text }
            if (!lastText.isNullOrBlank()) viewModel.speak(lastText)
        }
        if (settingsForm.continuousVoice && settingsForm.voiceInputEnabled) {
            viewModel.startVoiceInput()
        }
    }

    // 语音状态对话框：下载模型 / 失败提示 / 聆听中
    // 「后台下载」后不再弹出下载对话框，但下载继续、完成后自动进入聆听
    var voiceDialogDismissed by remember { mutableStateOf(false) }
    LaunchedEffect(voiceState) {
        if (voiceState !is com.mobileagent.voice.VoiceInputController.State.Downloading &&
            voiceState !is com.mobileagent.voice.VoiceInputController.State.NeedsModel
        ) {
            voiceDialogDismissed = false
        }
    }
    when (val vs = voiceState) {
        is com.mobileagent.voice.VoiceInputController.State.NeedsModel ->
            if (!voiceDialogDismissed) {
                VoiceModelDialog(
                    downloading = null,
                    onDownload = { viewModel.downloadVoiceModel() },
                    onDismiss = { voiceDialogDismissed = true },
                )
            }

        is com.mobileagent.voice.VoiceInputController.State.Downloading ->
            if (!voiceDialogDismissed) {
                VoiceModelDialog(
                    downloading = vs.downloadedMb to vs.totalMb,
                    onDownload = {},
                    onDismiss = { voiceDialogDismissed = true },
                )
            }

        is com.mobileagent.voice.VoiceInputController.State.Failed ->
            AlertDialog(
                onDismissRequest = { viewModel.stopVoice() },
                icon = { Icon(Icons.Default.Mic, contentDescription = null) },
                title = { Text("语音识别不可用") },
                text = { Text(vs.message) },
                confirmButton = {
                    TextButton(onClick = {
                        viewModel.stopVoice()
                        viewModel.downloadVoiceModel()
                    }) { Text("重新下载模型") }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.stopVoice() }) { Text("关闭") }
                },
            )

        else -> Unit
    }

    // 自适应：宽屏（平板/横屏）限制内容宽度并居中
    val configuration = LocalConfiguration.current
    val adaptiveModifier = if (configuration.screenWidthDp >= 600) {
        Modifier
            .widthIn(max = CONTENT_MAX_WIDTH)
            .fillMaxWidth()
    } else {
        Modifier.fillMaxWidth()
    }

    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(4),
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            // 逐张：加载压缩 base64 → 解码缩略图 → 落盘（落盘才能跨重建恢复且不塞 Bundle）
            uris.take(4).forEachIndexed { index, uri ->
                val b64 = viewModel.loadImage(uri) ?: return@forEachIndexed
                val pending = withContext(Dispatchers.IO) { createPendingImage(context, b64, index) }
                if (pending != null) attachments.add(pending)
            }
        }
    }

    // 文件选择（任意类型、可多选）：作为附件挂在消息上，内容不进输入框。
    // 2026-11-18 改用 GET_CONTENT：系统 chooser 会列出 MT 管理器等第三方文件管理器
    // （用户需求：不走系统 DocumentsUI，能跳第三方选）。见 [ThirdPartyFilePickContract]。
    val filePicker = rememberLauncherForActivityResult(
        ThirdPartyFilePickContract(),
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            var okCount = 0
            uris.forEach { uri ->
                viewModel.loadFileAttachment(uri)?.let {
                    fileChips.add(it)
                    okCount++
                }
            }
            Toast.makeText(
                context,
                if (okCount > 0) "已附加 $okCount 个文件" else "文件读取失败",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    // 同一轮的连续助手消息合并成一个展示块（一轮一个「已完成」标题，点开看工具/文件明细）。
    // ⚠️ LazyColumn 渲染的是合并后的 displayItems，滚动/锚点/可见项下标必须全部用它，
    // 不能再用 state.items 的原始下标（合并后数量更少，越界会让列表滚到空白处 → 界面闪白）。
    val displayItems = remember(state.items) { mergeAssistantRuns(state.items) }
    val lastTextLength = (displayItems.lastOrNull() as? DisplayItem.AssistantMsg)?.text?.length ?: 0
    // 历史消息的思考正文是懒加载的：没加载时用 thinkingLength（DB 长度）判断"有没有新思考"，
    // 这样运行结束前后自动跟随的逻辑不变。
    val lastThinkingLength = (displayItems.lastOrNull() as? DisplayItem.AssistantMsg)
        ?.let { it.thinking?.length ?: it.thinkingLength } ?: 0
    // 工具/云端进度变化也要触发贴底（2026-11-09）：旧实现只看正文/Thinking 长度，
    // 工具输出增长（上传进度、编译日志）不改变 items.size，用户会错过最新工具状态。
    val lastToolTick = remember(displayItems) {
        val tools = (displayItems.lastOrNull() as? DisplayItem.AssistantMsg)?.tools.orEmpty()
        if (tools.isEmpty()) 0L else {
            tools.size.toLong() * 1_000_000L +
                tools.sumOf { (it.output?.length ?: 0).toLong() } +
                tools.count { it.status == ToolStatus.RUNNING }.toLong() * 10_000_000L
        }
    }

    // ---- Bug 2：按「消息 ID」记住并恢复每个会话的滚动位置 ----
    // 锚点（key + 偏移）存在 ViewModel 里：切到会话列表时本页会销毁重建，remember 存不住。
    // 用消息 key（u{id}/a{id}）而不是下标：下标会随消息增删漂移。
    var pendingRestore by remember { mutableStateOf(true) }

    // 多选删除 / 引用回复：选中集合与长按菜单目标
    var selectedMessageIds by remember(state.conversationId) { mutableStateOf<Set<Long>>(emptySet()) }
    var confirmDeleteSelected by remember { mutableStateOf(false) }
    // 目标模式常驻条：编辑目标 / 删除目标（2026-11-02：用户要求支持暂停、编辑、删除）
    var goalEditText by remember { mutableStateOf<String?>(null) }
    var confirmDeleteGoal by remember { mutableStateOf(false) }
    // 运行中「方向不对」快捷纠正
    var correcting by remember { mutableStateOf(false) }
    var correctionText by remember { mutableStateOf("") }

    // 云端繁忙：只给两个选择（继续等 / 使用本地环境），不做付费插队。
    // 每张繁忙卡只弹一次；用户选择后把选择结果发回给模型继续做。

    // ---- 自动跟随（Codex / Claude 式）----
    // 默认贴底跟随新内容；只有「用户真的用手拖动列表」才暂停，滚回底部或再次发送即恢复。
    // 之前拿 atBottom（= 还能不能往下滚）当跟随条件是错的：流式期间内容每帧都在长，
    // 这个值会瞬间变 true，跟随就断在半路——表现就是"回答都出来了却不自动滚"。
    var userPausedFollow by remember { mutableStateOf(false) }
    var programmaticScroll by remember { mutableStateOf(false) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .collect { inProgress ->
                // 自己发起的贴底滚动不算"用户上滑"
                if (inProgress && !programmaticScroll) userPausedFollow = true
            }
    }
    LaunchedEffect(listState) {
        snapshotFlow { !listState.canScrollForward }.distinctUntilChanged().collect { atEnd ->
            if (atEnd) userPausedFollow = false
        }
    }
    LaunchedEffect(state.conversationId) {
        pendingRestore = true
        forceScroll = false
    }

    // 消息到位后按 key 恢复；没有记录（或那条消息已被「编辑重发」删掉）则贴底显示最新消息
    LaunchedEffect(displayItems, pendingRestore, state.conversationId) {
        if (!pendingRestore || displayItems.isEmpty()) return@LaunchedEffect
        val anchor = viewModel.scrollAnchorFor(state.conversationId)
        val index = resolveAnchorIndex(displayItems.map { it.key }, anchor)
        programmaticScroll = true
        try {
            if (index != null) {
                listState.scrollToItem(index, anchor?.offset ?: 0)
                // 恢复到历史中间 → 视为"用户停在历史里"，别被新内容拽走
                userPausedFollow = index != displayItems.lastIndex
            } else {
                listState.scrollToItem(displayItems.lastIndex)
                if (listState.canScrollForward) listState.scrollBy(200_000f)
                userPausedFollow = false
            }
        } finally {
            // 协程可能被取消（items 变化会重启本 effect）：标志必须复位，否则后续
            // "用户上滑暂停跟随"会被误判（审计 P1-13）。
            programmaticScroll = false
        }
        pendingRestore = false
        traceScroll(context, "restore idx=${index ?: -1} paused=$userPausedFollow")
    }

    // 持续上报当前会话的首条可见消息；恢复完成前不上报，避免把"刚进来时的位置"当成锚点覆盖掉
    LaunchedEffect(listState, state.conversationId, pendingRestore) {
        if (pendingRestore) return@LaunchedEffect
        val convId = state.conversationId ?: return@LaunchedEffect
        snapshotFlow {
            val info = listState.layoutInfo.visibleItemsInfo.firstOrNull()
            val key = info?.let { displayItems.getOrNull(it.index)?.key }
            if (key == null || info == null) null else ScrollAnchor(key, info.offset)
        }.filterNotNull().distinctUntilChanged().collect { anchor ->
            viewModel.rememberScrollAnchor(convId, anchor)
        }
    }

    // 新内容到达 / 任务起止 → 贴底。
    // 用瞬时滚动（不用 animate）：流式期间每个增量都会重启本协程，动画被打断就停在半路；
    // 并且先 scrollToItem 到最后一条，再用 scrollBy 把剩余可滚动量滚掉——
    // 只 scrollToItem 的话，长回复只是把"开头"顶到屏幕上沿，最新内容仍在屏幕外。
    LaunchedEffect(displayItems.size, lastTextLength, lastThinkingLength, lastToolTick, state.running, runStartAt) {
        if (pendingRestore || displayItems.isEmpty()) return@LaunchedEffect
        if (userPausedFollow && !forceScroll) {
            traceScroll(context, "skip paused items=${displayItems.size} len=$lastTextLength")
            return@LaunchedEffect
        }
        programmaticScroll = true
        try {
            listState.scrollToItem(displayItems.lastIndex)
            if (listState.canScrollForward) listState.scrollBy(200_000f)
        } finally {
            // 同 restore：token 级重启会取消本协程，标志不能留在 true（审计 P1-13）
            programmaticScroll = false
        }
        forceScroll = false
        // 只在任务结束时落一行（流式期间每帧都写会把文件刷爆）
        if (!state.running) {
            traceScroll(
                context,
                "end items=${displayItems.size} canFwd=${listState.canScrollForward}",
            )
        }
    }
    // 任务结束（起点归零）且用户没有手动上滑 → 强制贴底一次，保证能立刻看到回答
    LaunchedEffect(runStartAt) {
        if (runStartAt == 0L && state.items.isNotEmpty() && !userPausedFollow) {
            forceScroll = true
        }
    }

    // 内联 / 补全状态由子组件自己订阅（见 InlineSkillPickerSection），这里不读输入文字。

    // @ 引用文件补全：输入末尾的 @token 匹配工作区文件索引
    val fileIndex by viewModel.fileIndex.collectAsStateWithLifecycle()
    LaunchedEffect(state.workspace) { viewModel.refreshFileIndex() }

    // 子代理面板数据：从当前会话的工具卡里解析（运行中是流式过程，结束后是汇总报告）。
    // 用户要求：像桌面 Agent 一样「常驻显示有哪些子代理、点进去看它干了什么」。
    val subagentTasks = remember(state.items) {
        val cards = state.items.filterIsInstance<DisplayItem.AssistantMsg>().flatMap { it.tools }
        SubagentDigest.fromToolCards(cards)
    }
    // 同一轮的连续助手消息合并成一个展示块（已在上面定义 displayItems；这里只取实时 key）
    val lastLiveKey = remember(displayItems) {
        displayItems.lastOrNull { it is DisplayItem.AssistantMsg && it.live }?.key
    }
    var openSubagentIndex by remember { mutableStateOf<Int?>(null) }
    // 智能体团队工作台（新）：从顶部团队条点开，展示总控/任务板/交接消息。
    var showTeamWorkbench by rememberSaveable(state.conversationId) { mutableStateOf(false) }
    // 2026-11-20：输入框 "+" → 技能 改成圆圈多选；再次打开继续叠加（不覆盖已选）
    var skillMultiOpen by rememberSaveable(state.conversationId) { mutableStateOf(false) }
    LaunchedEffect(subagentTasks) {
        openSubagentIndex?.let { idx ->
            if (subagentTasks.none { it.index == idx }) openSubagentIndex = null
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            Column {
                KaiTopBar(
                    title = if (!state.conversationLoaded) "加载中…" else state.title,
                    onBack = onOpenConversations,
                    subtitle = state.workspace
                        ?.substringAfterLast('/')
                        ?.takeIf { it.isNotBlank() },
                    actions = {
                        IconButton(onClick = { showNewConversation = true }) {
                            Icon(Icons.Default.Add, contentDescription = "新对话")
                        }
                        IconButton(onClick = onOpenSettings) {
                            Icon(Icons.Default.Settings, contentDescription = "设置")
                        }
                    },
                )
                // 2026-11-15 无档位化：运行档位细条（本轮/下轮 chip）已移除——执行深度
                // 由客户端按任务自动解析，不再向用户暴露档位概念。
                // 智能体团队条：本会话的团队运行（含角色/任务板/交接）常驻在标题栏下方；
                // 没有团队数据时退回旧的子代理条，保证历史工具卡仍可看。
                if (teamRun != null) {
                    AgentTeamDock(run = teamRun, onOpen = { showTeamWorkbench = true })
                } else if (subagentTasks.isNotEmpty()) {
                    SubagentDock(
                        tasks = subagentTasks,
                        onOpen = { task -> openSubagentIndex = task.index },
                    )
                }
            }
        },
        bottomBar = {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.TopCenter,
            ) {
            // 2026-11-03（线上用户反馈）：小窗/分屏切回全屏后，输入区偶尔被撑得特别高。
            // 现在只加“一份”底部内边距：键盘可见取键盘高度（已含导航栏），否则取导航栏高度；
            // 既不叠加 navigationBarsPadding+imePadding，也不依赖 isImeVisible 的单次读取
            // （部分机型/窗口模式下它可能短暂为 false，导致输入框被键盘盖住）。
            val density = LocalDensity.current
            val imeBottomPx = WindowInsets.ime.getBottom(density)
            val navBottomPx = WindowInsets.navigationBars.getBottom(density)
            val composerBottomPadding = with(density) {
                // 2026-11-05 用户反馈输入框偏上：在安全区内再往下让 12dp，
                // 仍保留导航栏/键盘避让，不压到手势区。
                (maxOf(imeBottomPx, navBottomPx) - 12.dp.toPx())
                    .coerceAtLeast(0f)
                    .toDp()
            }
            Column(
                modifier = adaptiveModifier.padding(bottom = composerBottomPadding),
            ) {
                // ① 需要用户拍板的卡片（审批/提问）**不进限高滚动区**：
                // 它们的"允许/拒绝/确认"是阻塞任务的关键操作，必须始终可见；
                // 卡片内部自己把长文本放进限高滚动区、按钮固定在卡片底部（详见 ApprovalBar/QuestionCard）。
                if (pendingApproval != null || pendingQuestion != null) {
                    PendingActionHint(
                        hasApproval = pendingApproval != null,
                        hasQuestion = pendingQuestion != null,
                    )
                }
                pendingApproval?.let { pending ->
                    ApprovalBar(
                        pending = pending,
                        onApprove = { viewModel.approveTool(pending) },
                        onReject = { viewModel.rejectTool(pending) },
                        onRejectWithNote = { note -> viewModel.rejectToolWithNote(pending, note) },
                        onApproveAndRemember = { viewModel.approveToolAndRemember(pending) },
                        onStopTask = { viewModel.stop() },
                    )
                }
                pendingQuestion?.let { question ->
                    QuestionCard(pending = question, onAnswer = { viewModel.answerQuestion(question, it) })
                }
                // ② 列表型/提示型内容：限高 160dp + 内部滚动（回滚条 / 技能补全 / @ 文件补全）。
                // 它们不是阻塞操作，被裁掉也能滚动看到；不再和审批/提问抢同一块限高空间。
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 160.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    // 本轮任务级回滚：**任务结束后 + 真的改过文件**才显示入口。
                    // - 运行中：清单还没写完，提前显示会像"正在跑却说任务已结束"；
                    // - 纯聊天没改文件：没有可回滚的东西，每轮弹「本轮任务已结束」只是噪声（用户反馈）。
                    if (!state.running) {
                        rollbackInfo?.takeIf { it.filesChanged > 0 }?.let { info ->
                            RollbackBanner(
                                filesChanged = info.filesChanged,
                                onOpen = { showRollbackDialog = true },
                                onDismiss = { viewModel.dismissRollback() },
                            )
                        }
                    }
                    // 运行状态已并入输入卡片顶部（见 ChatInputArea），不再单独浮在输入框上方
                    // 2026-11-20 性能：内联补全只订阅输入文字，敲字时不在整屏范围重组。
                    InlineSkillPickerSection(composer = composerText, skills = state.skills)
                    // @ 文件引用补全：@token 有匹配或无工作区时提示
                    FileMentionSection(
                        composer = composerText,
                        fileIndex = fileIndex,
                        workspace = state.workspace,
                    )
                } // end 列表型内容限高区
                    // 运行时缺权限：只在工具真实失败后弹一次，说明"要做什么、需要哪个权限"；
                    // 用户可以去开启，也可以先跳过（跳过就按真实失败继续，不伪装成功）。
                    state.permissionRequest?.let { request ->
                        AlertDialog(
                            onDismissRequest = { viewModel.dismissPermissionRequest() },
                            title = { Text("要完成这个任务，需要「" + request.kind.title + "」") },
                            text = {
                                Text(
                                    request.reason + "\n\n" + request.kind.why +
                                        "\n\n开启后回来重试即可继续；暂时不想开也可以先跳过。",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    viewModel.dismissPermissionRequest()
                                    when (request.kind) {
                                        com.mobileagent.service.PermissionKind.SCREEN_CONTROL ->
                                            com.mobileagent.ui.permissions.PermissionIntents.accessibility(context)

                                        com.mobileagent.service.PermissionKind.FILE_ACCESS ->
                                            com.mobileagent.ui.permissions.PermissionIntents.allFiles(context)
                                    }
                                }) { Text("去开启") }
                            },
                            dismissButton = {
                                TextButton(onClick = { viewModel.dismissPermissionRequest() }) {
                                    Text("先跳过")
                                }
                            },
                        )
                    }
                    // 没配置 AI 服务就点发送：明确弹窗告诉他"必须配置"，并给直达入口。
                    if (state.configRequired) {
                        AlertDialog(
                            onDismissRequest = { viewModel.dismissConfigRequired() },
                            title = { Text("需要先配置 AI 服务") },
                            text = {
                                Text(
                                    "还没有配置 AI 服务，无法发送消息或执行任务。\n\n" +
                                        "请先到「我的 → 模型与渠道」选择供应商并填写 API Key。不配置就无法使用对话和任务。",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    viewModel.dismissConfigRequired()
                                    onOpenSettings()
                                }) { Text("去配置") }
                            },
                            dismissButton = {
                                TextButton(onClick = { viewModel.dismissConfigRequired() }) {
                                    Text("知道了")
                                }
                            },
                        )
                    }
                    // 计划模式确认条：只读探查结束、计划已生成，用户点「开始执行」才真正动手。
                    planReady?.let { plan ->
                        PlanReadyBar(
                            goal = plan.goal,
                            steps = plan.steps,
                            onStart = { viewModel.startPlanExecution() },
                            onAdjust = { viewModel.dismissPlanConfirm() },
                        )
                    }
                    // 输入卡片上方：计划/目标模式标识（独立成件，不被输入内容挤压）
                    when (state.mode) {
                        // 目标模式：常驻条显示"进行中的目标 + 计划进度"，随时知道在完成哪个目标。
                        ChatMode.GOAL -> GoalBar(
                            goal = goalUi,
                            running = state.running,
                            onPause = { viewModel.pauseGoalRun() },
                            onEdit = { goalEditText = goalUi?.text ?: "" },
                            onDelete = { confirmDeleteGoal = true },
                        )
                        ChatMode.PLAN -> Unit
                        ChatMode.DEFAULT -> Unit
                    }
                    if (selectedMessageIds.isNotEmpty()) {
                        MessageSelectionBar(
                            count = selectedMessageIds.size,
                            onDelete = { confirmDeleteSelected = true },
                            onClear = { selectedMessageIds = emptySet() },
                        )
                    }
                    // 断点续跑：上次任务被系统杀进程/App 退出打断，给用户一键继续。
                    if (!state.running) {
                        pendingResume?.let { journal ->
                            ResumeRunBanner(
                                journal = journal,
                                onResume = { viewModel.resumeInterruptedRun() },
                                onDismiss = { viewModel.dismissResume() },
                            )
                        }
                    }
                    // 会员引导（2026-11-16 用户拍板 A 方案）：只在「云端能力被会员门禁拦下」时出现一次，
                    // 一条会话内可关掉；不打断输入、不常驻、不弹窗。
                    val cloudGateHit = remember(state.items) {
                        state.items.any { item ->
                            item is DisplayItem.AssistantMsg && item.tools.any { t ->
                                t.output?.contains("云端环境是会员功能") == true
                            }
                        }
                    }
                    var cloudUpsellDismissed by rememberSaveable(state.conversationId) { mutableStateOf(false) }
                    if (cloudGateHit && !cloudUpsellDismissed) {
                        CloudUpsellCard(
                            onOpen = {
                                cloudUpsellDismissed = true
                                onOpenMembership()
                            },
                            onDismiss = { cloudUpsellDismissed = true },
                        )
                    }
                    ChatInputArea(
                        composer = composerText,
                        canSend = state.canSend,
                        running = state.running,
                        cancelling = cancelling,
                        runningStatus = runningStatus,
                        // 任务清单与输入框同一张卡片：面板渲染在卡片内部（见 ChatInputArea）
                        todos = todos,
                        todosInterrupted = !state.running && todos.isNotEmpty(),
                        answeringQuestion = pendingQuestion != null,
                        attachments = attachments,
                        fileChips = fileChips,
                        queued = queued,
                        mode = state.mode,
                        state = state,
                        runStartAt = runStartAt,
                        onCorrectDirection = {
                            correctionText = ""
                            correcting = true
                        },
                        onSetApprovalMode = viewModel::setApprovalMode,
                        onPickSkill = { skillMultiOpen = true },
                        onRemoveQueued = viewModel::removeQueued,
                        onSendQueuedNow = viewModel::sendQueuedNow,
                        onGuideQueued = viewModel::guideQueued,
                        onEditQueued = viewModel::editQueued,
                        onStartVoice = startVoice,
                        voiceState = voiceState,
                        voiceAmplitude = voiceAmplitude,
                        onStopVoice = { viewModel.stopVoice() },
                        onTogglePlanMode = {
                            viewModel.setMode(
                                if (state.mode == ChatMode.PLAN) ChatMode.DEFAULT else ChatMode.PLAN,
                            )
                        },
                        onToggleGoalMode = {
                            viewModel.setMode(
                                if (state.mode == ChatMode.GOAL) ChatMode.DEFAULT else ChatMode.GOAL,
                            )
                        },
                        onPickImage = {
                            imagePicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        },
                        onPickFile = {
                            filePicker.launch("*/*")
                        },
                        onOpenContext = {
                            viewModel.refreshContextUsage()
                            showContextDialog = true
                        },
                        onOpenModel = { modelSheet = true },
                        onExitMode = { viewModel.setMode(ChatMode.DEFAULT) },
                        onCompactNow = { viewModel.manualCompact() },
                        onFork = { viewModel.forkConversation() },
                        onExport = { viewModel.exportConversation() },
                        onRemoveImage = removeAttachment,
                        onRemoveFile = { index -> if (index in fileChips.indices) fileChips.removeAt(index) },
                        onSend = {
                            val text = composerText.text
                            val images = attachments.map { it.base64 }
                            val files = fileChips.toList()
                            if (viewModel.send(text, images, files, pendingQuestion)) {
                                // 发送成功：输入框/附件清空，同时删掉落盘的临时图（不让 cacheDir 堆积）
                                composerText.text = ""
                                deletePendingAttachmentFiles(attachments.map { it.path })
                                attachments.clear()
                                fileChips.clear()
                                KaiHaptics.sent(haptics)
                                forceScroll = true
                                // 发送后收起键盘：任务开始时用户通常是在看输出，而不是继续打字
                                keyboard?.hide()
                            }
                        },
                        onStop = viewModel::stop,
                        onEnhance = {
                            if (composerText.text.isNotBlank() && !promptOptimizing) {
                                val source = composerText.text
                                optimizeSource = source
                                composerText.text = ""
                                viewModel.optimizePrompt(source)
                            }
                        },
                        enhancing = promptOptimizing,
                        // 语音输入默认开启：用户可在设置里关闭；关闭后才隐藏麦克风
                        voiceInputEnabled = settingsForm.voiceInputEnabled,
                    )
                    SkillMultiDialogSection(
                        open = skillMultiOpen,
                        composer = composerText,
                        skills = state.skills,
                        onDismiss = { skillMultiOpen = false },
                    )
                }
            }
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(modifier = adaptiveModifier.fillMaxHeight()) {
                // 运行中：顶部一条流动光带（Eta 式"边缘流光"的轻量版，只提示"它正在干活"）
                RunEdgeGlow(active = state.running)
                // 计划模式：常驻横幅（2026-11-03 用户反馈：不要输入框上的小椭圆，要一个明确的模式条）
                AnimatedVisibility(visible = state.mode == ChatMode.PLAN) {
                    PlanModeBanner(onExit = { viewModel.setMode(ChatMode.DEFAULT) })
                }
                state.notice?.let { notice ->
                    NoticeBanner(notice, onDismiss = viewModel::dismissNotice)
                }
                if (displayItems.isEmpty()) {
                    if (!state.messagesLoaded) {
                        // 消息还没加载完：骨架态（不要画"空会话/未配置"误导用户）
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) { CircularProgressIndicator(strokeWidth = 2.dp) }
                    } else {
                    EmptyState(
                        configured = state.configured,
                        onOpenSettings = onOpenSettings,
                        onOpenGuide = onOpenGuide,
                        onPickTip = { tip ->
                            composerText.text = tip
                            KaiHaptics.tick(haptics)
                        },
                    )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        itemsIndexed(displayItems, key = { _, item -> item.key }) { index, item ->
                            // A5：新消息/会话项平滑入场；流式中的最后一条不做 placement 动画
                            // （内容每帧都在变，placement 动画反而会抖）
                            val placement = if (item is DisplayItem.AssistantMsg && item.live && state.running) {
                                Modifier
                            } else {
                                Modifier.animateItem()
                            }
                            val msgId = when (item) {
                                is DisplayItem.UserMsg -> item.messageId
                                is DisplayItem.AssistantMsg -> item.messageId
                                else -> 0L
                            }
                            val selected = msgId > 0L && msgId in selectedMessageIds
                            val interaction = if (msgId > 0L) {
                                Modifier.pointerInput(msgId, selectedMessageIds.isEmpty()) {
                                    detectTapGestures(
                                        onTap = {
                                            if (selectedMessageIds.isNotEmpty()) {
                                                selectedMessageIds = if (msgId in selectedMessageIds) {
                                                    selectedMessageIds - msgId
                                                } else {
                                                    selectedMessageIds + msgId
                                                }
                                            }
                                        },
                                        onLongPress = {
                                            selectedMessageIds = setOf(msgId)
                                        },
                                    )
                                }
                            } else {
                                Modifier
                            }
                            Box(
                                // 移除逐条 animateContentSize：流式期间尺寸每帧变化会让布局动画
                                // 永不收敛，长列表滚动纯开销（审计 P1-1）；animateItem 已够。
                                modifier = placement
                                    .then(interaction)
                                    .then(
                                        if (selected) {
                                            Modifier.border(
                                                2.dp,
                                                MaterialTheme.colorScheme.primary,
                                                RoundedCornerShape(12.dp),
                                            )
                                        } else {
                                            Modifier
                                        },
                                    ),
                            ) {
                                when (item) {
                                    is DisplayItem.UserMsg -> UserBubbleEntrance(
                                        animate = shouldAnimateUserMessage(
                                            createdAt = item.createdAt,
                                            isLast = item.key == displayItems.lastOrNull()?.key,
                                        ),
                                    ) {
                                        UserBubble(
                                            text = item.text,
                                            images = item.images,
                                            files = item.files,
                                            // 运行中也可编辑重发（会先停止任务）：不再常显铅笔，
                                            // 收进「更多操作」菜单 + 确认弹窗，防止一键删后续消息。
                                            canEdit = true,
                                            onEditResend = {
                                                editResendTarget = item.messageId to (displayItems.size - index - 1)
                                            },
                                            onMore = { selectedMessageIds = setOf(item.messageId) },
                                        )
                                    }

                                    is DisplayItem.AssistantMsg -> AssistantBlock(
                                        messageId = item.messageId,
                                        onMore = { selectedMessageIds = setOf(item.messageId) },
                                        text = item.text,
                                        thinking = item.thinking,
                                        // 思考链正文不随消息列表加载：只带字符数，首次展开时才懒加载
                                        thinkingLength = item.thinkingLength,
                                        onLoadThinking = viewModel::loadThinking,
                                        tools = item.tools,
                                        live = item.live,
                                        running = state.running,
                                        statusText = runningStatus,
                                        // 用户主动停止后的活动头显示「已停止」（不是「已完成」）
                                        stopped = lastRunStopped &&
                                            !state.running &&
                                            item.key == displayItems.lastOrNull()?.key,
                                        // 运行中只在最后一段显示"正在执行"活动头，避免每步一条重复标题
                                        isLastLive = item.key == lastLiveKey,
                                        stats = item.stats,
                                        deliverables = item.deliverables,
                                        // 工具验证截图/证据图（本机路径）：回答下方缩略图 + 全屏查看
                                        evidenceImages = item.evidenceImages,
                                        groupKey = item.key,
                                        // 只有"最后一条 + 已结束"的回答才给重新生成，避免历史消息上误导
                                        canRegenerate = item.key == displayItems.lastOrNull()?.key &&
                                            !state.running && !item.live,
                                        onRegenerate = { confirmRegenerate = true },
                                        // 回答朗读（2026-11-11）：设备有 TTS 且用户没关才显示
                                        ttsEnabled = settingsForm.ttsEnabled && ttsAvailable,
                                        ttsSpeaking = ttsSpeaking,
                                        onSpeak = { viewModel.speak(item.text) },
                                        onStopSpeaking = { viewModel.stopSpeaking() },
                                    )

                                    is DisplayItem.ErrorMsg -> ErrorBlock(
                                        text = item.text,
                                        // 只有"最后一条 + 不在运行"才给重试入口，避免历史错误上出现误导按钮
                                        canRetry = item.key == displayItems.lastOrNull()?.key && !state.running,
                                        canContinue = item.canContinue,
                                        onContinue = viewModel::continueLast,
                                        onRetry = viewModel::retryLast,
                                        raw = item.raw,
                                        onSwitchChannel = viewModel::switchChannelAndRetry,
                                    )
                                    is DisplayItem.NoticeMsg -> NoticeDivider(item.text)
                                }
                            }
                        }
                        // 「等首个 token / 需求理解」的占位放**助手回复位**（Codex 式）：
                        // 旧实现只有输入框上方那行 RunStatusLine，用户反馈"消息下面没有思考标识"。
                        if (state.running && displayItems.lastOrNull() !is DisplayItem.AssistantMsg) {
                            item(key = "assistant-thinking-placeholder") {
                                AssistantThinkingPlaceholder(runningStatus)
                            }
                        }
                        // 网页内联预览：放在消息流末尾（跟着聊天一起滚），不再固定占住输入区上方的视野。
                        // 2026-10-30：按会话过滤（多会话并行时不串台）；实验开关关闭时整块不渲染。
                        if (settingsForm.inlineBrowserPreview) {
                            item(key = "browser-inline-preview") {
                                BrowserPreviewCard(
                                    conversationId = state.conversationId ?: 0L,
                                    onFullscreen = rememberBrowserFullscreenAction(),
                                    onClose = rememberBrowserCloseAction(),
                                    onShown = { scrollToPreviewOnce("browser") },
                                )
                            }
                        }
                        // 后台虚拟屏卡片（2026-10-30）：验证其它 App 时也在聊天里看得见画面。
                        // 实验开关关闭时不渲染（工具层也会硬拒绝）。
                        if (settingsForm.backgroundAppVerify) {
                            item(key = "backdisplay-inline-card") {
                                BackDisplayCard(
                                    conversationId = state.conversationId ?: 0L,
                                    onShown = { scrollToPreviewOnce("backdisplay") },
                                )
                            }
                        }
                        // P0.3 轮末「交付/改动」卡片：消息流最末尾（跟着聊天一起滚，不挡输入区）。
                        // 运行中不显示（产物在轮末才定稿）；空产物不画整张卡（标题三个数字全 0）。
                        val artifactsNow = turnArtifacts
                        if (!state.running && artifactsNow != null && !artifactsNow.isEmpty) {
                            item(key = "turn-artifacts-${state.conversationId}") {
                                TurnArtifactsCard(artifactsNow)
                            }
                        }
                    }
                }
            }
        }
    }

    if (modelSheet) {
        ModelEffortSheet(
            modelLabel = state.modelDisplay.ifBlank { state.modelId.ifBlank { "未配置模型" } },
            models = state.availableModels,
            selectedModel = state.modelId,
            providers = state.providers,
            efforts = state.efforts,
            selectedEffort = state.effort,
            showEffort = state.hasEffortOptions,
            onPickModel = { id ->
                viewModel.setModel(id)
                modelSheet = false
            },
            onPickProviderModel = { providerId, modelId ->
                viewModel.pickProviderModel(providerId, modelId)
                modelSheet = false
            },
            onPickEffort = { e -> viewModel.setEffort(e) },
            onOpenMembership = {
                modelSheet = false
                onOpenMembership()
            },
            onDismiss = { modelSheet = false },
        )
    }

    // 智能体团队工作台：总控 + 任务板 + 交接消息，点任务看单个智能体过程。
    if (showTeamWorkbench && teamRun != null) {
        AgentTeamWorkbench(run = teamRun, onBack = { showTeamWorkbench = false })
    }

    // 子代理过程：点顶部「子代理」列表里的任意一项，跳进它自己的聊天页
    val openSubagent = openSubagentIndex?.let { idx -> subagentTasks.firstOrNull { it.index == idx } }
    if (openSubagent != null) {
        SubagentChatPage(task = openSubagent, onBack = { openSubagentIndex = null })
    }

    if (showContextDialog) {
        state.context?.let { ctx ->
            ContextDialog(
                ctx = ctx,
                running = state.running,
                compacting = state.compacting,
                onCompact = {
                    viewModel.manualCompact()
                    showContextDialog = false
                },
                onDismiss = { showContextDialog = false },
            )
        }
    }

    // 重新生成确认（避免误触把刚生成的长回答删掉）
    if (confirmRegenerate) {
        AlertDialog(
            onDismissRequest = { confirmRegenerate = false },
            title = { Text("重新生成这条回答？") },
            text = { Text("会重新发送你上一条消息并生成新回答，当前这条回答会被替换。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRegenerate = false
                    viewModel.retryLast()
                }) { Text("重新生成") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRegenerate = false }) { Text("取消") }
            },
        )
    }

    // 目标模式：编辑目标（写回该会话的计划文件）
    goalEditText?.let { initial ->
        var field by remember(initial) { mutableStateOf(initial) }
        AlertDialog(
            onDismissRequest = { goalEditText = null },
            title = { Text("编辑目标") },
            text = {
                OutlinedTextField(
                    value = field,
                    onValueChange = { field = it },
                    label = { Text("目标") },
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val text = field.trim()
                    goalEditText = null
                    if (text.isNotBlank()) viewModel.editGoal(text)
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { goalEditText = null }) { Text("取消") }
            },
        )
    }

    // 目标模式：删除目标（清计划 + 退出目标模式；聊天记录保留）
    if (confirmDeleteGoal) {
        AlertDialog(
            onDismissRequest = { confirmDeleteGoal = false },
            title = { Text("删除目标？") },
            text = { Text("将删除该目标的计划并退出目标模式，聊天记录保留。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeleteGoal = false
                    viewModel.deleteGoal()
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteGoal = false }) { Text("取消") }
            },
        )
    }

    // 优化失败/模型认为无需改写：把原文放回输入框（输入框在点击时已清空）。
    LaunchedEffect(promptOptimizing, promptSuggestion) {
        if (!promptOptimizing) {
            val source = optimizeSource ?: return@LaunchedEffect
            if (promptSuggestion == null) {
                if (composerText.text.isBlank()) composerText.text = source
                optimizeSource = null
            }
        }
    }

    // 提示词优化结果（2026-11-02）：默认展示模型改写，用户可再编辑；确认才替换输入框，不自动发送。
    promptSuggestion?.let { suggestion ->
        var edited by remember(suggestion) { mutableStateOf(suggestion) }
        AlertDialog(
            onDismissRequest = {
                optimizeSource?.let { if (composerText.text.isBlank()) composerText.text = it }
                optimizeSource = null
                viewModel.dismissPromptSuggestion()
            },
            title = { Text("优化后的提示词") },
            text = {
                Column {
                    OutlinedTextField(
                        value = edited,
                        onValueChange = { edited = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp, max = 260.dp),
                        textStyle = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(6.dp))
                    if (promptOptimizeUsedContext) {
                        Text(
                            "已参考最近对话与项目摘要（摘要仅在本机生成，不会上传整个项目）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                    Text(
                        "确认后只替换输入框，不会直接发送；不满意可以取消或继续改。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (edited.isNotBlank()) composerText.text = edited.trim()
                    optimizeSource = null
                    viewModel.dismissPromptSuggestion()
                }) { Text("用这个") }
            },
            dismissButton = {
                TextButton(onClick = {
                    optimizeSource?.let { if (composerText.text.isBlank()) composerText.text = it }
                    optimizeSource = null
                    viewModel.dismissPromptSuggestion()
                }) { Text("取消") }
            },
        )
    }

    if (confirmDeleteSelected) {
        AlertDialog(
            onDismissRequest = { confirmDeleteSelected = false },
            title = { Text("删除选中的消息？") },
            text = { Text("将删除 " + selectedMessageIds.size + " 条消息，不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteMessages(selectedMessageIds)
                    selectedMessageIds = emptySet()
                    confirmDeleteSelected = false
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteSelected = false }) { Text("取消") }
            },
        )
    }

    // UI-P0-1：编辑重发要删除这条之后的所有消息，必须二次确认（旧版铅笔一次误触就静默删光）
    editResendTarget?.let { (msgId, following) ->
        AlertDialog(
            onDismissRequest = { editResendTarget = null },
            icon = { Icon(Icons.Default.Edit, contentDescription = null) },
            title = { Text("编辑这条消息？") },
            text = {
                Column {
                    Text(
                        "将删除这条消息之后的 $following 条消息（含回答与工具记录），不可恢复。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (state.running) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "当前任务会先停止。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "原文（含附件）会放回输入框，可修改后重新发送。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    editResendTarget = null
                    viewModel.editAndResend(msgId)
                }) { Text("删除并编辑", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { editResendTarget = null }) { Text("取消") }
            },
        )
    }

    // 导出完成：给"分享/打开"入口（原来只回一行路径，用户找不到文件——审计 P1-12）。
    // 路径已在 LaunchedEffect 里从 VM 消费并清空，这个弹窗只由本地状态驱动 → 离开页面不再重弹。
    // 云端环境排队/繁忙：只给两个选择（继续等待 / 用本地环境），不做付费插队。
    pendingExportPath?.let { path ->
        AlertDialog(
            onDismissRequest = { pendingExportPath = null },
            icon = { Icon(Icons.Default.IosShare, contentDescription = null) },
            title = { Text("会话已导出") },
            text = {
                Text(
                    path,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingExportPath = null
                    shareExportedFile(context, path)
                }) { Text("分享") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        pendingExportPath = null
                        if (!FileLinks.open(context, path)) {
                            Toast.makeText(context, "打不开，已复制路径", Toast.LENGTH_SHORT).show()
                        }
                    }) { Text("打开") }
                    TextButton(onClick = { pendingExportPath = null }) { Text("关闭") }
                }
            },
        )
    }

    if (correcting) {
        AlertDialog(
            onDismissRequest = { correcting = false },
            title = { Text("告诉它方向不对") },
            text = {
                Column {
                    Text(
                        "这句话会插入当前任务（不打断正在执行的操作），它下一步会按你说的改道。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = correctionText,
                        onValueChange = { correctionText = it },
                        placeholder = { Text("例如：不要动设置页，我要的是把通知列表导出成文件") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val text = correctionText.trim()
                    if (text.isNotEmpty()) {
                        val ok = viewModel.correctDirection(text)
                        Toast.makeText(
                            context,
                            if (ok) "已插入当前任务，下一步生效" else "任务已结束，可直接发送新任务",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    correcting = false
                }) { Text("发送纠正") }
            },
            dismissButton = {
                TextButton(onClick = { correcting = false }) { Text("取消") }
            },
        )
    }

    pendingPlan?.let { plan ->
        AlertDialog(
            onDismissRequest = { viewModel.confirmPlan(false) },
            title = {
                Text(if (plan.loading) "正在生成 3 步计划…" else "先确认方向（3 步计划）")
            },
            text = {
                Column {
                    Text(
                        plan.originalText.take(160),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(10.dp))
                    if (plan.loading) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("正在按你的任务生成计划…", style = MaterialTheme.typography.bodySmall)
                        }
                    } else {
                        plan.steps.forEachIndexed { index, step ->
                            Text(
                                (index + 1).toString() + ". " + step,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(bottom = 6.dp),
                            )
                        }
                        Text(
                            "方向不对就点「直接执行」按原话跑；也可以先改计划再发。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !plan.loading && plan.steps.isNotEmpty(),
                    onClick = { viewModel.confirmPlan(true) },
                ) { Text("按计划执行") }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.confirmPlan(false) }) { Text("直接执行") }
            },
        )
    }

    // 本轮任务级回滚：文件/对话/两者
    val rb = rollbackInfo
    if (showRollbackDialog && rb != null) {
        RollbackDialog(
            filesChanged = rb.filesChanged,
            onFiles = {
                showRollbackDialog = false
                viewModel.rollbackFilesOnly()
            },
            onConversation = {
                showRollbackDialog = false
                viewModel.rollbackConversationOnly()
            },
            onBoth = {
                showRollbackDialog = false
                viewModel.rollbackBoth()
            },
            onDismiss = { showRollbackDialog = false },
        )
    }

    // 新对话（用户要求：和会话列表入口一致——先选/填工作区再创建；默认预填当前会话的工作区）
    if (showNewConversation) {
        var newWorkspace by remember { mutableStateOf(state.workspace.orEmpty()) }
        com.mobileagent.ui.conversations.WorkspaceEditor(
            title = "新建会话",
            subtitle = "可选：指定一个手机上的目录作为本会话的工作区（项目目录）。" +
                "文件与命令操作会默认在其中进行；留空则不带工作区。",
            workspace = newWorkspace,
            onWorkspaceChange = { newWorkspace = it },
            confirmLabel = "创建",
            onConfirm = {
                viewModel.newConversation(newWorkspace.takeIf { it.isNotBlank() })
                showNewConversation = false
                forceScroll = true
            },
            onDismiss = { showNewConversation = false },
        )
    }
}

/** 仅 debug 包：把控制行的真实布局数字落盘（宽度问题靠肉眼看缩略图会翻车）。 */
/** 子代理状态色（运行中/完成/失败）。 */
@Composable
private fun subagentStatusColor(status: ToolStatus): Color = when (status) {
    ToolStatus.RUNNING -> MaterialTheme.colorScheme.primary
    ToolStatus.OK -> Color(0xFF2E9E76)
    ToolStatus.FAILED -> MaterialTheme.colorScheme.error
}

/**
 * 子代理面板（顶部、竖排、可展开）：
 * 收起时一行「子代理 · N 个（x 运行中）」，点开展开成竖排列表；
 * 每一项点进去 = 跳到该子代理自己的聊天页。
 */
@Composable
private fun SubagentDock(
    tasks: List<SubagentTaskDigest>,
    onOpen: (SubagentTaskDigest) -> Unit,
) {
    val runningCount = tasks.count { it.status == ToolStatus.RUNNING }
    // 有子代理在跑时自动展开（能看到过程）；都结束后保持用户上次的展开状态
    var expanded by rememberSaveable { mutableStateOf(runningCount > 0) }
    LaunchedEffect(runningCount > 0) {
        if (runningCount > 0) expanded = true
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clickable(onClickLabel = if (expanded) "收起子代理" else "展开子代理") { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Default.Psychology,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text("子代理", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.width(6.dp))
            Text(
                buildString {
                    append(tasks.size).append(" 个")
                    if (runningCount > 0) append(" · ").append(runningCount).append(" 运行中")
                    if (!expanded) append(" · 点击展开")
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Icon(
                if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = if (expanded) "收起子代理" else "展开子代理",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
        if (expanded) {
            tasks.forEach { task ->
                SubagentRow(task = task, onClick = { onOpen(task) })
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }
}

/** 展开后的一行：状态点 + 子代理N + 标题 + 状态 + 进入箭头。 */
@Composable
private fun SubagentRow(task: SubagentTaskDigest, onClick: () -> Unit) {
    val color = subagentStatusColor(task.status)
    val statusText = when (task.status) {
        ToolStatus.RUNNING -> "运行中"
        ToolStatus.OK -> "完成"
        ToolStatus.FAILED -> "失败"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClickLabel = "进入子代理 ${task.title}") { onClick() }
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("●", color = color, style = MaterialTheme.typography.labelSmall)
        Spacer(Modifier.width(6.dp))
        Text(
            "子代理${task.index}",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = color,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            task.title,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(6.dp))
        Text(statusText, style = MaterialTheme.typography.labelSmall, color = color)
        Icon(
            Icons.Default.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
    }
}

/**
 * 子代理自己的聊天页（全屏，像"借接开的一个话题"）：
 * 左上角返回主聊天；正文是它的完整过程记录，运行中自动跟到最新一行。
 */
@Composable
private fun SubagentChatPage(
    task: SubagentTaskDigest,
    onBack: () -> Unit,
) {
    val listState = rememberLazyListState()
    val color = subagentStatusColor(task.status)
    val running = task.status == ToolStatus.RUNNING
    val statusText = when (task.status) {
        ToolStatus.RUNNING -> "运行中…"
        ToolStatus.OK -> "已完成"
        ToolStatus.FAILED -> "已失败"
    }
    LaunchedEffect(task.lines.size, running) {
        if (running && task.lines.isNotEmpty()) {
            runCatching { listState.animateScrollToItem(task.lines.lastIndex) }
        }
    }
    Dialog(
        onDismissRequest = onBack,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 6.dp)
                        .heightIn(min = 56.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ChevronLeft, contentDescription = "返回主聊天")
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "子代理 ${task.index} · ${task.title}",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("●", color = color, style = MaterialTheme.typography.labelSmall)
                            Spacer(Modifier.width(4.dp))
                            Text(statusText, style = MaterialTheme.typography.labelSmall, color = color)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "独立上下文 · 主对话只拿结论",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                }
                HorizontalDivider()
                if (task.lines.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            "（还没有过程记录）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    ) {
                        items(task.lines.size) { i ->
                            Text(
                                task.lines[i],
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 3.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun traceLayout(context: android.content.Context, line: String) {
    if (!com.mobileagent.BuildConfig.DEBUG) return
    runCatching {
        val f = java.io.File(context.getExternalFilesDir(null), "debug_layout.txt")
        if (f.exists() && f.length() > 20_000) f.delete()
        f.appendText(line + "\n")
    }
}

/** 仅 debug 包：把滚动跟随的决策落盘，便于真机核对（本机 logcat 抓不到 App 日志）。 */
private fun traceScroll(context: android.content.Context, line: String) {
    if (!com.mobileagent.BuildConfig.DEBUG) return
    runCatching {
        java.io.File(context.getExternalFilesDir(null), "debug_scroll.txt").appendText(line + "\n")
    }
}

private fun formatTokens(tokens: Int): String = when {
    tokens >= 1000 -> String.format(java.util.Locale.US, "%.1fk", tokens / 1000f)
    else -> tokens.toString()
}

/** 分享导出的会话文件：FileProvider 已在清单声明（authority = `${applicationId}.fileprovider`）。 */
private fun shareExportedFile(context: Context, path: String) {
    runCatching {
        val file = File(path)
        check(file.isFile) { "文件不存在" }
        val uri = FileProvider.getUriForFile(
            context,
            com.mobileagent.BuildConfig.APPLICATION_ID + ".fileprovider",
            file,
        )
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "分享会话导出"))
    }.onFailure {
        Toast.makeText(context, "分享失败：${it.message}", Toast.LENGTH_LONG).show()
    }
}

// ---------------------------------------------------------------- 输入区（统一容器，紧凑间距）

@Composable
private fun RollbackBanner(
    filesChanged: Int,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        ) {
            Icon(
                Icons.AutoMirrored.Filled.Undo,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                "本轮改动了 $filesChanged 个文件",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(
                onClick = onOpen,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            ) { Text("回滚") }
            TextButton(
                onClick = onDismiss,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            ) { Text("不用") }
        }
    }
}

@Composable
private fun RollbackDialog(
    filesChanged: Int,
    onFiles: () -> Unit,
    onConversation: () -> Unit,
    onBoth: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("回滚本轮改动") },
        text = {
            Column {
                Text(
                    if (filesChanged > 0) {
                        "本轮任务改动了 $filesChanged 个文件。"
                    } else {
                        "本轮没有文件改动（可能只跑了 shell 命令）。"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(8.dp))
                Text("只回滚文件：覆盖过的恢复原内容，新建的删掉。", style = MaterialTheme.typography.bodySmall)
                Text("只回滚对话：删掉本轮产生的消息，保留你的原话（可直接改完重发）。", style = MaterialTheme.typography.bodySmall)
                Text("两者都回滚：文件和对话一起恢复。", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                Text(
                    "注意：run_shell 直接改的文件不在自动回滚范围内（无法追踪）。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                TextButton(onClick = onFiles, modifier = Modifier.fillMaxWidth()) { Text("只回滚文件") }
                TextButton(onClick = onConversation, modifier = Modifier.fillMaxWidth()) { Text("只回滚对话") }
                TextButton(onClick = onBoth, modifier = Modifier.fillMaxWidth()) { Text("文件和对话都回滚") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun ChatInputArea(
    // 2026-11-20 性能：文字状态由外部持有，本组件自己读 → 敲字只重组这里。
    composer: ComposerTextState,
    canSend: Boolean,
    running: Boolean,
    /** 已点停止、等待当前步骤收尾：按钮要置灰转圈，状态行要说明（审计 P0-2）。 */
    cancelling: Boolean = false,
    runningStatus: String,
    answeringQuestion: Boolean,
    attachments: List<PendingImage>,
    fileChips: List<com.mobileagent.data.repo.FileAttachment>,
    queued: List<QueuedMessage>,
    todos: List<TodoItem>,
    todosInterrupted: Boolean,
    mode: ChatMode,
    state: ChatUiState,
    runStartAt: Long,
    onCorrectDirection: () -> Unit = {},
    onSetApprovalMode: (ApprovalMode) -> Unit,
    onPickSkill: () -> Unit,
    onTogglePlanMode: () -> Unit,
    onToggleGoalMode: () -> Unit,
    onPickImage: () -> Unit,
    onPickFile: () -> Unit,
    onOpenContext: () -> Unit,
    onOpenModel: () -> Unit,
    onExitMode: () -> Unit,
    onCompactNow: () -> Unit,
    onFork: () -> Unit,
    onExport: () -> Unit,
    onRemoveImage: (Int) -> Unit,
    onRemoveFile: (Int) -> Unit,
    onRemoveQueued: (Int) -> Unit,
    onSendQueuedNow: (Int) -> Unit,
    onGuideQueued: (Int) -> Unit,
    onEditQueued: (Int) -> Unit,
    onStartVoice: () -> Unit,
    voiceState: com.mobileagent.voice.VoiceInputController.State,
    voiceAmplitude: Float,
    onStopVoice: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    /** 输入框「✨ 优化提示词」（2026-11-02）：把当前输入改写后给用户确认。 */
    onEnhance: () -> Unit = {},
    enhancing: Boolean = false,
    /** 语音输入是否启用（默认开启；关闭时不渲染麦克风）。 */
    voiceInputEnabled: Boolean = true,
) {
    // 自己订阅输入文字：敲字只重组输入卡片，不惊动整个聊天页。
    val value = composer.text
    val onValueChange: (String) -> Unit = { composer.text = it }
    var menuOpen by remember { mutableStateOf(false) }
    var approvalSheet by remember { mutableStateOf(false) }
    // 选了「完全同意」先不生效：弹一次风险确认，用户点了「我了解风险」才真的切过去
    var yoloPending by remember { mutableStateOf(false) }


    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.9f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
        ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 10.dp, top = 6.dp, bottom = 4.dp),
        ) {
            // 运行状态：并入输入卡片顶部（不再用浮在卡片外面的胶囊，避免"悬浮弹窗"的违和感）
            if (running && runStartAt > 0) {
                RunStatusLine(
                    status = runningStatus,
                    startedAt = runStartAt,
                    cancelling = cancelling,
                    onCorrect = onCorrectDirection,
                )
            }
            // 任务清单：与输入框同一个 Surface、同宽同圆角，视觉上就是一张卡片
            if (todos.isNotEmpty()) {
                // 清单最多 220dp + 内部滚动：10 条 todo 展开时不能把输入区/消息区挤没（审计 P1-7）
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    TodoPanel(
                        todos = todos,
                        running = running,
                        interrupted = todosInterrupted,
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp, bottom = 6.dp)
                        .height(1.dp)
                        .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                )
            }
            // 附件预览：图片缩略 + 文件胶囊（内容不进输入框）
            if (attachments.isNotEmpty() || fileChips.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 6.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    attachments.forEachIndexed { index, img ->
                        Box {
                            Image(
                                bitmap = img.bitmap,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(RoundedCornerShape(8.dp)),
                            )
                            // 触控 48dp（视觉仍是右上角小圆）：18dp 可点区点不中（审计 P1-9）
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .size(48.dp)
                                    .clickable(onClickLabel = "移除图片") { onRemoveImage(index) },
                                contentAlignment = Alignment.TopEnd,
                            ) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = "移除",
                                    tint = MaterialTheme.colorScheme.onError,
                                    modifier = Modifier
                                        .padding(2.dp)
                                        .size(20.dp)
                                        .background(MaterialTheme.colorScheme.error, CircleShape)
                                        .padding(3.dp),
                                )
                            }
                        }
                    }
                    fileChips.forEachIndexed { index, file ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.heightIn(min = 36.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(start = 8.dp, end = 2.dp),
                            ) {
                                Icon(
                                    Icons.Default.Description,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    "${file.name}（${file.humanSize()}）",
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    modifier = Modifier.widthIn(max = 160.dp),
                                )
                                IconButton(
                                    onClick = { onRemoveFile(index) },
                                ) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = "移除文件",
                                        modifier = Modifier.size(14.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 排队中的消息：竖排列表，每条可立即发送 / 编辑（放回输入框）/ 撤回
            if (queued.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        "排队中：点「引导」立刻把你的话插进当前任务——正在跑的工具会被中断，模型下一步就照你说的改道",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    queued.forEachIndexed { index, item ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(start = 10.dp, end = 2.dp, top = 1.dp, bottom = 1.dp),
                            ) {
                                Text(
                                    "${index + 1}. ${item.preview}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                // 引导：插进当前任务、不打断（对齐 Codex 的 steering）
                                Text(
                                    "引导",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { onGuideQueued(index) }
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                )
                                IconButton(onClick = { onEditQueued(index) }) {
                                    Icon(
                                        Icons.Default.Edit,
                                        contentDescription = "编辑（放回输入框）",
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                IconButton(onClick = { onRemoveQueued(index) }) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = "撤回",
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 输入主体 + 发送键同一行（ui-ux §6.5：发送并入输入行，下面工具行只留 4 件）。
            // 发送/停止是主操作，永远出现在输入行右侧；语音聆听时也保留。
            val hasText = value.isNotBlank() || attachments.isNotEmpty() || fileChips.isNotEmpty()
            val sendEnabled = canSend && hasText
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    if (voiceState is com.mobileagent.voice.VoiceInputController.State.Listening) {
                        VoiceWaveform(
                            amplitude = voiceAmplitude,
                            partial = (voiceState as com.mobileagent.voice.VoiceInputController.State.Listening).partial,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 2.dp, bottom = 2.dp),
                        )
                    } else {
                        OutlinedTextField(
                            value = value,
                            onValueChange = onValueChange,
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = {
                                Text(
                                    when {
                                        enhancing -> "正在优化提示词…\n会参考最近对话与项目摘要，可能消耗少量 token"
                                        answeringQuestion -> "直接输入你的意见，或点上方选项"
                                        running -> "运行中：发送会排队；要中断请点 ■（或「改道」插话）"
                                        !canSend -> "请先在「设置」中配置模型与 API Key"
                                        else -> "输入任务，或打 / 使用技能"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            },
                            maxLines = 5,
                            textStyle = MaterialTheme.typography.bodyMedium,
                            // 无边框内嵌在卡片容器里，由外层 Surface 统一提供视觉边界
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Color.Transparent,
                                unfocusedBorderColor = Color.Transparent,
                                disabledBorderColor = Color.Transparent,
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                disabledContainerColor = Color.Transparent,
                            ),
                        )
                    }
                }
                Spacer(Modifier.width(4.dp))
                // 优化提示词（2026-11-03 第二轮调整）：从控制条挪到输入行右侧。
                // 控制条只留「权限 / 模型 / 语音」，模型名因此能完整显示；✨始终占位，没文字时变淡。
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(
                            enabled = value.isNotBlank() && !running && !enhancing,
                            onClickLabel = "优化提示词",
                            onClick = onEnhance,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (enhancing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(
                            Icons.Default.AutoAwesome,
                            contentDescription = null,
                            modifier = Modifier.size(19.dp),
                            tint = if (value.isNotBlank() && !running) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                            },
                        )
                    }
                }
                Spacer(Modifier.width(4.dp))
                // F1-6（2026-11-04）：运行中 + 输入框里有内容时，发送键要让位给"排队发送"，
                // 原来停止入口只剩"先把输入框清空"这一条路（用户反馈找不到停止）→
                // 在发送键旁再常驻一个明确的停止按钮；无内容时的发送/停止 Crossfade 保持不变。
                if (running && hasText) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(
                                if (cancelling) {
                                    MaterialTheme.colorScheme.surfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.error
                                },
                            )
                            .clickable(
                                enabled = !cancelling,
                                onClickLabel = if (cancelling) "正在停止" else "停止任务",
                                onClick = onStop,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (cancelling) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Icon(
                                Icons.Default.Stop,
                                contentDescription = "停止任务",
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onError,
                            )
                        }
                    }
                    Spacer(Modifier.width(4.dp))
                }
                // 按钮形态（对齐 Codex）：
                // 运行中且输入为空 → 红色停止按钮（点击暂停/停止）；已点停止 → 灰态转圈"正在停止"
                // 运行中但有输入内容 → 发送按钮（点击把消息排队）
                // 空闲 → 发送按钮
                Crossfade(
                    targetState = running && !hasText,
                    animationSpec = tween(KaiMotion.FAST_MS, easing = KaiMotion.emphasized),
                    label = "sendStopMorph",
                ) { showStop ->
                    if (showStop) {
                        val stopping = cancelling
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(
                                    if (stopping) {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    } else {
                                        MaterialTheme.colorScheme.error
                                    },
                                )
                                .clickable(
                                    enabled = !stopping,
                                    onClickLabel = if (stopping) "正在停止" else "停止任务",
                                    onClick = onStop,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (stopping) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                Icon(
                                    Icons.Default.Stop,
                                    contentDescription = "停止任务",
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onError,
                                )
                            }
                        }
                    } else {
                        // 主操作：有内容 = 实心主色圆钮；没内容 = 淡淡的箭头
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(
                                    if (sendEnabled) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        Color.Transparent
                                    },
                                )
                                .clickable(enabled = sendEnabled, onClick = onSend),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Default.ArrowUpward,
                                contentDescription = "发送",
                                modifier = Modifier.size(22.dp),
                                tint = if (sendEnabled) {
                                    MaterialTheme.colorScheme.onPrimary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                                },
                            )
                        }
                    }
                }
            }

            // 控制条（2026-11-03 第六轮）：＋ / 权限 / 模型 / 语音 四项交给 SpaceEvenly，
            // 间距随“语音是否显示”自动变化（4 项或 3 项都保持等距），不再手工塞 spacer。
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp, start = 4.dp, end = 4.dp)
                    .heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box {
                    // 外层 48dp 触控区，内层 34dp 视觉圆 —— 手点得准，视觉不臃肿
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .clickable { menuOpen = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = "更多",
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("技能（可多选）") },
                            leadingIcon = { Icon(Icons.Default.Psychology, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onPickSkill()
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(if (mode == ChatMode.PLAN) "退出计划模式" else "计划模式（先规划再执行）")
                            },
                            leadingIcon = { Icon(Icons.Default.Tune, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onTogglePlanMode()
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(if (mode == ChatMode.GOAL) "退出目标模式" else "目标模式（自主连续执行）")
                            },
                            leadingIcon = { Icon(Icons.Default.AutoAwesome, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onToggleGoalMode()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("上传图片（多模态）") },
                            leadingIcon = { Icon(Icons.Default.Image, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onPickImage()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("上传文件（可多选，作为附件）") },
                            leadingIcon = { Icon(Icons.Default.Description, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onPickFile()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("压缩上下文（立即执行）") },
                            leadingIcon = { Icon(Icons.Default.Archive, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onCompactNow()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("分叉会话（复制当前对话）") },
                            leadingIcon = { Icon(Icons.Default.AccountTree, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onFork()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("执行权限：" + state.approvalMode.label) },
                            leadingIcon = { Icon(Icons.Default.Shield, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                approvalSheet = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("导出会话（Markdown）") },
                            leadingIcon = { Icon(Icons.Default.IosShare, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onExport()
                            },
                        )
                    }
                }

                // 执行权限：只显示盾牌图标（用户要求去掉“完全同意”文字和椭圆底板）。
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(
                            onClickLabel = "执行权限：" + state.approvalMode.label,
                            onClick = { approvalSheet = true },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Default.Shield,
                        contentDescription = "执行权限：" + state.approvalMode.label,
                        modifier = Modifier.size(20.dp),
                        tint = when (state.approvalMode) {
                            ApprovalMode.YOLO -> MaterialTheme.colorScheme.error
                            ApprovalMode.AUTO -> MaterialTheme.colorScheme.primary
                            ApprovalMode.ASK -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }

                // 模型名：纯文字 + 下拉箭头，不加椭圆底板（用户明确要求去掉圆框）。
                Box(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    ModelLabel(
                        modelName = state.modelDisplay.ifBlank {
                            state.modelId.ifBlank { "未配置模型" }
                        },
                        labelMaxWidth = 180.dp,
                        onClick = onOpenModel,
                    )
                }

                // 云端编译开关已移到输入卡顶部独立一行（用户反馈原来的小胶囊太隐蔽、找不到）

                // 语音按钮：默认显示（用户可在设置里关闭）。
                if (voiceInputEnabled) {
                    if (voiceState is com.mobileagent.voice.VoiceInputController.State.Listening) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.error)
                                .clickable(onClick = onStopVoice),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Default.Stop,
                                contentDescription = "结束语音识别",
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onError,
                            )
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .clickable(onClick = onStartVoice),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Default.Mic,
                                contentDescription = "语音输入",
                                modifier = Modifier.size(21.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            // 指标行（放进输入卡内部）：上下文 · 轮次/步数
            state.context?.let { ctx ->
                val emptyConversation = ctx.messageCount == 0 && !running &&
                    (ctx.lastPromptTokens ?: 0) == 0 && ctx.totalTokens == 0L
                if (!emptyConversation) {
                    ComposerStatusRow(
                        ctx = ctx,
                        turns = state.items.count { it is DisplayItem.UserMsg },
                        steps = state.items.filterIsInstance<DisplayItem.AssistantMsg>()
                            .sumOf { it.tools.size },
                        onClick = onOpenContext,
                    )
                }
            }
        }
    }

    if (approvalSheet) {
        ChoiceSheet(
            title = "工具执行权限",
            subtitle = "控制执行操作前是否需要你确认",
            options = ApprovalMode.entries.map { it.label to it.description },
            selectedIndex = ApprovalMode.entries.indexOf(state.approvalMode),
            onPick = { index ->
                val picked = ApprovalMode.entries[index]
                approvalSheet = false
                // 「完全同意」是不可逆风险档：先弹确认（好坏都摆出来）再生效
                if (picked == ApprovalMode.YOLO) yoloPending = true else onSetApprovalMode(picked)
            },
            onDismiss = { approvalSheet = false },
        )
    }

    if (yoloPending) {
        YoloConfirmDialog(
            onConfirm = {
                yoloPending = false
                onSetApprovalMode(ApprovalMode.YOLO)
            },
            onDismiss = { yoloPending = false },
        )
    }

}

/** 功能 3：模型 + 推理强度合并在一个面板里（模型 chip 的唯一入口）。 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun ModelEffortSheet(
    modelLabel: String,
    models: List<ModelInfo>,
    selectedModel: String,
    /** 全部已配置的供应商（各带自己的模型列表）：面板按供应商分组，点别家 = 供应商一起切过去。 */
    providers: List<com.mobileagent.data.settings.ProviderSummary>,
    efforts: List<ReasoningEffort>,
    selectedEffort: ReasoningEffort,
    showEffort: Boolean,
    onPickModel: (String) -> Unit,
    onPickProviderModel: (String, String) -> Unit,
    onPickEffort: (ReasoningEffort) -> Unit,
    /** 点未解锁档位/"开通会员后可用"时的引导：由调用方关面板并跳会员页。 */
    onOpenMembership: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(topStart = Radius.sheet, topEnd = Radius.sheet),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        // 2026-10-27：执行深度多了「好处/代价」两行后，小屏上模型列表会被挤出屏幕 →
        // 整个面板可滚动（内部模型列表仍有自己的高度上限，滚动冲突可控）。
        Column(
            modifier = Modifier
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState()),
        ) {
            Text("模型设置", style = MaterialTheme.typography.titleLarge)
            Text(
                "当前：$modelLabel",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
            Spacer(Modifier.height(16.dp))
            if (showEffort) {
                ReasoningEffortSlider(
                    efforts = efforts,
                    selected = selectedEffort,
                    onPick = onPickEffort,
                )
                Spacer(Modifier.height(10.dp))
            }
            // 2026-11-15 无档位化：执行深度只读展示也已移除——用户界面不出现档位概念，
            // 执行深度在代码层按任务自动解析（逆向任务走逆向流程，开发任务走开发流程）。
            Spacer(Modifier.height(10.dp))
            Text("模型", style = MaterialTheme.typography.labelLarge)
            // 按供应商分组（用户反馈：配了 DeepSeek + 中转站，面板却只列当前那一家）。
            // 只列「已配置且同步过模型」的供应商；当前那家排最前并标注。
            val groups = providers
                .filter { it.models.isNotEmpty() }
                .sortedByDescending { it.active }
            if (groups.isEmpty() && models.isEmpty()) {
                Text(
                    "尚未同步模型列表：请到「设置 → 同步模型」拉取后在这里快速切换。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            } else if (groups.size <= 1 && groups.firstOrNull()?.active != false) {
                // 只配了一家：不给分组标题，直接平铺（少一层视觉噪音）
                ModelList(
                    models = groups.firstOrNull()?.models ?: models,
                    selectedModel = selectedModel,
                    onPick = { onPickModel(it) },
                )
            } else {
                Text(
                    "点渠道卡片展开/收起；点别家的模型 = 供应商一起切过去",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
                // 折叠状态（2026-11-04 用户反馈）：模型多的渠道会把面板拉得很长，
                // 默认只展开"当前在用的那家"，其余渠道点卡片展开。
                val providerIdsKey = groups.joinToString("|") { it.providerId }
                var expandedProviders by remember(providerIdsKey) {
                    mutableStateOf(
                        setOfNotNull(
                            groups.firstOrNull { it.active }?.providerId
                                ?: groups.firstOrNull()?.providerId,
                        ),
                    )
                }
                LazyColumn(
                    modifier = Modifier.heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    groups.forEach { p ->
                        val isExpanded = p.providerId in expandedProviders
                        item(key = "provider-${p.providerId}") {
                            ProviderGroupCard(
                                provider = p,
                                expanded = isExpanded,
                                selectedModel = selectedModel,
                                onToggle = {
                                    expandedProviders = if (isExpanded) {
                                        expandedProviders - p.providerId
                                    } else {
                                        expandedProviders + p.providerId
                                    }
                                },
                                onPickModel = { m ->
                                    if (p.active) onPickModel(m.id) else onPickProviderModel(p.providerId, m.id)
                                },
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/**
 * 推理强度滑档（2026-11-03 第十四轮：保留椭圆胶囊 + 圆形拇指；分档配色 + 激流/冲刺/星点动画）。
 *
 * 颜色：档位越高越深越浓（灰 → 靛蓝 → 深靛 → 深金），最高档深金底 + 更亮亮金激流；
 * 动画：所有档位都有“激流”光带（越快越高），星点分档——低档原地慢蹦、高档缓慢前移、最高档高速急流；
 * 最高档另有多条冲刺线与火花。默认档保持安静（不跑动画）。
 * 交互沿用成熟实现：Animatable 连续位置 + 原始拖拽增量 + 弹簧吸附 + 过档轻震。
 */
@Composable
private fun ReasoningEffortSlider(
    efforts: List<ReasoningEffort>,
    selected: ReasoningEffort,
    onPick: (ReasoningEffort) -> Unit,
) {
    if (efforts.isEmpty()) return
    if (efforts.size == 1) {
        Text(efforts[0].label, style = MaterialTheme.typography.labelLarge)
        return
    }
    val count = efforts.size
    val targetIndex = efforts.indexOf(selected).coerceAtLeast(0)
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val position = remember { Animatable(targetIndex.toFloat()) }
    /** 到档涟漪：0..1 只跑一次，不循环。 */
    val pulse = remember { Animatable(0f) }
    var dragging by remember { mutableStateOf(false) }
    var committing by remember { mutableStateOf<Int?>(null) }
    var trackWidth by remember { mutableStateOf(0f) }
    var lastTick by remember { mutableIntStateOf(targetIndex) }
    val padPx = with(androidx.compose.ui.platform.LocalDensity.current) { 20.dp.toPx() }
    val motionEnabled = LocalKaiMotionEnabled.current
    val isDark = androidx.compose.foundation.isSystemInDarkTheme()

    LaunchedEffect(targetIndex) {
        if (committing == targetIndex) committing = null
        if (!dragging) {
            position.animateTo(targetIndex.toFloat(), spring(dampingRatio = 0.55f, stiffness = 360f))
            lastTick = targetIndex
        }
    }
    val shownIndex = when {
        dragging -> position.value.roundToInt().coerceIn(0, count - 1)
        committing != null -> committing!!
        else -> targetIndex
    }
    val shownEffort = efforts[shownIndex]
    val lastIndex = (count - 1).coerceAtLeast(1)
    val fraction = (position.value / lastIndex).coerceIn(0f, 1f)
    val isMaxShown = fraction >= 0.985f
    val cs = MaterialTheme.colorScheme
    val idleText = cs.onSurfaceVariant
    val outline = cs.outlineVariant
    val trackBase = cs.surfaceVariant
    val brightGold = KaiColors.accentAi

    // —— 分档配色：越低越浅、越高越深；同时每个档位内部“底更深、面更亮” ——
    val deepIndigo = if (isDark) {
        lerp(cs.primaryContainer, cs.primary, 0.30f)
    } else {
        lerp(cs.primary, cs.onPrimaryContainer, 0.65f)
    }
    val lowDeep = if (isDark) lerp(cs.primary, Color.Black, 0.30f) else lerp(cs.primary, Color.Black, 0.10f)
    val lowBright = if (isDark) lerp(cs.primary, Color.White, 0.22f) else lerp(cs.primary, Color.White, 0.38f)
    val highBright = if (isDark) lerp(cs.primary, Color.White, 0.10f) else lerp(cs.primary, Color.White, 0.15f)
    val goldDeep = if (isDark) Color(0xFF9A5B00) else Color(0xFF7A4300)
    val goldBright = if (isDark) lerp(brightGold, Color.White, 0.18f) else Color(0xFFFFC24A)
    val stageDeep = listOf(idleText, lowDeep, deepIndigo, goldDeep)
    val stageBright = listOf(idleText, lowBright, highBright, goldBright)
    val stageLabel = listOf(idleText, cs.primary, deepIndigo, cs.tertiary)
    fun rampList(list: List<Color>, t: Float): Color {
        val clamped = t.coerceIn(0f, 1f) * (list.size - 1)
        val i = clamped.toInt().coerceIn(0, list.size - 2)
        return lerp(list[i], list[i + 1], clamped - i)
    }
    fun stageLabelAt(t: Float): Color {
        val base = rampList(stageLabel, t)
        return if (isDark) lerp(base, Color.White, 0.28f) else base
    }
    val fillBottom = rampList(stageDeep, fraction)
    val fillTop = rampList(stageBright, fraction)
    val stageColor = stageLabelAt(shownIndex.toFloat() / lastIndex.toFloat())
    val particleColor = lerp(stageColor, Color.White, if (isDark) 0.35f else 0.55f)
    val thumbSize by animateFloatAsState(
        targetValue = if (dragging) 44f else 40f,
        animationSpec = spring(dampingRatio = 0.42f, stiffness = 650f),
        label = "effortThumb",
    )
    val dragGlow by animateFloatAsState(
        targetValue = if (dragging) 1f else 0f,
        animationSpec = tween(durationMillis = if (dragging) 90 else 200),
        label = "effortDragGlow",
    )
    // “激流”相位：所有档位都跑，档位越高周期越短（越快）；默认档不跑
    val flowPhase: Float = if (motionEnabled && shownIndex > 0) {
        val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "effortFlow")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = androidx.compose.animation.core.infiniteRepeatable(
                animation = tween(
                    durationMillis = (1400 - shownIndex * 280).coerceAtLeast(560),
                    easing = LinearEasing,
                ),
                repeatMode = androidx.compose.animation.core.RepeatMode.Restart,
            ),
            label = "effortFlowPhase",
        ).value
    } else {
        0f
    }

    fun settle(index: Int) {
        if (index != targetIndex) onPick(efforts[index])
        committing = index
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        scope.launch {
            pulse.snapTo(1f)
            pulse.animateTo(0f, tween(durationMillis = if (motionEnabled) 260 else 1))
        }
        scope.launch {
            runCatching {
                position.animateTo(index.toFloat(), spring(dampingRatio = 0.5f, stiffness = 520f))
            }
            lastTick = index
        }
        if (index == count - 1 && motionEnabled && index != targetIndex) {
            scope.launch {
                delay(90)
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("推理强度", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.width(8.dp))
            Text(
                shownEffort.label,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (shownIndex == 0) idleText else stageColor,
            )
        }
        Spacer(Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .onSizeChanged { trackWidth = it.width.toFloat() }
                .pointerInput(count) {
                    detectHorizontalDragGestures(
                        onDragStart = {
                            dragging = true
                            committing = null
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        },
                        onDragEnd = {
                            dragging = false
                            val f = position.value / lastIndex.toFloat()
                            settle((f * lastIndex).roundToInt().coerceIn(0, count - 1))
                        },
                        onDragCancel = { dragging = false },
                    ) { change, dragAmount ->
                        change.consume()
                        scope.launch {
                            val usable = (trackWidth - padPx * 2f).coerceAtLeast(1f)
                            val delta = dragAmount / usable * lastIndex
                            val next = (position.value + delta).coerceIn(0f, lastIndex.toFloat())
                            position.snapTo(next)
                            val nearest = next.roundToInt()
                            if (nearest != lastTick) {
                                lastTick = nearest
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }
                    }
                }
                .pointerInput(count) {
                    detectTapGestures { offset ->
                        val usable = (trackWidth - padPx * 2f).coerceAtLeast(1f)
                        val tapFraction = ((offset.x - padPx) / usable).coerceIn(0f, 1f)
                        settle((tapFraction * lastIndex).roundToInt().coerceIn(0, count - 1))
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val cy = size.height / 2f
                val left = 0f
                val right = size.width
                val span = (right - left).coerceAtLeast(1f)
                val stepPx = (span - padPx * 2f) / lastIndex.toFloat()
                val thumbX = padPx + stepPx * position.value.coerceIn(0f, lastIndex.toFloat())
                val trackH = 26.dp.toPx()
                val radius = trackH / 2f
                val innerTop = cy - radius + 2f
                val innerH = trackH - 4f
                val innerR = CornerRadius(radius - 2f)
                val trackLeft = left + 2f
                val activeW = (thumbX - trackLeft).coerceAtLeast(0f)

                // 轨道 + hairline
                drawRoundRect(
                    color = outline.copy(alpha = 0.45f),
                    topLeft = Offset(left, cy - radius - 1.5f),
                    size = Size(span, trackH + 3f),
                    cornerRadius = CornerRadius(radius + 1.5f),
                )
                drawRoundRect(
                    color = trackBase,
                    topLeft = Offset(left + 2f, innerTop),
                    size = Size(span - 4f, innerH),
                    cornerRadius = innerR,
                )

                // 已选能量：档位色 + 深底亮面
                if (activeW > 2f) {
                    drawRoundRect(
                        brush = Brush.linearGradient(
                            colors = listOf(fillBottom, fillTop),
                            start = Offset(trackLeft, cy),
                            end = Offset(thumbX, cy),
                        ),
                        topLeft = Offset(trackLeft, innerTop),
                        size = Size(activeW, innerH),
                        cornerRadius = innerR,
                    )
                    // 激流：所有档位都有，越高越快、光带越多
                    if (motionEnabled && shownIndex > 0) {
                        val bandCount = 2 + shownIndex
                        val bandW = 56.dp.toPx()
                        for (i in 0 until bandCount) {
                            val p = (flowPhase + i * (1f / bandCount)) % 1f
                            val center = trackLeft - bandW + p * (activeW + bandW * 2f)
                            drawRoundRect(
                                brush = Brush.horizontalGradient(
                                    colors = listOf(
                                        Color.Transparent,
                                        Color.White.copy(alpha = 0.10f + 0.04f * shownIndex),
                                        Color.Transparent,
                                    ),
                                    startX = center - bandW,
                                    endX = center + bandW,
                                ),
                                topLeft = Offset(trackLeft, innerTop),
                                size = Size(activeW, innerH),
                                cornerRadius = innerR,
                            )
                        }
                    }
                }

                // 星点：低=原地慢蹦 / 高=缓慢前移 / 最高=高速急流
                // 注意：周期函数的角频率必须是 2π 的**整数倍**，否则 flowPhase 从 1 回绕到 0 时
                // 位置会瞬移（用户实测：低档星点“一瞬间到上面/下面”，没有过渡）。
                if (motionEnabled && shownIndex > 0 && activeW > 8.dp.toPx()) {
                    when (shownIndex) {
                        1 -> {
                            val n = 6
                            for (i in 0 until n) {
                                val baseX = trackLeft + ((i + 0.5f) / n) * (activeW - 6.dp.toPx()).coerceAtLeast(1f) + 3.dp.toPx()
                                // x 摆 2 个周期、y 摆 1 个周期：Lissajous 轨迹，循环点首尾连续
                                val x = baseX + sin(flowPhase * 6.2832f * 2f + i * 1.7f) * 4.5.dp.toPx()
                                val y = cy + cos(flowPhase * 6.2832f + i * 2.1f) * 7.dp.toPx()
                                drawCircle(
                                    color = particleColor.copy(alpha = 0.82f),
                                    radius = (1.3f + (i % 3) * 0.4f).dp.toPx(),
                                    center = Offset(x, y),
                                )
                            }
                        }
                        2 -> {
                            val n = 9
                            for (i in 0 until n) {
                                val p = (flowPhase * 0.55f + i.toFloat() / n) % 1f
                                val x = trackLeft + p * (activeW - 6.dp.toPx()).coerceAtLeast(1f)
                                val y = cy + sin(flowPhase * 6.2832f + i * 1.9f) * 5.dp.toPx()
                                drawCircle(
                                    color = particleColor.copy(alpha = 0.80f * (1f - p * 0.35f)),
                                    radius = (1.3f + (i % 3) * 0.35f).dp.toPx(),
                                    center = Offset(x, y),
                                )
                            }
                        }
                        else -> {
                            val n = 16
                            for (i in 0 until n) {
                                val p = (flowPhase * 2.4f + i.toFloat() / n) % 1f
                                val x = trackLeft + p * (activeW - 4.dp.toPx()).coerceAtLeast(1f)
                                val y = cy + sin(flowPhase * 6.2832f * 2f + i * 1.7f) * 4.dp.toPx()
                                drawCircle(
                                    color = lerp(particleColor, Color.White, 0.35f).copy(alpha = 0.85f * (1f - p * 0.25f)),
                                    radius = (1.1f + (i % 3) * 0.45f).dp.toPx(),
                                    center = Offset(x, y),
                                )
                            }
                        }
                    }
                }

                // 冲刺线：高档 2 条、最高档 6 条（拇指后方）
                if (motionEnabled && activeW > 12.dp.toPx() && (isMaxShown || shownIndex == 2)) {
                    val streakCount = if (isMaxShown) 6 else 2
                    val streakColor = if (isMaxShown) lerp(goldBright, Color.White, 0.22f) else lerp(highBright, Color.White, 0.35f)
                    val streakEnd = thumbX - 6.dp.toPx()
                    for (i in 0 until streakCount) {
                        val p = (flowPhase * 1.4f + i * 0.13f) % 1f
                        val len = (10 + 30 * p).dp.toPx()
                        val x0 = (streakEnd - len).coerceAtLeast(trackLeft)
                        val yy = cy + ((i % 5) - 2) * 3.5.dp.toPx()
                        drawLine(
                            color = streakColor.copy(alpha = (if (isMaxShown) 0.58f else 0.35f) * (1f - p)),
                            start = Offset(x0, yy),
                            end = Offset(streakEnd, yy),
                            strokeWidth = (if (isMaxShown) 1.8f else 1.3f).dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }
                }

                // 拖动反馈：拇指外圈当前档位色淡光
                if (dragGlow > 0.01f) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(stageColor.copy(alpha = 0.30f * dragGlow), Color.Transparent),
                            center = Offset(thumbX, cy),
                            radius = 34.dp.toPx(),
                        ),
                        radius = 34.dp.toPx(),
                        center = Offset(thumbX, cy),
                    )
                }

                // 档位点：已到=白，未到=弱灰
                val currentTick = position.value.roundToInt()
                for (i in 0 until count) {
                    val x = padPx + stepPx * i
                    val reached = i <= position.value + 0.05f
                    drawCircle(
                        color = if (reached) Color.White.copy(alpha = 0.92f) else idleText.copy(alpha = 0.28f),
                        radius = if (i == currentTick) 3.4.dp.toPx() else 2.6.dp.toPx(),
                        center = Offset(x, cy),
                    )
                }

                // 到档涟漪
                val ripple = pulse.value
                if (ripple > 0.01f) {
                    drawCircle(
                        color = stageColor.copy(alpha = 0.45f * ripple),
                        radius = 17.dp.toPx() + 38.dp.toPx() * (1f - ripple),
                        center = Offset(thumbX, cy),
                        style = Stroke(width = 2.2.dp.toPx()),
                    )
                }

                // 拇指：白圆 + 档位色细环（最高档呼吸金环）
                val thumbR = (thumbSize / 2f).dp.toPx()
                drawCircle(
                    color = Color.Black.copy(alpha = 0.16f),
                    radius = thumbR,
                    center = Offset(thumbX, cy + 2.dp.toPx()),
                )
                drawCircle(color = Color.White, radius = thumbR, center = Offset(thumbX, cy))
                drawCircle(
                    color = stageColor.copy(alpha = if (shownIndex == 0) 0.7f else 0.95f),
                    radius = (thumbR - 1.5.dp.toPx()).coerceAtLeast(2f),
                    center = Offset(thumbX, cy),
                    style = Stroke(width = 1.6.dp.toPx()),
                )
                if (isMaxShown && motionEnabled) {
                    val breathe = 0.5f + 0.5f * sin(flowPhase * 6.2832f)
                    drawCircle(
                        color = brightGold.copy(alpha = 0.18f + 0.22f * breathe),
                        radius = thumbR + 5.dp.toPx(),
                        center = Offset(thumbX, cy),
                        style = Stroke(width = 2.dp.toPx()),
                    )
                }
            }
        }
        Spacer(Modifier.height(2.dp))
        // 档位名：精确对齐到停靠点；拖动中实时高亮当前预览档
        Layout(
            content = {
                efforts.forEachIndexed { i, effort ->
                    val on = i == shownIndex
                    val labelColor by animateColorAsState(
                        targetValue = if (on && i > 0) stageLabelAt(i.toFloat() / lastIndex.toFloat()) else idleText,
                        animationSpec = tween(160),
                        label = "effortLabel",
                    )
                    val scale by animateFloatAsState(
                        targetValue = if (on) 1.12f else 1f,
                        animationSpec = spring(dampingRatio = 0.5f, stiffness = 500f),
                        label = "effortLabelScale",
                    )
                    Text(
                        effort.label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                        color = labelColor,
                        modifier = Modifier.graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                        },
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { measurables, constraints ->
            val placeables = measurables.map { it.measure(Constraints()) }
            val w = constraints.maxWidth
            val h = placeables.maxOfOrNull { it.height } ?: 0
            layout(w, h) {
                placeables.forEachIndexed { i, placeable ->
                    val cx = padPx + (w - 2f * padPx) * i / lastIndex.toFloat()
                    val x = (cx - placeable.width / 2f).roundToInt()
                    placeable.place(x.coerceIn(0, (w - placeable.width).coerceAtLeast(0)), ((h - placeable.height) / 2f).roundToInt())
                }
            }
        }
    }
}

/**
 * 2026-11-15 无档位化：`ExecutionModeCards`（四档卡片选择 + 逆向免责弹窗）、运行档位细条、
 * "执行模式"菜单项与面板只读行已全部移除——用户界面不出现任何档位概念；
 * 执行深度由客户端按任务自动解析（底层 AgentLevel/AgentLevelSpec 机制保留生效）。
 */

/** 平铺的模型列表（只配了一家供应商时用）。 */
@Composable
private fun ModelList(
    models: List<ModelInfo>,
    selectedModel: String,
    onPick: (String) -> Unit,
) {
    LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
        items(models, key = { it.id }) { m ->
            ModelRow(model = m, selected = m.id == selectedModel, onClick = { onPick(m.id) })
        }
    }
}

/** 一行模型（名称 + id/上下文/非对话标记），选中态高亮。 */
@Composable
private fun ModelRow(
    model: ModelInfo,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val name = model.displayName?.takeIf { it.isNotBlank() } ?: model.id
    Surface(
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surface
        },
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .clickable(onClick = onClick),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                name,
                style = MaterialTheme.typography.bodyLarge,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
            Text(
                buildString {
                    append(model.id)
                    // 2026-11-08 用户拍板：渠道返回多少上下文就按多少用，不再按供应商默认值封顶。
                    model.contextWindow?.let {
                        append(" · 上下文 ").append(com.mobileagent.util.TokenText.format(it))
                    }
                    if (model.nonChat) append(" · 非对话模型")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 渠道卡片（2026-11-04 用户反馈：纯文字折叠不好看，改卡片式）。
 *
 * 参考主流模型选择器的"按供应商分组"做法（assistant-ui 的 provider groups、
 * InvokeAI Picker 的可折叠分组、Skyscanner card-list 的展开卡）：
 * 一家供应商一张卡，卡头 = 身份徽标 + 名称 + 数量/状态 + 展开箭头；
 * 展开后在卡内列出模型（选中行高亮 + 勾），当前供应商整卡用主色描边。
 */
@Composable
private fun ProviderGroupCard(
    provider: com.mobileagent.data.settings.ProviderSummary,
    expanded: Boolean,
    selectedModel: String,
    onToggle: () -> Unit,
    onPickModel: (ModelInfo) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val active = provider.active
    Surface(
        shape = RoundedCornerShape(Radius.m),
        color = if (active) {
            cs.primaryContainer.copy(alpha = 0.32f)
        } else {
            cs.surfaceVariant.copy(alpha = 0.32f)
        },
        border = BorderStroke(
            1.dp,
            if (active) cs.primary.copy(alpha = 0.45f) else cs.outlineVariant.copy(alpha = 0.55f),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggle)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 首字母徽标：不用图标库也能一眼区分渠道
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (active) cs.primary else cs.onSurfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = provider.label.trim().take(1).uppercase(),
                        style = MaterialTheme.typography.labelMedium,
                        color = cs.onPrimary,
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            provider.label,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (active) {
                            Spacer(Modifier.width(6.dp))
                            KaiTag("当前")
                        }
                    }
                    Text(
                        text = "${provider.models.size} 个模型" +
                            if (expanded) " · 点卡片收起" else " · 点卡片展开",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "收起" else "展开",
                    tint = if (active) cs.primary else cs.onSurfaceVariant,
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column {
                    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.5f))
                    provider.models.forEach { m ->
                        ModelRowCard(
                            model = m,
                            selected = active && m.id == selectedModel,
                            onClick = { onPickModel(m) },
                        )
                    }
                }
            }
        }
    }
}

/** 卡片内的模型行：左侧留出徽标缩进，选中行浅主色 + 勾。 */
@Composable
private fun ModelRowCard(
    model: ModelInfo,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val name = model.displayName?.takeIf { it.isNotBlank() } ?: model.id
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .background(if (selected) cs.primaryContainer.copy(alpha = 0.7f) else androidx.compose.ui.graphics.Color.Transparent)
            .padding(start = 52.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                name,
                style = MaterialTheme.typography.bodyMedium,
                color = if (selected) cs.onPrimaryContainer else cs.onSurface,
            )
            Text(
                buildString {
                    append(model.id)
                    // 2026-11-08 用户拍板：渠道返回多少上下文就按多少用，不再按供应商默认值封顶。
                    model.contextWindow?.let {
                        append(" · 上下文 ").append(com.mobileagent.util.TokenText.format(it))
                    }
                    if (model.nonChat) append(" · 非对话模型")
                },
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
            )
        }
        if (selected) {
            Icon(
                imageVector = Icons.Default.Check,
                contentDescription = "当前模型",
                tint = cs.primary,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}


/**
 * 模型 + 强度标签（仿参考图右下的「DeepSeek-V4.1-Flash Max ⌄」）：
 * 不带底色、不抢视觉，点击打开模型/强度面板；字号自适应但**不低于 10sp**。
 */
@Composable
private fun ModelLabel(
    modelName: String,
    labelMaxWidth: Dp,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val measurer = rememberTextMeasurer()
    // 只显示模型名：强度不跟在这里（否则会出现"这个名字带·最高、那个名字不带"的怪现象，
    // 用户已反馈）。强度在点开模型名后的面板里选择，面板里会高亮当前档位。
    val style = MaterialTheme.typography.labelMedium
    val text = modelName
    // 布局实测（debug）：模型名在 12sp 下需要多宽、这一格实际给了多宽
    val namePx = remember(modelName) {
        measurer.measure(modelName, style, maxLines = 1, softWrap = false).size.width
    }
    LaunchedEffect(modelName, labelMaxWidth) {
        traceLayout(
            context,
            "model='$modelName' name12sp=${(namePx / density).toInt()}dp slotMax=${labelMaxWidth.value.toInt()}dp text='$text'",
        )
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            // 触控 ≥48dp（模型名面板是高频入口，审计 P1-9）
            .heightIn(min = 48.dp)
            .clickable(onClickLabel = "切换模型与推理强度", onClick = onClick)
            .padding(horizontal = 2.dp, vertical = 6.dp),
    ) {
        // 文本吃掉剩余宽度（fill=false：短名字不会占满、长名字不会挤掉箭头）
        Box(modifier = Modifier.weight(1f, fill = false)) {
            ShrinkingLabel(
                text = text,
                maxWidth = labelMaxWidth,
                style = style,
                minFontSize = 12f,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        Icon(
            Icons.Default.ArrowDropDown,
            contentDescription = "切换模型与推理强度",
            modifier = Modifier.size(15.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 工作模式 Chip（计划 / 目标）：独立于标题与输入区。
 * 固定最小宽度 + 单行 + softWrap=false，输入内容再多也不会把它挤变形（Bug 3）。
 * 点击 = 退出该模式（切换入口仍在 + 菜单里）。
 */
/**
 * 会员引导卡（2026-11-16 用户拍板 A 方案）：出现在「云端能力被会员门禁拦下」之后，
 * 一条会话内可关闭；说明能做什么、不影响什么，主按钮跳会员页。不打扰正在进行的任务。
 */
@Composable
private fun CloudUpsellCard(
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                text = "云端环境需要会员",
                style = MaterialTheme.typography.titleSmall,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "开通后可用云端构建、逆向分析和云同步；本机任务不受影响。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) { Text("以后再说") }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onOpen) { Text("了解会员") }
            }
        }
    }
}

/**
 * 断点续跑横幅（2026-10-27 用户要求：持久任务队列 + 断点续跑）：
 * 上次任务被系统杀进程/App 退出打断时，在输入区上方给"继续/忽略"。
 */
@Composable
private fun ResumeRunBanner(
    journal: com.mobileagent.agent.RunJournal,
    onResume: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        ) {
            Icon(
                Icons.Default.History,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "上次任务在第 ${journal.step} 步被中断",
                    style = MaterialTheme.typography.labelMedium,
                )
                Text(
                    journal.userText.take(40),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.8f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(onClick = onResume) {
                Text("继续", style = MaterialTheme.typography.labelMedium)
            }
            TextButton(onClick = onDismiss) {
                Text("忽略", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun GoalBar(
    goal: ChatViewModel.GoalUi?,
    running: Boolean,
    onPause: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val label = com.mobileagent.agent.ModePolicy.goalBarText(goal?.text)
    val progress = goal?.let {
        com.mobileagent.agent.ModePolicy.goalProgressText(it.done, it.total)
    }
    // 2026-11-02 用户要求：按参考图做成一行细条（左边靶心图标 + "进行中的目标" + 目标；
    // 右边三个图标：暂停 / 编辑 / 删除）。点目标文字展开完整目标，不抢输入框空间。
    var expanded by remember { mutableStateOf(false) }
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp, vertical = 5.dp),
    ) {
        Column {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
            ) {
                // 打靶图标（箭指向靶心）：进行中的目标
                Icon(
                    Icons.Default.TrackChanges,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "进行中的目标",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = if (expanded) 5 else 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { expanded = !expanded },
                )
                GoalActionButton(
                    icon = Icons.Default.Pause,
                    description = if (running) "暂停" else "当前没有在执行",
                    enabled = running,
                    onClick = onPause,
                )
                GoalActionButton(
                    icon = Icons.Default.Edit,
                    description = "编辑目标",
                    onClick = onEdit,
                )
                GoalActionButton(
                    icon = Icons.Default.Delete,
                    description = "删除目标",
                    onClick = onDelete,
                )
            }
            if (expanded && progress != null) {
                Text(
                    "进度 $progress",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 38.dp, end = 12.dp, bottom = 6.dp),
                )
            }
        }
    }
}

/** 目标条右侧的小图标按钮（参考图那种细图标，点击区仍保证够大）。 */
@Composable
private fun GoalActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(36.dp),
    ) {
        Icon(
            icon,
            contentDescription = description,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.35f),
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun PlanReadyBar(
    goal: String,
    steps: List<String>,
    onStart: () -> Unit,
    onAdjust: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp, vertical = 6.dp),
    ) {
        Column(Modifier.padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "计划已生成（${steps.size} 步）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onAdjust) {
                    Text("调整", style = MaterialTheme.typography.labelMedium)
                }
                TextButton(onClick = onStart) {
                    Text("开始执行", style = MaterialTheme.typography.labelMedium)
                }
            }
            if (goal.isNotBlank()) {
                Text(
                    goal,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            steps.take(6).forEach { step ->
                Text(
                    "· $step",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
            if (steps.size > 6) {
                Text(
                    "…还有 ${steps.size - 6} 步",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "本轮只读探查，没有修改任何东西；确认后才开始执行。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/** 计划模式横幅：顶部一条，说明当前模式 + 退出；替代输入框上方的小椭圆 chip。 */
@Composable
private fun PlanModeBanner(onExit: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        ) {
            Icon(
                Icons.Default.Tune,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "计划模式",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    "只读探查，先给方案；你确认后才会动手",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onExit) {
                Text("退出", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun ModeChip(mode: ChatMode, onExit: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        shape = RoundedCornerShape(50),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
        modifier = Modifier
            .padding(start = 2.dp, top = 2.dp, bottom = 6.dp)
            .clip(RoundedCornerShape(50))
            .clickable(onClick = onExit),
    ) {
        // 宽度贴合内容：图标 + 模式名 + 关闭键紧挨着，不会在 ✕ 后面拖出一段空白
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
        ) {
            Icon(
                if (mode == ChatMode.PLAN) Icons.Default.Tune else Icons.Default.AutoAwesome,
                contentDescription = null,
                modifier = Modifier.size(13.dp),
            )
            Spacer(Modifier.width(5.dp))
            Text(
                mode.label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                softWrap = false,
            )
            Spacer(Modifier.width(4.dp))
            // ✕ 固定放在一个小方块里：点它或点整块都能退出该模式
            Box(modifier = Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = "退出${mode.label}",
                    modifier = Modifier.size(12.dp),
                )
            }
        }
    }
}

/** 输入卡片内的运行状态行：单行、无胶囊背景，作为卡片的一部分而不是浮窗。 */
@Composable
private fun RunStatusLine(
    status: String,
    startedAt: Long,
    cancelling: Boolean = false,
    onCorrect: () -> Unit = {},
) {
    var elapsedSeconds by remember(startedAt) {
        mutableLongStateOf((System.currentTimeMillis() - startedAt) / 1000)
    }
    LaunchedEffect(startedAt) {
        while (true) {
            elapsedSeconds = (System.currentTimeMillis() - startedAt) / 1000
            delay(1000)
        }
    }
    val shownStatus = if (cancelling) "正在停止 · 等待当前步骤返回…" else status
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 4.dp, top = 1.dp, bottom = 3.dp),
    ) {
        if (cancelling) {
            CircularProgressIndicator(modifier = Modifier.size(9.dp), strokeWidth = 1.5.dp)
            Spacer(Modifier.width(6.dp))
        } else {
            PulsingDot()
            Spacer(Modifier.width(7.dp))
        }
        // 执行深度徽标已移到顶栏（输入区只保留"正在做什么"，避免模式 chip + 长文案 + 秒数 + 改道挤成一行被截断）。
        // 状态文字占满剩余宽度（长命令在**中段**被省略），秒数固定在行尾 —
        // 否则长状态会把「· 223s」挤出屏幕（真机反馈过"看不到跑多久"）
        Text(
            shownStatus,
            style = MaterialTheme.typography.labelSmall,
            color = if (cancelling) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Text(
            " · 本轮 ${elapsedSeconds}s",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
        )
        // 停止中不让改道（任务马上要收尾，插话没有意义）；触控保持 M3 默认 48dp
        if (!cancelling) {
            TextButton(onClick = onCorrect) {
                Text(
                    "改道",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

/** 呼吸圆点：运行状态的视觉锚点（不依赖文字也能看出"它在动"）。 */
@Composable
private fun PulsingDot() {
    val transition = rememberInfiniteTransition(label = "runDot")
    val alpha by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "runDotAlpha",
    )
    Box(
        modifier = Modifier
            .size(7.dp)
            .graphicsLayer { this.alpha = alpha }
            .background(MaterialTheme.colorScheme.primary, CircleShape),
    )
}

/** 运行中顶部细进度条：2dp、主色，无渐变/发光；任务结束即消失。 */
@Composable
private fun RunEdgeGlow(active: Boolean) {
    AnimatedVisibility(visible = active) {
        LinearProgressIndicator(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp),
            color = MaterialTheme.colorScheme.tertiary,
            trackColor = Color.Transparent,
        )
    }
}

// ---------------------------------------------------------------- 语音输入（内置离线识别）

/** 首次使用语音时引导下载离线模型；下载中显示进度。 */
@Composable
private fun VoiceModelDialog(    downloading: Pair<Int, Int>?,
    onDownload: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.Mic, contentDescription = null) },
        title = { Text(if (downloading == null) "下载语音识别模型" else "正在下载模型…") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (downloading == null) {
                    Text(
                        "本机没有系统语音服务，KAI 内置了离线识别引擎（Vosk）。\n" +
                            "首次使用需下载中文识别模型（约 42MB，仅下载一次，之后全程离线可用）。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    val (done, total) = downloading
                    Text(
                        "$done MB / $total MB",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    LinearProgressIndicator(
                        progress = { (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            if (downloading == null) {
                Button(onClick = onDownload) { Text("下载（约 42MB）") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(if (downloading == null) "暂不使用" else "后台下载") }
        },
    )
}

/** 录音中的实时波形：振幅驱动条形高度（对齐 DeepSeek 桌面端的语音输入观感）。 */
@Composable
private fun VoiceWaveform(amplitude: Float, partial: String, modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "voiceWave")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2 * Math.PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing)),
        label = "phase",
    )
    val barColor = MaterialTheme.colorScheme.primary
    Column(modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(38.dp),
        ) {
            val bars = 32
            val gap = 3.dp.toPx()
            val barWidth = (size.width - gap * (bars - 1)) / bars
            val midY = size.height / 2
            val amp = amplitude.coerceIn(0f, 1f)
            for (i in 0 until bars) {
                val wave = abs(sin(phase + i * 0.55f))
                val height = 3.dp.toPx() +
                    wave * (0.18f + 0.82f * amp.coerceAtLeast(0.08f)) * (size.height - 4.dp.toPx())
                drawRoundRect(
                    color = barColor,
                    topLeft = Offset(i * (barWidth + gap), midY - height / 2),
                    size = Size(barWidth, height),
                    cornerRadius = CornerRadius(barWidth / 2),
                )
            }
        }
        if (partial.isNotBlank()) {
            Text(
                partial,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        } else {
            Text(
                "正在聆听，说完停顿即断句；点右侧红色按钮结束",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/** 输入卡片控制条上的紧凑选项（图标 + 文字，无边框，点击弹层）。 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ControlChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    /** 传入时限宽并启用跑马灯：文字过长时自动滚动展示完整内容（如模型名） */
    labelMaxWidth: androidx.compose.ui.unit.Dp? = null,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 5.dp, vertical = 5.dp),
    ) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(13.dp), tint = iconTint)
        Spacer(Modifier.width(3.dp))
        if (labelMaxWidth != null) {
            ShrinkingLabel(text = label, maxWidth = labelMaxWidth)
        } else {
            Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}

/**
 * 动态字号标签：名字过长时自动缩小字号（每级 -1sp，最低 7sp）直到完整放下，
 * 不滚动、不省略；极长名字（最小字号仍放不下）才用省略号兜底。
 * 用于控制条上的模型名——完整可见比任何滚动动画都直观。
 */
@Composable
private fun ShrinkingLabel(
    text: String,
    maxWidth: Dp,
    style: TextStyle = MaterialTheme.typography.labelSmall,
    minFontSize: Float = 12f,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val maxPx = with(density) { maxWidth.toPx() }
    // 测量结果缓存：这个 composable 在输入卡里会随每个流式 token 重组，
    // 每次重组 6+ 次 TextMeasurer.measure 是纯开销（审计 P1-1）。
    val fontSize = remember(text, maxPx, style, minFontSize, measurer) {
        var size = style.fontSize.value
        while (size > minFontSize) {
            val w = measurer
                .measure(text, style.copy(fontSize = size.sp), maxLines = 1, softWrap = false)
                .size
                .width
            if (w <= maxPx) break
            size -= 1f
        }
        size
    }
    Text(
        text,
        style = style.copy(fontSize = fontSize.sp),
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

// ---------------------------------------------------------------- 任务清单面板

/** 任务清单每页条数：超过 10 条时用 ‹ › 翻页，不再有"展开全部"这种点不动的提示。 */
private const val TODO_PAGE_SIZE = 10

/**
 * 单条消息正文渲染上限（2026-11-19 白屏防御）：
 * 真机事故=超大工具输出/长文回答把 Compose 排版打爆（主线程卡死/白屏，重启恢复会话
 * 又渲染同一条巨物 → 重启也白屏）。2 万字符 Markdown（约几百段）在低端机可承受；
 * 超出部分折叠成提示条——完整内容仍在消息里（复制/落库/模型上下文不受影响）。
 */
private const val MAX_RENDER_TEXT_CHARS = 20_000

@Composable
private fun TodoPanel(
    todos: List<TodoItem>,
    running: Boolean,
    interrupted: Boolean = false,
    modifier: Modifier = Modifier,
) {
    // collapsed=true 时整块收成一行标题（真正"不挡视野"）；
    // rememberSaveable：切页面回来保持折叠状态与页码
    var collapsed by rememberSaveable { mutableStateOf(false) }
    var page by rememberSaveable { mutableStateOf(0) }
    val pageCount = if (todos.isEmpty()) 1 else (todos.size + TODO_PAGE_SIZE - 1) / TODO_PAGE_SIZE
    val pageIndex = page.coerceIn(0, pageCount - 1)
    val shown = todos.drop(pageIndex * TODO_PAGE_SIZE).take(TODO_PAGE_SIZE)
    val done = todos.count { it.isDone }
    // 清单变短（换会话/任务被删）后把页码收回来，避免停在不存在的页上
    LaunchedEffect(pageCount) { if (page > pageCount - 1) page = pageCount - 1 }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { collapsed = !collapsed },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Default.Check,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                "任务清单",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.weight(1f),
            )
            Text(
                "$done/${todos.size}",
                style = MaterialTheme.typography.labelMedium,
                color = if (done == todos.size) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Spacer(Modifier.width(4.dp))
            Icon(
                if (collapsed) Icons.Default.ExpandMore else Icons.Default.ExpandLess,
                contentDescription = if (collapsed) "展开任务清单" else "折叠任务清单",
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!collapsed) {
            // 中断快照恢复出来的清单：明确告诉用户"这是上次没做完的"，并给继续的办法
            if (interrupted) {
                Text(
                    "上次任务中断，清单已保留；说「继续」可以接着做。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
            }
            shown.forEach { item -> TodoRow(item, running) }
            if (pageCount > 1) {
                // 翻页行：‹ 上一页 · 页码 · 共 N 项 · 下一页 ›（超过一页才出现）
                // 触控保持 M3 默认 48dp（之前显式关掉最小触控、26dp 可点区，误触率高——审计 P1-9）
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = { page = pageIndex - 1 },
                        enabled = pageIndex > 0,
                    ) {
                        Icon(
                            Icons.Default.ChevronLeft,
                            contentDescription = "上一页",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Text(
                            "${pageIndex + 1} / $pageCount",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 6.dp),
                        )
                        Text(
                            "共 ${todos.size} 项",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.weight(1f))
                        IconButton(
                            onClick = { page = pageIndex + 1 },
                            enabled = pageIndex < pageCount - 1,
                        ) {
                            Icon(
                                Icons.Default.ChevronRight,
                                contentDescription = "下一页",
                                modifier = Modifier.size(18.dp),
                            )
                    }
                }
            }
        }
    }
}

@Composable
private fun TodoRow(item: TodoItem, running: Boolean) {
    Row(
        modifier = Modifier.padding(start = 4.dp, top = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 转圈只在任务确实运行时出现：残留的 in_progress 退化为待办圆圈
        when (todoRowState(item, running)) {
            TodoRowState.DONE -> Icon(
                Icons.Default.CheckCircle,
                contentDescription = "已完成",
                modifier = Modifier.size(15.dp),
                tint = MaterialTheme.colorScheme.primary,
            )

            TodoRowState.RUNNING -> CircularProgressIndicator(
                modifier = Modifier.size(13.dp),
                strokeWidth = 2.dp,
            )

            TodoRowState.PENDING -> Icon(
                Icons.Default.RadioButtonUnchecked,
                contentDescription = "待办",
                modifier = Modifier.size(15.dp),
                tint = MaterialTheme.colorScheme.outline,
            )
        }
        Spacer(Modifier.width(7.dp))
        Text(
            item.text,
            style = MaterialTheme.typography.bodySmall,
            textDecoration = if (item.isDone) TextDecoration.LineThrough else null,
            color = if (item.isDone) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ---------------------------------------------------------------- 提问卡片（ask_user / confirm_route）

/**
 * 多题卡片：一次呈现、左右切换、一次提交（2026-10-27）。
 *
 * 设计依据（agenticuxpatterns / NN-g）：
 * - 打包提问（一次会话问完）但**逐题呈现**，避免一张长表单压垮人；
 * - 必须有进度（1/3）、必须有"跳过"（用默认值）、必须能自由输入；
 * - 答完一次性提交，之后视为已确认，不再逐题追问。
 */
@Composable
private fun MultiQuestionCard(
    pending: com.mobileagent.tools.QuestionGate.Pending,
    onAnswer: (String) -> Unit,
) {
    val qs = pending.questions
    var page by remember(pending.id) { androidx.compose.runtime.mutableIntStateOf(0) }
    // 每题的选择（多选会有多个）与自由输入，按 pending.id 重置
    val picks = remember(pending.id) {
        androidx.compose.runtime.mutableStateListOf<List<String>>().apply {
            repeat(qs.size) { add(emptyList()) }
        }
    }
    val texts = remember(pending.id) {
        androidx.compose.runtime.mutableStateListOf<String>().apply {
            repeat(qs.size) { add("") }
        }
    }
    val cur = qs[page.coerceIn(0, qs.lastIndex)]
    val isLast = page == qs.lastIndex
    val canNext = texts[page].isNotBlank() || picks[page].isNotEmpty()

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 340.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            // 头部：标题 + 进度
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.Psychology,
                    contentDescription = null,
                    modifier = Modifier.size(17.dp),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    "开工前确认",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    "${page + 1}/${qs.size}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            // 题目 + 选项 + 输入（可滚动）
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    cur.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(top = 8.dp, bottom = 6.dp),
                )
                cur.options.forEach { opt ->
                    val picked = opt.label in picks[page]
                    val recommended = cur.defaultLabel == opt.label
                    Surface(
                        color = if (picked) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surface
                        },
                        shape = RoundedCornerShape(10.dp),
                        border = if (picked) {
                            BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                        } else {
                            null
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                            .clickable {
                                picks[page] = if (cur.multiple) {
                                    if (picked) picks[page] - opt.label else picks[page] + opt.label
                                } else {
                                    listOf(opt.label)
                                }
                                if (cur.multiple || picks[page].isNotEmpty()) texts[page] = ""
                            },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            // 单选画圆点，多选画方框：让人一眼看出能不能多选
                            Box(
                                modifier = Modifier
                                    .padding(top = 3.dp)
                                    .size(13.dp)
                                    .clip(
                                        if (cur.multiple) RoundedCornerShape(3.dp) else RoundedCornerShape(50),
                                    )
                                    .background(
                                        if (picked) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.surface,
                                    )
                                    .border(
                                        width = 1.5.dp,
                                        color = if (picked) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.outline,
                                        shape = if (cur.multiple) RoundedCornerShape(3.dp)
                                        else RoundedCornerShape(50),
                                    ),
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        opt.label,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (recommended) {
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            "推荐",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                                if (opt.description.isNotBlank()) {
                                    Text(
                                        opt.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                // 自由输入：选选项和写想法在同一处，不用切到下面的大输入框
                OutlinedTextField(
                    value = texts[page],
                    onValueChange = {
                        texts[page] = it
                        if (it.isNotBlank()) picks[page] = emptyList()
                        if (it.isBlank() && cur.defaultLabel != null && picks[page].isEmpty()) {
                            // 清空输入后不自动回填，交给用户自己决定
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    placeholder = {
                        Text(
                            "或写你的想法…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    textStyle = MaterialTheme.typography.bodySmall,
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surface,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                    ),
                )
            }

            // 底部：上一题 / 跳过 / 下一题·提交
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    enabled = page > 0,
                    onClick = { if (page > 0) page -= 1 },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp),
                ) {
                    Text("‹ 上一题", style = MaterialTheme.typography.labelMedium)
                }
                TextButton(
                    onClick = {
                        // 跳过 = 用默认值（没有默认值就记"未指定"，不阻塞流程）
                        picks[page] = listOfNotNull(cur.defaultLabel)
                        texts[page] = ""
                        if (isLast) {
                            onAnswer(buildAnswerSheet(qs, picks, texts))
                        } else {
                            page += 1
                        }
                    },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp),
                ) {
                    Text("跳过", style = MaterialTheme.typography.labelMedium)
                }
                Spacer(Modifier.weight(1f))
                Button(
                    enabled = canNext || isLast,
                    onClick = {
                        if (isLast) {
                            onAnswer(buildAnswerSheet(qs, picks, texts))
                        } else {
                            page += 1
                        }
                    },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        horizontal = 14.dp,
                        vertical = 8.dp,
                    ),
                ) {
                    Text(
                        if (isLast) "提交全部" else "下一题 ›",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

/** 把每题的选择/输入拼成给模型看的文本。 */
private fun buildAnswerSheet(
    qs: List<com.mobileagent.tools.QuestionGate.Question>,
    picks: List<List<String>>,
    texts: List<String>,
): String = qs.mapIndexed { i, q ->
    val ans = texts.getOrNull(i).orEmpty().trim()
        .ifBlank { picks.getOrNull(i).orEmpty().joinToString("、") }
        .ifBlank { "（跳过，用默认）" }
    "Q${i + 1} ${q.title}：$ans"
}.joinToString("\n")


@Composable
private fun QuestionCard(
    pending: com.mobileagent.tools.QuestionGate.Pending,
    onAnswer: (String) -> Unit,
) {
    // 2026-10-27：多题模式（AI 一次整理 2~3 个问题）走独立卡片：
    // 一张卡里左右切换、答完一次性提交，而不是弹三次。
    if (pending.questions.size > 1) {
        MultiQuestionCard(pending, onAnswer)
        return
    }
    // confirm_route 的 question 以「路线确认：」开头（见 ConfirmRouteTool）：
    // 这是"选方案"而不是"回答一个问题"，标题/正文要分开渲染，否则推荐理由会被 5 行截断。
    val isRouteConfirm = pending.question.startsWith("路线确认：")
    val questionLines = remember(pending.id) {
        pending.question.lines().map { it.trim() }.filter { it.isNotBlank() }
    }
    // 选中与确认分离：点选项只是"选中"，再点「确认选择」才提交——
    // 整卡点击即提交在长文本里极易误触（审计 P1-4）。
    var selectedIndex by remember(pending.id) { mutableStateOf<Int?>(null) }
    var expandedIndex by remember(pending.id) { mutableStateOf<Int?>(null) }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        // 整卡限高：选项再多也不把「确认」按钮顶出屏幕/被输入框盖住
        modifier = Modifier
            .fillMaxWidth()
            // 2026-10-27：卡片内自带输入框，限高回调到 300dp（选项区滚动，输入框固定底部）
            .heightIn(max = 300.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (isRouteConfirm) Icons.Default.AccountTree else Icons.Default.Psychology,
                    contentDescription = null,
                    modifier = Modifier.size(17.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    if (isRouteConfirm) "请选择执行方案" else "KAI 需要你确认",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            // 正文 + 选项放进限高滚动区（≤240dp）；「确认/发送回答」按钮固定在卡片底部，
            // 选项再多、描述再长也不会把提交按钮顶出屏幕（审计 P1-1）。
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
            ) {
                if (isRouteConfirm) {
                    // 分块渲染：目标 / 推荐 / 理由 各占一行，不再整段截断
                    Column(modifier = Modifier.padding(top = 6.dp, bottom = 4.dp)) {
                        questionLines.forEach { line ->
                            Text(
                                line,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }
                } else {
                    Text(
                        pending.question,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 6.dp, bottom = 4.dp),
                    )
                }
                pending.options.forEachIndexed { index, option ->
                    val selected = selectedIndex == index
                    val expanded = expandedIndex == index
                    Surface(
                        color = if (selected) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surface
                        },
                        shape = RoundedCornerShape(10.dp),
                        border = if (selected) {
                            BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                        } else {
                            null
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                            .clickable(onClickLabel = "选中这个选项") { selectedIndex = index },
                    ) {
                        // 2026-10-27：8dp → 5dp。选项是"选一个"，不是内容展示，不需要那么松。
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    option.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f),
                                )
                                if (selected) {
                                    Text(
                                        "已选",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                            if (option.description.isNotBlank()) {
                                Text(
                                    option.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    // 2026-10-27：默认 2 行 → 1 行。三张卡各少一行，整卡立省 60dp。
                                    maxLines = if (expanded) Int.MAX_VALUE else 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                )
                                if (option.description.length > 26) {
                                    Text(
                                        if (expanded) "收起" else "展开详情",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier
                                            .clickable {
                                                // 展开详情只切换展开态，绝不提交答案（整卡点击已分离）
                                                expandedIndex = if (expanded) null else index
                                            }
                                            .padding(top = 6.dp, bottom = 6.dp, end = 12.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            // 固定底部：**卡片内输入框** + 提交按钮
            //
            // 2026-10-27：原来是"若都不合适，直接在下方输入框写下你的意见"——
            // 把用户往底部那个大输入框赶，结果键盘一弹、卡片一占，输入区被挤成一条缝，
            // 用户反馈"想自己写想法时特别别扭"。现在把输入框搬进卡片：
            // 选选项和写自己的想法在同一处，不用来回切视线。
            var freeText by remember(pending.id) { mutableStateOf("") }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = freeText,
                    onValueChange = {
                        freeText = it
                        // 一旦开始自由输入，就取消选项选中（两者只能选一个，避免歧义）
                        if (it.isNotBlank()) selectedIndex = null
                    },
                    modifier = Modifier.weight(1f),
                    placeholder = {
                        Text(
                            "或直接写你的想法…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    textStyle = MaterialTheme.typography.bodySmall,
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surface,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                    ),
                )
                Spacer(Modifier.width(8.dp))
                Button(
                    enabled = selectedIndex != null || freeText.isNotBlank(),
                    onClick = {
                        val text = freeText.trim()
                        if (text.isNotBlank()) {
                            onAnswer(text)
                        } else {
                            selectedIndex?.let { onAnswer(pending.options[it].label) }
                        }
                    },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        horizontal = 14.dp,
                        vertical = 8.dp,
                    ),
                ) {
                    Text(
                        if (isRouteConfirm) "确认" else "发送",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ChoiceSheet(
    title: String,
    subtitle: String?,
    options: List<Pair<String, String>>,
    selectedIndex: Int,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            subtitle?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Spacer(Modifier.height(8.dp))
            options.forEachIndexed { index, (label, description) ->
                val selected = index == selectedIndex
                Surface(
                    color = if (selected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp)
                        .clickable { onPick(index) },
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                        Text(
                            label,
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (selected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                        if (description.isNotBlank()) {
                            Text(
                                description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

// ---------------------------------------------------------------- 消息渲染

/**
 * 思考链折叠卡：思考中实时流式展开；正文开始输出后自动收起为一行摘要，
 * 随时可点开回看完整思考（对齐 Codex / Claude Code 的 thinking 交互）。
 */
@Composable
private fun ThinkingCard(
    /** 已加载的思考正文；null = 历史消息尚未懒加载（只显示长度摘要，展开时才去查库）。 */
    thinking: String?,
    /** DB 里记录的思考链字符数（未加载正文时用它显示「N 字」）。 */
    thinkingLength: Int = 0,
    live: Boolean,
    /** 首次展开时加载正文（null = 已加载 / live 流式 / 无需加载）。 */
    onLoadThinking: (() -> Unit)? = null,
) {
    var expanded by rememberSaveable(live) { mutableStateOf(live) }
    // 历史消息用 DB 记录的字符数（加载前后数字稳定）；live 流式思考没有 DB 长度，用当前正文长度
    val summaryLength = if (thinkingLength > 0) thinkingLength else thinking?.length ?: 0
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(10.dp),
        // A3：展开/收起时高度平滑过渡（0.8/380 弹簧），不再硬跳
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(animationSpec = spring(dampingRatio = 0.8f, stiffness = 380f)),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        expanded = !expanded
                        // 首次展开历史消息：正文还没加载 → 去 DB 懒加载（已加载/正在加载时 VM 内会去重）
                        if (expanded) onLoadThinking?.invoke()
                    },
            ) {
                // A3：正在思考 → 已深度思考 用淡入淡出，避免文字硬跳
                Crossfade(
                    targetState = live,
                    animationSpec = tween(durationMillis = 180),
                    label = "thinkingHeader",
                ) { isLive ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (isLive) {
                            CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "正在思考…",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Icon(
                                Icons.Default.Psychology,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "已深度思考（$summaryLength 字）· 点击${if (expanded) "收起" else "展开"}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                if (thinking == null) {
                    // 历史消息点赞展开：正文还在 DB 里，先转圈；加载完成后组合里 thinking 变非空自动换成正文
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "正在加载思考内容…",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    // 长思考链不能塞进一个 Text 整体排版：几万字时每帧全量重排会明显卡顿
                    // （用户反馈"展开很卡、折叠就不卡"）。改成按行懒加载：
                    // LazyColumn 只排版可见的十几行，流式期间开销与思考长度无关。
                    val lines = remember(thinking) { thinking.split('\n') }
                    val thinkScroll = rememberLazyListState()
                    LaunchedEffect(lines.size, live) {
                        if (live && lines.isNotEmpty()) thinkScroll.scrollToItem(lines.lastIndex)
                    }
                    LazyColumn(
                        state = thinkScroll,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp)
                            .heightIn(max = 240.dp),
                    ) {
                        items(lines.size) { i ->
                            Text(
                                lines[i],
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * A2（已降级）：流式正文曾用"每 16ms 逐字推进"的动画，但那是每帧一次全量 Text 重排
 * （长回答 5k+ 字时明显掉帧），而且网络本来就会分块到达，观感收益很低。
 * 现在直接显示完整文本；保留函数名只是为了不牵动调用点（审计 P1-1）。
 */
@Composable
private fun SmoothStreamingText(text: String, style: TextStyle) {
    Text(text, style = style)
}

/** A1：刚发送的用户消息入场（0.96→1、上浮 8dp、200ms）。历史消息不播。 */
@Composable
private fun UserBubbleEntrance(animate: Boolean, content: @Composable () -> Unit) {
    if (!animate) {
        content()
        return
    }
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        progress.animateTo(
            1f,
            tween(durationMillis = 200, easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)),
        )
    }
    Box(
        modifier = Modifier.graphicsLayer {
            val p = progress.value
            val s = 0.96f + 0.04f * p
            scaleX = s
            scaleY = s
            translationY = 8f * (1f - p) * density
        },
    ) {
        content()
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun UserBubble(
    text: String,
    images: List<String>,
    files: List<com.mobileagent.data.repo.FileAttachment> = emptyList(),
    canEdit: Boolean = false,
    onEditResend: () -> Unit = {},
    onMore: () -> Unit = {},
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var imageViewer by remember { mutableStateOf<ImageBitmap?>(null) }
    var menuOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End,
    ) {
        if (images.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.8f)
                    .padding(bottom = 4.dp),
                horizontalAlignment = Alignment.End,
            ) {
                images.forEach { b64 ->
                    // 用户发的图片也能点开全屏（审计 P2-9）；解码在 IO 线程（produceState）
                    UserImageThumb(base64 = b64, onOpen = { bmp -> imageViewer = bmp })
                }
            }
        }
        if (files.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.8f)
                    .padding(bottom = 4.dp),
                horizontalAlignment = Alignment.End,
            ) {
                files.forEach { file ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.padding(vertical = 2.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Icon(
                                Icons.Default.Description,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "${file.name}（${file.humanSize()}）",
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
        if (text.isNotBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(14.dp, 14.dp, 4.dp, 14.dp),
            ) {
                SelectionContainer {
                    Text(
                        text,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }
        // 气泡下方操作行：仅图片/文件消息也要有「更多操作」（编辑重发能回填附件——审计 P2-5）。
        // 复制只在有文本时出现；编辑重发收进菜单 + 二次确认（审计 P0-1）。
        Row(
            modifier = Modifier.padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (text.isNotBlank()) {
                // 触控 48dp、视觉 16dp（审计 P1-9）
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(onClickLabel = "复制这条消息") {
                            clipboard.setText(AnnotatedString(text))
                            Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Default.ContentCopy,
                        contentDescription = "复制",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Box(contentAlignment = Alignment.Center) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(onClickLabel = "更多操作") { menuOpen = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Default.MoreVert,
                        contentDescription = "更多操作",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    if (canEdit) {
                        DropdownMenuItem(
                            text = { Text("编辑重发…") },
                            leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onEditResend()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("选择/删除消息") },
                        leadingIcon = { Icon(Icons.Default.Checklist, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onMore()
                        },
                    )
                }
            }
        }
    }
    imageViewer?.let { bmp ->
        Dialog(onDismissRequest = { imageViewer = null }) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .clickable { imageViewer = null },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = bmp,
                    contentDescription = "图片消息大图",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

/** 用户消息里的图片缩略图：IO 解码 + 点击全屏（旧实现主线程 composition 解码且不可点）。 */
@Composable
private fun UserImageThumb(base64: String, onOpen: (ImageBitmap) -> Unit) {
    val bitmap by produceState<ImageBitmap?>(initialValue = null, key1 = base64) {
        value = withContext(Dispatchers.IO) { decodeBase64Image(base64) }
    }
    bitmap?.let { bmp ->
        Image(
            bitmap = bmp,
            contentDescription = "图片消息（点击查看大图）",
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClickLabel = "查看大图") { onOpen(bmp) },
        )
    }
}

/**
 * 输入卡片下方的状态行。
 *
 * 2026-10-27 整改（P0-7）：**平时不显示任何 token 数字**。
 * 旧实现常驻一行「N 条 · 26.7k/1048.6k · 已用 3% · 缓存 17%」——
 * 用户看不懂 token，只看得懂"我才说一句话就用掉这么多"，直接摧毁信任感。
 * 现在只在上下文快满（≥80%）时给一句可行动的中文提醒，其余情况整行不占位。
 * 详细用量仍可在「我的 → 用量」和单条消息的展开详情里看到。
 */
@Composable
private fun ComposerStatusRow(
    ctx: ContextUsageState,
    turns: Int = 0,
    steps: Int = 0,
    onClick: () -> Unit,
) {
    // 2026-10-27 恢复常驻显示（用户反馈："那个缓存率和上下文圆圈怎么没了"）。
    // 之前为了"少一点噪音"改成只在 ≥80% 提示，结果用户完全看不到上下文用了多少，
    // 反而更没底。现在做成极轻的一行：小圆环 + 百分比 + 缓存命中率，只在超阈值时变色。
    val pct = (ctx.ratio * 100).roundToInt().coerceIn(0, 100)
    val danger = ctx.ratio >= 0.85f
    val accent = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.surfaceVariant
    val mute = MaterialTheme.colorScheme.onSurfaceVariant
    val cache = ctx.cacheHitRatio?.let { (it * 100).roundToInt() }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 22.dp, end = 22.dp, bottom = 2.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 用量圆环（14dp，描边 2dp，从 12 点方向顺时针）
        androidx.compose.foundation.Canvas(modifier = Modifier.size(13.dp)) {
            val stroke = 2.dp.toPx()
            val inset = stroke / 2f
            drawArc(
                color = track,
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = androidx.compose.ui.geometry.Offset(inset, inset),
                size = androidx.compose.ui.geometry.Size(size.width - stroke, size.height - stroke),
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke),
            )
            drawArc(
                color = accent,
                startAngle = -90f,
                sweepAngle = 360f * ctx.ratio.coerceIn(0f, 1f),
                useCenter = false,
                topLeft = androidx.compose.ui.geometry.Offset(inset, inset),
                size = androidx.compose.ui.geometry.Size(size.width - stroke, size.height - stroke),
                style = androidx.compose.ui.graphics.drawscope.Stroke(
                    width = stroke,
                    cap = androidx.compose.ui.graphics.StrokeCap.Round,
                ),
            )
        }
        Spacer(Modifier.width(5.dp))
        Text(
            "上下文 $pct%",
            style = MaterialTheme.typography.labelSmall,
            color = if (danger) MaterialTheme.colorScheme.error else mute,
        )
        if (cache != null) {
            Text(
                "  ·  缓存 $cache%",
                style = MaterialTheme.typography.labelSmall,
                color = mute,
            )
        }
        // 2026-10-27：按用户给的参考图补上"轮次 / 步数 / 累计 token"，
        // 只有一项圆环太单调，而且看不出这个会话到底跑了多少活。
        if (turns > 0 || steps > 0) {
            Text(
                "  ·  本会话 ${turns} 轮 ${steps} 步",
                style = MaterialTheme.typography.labelSmall,
                color = mute,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
        if (ctx.totalTokens > 0) {
            Text(
                "  ·  " + formatTokens(ctx.totalTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) + " tok",
                style = MaterialTheme.typography.labelSmall,
                color = mute,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
        if (danger) {
            Text(
                "  ·  点这里开新话题",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/**
 * 圆形上下文用量环（功能 3）：环内显示百分比，点击展开详情。
 * 从顶栏移到这里：不再占顶部空间，也不会被标题/内容挤压。
 */
@Composable
private fun ContextDialog(
    ctx: ContextUsageState,
    running: Boolean,
    compacting: Boolean,
    onCompact: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.DataUsage, contentDescription = null) },
        title = { Text("上下文用量") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // 2026-11-18 体验分层：主行只留用户要决策的三件事（用了多少/还剩多少/什么时候自动压缩），
                // 上次实测/估算/缓存/窗口值等口径明细折叠——全平铺 11 行数字对普通用户是工程视角过载。
                InfoRow("消息条数", "${ctx.messageCount} 条")
                InfoRow(
                    "已用上下文",
                    "${formatTokens(ctx.used)} / ${formatTokens(ctx.contextWindow)} tokens" +
                        "（${String.format(java.util.Locale.US, "%.0f", ctx.ratio * 100)}%）",
                )
                InfoRow(
                    "剩余可用",
                    "${formatTokens((ctx.contextWindow - ctx.used).coerceAtLeast(0))} tokens",
                )
                InfoRow(
                    "自动压缩",
                    if (ctx.compactLimitTokens > 0) {
                        "用到 " + formatTokens(ctx.compactLimitTokens) +
                            "（窗口的 ${String.format(java.util.Locale.US, "%.0f", ctx.compactPercent * 100)}%）时自动压缩，不用管"
                    } else {
                        "按窗口比例自动压缩"
                    },
                )
                var showDetails by remember { mutableStateOf(false) }
                TextButton(
                    onClick = { showDetails = !showDetails },
                    contentPadding = PaddingValues(0.dp),
                    modifier = Modifier.align(Alignment.Start),
                ) {
                    Text(if (showDetails) "收起技术明细" else "查看技术明细")
                }
                if (showDetails) {
                    InfoRow("上次请求实际用量", ctx.lastPromptTokens?.let { "$it tokens" } ?: "尚未请求")
                    // 「预计下一次」= 上次实测 + 之后本轮新增内容的启发式估算（TokenMeter 投影）。
                    // 只在任务运行中（有真实锚点 + 有新增）显示：跑完刷新后就用下面的「当前估算」，
                    // 两个数字含义不同，不能并列展示成两个"上下文大小"（会让用户不知道该信哪个）。
                    ctx.projectedTokens?.let { projected ->
                        InfoRow("预计下一次（参考）", "${formatTokens(projected)} tokens")
                    }
                    InfoRow(
                        "缓存命中",
                        ctx.cacheHitRatio?.let { r ->
                            String.format(
                                java.util.Locale.US,
                                "%s tokens（%.0f%%）",
                                formatTokens(ctx.cachedTokens ?: 0),
                                r * 100,
                            )
                        } ?: "端点未提供",
                    )
                    InfoRow("当前估算", "约 ${ctx.estimatedTokens} tokens")
                    InfoRow("上下文窗口", "${ctx.contextWindow} tokens")
                    InfoRow("历史摘要", if (ctx.hasSummary) "已生成（更早对话已压缩）" else "无")
                    Text(
                        "「预计下一次」= 上次请求实测 + 之后新增内容的估算，任务跑着时会先于下一次真实请求变化；" +
                            "它只是参考值，不用于计费，也不决定是否压缩。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    // 2026-11-18 信息收敛（R12）：不讲压缩线的计算口径（渠道声明/手动覆盖），
                    // 用户只需要知道"快满会自动压缩、也可手动"。
                    "上下文快满时会自动压缩历史，不影响任务继续；也可以手动压缩。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onCompact, enabled = !running && !compacting) {
                Text(if (compacting) "压缩中…" else "立即压缩")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(120.dp),
        )
        Text(value, style = MaterialTheme.typography.bodySmall)
    }
}

/** @ 文件引用补全：工作区文件列表（点击把 @token 替换为完整相对路径）。 */
@Composable
private fun FileMentionPicker(files: List<String>, onPick: (String) -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .heightIn(max = 240.dp)
                .verticalScroll(rememberScrollState())
                .padding(vertical = 4.dp),
        ) {
            Text(
                "引用工作区文件",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            )
            files.forEach { rel ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPick(rel) }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Default.Description,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        rel,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun SkillPicker(
    skills: List<SkillSuggestion>,
    onPick: (String) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .heightIn(max = 180.dp)
                .verticalScroll(rememberScrollState())
                .padding(vertical = 4.dp),
        ) {
            Text(
                if (skills.size > 5) "技能（共 " + skills.size + " 个，上下滑动查看；点击插入）" else "技能（点击插入）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            )
            skills.forEach { skill ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPick(skill.name) }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "/${skill.name}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontFamily = FontFamily.Monospace,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        skill.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** 等待首个 token/需求理解阶段的助手位占位（Codex 式：思考标识出现在回复位置）。 */
@Composable
private fun AssistantThinkingPlaceholder(status: String = "") {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // A5：显示当前阶段（已读取技能/已准备工具/模型响应中），而不是笼统的"正在思考"。
        ThinkingIndicator(prefix = status.ifBlank { "模型响应中…" })
    }
}

@Composable
private fun AssistantBlock(
    messageId: Long = 0,
    onMore: () -> Unit = {},
    text: String,
    thinking: String?,
    /** 思考链字符数（历史消息正文未随列表加载，用它显示「已深度思考（N 字）」）。 */
    thinkingLength: Int = 0,
    /** 历史思考链懒加载入口：思考卡首次展开时调用一次。 */
    onLoadThinking: (Long) -> Unit = {},
    tools: List<ToolCard>,
    live: Boolean,
    running: Boolean,
    /** A5：当前运行阶段文案（已读取技能/已准备工具/模型响应中），用于等待中的思考位。 */
    statusText: String = "",
    /** 运行中是否为本轮最后一段：只有最后一段显示「正在执行」活动头。 */
    isLastLive: Boolean = false,
    /** 用户主动停止的最后一轮：活动头显示「已停止」。 */
    stopped: Boolean = false,
    /** 这条回答的用量信息（「输入 17.7k · 输出 512 · 缓存 99% · 耗时 8.4s」） */
    stats: String? = null,
    /** 回复里提到的产物文件（已解析成真实路径）：正文没写全路径也能在回复结尾给「打开」卡片 */
    deliverables: List<String> = emptyList(),
    /** 工具验证截图/证据图（本机路径）：任务结束时直接列在回答下面可点开大图。 */
    evidenceImages: List<String> = emptyList(),
    /** 本块在列表里的稳定 key：执行过程的折叠状态按它记住 */
    groupKey: String = "",
    /** 最后一条已完成的回答才给「重新生成」 */
    canRegenerate: Boolean = false,
    onRegenerate: () -> Unit = {},
    /** 回答朗读：设备有 TTS 且用户开启时才显示按钮（2026-11-11）。 */
    ttsEnabled: Boolean = false,
    ttsSpeaking: Boolean = false,
    onSpeak: () -> Unit = {},
    onStopSpeaking: () -> Unit = {},
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 思考：本步自己的思考过程，收成一张可展开的小卡（不占正文位置）
        if (!thinking.isNullOrBlank() || thinkingLength > 0) {
            ThinkingCard(
                thinking = thinking,
                thinkingLength = thinkingLength,
                live = isThinkingStreaming(live, running, text, tools.size),
                onLoadThinking = if (thinking == null && thinkingLength > 0 && messageId > 0L) {
                    { onLoadThinking(messageId) }
                } else {
                    null
                },
            )
        }
        // 本步回答正文
        when {
            text.isNotBlank() -> {
                // 2026-11-19 白屏防御（真机事故：超大工具输出/长文回答进入消息后把渲染打爆，
                // 冷启动恢复会话又要渲染同一条巨物 → 重启也白屏）。单条正文渲染封顶，
                // 完整内容仍在消息里（复制/落库不受影响），只是不全部排版。
                val renderText = if (text.length > MAX_RENDER_TEXT_CHARS) {
                    text.take(MAX_RENDER_TEXT_CHARS)
                } else {
                    text
                }
                if (text.length > MAX_RENDER_TEXT_CHARS) {
                    Text(
                        "本条内容约 ${(text.length / 1000)}k 字，过长部分已折叠，不影响任务执行",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 2.dp),
                    )
                }
                if (live && running) {
                    SmoothStreamingText(renderText, MaterialTheme.typography.bodyMedium)
                } else {
                    MarkdownText(renderText, textStyle = MaterialTheme.typography.bodyMedium)
                }
                val linkedFiles = remember(text, deliverables) {
                    (FileLinks.extract(text) + deliverables).distinct()
                }
                if (linkedFiles.isNotEmpty() && !(live && running)) {
                    LinkedFilesColumn(paths = linkedFiles)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (live && running) {
                        StreamingCursor()
                        Spacer(Modifier.width(6.dp))
                    } else {
                        MessageIconAction(
                            icon = Icons.Default.ContentCopy,
                            contentDescription = "复制",
                            onClick = {
                                clipboard.setText(AnnotatedString(text))
                                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                            },
                        )
                        if (ttsEnabled) {
                            MessageIconAction(
                                icon = if (ttsSpeaking) Icons.Default.Stop else Icons.Default.VolumeUp,
                                contentDescription = if (ttsSpeaking) "停止朗读" else "朗读这条回答",
                                onClick = { if (ttsSpeaking) onStopSpeaking() else onSpeak() },
                            )
                        }
                        if (canRegenerate) {
                            MessageIconAction(
                                icon = Icons.Default.Refresh,
                                contentDescription = "重新生成",
                                onClick = onRegenerate,
                            )
                        }
                        if (messageId > 0L) {
                            MessageIconAction(
                                icon = Icons.Default.MoreVert,
                                contentDescription = "更多操作",
                                onClick = onMore,
                            )
                        }
                    }
                }
                if (!(live && running)) {
                    stats?.takeIf { it.isNotBlank() }?.let { line ->
                        Text(
                            line,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
            }

            // 还什么都没出来：等待首个 token（A5：显示当前阶段，而不是笼统的"正在思考"）
            live && running && tools.isEmpty() && thinking.isNullOrBlank() ->
                ThinkingIndicator(prefix = statusText.ifBlank { "模型响应中…" })
        }
        // 工具调用直接接在它所属的那段回答下面，按发生顺序交错展示
        // （2026-11-09 用户二次反馈："一段回答下面紧跟着命令输出，然后再一段回答"）。
        if (tools.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                tools.forEach { tool -> ActivityToolRow(tool) }
            }
        }
        FileChangesStrip(tools = tools)
        if (evidenceImages.isNotEmpty() && !(live && running)) {
            EvidenceImagesStrip(images = evidenceImages)
        }
    }
}

/** 从 stats / 工具耗时里提取「用时 12s」标签；没有就返回 null。 */
private fun activityElapsedLabel(stats: String?, tools: List<ToolCard>): String? {
    stats?.let { s ->
        Regex("耗时\\s*([0-9.]+\\s*[a-zA-Z秒毫]+)").find(s)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf { it.isNotBlank() }?.let { return it }
    }
    val ms = tools.mapNotNull { it.elapsedMs }.sum()
    if (ms > 0) {
        return if (ms < 1000) "${ms}ms" else String.format(java.util.Locale.US, "%.1fs", ms / 1000.0)
    }
    return null
}

/** 过程摘要：已调用 N 次工具 · 执行命令、读取文件…（用户参考图里的"已调用工具，执行了命令，已读取文件等"）。 */
private fun activitySummary(tools: List<ToolCard>): String {
    if (tools.isEmpty()) return ""
    val verbs = tools.map { activityVerb(it.name) }.distinct()
    return "已调用 " + tools.size + " 次工具 · " + verbs.joinToString("、")
}

private fun activityVerb(name: String): String = when {
    name in CAT_CLOUD_TOOLS -> "云端环境"
    name == "android_build" -> "本机构建"
    name == "use_skill" -> "使用技能"
    name in setOf("read_file", "list_dir", "search_files") -> "读取文件"
    name in setOf("write_file", "edit_file", "apply_patch") -> "写入文件"
    name == "run_shell" -> "执行命令"
    name == "screenshot" || name == "dump_screen" -> "查看屏幕"
    name in setOf("tap", "swipe", "input_text", "press_key", "open_app") -> "操作界面"
    name == "web_search" || name == "web_fetch" -> "联网"
    name == "download_file" -> "下载"
    name == "todo_write" -> "更新清单"
    name == "ask_user" -> "询问你"
    name.startsWith("mcp") -> "调用 MCP"
    else -> "调用工具"
}

/** 工具参数里提取一个可读目标（命令/路径/关键词），读不出来就截取参数首行。 */
private fun activityTarget(tool: ToolCard): String {
    val args = tool.args.trim()
    if (args.isEmpty() || args == "{}") return ""
    val patterns = listOf(
        "\"command\"\\s*:\\s*\"([^\"]+)\"",
        "\"path\"\\s*:\\s*\"([^\"]+)\"",
        "\"file\"\\s*:\\s*\"([^\"]+)\"",
        "\"query\"\\s*:\\s*\"([^\"]+)\"",
    )
    for (p in patterns) {
        Regex(p).find(args)?.groupValues?.getOrNull(1)?.let { v -> return v.take(80) }
    }
    return args.replace('\n', ' ').take(80)
}

/** 「已完成 / 正在执行」活动头：大标题一行，点一下展开/收起下面的执行明细。 */
@Composable
private fun AssistantActivityHeader(
    live: Boolean,
    elapsedLabel: String?,
    toolCount: Int,
    failed: Boolean,
    stopped: Boolean = false,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(Radius.s))
            .clickable(
                onClickLabel = if (expanded) "收起执行过程" else "展开执行过程",
                onClick = onToggle,
            )
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (live) {
            KaiRunningDot(modifier = Modifier.size(9.dp))
        } else {
            Icon(
                if (failed || stopped) Icons.Default.Warning else Icons.Default.CheckCircle,
                contentDescription = null,
                tint = if (failed || stopped) KaiColors.warning else KaiColors.success,
                modifier = Modifier.size(16.dp),
            )
        }
        Spacer(Modifier.width(6.dp))
        Text(
            when {
                live -> "正在执行"
                stopped -> "已停止"
                else -> "已完成"
            },
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (elapsedLabel != null) {
            Text(
                " · 用时 " + elapsedLabel,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (toolCount > 0) {
            Text(
                " · " + toolCount + " 次工具",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.weight(1f))
        Icon(
            if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}

/** 单条工具活动行（替代原先的大工具卡）：动词 + 目标 + 状态 + 耗时，点开看输出。 */
@Composable
private fun ActivityToolRow(tool: ToolCard) {
    var expanded by rememberSaveable(tool.key) { mutableStateOf(false) }
    val target = remember(tool.args) { activityTarget(tool) }
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 40.dp)
                .clip(RoundedCornerShape(Radius.s))
                .clickable(onClickLabel = "查看工具输出", onClick = { expanded = !expanded })
                .padding(horizontal = 2.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ToolGlyphBadge(tool.name, size = 20.dp)
            Spacer(Modifier.width(7.dp))
            Text(
                activityVerb(tool.name),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            if (target.isNotBlank()) {
                Text(
                    " · " + target,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            Spacer(Modifier.width(6.dp))
            when (tool.status) {
                ToolStatus.RUNNING -> KaiRunningDot(modifier = Modifier.size(8.dp))
                ToolStatus.OK -> Icon(
                    Icons.Default.Check,
                    contentDescription = null,
                    tint = KaiColors.success,
                    modifier = Modifier.size(13.dp),
                )
                ToolStatus.FAILED -> Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(13.dp),
                )
            }
            tool.elapsedMs?.takeIf { it > 0 }?.let {
                Spacer(Modifier.width(4.dp))
                Text(
                    if (it < 1000) "${it}ms" else String.format(java.util.Locale.US, "%.1fs", it / 1000.0),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (tool.name in CAT_CLOUD_TOOLS && tool.status == ToolStatus.RUNNING) {
            parseCloudProgress(tool.output)?.let { progress ->
                CloudBuildProgress(progress = progress, modifier = Modifier.padding(start = 27.dp))
            }
        }
        AnimatedVisibility(visible = expanded) {
            val output = stripCloudProgressLines(tool.output)
            Text(
                text = output.ifBlank { if (tool.status == ToolStatus.RUNNING) "执行中…" else "没有输出" }.take(1200),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, top = 2.dp, bottom = 6.dp),
            )
        }
    }
}

/**
 * 运行中底部活动条（2026-11-09，参考 DSH 的 RunningStatus/TurnProcess 呈现）：
 * 把"当前正在做什么"贴在回答内容下面，用户不用往上滑就能看到；云端编译时显示上传/编译进度。
 * 点一下展开完整执行明细（展开后本临时条隐藏，避免重复）。
 */
@Composable
private fun LiveActivityStrip(
    tools: List<ToolCard>,
    onExpand: () -> Unit,
) {
    val latest = tools.lastOrNull { it.status == ToolStatus.RUNNING } ?: tools.lastOrNull() ?: return
    val target = remember(latest.args) { activityTarget(latest) }
    val progress = remember(latest.output) {
        if (latest.name in CAT_CLOUD_TOOLS) parseCloudProgress(latest.output) else null
    }
    val tail = remember(latest.output) { cloudProgressTail(latest.output) }
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        shape = RoundedCornerShape(Radius.m),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.m))
            .clickable(onClickLabel = "展开执行明细", onClick = onExpand),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ToolGlyphBadge(latest.name, size = 22.dp)
                Spacer(Modifier.width(7.dp))
                Text(
                    activityVerb(latest.name),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
                if (target.isNotBlank()) {
                    Text(
                        " · " + target,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (tools.size > 1) {
                    Text(
                        "共 ${tools.size} 次",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
                Spacer(Modifier.width(4.dp))
                if (latest.status == ToolStatus.RUNNING) {
                    KaiRunningDot(modifier = Modifier.size(9.dp))
                    Spacer(Modifier.width(4.dp))
                }
                Icon(
                    Icons.Default.ExpandMore,
                    contentDescription = "展开执行明细",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
            if (progress != null) {
                CloudBuildProgress(progress = progress)
            } else if (tail.isNotBlank()) {
                Text(
                    tail.take(160),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * 工具调用组：同一轮里的多个工具/技能调用收成一行摘要，点标题展开。
 * - 运行中（有工具在跑）自动展开，让用户看得到实时输出；
 * - 全部结束后自动收起，不再占纵向空间（用户反馈：多个调用把聊天页面塞满）。
 * 单个调用不套组，保持原来的单卡体验。
 */
@Composable
private fun ToolCallGroup(
    tools: List<ToolCard>,
    live: Boolean,
    running: Boolean,
    groupKey: String,
) {
    if (tools.isEmpty()) return
    if (!shouldGroupToolCards(tools.size)) {
        val single = tools.first()
        ToolCallCard(
            card = single,
            // 单卡：只有 live 任务里这张失败/拦截时自动展开，历史默认折叠
            autoExpandFailure = shouldAutoExpandToolFailure(
                live = live,
                running = running,
                isLastFailure = true,
                visual = toolVisualStatus(single),
            ),
        )
        return
    }
    val hasRunning = tools.any { it.status == ToolStatus.RUNNING }
    val stats = remember(tools) { toolGroupStats(tools) }
    val attentionCount = stats.attention
    val failureKey = remember(tools) { lastFailureKey(tools) }
    // 用户点击优先：旧实现 `userExpanded || (live&&running&&hasRunning)` 让运行中恒为展开，
    // 点多少次都收不起来（用户反馈"多个调用把聊天页面塞满"）。现在自动展开只作为默认值。
    var userOverride by rememberSaveable(groupKey) { mutableStateOf(false) }
    var overrideExpanded by rememberSaveable(groupKey) { mutableStateOf(false) }
    val autoExpanded = live && running && hasRunning
    val expanded = if (userOverride) overrideExpanded else autoExpanded
    var onlyFailed by rememberSaveable(groupKey) { mutableStateOf(false) }
    val shownTools = if (onlyFailed) remember(tools) { toolsNeedingAttention(tools) } else tools
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClickLabel = if (expanded) "收起工具调用" else "展开工具调用") {
                        overrideExpanded = !expanded
                        userOverride = true
                    },
            ) {
                if (hasRunning) {
                    CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 2.dp)
                } else {
                    Icon(
                        Icons.Default.Build,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(6.dp))
                // 标题颜色语义：真失败/拦截=红；仅"待定"（等用户决定）=琥珀色；否则中性
                val titleColor = when {
                    stats.failed + stats.blocked > 0 -> MaterialTheme.colorScheme.error
                    stats.pending > 0 -> MaterialTheme.colorScheme.tertiary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(
                    toolGroupTitle(tools),
                    style = MaterialTheme.typography.labelLarge,
                    color = titleColor,
                    modifier = Modifier.weight(1f),
                )
                // "只看失败"：长任务里 50+ 工具卡时，用户只想看需要关注的那几条
                if (attentionCount > 0) {
                    Text(
                        if (onlyFailed) "看全部" else "只看失败",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(onClickLabel = if (onlyFailed) "显示全部工具" else "只看失败的工具") {
                                onlyFailed = !onlyFailed
                                overrideExpanded = true
                                userOverride = true
                            }
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                    )
                }
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "收起工具调用" else "展开工具调用",
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // A9：展开/收起用高度+淡入淡出，不再瞬间撑开
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Column {
                    Spacer(Modifier.height(6.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        shownTools.forEach { tool ->
                            ToolCallCard(
                                card = tool,
                                // 只有"当前 live 任务的最后一个失败/拦截"自动展开；历史卡默认折叠，
                                // 折叠时仍有首行错误预览（审计 P1-3）
                                autoExpandFailure = shouldAutoExpandToolFailure(
                                    live = live,
                                    running = running,
                                    isLastFailure = tool.key == failureKey,
                                    visual = toolVisualStatus(tool),
                                ),
                            )
                        }
                        if (shownTools.isEmpty()) {
                            Text(
                                "没有需要关注的工具调用",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ErrorBlock(
    text: String,
    canRetry: Boolean = false,
    canContinue: Boolean = false,
    onContinue: () -> Unit = {},
    onRetry: () -> Unit = {},
    raw: String = "",
    onSwitchChannel: () -> Unit = {},
) {
    val clipboard = LocalClipboardManager.current
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            if (canRetry) {
                Spacer(Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (canContinue) {
                        // 已保留半截回答：默认从断点继续（不重复已生成内容），另给整段重来
                        Button(
                            onClick = onContinue,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Text("继续生成", style = MaterialTheme.typography.labelMedium)
                        }
                        TextButton(
                            onClick = onRetry,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("整段重来", style = MaterialTheme.typography.labelMedium)
                        }
                    } else {
                        TextButton(
                            onClick = onRetry,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("重试这一次", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    // 2026-11-16 体验批次 2：出错不止"重试"一条路——换渠道（常见于当前供应商
                    // 挂了/限流）与复制原始错误（报修/诊断）。没有其他渠道时 ViewModel 会提示去哪加。
                    TextButton(
                        onClick = onSwitchChannel,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text("换渠道重试", style = MaterialTheme.typography.labelMedium)
                    }
                    TextButton(
                        onClick = { clipboard.setText(AnnotatedString(raw.ifBlank { text })) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text("复制错误", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun NoticeDivider(text: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .height(1.dp)
                .background(MaterialTheme.colorScheme.outlineVariant),
        )
        Text(
            "  $text  ",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(1.dp)
                .background(MaterialTheme.colorScheme.outlineVariant),
        )
    }
}

@Composable
private fun NoticeBanner(text: String, onDismiss: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            TextButton(onClick = onDismiss) { Text("知道了") }
        }
    }
}

/**
 * 审批/提问挂起时的一行提示（"待你处理"）：聊天页底部一直可见，
 * 用户不用猜为什么任务不动了（审计 P0-2 的配套信息）。
 */
@Composable
private fun PendingActionHint(hasApproval: Boolean, hasQuestion: Boolean) {
    val text = when {
        hasApproval && hasQuestion -> "待你处理：有工具需要确认，KAI 还在等你回答"
        hasApproval -> "待你处理：有工具需要你允许或拒绝"
        else -> "待你处理：KAI 在等你回答"
    }
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Default.Warning,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        }
    }
}

/** 证据图加载态：加载中不显示"无法显示"，失败才显示（与 MarkdownImage 一致）。 */
private sealed interface EvidenceImageLoad {
    data object Loading : EvidenceImageLoad
    data class Ready(val bitmap: ImageBitmap) : EvidenceImageLoad
    data object Failed : EvidenceImageLoad
}

/**
 * 证据图条：回答下面横排缩略图，点开全屏（可关）。
 * 来源契约 DisplayItem.AssistantMsg.evidenceImages（本机路径）。
 * 解码走共享 LruCache（`decodeImagePathCached`），避免滚动来回重复解码 1080×2400 PNG（审计 P1-4）。
 */
@Composable
private fun EvidenceImagesStrip(images: List<String>) {
    var viewer by remember { mutableStateOf<ImageBitmap?>(null) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        images.forEach { raw ->
            // IO 线程解码；三态（加载中/成功/失败），不再出现"先闪错误文案"
            val loadState by produceState<EvidenceImageLoad>(
                initialValue = EvidenceImageLoad.Loading,
                key1 = raw,
            ) {
                val bitmap = withContext(Dispatchers.IO) { decodeEvidenceImage(raw) }
                value = if (bitmap != null) EvidenceImageLoad.Ready(bitmap) else EvidenceImageLoad.Failed
            }
            when (val state = loadState) {
                is EvidenceImageLoad.Ready -> Image(
                    bitmap = state.bitmap,
                    contentDescription = "证据截图（点击查看大图）",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(88.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClickLabel = "查看大图") { viewer = state.bitmap },
                )

                is EvidenceImageLoad.Loading -> Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.size(88.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                }

                is EvidenceImageLoad.Failed -> Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.size(88.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text("无法显示", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
    viewer?.let { bmp ->
        Dialog(onDismissRequest = { viewer = null }) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .clickable { viewer = null },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = bmp,
                    contentDescription = "证据截图大图",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

/** 证据图解码：data: → data URI 解码；本地路径 → 两段式文件解码 + LRU；其余按 base64。 */
private fun decodeEvidenceImage(raw: String): ImageBitmap? {
    val trimmed = raw.trim()
    return when {
        trimmed.startsWith("data:image") -> decodeDataUriImage(trimmed)
        trimmed.startsWith("/") || trimmed.startsWith("file://") -> decodeImagePathCached(trimmed)
        else -> decodeBase64Image(trimmed)
    }
}

/** 消息操作图标：48dp 触控区 + 16dp 图标（统一 a11y 触摸目标，审计 P1-9）。 */
@Composable
private fun MessageIconAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(onClickLabel = contentDescription, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(16.dp),
            tint = tint,
        )
    }
}

@Composable
private fun ApprovalBar(
    pending: com.mobileagent.tools.ApprovalGate.Pending,
    onApprove: () -> Unit,
    onReject: () -> Unit,
    onRejectWithNote: (String) -> Unit,
    onApproveAndRemember: () -> Unit,
    onStopTask: (() -> Unit)? = null,
) {
    // 「拒绝」一步到位：点它立即拒绝；「拒绝并说明」是另一个次级入口（旧实现里
    // 点「拒绝」只是展开输入框，用户以为按钮没反应——审计 P1-4）。
    var noteOpen by remember(pending.id) { mutableStateOf(false) }
    var note by remember(pending.id) { mutableStateOf("") }
    // 「以后这类不再问」先展示将写入的规则文本，用户确认后才记（授权范围要可理解）
    var showRememberRule by remember(pending.id) { mutableStateOf(false) }
    // 紧凑态（2026-11-18 用户拍板：审批卡+展开的计划书叠一起满屏）：
    // 默认单行胶囊（标题已含人话摘要+风险词，90% 场景够决策），
    // 点条身或箭头才展开完整卡（命令全文/记住规则/停止任务/拒绝并说明）。
    var expanded by remember(pending.id) { mutableStateOf(false) }
    if (!expanded) {
        Surface(
            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
            tonalElevation = 0.dp,
            shape = RoundedCornerShape(Radius.l),
            border = BorderStroke(1.dp, KaiColors.accentAi.copy(alpha = 0.45f)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .clickable { expanded = true },
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            ) {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.width(6.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        com.mobileagent.ui.chat.ApprovalTexts.title(pending.toolName, pending.summary),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (pending.reason.isNotBlank()) {
                        Text(
                            pending.reason,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.75f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.width(4.dp))
                TextButton(
                    onClick = onReject,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                ) {
                    Text("拒绝", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                }
                Button(
                    onClick = onApprove,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                ) {
                    Text("允许", style = MaterialTheme.typography.labelMedium)
                }
                Icon(
                    Icons.Default.KeyboardArrowDown,
                    contentDescription = "展开详情",
                    tint = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.7f),
                    modifier = Modifier
                        .size(26.dp)
                        .clickable { expanded = true },
                )
            }
        }
        return
    }
    // 布局原则（审计 P1-1）：**决策按钮永远在详情滚动区之外**——
    // 命令/后果/规则再长也只滚详情区（≤150dp），「拒绝/允许/允许并记住」固定可见。
    // 审批卡：输入区上方固定卡片（不进消息流）。琥珀色只表达"需要你确认"，
    // 圆角 16 + hairline 描边，不再整条通铺到屏幕边缘。
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(Radius.l),
        border = BorderStroke(1.dp, KaiColors.accentAi.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    // 2026-11-16 体验审计 P0：标题用人话（"要在手机上运行命令 · pm"），
                    // 不是给工程师看的内部工具名；原命令在下方详情区仍等宽可见。
                    com.mobileagent.ui.chat.ApprovalTexts.title(pending.toolName, pending.summary),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                )
                if (pending.reason.isNotBlank()) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        pending.reason,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.75f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            // 详情区（可滚动）：要执行的命令 + 后果 + 将记住的规则
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 150.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                SelectionContainer {
                    Text(
                        pending.summary,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp),
                    )
                }
                if (pending.ifApproved.isNotBlank()) {
                    Text(
                        pending.ifApproved,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                // 规则预览：显示即将写入 permissions.txt 的那一行（授权范围必须可见）
                if (showRememberRule && pending.rememberRule.isNotBlank()) {
                    Text(
                        "将记住这条规则（同类以后不再询问）：",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.8f),
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    SelectionContainer {
                        Text(
                            pending.rememberRule,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
            }
            // 决策按钮（固定，不随详情滚动）：拒绝 / 允许（或"允许并记住"）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 收起回单行：放按钮行最左（不放标题行——消息多时展开卡会顶进顶栏触摸区，
                // 标题行的箭头被顶栏按钮抢先命中，实测点不到；按钮行在卡底永远可点）。
                Icon(
                    Icons.Default.KeyboardArrowUp,
                    contentDescription = "收起",
                    tint = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.7f),
                    modifier = Modifier
                        .size(26.dp)
                        .clickable { expanded = false },
                )
                if (pending.rememberRule.isNotBlank()) {
                    TextButton(
                        onClick = { showRememberRule = !showRememberRule },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            if (showRememberRule) "取消记住" else "以后这类不再问",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f),
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                // 「停止任务」：不想继续问下去了就整轮停掉（2026-11-18 实测痛点：
                // 拒绝后模型会换条命令再问，连环审批下用户要连拒 3 次才脱身——
                // 审批卡上直接给停止入口，点了 = 拒掉当前 + 停止整轮，不用再等下一张卡）。
                if (onStopTask != null) {
                    TextButton(
                        onClick = onStopTask,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            "停止任务",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.error.copy(alpha = 0.9f),
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                }
                // 「拒绝」= 立即拒绝（一步到位）；与「允许」之间留更大间距，降低误触（审计 P2-3）
                TextButton(
                    onClick = onReject,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Text("拒绝", color = MaterialTheme.colorScheme.error)
                }
                Spacer(Modifier.width(12.dp))
                if (showRememberRule) {
                    Button(
                        onClick = {
                            showRememberRule = false
                            onApproveAndRemember()
                        },
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    ) {
                        Text("允许并记住")
                    }
                } else {
                    Button(
                        onClick = onApprove,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    ) {
                        Text("允许")
                    }
                }
            }
            // 「拒绝并说明」：展开后输入框与提交按钮同样在固定区（不藏在滚动详情里）
            if (noteOpen) {
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it.take(200) },
                    placeholder = {
                        Text(
                            "为什么拒绝？（可选）模型会按你的说明换方案",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    },
                    textStyle = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    maxLines = 3,
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = {
                        noteOpen = false
                        note = ""
                    }) { Text("取消") }
                    TextButton(onClick = {
                        noteOpen = false
                        note = ""
                        onReject()
                    }) { Text("直接拒绝", color = MaterialTheme.colorScheme.error) }
                    Button(onClick = {
                        val text = note
                        noteOpen = false
                        note = ""
                        onRejectWithNote(text)
                    }) { Text("发送说明并拒绝") }
                }
            } else {
                TextButton(
                    onClick = { noteOpen = true },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                ) {
                    Text(
                        "拒绝并说明原因…",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f),
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyState(
    configured: Boolean,
    onOpenSettings: () -> Unit,
    onOpenGuide: () -> Unit = {},
    onPickTip: (String) -> Unit = {},
    communityViewModel: CommunityViewModel = hiltViewModel(),
) {
    // 每次进来随机 4 条（顺序也打乱）；每条都必须是真实能力。
    val tips = remember { WelcomeTips.pick(4) }
    val community by communityViewModel.config.collectAsStateWithLifecycle()
    var showCommunity by rememberSaveable { mutableStateOf(false) }
    // 单次入场：200ms fade + 8dp 上移（不做四段错峰，避免"表演感"）
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val enter by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(KaiMotion.BASE_MS, easing = KaiMotion.decelerate),
        label = "welcomeEnter",
    )
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp)
            .graphicsLayer {
                alpha = enter
                translationY = (1f - enter) * 8f * density
            },
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        // 品牌行：图标 + 名字 + 一句具体的话（不要"智能高效"）
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            androidx.compose.foundation.Image(
                painter = painterResource(com.mobileagent.R.drawable.ic_brand_kai),
                contentDescription = null,
                modifier = Modifier.size(44.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("KAI", style = MaterialTheme.typography.titleLarge)
                Text(
                    "说出目标，它动手做完，再把证据交给你",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        // 没配置模型：单行提示（不占首屏大卡）
        if (!configured) {
            Surface(
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                shape = RoundedCornerShape(Radius.m),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Text(
                        "还没有配置 AI 服务",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onOpenSettings) { Text("去配置") }
                }
            }
        }
        // 一个焦点：今天要做什么
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("今天要做什么？", style = MaterialTheme.typography.titleLarge)
            Text(
                "一句话说清结果，剩下的交给它。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // 建议：一行一条 + hairline，点一下填入输入框（不自动发送）
        Column {
            tips.forEachIndexed { index, tip ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPickTip(tip) }
                        .padding(vertical = 14.dp),
                ) {
                    Text(
                        tip,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        Icons.Default.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        modifier = Modifier.size(18.dp),
                    )
                }
                if (index < tips.lastIndex) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    )
                }
            }
        }
        TextButton(
            onClick = onOpenGuide,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
        ) {
            Text(
                "第一次用？查看使用说明 →",
                style = MaterialTheme.typography.labelMedium,
            )
        }
        if (community.enabled && community.items.isNotEmpty()) {
            Text(
                text = community.footer,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showCommunity = true }
                    .padding(vertical = 6.dp),
                textAlign = TextAlign.Center,
            )
        }
        // 给输入区留出视觉余量，避免最后一条被输入卡片压住
        Spacer(Modifier.height(160.dp))
    }
    if (showCommunity) {
        CommunityDialog(config = community, onDismiss = { showCommunity = false })
    }
}

/** 交流入口弹窗：每条都能「复制」或「跳转」，跳转失败自动退化为复制/打开 QQ。 */
@Composable
private fun CommunityDialog(
    config: CommunityConfig,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(config.title.ifBlank { "交流与反馈" }) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (config.notice.isNotBlank()) {
                    Text(
                        config.notice,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                config.items.forEachIndexed { index, item ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                item.label,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                item.value,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.End,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            TextButton(onClick = {
                                clipboard.setText(AnnotatedString(item.copy))
                                Toast.makeText(context, "已复制：" + item.copy, Toast.LENGTH_SHORT).show()
                            }) { Text("复制") }
                            TextButton(onClick = {
                                var jumped = false
                                if (item.jump.isNotBlank()) {
                                    jumped = runCatching {
                                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(item.jump))
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        if (item.pkg.isNotBlank()) intent.setPackage(item.pkg)
                                        context.startActivity(intent)
                                        true
                                    }.getOrDefault(false)
                                }
                                // scheme 不被识别/没装对应 App：先用服务端给的 https 兜底
                                if (!jumped && item.fallback.isNotBlank()) {
                                    jumped = runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(item.fallback))
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                        true
                                    }.getOrDefault(false)
                                }
                                if (!jumped) {
                                    // 最后退化为打开对应 App 首页（QQ）或复制
                                    val launch = if (item.pkg.isNotBlank()) {
                                        context.packageManager.getLaunchIntentForPackage(item.pkg)
                                    } else {
                                        null
                                    }
                                    if (launch != null) {
                                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        context.startActivity(launch)
                                        Toast.makeText(
                                            context,
                                            "已打开 " + item.label + "，请搜索：" + item.value,
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    } else {
                                        clipboard.setText(AnnotatedString(item.copy))
                                        Toast.makeText(
                                            context,
                                            "跳转失败，已复制：" + item.copy,
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    }
                                }
                            }) { Text("跳转") }
                        }
                    }
                    if (index < config.items.lastIndex) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

/** 上手步骤的一行：圆形编号 + 标题 + 一句说明。 */
@Composable
private fun StepRow(index: String, title: String, caption: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            shape = CircleShape,
            modifier = Modifier.size(22.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    index,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                caption,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 多选模式的操作条。 */
@Composable
private fun MessageSelectionBar(count: Int, onDelete: () -> Unit, onClear: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        Text(
            "已选 " + count + " 条",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onDelete) { Text("删除") }
        TextButton(onClick = onClear) { Text("取消") }
    }
}

/** 内联 `/技能` 补全（只订阅输入文字，避免整屏重组）。 */
@Composable
private fun InlineSkillPickerSection(composer: ComposerTextState, skills: List<SkillSuggestion>) {
    val text = composer.text
    if (!text.startsWith("/") || text.contains('\n') || text.contains(' ')) return
    if (skills.isEmpty()) return
    val query = text.removePrefix("/")
    val shown = if (query.isEmpty()) skills else skills.filter { it.name.startsWith(query, ignoreCase = true) }
    if (shown.isEmpty()) return
    SkillPicker(
        skills = shown,
        onPick = { name -> composer.text = "/" + SkillInvocation.encodeName(name) + " " },
    )
}

/** @ 文件引用补全（只订阅输入文字）。 */
@Composable
private fun FileMentionSection(composer: ComposerTextState, fileIndex: List<String>, workspace: String?) {
    val text = composer.text
    val query = Regex("@([^\\s]*)$").find(text)?.groupValues?.get(1) ?: return
    val matches = if (query.isEmpty()) fileIndex.take(8) else fileIndex.filter { it.contains(query, ignoreCase = true) }.take(8)
    if (matches.isNotEmpty()) {
        FileMentionPicker(
            files = matches,
            onPick = { rel -> composer.text = text.replace(Regex("@[^\\s]*$"), "@$rel ") },
        )
    } else if (workspace.isNullOrBlank()) {
        Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
            Text(
                "先在「会话列表 → 新建」设置工作区，才能用 @ 引用文件",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
    }
}

/** 技能多选对话框（打开时才读输入文字，不影响敲字性能）。 */
@Composable
private fun SkillMultiDialogSection(
    open: Boolean,
    composer: ComposerTextState,
    skills: List<SkillSuggestion>,
    onDismiss: () -> Unit,
) {
    if (!open) return
    SkillMultiPickerDialog(
        skills = skills,
        selected = SkillInvocation.parseNames(composer.text),
        onDismiss = onDismiss,
        onConfirm = { picks ->
            composer.text = SkillInvocation.applySelection(composer.text, picks)
            onDismiss()
        },
    )
}
