package com.mobileagent.ui.my

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Logout
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.ui.components.KaiCaption
import com.mobileagent.ui.components.KaiColors
import com.mobileagent.ui.components.KaiDivider
import com.mobileagent.ui.components.KaiSectionHeader
import com.mobileagent.ui.components.KaiSettingRow
import com.mobileagent.ui.components.KaiTopBar
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space

/**
 * 「账号」独立页（2026-11-03 UI 升级 v2）：资料卡 + 我的云数据 / 隐私与协议 / 账号 三组。
 *
 * 真机问题与改法：
 * - 资料卡保留用户自己的背景图，但压到 ≈130dp（默认字号）：头像 52 + 昵称/登录方式/一句话简介
 *   （各 1 行）+ 三个文字型次级按钮；不再是 238dp 的居中封面（社交 App 观感）；
 * - 删除开发向的「日志上传」整行（用户明确不要；上报仍在后台进行，无需用户操作）；
 * - 云同步行按 [AccountScreenState.syncEnabled] 真实值显示（开启 = 「云同步已开启」+ 最近同步，
 *   未开启 = 「未开启 · 开启后可换机恢复」），不再写死"未开启"；
 * - 商业化清理：页面不出现市场/打包术语、测试版字样、文件上传说明或开发向文案；
 * - 退出登录 / 退出所有设备：红色文字 + 二次确认，放「账号」组末尾；版本号底部居中显示。
 *
 * 本文件是**纯展示 + 回调**，不依赖 ViewModel/Hilt；数据和动作由接线层传入。
 * 账号页只放身份/安全/数据/隐私相关项，不放任何模型配置。
 */
data class AccountScreenState(
    val email: String = "",
    /** 本地缓存的头像/背景名片（来自 ProfileViewModel；null = 未设置）。 */
    val avatar: ImageBitmap? = null,
    val background: ImageBitmap? = null,
    val displayName: String = "",
    val bio: String = "",
    val uploadingProfileImage: Boolean = false,
    val savingProfile: Boolean = false,
    val profileError: String? = null,
    val loginHint: String = "邮箱登录",
    val registeredHint: String? = null,
    /** 云同步总开关（由接线层传真实值；false = 未开启）。 */
    val syncEnabled: Boolean = false,
    /** 最近同步时间/结果（可选；开启时拼在「云同步已开启」后面）。 */
    val syncHint: String? = null,
    val cloudDataSummary: String? = null,
    /** 套餐展示名（当前账号页不展示价格/套餐；预留给后续订阅页，避免出现内部术语）。 */
    val planName: String = "标准版",
    val versionName: String = "",
)

@Composable
fun AccountScreen(
    state: AccountScreenState,
    onBack: () -> Unit,
    onChangePassword: () -> Unit,
    onSyncNow: () -> Unit,
    onOpenCloudData: () -> Unit,
    onOpenBilling: () -> Unit,
    /** 保留参数（AppNav 仍在传）；「日志上传」行已按用户要求删除，不再使用此回调。 */
    onOpenPrivacy: () -> Unit,
    onOpenAgreements: () -> Unit,
    onOpenPrivacyPolicy: () -> Unit,
    onPickAvatar: () -> Unit = {},
    onPickBackground: () -> Unit = {},
    onSaveProfile: (String, String) -> Unit = { _, _ -> },
    onLogout: () -> Unit,
    onLogoutAll: () -> Unit,
    onDeleteAccount: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var confirmLogout by remember { mutableStateOf(false) }
    var confirmLogoutAll by remember { mutableStateOf(false) }
    // 云同步行：状态与最近同步都来自 state（真实值由接线层传入），不再默认写死"未开启"
    val syncSubtitle = if (state.syncEnabled) {
        buildString {
            append("云同步已开启")
            state.syncHint?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
        }
    } else {
        "未开启 · 开启后可换机恢复"
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        KaiTopBar(title = "账号", onBack = onBack)
        Spacer(Modifier.height(Space.m))

        ProfileCard(
            email = state.email,
            loginHint = state.loginHint,
            registeredHint = state.registeredHint,
            avatar = state.avatar,
            background = state.background,
            displayName = state.displayName,
            bio = state.bio,
            uploading = state.uploadingProfileImage,
            saving = state.savingProfile,
            error = state.profileError,
            onPickAvatar = onPickAvatar,
            onPickBackground = onPickBackground,
            onSaveProfile = onSaveProfile,
        )

        KaiSectionHeader(title = "我的云数据")
        KaiSettingRow(
            title = "数据与同步",
            subtitle = syncSubtitle,
            icon = Icons.Default.CloudSync,
            onClick = onOpenCloudData,
        )

        KaiSectionHeader(title = "隐私与协议")
        KaiSettingRow(
            title = "用户协议",
            icon = Icons.Default.Description,
            onClick = onOpenAgreements,
        )
        KaiDivider(indent = 48.dp)
        KaiSettingRow(
            title = "隐私政策",
            icon = Icons.Default.Lock,
            onClick = onOpenPrivacyPolicy,
        )

        KaiSectionHeader(title = "账号")
        KaiSettingRow(
            title = "修改密码",
            subtitle = "旧密码验证通过后生效",
            icon = Icons.Default.Key,
            onClick = onChangePassword,
        )
        KaiDivider(indent = 48.dp)
        // 退出登录不删数据，但仍是"离开当前账号"的动作：红色文字 + 二次确认，放组末尾
        KaiSettingRow(
            title = "退出登录",
            subtitle = "只退出这台手机，对话和配置都会保留",
            icon = Icons.Default.Logout,
            danger = true,
            showChevron = false,
            onClick = { confirmLogout = true },
        )
        KaiDivider(indent = 48.dp)
        // 账号被盗/多设备共用时用这个：服务端轮换 tokenKey，所有设备立即掉线
        KaiSettingRow(
            title = "退出所有设备",
            subtitle = "所有已登录设备立即失效，需要重新登录",
            icon = Icons.Default.PhoneAndroid,
            danger = true,
            showChevron = false,
            onClick = { confirmLogoutAll = true },
        )

        Spacer(Modifier.height(Space.xl))
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            KaiCaption(text = if (state.versionName.isNotBlank()) "KAI v${state.versionName}" else "KAI")
        }
        Spacer(Modifier.height(Space.xxl))
    }

    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text("退出登录") },
            text = { Text("只退出这台手机，对话、配置与历史数据都会保留。重新登录即可继续。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmLogout = false
                    onLogout()
                }) {
                    Text("退出登录", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmLogout = false }) { Text("取消") }
            },
        )
    }

    if (confirmLogoutAll) {
        AlertDialog(
            onDismissRequest = { confirmLogoutAll = false },
            title = { Text("退出所有设备") },
            text = { Text("所有已登录设备会立即失效，需要重新登录。已有数据不会被删除。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmLogoutAll = false
                    onLogoutAll()
                }) {
                    Text("全部退出", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmLogoutAll = false }) { Text("取消") }
            },
        )
    }
}

/**
 * 资料卡：背景图（用户自己设置，可选）+ 头像 52 + 昵称 / 登录方式 / 简介（各 1 行）+ 三个文字型次级按钮。
 *
 * 有背景图时铺 40% 深色 scrim 保证白字可读；没图用 surface + hairline。
 * 高度随内容但默认字号下 ≈130dp（不再 238dp 封面 / 170dp 压迫感），
 * 不写死 maxHeight：系统大字号下允许随内容变高，避免把文字裁掉。
 */
@Composable
private fun ProfileCard(
    email: String,
    loginHint: String,
    registeredHint: String?,
    avatar: ImageBitmap?,
    background: ImageBitmap?,
    displayName: String,
    bio: String,
    uploading: Boolean,
    saving: Boolean,
    error: String?,
    onPickAvatar: () -> Unit,
    onPickBackground: () -> Unit,
    onSaveProfile: (String, String) -> Unit,
) {
    var editing by remember { mutableStateOf(false) }
    val hasImage = background != null
    val titleColor = if (hasImage) Color.White else MaterialTheme.colorScheme.onSurface
    val metaColor = if (hasImage) {
        Color.White.copy(alpha = 0.85f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val actionColor = if (hasImage) Color.White else MaterialTheme.colorScheme.primary
    val name = displayName.ifBlank { email }.ifBlank { "未登录" }
    val fallback = name.firstOrNull()?.uppercaseChar()?.toString() ?: "K"
    val hintLine = buildList {
        if (displayName.isNotBlank() && email.isNotBlank()) add(email)
        if (loginHint.isNotBlank()) add(loginHint)
        registeredHint?.takeIf { it.isNotBlank() }?.let { add(it) }
    }.joinToString(" · ")

    Surface(
        shape = RoundedCornerShape(Radius.l),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, KaiColors.hairline()),
        modifier = Modifier
            .padding(horizontal = Space.l)
            .fillMaxWidth(),
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            if (background != null) {
                Image(
                    bitmap = background,
                    contentDescription = "背景名片",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                )
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(Color.Black.copy(alpha = 0.40f)),
                )
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Space.l, vertical = Space.m),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ProfileAvatar(
                        avatar = avatar,
                        fallbackText = fallback,
                        size = 52.dp,
                        borderWidth = 2.dp,
                    )
                    Spacer(Modifier.width(Space.m))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = name,
                            style = MaterialTheme.typography.titleSmall,
                            color = titleColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (hintLine.isNotBlank()) {
                            Text(
                                text = hintLine,
                                style = MaterialTheme.typography.labelMedium,
                                color = metaColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        // 简介只占 1 行：资料卡不再是"封面"，压到 ≈130dp
                        if (bio.isNotBlank()) {
                            Text(
                                text = bio,
                                style = MaterialTheme.typography.bodySmall,
                                color = metaColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (!error.isNullOrBlank()) {
                    Spacer(Modifier.height(Space.xs))
                    Text(
                        text = error,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (hasImage) Color.White else MaterialTheme.colorScheme.error,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(Space.xs))
                // 三个操作都是文字型次级按钮（不放大按钮、不并排卡片）
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onPickAvatar) {
                        Text(
                            text = "更换头像",
                            style = MaterialTheme.typography.labelLarge,
                            color = actionColor,
                        )
                    }
                    TextButton(onClick = onPickBackground) {
                        Text(
                            text = "更换背景",
                            style = MaterialTheme.typography.labelLarge,
                            color = actionColor,
                        )
                    }
                    TextButton(onClick = { editing = true }) {
                        Text(
                            text = "编辑资料",
                            style = MaterialTheme.typography.labelLarge,
                            color = actionColor,
                        )
                    }
                    if (uploading || saving) {
                        Spacer(Modifier.width(Space.s))
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = actionColor,
                        )
                    }
                }
            }
        }
    }

    if (editing) {
        var nameInput by remember { mutableStateOf(displayName) }
        var bioInput by remember { mutableStateOf(bio) }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text("编辑资料") },
            text = {
                Column {
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { if (it.length <= 20) nameInput = it },
                        label = { Text("昵称（最多 20 字）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(Space.m))
                    OutlinedTextField(
                        value = bioInput,
                        onValueChange = { if (it.length <= 60) bioInput = it },
                        label = { Text("简介（最多 60 字）") },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onSaveProfile(nameInput, bioInput)
                    editing = false
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { editing = false }) { Text("取消") }
            },
        )
    }
}
