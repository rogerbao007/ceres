package com.ceres.ui.component

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.remember
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import kotlin.math.max
import kotlin.math.min

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 通用 squarified treemap 布局（Bruls / Huizing / van Wijk 1999）。
//
// 它原来埋在 screen/HeatmapScreen.kt 里当私有函数，1.5.0 抽到这里，理由有两个：
//   1. 开屏页要拿同一套算法画背景热力图 —— 同一份代码不能有两个副本，
//      否则"开屏的块和热力图页的块不一样"这种 bug 只能靠肉眼发现；
//   2. 布局是纯函数（输入权重 + 矩形，输出矩形），跟 Compose 无关，天然可测可复用。
//
// 复杂度 O(n log n)，n < 200；所有调用点都在「数据/尺寸变化」时算一次，
// 绝不进逐帧路径（120Hz 下每帧 8.3ms 里不能出现它）。
// ─────────────────────────────────────────────────────────────────────────────────────────────

/** 一个矩形，单位由调用方决定（本项目一律 dp，相对容器左上角）。 */
data class FRect(val x: Float, val y: Float, val w: Float, val h: Float)

/**
 * 把一串权重排成互不重叠、长宽比尽量接近 1 的矩形。
 *
 * @param values 权重（面积占比）。非正值会被当成 1e-9，也就是「给一个近 0 的块」，而不是崩。
 * @param out 追加写入；调用方自己持有 list 可以复用，避免每次布局分配。
 * @return 写进 [out] 的矩形顺序与 [values] 一一对应。
 */
fun squarify(
    values: List<Double>,
    x: Float,
    y: Float,
    w: Float,
    h: Float,
    out: MutableList<FRect>,
) {
    var items = values
    var free = FRect(x, y, w, h)
    while (items.isNotEmpty()) {
        val total = items.sum()
        if (total <= 0.0 || free.w <= 0.01f || free.h <= 0.01f) {
            repeat(items.size) { out.add(FRect(free.x, free.y, 0f, 0f)) }
            return
        }
        val scale = free.w.toDouble() * free.h.toDouble() / total   // 单位权重占的面积
        val shortSide = min(free.w, free.h).toDouble()
        val s2 = shortSide * shortSide

        // 顺着最长边往一行里塞，直到再塞一个会让长宽比变差
        var rowArea = 0.0
        var rowMax = 0.0
        var rowMin = Double.MAX_VALUE
        var rowCount = 0
        var best = Double.MAX_VALUE
        for (v in items) {
            val a = if (v <= 0.0) 1e-9 else v * scale
            val nextArea = rowArea + a
            val nextMax = max(rowMax, a)
            val nextMin = min(rowMin, a)
            val nextWorst = max(s2 * nextMax / (nextArea * nextArea), (nextArea * nextArea) / (s2 * nextMin))
            if (rowCount > 0 && nextWorst > best) break
            rowArea = nextArea; rowMax = nextMax; rowMin = nextMin; rowCount++; best = nextWorst
        }
        if (rowCount <= 0) rowCount = 1
        val row = items.take(rowCount)

        if (free.w >= free.h) {
            val wUsed = (rowArea / free.h).toFloat()
            var cursor = free.y
            for (v in row) {
                val hh = (if (v <= 0.0) 0f else (v * scale / wUsed).toFloat())
                out.add(FRect(free.x, cursor, wUsed, hh))
                cursor += hh
            }
            free = FRect(free.x + wUsed, free.y, free.w - wUsed, free.h)
        } else {
            val hUsed = (rowArea / free.w).toFloat()
            var cursor = free.x
            for (v in row) {
                val ww = (if (v <= 0.0) 0f else (v * scale / hUsed).toFloat())
                out.add(FRect(cursor, free.y, ww, hUsed))
                cursor += ww
            }
            free = FRect(free.x, free.y + hUsed, free.w, free.h - hUsed)
        }
        items = items.drop(rowCount)
    }
}

/**
 * 只画色块的 treemap（无文字、无交互）。
 *
 * 开屏页用它当背景：`reveal` 由外部动画驱动（0 → 1），每块的显影延迟按「离左上角的
 * 归一化距离」算，于是看起来是**斜向扫过**，而不是整块淡入 —— 后者看起来像加载失败。
 *
 * 布局在 **composition** 阶段算（尺寸来自 BoxWithConstraints），`Canvas` 里只做绘制：
 * 逐帧路径上不允许出现 O(n log n) 的布局，哪怕 n 很小。
 *
 * @param tiles 权重 + 颜色；颜色请自带 alpha（调用方已按涨跌幅算好深浅）
 * @param reveal 0..1 全局进度
 * @param maxAlpha 最终整体不透明度上限（开屏页用 0.55，保证压得住图标）
 * @param sweep 扫过范围：0.55 表示前 55% 的时间用来扫，剩余时间所有块已就位
 */

@Composable
fun TreemapBackdrop(
    tiles: List<Pair<Double, Color>>,
    reveal: () -> Float,
    modifier: Modifier = Modifier,
    gutterDp: Float = 1.5f,
    maxAlpha: Float = 1f,
    stagger: Float = 0.30f,
) {
    BoxWithConstraints(modifier) {
        val w = constraints.maxWidth.toFloat()
        val h = constraints.maxHeight.toFloat()
        // 尺寸或数据变了才重排；reveal 变化不会触发它（reveal 是 lambda，不在 key 里）
        val rects = remember(w, h, tiles) {
            val out = ArrayList<FRect>(tiles.size)
            squarify(tiles.map { it.first }, 0f, 0f, w, h, out)
            out
        }
        val cx = w / 2f
        val cy = h / 2f
        val maxR = 0.5f * kotlin.math.sqrt(w * w + h * h)
        // 逐块起跑延迟：越靠中心越早，只算一次（与 reveal 无关）
        val delays = remember(rects, cx, cy, maxR, stagger) {
            FloatArray(rects.size) { i ->
                val r = rects[i]
                val dx = r.x + r.w / 2f - cx
                val dy = r.y + r.h / 2f - cy
                (kotlin.math.sqrt(dx * dx + dy * dy) / maxR).coerceIn(0f, 1f) * stagger
            }
        }
        Canvas(Modifier.fillMaxSize()) {
            val g = gutterDp * density
            val t = reveal()
            for (i in rects.indices) {
                val r = rects[i]
                if (r.w <= g || r.h <= g) continue
                val local = ((t - delays[i]) / (1f - stagger + 0.001f)).coerceIn(0f, 1f)
                val e = local * local * (3f - 2f * local)          // smoothstep
                if (e <= 0.001f) continue
                val c = tiles[i].second
                // 由暗到亮：颜色从纯黑插值到目标色（只 lerp，不乘 alpha，避免"半透明叠黑"发灰）。
                // 1.7.0 曲线：颜色档位 `0.30 + 0.70e`、alpha 用 `sqrt(e)`。

                // 现在 alpha 先起（sqrt 在 e<1 时恒大于 e），颜色后段补足；e=0 时 alpha 仍为 0 → 第一帧纯黑不变。
                val lit = androidx.compose.ui.graphics.lerp(Color.Black, c, 0.30f + 0.70f * e)
                drawRect(
                    color = lit.copy(alpha = c.alpha * kotlin.math.sqrt(e) * maxAlpha),
                    topLeft = Offset(r.x + g / 2f, r.y + g / 2f),
                    size = Size((r.w - g).coerceAtLeast(0.5f), (r.h - g).coerceAtLeast(0.5f)),
                )
            }
        }
    }
}
