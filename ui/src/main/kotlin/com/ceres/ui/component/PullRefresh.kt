package com.ceres.ui.component

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp


@Composable
fun PullRefreshHost(
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    label: String = "下拉刷新",
    previewDragPx: Float? = null,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val thresholdPx = with(density) { PULL_THRESHOLD_DP.dp.toPx() }
    val showMinPx = with(density) { PULL_SHOW_MIN_DP.dp.toPx() }
    val maxPullPx = with(density) { PULL_MAX_DP.dp.toPx() }
    var dragPx by remember { mutableFloatStateOf(previewDragPx ?: 0f) }
    val currentRefresh by rememberUpdatedState(onRefresh)
    val currentEnabled by rememberUpdatedState(enabled)

    val connection = remember(thresholdPx, maxPullPx) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // 往回拉（手指朝上）时先缩回指示器；缩回的这部分**吃掉**，不再给列表，
                // 否则会出现"指示器还在、列表也同时滚"的双动。
                if (available.y < 0f && dragPx > 0f) {
                    val take = available.y.coerceAtLeast(-dragPx)
                    dragPx += take
                    if (dragPx < 0f) dragPx = 0f
                    return Offset(0f, take)
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                // 只认手指正在拖动的量（UserInput）。惯性/回弹（SideEffect）在列表滑到顶时


                if (!currentEnabled || !pullDeltaAccepted(source, available.y)) return Offset.Zero
                // 子容器已到顶才可能剩下正的 y（见类注释）。累计 + 阻尼，并**全部消费**：
                // 不消费的话会触发系统的 overscroll 光晕，和我们的指示器叠成两个反馈。
                dragPx = (dragPx + available.y * PULL_DAMPING).coerceAtMost(maxPullPx)
                return Offset(0f, available.y)
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (currentEnabled && pullShouldTrigger(dragPx, thresholdPx, atTop = true, enabled = true)) {
                    dragPx = 0f
                    currentRefresh()

                    return Velocity(0f, available.y)
                }
                dragPx = 0f
                return Velocity.Zero
            }
        }
    }

    // 指示器位移：拖动时跟手（1:1，阻尼已在累计阶段做过），复位时用 spring（不是无限动画，
    // 也就不违反 `Motion.kt:177` 那条"别为了好看挂常驻动画"的纪律）。
    //
    // A-08：**不在组合期解包**这个动画 State。改前 `val settled by animateFloatAsState(...)` 在组合期
    // 读值 —— 松手回弹的 spring 每帧都让 PullRefreshHost 重组一次，于是 `content()`（自选/个股页的
    // 整段 LazyColumn DSL）每帧重执行一遍。现在组合期只创建 State；位移/透明度在 graphicsLayer 的
    // 绘制期 lambda 里读，可见性/过阈值两个布尔交给子作用域 `PullHint` 的 derivedStateOf ——
    // 动画期间 content() 组合计数 == 0（判据见 MotionValueProbe）。
    val settledState = animateFloatAsState(
        targetValue = if (previewDragPx != null) previewDragPx else dragPx,
        animationSpec = spring(stiffness = 600f, dampingRatio = 0.9f),
        label = "pull",
    )

    Box(modifier.fillMaxWidth().nestedScroll(connection)) {
        content()
        PullHint(
            settled = settledState,
            thresholdPx = thresholdPx,
            showMinPx = showMinPx,
            isRefreshing = isRefreshing,
            enabled = currentEnabled,
            label = label,
            // 药丸要落在状态栏下面：各页已 enableEdgeToEdge，若不避状态栏，6dp 的顶端

            indicatorBase = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 6.dp),
        )
    }
}

/**
 * A-08：下拉指示器的独立子作用域。
 *
 * 为什么单列一个 @Composable（而不是写在 PullRefreshHost 的 Box 里）：父级若在组合期读动画值，
 * 重组会重跑父体并**重新调用 `content()` lambda**；挪到这里后，状态读发生在子作用域，
 * 动画期间只失效本函数（显示/隐藏、armed 翻转时各重组一次），父体与 `content()` 不再执行。
 */
@Composable
private fun PullHint(
    settled: State<Float>,
    thresholdPx: Float,
    showMinPx: Float,
    isRefreshing: Boolean,
    enabled: Boolean,
    label: String,
    indicatorBase: Modifier,
) {
    // derivedStateOf：只有布尔结果真的翻转（过 showMinPx / 过阈值）才重组本子作用域；
    // 回弹动画的每一帧 settled 都在变，但这两个布尔在大部分帧里不变。
    val visible by remember(isRefreshing, enabled, showMinPx) {
        derivedStateOf { pullHintVisible(settled.value, showMinPx, isRefreshing, enabled) }
    }
    if (!visible) return
    val armed by remember(enabled, thresholdPx) {
        derivedStateOf { pullShouldTrigger(settled.value, thresholdPx, atTop = true, enabled) }
    }
    PullIndicator(
        // 刷新中固定显示一条，避免"刷新中却缩回去了"的错觉；progress 只用于过阈值加粗
        progress = if (isRefreshing || armed) 1f else 0f,
        text = when {
            isRefreshing -> "${label}中…"
            armed -> "松开$label"
            else -> label
        },
        modifier = indicatorBase.graphicsLayer {
            val settled = settled.value
            // 位移只到阈值高度，再多就顶出屏幕（同时保持指示器"跟手"的直觉）
            translationY = settled.coerceAtMost(thresholdPx * 1.2f)
            alpha = (settled / (thresholdPx * 0.6f)).coerceIn(0f, 1f)
        },
    )
}


@Composable
private fun PullIndicator(progress: Float, text: String, modifier: Modifier = Modifier) {
    OsPill(
        text = text,
        modifier = modifier,
        emphasized = progress >= 1f,
    )
}

/** 阈值（dp）：过 72dp 松手才触发。 */
private const val PULL_THRESHOLD_DP = 72f


private const val PULL_SHOW_MIN_DP = 8f

/** 最大下拉位移（dp）：10 倍阈值足够表达"再拉也不会有更多"，同时不让指示器飞出屏幕。 */
private const val PULL_MAX_DP = 720f

/** 阻尼：手指位移 × 0.55 = 指示器位移。 */
private const val PULL_DAMPING = 0.55f

/**
 * "松手是否算一次刷新"的**唯一判据**（探针直接调它，UI 也调它）。
 *
 * 单独抽出来的理由：这是整套手势里唯一会产出"动作"的地方，也是最容易被改坏的地方
 * （阈值改了、atTop 判反了、disabled 时还触发）。UI 里三处（onPreFling / armed / 文案）都读它，
 * 探针里三条断言也读它 —— 一处判据，不会出现"UI 与探针各说一套"。
 */
fun pullShouldTrigger(dragPx: Float, thresholdPx: Float, atTop: Boolean, enabled: Boolean): Boolean =
    enabled && atTop && thresholdPx > 0f && dragPx >= thresholdPx


fun pullDeltaAccepted(source: NestedScrollSource, availableY: Float): Boolean =
    source == NestedScrollSource.UserInput && availableY > 0f

/** 药丸是否显示：刷新中必显；否则必须超过 [showMinPx]（避免到顶/微动就弹）。 */
fun pullHintVisible(dragPx: Float, showMinPx: Float, isRefreshing: Boolean, enabled: Boolean): Boolean =
    enabled && (isRefreshing || dragPx > showMinPx)
