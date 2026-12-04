package com.mobileagent.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes

/**
 * 形状（参考 ui-ux.md §4.3）：3 档 + pill，一屏内不超过 2 种。
 * 外层卡片 16、内层容器 12、chip/小按钮 8；底部弹层顶角 24（见 Radius.sheet）。
 */
val KaiShapes = Shapes(
    extraSmall = RoundedCornerShape(Radius.s),
    small = RoundedCornerShape(Radius.s),
    medium = RoundedCornerShape(Radius.m),
    large = RoundedCornerShape(Radius.l),
    extraLarge = RoundedCornerShape(Radius.sheet),
)
