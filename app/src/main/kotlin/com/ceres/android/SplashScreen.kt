package com.ceres.android

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import com.ceres.ui.component.SplashStage
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 冷启动开屏页（1.5.0）—— **时间轴**部分
//

// 顺带把后台渲染（首帧之后的真实布局/取数）挡在这 1.5s 里。
//
// 为什么不用 `androidx.core:core-splashscreen` 的 `setKeepOnScreenCondition`：
//   1. 项目没有这个依赖，为一张开屏页加依赖不值得（前几轮定过「不加依赖」）；
//   2. 系统 SplashScreen 是**静态窗口**：只能放一个图标 + 纯色底，做不了「热力图逐渐显现」

//   3. `setKeepOnScreenCondition` 一直挡住窗口，把首帧渲染也挡在外面，这跟
//      「确保 APP 页面完成后台渲染」正好相反：我们要的是内容在底下先画好，开屏盖在上面。
// 所以选**Compose 内浮层**：内容照常组合/布局/取数，开屏是本进程内画在最上层的 Box。
//
// 120Hz 约定：整个开屏只有 3 个 `Animatable`（clock / fade，图标位移由 clock 派生），
// 它们只在 `graphicsLayer` 与 `Canvas` 的**绘制期**被读，不触发任何重组。
// 逐块显影延迟是按坐标解析式算的，不是 40 个动画对象。
// ─────────────────────────────────────────────────────────────────────────────────────────────


private const val TOTAL_MS = 1500L

/** 热力图扫完的时刻（ms）。剩下的 480ms 用来等 ready。 */
private const val SWEEP_MS = 1020


private const val FADE_MS = 250


private const val MAX_HOLD_MS = 1800L

/**
 * 把内容包一层开屏浮层。
 *
 * @param content 真正的 App 内容（**立即**组合，开屏只是盖在上面 —— 这就是"后台渲染"）
 * @param isReady 首屏是否已经就绪。默认实现是「总是 true」（只等画完两帧）；真机由
 *   MainActivity 传入 [com.ceres.data.perf.StartupSignal.isReady] —— 首屏首轮取数
 *   结算（成功或失败）才算就绪，最长再等到 [MAX_HOLD_MS] 兜底。
 */
@Composable
fun SplashHost(
    content: @Composable () -> Unit,
    isReady: () -> Boolean = { true },
    /** 上次快照的涨跌幅（%），用来给开屏背景热力图上色；空则画不表达涨跌的装饰块。 */
    heatPcts: List<Double> = emptyList(),
) {
    Box(Modifier.fillMaxSize()) {
        content()
        var showing by remember { mutableStateOf(true) }
        if (showing) {
            SplashOverlay(
                isReady = isReady,
                heatPcts = heatPcts,
                onFinished = {
                    showing = false
                    com.ceres.data.perf.StartupSignal.markSplashDone()
                },
            )
        }
    }
}

@Composable
private fun SplashOverlay(
    isReady: () -> Boolean,
    onFinished: () -> Unit,
    heatPcts: List<Double> = emptyList(),
) {
    // 0→1 的全局时钟：驱动热力图扫描 + 图标入场
    val clock = remember { Animatable(0f) }
    // 整体淡出 1→0
    val fade = remember { Animatable(1f) }
    // 内容是否已经出过帧（默认口径）
    var laidOut by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        // 两帧：第一帧完成组合+布局+绘制，第二帧确认没有首帧抖动（字体/图片尺寸回填）
        withFrameNanos { }
        withFrameNanos { }
        laidOut = true
        com.ceres.data.perf.StartupSignal.markFirstFrame()
    }

    LaunchedEffect(Unit) {
        clock.animateTo(1f, tween(SWEEP_MS, easing = LinearEasing))
        val started = System.currentTimeMillis()
        // 扫完 → 等到 1500ms 且内容就绪（最长等 4s）
        while (isActive && System.currentTimeMillis() - started < MAX_HOLD_MS) {
            val waited = System.currentTimeMillis() - started + SWEEP_MS
            if (laidOut && isReady() && waited >= TOTAL_MS) break
            delay(16)
        }
        val elapsed = System.currentTimeMillis() - started + SWEEP_MS
        if (elapsed < TOTAL_MS) delay(TOTAL_MS - elapsed)
        fade.animateTo(0f, tween(FADE_MS, easing = LinearEasing))
        onFinished()
    }

    Box(
        Modifier
            .fillMaxSize()
            // fade 只在绘制期读：不重组
            .graphicsLayer { alpha = fade.value },
    ) {
        SplashStage(progress = clock.value, pcts = heatPcts)
    }
}
