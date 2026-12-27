package com.ceres.ui.indicator

import com.ceres.data.Bar
import com.ceres.data.perf.ComputePipeline

/**
 * 指标批量计算：把「一次要算 10 个指标」这件事并行化到 `os-compute-*`。
 *
 * 为什么值得并行（原来 `ui/src/main/kotlin/com/ceres/ui/chart/KLineChart.kt:199` 那类写法）：
 * 副图切一次（MACD→KDJ→RSI）就把 5–11 条序列全部在组合线程上重算一遍，每条都是 O(K 线根数)。
 * 这些指标**彼此独立**（都只吃同一份 `List<Bar>`），是最典型的可并行结构：
 * 一条序列一个任务，结果按固定顺序装回，数值与串行逐位一致（每条序列内部仍是一个循环、
 * 累加不跨线程，所以不存在浮点求和顺序改变的问题）。
 *
 * 用法（UI 侧想彻底不占组合线程就用 Async 版）：
 * ```kotlin
 * val pack = remember(bars) { indicatorPack(bars) }                    // 并行但仍在调用线程等结果
 * // 或（推荐）：搬到计算池
 * val pack = rememberLiveData(listOf("pack", bars)) { Result.Ok(indicatorPackAsync(bars)) }
 * ```
 */
data class IndicatorPack(
    val ma: MaPack,
    val boll: Boll,
    val macd: Macd,
    val kdj: Kdj,
    val rsi: RsiPack,
    val dmi: Dmi,
    val atr: List<Double?>,
    val cci: List<Double?>,
    val wr: List<Double?>,
    val obv: List<Double?>,
    val vol: VolPack,
) {
    /** 序列条数（bench/日志用）。 */
    val lineCount: Int
        get() = 4 + 3 + 3 + 3 + 3 + 3 + 1 + 1 + 1 + 1 + 4
}

/** 需要计算的指标名（顺序即任务下标，改动会破坏 bench 的比较基线，别乱动）。 */
private val NAMES = listOf(
    "ma", "boll", "macd", "kdj", "rsi", "dmi", "atr", "cci", "wr", "obv", "vol",
)

/**
 * 一次算出全部指标。[parallel] = false 走原样的串行（bench 与一致性断言用它做对照）。
 *
 * 注意：**每条序列各自完整算完**，绝不做"跨线程分段再拼长度"那种拆法 ——
 * EMA/KDJ/OBV 都是递推的，分段拼会算错。
 */
fun indicatorPack(
    bars: List<Bar>,
    period: Int = 14,
    parallel: Boolean = true,
): IndicatorPack {
    if (bars.isEmpty()) {
        val empty = emptyList<Double?>()
        return IndicatorPack(
            MaPack(empty, empty, empty, empty), Boll(empty, empty, empty), Macd(empty, empty, empty),
            Kdj(empty, empty, empty), RsiPack(empty, empty, empty),
            Dmi(empty, empty, empty, empty), empty, empty, empty, empty,
            VolPack(empty, empty, empty, empty),
        )
    }
    val tasks: List<() -> Any> = listOf(
        { mas(bars) },
        { boll(bars) },
        { macd(bars) },
        { kdj(bars) },
        { rsis(bars) },
        { dmi(bars) },
        { atr(bars, period) },
        { cci(bars, period) },
        { wr(bars, period) },
        { obv(bars) },
        { volPack(bars) },
    )
    val results: List<Any?> = if (!parallel || tasks.size < 2) {
        tasks.map { it() }
    } else {
        ComputePipeline.tasksBlocking(tasks.size, tag = "indicatorPack") { i -> tasks[i]() }
    }
    @Suppress("UNCHECKED_CAST")
    return IndicatorPack(
        ma = results[0] as MaPack,
        boll = results[1] as Boll,
        macd = results[2] as Macd,
        kdj = results[3] as Kdj,
        rsi = results[4] as RsiPack,
        dmi = results[5] as Dmi,
        atr = results[6] as List<Double?>,
        cci = results[7] as List<Double?>,
        wr = results[8] as List<Double?>,
        obv = results[9] as List<Double?>,
        vol = results[10] as VolPack,
    )
}

/**
 * `indicatorPack` 的 suspend 版：把整包计算搬到 `os-compute`，**组合线程一格都不占**。
 * 手指在副图上连点时，切指标不会再顶掉一帧。
 */
suspend fun indicatorPackAsync(bars: List<Bar>, period: Int = 14): IndicatorPack =
    ComputePipeline.mapAsyncBlocking("indicatorPackAsync") { indicatorPack(bars, period, parallel = true) }

/** 多标的批量（板块 500 行画缩略图时用）：结果顺序与入参一致。 */
fun indicatorPackBatch(
    series: List<List<Bar>>,
    period: Int = 14,
    parallel: Boolean = true,
): List<IndicatorPack> {
    if (series.isEmpty()) return emptyList()
    if (!parallel || series.size < 2) return series.map { indicatorPack(it, period, parallel = false) }
    val parts = ComputePipeline.mapBlocking(series, tag = "indicatorPackBatch") { indicatorPack(it, period, true) }
    return parts.map { it ?: indicatorPack(emptyList()) }
}

/** 序列名（日志/UI 提示用）。 */
fun indicatorNames(): List<String> = NAMES

/**
 * 用已经算好的 [IndicatorPack] 装配副图，而不是再吃一遍 `SubIndicator.build(bars)`。
 *
 * 为什么必须这么写：`sub.build(bars)` 内部会**自己**再调 `macd()/kdj()/rsis()/volPack()/dmi()/wr()/cci()/obv()`，
 * 和 `indicatorPack` 完全重复。KLineChart 里如果一边用 pack 画主图 MA/BOLL、一边又 `sub.build(bars)` 画副图，
 * 就等于同一批指标算了两遍（这正是"看起来对、其实白算"的典型）。
 *
 * 本函数逐条照搬 `SubIndicator.build(bars)` 的 title / guides / include / fixedRange / decimals，
 * 只把数值来源换成 pack 里的字段，所以出图结果与原来的 `build(bars)` 像素级一致。
 */
fun SubIndicator.buildFrom(pack: IndicatorPack): SubPane = when (this) {
    SubIndicator.MACD -> SubPane(
        // r7s-08：柱的标签必须带口径。`MACD` 这个词在通达信/东财/同花顺是 **2×(DIF−DEA)**，
        // 而不少教程里的 "MACD" 指 DIF−DEA 本身，差一倍 —— 图例只写 `MACD -7.57`，
        // 读者拿另一套口径去对账就会以为算错（实测 26.33−30.11=−3.78，图上 −7.57 = 2×）。
        title = "MACD(12,26,9)",
        lines = listOf(
            SubLine("DIF", pack.macd.dif, 0),
            SubLine("DEA", pack.macd.dea, 1),
            SubLine("MACD=2×(DIF−DEA)", pack.macd.hist, 0, hist = true),
        ),
        guides = listOf(SubGuide(0.0)),
    )
    SubIndicator.KDJ -> SubPane(
        title = "KDJ(9,3,3)",
        lines = listOf(
            SubLine("K", pack.kdj.k, 0),
            SubLine("D", pack.kdj.d, 1),
            SubLine("J", pack.kdj.j, 2),
        ),
        guides = listOf(SubGuide(20.0), SubGuide(80.0)),
        include = 0.0 to 100.0,
    )
    SubIndicator.RSI -> SubPane(
        title = "RSI(6,12,24)",
        lines = listOf(
            SubLine("RSI6", pack.rsi.rsi6, 0),
            SubLine("RSI12", pack.rsi.rsi12, 1),
            SubLine("RSI24", pack.rsi.rsi24, 2),
        ),
        guides = listOf(SubGuide(30.0), SubGuide(70.0)),
        include = 0.0 to 100.0,
    )
    SubIndicator.VOL -> SubPane(
        title = "VOL",
        lines = listOf(
            SubLine("VOL", pack.vol.vol, 0, hist = true, histByCandle = true),
            SubLine("MA5", pack.vol.ma5, 0),
            SubLine("MA10", pack.vol.ma10, 1),
        ),
    )
    SubIndicator.OBV -> SubPane(
        title = "OBV",
        lines = listOf(SubLine("OBV", pack.obv, 0)),
        guides = listOf(SubGuide(0.0)),
    )
    SubIndicator.DMI -> SubPane(
        title = "DMI(14,6)",
        lines = listOf(
            SubLine("+DI", pack.dmi.pdi, 0),
            SubLine("-DI", pack.dmi.mdi, 1),
            SubLine("ADX", pack.dmi.adx, 2),
        ),
        guides = listOf(SubGuide(20.0)),
    )
    SubIndicator.WR -> SubPane(
        title = "WR(14)",
        lines = listOf(SubLine("WR", pack.wr, 0)),
        guides = listOf(SubGuide(20.0), SubGuide(80.0)),
        include = 0.0 to 100.0,
    )
    SubIndicator.CCI -> SubPane(
        title = "CCI(14)",
        lines = listOf(SubLine("CCI", pack.cci, 0)),
        guides = listOf(SubGuide(-100.0), SubGuide(100.0)),
        include = -100.0 to 100.0,
    )
    // 与 SubIndicator.build(bars) 的 ATR 分支一一对应（口径、小数位、无参考线）
    SubIndicator.ATR -> SubPane(
        title = "ATR(14)",
        lines = listOf(SubLine("ATR", pack.atr, 0)),
        decimals = 2,
    )
}
