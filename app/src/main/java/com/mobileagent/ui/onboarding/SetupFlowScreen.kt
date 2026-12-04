@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.mobileagent.ui.onboarding

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Accessibility
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.R
import com.mobileagent.llm.ProviderRegistry
import com.mobileagent.ui.components.KaiBanner
import com.mobileagent.ui.components.KaiBannerLevel
import com.mobileagent.ui.components.KaiButton
import com.mobileagent.ui.components.KaiCard
import com.mobileagent.ui.components.KaiChip
import com.mobileagent.ui.components.KaiDivider
import com.mobileagent.ui.permissions.PermissionIntents
import com.mobileagent.ui.settings.ModelPickerSheet
import com.mobileagent.ui.settings.ProtocolChips
import com.mobileagent.ui.settings.ProviderDropdown
import com.mobileagent.ui.settings.SettingsViewModel
import com.mobileagent.ui.theme.KaiMotion
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space

/**
 * 开箱向导（首次使用流程）：欢迎 → 配置模型 → 终端环境 → 权限 → 完成。
 *
 * 设计原则：
 * - 「配置模型」是核心（没 Key 什么都干不了），「终端环境」按用户要求做成**必装**
 *   （下载成功才能继续——Agent 的 Linux 工具链全靠它）；权限步骤只拦核心项；
 * - 老用户（已配好模型）永远看不到它（见 SetupFlow.needsSetup）；
 * - 视觉：顶部「第 n / N 步」+ 3dp 进度条，每步 = 标题 + 一句说明 + 一个内容卡，
 *   底部固定 52dp 主按钮（文案动词化），不再一步堆三个并列按钮。
 */

/** 启动分流的过渡帧（读设置之前的短暂空档）：品牌图标居中，不闪白也不闪空。 */
@Composable
fun SetupLoadingSplash() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        // 品牌块统一用 ic_brand_kai（与桌面图标同观感，见该资产注释）
        Image(
            painter = painterResource(R.drawable.ic_brand_kai),
            contentDescription = null,
            modifier = Modifier.size(64.dp),
        )
    }
}

@Composable
fun SetupFlowScreen(
    onFinished: (prefill: String?) -> Unit,
    settingsViewModel: SettingsViewModel = hiltViewModel(),
    permissionsViewModel: OnboardingViewModel = hiltViewModel(),
    linuxViewModel: com.mobileagent.ui.linux.LinuxEnvViewModel = hiltViewModel(),
) {
    var step by rememberSaveable { mutableStateOf(SetupStep.WELCOME) }
    val form by settingsViewModel.form.collectAsStateWithLifecycle()
    val perm by permissionsViewModel.state.collectAsStateWithLifecycle()
    val linuxState by linuxViewModel.state.collectAsStateWithLifecycle()

    BackHandler(enabled = step != SetupStep.WELCOME) {
        step = SetupStep.entries.getOrElse(step.ordinal - 1) { step }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        SetupHeader(step = step)
        when (step) {
            SetupStep.WELCOME -> WelcomeStep(
                onBegin = { step = SetupStep.MODEL },
            )

            SetupStep.MODEL -> ModelStep(
                viewModel = settingsViewModel,
                form = form,
                onNext = {
                    // 把填的内容落盘（没测通也不丢）；之后在设置里随时能改
                    settingsViewModel.save()
                    step = SetupStep.TERMINAL
                },
                onBack = { step = SetupStep.WELCOME },
            )

            SetupStep.TERMINAL -> TerminalStep(
                state = linuxState,
                onInstall = linuxViewModel::install,
                onRemove = linuxViewModel::remove,
                onNext = { step = SetupStep.PERMISSIONS },
                // 2026-11-08 发布前验收 P0：终端环境是外部 30MB 下载，弱网/镜像不可达时
                // 绝不能把新用户永久卡在这一步 → 允许先跳过，之后在设置里安装。
                onSkip = { step = SetupStep.PERMISSIONS },
                onBack = { step = SetupStep.MODEL },
            )

            SetupStep.PERMISSIONS -> PermissionsStep(
                viewModel = permissionsViewModel,
                state = perm,
                onNext = { step = SetupStep.DONE },
                onBack = { step = SetupStep.TERMINAL },
            )

            SetupStep.DONE -> DoneStep(
                configured = form.baseUrl.isNotBlank() && form.model.isNotBlank() &&
                    (form.hasSavedKey || ProviderRegistry.allowsEmptyKey(form.providerId)),
                onOpenModel = { step = SetupStep.MODEL },
                onFinish = onFinished,
                onBack = { step = SetupStep.PERMISSIONS },
            )
        }
    }
}

/** 顶部：开箱设置 + 第 n / N 步 + 3dp 进度条。 */
@Composable
private fun SetupHeader(step: SetupStep) {
    val current = step.ordinal + 1
    val total = SetupStep.entries.size
    val progress by animateFloatAsState(
        targetValue = current.toFloat() / total.toFloat(),
        animationSpec = tween(durationMillis = KaiMotion.BASE_MS, easing = KaiMotion.emphasized),
        label = "setupProgress",
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = Space.l, end = Space.l, top = Space.m, bottom = Space.s),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "开箱设置",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "第 " + current + " / " + total + " 步",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(Space.s))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(RoundedCornerShape(Radius.pill))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(progress.coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(Radius.pill))
                    .background(MaterialTheme.colorScheme.primary),
            )
        }
    }
}

// ---------- 第 1 步：欢迎 ----------

@Composable
private fun WelcomeStep(onBegin: () -> Unit) {
    StepLayout(
        title = "欢迎使用 KAI",
        description = "给一个目标，它自己拆步骤、动手做，最后把结果和证据交给你。",
        primaryText = "开始配置",
        onPrimary = onBegin,
    ) {
        KaiCard {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Image(
                    painter = painterResource(R.drawable.ic_brand_kai),
                    contentDescription = null,
                    modifier = Modifier.size(56.dp),
                )
            }
            Spacer(Modifier.height(Space.m))
            Text("它能做什么", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(Space.xs))
            Text(
                text = "跑终端命令、读写文件、操作 App 界面、联网查资料，还能自己装工具扩展能力。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(Space.xs))
            Text(
                text = "下面几步大概需要几分钟（终端环境约 30MB 下载），之后直接发任务就行。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ---------- 第 2 步：配置模型（BYOK 的"激活"） ----------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelStep(
    viewModel: SettingsViewModel,
    form: SettingsViewModel.FormState,
    onNext: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val preset = ProviderRegistry.byId(form.providerId)
    val isCustom = ProviderRegistry.isCustomId(form.providerId)
    // 必填门槛（用户要求：没配好模型不让往下走）——不要求"测试连接必须成功"，
    // 有些自建/中转端点会误报失败；只要地址、模型、Key 齐了就算就绪
    val ready = SetupFlow.modelStepReady(
        baseUrl = form.baseUrl,
        model = form.model,
        hasSavedKey = form.hasSavedKey,
        keyInput = form.apiKeyInput,
        allowsEmptyKey = ProviderRegistry.allowsEmptyKey(form.providerId),
    )

    StepLayout(
        title = "配置模型",
        description = "填好 API Key 就能开始对话和执行任务；点「测试连接」可提前确认 Key 是否可用。",
        primaryText = "保存并继续",
        onPrimary = onNext,
        primaryEnabled = ready,
        onBack = onBack,
    ) {
        KaiCard {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                // 首次引导只列「API Key」类供应商：订阅账号（Claude/ChatGPT/Copilot/Gemini）
                // 需要登录账号，放到 App 内「我的 → 模型与渠道」里配置，别在这里让新用户迷路。
                val apiKeyOnlyEntries = form.providerEntries.filter { (id, _) ->
                    ProviderRegistry.byId(id).authKind == com.mobileagent.llm.ProviderAuth.API_KEY ||
                        ProviderRegistry.isCustomId(id)
                }
                ProviderDropdown(
                    current = form.providerId,
                    entries = apiKeyOnlyEntries,
                    onSelect = viewModel::selectProvider,
                    onAddCustom = viewModel::addCustomProfile,
                )
                if (preset.keyHint.isNotBlank()) {
                    Text(
                        text = preset.keyHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    if (preset.consoleUrl.isNotBlank()) {
                        TextButton(onClick = { openUrl(context, preset.consoleUrl) }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(Space.xs))
                            Text("申请 API Key")
                        }
                    }
                    if (preset.docsUrl.isNotBlank()) {
                        TextButton(onClick = { openUrl(context, preset.docsUrl) }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(Space.xs))
                            Text("模型文档")
                        }
                    }
                }

                if (isCustom) {
                    // FlowRow：大字号/窄屏下自动换行。真机截图反馈：旧版一行放 4 个，最后一个被挤成竖排
                    ProtocolChips(
                        selected = form.protocol,
                        onSelect = viewModel::updateProtocol,
                    )
                    OutlinedTextField(
                        value = form.baseUrl,
                        onValueChange = viewModel::updateBaseUrl,
                        label = { Text("Base URL（接口地址）") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                }

                OutlinedTextField(
                    value = form.apiKeyInput,
                    onValueChange = viewModel::updateApiKey,
                    label = { Text(if (form.hasSavedKey) "API Key（已保存，留空保持不变）" else "API Key") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )

                FlowRow(
                    verticalArrangement = Arrangement.spacedBy(Space.xs),
                    horizontalArrangement = Arrangement.spacedBy(Space.m),
                ) {
                    KaiButton(
                        text = if (form.testing) "正在测试…" else "测试连接",
                        onClick = viewModel::testConnection,
                        enabled = !form.testing,
                        style = com.mobileagent.ui.components.KaiButtonStyle.Secondary,
                    )
                    form.testResult?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (it.startsWith("✓")) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

                OutlinedTextField(
                    value = form.model,
                    onValueChange = viewModel::updateModel,
                    label = { Text("模型名称") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    trailingIcon = {
                        if (form.syncing) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            IconButton(onClick = viewModel::syncModels) {
                                Icon(Icons.Default.Refresh, contentDescription = "同步模型")
                            }
                        }
                    },
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    KaiButton(
                        text = "同步模型",
                        onClick = viewModel::syncModels,
                        enabled = !form.syncing,
                        style = com.mobileagent.ui.components.KaiButtonStyle.Secondary,
                    )
                    if (form.models.isNotEmpty()) {
                        KaiButton(
                            text = "浏览模型（" + form.models.size + "）",
                            onClick = viewModel::openPicker,
                            style = com.mobileagent.ui.components.KaiButtonStyle.Text,
                        )
                    }
                }
                form.recommended?.let { recommended ->
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(Radius.s),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { viewModel.pickModel(recommended) }
                                .padding(horizontal = Space.m, vertical = Space.s),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "官方最新：$recommended",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "使用",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                }
                form.syncError?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (!ready) {
                    KaiBanner(
                        level = KaiBannerLevel.Warn,
                        text = "AI 服务是必填项：不配置就无法开始对话/任务（本地/免 Key 的服务除外）。",
                    )
                }
            }
        }
    }

    if (form.pickerOpen) {
        ModalBottomSheet(
            onDismissRequest = viewModel::closePicker,
            shape = RoundedCornerShape(topStart = Radius.sheet, topEnd = Radius.sheet),
        ) {
            ModelPickerSheet(
                models = form.models,
                recommended = form.recommended,
                current = form.model,
                query = form.pickerQuery,
                onQueryChange = viewModel::updatePickerQuery,
                onPick = viewModel::pickModel,
            )
        }
    }
}

// ---------- 第 3 步：终端环境（必装：用户要求"下载成功后才能正常使用"） ----------

@Composable
private fun TerminalStep(
    state: com.mobileagent.execution.LinuxEnvInstaller.State,
    onInstall: () -> Unit,
    onRemove: () -> Unit,
    onNext: () -> Unit,
    onSkip: () -> Unit,
    onBack: () -> Unit,
) {
    val ready = state is com.mobileagent.execution.LinuxEnvInstaller.State.Ready
    StepLayout(
        title = "安装终端环境",
        description = "KAI 干活需要一个完整的 Linux 终端（内置 Ubuntu，可随时用 apt 安装 Python、编译器等工具），安装包体积所限按需下载到本机（约 30MB，需要联网）。",
        primaryText = if (ready) "装好了，继续" else "等待安装完成",
        onPrimary = onNext,
        primaryEnabled = ready,
        onBack = onBack,
    ) {
        com.mobileagent.ui.linux.LinuxEnvPanelContent(
            state = state,
            onInstall = onInstall,
            onRemove = onRemove,
        )
        if (!ready) {
            // 不做硬门槛：下载失败/弱网时用户可以跳过，进 App 后再安装（设置 → 工具与终端环境）。
            TextButton(onClick = onSkip, modifier = Modifier.fillMaxWidth()) {
                Text("先跳过，稍后在「设置 → 工具与终端环境」里安装")
            }
            KaiBanner(
                level = KaiBannerLevel.Warn,
                text = "跳过也能正常对话；涉及命令/代码/文件的任务建议装好再用。下载失败会自动换源重试（国内镜像 → 官方源）。",
            )
        }
    }
}

// ---------- 第 4 步：权限（全部可选，用到时再申请） ----------

@Composable
private fun PermissionsStep(
    viewModel: OnboardingViewModel,
    state: OnboardingViewModel.State,
    onNext: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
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
    // 全部权限都是"可选/推荐"：不开启也能继续，任务真的需要时再由工具层弹窗申请
    val rootOk = state.rootStatus == "已获得 root"
    val fileReady = state.allFilesAccess || rootOk

    StepLayout(
        title = "权限设置",
        description = "不开启也能继续用；任务真的需要时，KAI 会弹窗说明原因再申请。",
        primaryText = "继续",
        onPrimary = onNext,
        onBack = onBack,
    ) {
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
        }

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
        }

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

        if (state.busy || state.log != null) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(Radius.m),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(Space.m)) {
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
        }
    }
}

// ---------- 第 5 步：完成 ----------

@Composable
private fun DoneStep(
    configured: Boolean,
    onOpenModel: () -> Unit,
    onFinish: (String?) -> Unit,
    onBack: () -> Unit,
) {
    StepLayout(
        title = "一切就绪",
        description = "随时可以在「我的」里调整供应商、权限和模型。",
        primaryText = "开始使用",
        onPrimary = { onFinish(null) },
        onBack = onBack,
    ) {
        if (!configured) {
            KaiBanner(
                level = KaiBannerLevel.Danger,
                text = "还没配置模型：发消息前需要先填写 API Key。",
                action = {
                    KaiButton(
                        text = "回去配置",
                        onClick = onOpenModel,
                        style = com.mobileagent.ui.components.KaiButtonStyle.Text,
                    )
                },
            )
        }
        KaiCard {
            Text("试试这些任务（点一下填进输入框）", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(Space.s))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
                verticalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                SetupFlow.EXAMPLES.forEach { example ->
                    KaiChip(
                        text = example,
                        onClick = { onFinish(example) },
                    )
                }
            }
        }
    }
}

// ---------- 公共小件 ----------

/**
 * 每一步的骨架：可滚动内容（标题 + 一句说明 + 内容）+ 底部固定主按钮（52dp 全宽）。
 * 有上一步时给一个文字「上一步」，不堆第三个并列按钮。
 */
@Composable
private fun StepLayout(
    title: String,
    description: String,
    primaryText: String,
    onPrimary: () -> Unit,
    primaryEnabled: Boolean = true,
    onBack: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.l, vertical = Space.m),
            verticalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            Text(text = title, style = MaterialTheme.typography.titleLarge)
            Text(
                text = description,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            content()
            Spacer(Modifier.height(Space.s))
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.l, vertical = Space.m),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            KaiButton(
                text = primaryText,
                onClick = onPrimary,
                enabled = primaryEnabled,
                modifier = Modifier.fillMaxWidth(),
            )
            if (onBack != null) {
                TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "上一步",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun openUrl(context: Context, url: String) {
    if (url.isBlank()) return
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

// 协议名称映射已移到 ui/settings/ProtocolChips，开箱向导与设置页共用
