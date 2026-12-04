package com.mobileagent.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf

/**
 * KAI 动效 token（2025-11-03 设计升级）。
 *
 * 背景：Material 3 Expressive 把动效从「时长 + 曲线」换成**弹簧物理**（stiffness/damping），
 * 并区分 spatial（位移/尺寸，可轻微回弹）与 effects（alpha/颜色，绝不回弹）。
 * 本项目 Compose BOM 2025.05.01 → material3 1.3.x，没有 `MaterialTheme.motionScheme`，
 * 因此在这里手写同一套参数（零依赖、可回滚）；等以后单独升级 BOM 再换成官方 API。
 *
 * 使用约定（详见 docs/research/upgrade/ui-ux.md 与 dist/ui-audit-20261103/research.md）：
 * - 页面切换：280ms emphasized 曲线（[KaiMotion.emphasized]），位移 ≤16dp；
 * - 按压反馈：scale 1→0.96，用 [KaiMotion.press]（effects fast，不回弹）；
 * - 展开/收起：用 [KaiMotion.spatialDefault]；透明度/颜色用 effects 系列；
 * - 列表错峰：间隔 [KaiMotion.STAGGER_MS]，总时长 ≤300ms；
 * - 所有**无限循环**动画（呼吸点、shimmer）先过 [LocalKaiMotionEnabled]，
 *   系统「移除动画」时静止（有限 tween/spring 系统会自动处理）。
 */
object KaiMotion {

    // ---- 时长（tween 场景；交互 ≤200ms，入场 ≤300ms）----
    const val FAST_MS = 120
    const val BASE_MS = 200
    const val PAGE_MS = 280
    const val PAGE_EXIT_MS = 220
    const val STAGGER_MS = 35
    const val SHEET_MS = 300
    const val SHEET_EXIT_MS = 240
    const val BREATH_MS = 2000
    const val SHIMMER_MS = 1500

    // ---- 曲线（M3 语义曲线，替换旧的 FastOutSlowIn）----
    /** 页面转场 / 较大位移的进入（M3 Emphasized）。 */
    val emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    /** 减速进入（sheet / 展开）。 */
    val decelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)

    /** 加速离开。 */
    val accelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

    // ---- 弹簧（M3 Expressive Standard 参数；damping=1.0 表示不回弹）----
    /** 展开/收起、位移（默认首选）。 */
    fun <T> spatialFast(): SpringSpec<T> = spring(dampingRatio = 0.9f, stiffness = 1400f)

    /** 卡片/页面级位移。 */
    fun <T> spatialDefault(): SpringSpec<T> = spring(dampingRatio = 0.9f, stiffness = 700f)

    /** 全屏/大面积转场（谨慎使用）。 */
    fun <T> spatialSlow(): SpringSpec<T> = spring(dampingRatio = 0.9f, stiffness = 300f)

    /** 按压、选中、alpha 小反馈（绝不回弹）。 */
    fun <T> effectsFast(): SpringSpec<T> = spring(dampingRatio = 1f, stiffness = 3800f)

    /** 颜色/透明度常规变化。 */
    fun <T> effectsDefault(): SpringSpec<T> = spring(dampingRatio = 1f, stiffness = 1600f)

    /** 大块淡入淡出。 */
    fun <T> effectsSlow(): SpringSpec<T> = spring(dampingRatio = 1f, stiffness = 800f)

    /** 按钮按下的收缩（effects fast）。 */
    fun <T> press(): SpringSpec<T> = spring(dampingRatio = 1f, stiffness = 3800f)

    /** 按钮松开的回弹（spatial，允许一丝 overshoot，观感更"有生命"）。 */
    fun <T> release(): SpringSpec<T> = spring(dampingRatio = 0.6f, stiffness = 800f)

    // ---- 常用组合 ----
    /** 页面入场：fade + 轻微纵向位移。 */
    fun pageEnterFade(): FiniteAnimationSpec<Float> =
        tween(durationMillis = PAGE_MS, easing = emphasized)

    fun pageExitFade(): FiniteAnimationSpec<Float> =
        tween(durationMillis = PAGE_EXIT_MS, easing = accelerate)
}

/**
 * 自绘动画（无限循环：呼吸点 / shimmer / 错峰入场）的总开关。
 *
 * 有限动画（tween/spring）由系统 `MotionDurationScale` 自动降级，不需要这个开关；
 * 但无限循环动画不会自动停，所以统一读 [android.provider.Settings.Global.ANIMATOR_DURATION_SCALE]。
 * 注意：**不要**用 AccessibilityManager 判断「移除动画」，它只反映无障碍服务开关。
 */
val LocalKaiMotionEnabled = compositionLocalOf { true }

@Composable
fun kaiMotionEnabled(): Boolean = LocalKaiMotionEnabled.current
