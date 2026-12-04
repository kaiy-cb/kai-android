package com.mobileagent.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/**
 * KAI 配色系统 v2（2026-11-03 UI 升级）。
 *
 * 方向：**"安静的控制台"**——深空靛蓝为主、单一强调色琥珀（只用于"运行中/待你确认"），
 * 靠 hairline 描边、字阶和留白做层级，不用渐变/发光/玻璃拟态（AGENTS R12）。
 * 明暗两套完全同构的语义色；AMOLED 只把背景/表面压成纯黑，其余不动。
 *
 * 主题色预设保留 4 套（老用户的选择不丢）：kai / forest / violet / graphite；
 * violet 已从"AI 紫"调成偏灰的梅紫，减少一眼 AI 味。
 */

// ---------- 浅色（冷灰白，白卡 + 1dp hairline + 极淡阴影） ----------
private val LightBase = lightColorScheme(
    primary = Color(0xFF2F5BE8),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDEE6FF),
    onPrimaryContainer = Color(0xFF0B1B4D),
    secondary = Color(0xFF4C5666),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE7EAF1),
    onSecondaryContainer = Color(0xFF141A23),
    tertiary = Color(0xFFB86E00),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFE4BC),
    onTertiaryContainer = Color(0xFF3D2600),
    background = Color(0xFFF6F7FA),
    onBackground = Color(0xFF101318),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF101318),
    surfaceVariant = Color(0xFFEDF0F4),
    onSurfaceVariant = Color(0xFF5A616C),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFBFCFD),
    surfaceContainer = Color(0xFFF4F6F9),
    surfaceContainerHigh = Color(0xFFEFF2F6),
    surfaceContainerHighest = Color(0xFFE9EDF2),
    outline = Color(0xFF8A919C),
    outlineVariant = Color(0xFFE1E5EB),
    error = Color(0xFFC62828),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    inverseSurface = Color(0xFF1C2129),
    inverseOnSurface = Color(0xFFF1F3F6),
    inversePrimary = Color(0xFFB8C6FF),
)

// ---------- 深色（近黑蓝，卡片靠 surface 层级 + hairline 区分） ----------
private val DarkBase = darkColorScheme(
    primary = Color(0xFF93A9FF),
    onPrimary = Color(0xFF12234F),
    primaryContainer = Color(0xFF24407E),
    onPrimaryContainer = Color(0xFFDCE5FF),
    secondary = Color(0xFFB6C0D4),
    onSecondary = Color(0xFF1E2733),
    secondaryContainer = Color(0xFF2A3546),
    onSecondaryContainer = Color(0xFFDCE5F5),
    tertiary = Color(0xFFFFC46B),
    onTertiary = Color(0xFF452B00),
    tertiaryContainer = Color(0xFF5E3F00),
    onTertiaryContainer = Color(0xFFFFE2B8),
    background = Color(0xFF0B0E14),
    onBackground = Color(0xFFE7EAF0),
    surface = Color(0xFF11161F),
    onSurface = Color(0xFFE7EAF0),
    surfaceVariant = Color(0xFF1A2130),
    onSurfaceVariant = Color(0xFFA6AEBD),
    surfaceContainerLowest = Color(0xFF080B10),
    surfaceContainerLow = Color(0xFF0F141D),
    surfaceContainer = Color(0xFF131A25),
    surfaceContainerHigh = Color(0xFF18202D),
    surfaceContainerHighest = Color(0xFF1E2837),
    outline = Color(0xFF757E8F),
    outlineVariant = Color(0xFF232C3B),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    inverseSurface = Color(0xFFE7EAF0),
    inverseOnSurface = Color(0xFF1C2129),
    inversePrimary = Color(0xFF2F5BE8),
)

/** 一套主题：id / 展示名 + 明暗两套色板。 */
data class ThemePreset(
    val id: String,
    val label: String,
    val light: ColorScheme,
    val dark: ColorScheme,
)

object ThemePresets {

    /** 品牌默认：深空靛蓝 + 琥珀签名色。 */
    val kai = ThemePreset("kai", "靛蓝（默认）", LightBase, DarkBase)

    val forest = ThemePreset(
        id = "forest",
        label = "苔绿",
        light = LightBase.copy(
            primary = Color(0xFF2F6B4F),
            onPrimary = Color.White,
            primaryContainer = Color(0xFFCDEBD9),
            onPrimaryContainer = Color(0xFF062117),
            secondary = Color(0xFF4E6355),
            secondaryContainer = Color(0xFFD6E9DC),
            onSecondaryContainer = Color(0xFF0B1F14),
        ),
        dark = DarkBase.copy(
            primary = Color(0xFF9CD7B4),
            onPrimary = Color(0xFF00382A),
            primaryContainer = Color(0xFF1B5139),
            onPrimaryContainer = Color(0xFFCDEBD9),
            secondary = Color(0xFFB4CCBD),
            secondaryContainer = Color(0xFF364B3E),
            onSecondaryContainer = Color(0xFFD6E9DC),
        ),
    )

    /** 梅紫（原"紫罗兰"）：从一眼 AI 的亮紫调成偏灰的梅紫。 */
    val violet = ThemePreset(
        id = "violet",
        label = "梅紫",
        light = LightBase.copy(
            primary = Color(0xFF6A5A85),
            onPrimary = Color.White,
            primaryContainer = Color(0xFFE9E1F2),
            onPrimaryContainer = Color(0xFF241733),
            secondary = Color(0xFF5F5A6B),
            secondaryContainer = Color(0xFFE9E3EF),
            onSecondaryContainer = Color(0xFF1C1825),
        ),
        dark = DarkBase.copy(
            primary = Color(0xFFCBBDE0),
            onPrimary = Color(0xFF35264A),
            primaryContainer = Color(0xFF4A3E60),
            onPrimaryContainer = Color(0xFFE9E1F2),
            secondary = Color(0xFFC7C0D3),
            secondaryContainer = Color(0xFF443E50),
            onSecondaryContainer = Color(0xFFE9E3EF),
        ),
    )

    val graphite = ThemePreset(
        id = "graphite",
        label = "石墨",
        light = LightBase.copy(
            primary = Color(0xFF4A5563),
            onPrimary = Color.White,
            primaryContainer = Color(0xFFDCE2EB),
            onPrimaryContainer = Color(0xFF10161D),
            secondary = Color(0xFF55606A),
            secondaryContainer = Color(0xFFDDE3EA),
            onSecondaryContainer = Color(0xFF10161D),
        ),
        dark = DarkBase.copy(
            primary = Color(0xFFBFC9D6),
            onPrimary = Color(0xFF202934),
            primaryContainer = Color(0xFF39424E),
            onPrimaryContainer = Color(0xFFDCE2EB),
            secondary = Color(0xFFBFC9D6),
            secondaryContainer = Color(0xFF39424E),
            onSecondaryContainer = Color(0xFFDCE2EB),
        ),
    )

    val all = listOf(kai, forest, violet, graphite)

    fun byId(id: String?): ThemePreset = all.firstOrNull { it.id == id } ?: kai
}

/** AMOLED 真黑：背景/表面纯黑，卡片靠 hairline 与更高的 container 层级区分。 */
fun ColorScheme.amoledBlack(): ColorScheme = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceVariant = Color(0xFF141416),
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF05070A),
    surfaceContainer = Color(0xFF080B10),
    surfaceContainerHigh = Color(0xFF0C1016),
    surfaceContainerHighest = Color(0xFF10151D),
)

/**
 * 主题入口。
 *
 * @param themeMode 明暗模式：`"system"`（默认，跟随系统）/ `"light"` / `"dark"`。
 */
@Composable
fun MobileAgentTheme(
    themeId: String = "kai",
    amoled: Boolean = false,
    themeMode: String = "system",
    content: @Composable () -> Unit,
) {
    val systemDark = isSystemInDarkTheme()
    val dark = when (themeMode) {
        "light" -> false
        "dark" -> true
        else -> systemDark
    }
    val preset = ThemePresets.byId(themeId)
    val base = if (dark) preset.dark else preset.light
    val scheme = if (dark && amoled) base.amoledBlack() else base

    // 系统「移除动画」时停掉自绘的无限动画（呼吸点 / shimmer / 错峰入场）
    val context = LocalContext.current
    val motionEnabled = remember(context) {
        runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) > 0f
        }.getOrDefault(true)
    }

    // 强制亮/暗时同步系统栏图标颜色（否则深色背景配深色图标会看不见）
    val view = LocalView.current
    SideEffect {
        val activity = view.context.findActivity() ?: return@SideEffect
        val controller = WindowCompat.getInsetsController(activity.window, view)
        controller.isAppearanceLightStatusBars = !dark
        controller.isAppearanceLightNavigationBars = !dark
    }

    CompositionLocalProvider(LocalKaiMotionEnabled provides motionEnabled) {
        MaterialTheme(
            colorScheme = scheme,
            typography = KaiTypography,
            shapes = KaiShapes,
            content = content,
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
