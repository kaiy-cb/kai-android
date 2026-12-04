package com.mobileagent.ui.onboarding

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Accessibility
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.ui.components.KaiButton
import com.mobileagent.ui.components.KaiButtonStyle
import com.mobileagent.ui.components.KaiCard
import com.mobileagent.ui.components.KaiColors
import com.mobileagent.ui.components.KaiDivider
import com.mobileagent.ui.components.KaiIconTile
import com.mobileagent.ui.components.KaiStatus
import com.mobileagent.ui.components.KaiStatusPill
import com.mobileagent.ui.components.KaiTopBar
import com.mobileagent.ui.permissions.PermissionIntents
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space

/**
 * 权限设置页（原「权限与引导」）。
 *
 * 设计原则（用户反馈重做）：每行只说三件事——这是什么、为什么需要、点哪个按钮能直接开。
 * 顶部先给「设备就绪度 n/N」总览，再把权限按用途分组；不写实现细节，
 * 按钮一律直达系统对应开关页。所有权限都是可选/推荐：不开启也能继续用。
 */
@Composable
fun OnboardingScreen(
    onBack: () -> Unit,
    viewModel: OnboardingViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(Unit) { viewModel.refresh() }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { viewModel.refresh() }
    val notificationsGranted = viewModel.notificationsGranted()
    val rootOk = state.rootStatus == "已获得 root"
    val uiReady = state.a11yConnected || rootOk || state.shizukuRunning
    val fileReady = state.allFilesAccess || rootOk
    val readiness = listOf(
        uiReady,
        fileReady,
        notificationsGranted,
        state.batteryIgnored == true,
        state.overlayAllowed,
        rootOk,
    )
    val readyCount = readiness.count { it }

    Column(modifier = Modifier.fillMaxSize()) {
        KaiTopBar(title = "权限设置", onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.l),
        ) {
            Spacer(Modifier.height(Space.m))

            // ---------- 设备就绪度总览 ----------
            KaiCard {
                Text(
                    text = "设备就绪度",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        text = readyCount.toString(),
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = " / " + readiness.size,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 2.dp, bottom = 2.dp),
                    )
                }
                Spacer(Modifier.height(Space.m))
                ReadyProgressBar(progress = readyCount.toFloat() / readiness.size.toFloat())
                Spacer(Modifier.height(Space.s))
                Text(
                    text = "不开启也能用；任务真的需要时，KAI 会弹窗说明原因再申请。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // ---------- 操作手机界面 ----------
            PermissionGroup(title = "操作手机界面") {
                PermissionRow(
                    icon = Icons.Default.Accessibility,
                    title = "无障碍服务",
                    status = when {
                        state.a11yConnected -> "已连接"
                        state.a11yEnabled -> "已开启（等待连接）"
                        else -> "未开启"
                    },
                    ok = state.a11yConnected,
                    description = "替你读屏、点按、滑动",
                    actionLabel = if (state.a11yConnected) null else "去开启",
                    onAction = if (state.a11yConnected) {
                        null
                    } else {
                        ({ PermissionIntents.accessibility(context) })
                    },
                )
                KaiDivider(indent = 64.dp)
                PermissionRow(
                    icon = Icons.Default.Lock,
                    title = "Shizuku 授权",
                    status = when {
                        state.shizukuRunning -> "已授权"
                        state.shizukuInstalled -> "已安装，未授权"
                        else -> "未安装"
                    },
                    ok = state.shizukuRunning,
                    description = if (state.shizukuInstalled) {
                        "没有 root 时的界面操作通道"
                    } else {
                        "需要先安装 Shizuku（开源工具）"
                    },
                    actionLabel = if (state.shizukuInstalled && !state.shizukuRunning) "请求授权" else null,
                    onAction = if (state.shizukuInstalled && !state.shizukuRunning) {
                        ({ viewModel.requestShizuku() })
                    } else {
                        null
                    },
                )
                KaiDivider(indent = 64.dp)
                PermissionRow(
                    icon = Icons.Default.Shield,
                    title = "root 权限",
                    status = when {
                        state.rootChecking -> "检测中…"
                        state.rootStatus != null -> state.rootStatus
                        else -> "未检测"
                    },
                    ok = rootOk,
                    description = "有 root 可以免无障碍操作界面、做更底层的事",
                    actionLabel = if (rootOk) "重测" else "检测",
                    onAction = ({ viewModel.testRoot() }),
                )
            }

            // ---------- 文件与通知 ----------
            PermissionGroup(title = "文件与通知") {
                PermissionRow(
                    icon = Icons.Default.Folder,
                    title = "所有文件访问",
                    status = when {
                        state.allFilesAccess -> "已授权"
                        rootOk -> "root 可用（已满足）"
                        else -> "未授权"
                    },
                    ok = fileReady,
                    description = "读取下载、照片、微信文件等",
                    actionLabel = if (state.allFilesAccess) null else "去授权",
                    onAction = if (state.allFilesAccess) {
                        null
                    } else {
                        ({ PermissionIntents.allFiles(context) })
                    },
                )
                KaiDivider(indent = 64.dp)
                PermissionRow(
                    icon = Icons.Default.NotificationsActive,
                    title = "通知权限",
                    status = if (notificationsGranted) "已授权" else "未授权",
                    ok = notificationsGranted,
                    description = "任务完成、需要你确认时提醒你",
                    actionLabel = if (notificationsGranted) "通知设置" else "允许通知",
                    onAction = {
                        if (!notificationsGranted) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                PermissionIntents.appNotificationSettings(context)
                            }
                        } else {
                            PermissionIntents.appNotificationSettings(context)
                        }
                    },
                )
                KaiDivider(indent = 64.dp)
                PermissionRow(
                    icon = Icons.Default.Notifications,
                    title = "读取其他 App 的通知",
                    status = "需手动开启",
                    ok = null,
                    description = "按规则自动处理微信、短信等通知",
                    actionLabel = "去开启",
                    onAction = ({ PermissionIntents.notificationListener(context) }),
                )
            }

            // ---------- 后台与浮层 ----------
            PermissionGroup(title = "后台与浮层") {
                PermissionRow(
                    icon = Icons.Default.BatteryAlert,
                    title = "电池优化白名单",
                    status = when (state.batteryIgnored) {
                        true -> "已加入"
                        false -> "未加入"
                        null -> "未知"
                    },
                    ok = state.batteryIgnored == true,
                    description = "长任务跑到一半时，别让系统把 KAI 杀掉",
                    actionLabel = if (state.batteryIgnored == true) null else "加入白名单",
                    onAction = if (state.batteryIgnored == true) {
                        null
                    } else {
                        ({ PermissionIntents.batteryOptimization(context) })
                    },
                )
                KaiDivider(indent = 64.dp)
                PermissionRow(
                    icon = Icons.Default.Layers,
                    title = "悬浮状态条",
                    status = if (state.overlayAllowed) "已授权" else "未授权",
                    ok = state.overlayAllowed,
                    description = "离开 KAI 去用别的 App 时，顶部显示进度",
                    actionLabel = if (state.overlayAllowed) null else "去授权",
                    onAction = if (state.overlayAllowed) {
                        null
                    } else {
                        ({ PermissionIntents.overlay(context) })
                    },
                )
            }

            // ---------- 自检（日常不用管） ----------
            Text(
                text = "自检（一般不用点）",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = Space.xl, bottom = Space.s),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                KaiButton(
                    text = "测试终端",
                    onClick = viewModel::testTerminal,
                    style = KaiButtonStyle.Secondary,
                    enabled = !state.busy,
                )
                KaiButton(
                    text = "测试读屏",
                    onClick = viewModel::testPerception,
                    style = KaiButtonStyle.Secondary,
                    enabled = !state.busy,
                )
            }

            if (state.busy || state.log != null) {
                Spacer(Modifier.height(Space.m))
                KaiCard {
                    if (state.busy) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(Space.s))
                            Text("处理中…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    state.log?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(Modifier.height(Space.xxl))
        }
    }
}

/** 3dp 就绪度进度条。 */
@Composable
private fun ReadyProgressBar(progress: Float) {
    val safe = progress.coerceIn(0f, 1f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(3.dp)
            .clip(RoundedCornerShape(Radius.pill))
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(safe)
                .fillMaxHeight()
                .clip(RoundedCornerShape(Radius.pill))
                .background(MaterialTheme.colorScheme.primary),
        )
    }
}

/**
 * 权限分组：标题 + 一组行（圆角卡 + hairline 描边，行间用 hairline 分隔）。
 * 开箱向导的权限步骤复用同一套。
 */
@Composable
internal fun PermissionGroup(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = Space.xl, bottom = Space.s),
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(Radius.l),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, KaiColors.hairline()),
        ) {
            Column(content = content)
        }
    }
}

/**
 * 权限行：图标色块 + 名称 + 状态胶囊 + 一句说明 + 右侧文字操作。
 * `ok = null` 表示无法自动检测（例如通知使用权），胶囊用中性色。
 */
@Composable
internal fun PermissionRow(
    icon: ImageVector,
    title: String,
    description: String,
    status: String? = null,
    ok: Boolean? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .padding(horizontal = Space.l, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        KaiIconTile(
            icon = icon,
            size = 36.dp,
            tint = if (ok == true) KaiColors.success else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(Space.m))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (status != null) {
                    KaiStatusPill(
                        status = if (ok == true) KaiStatus.Success else KaiStatus.Off,
                        text = status,
                    )
                    Spacer(Modifier.width(Space.xs))
                }
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.width(Space.s))
            TextButton(onClick = onAction) {
                Text(actionLabel, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}
