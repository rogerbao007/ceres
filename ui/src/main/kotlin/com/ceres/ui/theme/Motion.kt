package com.ceres.ui.theme

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.ContentTransform
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/*
 * 动效令牌 + 可复用包装器。
 *
 * **落地现状（UI 审计 UI-B-119 的整改）**：下面那份 NeriPlayer 清单是"参照物"，不是"实现说明"。
 * 已落地：按压缩放 `Modifier.pressScale`（指标页/旧量化屏在用）、`Motion.durations/easings` 令牌、
 * `tweenShort/tweenMedium/staggerDelay`（REDUCED 时归零，见 `reduced()`）。
 * **未落地（有意）**：详情页 push/pop 的 slide 过渡 —— `App.kt` 全库没有 `AnimatedContent`，
 * 页面切换是硬切（金融界面优先"不跳帧"，200ms 以上位移会被读成卡）。
 * 所以：**别把上面清单当现状读**；要补过渡就在 `App.kt` 的导航处加一处 `AnimatedContent`
 * 并复用这里的令牌，不要各页自己写。
 *
 * 来源：NeriPlayer 的动效语言（源码实测，非猜）：
 *   - tab 之间**不做过渡**（EnterTransition.None）——切 tab 是零延迟的，只有详情页才滑；
 *   - 详情 push = slideInVertically 220ms / pop = 240ms，Clean 用 Emphasized(0.2,0,0,1)，
 *     Material 用 FastOutSlowInEasing；底下的 tab 层同时缩到 0.98（DRAWER_RECESSED_CONTENT_SCALE）；
 *   - 按压缩放 spring(dampingRatio = 1, stiffness = 1000) —— 快到感觉不到弹，只感觉"贴手"；
 *   - 主题换色 420ms；
 *   - 行入场 fadeIn(tween(120))，详情页元素 fadeIn(220, delay 90) + scaleIn(0.92)；
 *   - 列表重排用 Modifier.animateItem()（Compose 内建，只跑 placement 动画）。
 * 我们的取值：比它更快一档（金融界面 200ms 以上的滑动会让人觉得"卡"），并把所有
 * 连续/入场动画都压到 `graphicsLayer` / `drawBehind` 这两个**绘制期 lambda** 里读状态——
 * 见下面每个包装器的注释。
 */

object Motion {

    /** 时长（毫秒）。钱在跳，所以整体比 NeriPlayer 快一档。 */
    object durations {
        const val instant = 0
        const val fast = 120          // 按下反馈、fade out、图标切换
        const val short = 200         // 默认位移/交叉淡入
        const val medium = 320        // 卡片展开、图表周期切换
        const val long = 520          // 整屏换场（少用）
        const val colorChange = 420   // 与 NeriPlayer 的换色时长一致
        const val staggerStep = 30    // 列表项入场间隔
        const val staggerMax = 8      // 只晕染前 8 项：第 9 项以后延迟封顶，否则长列表要等 1s+
        const val flash = 220         // heartbeat 圆环衰减（"点"）：见 Modifier.heartbeat
        const val flashQuote = 700    // 行情数字底闪一次（"面"）：见 component/PriceFlash.kt
        const val flashRise = 160     // 底闪升到峰值的时长，其余 540ms 用 decelerate 回落
    }

    /**
     * 缓动。`standard` = NeriPlayer 的 Emphasized：起步快、尾段长，是"材质"感的来源。
     * 别改成 AccelerateDecelerate —— 那会让 200ms 的滑动看起来在"拖"。
     */
    object easings {
        val standard: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
        val decelerate: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
        val accelerate: Easing = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
        val smoothInOut: Easing = CubicBezierEasing(0.45f, 0f, 0.15f, 1f)
    }

    /** 弹簧。press 无回弹（damping 1.0）：数字界面里回弹会被误读成"刷新了两次"。 */
    object springs {
        val page: SpringSpec<Float> = spring(dampingRatio = 0.86f, stiffness = 380f)
        val press: SpringSpec<Float> = spring(dampingRatio = 1f, stiffness = 1000f)
        val snappy: SpringSpec<Float> = spring(dampingRatio = 0.8f, stiffness = 700f)
        val bouncy: SpringSpec<Float> = spring(dampingRatio = 0.7f, stiffness = 460f)
    }

    /** 常用 spec 的快捷方式，省得每处都写 tween(...)。 */
    fun <T> tweenFast(easing: Easing = easings.standard): AnimationSpec<T> =
        tween(durations.fast, easing = easing)

    /**
     * 精简动效（Reduce Motion）判定：**令牌的唯一上游**（UI 审计 UI-B-118）。
     *
     * 以前 `motionLevel` 全库只有一个消费点（个股页报价闪动），设置页却承诺"关掉入场错峰与呼吸动画、
     * 切页更直接"——那是一个说了做不到的开关。现在所有 tween/stagger 都从这里取时长。
     */
    fun reduced(): Boolean = com.ceres.ui.theme.DisplayPrefs.motionLevel == "REDUCED"

    /** 纯函数版（探针直接断言）：reduced 时一律 instant。 */
    fun durationFor(base: Int, reducedMotion: Boolean): Int =
        if (reducedMotion) durations.instant else base

    fun staggerFor(index: Int, reducedMotion: Boolean): Int =
        if (reducedMotion) 0
        else index.coerceIn(0, durations.staggerMax) * durations.staggerStep

    fun <T> tweenShort(easing: Easing = easings.standard): AnimationSpec<T> =
        tween(durationFor(durations.short, reduced()), easing = easing)

    fun <T> tweenMedium(easing: Easing = easings.standard): AnimationSpec<T> =
        tween(durationFor(durations.medium, reduced()), easing = easing)

    /** 第 index 项的入场延迟；超过 staggerMax 后统一按最后一档，长列表不会越滚越慢。 */
    fun staggerDelay(index: Int): Int = staggerFor(index, reduced())
}

/**
 * 按压缩放 0.97。
 *
 * 性能要点：目标值来自 `collectIsPressedAsState()`（按下/抬起才变一次，不进高频重组），
 * 动画值 `scale.value` 只在 **graphicsLayer 的绘制期 lambda** 里读——所以每一帧只标脏
 * 图层（render thread），不触发 composition/layout。等价写法 `Modifier.scale(animateFloatAsState(...).value)`
 * 每帧都会重组一次整个按钮，在自选 60 行的列表里就是 60 次。
 *
 * 用法：
 * ```
 * val src = remember { MutableInteractionSource() }
 * Row(Modifier.pressScale(src).clickable(interactionSource = src, indication = null) { ... })
 * ```
 * 传 null 会内部自建一个（此时 clickable 要自己开 ripple，否则拿不到按压事件）。
 */
@Composable
fun Modifier.pressScale(
    interactionSource: MutableInteractionSource? = null,
    pressedScale: Float = 0.97f,
): Modifier {
    val source = interactionSource ?: remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale = animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = Motion.springs.press,
        label = "pressScale",
    )
    return this.graphicsLayer {
        // 绘制期读 state：只重绘，不重组
        scaleX = scale.value
        scaleY = scale.value
    }
}

/**
 * 列表项入场：淡入 + 上浮 8dp，delay = index * 30ms（封顶 8 项）。
 *
 * 只在该 item 首次进入组合时跑一次（Animatable 由 remember 持有）；
 * LazyColumn 里配合 `key = { it.id }`，滚回去不会重播。alpha/translationY 同样在
 * graphicsLayer 绘制期读值，动画期间零重组。
 *
 * `enabled = false` 用于「重新排序/过滤后不该再入场」的场景。
 */
@Composable
fun Modifier.fadeSlideIn(
    index: Int = 0,
    distance: Dp = 8.dp,
    enabled: Boolean = true,
): Modifier {
    // enabled = false 时直接停在终点（不做动画，也不留 delay）
    val progress = remember { Animatable(if (enabled) 0f else 1f) }
    LaunchedEffect(enabled, index) {
        if (!enabled) {
            progress.snapTo(1f)
        } else {
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = Motion.durations.short,
                    delayMillis = Motion.staggerDelay(index),
                    easing = Motion.easings.decelerate,
                ),
            )
        }
    }
    val distPx = with(LocalDensity.current) { distance.toPx() }
    return this.graphicsLayer {
        val p = progress.value
        alpha = p
        translationY = (1f - p) * distPx
    }
}

/**
 * 行情数字"心跳"：值一变，底闪一次（默认 220ms 衰减），用 `Animatable` 单次播放。
 *
 * 刻意不用 `rememberInfiniteTransition`：无限动画会一直占着一个帧回调，一屏 60 行就是 60 条
 * 常驻动画，GPU/CPU 都在空转。这里只有真的变了才跑 220ms。
 *
 * `trigger` 传价格（Double）或任意会变的 key；首帧不闪（记录初始值后跳过）。
 * 绘制在 `drawBehind` 里完成，且只画一个圆角矩形，没有对象分配（Color 是 value class，
 * CornerRadius 用预先算好的 px 直接构造）。
 */
@Composable
fun Modifier.heartbeat(
    trigger: Any?,
    color: Color,
    radius: Dp = 4.dp,
    peakAlpha: Float = 0.22f,
): Modifier {
    val flash = remember { Animatable(0f) }
    var lastSeen by remember { mutableStateOf(trigger) }
    LaunchedEffect(trigger) {
        // 首帧只记基准，不闪（否则每个数字一进屏就集体闪一下）
        if (lastSeen == trigger) return@LaunchedEffect
        lastSeen = trigger
        flash.snapTo(1f)
        flash.animateTo(
            targetValue = 0f,
            animationSpec = tween(Motion.durations.flash, easing = Motion.easings.decelerate),
        )
    }
    val rPx = with(LocalDensity.current) { radius.toPx() }
    return this.drawBehind {
        val a = flash.value
        if (a > 0.01f) {
            drawRoundRect(
                color = color.copy(alpha = peakAlpha * a),
                cornerRadius = CornerRadius(rPx, rPx),
            )
        }
    }
}

/**
 * 页面/周期切换：横向滑入 + 交叉淡入（NeriPlayer 的详情换场是纵向，这里改成横向，
 * 因为我们的"周期切换"是同一屏内部的分支变化，纵向会跟图表上下手势打架）。
 *
 * 位移量默认 8% 屏宽——足够读出方向，又不至于让数字列横移太多（数字横移会被读成"重排"）。
 * `SizeTransform(clip = false)` 让高度不同的两个状态平滑过渡（分时图 228dp vs 日K 320dp）。
 */
@Composable
fun <T> OsAnimatedContent(
    targetState: T,
    modifier: Modifier = Modifier,
    slideFraction: Float = 0.08f,
    durationMs: Int = Motion.durations.short,
    content: @Composable (T) -> Unit,
) {
    AnimatedContent(
        targetState = targetState,
        modifier = modifier,
        transitionSpec = {
            val forward = (targetState.hashCode() - initialState.hashCode()) >= 0
            val dir = if (forward) 1 else -1
            // 用 ContentTransform 直接构造（`using` 在 MPP 的 compose.animation 里符号不齐，
            // 直接给 sizeTransform 更稳，两端一致）
            ContentTransform(
                targetContentEnter = slideInHorizontally(
                    animationSpec = tween(durationMs, easing = Motion.easings.decelerate),
                ) { w -> (w * slideFraction * dir).toInt() } +
                    fadeIn(tween(durationMs, easing = Motion.easings.standard)),
                initialContentExit = slideOutHorizontally(
                    animationSpec = tween(Motion.durations.fast, easing = Motion.easings.standard),
                ) { w -> (-w * slideFraction * dir).toInt() } +
                    fadeOut(tween(Motion.durations.fast)),
                sizeTransform = SizeTransform(clip = false),
            )
        },
        label = "OsAnimatedContent",
    ) { state ->
        content(state)
    }
}
