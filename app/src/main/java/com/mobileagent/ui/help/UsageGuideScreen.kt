package com.mobileagent.ui.help

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.mobileagent.ui.components.KaiCard
import com.mobileagent.ui.components.KaiChip
import com.mobileagent.ui.components.KaiDivider
import com.mobileagent.ui.components.KaiSectionHeader
import com.mobileagent.ui.components.KaiTopBar
import com.mobileagent.ui.theme.IconSize
import com.mobileagent.ui.theme.KaiMotion
import com.mobileagent.ui.theme.Space

/**
 * 「使用说明」页面：一份像文档一样的功能介绍（不做花哨卡片和动画）。
 *
 * 排版：顶部简介卡 → 快速开始（编号步骤）→ 功能章节（章节标题 + 标题/是什么/怎么用）
 * → 示例任务（点一下填进输入框）→ 常见问题（可展开）。示例任务点击逻辑保持不变。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UsageGuideScreen(
    onBack: () -> Unit,
    onTryExample: (String) -> Unit,
) {
    var expandedFaq by rememberSaveable { mutableStateOf(-1) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState()),
    ) {
        KaiTopBar(title = "使用说明", onBack = onBack)

        // ---------- 简介（全页唯一的一张卡，当"封面"） ----------
        Column(modifier = Modifier.padding(horizontal = Space.l, vertical = Space.m)) {
            KaiCard {
                Text(
                    text = "KAI 能做什么",
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(Modifier.height(Space.xs))
                Text(
                    text = UsageGuide.INTRO,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // ---------- 快速开始 ----------
        KaiSectionHeader(title = "快速开始", caption = "第一次用，按这三步走")
        Column(modifier = Modifier.padding(horizontal = Space.l)) {
            UsageGuide.quickStart.forEachIndexed { index, step ->
                Row(
                    modifier = Modifier.padding(vertical = Space.s),
                    verticalAlignment = Alignment.Top,
                ) {
                    StepNumber(index + 1)
                    Spacer(Modifier.width(Space.m))
                    Text(
                        text = stripStepNumber(step),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
        }

        // ---------- 功能章节 ----------
        UsageGuide.sections.forEach { section ->
            KaiSectionHeader(
                title = section.title,
                caption = section.intro.ifBlank { null },
            )
            Column(modifier = Modifier.padding(horizontal = Space.l)) {
                section.entries.forEachIndexed { index, entry ->
                    if (index > 0) {
                        KaiDivider(indent = 0.dp, modifier = Modifier.padding(vertical = Space.s))
                    }
                    GuideEntryRow(entry = entry)
                }
            }
        }

        // ---------- 示例任务 ----------
        KaiSectionHeader(title = "示例任务", caption = "点一条会填进输入框，确认后再发送")
        Column(modifier = Modifier.padding(horizontal = Space.l)) {
            UsageGuide.exampleGroups.forEachIndexed { groupIndex, group ->
                if (groupIndex > 0) {
                    Spacer(Modifier.height(Space.m))
                }
                Text(
                    text = group.title,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = Space.xs),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    group.examples.forEach { example ->
                        KaiChip(
                            text = example.substringBefore('，').take(18),
                            onClick = { onTryExample(example) },
                        )
                    }
                }
            }
        }

        // ---------- 常见问题 ----------
        KaiSectionHeader(title = "常见问题")
        Column(modifier = Modifier.padding(horizontal = Space.l)) {
            UsageGuide.faq.forEachIndexed { index, item ->
                if (index > 0) {
                    KaiDivider(indent = 0.dp)
                }
                FaqRow(
                    item = item,
                    expanded = expandedFaq == index,
                    onToggle = { expandedFaq = if (expandedFaq == index) -1 else index },
                )
            }
        }
        Spacer(Modifier.height(Space.xxl))
    }
}

/** 编号圆点：快速开始用，24dp。 */
@Composable
private fun StepNumber(number: Int) {
    Box(
        modifier = Modifier
            .padding(top = 2.dp)
            .size(24.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = number.toString(),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 一条功能：标题 15 semibold + 是什么 13 + 怎么用 13 meta。 */
@Composable
private fun GuideEntryRow(entry: GuideEntry) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = Space.xs)) {
        Text(
            text = entry.title,
            style = MaterialTheme.typography.titleSmall,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = entry.what,
            style = MaterialTheme.typography.bodySmall,
        )
        if (entry.how.isNotBlank()) {
            Text(
                text = "怎么用：" + entry.how,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** FAQ 行：标题常驻，点一下展开答案。 */
@Composable
private fun FaqRow(
    item: GuideEntry,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClick = onToggle)
                .padding(vertical = Space.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(Space.s))
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = if (expanded) "收起答案" else "展开答案",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(IconSize.s),
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(animationSpec = KaiMotion.spatialDefault()) +
                fadeIn(animationSpec = KaiMotion.effectsDefault()),
            exit = shrinkVertically(animationSpec = KaiMotion.spatialDefault()) +
                fadeOut(animationSpec = KaiMotion.effectsDefault()),
        ) {
            Column(modifier = Modifier.padding(bottom = Space.m)) {
                Text(
                    text = item.what,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = item.how,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** 快速开始三条文案自带 ①②③ 前缀，渲染时去掉避免和编号重复。 */
private fun stripStepNumber(text: String): String {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return trimmed
    return if (trimmed.first() in "①②③④⑤⑥⑦⑧⑨") {
        trimmed.drop(1).trimStart(' ', '、', '，')
    } else {
        trimmed
    }
}
