package com.mobileagent.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.ui.components.KaiCaption
import com.mobileagent.ui.components.KaiDivider
import com.mobileagent.ui.components.KaiSectionHeader
import com.mobileagent.ui.components.KaiSettingRow
import com.mobileagent.ui.components.KaiTopBar
import com.mobileagent.ui.theme.Space

/**
 * 子代理（专家模式）设置：数量上限 + 单个子代理的上下文预算。
 *
 * 2026-11-03 UI 升级：从"整块居中的大卡片 + 数字输入框"改成普通设置页的
 * 「行 + 右侧值 + 减/加」紧凑结构；只改布局与文案，setter 逻辑不变。
 */
@Composable
fun SubagentSettingsScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val maxTasks by viewModel.subagentMaxTasks.collectAsStateWithLifecycle()
    val contextTokens by viewModel.subagentContextTokens.collectAsStateWithLifecycle()

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        KaiTopBar(title = "子代理", onBack = onBack)

        KaiSectionHeader(
            title = "并发与预算",
            caption = "AI 按任务自己决定派几个；同时最多 3 个并行，超出的排队。",
        )

        KaiSettingRow(
            title = "子代理数量上限",
            subtitle = "单个任务最多派几个（1–12）",
            showChevron = false,
            trailing = {
                NumberStepper(
                    value = maxTasks,
                    min = 1,
                    max = 12,
                    step = 1,
                    onChange = { n -> viewModel.setSubagentMaxTasks(n.coerceIn(1, 12)) },
                )
            },
        )
        KaiDivider()

        KaiSettingRow(
            title = "单个子代理上下文上限",
            subtitle = "0 = 不限；超出后压缩早期过程",
            showChevron = false,
            trailing = {
                NumberStepper(
                    value = contextTokens / 1000,
                    min = 0,
                    max = 1000,
                    step = 2,
                    suffix = "k",
                    onChange = { k -> viewModel.setSubagentContextTokens(k.coerceIn(0, 1000) * 1000) },
                )
            },
        )

        Spacer(Modifier.height(Space.xl))
        KaiCaption(
            text = "当前：最多 $maxTasks 个子代理 · 每个 " +
                (if (contextTokens == 0) "不限制上下文" else "${contextTokens / 1000}k tokens"),
            modifier = Modifier.padding(horizontal = Space.l),
        )
        Spacer(Modifier.height(Space.xxl))
    }
}

/**
 * 数字步进器：-  值  +，每个按钮触控 48dp；到边界时按钮自动置灰。
 * 每次点击只调外部的 setter（和旧输入框完全同一套逻辑）。
 */
@Composable
private fun NumberStepper(
    value: Int,
    min: Int,
    max: Int,
    step: Int,
    onChange: (Int) -> Unit,
    suffix: String = "",
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(
            onClick = { onChange(value - step) },
            enabled = value > min,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = Icons.Default.Remove,
                contentDescription = "减少",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
        Text(
            text = "$value$suffix",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(min = 44.dp),
        )
        IconButton(
            onClick = { onChange(value + step) },
            enabled = value < max,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = Icons.Default.Add,
                contentDescription = "增加",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
