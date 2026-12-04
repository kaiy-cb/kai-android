package com.mobileagent.ui.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Accessibility
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.execution.LinuxEnvInstaller
import com.mobileagent.ui.components.KaiBanner
import com.mobileagent.ui.components.KaiBannerLevel
import com.mobileagent.ui.components.KaiButton
import com.mobileagent.ui.components.KaiButtonStyle
import com.mobileagent.ui.components.KaiCaption
import com.mobileagent.ui.components.KaiCard
import com.mobileagent.ui.components.KaiDivider
import com.mobileagent.ui.components.KaiIconTile
import com.mobileagent.ui.components.KaiSectionHeader
import com.mobileagent.ui.components.KaiStatus
import com.mobileagent.ui.components.KaiStatusPill
import com.mobileagent.ui.components.KaiSwitchRow
import com.mobileagent.ui.components.KaiTopBar
import com.mobileagent.ui.settings.SettingsViewModel
import com.mobileagent.ui.theme.IconSize
import com.mobileagent.ui.theme.Space

/**
 * 工具与终端环境页：执行通道诊断 + 内置 Linux 环境安装/删除 + 工具目录位置。
 * 只读为主；唯一会改磁盘的是 Linux 环境（用户明确点按钮才动）。
 *
 * 视觉：三组——通道卡（icon + 名称 + 可用状态胶囊）、可选开关行、Linux/工具卡；
 * 不再堆大段解释，风险提示只留一句。
 */
@Composable
fun ToolEnvScreen(
    onBack: () -> Unit,
    viewModel: ToolEnvViewModel = hiltViewModel(),
) {
    val env by viewModel.env.collectAsStateWithLifecycle()
    val linux by viewModel.linuxState.collectAsStateWithLifecycle()
    // 预览与验收位置（2026-10-30 用户要求做成设置，而不是提示词）
    val settingsVm: SettingsViewModel = hiltViewModel()
    val form by settingsVm.form.collectAsStateWithLifecycle()
    var confirmRemove by remember { mutableStateOf(false) }
    val busy = ToolEnvFormat.linuxBusy(linux)

    Column(modifier = Modifier.fillMaxSize()) {
        KaiTopBar(title = "工具与终端环境", onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
        ) {
            // ---------- 手机操作通道 ----------
            KaiSectionHeader(title = "手机操作通道", caption = "任意一条可用就行，不需要全开")
            Column(modifier = Modifier.padding(horizontal = Space.l)) {
                KaiCard {
                    ChannelRow(icon = Icons.Default.Accessibility, label = "无障碍服务", available = env.a11y)
                    KaiDivider(indent = 0.dp)
                    ChannelRow(icon = Icons.Default.Shield, label = "root（su）", available = env.root)
                    KaiDivider(indent = 0.dp)
                    ChannelRow(icon = Icons.Default.Lock, label = "Shizuku 授权", available = env.shizuku)
                    KaiDivider(indent = 0.dp)
                    ChannelRow(icon = Icons.Default.Smartphone, label = "界面操作通道", available = env.uiChannel)
                }
                Spacer(Modifier.height(Space.s))
                KaiCaption("哪个不可用，去「我的 → 权限设置」里对应开启即可。")
            }

            // ---------- 预览与验收位置（可选功能） ----------
            KaiSectionHeader(title = "预览与验收位置", caption = "可选功能，默认关闭")
            KaiBanner(
                level = KaiBannerLevel.Warn,
                text = "这两个功能还不稳定，默认关闭；需要时再打开。",
                modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s),
            )
            KaiSwitchRow(
                title = "网页在聊天里预览",
                checked = form.inlineBrowserPreview,
                onCheckedChange = settingsVm::updateInlineBrowserPreview,
                subtitle = "开：网页实时显示在聊天流里，需要时点「全屏」；关：直接打开全屏浏览器。",
                icon = Icons.Default.Language,
            )
            KaiDivider(indent = Space.l)
            KaiSwitchRow(
                title = "App / 游戏在后台虚拟屏验收",
                checked = form.backgroundAppVerify,
                onCheckedChange = settingsVm::updateBackgroundAppVerify,
                subtitle = "开：在后台虚拟屏里启动、截图、验收，聊天不被打断（需 root 或 Shizuku）；关：前台启动。",
                icon = Icons.Default.Android,
            )

            // ---------- Linux 终端环境 ----------
            KaiSectionHeader(title = "Linux 终端环境（可选）", caption = "需要命令行的任务才用，不装也能用基础功能")
            Column(
                modifier = Modifier.padding(horizontal = Space.l),
                verticalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                KaiCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        KaiIconTile(icon = Icons.Default.Terminal, size = 36.dp)
                        Spacer(Modifier.width(Space.m))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = ToolEnvFormat.linuxLabel(linux),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(
                                text = "按需下载（约 30MB），Python、Git、编译器随取随用。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(Space.s))
                        KaiStatusPill(status = linuxStatus(linux), text = linuxPillText(linux))
                    }
                    val progress = ToolEnvFormat.linuxProgress(linux)
                    if (linux is LinuxEnvInstaller.State.Downloading) {
                        Spacer(Modifier.height(Space.s))
                        if (progress != null) {
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                    Spacer(Modifier.height(Space.m))
                    val installed = linux is LinuxEnvInstaller.State.Ready
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        KaiButton(
                            text = if (installed) "重新安装" else "下载并安装",
                            onClick = viewModel::installLinux,
                            enabled = !busy,
                            style = KaiButtonStyle.Secondary,
                        )
                        if (installed) {
                            Spacer(Modifier.width(Space.s))
                            TextButton(onClick = { confirmRemove = true }, enabled = !busy) {
                                Text("删除环境", color = MaterialTheme.colorScheme.error)
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = viewModel::refresh) {
                            Text("刷新", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (linux is LinuxEnvInstaller.State.Failed) {
                        Spacer(Modifier.height(Space.s))
                        KaiBanner(
                            level = KaiBannerLevel.Danger,
                            text = "安装失败多半是网络；点「下载并安装」重试即可。",
                        )
                    }
                }
            }

            // ---------- 已安装的工具 ----------
            KaiSectionHeader(title = "已安装的工具", caption = "任务里装过的命令行工具会放在这里")
            Column(modifier = Modifier.padding(horizontal = Space.l)) {
                KaiCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        KaiIconTile(icon = Icons.Default.Build, size = 36.dp)
                        Spacer(Modifier.width(Space.m))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = ToolEnvFormat.filesLabel(env.toolFiles),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(
                                text = "下次任务里可以直接用，不用再装一遍。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(Space.xxl))
        }
    }

    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("删除 Linux 环境？") },
            text = { Text("会删除已下载的 Linux 环境（约 30MB），不影响会话与设置；下次用终端工具时需要重新下载。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemove = false
                    viewModel.removeLinux()
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = false }) { Text("取消") }
            },
        )
    }
}

/** 通道行：左 icon + 名称 + 右侧状态胶囊（可用 / 不可用）。 */
@Composable
private fun ChannelRow(icon: ImageVector, label: String, available: Boolean?) {
    Row(
        modifier = Modifier.fillMaxWidth().height(48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(IconSize.s),
        )
        Spacer(Modifier.width(Space.m))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
        )
        KaiStatusPill(
            status = if (available == true) KaiStatus.Success else KaiStatus.Off,
            text = ToolEnvFormat.channelLabel(available),
        )
    }
}

private fun linuxStatus(state: LinuxEnvInstaller.State): KaiStatus = when (state) {
    is LinuxEnvInstaller.State.Ready -> KaiStatus.Success
    is LinuxEnvInstaller.State.Failed -> KaiStatus.Failed
    is LinuxEnvInstaller.State.Downloading -> KaiStatus.Running
    is LinuxEnvInstaller.State.Extracting -> KaiStatus.Running
    is LinuxEnvInstaller.State.Preparing -> KaiStatus.Running
    is LinuxEnvInstaller.State.NotInstalled -> KaiStatus.Off
}

private fun linuxPillText(state: LinuxEnvInstaller.State): String = when (state) {
    is LinuxEnvInstaller.State.Ready -> "已安装"
    is LinuxEnvInstaller.State.Failed -> "安装失败"
    is LinuxEnvInstaller.State.Downloading -> "下载中"
    is LinuxEnvInstaller.State.Extracting -> "解压中"
    is LinuxEnvInstaller.State.Preparing -> "准备中"
    is LinuxEnvInstaller.State.NotInstalled -> "未安装"
}
