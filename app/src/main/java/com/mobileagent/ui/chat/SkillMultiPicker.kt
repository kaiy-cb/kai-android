package com.mobileagent.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.agent.SkillInvocation
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space

/**
 * 技能多选器（2026-11-20 用户要求）：
 * 输入框 "+" → "技能" 打开，圆圈勾选、可多选；再次打开时**预勾选已选技能**，
 * 继续勾选是往后面叠加（不覆盖前面），确定后写成 `/技能A /技能B` 放在输入框开头。
 *
 * 为什么放对话框而不是原来的内联补全：技能多、要勾选多个、还要能回头追加，
 * 内联列表只能点一个就把文字替换掉，做不了多选状态。
 */
@Composable
internal fun SkillMultiPickerDialog(
    skills: List<SkillSuggestion>,
    selected: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    // 每次打开以输入框当前前缀为准（用户可能在文字里手写过 /技能）
    var picks by remember(selected) { mutableStateOf(selected) }
    var query by remember { mutableStateOf("") }
    val filtered = remember(skills, query) {
        val q = query.trim()
        if (q.isEmpty()) {
            skills
        } else {
            skills.filter {
                it.name.contains(q, ignoreCase = true) || it.description.contains(q, ignoreCase = true)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择技能（可多选）") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    "不限个数；再点一次取消。已选会放在输入框开头，可再次打开继续叠加。技能正文会占上下文，按需选。",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("搜索技能") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = Space.s),
                )
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 250.dp)
                        .padding(top = Space.s),
                ) {
                    if (filtered.isEmpty()) {
                        item {
                            Text(
                                if (skills.isEmpty()) "当前没有启用的技能" else "没有匹配的技能",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = Space.m),
                            )
                        }
                    }
                    items(filtered, key = { it.name }) { skill ->
                        val checked = picks.any { it.equals(skill.name, ignoreCase = true) }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radius.s))
                                .clickable {
                                    picks = SkillInvocation.toggle(picks, skill.name)
                                }
                                .padding(vertical = 9.dp, horizontal = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .then(
                                        if (checked) {
                                            Modifier.background(cs.primary)
                                        } else {
                                            Modifier.border(1.5.dp, cs.outline, CircleShape)
                                        },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (checked) {
                                    Icon(
                                        Icons.Default.Check,
                                        contentDescription = "已选",
                                        tint = cs.onPrimary,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "/" + skill.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (checked) cs.primary else cs.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (skill.description.isNotBlank()) {
                                    Text(
                                        skill.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
                val summary = if (picks.isEmpty()) {
                    "已选 0 个"
                } else {
                    "已选 ${picks.size} 个：" + picks.joinToString(" ") { "/$it" }
                }
                Text(
                    summary,
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(top = Space.s),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(picks) }) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
