package com.mobileagent.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mobileagent.ui.components.KaiColors

/**
 * 工具分类 → 图标/颜色（2026-11-09 用户要求：终端、工具、技能等调用都要有统一好看的图标）。
 *
 * 分类是**纯逻辑**（可单测）；颜色从 MaterialTheme 取，避免硬编码漂移。
 * 图标选择原则：一眼能看出"动用了哪类能力"，不用读工具名。
 */
internal enum class ToolCategory(val label: String) {
    TERMINAL("终端"),
    FILE("文件"),
    WEB("联网"),
    BROWSER("浏览器"),
    UI("界面"),
    SCREEN("屏幕"),
    SKILL("技能"),
    MCP("MCP"),
    CLOUD("云端"),
    BUILD("构建"),
    REVERSE("逆向"),
    TEAM("团队"),
    MEMORY("记忆"),
    PLAN("任务"),
    MEDIA("媒体"),
    IMAGE("图片"),
    TOOL("工具"),
}

internal fun toolCategoryOf(name: String): ToolCategory {
    val n = name.trim()
    return when {
        n == "run_shell" || n.startsWith("terminal") -> ToolCategory.TERMINAL
        n in CAT_FILE_TOOLS -> ToolCategory.FILE
        n in CAT_WEB_TOOLS -> ToolCategory.WEB
        n.startsWith("browser") -> ToolCategory.BROWSER
        n in CAT_UI_TOOLS -> ToolCategory.UI
        n == "screenshot" -> ToolCategory.SCREEN
        n == "use_skill" -> ToolCategory.SKILL
        n.startsWith("mcp") -> ToolCategory.MCP
        n in CAT_CLOUD_TOOLS -> ToolCategory.CLOUD
        n in CAT_BUILD_TOOLS -> ToolCategory.BUILD
        n in CAT_REVERSE_TOOLS -> ToolCategory.REVERSE
        n.startsWith("spawn_agent") || n in CAT_TEAM_TOOLS -> ToolCategory.TEAM
        n in CAT_MEMORY_TOOLS -> ToolCategory.MEMORY
        n in CAT_PLAN_TOOLS -> ToolCategory.PLAN
        n == "preview_html" -> ToolCategory.MEDIA
        n in CAT_IMAGE_TOOLS -> ToolCategory.IMAGE
        else -> ToolCategory.TOOL
    }
}

internal data class ToolGlyph(
    val category: ToolCategory,
    val icon: ImageVector,
    val tint: Color,
)

@Composable
internal fun toolGlyph(name: String): ToolGlyph {
    val category = toolCategoryOf(name)
    val cs = MaterialTheme.colorScheme
    val (icon, tint) = when (category) {
        ToolCategory.TERMINAL -> Icons.Default.Terminal to cs.onSurfaceVariant
        ToolCategory.FILE -> Icons.Default.Description to cs.primary
        ToolCategory.WEB -> Icons.Default.Language to WebTeal
        ToolCategory.BROWSER -> Icons.Default.Public to WebTeal
        ToolCategory.UI -> Icons.Default.PhoneAndroid to cs.secondary
        ToolCategory.SCREEN -> Icons.Default.PhotoCamera to cs.secondary
        ToolCategory.SKILL -> Icons.Default.AutoAwesome to cs.tertiary
        ToolCategory.MCP -> Icons.Default.Extension to cs.primary
        ToolCategory.CLOUD -> Icons.Default.Cloud to cs.primary
        ToolCategory.BUILD -> Icons.Default.Build to cs.secondary
        ToolCategory.REVERSE -> Icons.Default.BugReport to KaiColors.warning
        ToolCategory.TEAM -> Icons.Default.Groups to cs.tertiary
        ToolCategory.MEMORY -> Icons.Default.Memory to cs.secondary
        ToolCategory.PLAN -> Icons.Default.Checklist to cs.onSurfaceVariant
        ToolCategory.MEDIA -> Icons.Default.PlayCircle to cs.secondary
        ToolCategory.IMAGE -> Icons.Default.PhotoCamera to cs.secondary
        ToolCategory.TOOL -> Icons.Default.Build to cs.onSurfaceVariant
    }
    return ToolGlyph(category, icon, tint)
}

/** 小圆形底 + 分类图标：工具行左侧的统一样式（不发光、不渐变，保持项目设计系统）。 */
@Composable
internal fun ToolGlyphBadge(
    name: String,
    size: Dp = 22.dp,
    modifier: Modifier = Modifier,
) {
    val glyph = toolGlyph(name)
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(glyph.tint.copy(alpha = 0.12f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            glyph.icon,
            contentDescription = glyph.category.label,
            tint = glyph.tint,
            modifier = Modifier.size(size * 0.62f),
        )
    }
}

// ---------------------------------------------------------------- 分类集合（只做分类，不做业务分支）

internal val CAT_FILE_TOOLS = setOf(
    "read_file", "write_file", "edit_file", "list_dir", "search_files",
    "apply_patch", "repo_map", "search_code",
)

internal val CAT_WEB_TOOLS = setOf("web_search", "web_fetch", "download_file", "http_request")

internal val CAT_UI_TOOLS = setOf(
    "dump_screen", "tap", "swipe", "input_text", "press_key",
    "open_app", "open_deep_link", "list_apps", "wait",
)

internal val CAT_CLOUD_TOOLS = setOf("cloud_run", "cloud_env", "cloud_ide")

internal val CAT_BUILD_TOOLS = setOf("android_build", "apply_draft")

internal val CAT_REVERSE_TOOLS = setOf(
    "apk_info", "apk_analyze", "apk_diff", "apk_unpack_check", "apk_repack_lab",
    "dex_fix", "il2cpp_probe", "case_start", "case_note", "case_finish", "playbook",
    "capture_workbench", "frida_env", "frida_deploy", "frida_template", "frida_run",
    "frida_commands", "frida_detection_audit", "linux_toolchain", "probe_env",
)

internal val CAT_TEAM_TOOLS = setOf("team_task", "team_message", "schedule")

internal val CAT_MEMORY_TOOLS = setOf("remember_preference", "memory_write")

internal val CAT_PLAN_TOOLS = setOf("plan", "todo_write", "present", "ask_user")

internal val CAT_IMAGE_TOOLS = setOf("ui_diff", "web_structure_diff")

/** 与既有徽章保持一致的青绿色（联网类）。 */
internal val WebTeal = Color(0xFF00897B)

