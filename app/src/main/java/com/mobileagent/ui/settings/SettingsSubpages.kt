@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.mobileagent.ui.settings

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.BuildConfig
import com.mobileagent.llm.ChannelInfo
import com.mobileagent.llm.ProviderRegistry
import com.mobileagent.ui.components.KaiBanner
import com.mobileagent.ui.components.KaiBannerLevel
import com.mobileagent.ui.components.KaiButton
import com.mobileagent.ui.components.KaiButtonStyle
import com.mobileagent.ui.components.KaiCaption
import com.mobileagent.ui.components.KaiCard
import com.mobileagent.ui.components.KaiChip
import com.mobileagent.ui.components.KaiColors
import com.mobileagent.ui.components.KaiDivider
import com.mobileagent.ui.components.KaiIconTile
import com.mobileagent.ui.components.KaiSectionHeader
import com.mobileagent.ui.components.KaiSegmented
import com.mobileagent.ui.components.KaiSettingRow
import com.mobileagent.ui.components.KaiSheet
import com.mobileagent.ui.components.KaiSwitchRow
import com.mobileagent.ui.components.KaiTag
import com.mobileagent.ui.components.KaiTopBar
import com.mobileagent.ui.components.kaiPressable
import com.mobileagent.ui.nav.UpdateViewModel
import com.mobileagent.ui.theme.KaiMotion
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space
import com.mobileagent.ui.theme.ThemePresets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * 「我的」→ 二级设置页（ui-ux.md §20 迁移表的第一批落地）。
 *
 * 为什么要有这些页：之前「我的」里除了账号/技能/MCP/个性化，其余入口全部跳到同一个
 * 旧版「设置」长页，导致"点哪个都一样"。这里把三类最常用的配置拆成独立页：
 * 模型服务商、外观、数据与同步、帮助与关于。每页只做一类事，返回即回「我的」。
 *
 * 说明：第一版复用 SettingsViewModel（不新增状态层）。外观 / 云同步等页即改即生效；
 *
 * 2026-11-04 用户拍板「配置页 A 两步式」：原「模型与渠道」一屏塞了 供应商/地址/Key/备用 Key/
 * 模型/全部模型/高级设置/保存/测试，太繁杂（调研 RikkaHub / Cherry Studio / Chatbox：先选供应商，
 * 再只填 3~4 项）。现在拆成两页：
 *   - [ModelProviderListScreen]：供应商卡片列表（已配置/当前在用/接口主机），点进去配置；
 *   - [ModelProviderScreen]：只留 接口地址 / API Key / 模型 + 保存/测试；备用 Key、协议、
 *     推理强度、上下文、渠道切换收进默认收起的「高级设置」。
 * 逻辑仍全部走 SettingsViewModel：列表页只选人，详情页点「保存」才切换为当前生效。
 *
 * 2026-11-03 UI 升级（"安静的控制台"）：统一 KaiTopBar / KaiSectionHeader / KaiSettingRow /
 * KaiSwitchRow / KaiCard / KaiBanner / KaiSegmented；页面左右 16dp、分组间 24dp；
 * 只改布局、样式与文案，**业务逻辑与公开函数签名不变**。
 *
 * 2026-11-04 用户反馈「模型与渠道顺序混乱」：按主流 AI 客户端「先地址、再 Key、后模型」的
 * 配置顺序重排（调研：Open WebUI Connections、Chatbox 自定义提供方、deepseek-reasonix 桌面端
 * 均为 Base URL → API Key → Model）——
 *   供应商 → 接口地址 → 密钥（含备用 Key 入口/列表/说明）→ 模型（模型名 + 当前模型/同步 +
 *   全部模型 + 发现新模型 + 同步错误）→ 高级设置（协议 / 推理强度 / 上下文 / 自动压缩 /
 *   渠道切换 / 官方入口 / 删除自定义配置）→ 保存/测试。
 * 本次只移动区块顺序与注释，字段、回调、对话框、保存/测试/同步/清除行为均未改。
 */

/** 输入框统一 12dp 圆角（与设计系统 Radius.m 对齐）。 */
private val FieldShape = RoundedCornerShape(Radius.m)

/**
 * 「我的」页「外观」那一行的摘要文案。
 *
 * 抽成函数是为了和外观页的选项**同口径**（页面里是 跟随系统/浅色/深色 + AMOLED 开关），
 * 之前「我的」页没传这个值，永远显示默认的「跟随系统」——用户改完深色回到「我的」还是旧文案。
 */
fun appearanceLabel(themeMode: String, amoled: Boolean): String {
    val mode = when (themeMode) {
        "light" -> "浅色"
        "dark" -> "深色"
        else -> "跟随系统"
    }
    return if (amoled && themeMode != "light") "$mode · 纯黑" else mode
}

private fun openUrl(context: android.content.Context, url: String) {
    if (url.isBlank()) return
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

// ============================ 模型与渠道 ============================

/**
 * 「模型与渠道」列表页（2026-11-04 配置页 A 两步式）。
 *
 * 第一页只做「选供应商」，点进去才是配置详情；卡片显示 已配置 / 当前在用 / 接口主机。
 * 用户反馈原一屏塞了 供应商、地址、Key、备用 Key、模型、全部模型、高级设置、保存/测试 太繁杂；
 * 调研 RikkaHub / Cherry Studio / Chatbox 的共同做法：先选供应商，再只填 3~4 项。
 */
@Composable
fun ModelProviderListScreen(
    onBack: () -> Unit,
    onOpenProvider: (String) -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val form by viewModel.form.collectAsStateWithLifecycle()
    // 从详情页返回时重读存储：刚保存的那家要立刻变成"当前在用"
    LaunchedEffect(Unit) { viewModel.reloadFromStore() }
    val cards = com.mobileagent.data.settings.ProviderProfiles.cards(
        profiles = form.profiles,
        activeProviderId = form.providerId,
        activeBaseUrl = form.baseUrl,
        activeModel = form.model,
        linkedAccountIds = form.linkedAccountIds,
    )
    val configured = cards.filter { it.configured }
    val active = cards.firstOrNull { it.active }
    var showAll by rememberSaveable { mutableStateOf(false) }

    // 2026-11-12 用户反馈「供应商只能一个一个删」：长按任一行进入多选，勾选后批量删除。
    // 只允许删"已配置"的（未配置的预设本来就只是一行入口，没有可删的东西）。
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmBatchDelete by remember { mutableStateOf(false) }
    val deletableIds = remember(cards) { configured.map { it.id }.toSet() }

    fun exitSelection() {
        selectionMode = false
        selectedIds = emptySet()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        if (selectionMode) {
            KaiTopBar(
                title = if (selectedIds.isEmpty()) "选择要删除的配置" else "已选 ${selectedIds.size} 个",
                onBack = { exitSelection() },
                actions = {
                    KaiButton(
                        text = "删除",
                        onClick = { confirmBatchDelete = true },
                        enabled = selectedIds.isNotEmpty(),
                        style = KaiButtonStyle.Danger,
                    )
                },
            )
            KaiCaption(
                text = "勾选要删除的配置；当前在用的那家如果被删，会自动切到其它可用配置。",
                modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s),
            )
        } else {
            KaiTopBar(title = "模型与渠道", onBack = onBack)
        }
        if (!form.loaded) {
            KaiCaption(
                text = "正在读取配置…",
                modifier = Modifier.padding(horizontal = Space.l, vertical = Space.m),
            )
        } else {
            // 首屏只放"当前在用"，把其余配置收进分段页；避免一进来就是一长串供应商。
            if (active != null && active.configured) {
                CurrentProviderCard(
                    card = active,
                    model = form.model,
                    onClick = {
                        if (selectionMode) {
                            selectedIds = if (active.id in selectedIds) selectedIds - active.id else selectedIds + active.id
                        } else {
                            onOpenProvider(active.id)
                        }
                    },
                    selectionMode = selectionMode,
                    selected = active.id in selectedIds,
                    // 当前卡片也能长按进多选（用户反馈："长按"应该在哪一行都行）
                    onLongClick = { selectionMode = true; selectedIds = setOf(active.id) },
                )
            } else {
                EmptyProviderCard(onChoose = { showAll = true })
            }
            Spacer(Modifier.height(Space.l))
            KaiSegmented(
                options = listOf(
                    false to "已配置",
                    true to "全部供应商",
                ),
                selected = showAll,
                onSelect = { showAll = it },
                modifier = Modifier.padding(horizontal = Space.l),
            )
            Spacer(Modifier.height(Space.m))

            if (!showAll) {
                val others = configured.filterNot { it.active }
                if (others.isEmpty()) {
                    KaiCaption(
                        text = if (configured.isEmpty()) {
                            "还没有保存的配置。点下面「全部供应商」挑一家开始。"
                        } else {
                            "当前只有正在使用的一家；要换供应商，去「全部供应商」看看。"
                        },
                        modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s),
                    )
                } else {
                    others.forEach { card ->
                        ProviderCardRow(
                            card = card,
                            selectionMode = selectionMode,
                            selected = card.id in selectedIds,
                            onLongClick = if (card.id in deletableIds) {
                                { selectionMode = true; selectedIds = setOf(card.id) }
                            } else {
                                null
                            },
                            onClick = {
                                if (selectionMode) {
                                    selectedIds = if (card.id in selectedIds) selectedIds - card.id else selectedIds + card.id
                                } else {
                                    onOpenProvider(card.id)
                                }
                            },
                        )
                    }
                }
            } else {
                val official = cards.filterNot { it.subscription }
                val subscription = cards.filter { it.subscription }
                if (official.isNotEmpty()) {
                    KaiSectionHeader(title = "官方接口")
                    official.forEach { card ->
                        ProviderCardRow(
                            card = card,
                            selectionMode = selectionMode,
                            selected = card.id in selectedIds,
                            onLongClick = if (card.id in deletableIds) {
                                { selectionMode = true; selectedIds = setOf(card.id) }
                            } else {
                                null
                            },
                            onClick = {
                                if (selectionMode) {
                                    selectedIds = if (card.id in selectedIds) selectedIds - card.id else selectedIds + card.id
                                } else {
                                    onOpenProvider(card.id)
                                }
                            },
                        )
                    }
                }
                if (subscription.isNotEmpty()) {
                    KaiSectionHeader(title = "订阅账号")
                    KaiCaption(
                        text = "用你自己的订阅账号登录；服务商条款与封号风险由你承担。",
                        modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s),
                    )
                    subscription.forEach { card ->
                        ProviderCardRow(
                            card = card,
                            selectionMode = selectionMode,
                            selected = card.id in selectedIds,
                            onLongClick = if (card.id in deletableIds) {
                                { selectionMode = true; selectedIds = setOf(card.id) }
                            } else {
                                null
                            },
                            onClick = {
                                if (selectionMode) {
                                    selectedIds = if (card.id in selectedIds) selectedIds - card.id else selectedIds + card.id
                                } else {
                                    onOpenProvider(card.id)
                                }
                            },
                        )
                    }
                }
            }

            Spacer(Modifier.height(Space.l))
            if (!selectionMode) {
                KaiButton(
                    text = "添加自定义供应商",
                    onClick = { viewModel.addCustomProfile { id -> onOpenProvider(id) } },
                    style = KaiButtonStyle.Secondary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Space.l),
                )
                if (deletableIds.isNotEmpty()) {
                    Spacer(Modifier.height(Space.s))
                    KaiCaption(
                        text = "长按任一已配置的供应商，可进入多选批量删除。",
                        modifier = Modifier.padding(horizontal = Space.l),
                    )
                }
            }
        }
        Spacer(Modifier.height(Space.xxl))
    }

    if (confirmBatchDelete) {
        val names = cards.filter { it.id in selectedIds }.map { it.label }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmBatchDelete = false },
            title = { Text("删除 ${selectedIds.size} 个配置？") },
            text = {
                Column {
                    Text(
                        names.joinToString("、"),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(Space.s))
                    KaiCaption(
                        "会同时删除保存的 API Key。删除后不可恢复；" +
                            "如果删掉了当前在用的那家，会自动切到其它可用配置（没有就回到未配置）。",
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmBatchDelete = false
                    val ids = selectedIds
                    exitSelection()
                    viewModel.deleteProfiles(ids)
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { confirmBatchDelete = false }) { Text("取消") }
            },
        )
    }
}

/** 首屏的当前供应商卡片：只展示"现在谁在工作"，要改就点进去。 */
@Composable
private fun CurrentProviderCard(
    card: com.mobileagent.data.settings.ProviderProfiles.ProviderCard,
    model: String,
    onClick: () -> Unit,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onLongClick: (() -> Unit)? = null,
) {
    KaiCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.l),
        interactive = true,
        onClick = onClick,
        onLongClick = if (selectionMode) null else onLongClick,
    ) {
        Column(Modifier.padding(Space.l)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    KaiCaption(text = "当前使用")
                    Text(
                        text = card.label,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                if (selectionMode) {
                    androidx.compose.material3.Checkbox(checked = selected, onCheckedChange = null)
                } else {
                    KaiTag(text = "使用中")
                }
            }
            Spacer(Modifier.height(Space.s))
            Text(
                text = model.ifBlank { "未选择模型" },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(Space.xs))
            Text(
                text = "点此修改接口地址、Key 或模型",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

/** 未配置时的空状态：不报错，只给一个明确的下一步。 */
@Composable
private fun EmptyProviderCard(onChoose: () -> Unit) {
    KaiCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.l),
    ) {
        Column(Modifier.padding(Space.l)) {
            Text(
                text = "还没有配置模型服务",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(Space.xs))
            KaiCaption(text = "选一家，填上接口地址和 Key，就可以开始。")
            Spacer(Modifier.height(Space.s))
            KaiButton(
                text = "选择供应商",
                onClick = onChoose,
                style = KaiButtonStyle.Secondary,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 列表页的一行供应商卡片（已配置 / 当前在用 / 接口主机一目了然）。 */
@Composable
private fun ProviderCardRow(
    card: com.mobileagent.data.settings.ProviderProfiles.ProviderCard,
    onClick: () -> Unit,
    /** 多选模式：整行变成勾选行（不显示 chevron）。 */
    selectionMode: Boolean = false,
    selected: Boolean = false,
    /** 长按进入多选；null = 这一行不可删（未配置的预设）。 */
    onLongClick: (() -> Unit)? = null,
) {
    KaiSettingRow(
        title = card.label,
        subtitle = card.subtitle,
        showChevron = !selectionMode,
        onLongClick = if (selectionMode) null else onLongClick,
        trailing = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (selectionMode) {
                    androidx.compose.material3.Checkbox(
                        checked = selected,
                        onCheckedChange = null, // 整行点击负责切换，避免出现两个热区
                    )
                } else {
                    if (card.subscription) {
                        KaiTag(text = "订阅", color = MaterialTheme.colorScheme.tertiary)
                    }
                    when {
                        card.active -> KaiTag(text = "当前")
                        card.configured -> KaiTag(text = if (card.verified) "已验证" else "已保存")
                    }
                }
            }
        },
        onClick = onClick,
    )
}

/**
 * 供应商配置详情页（2026-11-04 配置页 A 两步式）。
 *
 * 首屏只有「接口地址 / API Key / 模型」+ 保存/测试；备用 Key、协议、推理强度、上下文窗口、
 * 渠道切换、官方入口、删除配置全部收进默认收起的「高级设置」。点「保存」才切换为当前生效供应商。
 */
@Composable
fun ModelProviderScreen(
    providerId: String,
    onBack: () -> Unit,
    onDeleted: () -> Unit = onBack,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val form by viewModel.form.collectAsStateWithLifecycle()
    val usage by viewModel.usage.collectAsStateWithLifecycle()
    val claude by viewModel.claude.collectAsStateWithLifecycle()
    val chatGpt by viewModel.chatGpt.collectAsStateWithLifecycle()
    val copilot by viewModel.copilot.collectAsStateWithLifecycle()
    val gemini by viewModel.gemini.collectAsStateWithLifecycle()
    var geminiCallback by remember { mutableStateOf("") }
    var claudeCode by remember { mutableStateOf("") }
    val context = LocalContext.current
    val preset = ProviderRegistry.byId(providerId)
    val profile = form.profiles[providerId]
    val title = com.mobileagent.data.settings.ProviderProfiles.labelFor(
        profile ?: com.mobileagent.data.settings.ProviderProfile(providerId),
        preset.label,
    )
    // 详情页只负责把选中的那家载入表单；点「保存」才真正切换为当前生效。
    // 必须等 ViewModel 首次 loadFromStore 完成后再 selectProvider：两者并发时，
    // 后完成的 loadFromStore 会把表单写回"当前在用"的供应商（真机实测会看到 DeepSeek 的地址）。
    LaunchedEffect(providerId, form.loaded) {
        if (form.loaded) viewModel.selectProvider(providerId)
    }
    // 订阅账号：进详情页载入登录态
    LaunchedEffect(preset.authKind) {
        when (preset.authKind) {
            com.mobileagent.llm.ProviderAuth.CLAUDE_OAUTH -> viewModel.refreshClaudeAccount()
            com.mobileagent.llm.ProviderAuth.CHATGPT_OAUTH -> viewModel.refreshChatGptAccount()
            com.mobileagent.llm.ProviderAuth.COPILOT_OAUTH -> viewModel.refreshCopilotAccount()
            com.mobileagent.llm.ProviderAuth.GEMINI_OAUTH -> viewModel.refreshGeminiAccount()
            else -> Unit
        }
    }
    // Gemini：拿到授权 URL 后打开浏览器；登录结果由本地回调自动捕获
    LaunchedEffect(gemini.authUrl) {
        gemini.authUrl?.let { url ->
            openUrl(context, url)
            viewModel.consumeGeminiAuthUrl()
        }
    }
    LaunchedEffect(claude.pendingUrl) {
        claude.pendingUrl?.let { url ->
            openUrl(context, url)
            viewModel.consumeClaudeLoginUrl()
        }
    }
    val effort by viewModel.defaultEffort.collectAsStateWithLifecycle()
    val declaredEfforts = form.models.firstOrNull { it.id == form.model }?.supportedEfforts.orEmpty()
    val effortLevels = com.mobileagent.llm.ModelCapabilities.effortsFor(form.model, declaredEfforts)

    // 备用 Key 对话框（保持原逻辑）
    var backupDialog by remember { mutableStateOf(false) }
    var backupInput by remember { mutableStateOf("") }
    // 删除配置确认（2026-11-04：用户找不到删除入口，从「高级设置」挪到页面底部并加确认）
    var deleteConfirm by remember(form.providerId) { mutableStateOf(false) }
    // 渠道重命名对话框
    var renamingChannel by remember { mutableStateOf<ChannelInfo?>(null) }
    var renameInput by remember { mutableStateOf("") }
    // 高级设置默认收起：首屏只留「供应商 / 接口地址 / 密钥 / 模型 / 保存与测试」
    var advancedOpen by remember { mutableStateOf(false) }
    val advancedArrow by animateFloatAsState(
        targetValue = if (advancedOpen) 180f else 0f,
        animationSpec = KaiMotion.spatialFast(),
        label = "modelAdvancedArrow",
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        KaiTopBar(title = title, onBack = onBack)

        // 订阅套餐供应商必须明确风险归属（用户要求：账号由用户自行提供，风险自担）
        if (preset.subscription) {
            KaiCaption(
                text = "订阅套餐：账号与订阅由你自行提供；服务商条款、额度与封号风险由你承担。",
                modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs),
            )
        }

        if (preset.authKind == com.mobileagent.llm.ProviderAuth.CLAUDE_OAUTH) {
            // ==================== Claude 订阅账号（OAuth 登录；不填 API Key） ====================
            KaiSectionHeader(title = "账号")
            KaiCard(modifier = Modifier.padding(horizontal = Space.l)) {
                if (!claude.linked) {
                    KaiCaption(
                        "用 Claude Pro/Max 订阅账号登录（不需要 API Key）：点下面登录，网页授权后把显示的 code 复制回来。",
                    )
                    Spacer(Modifier.height(Space.s))
                    KaiButton(
                        text = "登录 Claude",
                        onClick = { viewModel.startClaudeLogin() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(Space.s))
                    OutlinedTextField(
                        value = claudeCode,
                        onValueChange = { claudeCode = it },
                        label = { Text("授权码（code）") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = FieldShape,
                    )
                    Spacer(Modifier.height(Space.s))
                    KaiButton(
                        text = if (claude.busy) "登录中…" else "完成登录",
                        onClick = { viewModel.finishClaudeLogin(claudeCode) },
                        style = KaiButtonStyle.Secondary,
                        enabled = claudeCode.isNotBlank() && !claude.busy,
                        loading = claude.busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    val accountLine = buildString {
                        append("已登录")
                        if (claude.email.isNotBlank()) append("：").append(claude.email)
                        if (claude.plan.isNotBlank()) append("（").append(claude.plan).append("）")
                    }
                    Text(accountLine, style = MaterialTheme.typography.bodyMedium)
                    KaiCaption("登录在 Claude 官方页面完成；账号与订阅由你自行提供，条款与封号风险由你承担。")
                    Spacer(Modifier.height(Space.s))
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        KaiButton(
                            text = if (claude.usageLoading) "查询中…" else "查询额度",
                            onClick = { viewModel.queryClaudeUsage() },
                            style = KaiButtonStyle.Secondary,
                            enabled = !claude.usageLoading,
                        )
                        KaiButton(
                            text = "退出登录",
                            onClick = { viewModel.logoutClaude() },
                            style = KaiButtonStyle.Text,
                        )
                    }
                    if (claude.usage.isNotEmpty()) {
                        Spacer(Modifier.height(Space.s))
                        claude.usage.forEach { window ->
                            Text(
                                text = "${window.label}：已用 ${window.utilization}% · 剩余 ${window.remaining}%" +
                                    if (window.resetsAt.isNotBlank()) "（重置 ${window.resetsAt}）" else "",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(vertical = 2.dp),
                            )
                        }
                    }
                    claude.usageError?.let {
                        Spacer(Modifier.height(Space.xs))
                        KaiBanner(level = KaiBannerLevel.Warn, text = it)
                    }
                }
                claude.error?.let {
                    Spacer(Modifier.height(Space.xs))
                    KaiBanner(level = KaiBannerLevel.Danger, text = it)
                }
            }
            KaiCaption(
                text = "地址由 KAI 内置，无需填写。",
                modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs),
            )
        } else if (preset.authKind == com.mobileagent.llm.ProviderAuth.CHATGPT_OAUTH) {
            // ==================== ChatGPT / Codex 订阅账号（设备码登录；不填 API Key） ====================
            KaiSectionHeader(title = "账号")
            KaiCard(modifier = Modifier.padding(horizontal = Space.l)) {
                if (!chatGpt.linked) {
                    KaiCaption(
                        "用 ChatGPT Plus/Pro 订阅账号登录（设备码，不需要 API Key）：点下面获取登录码，在网页输入并确认。",
                    )
                    Spacer(Modifier.height(Space.s))
                    if (chatGpt.userCode.isBlank()) {
                        KaiButton(
                            text = "获取登录码",
                            onClick = { viewModel.startChatGptLogin() },
                            loading = chatGpt.busy,
                            enabled = !chatGpt.busy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Text(
                            text = "登录码：${chatGpt.userCode}",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        KaiCaption("在打开的网页输入上面的登录码并确认；App 会自动等待完成。")
                        Spacer(Modifier.height(Space.s))
                        KaiButton(
                            text = "打开授权页面",
                            onClick = { openUrl(context, chatGpt.verificationUrl) },
                            enabled = chatGpt.verificationUrl.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (chatGpt.waiting) {
                            Spacer(Modifier.height(Space.s))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(Space.s))
                                Text("等待你在网页确认…", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        TextButton(onClick = {
                            viewModel.cancelChatGptLogin()
                            viewModel.startChatGptLogin()
                        }) { Text("重新获取登录码") }
                    }
                } else {
                    val accountLine = buildString {
                        append("已登录")
                        if (chatGpt.email.isNotBlank()) append("：").append(chatGpt.email)
                        if (chatGpt.plan.isNotBlank()) append("（").append(chatGpt.plan).append("）")
                    }
                    Text(accountLine, style = MaterialTheme.typography.bodyMedium)
                    KaiCaption("登录在 OpenAI 官方页面完成；账号与订阅由你自行提供，条款与封号风险由你承担。")
                    Spacer(Modifier.height(Space.s))
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        KaiButton(
                            text = if (chatGpt.usageLoading) "查询中…" else "查询额度",
                            onClick = { viewModel.queryChatGptUsage() },
                            style = KaiButtonStyle.Secondary,
                            enabled = !chatGpt.usageLoading,
                        )
                        KaiButton(
                            text = "退出登录",
                            onClick = { viewModel.logoutChatGpt() },
                            style = KaiButtonStyle.Text,
                        )
                    }
                    if (chatGpt.usage.isNotEmpty()) {
                        Spacer(Modifier.height(Space.s))
                        chatGpt.usage.forEach { window ->
                            Text(
                                text = "${window.label}：已用 ${window.utilization}% · 剩余 ${window.remaining}%" +
                                    if (window.resetsAt.isNotBlank()) "（重置 ${window.resetsAt}）" else "",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(vertical = 2.dp),
                            )
                        }
                    }
                    chatGpt.usageError?.let {
                        Spacer(Modifier.height(Space.xs))
                        KaiBanner(level = KaiBannerLevel.Warn, text = it)
                    }
                }
                chatGpt.error?.let {
                    Spacer(Modifier.height(Space.xs))
                    KaiBanner(level = KaiBannerLevel.Danger, text = it)
                }
            }
            KaiCaption(
                text = "地址由 KAI 内置，无需填写。",
                modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs),
            )
        } else if (preset.authKind == com.mobileagent.llm.ProviderAuth.COPILOT_OAUTH) {
            // ==================== GitHub Copilot 订阅账号（设备码登录；不填 API Key） ====================
            KaiSectionHeader(title = "账号")
            KaiCard(modifier = Modifier.padding(horizontal = Space.l)) {
                if (!copilot.linked) {
                    KaiCaption(
                        "用 GitHub 账号登录 Copilot（设备码，不需要 API Key；需已有 Copilot 订阅）：" +
                            "点下面获取登录码，在 GitHub 网页输入并确认。",
                    )
                    Spacer(Modifier.height(Space.s))
                    if (copilot.userCode.isBlank()) {
                        KaiButton(
                            text = "获取登录码",
                            onClick = { viewModel.startCopilotLogin() },
                            loading = copilot.busy,
                            enabled = !copilot.busy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Text(
                            text = "登录码：${copilot.userCode}",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        KaiCaption("在打开的 GitHub 网页输入上面的登录码并确认；App 会自动等待完成。")
                        Spacer(Modifier.height(Space.s))
                        KaiButton(
                            text = "打开 GitHub 授权页",
                            onClick = { openUrl(context, copilot.verificationUrl) },
                            enabled = copilot.verificationUrl.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (copilot.waiting) {
                            Spacer(Modifier.height(Space.s))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(Space.s))
                                Text("等待你在 GitHub 网页确认…", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        TextButton(onClick = {
                            viewModel.cancelCopilotLogin()
                            viewModel.startCopilotLogin()
                        }) { Text("重新获取登录码") }
                    }
                } else {
                    val accountLine = buildString {
                        append("已登录")
                        if (copilot.login.isNotBlank()) append("：").append(copilot.login)
                        if (copilot.plan.isNotBlank()) append("（").append(copilot.plan).append("）")
                    }
                    Text(accountLine, style = MaterialTheme.typography.bodyMedium)
                    KaiCaption("登录在 GitHub 官方页面完成；账号与订阅由你自行提供，条款与封号风险由你承担。")
                    Spacer(Modifier.height(Space.s))
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        KaiButton(
                            text = if (copilot.usageLoading) "查询中…" else "查询额度",
                            onClick = { viewModel.queryCopilotUsage() },
                            style = KaiButtonStyle.Secondary,
                            enabled = !copilot.usageLoading,
                        )
                        KaiButton(
                            text = "退出登录",
                            onClick = { viewModel.logoutCopilot() },
                            style = KaiButtonStyle.Text,
                        )
                    }
                    if (copilot.usage.isNotEmpty()) {
                        Spacer(Modifier.height(Space.s))
                        copilot.usage.forEach { window ->
                            Text(
                                text = "${window.label}：已用 ${window.utilization}% · 剩余 ${window.remaining}%" +
                                    if (window.resetsAt.isNotBlank()) "（重置 ${window.resetsAt}）" else "",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(vertical = 2.dp),
                            )
                        }
                    }
                    copilot.usageError?.let {
                        Spacer(Modifier.height(Space.xs))
                        KaiBanner(level = KaiBannerLevel.Warn, text = it)
                    }
                }
                copilot.error?.let {
                    Spacer(Modifier.height(Space.xs))
                    KaiBanner(level = KaiBannerLevel.Danger, text = it)
                }
            }
            KaiCaption(
                text = "地址由 KAI 内置，无需填写。",
                modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs),
            )
        } else if (preset.authKind == com.mobileagent.llm.ProviderAuth.GEMINI_OAUTH) {
            // ==================== Gemini CLI 订阅账号（Google OAuth + 本地回调；不填 API Key） ====================
            KaiSectionHeader(title = "账号")
            KaiCard(modifier = Modifier.padding(horizontal = Space.l)) {
                if (!gemini.linked) {
                    KaiCaption(
                        "用 Google 账号登录 Gemini CLI（浏览器授权，不需要 API Key；额度按 Gemini 订阅/免费额度）。",
                    )
                    Spacer(Modifier.height(Space.s))
                    if (gemini.waiting) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(Space.s))
                            Text("等待你在浏览器完成 Google 登录…（最多 5 分钟）", style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = { viewModel.cancelGeminiLogin() }) { Text("取消登录") }
                    } else {
                        KaiButton(
                            text = "登录 Google",
                            onClick = { viewModel.startGeminiLogin() },
                            loading = gemini.busy,
                            enabled = !gemini.busy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Spacer(Modifier.height(Space.s))
                    OutlinedTextField(
                        value = geminiCallback,
                        onValueChange = { geminiCallback = it },
                        label = { Text("回调链接（可选）") },
                        placeholder = { Text("浏览器打不开 127.0.0.1 时，把地址栏完整链接粘贴到这里") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = FieldShape,
                    )
                    Spacer(Modifier.height(Space.s))
                    KaiButton(
                        text = "用回调链接完成登录",
                        onClick = { viewModel.finishGeminiCallback(geminiCallback) },
                        style = KaiButtonStyle.Secondary,
                        enabled = geminiCallback.isNotBlank() && !gemini.busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    val accountLine = buildString {
                        append("已登录")
                        if (gemini.email.isNotBlank()) append("：").append(gemini.email)
                    }
                    Text(accountLine, style = MaterialTheme.typography.bodyMedium)
                    KaiCaption("登录在 Google 官方页面完成；账号与订阅由你自行提供，条款与封号风险由你承担。")
                    Spacer(Modifier.height(Space.s))
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        KaiButton(
                            text = if (gemini.usageLoading) "查询中…" else "查询额度",
                            onClick = { viewModel.queryGeminiUsage() },
                            style = KaiButtonStyle.Secondary,
                            enabled = !gemini.usageLoading,
                        )
                        KaiButton(
                            text = "退出登录",
                            onClick = { viewModel.logoutGemini() },
                            style = KaiButtonStyle.Text,
                        )
                    }
                    if (gemini.usage.isNotEmpty()) {
                        Spacer(Modifier.height(Space.s))
                        gemini.usage.forEach { window ->
                            Text(
                                text = "${window.label}：已用 ${window.utilization}% · 剩余 ${window.remaining}%" +
                                    if (window.resetsAt.isNotBlank()) "（重置 ${window.resetsAt}）" else "",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(vertical = 2.dp),
                            )
                        }
                    }
                    gemini.usageError?.let {
                        Spacer(Modifier.height(Space.xs))
                        KaiBanner(level = KaiBannerLevel.Warn, text = it)
                    }
                }
                gemini.error?.let {
                    Spacer(Modifier.height(Space.xs))
                    KaiBanner(level = KaiBannerLevel.Danger, text = it)
                }
            }
            KaiCaption(
                text = "地址由 KAI 内置，无需填写。",
                modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs),
            )
        } else {
            // ==================== 接口地址 ====================
            KaiSectionHeader(title = "接口地址")
            Column(modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs)) {
                OutlinedTextField(
                    value = form.baseUrl,
                    onValueChange = viewModel::updateBaseUrl,
                    label = { Text("Base URL") },
                    placeholder = { Text("https://api.example.com/v1") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = FieldShape,
                )
                KaiCaption(
                    text = "填官方或中转站的接口地址；OpenAI 兼容端点通常以 /v1 结尾。",
                    modifier = Modifier.padding(top = Space.xs),
                )
            }

            // ==================== 密钥 ====================
            KaiSectionHeader(
                title = "密钥",
                caption = "只存在本机；默认隐藏，点右侧眼睛可查看",
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Space.l),
            ) {
                var keyVisible by remember(form.providerId) { mutableStateOf(false) }
                OutlinedTextField(
                    value = form.apiKeyInput,
                    onValueChange = viewModel::updateApiKey,
                    label = { Text("API Key") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = FieldShape,
                    visualTransformation = if (keyVisible) {
                        androidx.compose.ui.text.input.VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { keyVisible = !keyVisible }) {
                            Icon(
                                imageVector = if (keyVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = if (keyVisible) "隐藏 Key" else "显示 Key",
                            )
                        }
                    },
                )
                if (form.hasSavedKey) {
                    KaiCaption(
                        text = "已保存过 Key；清空后保存会保留原 Key。备用 Key 与清除在「高级设置」里。",
                        modifier = Modifier.padding(top = Space.xs),
                    )
                }
            }
        }

        // ==================== 模型（一个字段 + 右侧同步） ====================
        KaiSectionHeader(title = "模型")
        // 模型名称（同步不到时可手填）+ 右侧「同步模型」按钮；合并了以前重复的三处模型控件
        Column(modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs)) {
            OutlinedTextField(
                value = form.model,
                onValueChange = viewModel::updateModel,
                label = { Text("模型") },
                placeholder = { Text("例如 deepseek-chat / gpt-5.2") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = FieldShape,
                trailingIcon = if (preset.authKind != com.mobileagent.llm.ProviderAuth.API_KEY) {
                    null
                } else {
                    {
                        if (form.syncing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            IconButton(onClick = viewModel::syncModels) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = "同步模型列表",
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                },
            )
            KaiCaption(
                text = if (preset.authKind != com.mobileagent.llm.ProviderAuth.API_KEY) {
                    "订阅账号默认模型；可手动改成该账号可用的其它模型名。"
                } else {
                    "点右侧刷新从接口拉取模型；同步失败可直接填模型名。"
                },
                modifier = Modifier.padding(top = Space.xs),
            )
        }
        // 「选择模型（N）」文字入口（有同步结果才显示；订阅账号不拉列表）
        if (form.models.isNotEmpty() && preset.authKind == com.mobileagent.llm.ProviderAuth.API_KEY) {
            KaiButton(
                text = "选择模型（${form.models.size}）",
                onClick = viewModel::openPicker,
                style = KaiButtonStyle.Text,
                modifier = Modifier.padding(start = Space.s),
            )
        }
        // 「发现新模型 xxx · 使用」：单行提示，有才显示
        form.recommended?.let { recommended ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = Space.l, end = Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "发现新模型 $recommended",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                KaiButton(
                    text = "使用",
                    onClick = { viewModel.pickModel(recommended) },
                    style = KaiButtonStyle.Text,
                )
            }
        }
        form.syncError?.let { error ->
            KaiBanner(
                level = KaiBannerLevel.Warn,
                text = error,
                modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs),
            )
        }

        // ==================== 额度（订阅套餐 + 有官方用量接口才显示；2026-11-04 P1） ====================
        if (preset.subscription &&
            com.mobileagent.data.remote.SubscriptionUsageClient.supports(preset.id)
        ) {
            KaiSectionHeader(title = "额度")
            KaiCard(modifier = Modifier.padding(horizontal = Space.l)) {
                if (usage.loading) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(Space.s))
                        Text("正在查询额度…", style = MaterialTheme.typography.bodyMedium)
                    }
                } else {
                    if (usage.windows.isEmpty()) {
                        KaiCaption("点下面查询 5 小时 / 周 / 月额度（一次普通查询，不消耗模型额度）")
                    }
                    usage.windows.forEach { window ->
                        Text(
                            text = "${window.label}：已用 ${window.percentUsed}% · 剩余 ${window.remainingPercent}%" +
                                if (window.resetsAt.isNotBlank()) "（重置 ${window.resetsAt}）" else "",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(vertical = 2.dp),
                        )
                    }
                    usage.error?.let {
                        KaiBanner(
                            level = KaiBannerLevel.Warn,
                            text = it,
                            modifier = Modifier.padding(top = Space.xs),
                        )
                    }
                    Spacer(Modifier.height(Space.s))
                    KaiButton(
                        text = if (usage.windows.isEmpty()) "查询额度" else "刷新额度",
                        onClick = { viewModel.querySubscriptionUsage(preset.id) },
                        style = KaiButtonStyle.Secondary,
                    )
                }
            }
        }

        // ==================== 高级设置（默认收起） ====================
        KaiSettingRow(
            title = "高级设置",
            subtitle = "备用 Key、协议、推理强度、上下文、渠道切换",
            showChevron = false,
            onClick = { advancedOpen = !advancedOpen },
            trailing = {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = if (advancedOpen) "收起高级设置" else "展开高级设置",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(24.dp)
                        .rotate(advancedArrow),
                )
            },
        )
        AnimatedVisibility(
            visible = advancedOpen,
            enter = fadeIn(
                tween(durationMillis = KaiMotion.BASE_MS, easing = KaiMotion.emphasized),
            ) + expandVertically(animationSpec = KaiMotion.spatialDefault<IntSize>()),
            exit = fadeOut(tween(durationMillis = KaiMotion.FAST_MS)) +
                shrinkVertically(animationSpec = KaiMotion.spatialFast<IntSize>()),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // 密钥管理（2026-11-04 配置页 A：从首屏移入高级，首屏只留主 Key 输入框）
                if (form.hasSavedKey) {
                    KaiDivider()
                    KaiSettingRow(
                        title = "添加备用 Key",
                        subtitle = "主 Key 不可用时自动切换",
                        showChevron = false,
                        onClick = { backupDialog = true },
                    )
                    form.backupKeyMasks.forEachIndexed { index, mask ->
                        KaiSettingRow(
                            title = "备用 Key ${index + 1}",
                            subtitle = mask,
                            showChevron = false,
                            trailing = {
                                KaiButton(
                                    text = "删除",
                                    onClick = { viewModel.removeBackupKey(index) },
                                    style = KaiButtonStyle.Text,
                                )
                            },
                        )
                    }
                    if (form.backupKeyMasks.isEmpty()) {
                        KaiCaption(
                            text = "还没有备用 Key；加一把后主 Key 失败会自动切。",
                            modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs),
                        )
                    }
                    Box(modifier = Modifier.padding(horizontal = Space.s)) {
                        TextButton(onClick = viewModel::clearApiKey) {
                            Text(
                                text = "清除 Key",
                                color = KaiColors.danger,
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }
                // 协议（自定义供应商才需要选）
                if (preset.id == "custom") {
                    Column(modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s)) {
                        Text(
                            text = "接口协议",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(Space.xs))
                        ProtocolChips(selected = form.protocol, onSelect = viewModel::updateProtocol)
                    }
                }
                // 推理强度
                if (effortLevels.size > 1) {
                    Column(modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s)) {
                        Text(
                            text = "默认推理强度",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(Space.xs))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                            effortLevels.forEach { level ->
                                KaiChip(
                                    text = level.label,
                                    selected = effort == level,
                                    onClick = { viewModel.setDefaultEffort(level) },
                                )
                            }
                        }
                    }
                } else {
                    KaiCaption(
                        text = "推理强度：当前模型只有默认档。",
                        modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs),
                    )
                }
                // 上下文窗口
                Column(modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs)) {
                    OutlinedTextField(
                        value = if (form.contextWindow == 0) "" else form.contextWindow.toString(),
                        onValueChange = viewModel::updateContextWindow,
                        label = { Text("上下文窗口") },
                        placeholder = {
                            Text(
                                "自动：" + com.mobileagent.util.TokenText.format(form.effectiveWindow) + " tokens",
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = FieldShape,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                    KaiCaption(
                        text = "当前生效 " +
                            com.mobileagent.util.TokenText.format(form.effectiveWindow) +
                            " tokens" +
                            // 读不到窗口时要说清楚"现在按什么值在跑"，避免用户以为就是真实上限
                            when (form.effectiveWindowSource) {
                                "" -> ""
                                "供应商默认" -> "（接口没返回，按默认值跑；知道真实窗口可直接填）"
                                "自动识别" -> "（按渠道报错自动识别；如不对可手动改）"
                                else -> "（${form.effectiveWindowSource}）"
                            },
                        modifier = Modifier.padding(top = Space.xs),
                    )
                }
                KaiSwitchRow(
                    title = "自动压缩上下文",
                    subtitle = "接近当前模型窗口上限时自动压缩（占比随模型窗口变化），避免超长报错",
                    checked = form.autoCompact,
                    onCheckedChange = viewModel::updateAutoCompact,
                )

                // 渠道与自动切换：顺序 / 启停 / 测试逐项保留
                KaiDivider()
                KaiSwitchRow(
                    title = "自动切换渠道",
                    subtitle = "主 Key 或网络失败时自动换下一个",
                    checked = form.autoFailover,
                    onCheckedChange = viewModel::setAutoFailover,
                )
                if (form.channels.isNotEmpty()) {
                    form.channels.forEachIndexed { index, channel ->
                        ChannelRow(
                            channel = channel,
                            isCurrent = channel.providerId == form.providerId,
                            canMoveUp = index > 1,
                            canMoveDown = index in 1 until form.channels.lastIndex,
                            testing = form.channelTestingId == channel.providerId,
                            testBlocked = form.channelTestingId != null,
                            result = form.channelTestResults[channel.providerId],
                            onTest = { viewModel.testChannel(channel.providerId) },
                            onRename = {
                                renamingChannel = channel
                                renameInput = channel.label
                            },
                            onMoveUp = { viewModel.moveChannel(channel.providerId, -1) },
                            onMoveDown = { viewModel.moveChannel(channel.providerId, 1) },
                            onToggle = { viewModel.setChannelEnabled(channel.providerId, it) },
                        )
                        if (index != form.channels.lastIndex) KaiDivider()
                    }
                    if (form.channels.size == 1) {
                        KaiCaption(
                            text = "再配一个渠道后，可在这里调整自动切换顺序。",
                            modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s),
                        )
                    }
                }

                // 官方入口（申请 Key / 模型文档）
                if (preset.keyHint.isNotBlank() ||
                    preset.consoleUrl.isNotBlank() ||
                    preset.docsUrl.isNotBlank()
                ) {
                    KaiDivider()
                    if (preset.keyHint.isNotBlank()) {
                        KaiCaption(
                            text = preset.keyHint,
                            modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs),
                        )
                    }
                    Row(
                        modifier = Modifier.padding(horizontal = Space.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (preset.consoleUrl.isNotBlank()) {
                            KaiButton(
                                text = "去申请 Key",
                                onClick = { openUrl(context, preset.consoleUrl) },
                                style = KaiButtonStyle.Text,
                            )
                        }
                        if (preset.docsUrl.isNotBlank()) {
                            KaiButton(
                                text = "查看模型文档",
                                onClick = { openUrl(context, preset.docsUrl) },
                                style = KaiButtonStyle.Text,
                            )
                        }
                    }
                }

                // 删除配置入口已挪到页面底部（对外可见），高级设置里不再重复
                Spacer(Modifier.height(Space.m))
            }
        }

        // ---------- 底部操作：主「保存」+ 次「测试连接」 ----------
        Spacer(Modifier.height(Space.xl))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.l),
            verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            form.saveFeedback?.let { reason ->
                KaiBanner(level = KaiBannerLevel.Danger, text = reason)
            }
            KaiButton(
                text = "保存",
                onClick = { viewModel.save() },
                modifier = Modifier.fillMaxWidth(),
            )
            // 订阅账号登录后同样可以"真测"：发一次真实模型请求，成功才写"已验证"
            val accountLinked = preset.id in form.linkedAccountIds
            if (preset.authKind == com.mobileagent.llm.ProviderAuth.API_KEY || accountLinked) {
                KaiButton(
                    text = if (form.testing) "测试中…" else "测试连接",
                    onClick = { viewModel.testConnection() },
                    style = KaiButtonStyle.Secondary,
                    enabled = !form.testing,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            form.testResult?.let { result ->
                KaiBanner(
                    level = if (result.startsWith("✓")) KaiBannerLevel.Info else KaiBannerLevel.Danger,
                    text = result,
                )
            }
            KaiCaption(
                if (preset.authKind != com.mobileagent.llm.ProviderAuth.API_KEY) {
                    if (accountLinked) {
                        "「测试连接」会真的发一次模型请求验证能不能用；成功才会在列表里显示「已验证」。"
                    } else {
                        "模型改动点「保存」后生效；登录账号后可以点「测试连接」真实验证是否可用。"
                    }
                } else {
                    "地址 / Key / 模型名的改动，点「保存」后生效。"
                },
            )
            // 删除配置（2026-11-04 用户反馈：原入口藏在「高级设置」里找不到，挪到页面底部）
            // 2026-11-09：兼容"当前在用但还没落档案"的老数据——这类也要能删。
            val hasSavedProfile = form.profiles.containsKey(preset.id)
            val activeButUnsaved = form.providerId == preset.id &&
                (form.baseUrl.isNotBlank() || form.model.isNotBlank())
            if (hasSavedProfile || activeButUnsaved) {
                Spacer(Modifier.height(Space.s))
                KaiDivider()
                TextButton(
                    onClick = { deleteConfirm = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("删除此供应商配置", color = MaterialTheme.colorScheme.error)
                }
            }
        }
        Spacer(Modifier.height(Space.xxl))
    }

    // ---------- 删除配置确认弹窗 ----------
    if (deleteConfirm) {
        val linked = preset.id in form.linkedAccountIds
        val isCurrent = form.providerId == preset.id
        val hasOthers = form.profiles.keys.any { it != preset.id }
        AlertDialog(
            onDismissRequest = { deleteConfirm = false },
            title = { Text("删除「${preset.label}」的配置？") },
            text = {
                Text(
                    buildString {
                        append("会删除本机保存的接口地址、模型选择和 Key（含备用 Key）。")
                        append(
                            if (isCurrent && !hasOthers) {
                                "\n\n删除后会回到未配置状态，需要重新选择供应商并填写地址和 Key。"
                            } else if (isCurrent) {
                                "\n\n它正是当前在用的供应商，删除后会自动切到另一家。"
                            } else {
                                "\n\n它当前没有在使用，不会影响正在用的供应商。"
                            }
                        )
                        if (linked) {
                            append("\n\n订阅账号的登录状态不受影响；要退出账号，请在账号卡片点「退出登录」。")
                        }
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteConfirm = false
                    viewModel.deleteProfile(preset.id, onDeleted)
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirm = false }) { Text("取消") }
            },
        )
    }

    // ---------- 备用 Key 对话框（保持原逻辑） ----------
    if (backupDialog) {
        AlertDialog(
            onDismissRequest = { backupDialog = false },
            title = { Text("添加备用 Key") },
            text = {
                Column {
                    Text(
                        text = "主 Key 调用失败时，KAI 会按顺序换用备用 Key。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(Space.s))
                    OutlinedTextField(
                        value = backupInput,
                        onValueChange = { backupInput = it },
                        label = { Text("备用 API Key") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = FieldShape,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = backupInput.isNotBlank(),
                    onClick = {
                        viewModel.addBackupKey(backupInput)
                        backupInput = ""
                        backupDialog = false
                    },
                ) { Text("添加") }
            },
            dismissButton = {
                TextButton(onClick = { backupDialog = false }) { Text("取消") }
            },
        )
    }

    // ---------- 渠道重命名对话框（保持原逻辑） ----------
    renamingChannel?.let { channel ->
        AlertDialog(
            onDismissRequest = { renamingChannel = null },
            title = { Text("给渠道起个名字") },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    singleLine = true,
                    shape = FieldShape,
                    label = { Text("例如：中转站 A / 官方") },
                )
            },
            confirmButton = {
                TextButton(
                    enabled = renameInput.isNotBlank(),
                    onClick = {
                        viewModel.renameChannel(channel.providerId, renameInput)
                        renamingChannel = null
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { renamingChannel = null }) { Text("取消") }
            },
        )
    }

    // ---------- 模型选择弹层 ----------
    if (form.pickerOpen) {
        KaiSheet(onDismiss = viewModel::closePicker) {
            ModelPickerSheet(
                models = form.models,
                recommended = form.recommended,
                current = form.model,
                query = form.pickerQuery,
                onQueryChange = viewModel::updatePickerQuery,
                onPick = viewModel::pickModel,
                selectedModels = form.selectedModels.toSet(),
                onToggleSelected = viewModel::toggleSelectedModel,
                onSelectAll = viewModel::selectAllModels,
                onConfirm = viewModel::closePicker,
            )
        }
    }
}

/** 一条渠道：名称/元信息 + 上移下移 + 启停开关 + 测试/重命名（逻辑全部沿用原实现）。 */
@Composable
private fun ChannelRow(
    channel: ChannelInfo,
    isCurrent: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    testing: Boolean,
    testBlocked: Boolean,
    result: String?,
    onTest: () -> Unit,
    onRename: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.l, vertical = Space.m),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = channel.label,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (isCurrent) {
                        Spacer(Modifier.width(Space.xs))
                        KaiTag(text = "当前")
                    }
                }
                Text(
                    text = buildString {
                        append(channel.model)
                        if (channel.keyCount > 1) append(" · ${channel.keyCount} 把 Key")
                        if (!channel.hasKey) append(" · 未配置 Key")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = onMoveUp,
                enabled = canMoveUp,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowUp,
                    contentDescription = "上移",
                    modifier = Modifier.size(20.dp),
                )
            }
            IconButton(
                onClick = onMoveDown,
                enabled = canMoveDown,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = "下移",
                    modifier = Modifier.size(20.dp),
                )
            }
            Switch(checked = channel.enabled, onCheckedChange = onToggle)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            KaiButton(
                text = if (testing) "测试中…" else "测试",
                onClick = onTest,
                style = KaiButtonStyle.Text,
                enabled = !testBlocked && channel.hasKey,
            )
            KaiButton(
                text = "重命名",
                onClick = onRename,
                style = KaiButtonStyle.Text,
            )
            if (result != null) {
                Spacer(Modifier.width(Space.xs))
                Text(
                    text = result,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (result.startsWith("✓")) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// ============================ 外观 ============================

/** 外观：明暗模式 + 主题色 + AMOLED + 预览卡（全部即改即生效）。 */
@Composable
fun AppearanceScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val form by viewModel.form.collectAsStateWithLifecycle()
    // 用来判断当前是深色还是浅色：决定圆形色块取预设的哪套主色（跟随实际渲染，而不是系统设置）
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val cs = MaterialTheme.colorScheme

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(cs.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        KaiTopBar(title = "外观", onBack = onBack)

        // ---------- 明暗模式 ----------
        KaiSectionHeader(
            title = "明暗模式",
            caption = "跟随系统，或固定使用浅色 / 深色；切换即时生效",
        )
        Box(modifier = Modifier.padding(horizontal = Space.l)) {
            KaiSegmented(
                options = listOf(
                    "system" to "跟随系统",
                    "light" to "浅色",
                    "dark" to "深色",
                ),
                selected = form.themeMode,
                onSelect = viewModel::setThemeMode,
            )
        }

        // ---------- 主题色 ----------
        KaiSectionHeader(
            title = "主题色",
            caption = "默认「靛蓝」是 KAI 品牌色；其余三套只换主色，深浅与对比不变",
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.l),
            verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            ThemePresets.all.forEach { preset ->
                val selected = form.themeId == preset.id
                val swatch = if (isDark) preset.dark.primary else preset.light.primary
                androidx.compose.material3.Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .kaiPressable(onClick = { viewModel.setThemeId(preset.id) }),
                    shape = RoundedCornerShape(Radius.m),
                    color = if (selected) cs.primary.copy(alpha = 0.07f) else cs.surface,
                    border = BorderStroke(
                        1.dp,
                        if (selected) cs.primary else cs.outlineVariant.copy(alpha = 0.8f),
                    ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .padding(horizontal = Space.m, vertical = Space.s),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // 圆形色块（选中态外圈由卡片的 1dp 主色描边表达）
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .background(swatch, CircleShape),
                        )
                        Spacer(Modifier.width(Space.m))
                        Text(
                            text = preset.label,
                            style = MaterialTheme.typography.bodyLarge,
                            color = cs.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        if (selected) {
                            KaiTag(text = "使用中")
                        }
                    }
                }
            }
        }

        // ---------- AMOLED ----------
        KaiSectionHeader(title = "显示")
        KaiSwitchRow(
            title = "AMOLED 纯黑",
            subtitle = "仅深色模式生效；OLED 屏更省电，卡片边界仍清晰",
            checked = form.amoled,
            onCheckedChange = viewModel::setAmoled,
        )

        // ---------- 预览 ----------
        KaiSectionHeader(
            title = "预览",
            caption = "当前配色下一个真实对话片段的样子",
        )
        KaiCard(modifier = Modifier.padding(horizontal = Space.l)) {
            KaiCaption("KAI")
            Spacer(Modifier.height(Space.s))
            // KAI 气泡
            Box(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth(0.9f)
                        .background(cs.surfaceVariant, RoundedCornerShape(Radius.m))
                        .padding(horizontal = Space.m, vertical = Space.s),
                ) {
                    Text(
                        text = "下载目录里有 12 个文件，截图 8 张，其余是安装包。要按类型分到子目录吗？",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurface,
                    )
                }
            }
            Spacer(Modifier.height(Space.s))
            // 用户气泡（右对齐）
            Box(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Text(
                        text = "分一下，安装包单独放",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onPrimaryContainer,
                        modifier = Modifier
                            .background(cs.primaryContainer, RoundedCornerShape(Radius.m))
                            .padding(horizontal = Space.m, vertical = Space.s),
                    )
                }
            }
            Spacer(Modifier.height(Space.m))
            // 状态 pill + 静态按钮示意（不接点击，避免假交互）
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                KaiTag(text = "运行中", color = KaiColors.accentAi)
                PreviewStaticButton(
                    text = "开始整理",
                    background = cs.primary,
                    contentColor = cs.onPrimary,
                )
                PreviewStaticButton(
                    text = "稍后",
                    background = cs.surface,
                    contentColor = cs.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(Space.xxl))
    }
}

/** 预览卡里的静态按钮示意（不能点：这只是配色预览，避免假交互）。 */
@Composable
private fun PreviewStaticButton(
    text: String,
    background: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color,
) {
    androidx.compose.material3.Surface(
        shape = RoundedCornerShape(Radius.m),
        color = background,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = contentColor,
            modifier = Modifier.padding(horizontal = Space.m, vertical = Space.s),
        )
    }
}

// ============================ 数据与同步 ============================

/**
 * 数据与同步：**会员专属**云同步（2026-10-28）。
 *
 * 非会员：顶部锁提示 + 「去开通」+ 所有开关置灰（点击提示开通）、「立即同步」不可点；
 * 会员：维持原有界面与功能。判定用权益快照的 `cloud_sync` 功能点
 * （见 SettingsViewModel/CloudSyncMembershipUi），真正拦截在服务端与 CloudSyncRepository。
 */
@Composable
fun DataSyncScreen(
    onBack: () -> Unit,
    onOpenMembership: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val form by viewModel.form.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(Unit) {
        viewModel.message.collect { snackbarHostState.showSnackbar(it) }
    }
    val lock = CloudSyncMembershipUi.lockView(form.cloudSyncEntitled)
    val anyCategory = form.cloudSyncSkills || form.cloudSyncMcp ||
        form.cloudSyncMemory || form.cloudSyncConversations
    val askMembership: () -> Unit = {
        scope.launch { snackbarHostState.showSnackbar(CloudSyncMembershipUi.LOCK_HINT) }
        Unit
    }
    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState()),
        ) {
            KaiTopBar(title = "数据与同步", onBack = onBack)

            if (lock.locked) {
                CloudSyncLockCard(onOpenMembership = onOpenMembership)
            }

            // ---------- 云同步 ----------
            KaiSectionHeader(
                title = "云同步",
                caption = if (lock.locked) {
                    lock.desc
                } else {
                    "默认关闭，打开后才上传；换手机 / 重装后登录即可恢复"
                },
            )
            CloudSyncSwitchRow(
                title = "自动同步",
                desc = "打开：启动或内容变化时自动上传；关闭：只在点「立即同步」时上传",
                checked = form.cloudSyncAuto,
                enabled = form.cloudSyncEntitled,
                onBlocked = askMembership,
                onChange = { viewModel.setCloudSync("auto", it) },
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Space.l, vertical = Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                KaiButton(
                    text = if (form.cloudBusy) "正在同步…" else "立即同步",
                    onClick = {
                        if (form.cloudSyncEntitled) viewModel.syncCloudNow() else askMembership()
                    },
                    style = KaiButtonStyle.Secondary,
                    enabled = CloudSyncMembershipUi.canStartManualSync(
                        entitled = form.cloudSyncEntitled,
                        anyCategory = anyCategory,
                        busy = form.cloudBusy,
                    ),
                )
                Spacer(Modifier.width(Space.m))
                if (form.cloudStatus.isNotBlank()) {
                    KaiCaption(
                        text = if (form.cloudStatusAt > 0) {
                            SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(form.cloudStatusAt)) +
                                " " + form.cloudStatus
                        } else {
                            form.cloudStatus
                        },
                        modifier = Modifier.weight(1f),
                    )
                } else if (!anyCategory) {
                    KaiCaption(
                        text = "先打开任意一类同步，才能点「立即同步」",
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // ---------- 账号数据 ----------
            KaiSectionHeader(
                title = "账号数据",
                caption = "每类单独开关，关着的一律不动",
            )
            CloudSyncSwitchRow(
                title = "技能",
                desc = "只上传你自己添加的技能；内置技能由官方统一更新，不受影响",
                checked = form.cloudSyncSkills,
                enabled = form.cloudSyncEntitled,
                onBlocked = askMembership,
                onChange = { viewModel.setCloudSync("skills", it) },
            )
            KaiDivider()
            CloudSyncSwitchRow(
                title = "MCP 配置",
                desc = "可能含第三方服务密钥，确认后再开",
                checked = form.cloudSyncMcp,
                enabled = form.cloudSyncEntitled,
                onBlocked = askMembership,
                onChange = { viewModel.setCloudSync("mcp", it) },
            )
            KaiDivider()
            CloudSyncSwitchRow(
                title = "记忆与经验",
                desc = "上传记忆与任务笔记",
                checked = form.cloudSyncMemory,
                enabled = form.cloudSyncEntitled,
                onBlocked = askMembership,
                onChange = { viewModel.setCloudSync("memory", it) },
            )
            KaiDivider()
            CloudSyncSwitchRow(
                title = "对话记录",
                desc = "聊天内容会保存到账号同步空间；换机后可自动恢复",
                checked = form.cloudSyncConversations,
                enabled = form.cloudSyncEntitled,
                onBlocked = askMembership,
                onChange = { viewModel.setCloudSync("conversations", it) },
            )
            if (lock.locked) {
                Spacer(Modifier.height(Space.m))
                KaiBanner(
                    level = KaiBannerLevel.Info,
                    text = "未开通会员不会上传任何数据；开通后自动备份 / 恢复。",
                    modifier = Modifier.padding(horizontal = Space.l),
                )
            }
            Spacer(Modifier.height(Space.xxl))
        }
        SnackbarHost(snackbarHostState, modifier = Modifier.align(Alignment.BottomCenter))
    }
}

/** 非会员时页面顶部的锁提示卡片（纯展示 + 去开通回调）。 */
@Composable
private fun CloudSyncLockCard(onOpenMembership: () -> Unit) {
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
                    text = CloudSyncMembershipUi.LOCK_TITLE,
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = CloudSyncMembershipUi.LOCK_DESC,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(Space.m))
        KaiButton(
            text = CloudSyncMembershipUi.OPEN_MEMBERSHIP,
            onClick = onOpenMembership,
            style = KaiButtonStyle.Primary,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * 云同步开关：会员正常开关；非会员视觉置灰、点整行提示开通
 * （沿用原来的行为：不可开启，但已经开着的类别也不会被偷偷关掉）。
 */
@Composable
private fun CloudSyncSwitchRow(
    title: String,
    desc: String,
    checked: Boolean,
    enabled: Boolean,
    onBlocked: () -> Unit,
    onChange: (Boolean) -> Unit,
) {
    if (enabled) {
        KaiSwitchRow(
            title = title,
            subtitle = desc,
            checked = checked,
            onCheckedChange = onChange,
        )
    } else {
        Box(modifier = Modifier.fillMaxWidth()) {
            KaiSwitchRow(
                title = title,
                subtitle = desc,
                checked = checked,
                onCheckedChange = onChange,
                enabled = false,
            )
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clickable(onClick = onBlocked),
            )
        }
    }
}

// ============================ 帮助与关于 ============================

/** 帮助与关于：只放用户需要知道的东西（不展示签名、崩溃路径等技术信息）。 */
@Composable
fun AboutHelpScreen(
    onBack: () -> Unit,
    onOpenUserAgreement: () -> Unit = {},
    onOpenPrivacyPolicy: () -> Unit = {},
    updateVm: UpdateViewModel = hiltViewModel(),
) {
    var showHelp by remember { mutableStateOf(false) }
    val updateState by updateVm.state.collectAsStateWithLifecycle()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        KaiTopBar(title = "帮助与关于", onBack = onBack)

        KaiSectionHeader(title = "帮助")
        KaiSettingRow(
            title = "使用帮助",
            subtitle = "KAI 能做什么、怎么用",
            onClick = { showHelp = true },
        )
        KaiDivider()
        KaiSettingRow(
            title = "检查更新",
            subtitle = when {
                updateState.checking -> "正在检查…"
                updateState.update != null -> "有新版本 " + (updateState.update?.versionName ?: "")
                updateState.checkedMessage?.isNotBlank() == true -> updateState.checkedMessage
                else -> "当前版本 " + BuildConfig.VERSION_NAME
            },
            onClick = { updateVm.checkManually() },
        )

        KaiSectionHeader(title = "关于")
        KaiSettingRow(
            title = "用户协议",
            subtitle = "使用 KAI 前请先阅读",
            onClick = onOpenUserAgreement,
        )
        KaiDivider()
        KaiSettingRow(
            title = "隐私政策",
            subtitle = "我们收集什么、怎么用、怎么删",
            onClick = onOpenPrivacyPolicy,
        )

        Spacer(Modifier.height(Space.xl))
        KaiCaption(
            text = "KAI · 版本 " + BuildConfig.VERSION_NAME +
                "（" + BuildConfig.VERSION_CODE + "）",
            modifier = Modifier.padding(horizontal = Space.l),
        )
        Spacer(Modifier.height(Space.xxl))
    }
    if (showHelp) {
        HelpDialog(onDismiss = { showHelp = false })
    }
}
