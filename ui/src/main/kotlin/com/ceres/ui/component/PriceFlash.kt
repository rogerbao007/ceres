package com.ceres.ui.component

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.ui.theme.Motion
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.OsShapes



/** 一次值变化应该怎么处理。 */
enum class FlashAction {
    /** 什么都不做（平盘、冷却中、gap 模式）。 */
    NONE,

    /** 起一次完整底闪（升 + 落）。 */
    START,

    /** 正在闪：只更新数字，不动画。 */
    KEEP,

    /** 方向翻转且仍在上升段：只换颜色，不重放上升沿。 */
    RECOLOR,
}

/** 默认峰值不透明度。见文件头的实测表。 */
const val FLASH_PEAK_ALPHA = 0.20f

/**
 * hero 位（个股页大价格）的峰值不透明度。
 *
 * 降档的实测依据（1080×2400 盘中截图取样）：hero 底闪覆盖 240×33dp（列表行 64×16dp 的 4 倍面积），
 * 0.20 时整片底色是 `(60,38,41)`，在近黑页面上像一条红警示带；0.12 时是 `(45,30,34)`，
 * 仍能被余光捕捉，但不再抢"涨跌停/预警"的语义位。列表行保持 0.20 不动。
 */
const val FLASH_PEAK_ALPHA_HERO = 0.12f

/**
 * 底闪的决策状态机。**纯逻辑**，不依赖 Compose，便于单测：
 *
 * ```
 * val t = FlashTracker()          // duration 700 + cooldown 200 => 900ms 一个完整周期
 * t.decide(nowMs = 0, dir = 1)     // START
 * t.decide(nowMs = 300, dir = 1)   // KEEP（闪的过程中只改数字）
 * t.decide(nowMs = 800, dir = 1)   // NONE（700..900 是冷却窗）
 * t.decide(nowMs = 950, dir = 1)   // START
 * t.decide(nowMs = 1000, dir = -1) // RECOLOR（起手 50ms 内翻转，只换色）
 * ```
 */
class FlashTracker(
    private val durationMs: Long = Motion.durations.flashQuote.toLong(),
    private val cooldownMs: Long = 200L,
    private val burstWindowMs: Long = 1_000L,
    private val burstLimit: Int = 4,
    private val gapQuietMs: Long = 800L,
    private val flipWindowMs: Long = 250L,
) {
    private var lastStartMs = Long.MIN_VALUE / 4
    private var lastDir = 0
    private var gapUntilMs = Long.MIN_VALUE / 4
    private val events = ArrayDeque<Long>()

    /** 当前是否处在 gap（静默）模式，预览/测试用。 */
    val inGap: Boolean get() = gapUntilMs > 0L

    fun decide(nowMs: Long, dir: Int): FlashAction {
        // 平盘：不闪，也不计入频次
        if (dir == 0) return FlashAction.NONE

        // 频次统计必须包含"闪的过程中"的变化，否则 100ms 抖 5 次时每一次都落进 KEEP 分支、
        // 永远凑不满 burstLimit，gap 模式形同虚设（实测踩过）。
        prune(nowMs)
        events.addLast(nowMs)

        // gap 静默期：一律不闪（数字照常更新）
        if (nowMs < gapUntilMs) return FlashAction.NONE

        // 3) 1s 内变化 ≥ burstLimit 次 → 进 gap，静默 gapQuietMs 后恢复
        if (events.size >= burstLimit) {
            gapUntilMs = nowMs + gapQuietMs
            events.clear()
            return FlashAction.NONE
        }

        val since = nowMs - lastStartMs

        // 1) 正在闪：只改数字；方向翻转的早期（<250ms）只换颜色不重放上升沿
        if (since in 0 until durationMs) {
            return if (dir != lastDir && lastDir != 0 && since < flipWindowMs) {
                lastDir = dir
                FlashAction.RECOLOR
            } else {
                FlashAction.KEEP
            }
        }

        // 2) 冷却 200ms
        if (since in durationMs until (durationMs + cooldownMs)) return FlashAction.NONE

        lastStartMs = nowMs
        lastDir = dir
        return FlashAction.START
    }

    private fun prune(nowMs: Long) {
        while (events.isNotEmpty() && nowMs - events.first() > burstWindowMs) events.removeFirst()
    }
}

/**
 * 给任意内容加"值变化时底闪一层"的修饰。绘制发生在自身边界内，不会撑开布局。
 *
 * @param value 用来判定"变了"的键；Compose 用 equals 比较，`Double` 价格直接传即可。
 * @param direction `1` 涨 / `-1` 跌 / `0` 平（不闪）/ `null` 未知（不闪）。
 * @param color 该方向的语义色（`pal.up` / `pal.down`），**不是**方向色本身。
 * @param enabled 关掉后完全不动画（`DisplayPrefs.motionLevel == "REDUCED"` 时由调用方传 false）。
 */
@Composable
fun Modifier.priceFlash(
    value: Any?,
    direction: Int?,
    color: Color,
    enabled: Boolean = true,
    peakAlpha: Float = FLASH_PEAK_ALPHA,
    cornerRadius: Dp = 6.dp,
): Modifier {
    if (!enabled) return this
    // 底色必须与所在卡片的底色一致，否则"归零"时会留一块颜色不同的矩形
    val surface = MaterialTheme.colorScheme.surfaceContainerLow
    val anim = remember { Animatable(0f) }
    val tracker = remember { FlashTracker() }
    var tint by remember { mutableStateOf(color) }

    LaunchedEffect(value, direction, enabled) {
        val dir = direction ?: 0
        if (dir == 0) {
            // 平盘：把残余闪完，不新起
            return@LaunchedEffect
        }
        when (tracker.decide(System.currentTimeMillis(), dir)) {
            FlashAction.START -> {
                tint = color
                anim.snapTo(0f)
                anim.animateTo(1f, tween(Motion.durations.flashRise, easing = Motion.easings.decelerate))
                anim.animateTo(
                    0f,
                    tween(Motion.durations.flashQuote - Motion.durations.flashRise, easing = Motion.easings.standard),
                )
            }

            FlashAction.RECOLOR -> {
                tint = color
                anim.snapTo(1f)
                anim.animateTo(
                    0f,
                    tween(Motion.durations.flashQuote - Motion.durations.flashRise, easing = Motion.easings.standard),
                )
            }

            FlashAction.KEEP, FlashAction.NONE -> Unit
        }
    }

    // 峰值色预先合成成不透明色，再与底色插值 —— 逐帧只算一个 lerp，没有任何 alpha 合成，
    // 绕开 skiko"半透明 drawRoundRect 被画成实色"的老坑。
    val peakColor = remember(tint, surface, peakAlpha) { tint.copy(alpha = peakAlpha).compositeOver(surface) }
    return this.drawBehind {
        val a = anim.value
        if (a > 0f) {
            val r = cornerRadius.toPx()
            drawRoundRect(
                color = lerp(surface, peakColor, a),
                cornerRadius = CornerRadius(r, r),
            )
        }
    }
}

/**
 * 带内边距的底闪容器（价格 + 涨跌幅放一起闪，别只闪价格）。
 * `Row(Modifier.priceFlashBox(...)) { NumText(...); Spacer(6.dp); PctText(...) }`
 */
@Composable
fun Modifier.priceFlashBox(
    value: Any?,
    direction: Int?,
    color: Color,
    enabled: Boolean = true,
    padding: PaddingValues = PaddingValues(horizontal = 4.dp, vertical = 1.dp),
): Modifier = this
    .priceFlash(value, direction, color, enabled)
    .padding(padding)

/**
 * hero 位（个股页 34sp 大价格）专用的底闪。
 *
 * 与列表行的区别只有两点，但都不能省：
 *  1. **峰值 0.12 而不是 0.20** —— hero 的面积是列表行的 4 倍（实测 240×33dp），
 *     同样 α 铺在这么大一片上，读起来是"警示带"而不是"刚变过"。
 *  2. **内边距收紧到 6/2** —— 让底色贴着数字，别把右边的「实时 · 3s」也罩进去。
 *
 * 调用方只需把 `.priceFlashBox(...)` 换成 `.priceFlashHero(...)`，其余参数一致。
 */
@Composable
fun Modifier.priceFlashHero(
    value: Any?,
    direction: Int?,
    color: Color,
    enabled: Boolean = true,
    padding: PaddingValues = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
): Modifier = this
    .priceFlash(
        value = value,
        direction = direction,
        color = color,
        enabled = enabled,
        peakAlpha = FLASH_PEAK_ALPHA_HERO,
        cornerRadius = 10.dp,
    )
    .padding(padding)

// ---------------------------------------------------------------- 预览

/**
 * 静态样张（预览名 `priceflash` / `light-priceflash`）：不给动画，直接把四种状态的峰值色摆出来，
 * 因为抓图时动画帧不确定。左列"涨"（pal.up），右列"跌"（pal.down）。
 */
@Composable
fun PriceFlashDemo(name: String = "priceflash") {
    val light = name.startsWith("light")
    com.ceres.ui.theme.AppTheme(darkTheme = !light, upIsRed = true) {
        val pal = Pal.current
        val card = MaterialTheme.colorScheme.surfaceContainerLow
        val muted = MaterialTheme.colorScheme.onSurfaceVariant
        Column(
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("涨跌底闪（只闪底，不闪字）", fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(
                "峰 α=0.26 · 700ms（升 160 + 落 540）· 文字始终是涨跌色。抓图时动画帧不确定，" +
                    "所以下面直接把三个时刻画出来。",
                style = MaterialTheme.typography.labelSmall,
                color = muted,
            )
            listOf(
                Triple("涨（pal.up）", pal.up, 1),
                Triple("跌（pal.down）", pal.down, -1),
            ).forEach { (title, color, dir) ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(OsShapes.card)
                        .background(card)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        title + " · 方向 dir=" + dir,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        listOf(
                            "静止 0%" to 0f,
                            "峰值 100%" to 1f,
                            "回落 45%" to 0.45f,
                        ).forEach { (cap, progress) ->
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(cap, style = MaterialTheme.typography.labelSmall, color = muted)
                                FlashSample("268.42", "+1.24%", color, progress)
                            }
                        }
                    }
                }
            }
            Text(
                "反癫痫：闪中只改数字 · 200ms 冷却 · 1s≥4 次进 gap 静默 800ms · 方向翻转 250ms 内只切色",
                style = MaterialTheme.typography.labelSmall,
                color = muted,
            )
        }
    }
}

/** 单帧样张：`progress` 0 = 无闪，1 = 峰值（直接合成，不走动画）。 */
@Composable
private fun FlashSample(price: String, pct: String, color: Color, progress: Float) {
    val surface = MaterialTheme.colorScheme.surfaceContainerLow
    val peak = color.copy(alpha = FLASH_PEAK_ALPHA).compositeOver(surface)
    val bg = lerp(surface, peak, progress)
    Row(
        Modifier
            .clip(OsShapes.badge)
            .background(bg)
            .padding(horizontal = 4.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            price,
            style = MaterialTheme.typography.titleMedium,
            color = color,
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.sp,
            maxLines = 1,
            softWrap = false,
        )
        Spacer(Modifier.width(4.dp))
        Text(
            pct,
            style = MaterialTheme.typography.labelMedium,
            color = color,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * 反癫痫规则的离线自检：两条独立时间线，逐条断言 `decide()` 的返回。
 *
 * 分两条是因为 gap 的判据是"1s 内 ≥4 次变化"——把 A 的各步挤在一起会误触发它。
 * 预览名 `priceflash` 时会把结果打到 stdout（`FLASH-TRACE: ...`），可直接 grep。
 */
fun flashTraceCheck(): List<String> {
    val a = FlashTracker()
    val stepsA = listOf(
        Triple(0L, 1, FlashAction.START),
        Triple(300L, 1, FlashAction.KEEP),        // 闪的过程中只改数字
        Triple(800L, 1, FlashAction.NONE),        // 700..900 冷却窗
        Triple(2_000L, 1, FlashAction.START),
        Triple(2_100L, -1, FlashAction.RECOLOR),  // 起手 100ms 内翻转 → 只换色
        Triple(2_400L, 1, FlashAction.KEEP),
        Triple(3_500L, 1, FlashAction.START),
    )
    val b = FlashTracker()
    val stepsB = listOf(
        Triple(0L, 1, FlashAction.START),
        Triple(100L, 1, FlashAction.KEEP),
        Triple(200L, 1, FlashAction.KEEP),
        Triple(300L, 1, FlashAction.NONE),        // 1s 内第 4 次 → 进 gap（静默到 1100）
        Triple(900L, -1, FlashAction.NONE),       // gap 中
        Triple(1_100L, -1, FlashAction.START),    // 静默 800ms 后恢复
    )
    fun run(tag: String, tracker: FlashTracker, steps: List<Triple<Long, Int, FlashAction>>) =
        steps.map { (now, dir, want) ->
            val got = tracker.decide(now, dir)
            val mark = if (got == want) "ok" else "MISMATCH(want $want)"
            "$tag t=${now}ms dir=$dir -> $got  $mark"
        }
    return run("A", a, stepsA) + run("B", b, stepsB)
}
