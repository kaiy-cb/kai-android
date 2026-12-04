package com.mobileagent.ui.linux

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.execution.LinuxEnvInstaller
import com.mobileagent.execution.LinuxEnvSources

/**
 * 「Linux 终端环境」面板：设置页与开箱向导共用。
 *
 * 用户口径（原话）：不进安装包；在引导/设置里**自己下载**；**必须下载成功才能用**；
 * 所以这里的状态机要一目了然——未装（给下载钮）、下载中（进度+来源）、解压中、已装（可重装/删除）、失败（原因+重试）。
 */
@Composable
fun LinuxEnvPanel(
    modifier: Modifier = Modifier,
    viewModel: LinuxEnvViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LinuxEnvPanelContent(
        state = state,
        onInstall = viewModel::install,
        onRemove = viewModel::remove,
        modifier = modifier,
    )
}

/** 纯展示版本（state + 回调）——开箱向导里复用同一套渲染。 */
@Composable
fun LinuxEnvPanelContent(
    state: LinuxEnvInstaller.State,
    onInstall: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Linux 终端环境（Ubuntu）", style = MaterialTheme.typography.titleSmall)
            when (state) {
                is LinuxEnvInstaller.State.NotInstalled -> {
                    Text(
                        "给 KAI 一套自带的 Ubuntu：Python、pip、编译器、Git 这类工具可直接使用" +
                            "（首次使用会自动装好 Python）。下载 ${LinuxEnvSources.DISPLAY_SIZE}，装好后不依赖任何外部应用。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = onInstall) {
                        Text("下载并安装（${LinuxEnvSources.DISPLAY_SIZE}）")
                    }
                }

                is LinuxEnvInstaller.State.Downloading -> {
                    val pct = if (state.total > 0) (state.received * 100 / state.total) else 0
                    LinearProgressIndicator(
                        progress = {
                            if (state.total > 0) (state.received.toFloat() / state.total).coerceIn(0f, 1f) else 0f
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "正在下载 ${state.label}：${mb(state.received)} / ${mb(state.total)}（$pct%）· 来源 ${state.source}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                is LinuxEnvInstaller.State.Extracting -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("正在解压安装…（约 100MB，需要十几秒）", style = MaterialTheme.typography.bodySmall)
                    }
                }

                is LinuxEnvInstaller.State.Preparing -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("正在准备常用工具（Python）…", style = MaterialTheme.typography.bodySmall)
                    }
                }

                is LinuxEnvInstaller.State.Ready -> {
                    Text(
                        "已安装 ✓　KAI 可以直接用它跑 Python、装软件包、做开发任务。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        OutlinedButton(onClick = onInstall) { Text("重新安装") }
                        TextButton(onClick = onRemove) {
                            Text("删除（释放空间）", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }

                is LinuxEnvInstaller.State.Failed -> {
                    Text(
                        "安装失败：${state.message}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Button(onClick = onInstall) { Text("重试") }
                }
            }
        }
    }
}

private fun mb(bytes: Long): String {
    val m = bytes / 1024.0 / 1024.0
    return if (m >= 10) String.format("%.0f MB", m) else String.format("%.1f MB", m)
}
