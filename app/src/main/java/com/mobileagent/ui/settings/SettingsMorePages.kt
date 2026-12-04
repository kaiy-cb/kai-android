package com.mobileagent.ui.settings

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.tools.ApprovalMode
import com.mobileagent.ui.chat.MarkdownText
import com.mobileagent.ui.components.KaiBanner
import com.mobileagent.ui.components.KaiBannerLevel
import com.mobileagent.ui.components.KaiButton
import com.mobileagent.ui.components.KaiButtonStyle
import com.mobileagent.ui.components.KaiCaption
import com.mobileagent.ui.components.KaiCard
import com.mobileagent.ui.components.KaiChip
import com.mobileagent.ui.components.KaiColors
import com.mobileagent.ui.components.KaiDivider
import com.mobileagent.ui.components.KaiEmptyState
import com.mobileagent.ui.components.KaiIconTile
import com.mobileagent.ui.components.KaiSectionHeader
import com.mobileagent.ui.components.KaiSegmented
import com.mobileagent.ui.components.KaiSettingRow
import com.mobileagent.ui.components.KaiSkeletonBlock
import com.mobileagent.ui.components.KaiStatus
import com.mobileagent.ui.components.KaiStatusPill
import com.mobileagent.ui.components.KaiSwitchRow
import com.mobileagent.ui.components.KaiTopBar
import com.mobileagent.ui.onboarding.OnboardingViewModel
import com.mobileagent.ui.permissions.PermissionIntents
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space

/**
 * 「我的」下其余二级页（第二批拆分）。
 *
 * 原则：每个入口一个独立页，不再回旧版「设置」长页；旧页已从导航下线。
 *
 * 2026-11-03 UI 升级（"安静的控制台"）：全部改成 KaiSectionHeader + KaiSwitchRow /
 * KaiSettingRow 的行式结构，按钮统一 KaiButton；仅改布局、样式与文案，业务逻辑不动。
 */

/** 输入框统一 12dp 圆角。 */
private val FieldShapeMore = RoundedCornerShape(Radius.m)

private fun openSystemSettings(context: android.content.Context, intent: Intent) {
    runCatching {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

// ============================ 记忆与经验 ============================

/**
 * 记忆与经验。
 *
 * 结构：开关 → 已记住（预览 3 条，点开看详情）→ 手动添加 → 记忆整理 → 清空。
 */
@Composable
fun MemorySettingsScreen(
    onBack: () -> Unit,
    onOpenAll: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val memory by viewModel.memory.collectAsStateWithLifecycle()
    val memoryEnabled by viewModel.memoryEnabled.collectAsStateWithLifecycle()
    var longTermOpen by remember { mutableStateOf(false) }
    var longTermText by remember { mutableStateOf("") }
    // 点某条记忆 → 弹窗看全文/删除（列表里只显示两行，避免小作文把页面撑爆）
    // 详情：文本 + 来源（preference/correction/longterm）——删除要按来源走对应文件
    var memoryDetail by remember { mutableStateOf<Pair<String, String>?>(null) }
    var newMemoryText by remember { mutableStateOf("") }
    var addAsCorrection by remember { mutableStateOf(false) }
    // 2026-11-12 记忆中心：跨「偏好/纠正/长期」统一搜索（三处合起来找，不用翻三个地方）
    var memoryQuery by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { viewModel.refreshMemory() }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        KaiTopBar(title = "记忆与经验", onBack = onBack)

        // ---------- 开关 ----------
        val enabledNow = memoryEnabled
        if (enabledNow == null) {
            KaiSettingRow(
                title = "记忆",
                subtitle = "正在读取开关状态…",
                showChevron = false,
                trailing = {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                },
            )
        } else {
            KaiSwitchRow(
                title = "记忆",
                subtitle = "记住你的偏好和纠正，下次任务自动带上；随时可关、可清空",
                checked = enabledNow,
                onCheckedChange = viewModel::setMemoryEnabled,
            )
        }

        // ---------- 统一检索（三处记忆合起来找） ----------
        if (memory.entries.isNotEmpty()) {
            Spacer(Modifier.height(Space.s))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Space.l),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = memoryQuery,
                    onValueChange = { memoryQuery = it },
                    placeholder = { Text("搜记忆（偏好 / 纠正 / 长期都在这）") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    shape = FieldShapeMore,
                    textStyle = MaterialTheme.typography.bodyMedium,
                )
                if (memoryQuery.isNotBlank()) {
                    Spacer(Modifier.width(Space.xs))
                    KaiButton(
                        text = "清除",
                        onClick = { memoryQuery = "" },
                        style = KaiButtonStyle.Text,
                    )
                }
            }
            val results = com.mobileagent.memory.MemoryHub.search(memory.entries, memoryQuery)
            if (memoryQuery.isNotBlank()) {
                Spacer(Modifier.height(Space.xs))
                KaiCaption(
                    text = if (results.isEmpty()) "没有匹配的记忆" else "找到 ${results.size} 条",
                    modifier = Modifier.padding(horizontal = Space.l),
                )
                results.take(20).forEach { entry ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { memoryDetail = entry.text to entry.source }
                            .padding(horizontal = Space.l, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = entry.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.width(40.dp),
                        )
                        Text(
                            text = entry.text,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                Spacer(Modifier.height(Space.s))
                KaiDivider()
            }
        }

        // ---------- 已记住 ----------
        // 2026-11-12：口径改成"合并后的总数"（偏好+纠正+长期，跨来源去重）。
        // 之前只数偏好+纠正，而搜索覆盖三处 → 标题写 3 条、搜索却能命中第 4 条，用户会以为丢数据。
        val rememberedTotal = maxOf(memory.totalAll, memory.total)
        KaiSectionHeader(
            title = if (rememberedTotal == 0) "已记住" else "已记住 $rememberedTotal 条",
            trailing = {
                if (rememberedTotal > 0) {
                    KaiButton(text = "查看全部", onClick = onOpenAll, style = KaiButtonStyle.Text)
                }
            },
        )
        if (rememberedTotal == 0) {
            KaiCaption(
                text = "纠正我一次，或在下面手动添加一条。",
                modifier = Modifier.padding(horizontal = Space.l),
            )
        } else {
            MemoryGroup(
                title = "偏好",
                items = memory.preferences,
                limit = PREVIEW_PER_GROUP,
                onOpenAll = onOpenAll,
                onOpen = { memoryDetail = it to com.mobileagent.memory.MemoryHub.SOURCE_PREFERENCE },
            )
            MemoryGroup(
                title = "纠正",
                items = memory.corrections,
                limit = PREVIEW_PER_GROUP,
                onOpenAll = onOpenAll,
                onOpen = { memoryDetail = it to com.mobileagent.memory.MemoryHub.SOURCE_CORRECTION },
            )
        }

        // ---------- 手动添加 ----------
        KaiSectionHeader(
            title = "手动添加",
            caption = "写一句它该记住的话；「纠正」用来改掉之前的错误",
        )
        KaiCard(modifier = Modifier.padding(horizontal = Space.l)) {
            OutlinedTextField(
                value = newMemoryText,
                onValueChange = { newMemoryText = it },
                placeholder = { Text("例如：下载的文件统一放到 Download/KAI") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = FieldShapeMore,
                textStyle = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(Space.s))
            Row(verticalAlignment = Alignment.CenterVertically) {
                KaiChip(
                    text = "偏好",
                    selected = !addAsCorrection,
                    onClick = { addAsCorrection = false },
                )
                Spacer(Modifier.width(Space.xs))
                KaiChip(
                    text = "纠正",
                    selected = addAsCorrection,
                    onClick = { addAsCorrection = true },
                )
                Spacer(Modifier.weight(1f))
                KaiButton(
                    text = "添加",
                    onClick = {
                        viewModel.addMemoryItem(newMemoryText, addAsCorrection)
                        newMemoryText = ""
                    },
                    enabled = newMemoryText.isNotBlank(),
                )
            }
        }

        // ---------- 记忆整理 ----------
        KaiSectionHeader(title = "记忆整理")
        KaiSettingRow(
            title = "长期记忆",
            subtitle = "跨会话保留的要点，会随记忆带到下次对话",
            value = if (memory.longTermEntries == 0) "未添加" else "${memory.longTermEntries} 条",
            onClick = {
                longTermText = memory.longTermRaw
                longTermOpen = true
            },
        )
        KaiSettingRow(
            title = "自动整理",
            subtitle = if (memory.lastConsolidatedAt > 0) {
                "上次 " + DateUtils.getRelativeTimeSpanString(memory.lastConsolidatedAt).toString()
            } else {
                "每天自动整理一次，合并重复与矛盾的条目"
            },
            showChevron = false,
            trailing = {
                KaiButton(
                    text = "立即整理",
                    onClick = { viewModel.consolidateMemoryNow() },
                    style = KaiButtonStyle.Text,
                )
            },
        )

        // ---------- 危险操作 ----------
        Spacer(Modifier.height(Space.xl))
        KaiDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.l, vertical = Space.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = {
                    viewModel.forgetPreferences()
                    viewModel.forgetMemory()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("清空所有记忆", color = KaiColors.danger)
            }
        }
        Spacer(Modifier.height(Space.xxl))
    }

    // ---------- 单条记忆详情 ----------
    memoryDetail?.let { (text, source) ->
        MemoryDetailDialog(
            text = text,
            isCorrection = source == com.mobileagent.memory.MemoryHub.SOURCE_CORRECTION,
            onDelete = {
                when (source) {
                    com.mobileagent.memory.MemoryHub.SOURCE_CORRECTION ->
                        viewModel.forgetOne(text, true)
                    com.mobileagent.memory.MemoryHub.SOURCE_PREFERENCE ->
                        viewModel.forgetOne(text, false)
                    else -> viewModel.forgetLongTermEntry(text)
                }
                memoryDetail = null
            },
            onClose = { memoryDetail = null },
        )
    }

    // ---------- 长期记忆编辑 ----------
    if (longTermOpen) {
        AlertDialog(
            onDismissRequest = { longTermOpen = false },
            title = { Text("长期记忆") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (memory.longTermItems.isNotEmpty()) {
                        memory.longTermItems.forEach { item ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = Space.xs),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "· $item",
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { viewModel.forgetLongTermEntry(item) }) {
                                    Text("删除")
                                }
                            }
                        }
                        KaiDivider()
                    }
                    OutlinedTextField(
                        value = longTermText,
                        onValueChange = { longTermText = it },
                        label = { Text("也可以直接写") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp, max = 260.dp),
                        shape = FieldShapeMore,
                        textStyle = MaterialTheme.typography.bodyMedium,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.saveLongTermMemory(longTermText)
                    longTermOpen = false
                }) { Text("保存") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        viewModel.clearLongTermMemory()
                        longTermText = ""
                        longTermOpen = false
                    }) { Text("清空", color = KaiColors.danger) }
                    TextButton(onClick = { longTermOpen = false }) { Text("取消") }
                }
            },
        )
    }
}

/** 记忆页每组只预览几条；多了去「全部记忆」页看，避免页面被撑成几屏。 */
private const val PREVIEW_PER_GROUP = 3

/**
 * 一组记忆：小标题（带条数）+ 每条最多两行、超出省略；点一条开弹窗看全文/删除。
 * 行高至少 48dp，行间 1dp hairline；整行可点。
 */
@Composable
private fun MemoryGroup(
    title: String,
    items: List<String>,
    onOpen: (String) -> Unit,
    limit: Int = Int.MAX_VALUE,
    onOpenAll: (() -> Unit)? = null,
) {
    if (items.isEmpty()) return
    Text(
        text = "$title · ${items.size}",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(
            start = Space.l,
            end = Space.l,
            top = Space.m,
            bottom = Space.xs,
        ),
    )
    items.take(limit).forEach { item ->
        Text(
            text = item,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable { onOpen(item) }
                .padding(horizontal = Space.l, vertical = Space.m),
        )
        KaiDivider()
    }
    if (items.size > limit && onOpenAll != null) {
        Box(modifier = Modifier.padding(horizontal = Space.s, vertical = Space.xs)) {
            KaiButton(
                text = "查看全部 ${items.size} 条",
                onClick = onOpenAll,
                style = KaiButtonStyle.Text,
            )
        }
    }
}

/** 一条记忆的详情弹窗（记忆页与「全部记忆」页共用）：看全文 + 删除。 */
@Composable
private fun MemoryDetailDialog(
    text: String,
    isCorrection: Boolean,
    onDelete: () -> Unit,
    onClose: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (isCorrection) "纠正" else "偏好") },
        text = { Text(text, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            TextButton(onClick = onDelete) {
                Text("删除这条", color = KaiColors.danger)
            }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text("关闭") }
        },
    )
}

/**
 * 「全部记忆」独立页：记忆会累积到 40+30 条，主页只预览，全部放这里滚。
 */
@Composable
fun MemoryAllScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val memory by viewModel.memory.collectAsStateWithLifecycle()
    // 详情：文本 + 来源（preference/correction/longterm）——删除要按来源走对应文件
    var memoryDetail by remember { mutableStateOf<Pair<String, String>?>(null) }
    LaunchedEffect(Unit) { viewModel.refreshMemory() }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        KaiTopBar(title = "全部记忆", onBack = onBack)
        KaiCaption(
            text = "共 ${memory.total} 条 · 最多保留 40 条偏好、30 条纠正",
            modifier = Modifier.padding(horizontal = Space.l, vertical = Space.m),
        )
        if (memory.total == 0) {
            KaiEmptyState(
                icon = Icons.Default.Psychology,
                title = "还没有记忆",
                description = "在「记忆与经验」里打开记忆开关，或手动添加一条。",
                modifier = Modifier.padding(top = Space.xl),
            )
        } else {
            MemoryGroup(
                title = "偏好",
                items = memory.preferences,
                onOpen = { memoryDetail = it to com.mobileagent.memory.MemoryHub.SOURCE_PREFERENCE },
            )
            MemoryGroup(
                title = "纠正",
                items = memory.corrections,
                onOpen = { memoryDetail = it to com.mobileagent.memory.MemoryHub.SOURCE_CORRECTION },
            )
            Spacer(Modifier.height(Space.xxl))
        }
    }

    memoryDetail?.let { (text, source) ->
        MemoryDetailDialog(
            text = text,
            isCorrection = source == com.mobileagent.memory.MemoryHub.SOURCE_CORRECTION,
            onDelete = {
                when (source) {
                    com.mobileagent.memory.MemoryHub.SOURCE_CORRECTION ->
                        viewModel.forgetOne(text, true)
                    com.mobileagent.memory.MemoryHub.SOURCE_PREFERENCE ->
                        viewModel.forgetOne(text, false)
                    else -> viewModel.forgetLongTermEntry(text)
                }
                memoryDetail = null
            },
            onClose = { memoryDetail = null },
        )
    }
}

// ============================ 云端环境 ============================

/**
 * 「云端环境」设置页（2026-11-09 用户要求：开关不要塞在输入框里，放设置里）。
 *
 * 名字用「云端环境」而不是「云端编译」：云端以后会跑编译、逆向、开发工具等，
 * 编译只是其中一项能力，名字不能把后面的能力堵死。
 */
@Composable
fun CloudEnvironmentSettingsScreen(
    onBack: () -> Unit,
    onOpenMembership: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val form by viewModel.form.collectAsStateWithLifecycle()
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        KaiTopBar(title = "云端环境", onBack = onBack)
        KaiCaption(
            text = "把 Android 构建、C/C++/NDK 编译和逆向分析工具放到云端。手机只负责上传项目、拿回结果——" +
                "不用装几十 GB 工具链，也不占手机空间。",
            modifier = Modifier.padding(horizontal = Space.l, vertical = Space.m),
        )

        KaiSectionHeader(title = "使用方式")
        if (form.loaded && !form.cloudBuildEntitled) {
            CloudEnvLockCard(onOpenMembership = onOpenMembership)
        }
        if (form.loaded) {
            if (!form.cloudBuildEntitled) {
                // 非会员：视觉置灰 + 整行可点去开通（不能真正打开）。
                Box(modifier = Modifier.fillMaxWidth()) {
                    KaiSwitchRow(
                        title = "构建、编译类任务优先用云端",
                        subtitle = "会员专享：开通后可用；未开通时不会调用云端，本机功能不受影响",
                        checked = false,
                        onCheckedChange = {},
                        enabled = false,
                    )
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .clickable(onClick = onOpenMembership),
                    )
                }
            } else {
                KaiSwitchRow(
                    title = "构建、编译类任务优先用云端",
                    subtitle = if (form.cloudBuildEnabled) {
                        "已开启：构建、编译、打包类任务优先用云端；其他任务按需使用"
                    } else {
                        "已关闭：不会调用云端环境，只用本机"
                    },
                    checked = form.cloudBuildEnabled,
                    onCheckedChange = viewModel::setCloudBuildEnabled,
                )
            }
        } else {
            KaiCaption(
                text = "正在读取设置…",
                modifier = Modifier.padding(horizontal = Space.l, vertical = Space.m),
            )
        }

        KaiSectionHeader(title = "云端环境能帮你做什么")
        KaiCaption(
            text = "• 手机直接出 APK：不用在手机装 Android SDK / NDK / Gradle，云端帮你编好再传回\n" +
                "• C/C++ / SO 也能编：把源码交给 KAI，输出手机可用的 arm64 动态库或可执行文件\n" +
                "• 随时开工：出门验收、临时改需求、合作方发来工程，不被电脑和环境绑住\n" +
                "• 会员专享：不用买高配电脑、不用配编译环境，也不占手机存储\n" +
                "• 源码安全：只用于本次任务，编译完成云端删除源码；成品下载确认后删除",
            modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s),
        )

        KaiSectionHeader(title = "什么时候会用")
        KaiCaption(
            text = "• 构建、编译、打包类任务（优先云端）\n" +
                "• 你明确说“用云端环境”时\n" +
                "• 本机缺少所需工具/环境时\n" +
                "• 云端也没有该工具时，AI 会在本机下载安装后继续，不会硬等",
            modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s),
        )

        KaiSectionHeader(title = "当前已上线")
        KaiCaption(
            text = "• Android 项目构建：Gradle + NDK + C/C++ / SO 编译，输出可安装 APK\n" +
                "• C/C++/NDK 独立编译：输出 arm64 动态库或可执行文件\n" +
                "• 更多逆向 / 分析工具：陆续接入，能力清单会自动更新",
            modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s),
        )
        Spacer(Modifier.height(Space.xxl))
    }
}

/**
 * 非会员时「云端环境」页顶部的锁提示卡片（2026-11-10 真机 bug：未开通也能打开开关）。
 *
 * 只做展示与去开通；真正的拦截在服务端许可接口与 ToolRegistry 的会员暴露闸门。
 */
@Composable
private fun CloudEnvLockCard(onOpenMembership: () -> Unit) {
    KaiCard(modifier = Modifier.padding(horizontal = Space.l, vertical = Space.m)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            KaiIconTile(
                icon = Icons.Default.Lock,
                tint = MaterialTheme.colorScheme.tertiary,
                container = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.12f),
            )
            Spacer(Modifier.width(Space.m))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = CloudEnvMembershipUi.LOCK_TITLE,
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = CloudEnvMembershipUi.LOCK_DESC,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(Space.m))
        KaiButton(
            text = CloudEnvMembershipUi.OPEN_MEMBERSHIP,
            onClick = onOpenMembership,
            style = KaiButtonStyle.Primary,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

// ============================ 通知与提示 ============================

/** 通知与提示：提示音开关 + 两个系统入口（不再放整宽蓝按钮）。 */
@Composable
fun NotificationSettingsScreen(onBack: () -> Unit, viewModel: SettingsViewModel = hiltViewModel()) {
    val form by viewModel.form.collectAsStateWithLifecycle()
    val context = LocalContext.current
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        KaiTopBar(title = "通知与提示", onBack = onBack)

        // ---------- 输入 ----------
        KaiSectionHeader(title = "输入")
        KaiSwitchRow(
            title = "语音输入",
            subtitle = "默认开启；关闭后聊天输入框不再显示麦克风",
            checked = form.voiceInputEnabled,
            onCheckedChange = viewModel::setVoiceInputEnabled,
        )
        // 2026-11-11：回答朗读（系统 TTS）+ 连续语音对话
        KaiSwitchRow(
            title = "朗读回答",
            subtitle = "每条回答下方显示朗读按钮（用系统语音，不额外占空间）",
            checked = form.ttsEnabled,
            onCheckedChange = viewModel::setTtsEnabled,
        )
        if (form.ttsEnabled) {
            // 设备没有语音引擎时，朗读按钮不会出现；这里直接说明并给一个去系统设置的入口，
            // 而不是让用户以为功能坏了（Android 11+ 缺 TTS_SERVICE 查询/没装引擎都会这样）。
            val ttsEngines = remember {
                com.mobileagent.voice.TtsController.engineCount(context)
            }
            if (ttsEngines == 0) {
                KaiSettingRow(
                    title = "系统语音引擎",
                    subtitle = "没有检测到可用的语音引擎，朗读暂时无法使用",
                    value = "去设置",
                    onClick = {
                        openSystemSettings(
                            context,
                            runCatching { Intent("com.android.settings.TTS_SETTINGS") }
                                .getOrDefault(Intent(Settings.ACTION_SETTINGS)),
                        )
                    },
                )
            }
            KaiSwitchRow(
                title = "自动朗读",
                subtitle = "任务完成后自动播报最后一条回答",
                checked = form.ttsAutoSpeak,
                onCheckedChange = viewModel::setTtsAutoSpeak,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Space.l, vertical = Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("朗读语速", style = MaterialTheme.typography.bodyLarge)
                    KaiCaption("慢 / 正常 / 快")
                }
                listOf(0.8f to "慢", 1.0f to "正常", 1.3f to "快").forEach { (rate, label) ->
                    KaiChip(
                        text = label,
                        selected = kotlin.math.abs(form.ttsSpeechRate - rate) < 0.01f,
                        onClick = { viewModel.setTtsSpeechRate(rate) },
                    )
                    Spacer(Modifier.width(Space.xs))
                }
            }
        }
        KaiSwitchRow(
            title = "连续语音对话",
            subtitle = "说完自动发送、回答播完后自动重新聆听；会用麦克风，建议戴耳机",
            checked = form.continuousVoice,
            onCheckedChange = viewModel::setContinuousVoice,
        )

        // ---------- 提示 ----------
        KaiSectionHeader(title = "提示")
        KaiSwitchRow(
            title = "任务完成提示音",
            subtitle = "完成一轮任务后播放提示音并轻震动",
            checked = form.soundEnabled,
            onCheckedChange = viewModel::updateSoundEnabled,
        )

        KaiSectionHeader(
            title = "通知方式",
            caption = "审批 / 提问 / 完成三类通知；点通知可直接回到对应会话",
        )
        KaiSettingRow(
            title = "系统通知设置",
            subtitle = "管理通知类别、声音与提醒方式",
            value = "去设置",
            onClick = {
                openSystemSettings(
                    context,
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                )
            },
        )
        KaiDivider()
        KaiSettingRow(
            title = "通知使用权",
            subtitle = "读取其他 App 的通知，按规则自动触发任务",
            value = "去开启",
            onClick = {
                openSystemSettings(context, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            },
        )
        KaiCaption(
            text = "触发规则在「任务 → 触发」里管理；不开也不影响正常使用。",
            modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s),
        )
        Spacer(Modifier.height(Space.xxl))
    }
}

// ============================ 后台保活与浮层 ============================

/** 后台保活与浮层（灵动岛）：开关 + 悬浮窗授权入口。 */
@Composable
fun BackgroundSettingsScreen(onBack: () -> Unit, viewModel: SettingsViewModel = hiltViewModel()) {
    val form by viewModel.form.collectAsStateWithLifecycle()
    val context = LocalContext.current
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        KaiTopBar(title = "后台保活与浮层", onBack = onBack)

        KaiSectionHeader(
            title = "浮层",
            caption = "离开 KAI 去别的 App 时，会留一条小胶囊；点一下展开，按住可拖到顺手的位置",
        )
        KaiSwitchRow(
            title = "顶部小岛（灵动岛）",
            subtitle = "显示当前动作与用时；点一下展开，拖动后会记住位置",
            checked = form.overlayEnabled,
            onCheckedChange = viewModel::updateOverlayEnabled,
        )
        KaiSettingRow(
            title = "悬浮窗权限",
            subtitle = "未授权时小岛不会显示，其他功能不受影响",
            value = "去授权",
            onClick = {
                openSystemSettings(
                    context,
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:${context.packageName}"),
                    ),
                )
            },
        )

        KaiSectionHeader(title = "打断")
        KaiSwitchRow(
            title = "审批 / 提问时自动切回 KAI",
            subtitle = "关闭（推荐）：只发通知和浮层提醒，不把你从别的 App 或游戏里拉走",
            checked = form.autoReturnOnGate,
            onCheckedChange = viewModel::updateAutoReturnOnGate,
        )
        KaiCaption(
            text = "打开后遇到需要你确认的步骤会直接切回 KAI；关闭则只提醒，不打断。",
            modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s),
        )
        Spacer(Modifier.height(Space.xxl))
    }
}

// ============================ 修改密码 ============================

/** 修改密码（从账号页进；成功后需要重新登录一次）。 */
@Composable
fun ChangePasswordScreen(
    onBack: () -> Unit,
    onPasswordChanged: () -> Unit = onBack,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val changing by viewModel.changingPassword.collectAsStateWithLifecycle()
    var oldPwd by remember { mutableStateOf("") }
    var newPwd by remember { mutableStateOf("") }
    var confirmPwd by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    // 2026-10-31 真机审计：VM 只把"旧密码错误/网络失败"emit 到 message，本页没有收集者，
    // 用户点确认后界面毫无反应（只恢复按钮）。这里收集并显示在页面内的错误行。
    LaunchedEffect(Unit) {
        viewModel.message.collect { msg ->
            // 成功会立刻跳转（并清登录态），不要把"密码已修改"当成红色错误显示
            if (msg.isNotBlank() && !msg.contains("密码已修改")) error = msg
        }
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        KaiTopBar(title = "修改密码", onBack = onBack)
        KaiSectionHeader(
            title = "设置新密码",
            caption = "修改成功后旧密码立刻失效，需要用新密码重新登录一次",
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.l),
            verticalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            OutlinedTextField(
                value = oldPwd,
                onValueChange = { oldPwd = it },
                label = { Text("当前密码") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = FieldShapeMore,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
            OutlinedTextField(
                value = newPwd,
                onValueChange = { newPwd = it },
                label = { Text("新密码（至少 8 位）") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = FieldShapeMore,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
            OutlinedTextField(
                value = confirmPwd,
                onValueChange = { confirmPwd = it },
                label = { Text("确认新密码") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = FieldShapeMore,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
        }
        if (error.isNotBlank()) {
            KaiBanner(
                level = KaiBannerLevel.Danger,
                text = error,
                modifier = Modifier.padding(horizontal = Space.l, vertical = Space.m),
            )
        }
        Spacer(Modifier.height(Space.m))
        Box(modifier = Modifier.padding(horizontal = Space.l)) {
            KaiButton(
                text = if (changing) "提交中…" else "确认修改",
                onClick = {
                    error = when {
                        oldPwd.isBlank() -> "请输入当前密码"
                        newPwd.length < 8 -> "新密码至少 8 位"
                        newPwd != confirmPwd -> "两次输入的新密码不一致"
                        newPwd == oldPwd -> "新密码不能和当前密码相同"
                        else -> ""
                    }
                    if (error.isBlank()) {
                        viewModel.changePassword(
                            oldPwd,
                            newPwd,
                            onSuccess = { onPasswordChanged() },
                            onError = { msg -> error = msg },
                        )
                    }
                },
                loading = changing,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.height(Space.xxl))
    }
}

// ============================ 权限与审批 ============================

/** 权限与审批：默认执行档位（分段选择）+ 系统权限分组卡片。 */
@Composable
fun PermissionSettingsScreen(
    onBack: () -> Unit,
    onOpenPermissionGuide: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
    permissionsViewModel: OnboardingViewModel = hiltViewModel(),
) {
    val form by viewModel.form.collectAsStateWithLifecycle()
    val perm by permissionsViewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) permissionsViewModel.refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(Unit) { permissionsViewModel.refresh() }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { permissionsViewModel.refresh() }
    val notificationsGranted = permissionsViewModel.notificationsGranted()
    val rootOk = perm.rootStatus == "已获得 root"
    var yoloPending by remember { mutableStateOf(false) }
    val readyCount = listOf(
        perm.a11yConnected,
        rootOk,
        perm.shizukuRunning,
        perm.allFilesAccess || rootOk,
        notificationsGranted,
        perm.batteryIgnored == true,
        perm.overlayAllowed,
    ).count { it }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        KaiTopBar(title = "权限与审批", onBack = onBack)

        // ---------- 默认执行权限 ----------
        KaiSectionHeader(
            title = "默认执行权限",
            caption = "随时可在聊天页输入框的盾牌按钮里切换",
        )
        Box(modifier = Modifier.padding(horizontal = Space.l)) {
            KaiSegmented(
                options = ApprovalMode.entries.map { it to it.label },
                selected = form.approvalMode,
                onSelect = { mode ->
                    if (mode == ApprovalMode.YOLO) {
                        yoloPending = true
                    } else {
                        viewModel.updateApprovalMode(mode)
                    }
                },
            )
        }
        Text(
            text = form.approvalMode.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s),
        )
        if (yoloPending) {
            com.mobileagent.ui.YoloConfirmDialog(
                onConfirm = {
                    yoloPending = false
                    viewModel.updateApprovalMode(ApprovalMode.YOLO)
                },
                onDismiss = { yoloPending = false },
            )
        }

        // ---------- 已记住的操作规则（2026-11-16 体验审计 P0-2）----------
        // 「允许并记住」写入的规则此前没有任何界面能看/能撤，用户等于交出了一把收不回的钥匙。
        var rememberedRules by remember { mutableStateOf<List<String>>(emptyList()) }
        LaunchedEffect(Unit) { rememberedRules = com.mobileagent.tools.PermissionRules.rememberedLines(context) }
        KaiSectionHeader(
            title = "已记住的操作规则",
            caption = "审批时选「允许并记住」产生的免询问规则；撤销后同类操作会重新询问",
        )
        Column(modifier = Modifier.padding(horizontal = Space.l)) {
            if (rememberedRules.isEmpty()) {
                Text(
                    "还没有记住任何规则（审批时选「允许并记住」会出现在这里）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = Space.s),
                )
            } else {
                rememberedRules.forEach { line ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                    ) {
                        Text(
                            line,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .weight(1f)
                                .padding(vertical = 6.dp),
                        )
                        TextButton(onClick = {
                            com.mobileagent.tools.PermissionRules.removeLine(context, line)
                            rememberedRules = com.mobileagent.tools.PermissionRules.rememberedLines(context)
                        }) { Text("撤销") }
                    }
                }
            }
        }

        // ---------- 系统权限 ----------
        KaiSectionHeader(
            title = "系统权限",
            caption = "不开启也能继续用；任务真的需要时会先说明原因再申请。已就绪 $readyCount/7",
        )

        // 界面操作
        KaiCard(modifier = Modifier.padding(horizontal = Space.l)) {
            PermissionStatusRow(
                icon = Icons.Default.PhoneAndroid,
                title = "控制屏幕 · 无障碍服务",
                status = when {
                    perm.a11yConnected -> "已连接"
                    perm.a11yEnabled -> "已开启（等待连接）"
                    else -> "未开启"
                },
                statusKind = when {
                    perm.a11yConnected -> KaiStatus.Success
                    perm.a11yEnabled -> KaiStatus.Waiting
                    else -> KaiStatus.Off
                },
                description = "读屏、点按、滑动靠它；不开时可用 root 或 Shizuku 代替。",
                actionLabel = if (perm.a11yConnected) null else "去设置",
                onAction = { PermissionIntents.accessibility(context) },
            )
            KaiDivider(indent = 48.dp)
            PermissionStatusRow(
                icon = Icons.Default.Shield,
                title = "控制屏幕 · root 权限",
                status = when {
                    perm.rootChecking -> "检测中…"
                    perm.rootStatus != null -> perm.rootStatus!!
                    else -> "未检测"
                },
                statusKind = when {
                    perm.rootChecking -> KaiStatus.Waiting
                    rootOk -> KaiStatus.Success
                    else -> KaiStatus.Off
                },
                description = "有 root 可以免无障碍操作界面；没有也不影响正常使用。",
                actionLabel = if (rootOk) "重新检测" else "检测",
                actionEnabled = !perm.busy,
                onAction = { permissionsViewModel.testRoot() },
            )
            KaiDivider(indent = 48.dp)
            PermissionStatusRow(
                icon = Icons.Default.Terminal,
                title = "控制屏幕 · Shizuku 授权",
                status = when {
                    perm.shizukuRunning -> "已授权"
                    perm.shizukuInstalled -> "已安装，未授权"
                    else -> "未安装"
                },
                statusKind = when {
                    perm.shizukuRunning -> KaiStatus.Success
                    perm.shizukuInstalled -> KaiStatus.Waiting
                    else -> KaiStatus.Off
                },
                description = if (perm.shizukuInstalled) {
                    "授权后没有 root 也能免无障碍操作界面。"
                } else {
                    "需要先安装 Shizuku（GitHub 开源工具），再回来授权。"
                },
                actionLabel = if (perm.shizukuInstalled && !perm.shizukuRunning) "授权" else null,
                actionEnabled = !perm.busy,
                onAction = { permissionsViewModel.requestShizuku() },
            )
        }

        Spacer(Modifier.height(Space.m))

        // 数据与通知
        KaiCard(modifier = Modifier.padding(horizontal = Space.l)) {
            PermissionStatusRow(
                icon = Icons.Default.Folder,
                title = "文件访问",
                status = when {
                    perm.allFilesAccess -> "已授权"
                    rootOk -> "root 可用（可代替）"
                    else -> "未授权"
                },
                statusKind = if (perm.allFilesAccess || rootOk) KaiStatus.Success else KaiStatus.Off,
                description = "读取下载、照片、微信文件等；有 root 时自动满足。",
                actionLabel = if (perm.allFilesAccess) null else "去授权",
                onAction = { PermissionIntents.allFiles(context) },
            )
            KaiDivider(indent = 48.dp)
            PermissionStatusRow(
                icon = Icons.Default.Notifications,
                title = "通知提醒",
                status = if (notificationsGranted) "已授权" else "未授权",
                statusKind = if (notificationsGranted) KaiStatus.Success else KaiStatus.Off,
                description = "任务完成、需要你确认时靠它提醒你；不开会收不到提醒。",
                actionLabel = if (notificationsGranted) "设置" else "允许",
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
            KaiDivider(indent = 48.dp)
            PermissionStatusRow(
                icon = Icons.Default.Speed,
                title = "电池优化白名单",
                status = when (perm.batteryIgnored) {
                    true -> "已加入"
                    false -> "未加入"
                    null -> "未知"
                },
                statusKind = when (perm.batteryIgnored) {
                    true -> KaiStatus.Success
                    null -> KaiStatus.Waiting
                    false -> KaiStatus.Off
                },
                description = "避免长时间任务被系统冻结、后台被杀。",
                actionLabel = if (perm.batteryIgnored == true) null else "加入",
                onAction = { PermissionIntents.batteryOptimization(context) },
            )
        }

        Spacer(Modifier.height(Space.m))

        // 悬浮状态条
        KaiCard(modifier = Modifier.padding(horizontal = Space.l)) {
            PermissionStatusRow(
                icon = Icons.Default.OpenInFull,
                title = "悬浮状态条",
                status = if (perm.overlayAllowed) "已授权" else "未授权",
                statusKind = if (perm.overlayAllowed) KaiStatus.Success else KaiStatus.Off,
                description = "离开 KAI 用别的 App 时，屏幕顶部显示进度，点一下回来。",
                actionLabel = if (perm.overlayAllowed) null else "去授权",
                onAction = { PermissionIntents.overlay(context) },
            )
        }

        KaiSectionHeader(title = "找不到某一步？")
        KaiSettingRow(
            title = "完整图文引导",
            subtitle = "每项权限为什么需要、怎么开、常见问题",
            onClick = onOpenPermissionGuide,
        )
        Spacer(Modifier.height(Space.xxl))
    }
}

/** 一条系统权限：图标 + 标题 + 状态 pill + 一行说明 + 右侧文字按钮（所需时才有按钮）。 */
@Composable
private fun PermissionStatusRow(
    icon: ImageVector,
    title: String,
    status: String,
    statusKind: KaiStatus,
    description: String,
    actionLabel: String? = null,
    actionEnabled: Boolean = true,
    onAction: () -> Unit = {},
) {
    val tint = if (statusKind == KaiStatus.Success) {
        KaiColors.success
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val container = if (statusKind == KaiStatus.Success) {
        KaiColors.success.copy(alpha = 0.12f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = Space.m)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            KaiIconTile(icon = icon, size = 36.dp, tint = tint, container = container)
            Spacer(Modifier.width(Space.m))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                KaiStatusPill(status = statusKind, text = status)
            }
            if (actionLabel != null) {
                Spacer(Modifier.width(Space.s))
                KaiButton(
                    text = actionLabel,
                    onClick = onAction,
                    style = KaiButtonStyle.Text,
                    enabled = actionEnabled,
                )
            }
        }
        Spacer(Modifier.height(Space.xs))
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 48.dp),
        )
    }
}

// ============================ 法务 ============================

/** 用户协议 / 隐私政策：云端为权威（拉不到用缓存，首次无网用内置短版兜底）。 */
@Composable
fun LegalScreen(
    kind: String,
    onBack: () -> Unit,
    legalViewModel: com.mobileagent.ui.legal.LegalViewModel = hiltViewModel(),
) {
    val state by legalViewModel.state.collectAsStateWithLifecycle()
    val isPrivacy = kind == "privacy"
    LaunchedEffect(kind) { legalViewModel.load(kind) }
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding(),
    ) {
        KaiTopBar(title = if (isPrivacy) "隐私政策" else "用户协议", onBack = onBack)
        when {
            state.loading -> {
                // 骨架屏：正文按段落占位，避免"转圈 + 空白"的大跳变
                Column(
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = Space.l, vertical = Space.m),
                    verticalArrangement = Arrangement.spacedBy(Space.m),
                ) {
                    KaiSkeletonBlock(height = 22.dp)
                    Spacer(Modifier.height(Space.s))
                    KaiSkeletonBlock()
                    KaiSkeletonBlock()
                    KaiSkeletonBlock(Modifier.fillMaxWidth(0.92f))
                    KaiSkeletonBlock(Modifier.fillMaxWidth(0.86f))
                    KaiSkeletonBlock()
                    KaiSkeletonBlock(Modifier.fillMaxWidth(0.7f))
                }
            }

            state.doc != null -> {
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = Space.l, vertical = Space.m),
                ) {
                    KaiCaption(
                        text = state.doc!!.title + " · 版本 " + state.doc!!.version,
                    )
                    Spacer(Modifier.height(Space.s))
                    MarkdownText(
                        text = state.doc!!.content,
                        // 正文 15sp / 行高 1.6（bodyLarge = 15sp/24sp）
                        textStyle = MaterialTheme.typography.bodyLarge,
                    )
                    Spacer(Modifier.height(Space.xxl))
                }
            }

            else -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(Space.l),
                    contentAlignment = Alignment.Center,
                ) {
                    KaiEmptyState(
                        icon = Icons.Default.Warning,
                        title = "协议没加载出来",
                        description = state.error ?: "检查网络后重试；已加载过的话会先用缓存。",
                        action = {
                            KaiButton(
                                text = "重试",
                                onClick = { legalViewModel.load(kind) },
                                style = KaiButtonStyle.Secondary,
                            )
                        },
                    )
                }
            }
        }
    }
}
