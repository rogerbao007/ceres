package com.ceres.ui.chart



data class ChartPoint(
    val price: Double,
    val avg: Double,
    val volume: Double,
    /**
     * 原始时间标签（"09:31" / "11-20 09:31"），横轴按真实时段落点、十字光标读数都靠它。
     *
     * **故意不给默认值**（2026-11-26）：以前它有 `= ""`，于是 `BondScreen` 写成了
     * `ChartPoint(price, avg, volume)` —— 编译通过、图也画出来了，只是整条序列没有时刻，
     * 横轴退回"按点等分"：10:12 的图铺满 09:30→15:00，量柱还变胖。少传一个字段换来一张假图，
     * 代价太大，所以这里强制必填；外部一律用 `chartPointsOf(数据层 points)` 转换。
     */
    val time: String,
)

/**
 * 数据层 `com.ceres.data.TrendPoint` → 图表包 `ChartPoint` 的**唯一**入口。
 *
 * 为什么要有这个函数：数据层 `com.ceres.data.TrendPoint` 与图表层 `ChartPoint` 字段几乎一样，
 * 页面里手写一行 `map { ChartPoint(...) }` 时，只要漏掉一个字段（历史事故就是漏 `time`）
 * 编译器不会报错，运行期只是"轴变得不像时间轴"。三处调用点现在都走这里，
 * `arch-check` 另外禁止 `ui/…` 直接构造 `ChartPoint(`（白名单只有本文件）。
 *
 * 类型名从 `TrendPoint` 改成 `ChartPoint`（2026-11-26）：两者同名时，用 grep 写门禁根本分不清
 * 构造的是哪一层的类型（`ui/data/MockData.kt` 里那些 `TrendPoint(` 都是数据层的，合法）。
 */
fun chartPointsOf(points: List<com.ceres.data.TrendPoint>): List<ChartPoint> =
    points.map { ChartPoint(it.price, it.avg, it.volume, it.time) }

