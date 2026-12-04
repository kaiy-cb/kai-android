package com.mobileagent.ui.theme

import androidx.compose.ui.unit.dp

/**
 * 设计系统 tokens（参考 ui-ux.md §4）：间距 / 圆角 / 图标 / 动效。
 *
 * 为什么要它：之前全仓库的 padding 有 18 种、圆角 10 种、图标 29 种尺寸、动效 10 种时长，
 * 每屏各写各的，看起来就"不像一个产品"。这里把刻度收成少数几档，**新代码只准用 token**，
 * 存量随页面重构逐步替换（不要求一次改完，避免大爆炸式重构）。
 */
object Space {
    /** 图标与文字、徽标内 */
    val xs = 4.dp

    /** 行内元素、chip 内、卡内小间隔 */
    val s = 8.dp

    /** 卡内段落、列表项之间 */
    val m = 12.dp

    /** 页面左右统一边距、卡内 padding */
    val l = 16.dp

    /** 分组之间、区块上下 */
    val xl = 24.dp

    /** 页面顶部大留白 / 空态 */
    val xxl = 32.dp
}

object Radius {
    /** chip、徽标、小按钮、输入框内元素 */
    val s = 8.dp

    /** 输入框/内层容器、列表卡片 */
    val m = 12.dp

    /** 大卡片、底部弹层主体（sheet 顶角用 24dp） */
    val l = 16.dp

    /** 底部弹层顶角 */
    val sheet = 24.dp

    /** 发送按钮、语音按钮、状态徽标 */
    val pill = 999.dp
}

object IconSize {
    /** 行内 meta（时间旁、路径旁） */
    val xs = 16.dp

    /** 列表行前导、行尾箭头 */
    val s = 20.dp

    /** 顶栏、主按钮内 */
    val m = 24.dp

    /** FAB / 发送按钮内 */
    val l = 28.dp
}

/** 动效统一曲线：FastOutSlowIn（与 M3 默认一致），只看时长。 */
object Motion {
    /** 按钮按压、chip 选择、勾选 */
    const val FAST = 120

    /** 页面切换、展开/收起、sheet */
    const val BASE = 200

    /** 大块入场（空态、卡片出现） */
    const val SLOW = 280
}
