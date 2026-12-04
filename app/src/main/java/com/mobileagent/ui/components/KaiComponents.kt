package com.mobileagent.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DividerDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mobileagent.ui.theme.IconSize
import com.mobileagent.ui.theme.KaiMotion
import com.mobileagent.ui.theme.LocalKaiMotionEnabled
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space

/**
 * KAI 通用组件库（2026-11-03 UI 升级版）。
 *
 * 设计约束（AGENTS R12 + docs/research/upgrade/ui-ux.md）：
 * - 只用项目已有依赖（Compose M3 + foundation），不引入新依赖；
 * - 尺寸只用 Space / Radius / IconSize；动效只用 KaiMotion；
 * - 颜色只用 MaterialTheme.colorScheme 与少量语义色 [KaiColors]；
 * - 所有可点元素触控高度 ≥48dp；
 * - 深色卡片用 surface 层级 + 1dp hairline，不叠加阴影/发光。
 *
 * 现有页面用到的旧组件签名保持兼容（只加可选参数，不删参数）。
 */

/** 语义色扩展（colorScheme 之外的少量固定语义色，深浅色通用）。 */
object KaiColors {
    /** 运行中 / 待审批的签名色（KAI 图标里的 AI 琥珀）——全 App 唯一的强调色。 */
    val accentAi = Color(0xFFFFB547)
    val success = Color(0xFF3FB950)
    val warning = Color(0xFFD29922)
    val danger = Color(0xFFF85149)
    val info = Color(0xFF58A6FF)

    /** 描边：深色模式用 7% 白，浅色模式用 outlineVariant。 */
    @Composable
    fun hairline(): Color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.9f)
}

/**
 * 按压缩放（1 → 0.97，effects fast；松开 spatial 回弹）。
 * 传 onClick 时自动带 ripple；只给「整块可点」的卡片/行用，普通 IconButton 不需要。
 *
 * @param onLongClick 长按（可选）。传了就同时支持长按，用于"长按进入多选"这类手势。
 */
@Composable
fun Modifier.kaiPressable(
    enabled: Boolean = true,
    onClickLabel: String? = null,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val motionEnabled = LocalKaiMotionEnabled.current
    val scale by animateFloatAsState(
        targetValue = if (pressed && motionEnabled) 0.97f else 1f,
        animationSpec = if (pressed) KaiMotion.press() else KaiMotion.release(),
        label = "kaiPressScale",
    )
    val indication = LocalIndication.current
    return this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .then(
            when {
                onClick != null && onLongClick != null -> Modifier.combinedClickable(
                    interactionSource = interaction,
                    indication = indication,
                    enabled = enabled,
                    onClickLabel = onClickLabel,
                    onLongClick = onLongClick,
                    onClick = onClick,
                )

                onClick != null -> Modifier.clickable(
                    interactionSource = interaction,
                    indication = indication,
                    enabled = enabled,
                    onClickLabel = onClickLabel,
                    onClick = onClick,
                )

                else -> Modifier
            },
        )
}

/**
 * 顶栏：高 56dp；左返回（48dp 触控）+ 标题 + 可选副标题 + 右侧 actions。
 *
 * 页面里放在最上方；外部 Scaffold/Column 负责 statusBarsPadding。
 */
@Composable
fun KaiTopBar(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = Space.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "返回",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(IconSize.m),
                    )
                }
            } else {
                Spacer(Modifier.width(Space.s))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            actions()
        }
    }
}

/** 分组标题：15sp semibold，上 24dp / 下 8dp；可选右侧动作。[topPad] 可压缩组间距（默认不变）。 */
@Composable
fun KaiSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    caption: String? = null,
    topPad: Dp = Space.xl,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = Space.l, end = Space.l, top = topPad, bottom = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (caption != null) {
                Text(
                    text = caption,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                )
            }
        }
        trailing?.invoke()
    }
}

/**
 * 设置 / 列表行：高 ≥56dp（有副标题 64dp）。
 *
 * 结构：icon(20) + 标题(15) + 副标题(13) + 右侧 trailing / 值 + chevron。
 * 整行可点（48dp 触控），按压有缩放反馈。
 */
@Composable
fun KaiSettingRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    danger: Boolean = false,
    showChevron: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    value: String? = null,
    /** 长按回调（可选）；用于"长按进入多选"这类手势。 */
    onLongClick: (() -> Unit)? = null,
) {
    val titleColor = if (danger) KaiColors.danger else MaterialTheme.colorScheme.onSurface
    val iconTint = if (danger) KaiColors.danger else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = if (subtitle == null) 56.dp else 64.dp)
            .let { base ->
                if (onClick != null) {
                    base.kaiPressable(onClick = onClick, onLongClick = onLongClick)
                } else {
                    base
                }
            }
            .padding(horizontal = Space.l, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(IconSize.s),
            )
            Spacer(Modifier.width(Space.m))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) {
            trailing()
        } else if (showChevron) {
            if (value != null) {
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
                Spacer(Modifier.width(Space.xs))
            }
            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                modifier = Modifier.size(IconSize.s),
            )
        }
    }
}

/**
 * 开关行：标题 + 副标题 + 右侧 Switch（整行可点切换）。
 * 和 [KaiSettingRow] 分开是因为「开关行」的语义与视觉重心不同（右对齐开关、无 chevron）。
 */
@Composable
fun KaiSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = if (subtitle == null) 56.dp else 64.dp)
            .kaiPressable(enabled = enabled, onClick = { onCheckedChange(!checked) })
            .padding(horizontal = Space.l, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(IconSize.s),
            )
            Spacer(Modifier.width(Space.m))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.width(Space.m))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
    }
}

/** 行分隔线：默认左缩进 16dp（有 icon 的行可传 48dp）。 */
@Composable
fun KaiDivider(modifier: Modifier = Modifier, indent: Dp = Space.l) {
    HorizontalDivider(
        modifier = modifier.padding(start = indent),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
    )
}

/** 按钮类型：主（52dp）/ 次（48dp）/ 文字（48dp 触控）/ 危险（52dp）。 */
enum class KaiButtonStyle { Primary, Secondary, Text, Danger }

/** 统一按钮：所有形态的触控高度都 ≥ 48dp；按压有缩放反馈。 */
@Composable
fun KaiButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: KaiButtonStyle = KaiButtonStyle.Primary,
    enabled: Boolean = true,
    loading: Boolean = false,
) {
    val effectiveEnabled = enabled && !loading
    when (style) {
        KaiButtonStyle.Primary -> Button(
            onClick = onClick,
            modifier = modifier.heightIn(min = 52.dp),
            enabled = effectiveEnabled,
            shape = RoundedCornerShape(Radius.m),
        ) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            } else {
                Text(text = text, style = MaterialTheme.typography.labelLarge)
            }
        }

        KaiButtonStyle.Secondary -> OutlinedButton(
            onClick = onClick,
            modifier = modifier.heightIn(min = 48.dp),
            enabled = effectiveEnabled,
            shape = RoundedCornerShape(Radius.m),
            border = BorderStroke(
                1.dp,
                if (effectiveEnabled) MaterialTheme.colorScheme.outlineVariant
                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            ),
        ) {
            Text(text = text, style = MaterialTheme.typography.labelLarge)
        }

        KaiButtonStyle.Danger -> Button(
            onClick = onClick,
            modifier = modifier.heightIn(min = 52.dp),
            enabled = effectiveEnabled,
            shape = RoundedCornerShape(Radius.m),
            colors = ButtonDefaults.buttonColors(
                containerColor = KaiColors.danger,
                contentColor = Color.White,
            ),
        ) {
            Text(text = text, style = MaterialTheme.typography.labelLarge)
        }

        KaiButtonStyle.Text -> TextButton(
            onClick = onClick,
            modifier = modifier.heightIn(min = 48.dp),
            enabled = effectiveEnabled,
            contentPadding = PaddingValues(horizontal = Space.m, vertical = Space.s),
        ) {
            Text(text = text, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/**
 * Chip：视觉高 32dp、pill 圆角，**触控高度补到 48dp**（外层 Box 承接点击）。
 * 文字用 labelMedium（12sp，仅作状态/筛选标签，正文请用 bodyLarge）。
 */
@Composable
fun KaiChip(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    selected: Boolean = false,
    enabled: Boolean = true,
) {
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .let { base ->
                if (enabled) base.kaiPressable(onClick = onClick) else base
            },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(Radius.pill),
            color = if (selected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
            contentColor = if (selected) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        ) {
            Row(
                modifier = Modifier
                    .height(32.dp)
                    .padding(horizontal = Space.m),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (icon != null) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(IconSize.xs),
                    )
                    Spacer(Modifier.width(Space.xs))
                }
                Text(text = text, style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
        }
    }
}

/** 状态：运行中 / 待审批 / 完成 / 失败 / 关闭。 */
enum class KaiStatus { Running, Waiting, Success, Failed, Off }

/** 状态胶囊：高 20dp，五态固定配色，非可点元素。 */
@Composable
fun KaiStatusPill(
    status: KaiStatus,
    text: String,
    modifier: Modifier = Modifier,
) {
    val foreground: Color
    val background: Color
    when (status) {
        KaiStatus.Running -> {
            foreground = KaiColors.accentAi
            background = KaiColors.accentAi.copy(alpha = 0.14f)
        }

        KaiStatus.Waiting -> {
            foreground = KaiColors.warning
            background = KaiColors.warning.copy(alpha = 0.14f)
        }

        KaiStatus.Success -> {
            foreground = KaiColors.success
            background = KaiColors.success.copy(alpha = 0.14f)
        }

        KaiStatus.Failed -> {
            foreground = KaiColors.danger
            background = KaiColors.danger.copy(alpha = 0.14f)
        }

        KaiStatus.Off -> {
            foreground = MaterialTheme.colorScheme.onSurfaceVariant
            background = MaterialTheme.colorScheme.surfaceVariant
        }
    }
    Surface(
        shape = RoundedCornerShape(Radius.pill),
        color = background,
        modifier = modifier.heightIn(min = 20.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Space.s, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .background(foreground, CircleShape),
            )
            Spacer(Modifier.width(Space.xs))
            Text(text = text, style = MaterialTheme.typography.labelSmall, color = foreground)
        }
    }
}

/** 小标签（比状态胶囊更轻）：用于「内置」「已添加」「实验」等。 */
@Composable
fun KaiTag(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    Surface(
        shape = RoundedCornerShape(Radius.s),
        color = color.copy(alpha = 0.12f),
        modifier = modifier,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            modifier = Modifier.padding(horizontal = Space.s, vertical = 2.dp),
        )
    }
}

/**
 * 卡片：16dp 圆角 + 16dp 内边距 + 1dp hairline 描边（不叠加阴影）。
 * `interactive = true` 时整卡可按压（用于可点的卡片）。
 */
@Composable
fun KaiCard(
    modifier: Modifier = Modifier,
    interactive: Boolean = false,
    onClick: (() -> Unit)? = null,
    /** 长按回调（可选）。配合 onClick 用于"长按进入多选"。 */
    onLongClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val clickableModifier = if (onClick != null) {
        Modifier.kaiPressable(onClick = onClick, onLongClick = onLongClick)
    } else {
        Modifier
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(clickableModifier),
        shape = RoundedCornerShape(Radius.l),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, KaiColors.hairline()),
    ) {
        Column(modifier = Modifier.padding(Space.l), content = content)
    }
}

/** 空态：图标徽章 + 标题 + 说明 + 至多一个主操作。 */
@Composable
fun KaiEmptyState(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    description: String? = null,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(Space.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(RoundedCornerShape(Radius.l))
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(IconSize.l),
            )
        }
        Spacer(Modifier.height(Space.m))
        Text(text = title, style = MaterialTheme.typography.titleMedium)
        if (description != null) {
            Spacer(Modifier.height(Space.xs))
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        if (action != null) {
            Spacer(Modifier.height(Space.l))
            action()
        }
    }
}

/** 横幅级别：普通提示 / 警告 / 危险。 */
enum class KaiBannerLevel { Info, Warn, Danger }

/** 横幅：单行提示，右侧可放一个动作（动作由调用方保证 ≥48dp 触控）。 */
@Composable
fun KaiBanner(
    level: KaiBannerLevel,
    text: String,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    val color = when (level) {
        KaiBannerLevel.Info -> KaiColors.info
        KaiBannerLevel.Warn -> KaiColors.warning
        KaiBannerLevel.Danger -> KaiColors.danger
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radius.m),
        color = color.copy(alpha = 0.12f),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Space.m, vertical = Space.s),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .background(color, CircleShape),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            action?.invoke()
        }
    }
}

/** 图标徽章：40dp 圆角方块 + 20dp 图标（列表前导、空态、设置行都可复用）。 */
@Composable
fun KaiIconTile(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.primary,
    container: Color = tint.copy(alpha = 0.10f),
    size: Dp = 40.dp,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(Radius.m))
            .background(container),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(size * 0.5f),
        )
    }
}

/** 运行中呼吸点：琥珀色，1.2s 循环；系统移除动画时静止。 */
@Composable
fun KaiRunningDot(
    modifier: Modifier = Modifier,
    color: Color = KaiColors.accentAi,
) {
    val motionEnabled = LocalKaiMotionEnabled.current
    val alpha = if (motionEnabled) {
        val transition = rememberInfiniteTransition(label = "kaiRunningDot")
        transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(KaiMotion.BREATH_MS / 2, easing = LinearEasing),
                repeatMode = androidx.compose.animation.core.RepeatMode.Reverse,
            ),
            label = "alpha",
        ).value
    } else {
        0.8f
    }
    Box(
        modifier = modifier
            .size(8.dp)
            .graphicsLayer { this.alpha = alpha }
            .background(color, CircleShape),
    )
}

/** 骨架屏占位块：单容器共享一个动画驱动，避免每块一个 infiniteTransition。 */
@Composable
fun KaiSkeletonBlock(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(Radius.s),
    height: Dp = 14.dp,
) {
    val motionEnabled = LocalKaiMotionEnabled.current
    val base = MaterialTheme.colorScheme.surfaceVariant
    val highlight = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
    val progress = if (motionEnabled) {
        val transition = rememberInfiniteTransition(label = "kaiSkeleton")
        transition.animateFloat(
            initialValue = -1f,
            targetValue = 2f,
            animationSpec = infiniteRepeatable(
                animation = tween(KaiMotion.SHIMMER_MS, easing = LinearEasing),
            ),
            label = "shimmer",
        ).value
    } else {
        -1f
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(shape)
            .drawBehind {
                drawRect(base)
                if (motionEnabled) {
                    drawRect(
                        brush = Brush.linearGradient(
                            colors = listOf(Color.Transparent, highlight, Color.Transparent),
                            start = Offset(size.width * progress, 0f),
                            end = Offset(size.width * progress + size.width * 0.6f, size.height),
                        ),
                    )
                }
            },
    )
}

/** 分段选择（外观页的明暗模式、筛选等）：等宽 pill，选中态用主色容器。 */
@Composable
fun <T> KaiSegmented(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.m))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        options.forEach { (value, label) ->
            val isSelected = value == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(Radius.s))
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.surface
                        else Color.Transparent,
                    )
                    .kaiPressable(onClick = { onSelect(value) }),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}

/**
 * 底部弹层：统一 24dp 顶角 + 拖拽把手 + scrim 渐入。
 * 选择/表单类内容用它，不要再用 AlertDialog（破坏性确认除外）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KaiSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(topStart = Radius.sheet, topEnd = Radius.sheet),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = Space.m, bottom = Space.s)
                    .size(width = 36.dp, height = 4.dp)
                    .background(
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                        RoundedCornerShape(Radius.pill),
                    ),
            )
        },
    ) {
        Column(modifier = Modifier.padding(bottom = Space.l), content = content)
    }
}

/** 行内提示文字（比 bodySmall 更轻，用于 meta 说明）。 */
@Composable
fun KaiCaption(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}
