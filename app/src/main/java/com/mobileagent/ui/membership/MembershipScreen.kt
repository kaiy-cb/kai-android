package com.mobileagent.ui.membership

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.ui.components.KaiBanner
import com.mobileagent.ui.components.KaiBannerLevel
import com.mobileagent.ui.components.KaiButton
import com.mobileagent.ui.components.KaiButtonStyle
import com.mobileagent.ui.components.KaiCaption
import com.mobileagent.ui.components.KaiCard
import com.mobileagent.ui.components.KaiColors
import com.mobileagent.ui.components.KaiDivider
import com.mobileagent.ui.components.KaiSectionHeader
import com.mobileagent.ui.components.KaiStatus
import com.mobileagent.ui.components.KaiStatusPill
import com.mobileagent.ui.components.KaiTag
import com.mobileagent.ui.components.KaiTopBar
import com.mobileagent.ui.theme.IconSize
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 会员页（契约 docs/MEMBERSHIP-DESIGN-2026-10-28.md §3）。
 *
 * 2026-11-03 UI 升级（去 AI 味）：
 * - 不再"一摞卡片"：顶部状态 hero（会员/免费模式 + 到期 + 一句说明 + 权益 pill），
 *   中段权益改成 44dp 紧凑行（check + 文案 + hairline），兑换码才用 KaiCard；
 * - 免费模式：用 KaiBanner 说明，**隐藏购买入口**（免费期间不再催开通/续费）；
 * - 价格 / 权益 / 联系客服全部来自云端 [MembershipView]，客户端不写死；
 *   页面只负责展示与跳转，真正的权益判定在服务端与执行侧。
 *
 * 2026-11-14 转化改造（用户 m00510 拍板）：
 * - 先把"到底买到了什么"讲清楚：云端环境 + 云同步两块固定价值；
 * - 购买路径透明化：系统浏览器打开、支付后回来自动刷新、已有卡密去兑换；
 * - 只在展示层调整，不改价格、不改权益门禁。
 */
@Composable
fun MembershipScreen(
    onBack: () -> Unit,
    source: String = "my",
    viewModel: MembershipViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scrollState = rememberScrollState()
    val codeFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    var code by rememberSaveable { mutableStateOf("") }
    // 购买链接未配置/打不开：在按钮下方给行内持久提示（不是一闪而过的 snackbar）。
    var purchaseHint by remember { mutableStateOf<String?>(null) }
    var purchaseHintWarn by remember { mutableStateOf(true) }
    // 是否刚把用户送去外部购买页；回来时要给"正在刷新/已开通"的闭环反馈。
    var purchaseOpened by rememberSaveable { mutableStateOf(false) }
    var purchaseRefreshing by remember { mutableStateOf(false) }

    fun showPurchaseHint(text: String, warn: Boolean) {
        purchaseHint = text
        purchaseHintWarn = warn
    }

    // 进入即刷新（状态/权益以服务端为准，不能只信上次缓存）；
    // 用 ON_RESUME 而不是 LaunchedEffect(Unit)：卡网支付回来/切回前台时也会自动刷一次。
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        if (purchaseOpened) {
            // 从购买页回来：等当前刷新结束后再强制拉一次，避免撞上 loading 被跳过。
            if (!purchaseRefreshing) {
                purchaseRefreshing = true
                showPurchaseHint("已返回 KAI，正在刷新会员状态…", warn = false)
                viewModel.track("purchase_return", source)
                viewModel.refreshAfterPurchase { member ->
                    purchaseOpened = false
                    purchaseRefreshing = false
                    if (member) {
                        showPurchaseHint("会员已开通，感谢支持。", warn = false)
                        viewModel.track("purchase_success", source)
                    } else {
                        showPurchaseHint(
                            "已返回。如果已完成支付但状态还没更新，请稍等片刻；也可以用兑换码开通。",
                            warn = true,
                        )
                        viewModel.track("purchase_return_no_change", source)
                    }
                }
            }
        } else {
            viewModel.refresh()
        }
    }

    // 只上报一次页面进入；来源用于区分「我的 / 云端环境 / 云同步 / 聊天」哪个入口转化。
    LaunchedEffect(Unit) {
        viewModel.track("membership_view", source)
    }

    // 「开通 / 续费」：优先用系统浏览器（用户看得见、可随时接管），失败回退内置浏览器。
    fun openPurchase() {
        val url = state.info?.cardUrl.orEmpty().trim()
        if (url.isEmpty()) {
            viewModel.track("purchase_click", source, mapOf("result" to "no_url"))
            showPurchaseHint(
                if (state.info == null) {
                    "暂时无法获取购买链接，请检查网络后重试"
                } else {
                    "购买链接暂未配置，暂时无法开通；可稍后重试，或用兑换码开通。"
                },
                warn = true,
            )
            return
        }
        viewModel.track("purchase_click", source)
        if (openPurchaseLink(context, url)) {
            purchaseOpened = true
            showPurchaseHint("已打开购买页。支付完成后回到 KAI，会员状态会自动刷新。", warn = false)
            viewModel.track("purchase_open", source)
        } else {
            showPurchaseHint("无法打开购买链接，请检查手机浏览器后重试，或用兑换码开通。", warn = true)
            viewModel.track("purchase_open_failed", source)
        }
    }

    fun goRedeem() {
        viewModel.track("redeem_entry_click", source)
        scope.launch {
            // 兑换区在页面底部；先滚到底，再把焦点给输入框，避免用户自己找。
            scrollState.animateScrollTo(scrollState.maxValue)
            delay(250)
            runCatching { codeFocus.requestFocus() }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            KaiTopBar(
                title = "会员",
                onBack = onBack,
                actions = {
                    IconButton(onClick = { purchaseHint = null; viewModel.refresh() }, enabled = !state.loading) {
                        if (state.loading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(IconSize.s),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "刷新会员状态",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(IconSize.s),
                            )
                        }
                    }
                },
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(scrollState),
            ) {
                Spacer(Modifier.height(Space.m))
                MembershipHero(state)

                state.loadError?.let { message ->
                    Spacer(Modifier.height(Space.m))
                    KaiBanner(
                        level = KaiBannerLevel.Warn,
                        text = message,
                        modifier = Modifier.padding(horizontal = Space.l),
                        action = {
                            KaiButton(
                                text = "重试",
                                onClick = { viewModel.refresh() },
                                style = KaiButtonStyle.Text,
                            )
                        },
                    )
                }

                if (state.isFreeMode) {
                    Spacer(Modifier.height(Space.m))
                    KaiBanner(
                        level = KaiBannerLevel.Info,
                        text = state.info?.freeModeNote?.takeIf { it.isNotBlank() }
                            ?: "免费模式开启中：所有会员功能免费开放，无需开通或续费。",
                        modifier = Modifier.padding(horizontal = Space.l),
                    )
                }

                MembershipValueSection(isFreeMode = state.isFreeMode)
                MembershipBenefits(state.info)

                // 免费模式隐藏购买入口；非免费才给「开通 / 续费」
                if (!state.isFreeMode) {
                    PurchaseSection(
                        isMember = state.isMember,
                        priceNote = state.info?.priceNote.orEmpty(),
                        redeemEnabled = state.info?.redeemEnabled ?: true,
                        onPurchase = { openPurchase() },
                        onGoRedeem = { goRedeem() },
                    )
                    purchaseHint?.let { hint ->
                        Spacer(Modifier.height(Space.s))
                        KaiBanner(
                            level = if (purchaseHintWarn) KaiBannerLevel.Warn else KaiBannerLevel.Info,
                            text = hint,
                            modifier = Modifier.padding(horizontal = Space.l),
                        )
                    }
                }

                RedeemSection(
                    state = state,
                    code = code,
                    onCodeChange = {
                        code = it
                        viewModel.clearRedeemFeedback()
                    },
                    onRedeem = {
                        viewModel.track("redeem_submit", source)
                        viewModel.redeem(code, source)
                    },
                    // 一屏一个主按钮：免费模式/已是会员时兑换是唯一主行动；
                    // 非会员时需要先让「去开通」当主按钮，兑换降为次要。
                    redeemPrimary = state.isFreeMode || state.isMember,
                    focusRequester = codeFocus,
                )

                val contact = state.info?.contact.orEmpty().trim()
                if (contact.isNotEmpty()) {
                    Spacer(Modifier.height(Space.m))
                    KaiCaption(
                        text = "联系客服：$contact",
                        modifier = Modifier.padding(horizontal = Space.l),
                    )
                }
                Spacer(Modifier.height(Space.xxl))
            }
        }
    }
}

/**
 * 顶部状态 hero：会员 / 免费模式 / 未开通 + 到期时间 + 一句说明 + 权益 pill。
 * 不用深色/渐变 hero，靠字阶和留白把状态说清楚（深色模式也是 surface + hairline）。
 */
@Composable
private fun MembershipHero(state: MembershipUiState) {
    val info = state.info
    val benefits = info?.benefits.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
    val title = when {
        state.isFreeMode -> "免费模式"
        state.isMember -> "会员"
        else -> "未开通会员"
    }
    val subtitle = when {
        state.isFreeMode -> "免费模式下会员能力全部开放，无需开通或续费。"
        state.isMember && info != null -> MembershipFormat.expiryLine(info.planExpires)
        state.loading && info == null -> "正在获取会员信息…"
        else -> "开通后可用云端环境与云同步，下面写清了具体能做什么。"
    }
    Surface(
        shape = RoundedCornerShape(Radius.l),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, KaiColors.hairline()),
        modifier = Modifier
            .padding(horizontal = Space.l)
            .fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(Space.l)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
                Spacer(Modifier.width(Space.s))
                when {
                    state.isFreeMode -> KaiStatusPill(
                        status = KaiStatus.Success,
                        text = info?.freeModeLabel ?: "免费模式",
                    )
                    state.isMember -> KaiStatusPill(status = KaiStatus.Success, text = "已开通")
                    state.known -> KaiStatusPill(status = KaiStatus.Off, text = "未开通")
                }
                Spacer(Modifier.weight(1f))
                if (state.loading && info == null) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(IconSize.xs),
                        strokeWidth = 2.dp,
                    )
                }
            }
            Spacer(Modifier.height(Space.s))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (benefits.isNotEmpty() || state.isFreeMode) {
                Spacer(Modifier.height(Space.m))
                Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    if (benefits.isNotEmpty()) {
                        KaiTag(text = "会员专属权益")
                    }
                    if (state.isFreeMode) {
                        KaiTag(text = "全部免费开放", color = KaiColors.success)
                    }
                }
            }
        }
    }
}

/**
 * 固定价值区：不管后台权益文案怎么配，先让用户看懂"会员买到的是哪两件事"。
 * 具体额度不写死（以购买页/权益说明为准），避免和云端配置打架。
 */
@Composable
private fun MembershipValueSection(isFreeMode: Boolean) {
    KaiSectionHeader(
        title = "会员能做什么",
        caption = if (isFreeMode) {
            "免费模式开启中，以下能力全部开放"
        } else {
            "开通后立即可用"
        },
    )
    KaiCard(modifier = Modifier.padding(horizontal = Space.l)) {
        MembershipValueRow(
            title = "云端环境",
            body = "大型项目构建、APK / SO 逆向分析交给云端跑；具体额度以购买页为准。",
        )
        KaiDivider(indent = 44.dp)
        MembershipValueRow(
            title = "云同步",
            body = "聊天记录、技能、MCP 和记忆换机可恢复。",
        )
    }
}

@Composable
private fun MembershipValueRow(title: String, body: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            imageVector = Icons.Default.Check,
            contentDescription = null,
            tint = KaiColors.success,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(IconSize.xs),
        )
        Spacer(Modifier.width(Space.m))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 会员权益：44dp 紧凑行（check + 文案 + hairline），不再是一整张"权益大卡"。
 * 文案全部来自云端配置；配置为空时整块不显示，不臆造权益。
 * 云端环境/云同步已在上方固定价值区讲过，这里只列"更多权益"，避免重复。
 */
@Composable
private fun MembershipBenefits(info: MembershipView?) {
    val benefits = MembershipFormat.extraBenefits(info?.benefits.orEmpty())
    if (benefits.isEmpty()) return
    KaiSectionHeader(title = "更多权益")
    benefits.forEachIndexed { index, line ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .padding(horizontal = Space.l),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.Check,
                contentDescription = null,
                tint = KaiColors.success,
                modifier = Modifier.size(IconSize.xs),
            )
            Spacer(Modifier.width(Space.m))
            Text(
                text = line,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
        if (index != benefits.lastIndex) {
            // 缩进 44dp = 16 左内边距 + 16 图标 + 12 间距，和文案起点对齐
            KaiDivider(indent = 44.dp)
        }
    }
    Text(
        text = "更多会员权益持续更新中",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 44.dp + Space.l, top = Space.s, bottom = Space.s),
    )
}

/**
 * 开通 / 续费：价格说明来自云端；一个按钮走卡网链接。
 * 价格为空时不再显示"当前未配置"（内部状态词），只说"以购买页为准"。
 */
@Composable
private fun PurchaseSection(
    isMember: Boolean,
    priceNote: String,
    redeemEnabled: Boolean,
    onPurchase: () -> Unit,
    onGoRedeem: () -> Unit,
) {
    KaiSectionHeader(
        title = if (isMember) "续费" else "开通会员",
        caption = "云端环境 + 云同步；支付后回到这里会自动刷新。",
    )
    KaiCard(modifier = Modifier.padding(horizontal = Space.l)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (isMember) "续费会员" else "开通会员",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = MembershipFormat.priceLabel(priceNote),
                    style = MaterialTheme.typography.titleMedium,
                    color = if (priceNote.isNotBlank()) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Spacer(Modifier.width(Space.m))
            KaiButton(
                text = if (isMember) "去续费" else "去开通",
                onClick = onPurchase,
                style = if (isMember) KaiButtonStyle.Secondary else KaiButtonStyle.Primary,
            )
        }
        Spacer(Modifier.height(Space.s))
        Text(
            text = "购买页会在系统浏览器打开。支付完成后回到 KAI，会员状态会自动刷新。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (redeemEnabled) {
            Spacer(Modifier.height(Space.xs))
            KaiButton(
                text = "已有兑换码？去兑换",
                onClick = onGoRedeem,
                modifier = Modifier.fillMaxWidth(),
                style = KaiButtonStyle.Text,
            )
        }
    }
}

/** 兑换码（KaiCard：输入框 + 主按钮）；成功/失败都就地展示可读文案，不弹原始错误码。 */
@Composable
private fun RedeemSection(
    state: MembershipUiState,
    code: String,
    onCodeChange: (String) -> Unit,
    onRedeem: () -> Unit,
    redeemPrimary: Boolean,
    focusRequester: FocusRequester,
) {
    KaiSectionHeader(title = "兑换码")
    KaiCard(modifier = Modifier.padding(horizontal = Space.l)) {
        if (!(state.info?.redeemEnabled ?: true)) {
            Text(
                text = "兑换功能暂未开放。",
                style = MaterialTheme.typography.bodySmall,
                color = KaiColors.warning,
            )
            return@KaiCard
        }
        Text(
            text = "输入兑换码可开通或延长会员时长。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Space.m))
        OutlinedTextField(
            value = code,
            onValueChange = onCodeChange,
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester),
            label = { Text("兑换码") },
            placeholder = { Text("KA-XXXX-XXXX-XXXX") },
            singleLine = true,
            enabled = !state.redeeming,
            shape = RoundedCornerShape(Radius.m),
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Characters,
            ),
        )
        Spacer(Modifier.height(Space.m))
        KaiButton(
            text = if (state.redeeming) "兑换中…" else "立即兑换",
            onClick = onRedeem,
            modifier = Modifier.fillMaxWidth(),
            style = if (redeemPrimary) KaiButtonStyle.Primary else KaiButtonStyle.Secondary,
            enabled = code.isNotBlank() && !state.redeeming,
        )
        state.redeemFeedback?.let { feedback ->
            Spacer(Modifier.height(Space.s))
            Text(
                text = feedback,
                style = MaterialTheme.typography.bodySmall,
                color = if (state.redeemSucceeded) KaiColors.success else KaiColors.danger,
            )
        }
    }
}

/**
 * 打开卡网链接：只接受 http/https；**优先系统浏览器**，失败再回退内置浏览器。
 *
 * 为什么优先系统浏览器（2026-10-28 真机验证）：支付/卡网页面在系统浏览器里兼容性更好
 * （系统 DNS、Cookie、支付 App 唤起都走系统实现）；内置浏览器只作兜底。
 * 注：2026-10-28 已删除网页风控（GuardedDNS 透传），内置浏览器不再因 DNS/私网被拦。
 *
 * @return false = 没打开（页面负责提示用户）。
 */
private fun openPurchaseLink(context: Context, rawUrl: String): Boolean {
    val url = rawUrl.trim()
    if (url.isEmpty()) return false
    if (!url.startsWith("http://", ignoreCase = true) &&
        !url.startsWith("https://", ignoreCase = true)
    ) {
        return false
    }
    // 1) 系统浏览器（系统 DNS/代理，支付页兼容最好）
    val external = runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.isSuccess
    if (external) return true
    // 2) 回退：内置浏览器
    return runCatching {
        context.startActivity(
            Intent(context, com.mobileagent.browser.BrowserActivity::class.java)
                .putExtra(com.mobileagent.browser.BrowserActivity.EXTRA_URL, url)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.isSuccess
}
