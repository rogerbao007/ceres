package com.ceres.data.perf

import java.util.concurrent.Callable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Squarified treemap 布局（热力图用）。
 *
 * 为什么放进 data 层：这是**纯计算**（给定权重和矩形，算出每个格子的位置），
 * 和 Compose 的绘制无关，所以可以脱开 UI 单独做基准，也方便并行。
 *
 * 并行的边界在哪：squarify 在**同一层**里是顺序相关的（每一步要看剩余面积才能决定
 * "这一行塞几个"），但**不同父分组之间完全独立**。热力图正好是"12 个行业 → 每个行业里若干只票"，
 * 所以并行按分组切，组内仍串行 —— 这是唯一正确的并行粒度，把一组内部强行拆开只会算出错的矩形。
 */
object TreemapLayout {

    data class Item(val key: String, val weight: Double, val group: String = "")
    data class Rect(val key: String, val x: Float, val y: Float, val w: Float, val h: Float)

    /**
     * 单层 squarify：按权重降序，逐行放置；每一行选"让本行最长边/最短边最接近 1"的那一段。
     *
     * 面积换算：`scale = 容器面积 / 总权重`，每个格子的面积 = 权重 × scale，
     * 所以**所有格子面积之和严格等于容器面积**（bench 里的 check() 就是在验证这一点）。
     */
    fun squarify(items: List<Item>, x: Float, y: Float, w: Float, h: Float, out: MutableList<Rect>) {
        if (items.isEmpty() || w <= 0f || h <= 0f) return
        val list = items.filter { it.weight > 0 }.sortedByDescending { it.weight }
        if (list.isEmpty()) return
        val totalWeight = list.sumOf { it.weight }
        if (totalWeight <= 0.0) return
        val scale = (w.toDouble() * h) / totalWeight

        var rx = x
        var ry = y
        var rw = w
        var rh = h
        var i = 0
        while (i < list.size && rw > 0.01f && rh > 0.01f) {
            var end = i + 1
            var best = worstRatio(list, i, end, rw, rh, scale)
            while (end < list.size) {
                val r2 = worstRatio(list, i, end + 1, rw, rh, scale)
                if (r2 > best) break
                end++
                best = r2
            }
            val row = list.subList(i, end)
            val rowArea = row.sumOf { it.weight } * scale
            if (rw >= rh) {
                // 顶部横条：条高 = 行面积 / 当前宽度
                val rowH = (rowArea / rw).toFloat().coerceAtMost(rh)
                var px = rx
                for (it in row) {
                    val iw = if (rowH <= 0f) 0f else ((it.weight * scale) / rowH).toFloat()
                    out.add(Rect(it.key, px, ry, iw, rowH))
                    px += iw
                }
                ry += rowH
                rh -= rowH
            } else {
                // 左侧竖条
                val rowW = (rowArea / rh).toFloat().coerceAtMost(rw)
                var py = ry
                for (it in row) {
                    val ih = if (rowW <= 0f) 0f else ((it.weight * scale) / rowW).toFloat()
                    out.add(Rect(it.key, rx, py, rowW, ih))
                    py += ih
                }
                rx += rowW
                rw -= rowW
            }
            i = end
        }
    }

    /** 这一行的最坏长宽比：条厚 t = 行面积/条长，每格长 = 面积/t。 */
    private fun worstRatio(items: List<Item>, from: Int, to: Int, w: Float, h: Float, scale: Double): Double {
        val row = items.subList(from, to)
        val rowArea = row.sumOf { it.weight } * scale
        if (rowArea <= 0.0) return Double.MAX_VALUE
        val side = (if (w >= h) w else h).toDouble()
        val thick = rowArea / side
        if (thick <= 0.0) return Double.MAX_VALUE
        var worst = 0.0
        for (it in row) {
            val len = (it.weight * scale) / thick
            if (len <= 0.0) return Double.MAX_VALUE
            val ratio = max(thick / len, len / thick)
            if (ratio > worst) worst = ratio
        }
        return worst
    }

    /** 串行：所有格子算在一个矩形里（旧热力图的画法）。 */
    fun layout(items: List<Item>, w: Float, h: Float): List<Rect> {
        val out = ArrayList<Rect>(items.size)
        squarify(items, 0f, 0f, w, h, out)
        return out
    }

    /** 按分组并行：外层 12 个行业，内层各自 squarify，容器按分组权重切。 */
    fun layoutByGroup(items: List<Item>, w: Float, h: Float, threads: Int = Pools.cores): List<Rect> {
        val groups = items.groupBy { it.group }
        if (groups.size <= 1 || threads <= 1) return layout(items, w, h)
        val order = groups.entries.sortedByDescending { e -> e.value.sumOf { it.weight } }
        val boxes = ArrayList<Rect>(order.size)
        squarify(
            order.map { Item(it.key, it.value.sumOf { i -> i.weight }) },
            0f, 0f, w, h, boxes,
        )
        val out = java.util.Collections.synchronizedList(ArrayList<Rect>(items.size))
        val pool = Pools.decodePool
        val tasks = order.mapIndexed { idx, e ->
            val box = boxes.firstOrNull { it.key == e.key } ?: return@mapIndexed null
            Callable {
                val local = ArrayList<Rect>(e.value.size)
                squarify(e.value, box.x, box.y, box.w, box.h, local)
                out.addAll(local)
            }
        }.filterNotNull()
        pool.invokeAll(tasks)
        return out
    }

    /** 布局校验：所有格子面积和应≈容器面积（±0.5%），且都在容器内 —— bench 用它证明"并行版没算错"。 */
    fun check(rects: List<Rect>, w: Float, h: Float): Pair<Boolean, String> {
        var area = 0.0
        var outside = 0
        for (r in rects) {
            area += r.w.toDouble() * r.h
            if (r.x < -0.5f || r.y < -0.5f || r.x + r.w > w + 0.5f || r.y + r.h > h + 0.5f) outside++
        }
        val target = w.toDouble() * h
        val diff = abs(area - target) / target
        return (diff < 0.005 && outside == 0) to
            (if (diff < 0.005) "面积差 ${"%.2f".format(diff * 100)}%" else "面积差 ${"%.2f".format(diff * 100)}% 超限") +
            " · 越界 $outside 个"
    }
}
