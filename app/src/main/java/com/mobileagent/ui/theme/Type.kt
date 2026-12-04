package com.mobileagent.ui.theme

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Typography

/**
 * 字阶（参考 ui-ux.md §4.2：5 级就够，正文不小于 13sp，meta 不小于 12sp）。
 *
 * 现状病灶：bodySmall(11–12sp) 用了 118 次、labelSmall 107 次，满屏灰小字没有主次。
 * 这里把 M3 的 typography 整体抬到可读档位——**所有用 MaterialTheme.typography.* 的
 * 页面自动生效**，不需要逐页改；页面重构时再把 bodySmall/labelSmall 的滥用迁移。
 *
 * 中文字体用系统默认（不引入字体文件，避免包体与许可问题），行高约 1.5 倍。
 */
private val Sans = FontFamily.Default
private val Mono = FontFamily.Monospace

val KaiTypography = Typography(
    // 空态品牌 / 引导欢迎
    displaySmall = TextStyle(fontFamily = Sans, fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold),
    // 页面大标题（"会话"）
    headlineSmall = TextStyle(fontFamily = Sans, fontSize = 22.sp, lineHeight = 30.sp, fontWeight = FontWeight.SemiBold),
    // 页面标题（顶栏/大标题）
    titleLarge = TextStyle(fontFamily = Sans, fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
    // 卡片标题 / 弹窗标题
    titleMedium = TextStyle(fontFamily = Sans, fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
    // 分组标题
    titleSmall = TextStyle(fontFamily = Sans, fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    // 聊天气泡 / 设置行标题 / 说明正文
    bodyLarge = TextStyle(fontFamily = Sans, fontSize = 15.sp, lineHeight = 24.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontFamily = Sans, fontSize = 15.sp, lineHeight = 24.sp, fontWeight = FontWeight.Normal),
    // 辅助说明（不再用 11sp）
    bodySmall = TextStyle(fontFamily = Sans, fontSize = 13.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    // 主按钮文字
    labelLarge = TextStyle(fontFamily = Sans, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    // 时间 / 状态 / meta（最小 12sp）
    labelMedium = TextStyle(fontFamily = Sans, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontFamily = Sans, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Normal),
)

/** 路径、命令、diff 用等宽字体（与正文同字号，避免一行里大小跳变）。 */
val KaiMonoTextStyle = TextStyle(
    fontFamily = Mono,
    fontSize = 13.sp,
    lineHeight = 20.sp,
)
