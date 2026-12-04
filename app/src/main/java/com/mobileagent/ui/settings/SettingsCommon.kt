@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.mobileagent.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.llm.ModelHeuristics
import com.mobileagent.llm.ProviderProtocol
import com.mobileagent.llm.ProviderRegistry
import com.mobileagent.ui.components.KaiButton
import com.mobileagent.ui.components.KaiButtonStyle
import com.mobileagent.ui.components.KaiCaption
import com.mobileagent.ui.components.KaiChip
import com.mobileagent.ui.components.KaiDivider
import com.mobileagent.ui.components.KaiTag
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space

/**
 * 设置相关页面的公共控件（从旧 `SettingsScreen.kt` 搬出）。
 *
 * 为什么单独一个文件：旧设置长页已经下线删除，但「开箱向导」和新的设置子页
 * （模型服务商页、默认模型页等）还在复用这几个控件。把它们留在这里，
 * 避免为了一个下拉框再把 1500 行旧页面保留下来。
 *
 * 2026-11-03 UI 升级：视觉统一到新设计系统（行式结构、hairline、KaiTag/KaiChip），
 * **公开函数签名一律不变**（`SetupFlowScreen` 等页面还在调用）。
 */

/** 模型选择弹层：搜索 + 列表 + 勾选（勾选只在 `selectionMode` 下出现）。 */
@Composable
fun ModelPickerSheet(
    models: List<com.mobileagent.llm.ModelInfo>,
    recommended: String?,
    current: String,
    query: String,
    onQueryChange: (String) -> Unit,
    onPick: (String) -> Unit,
    /**
     * 勾选筛选（传入非 null 时显示复选框）：只把勾选的模型展示在聊天模型面板。
     * 空集合 = 全部显示（兼容从未勾选过的用户）。
     */
    selectedModels: Set<String>? = null,
    onToggleSelected: ((String) -> Unit)? = null,
    onSelectAll: (() -> Unit)? = null,
    onConfirm: (() -> Unit)? = null,
) {
    val selectionMode = onToggleSelected != null
    val filtered = if (query.isBlank()) {
        models
    } else {
        models.filter { it.id.contains(query, ignoreCase = true) }
    }
    val checkedCount = if (selectedModels.isNullOrEmpty()) models.size else selectedModels.size
    Column(modifier = Modifier.fillMaxWidth().height(560.dp)) {
        // ---------- 标题 + 搜索 ----------
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = Space.l)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (selectionMode) "选择要显示的模型" else "选择模型",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                if (recommended != null) {
                    KaiTag(text = "推荐 " + recommended, color = MaterialTheme.colorScheme.tertiary)
                }
                if (selectionMode && onSelectAll != null) {
                    KaiButton(
                        text = "全选",
                        onClick = onSelectAll,
                        style = KaiButtonStyle.Text,
                    )
                }
            }
            if (selectionMode) {
                KaiCaption(
                    text = "点名称 = 设为当前模型；勾选 = 是否显示在聊天页的模型面板（都不勾 = 全部显示）。",
                    modifier = Modifier.padding(bottom = Space.s),
                )
            }
            KaiCaption(
                // 2026-11-18 信息收敛（R12）：不讲"渠道接口返回"的实现口径，只说用户可感知的事实。
                text = "上下文大小按模型实际支持的来，超出会自动压缩，不用管。",
                modifier = Modifier.padding(bottom = Space.s),
            )
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                label = { Text("搜索模型") },
                singleLine = true,
                shape = RoundedCornerShape(Radius.m),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(Space.s))
        }
        // ---------- 列表 ----------
        LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f)) {
            items(filtered, key = { it.id }) { model ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .clickable { onPick(model.id) }
                        .padding(horizontal = Space.l, vertical = Space.s),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (selectionMode) {
                        val checked = selectedModels.isNullOrEmpty() || model.id in selectedModels
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { onToggleSelected?.invoke(model.id) },
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = model.id,
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val extras = buildList {
                            model.displayName?.let { add(it) }
                            model.contextWindow?.let { add("上下文 " + com.mobileagent.util.TokenText.format(it)) }
                            if (model.nonChat) add("非对话模型")
                            if (ModelHeuristics.isChatModel(model.id).not()) add("不适合对话")
                        }
                        if (extras.isNotEmpty()) {
                            Text(
                                text = extras.joinToString(" · "),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (model.id == recommended) {
                        Spacer(Modifier.width(Space.xs))
                        KaiTag(text = "最新", color = MaterialTheme.colorScheme.tertiary)
                    }
                    if (model.id == current) {
                        Spacer(Modifier.width(Space.xs))
                        KaiTag(text = "当前")
                    }
                }
                KaiDivider(indent = Space.l)
            }
        }
        // ---------- 底部（仅勾选模式需要确认） ----------
        if (selectionMode) {
            KaiDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Space.l, vertical = Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                KaiCaption(
                    text = "共 ${models.size} 个 · 已勾选 $checkedCount",
                    modifier = Modifier.weight(1f),
                )
                KaiButton(
                    text = "取消",
                    onClick = { onConfirm?.invoke() },
                    style = KaiButtonStyle.Secondary,
                )
                Spacer(Modifier.width(Space.s))
                KaiButton(
                    text = "确定（$checkedCount）",
                    onClick = { onConfirm?.invoke() },
                    style = KaiButtonStyle.Primary,
                )
            }
        }
    }
}

/** 小标签（保留旧签名，内部改走新组件）。 */
@Composable
fun Badge(text: String) {
    KaiTag(text = text)
}

/**
 * 供应商选择行（设置页与开箱向导共用）。
 *
 * 2026-11-03 用户反馈：整宽描边大按钮太"AI 味"；改成普通设置页的 56dp 选择行，
 * 选中项右侧打勾，列表项只显示供应商名。
 */
@Composable
fun ProviderDropdown(
    current: String,
    entries: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
    onAddCustom: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    // 兜底：entries 还没加载出来时，至少显示当前供应商的名字
    val currentLabel = entries.firstOrNull { it.first == current }?.second
        ?: ProviderRegistry.byId(current).label
    Box {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(Radius.m),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable { expanded = true }
                    .padding(horizontal = Space.l),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = currentLabel,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    imageVector = Icons.Default.ArrowDropDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            entries.forEach { (id, label) ->
                DropdownMenuItem(
                    text = {
                        Text(text = label, style = MaterialTheme.typography.bodyLarge)
                    },
                    trailingIcon = {
                        if (id == current) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = "当前使用",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    },
                    onClick = {
                        expanded = false
                        onSelect(id)
                    },
                )
            }
            KaiDivider()
            DropdownMenuItem(
                text = { Text("新增自定义配置", style = MaterialTheme.typography.bodyLarge) },
                onClick = {
                    expanded = false
                    onAddCustom()
                },
            )
        }
    }
}

/** 协议选择（设置页与开箱向导共用）：FlowRow 自动换行，大字号/窄屏不会挤成竖排。 */
@Composable
fun ProtocolChips(
    selected: ProviderProtocol,
    onSelect: (ProviderProtocol) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        // 自定义供应商不能手选 Gemini CLI 的 Code Assist 包装协议（它依赖订阅账号登录）
        ProviderProtocol.entries
            .filterNot { it == ProviderProtocol.GEMINI_CODE_ASSIST }
            .forEach { p ->
                KaiChip(
                    text = protocolLabel(p),
                    selected = selected == p,
                    onClick = { onSelect(p) },
                )
            }
    }
}

private fun protocolLabel(p: ProviderProtocol): String = when (p) {
    ProviderProtocol.OPENAI -> "OpenAI 兼容"
    ProviderProtocol.OPENAI_RESPONSES -> "OpenAI Responses"
    ProviderProtocol.ANTHROPIC -> "Anthropic (Claude)"
    ProviderProtocol.GEMINI -> "Gemini"
    ProviderProtocol.GEMINI_CODE_ASSIST -> "Gemini CLI (Code Assist)"
}
