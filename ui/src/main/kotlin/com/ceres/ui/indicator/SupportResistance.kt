package com.ceres.ui.indicator

import com.ceres.data.Bar
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * 支撑/阻力位：成交密集区（volume profile / 筹码峰）的移植版。
 *
 * 口径来自 refs/Detect_support_and_resistance_levels（Python：src/density_analyzer.py + config.py）：
 * 1. 取最近 window 根 K 线，把 [最低价, 最高价] 等分成 nBins 个价格桶；
 * 2. 每根 K 线的 [low, high] 覆盖到的桶各加一份权重（默认按成交量加权，没有成交量时退回等权），
 *    可选按「越新权重越高」做线性衰减；
 * 3. 归一化后做高斯平滑（σ=smoothSigma），避免单桶毛刺被当成峰；
 * 4. 在平滑后的密度曲线上找显著峰（局部极大 + 突出度 ≥ minProminence + 半高宽 ≥ 2 个桶 + 间距 ≥ nBins/20），
 *    每个峰就是一个密集区，区域上下界用半高宽向两侧外扩；
 * 5. 峰值低于现价 → 支撑，高于现价 → 阻力（Python 用 distance_pct 的正负判据，同样只按中心价判）。
 *
 * 移植时保留的可配项都在 [SrConfig]，默认值与项目一致（window=40/bins=100/zones=3/prominence=0.05）。
 */
data class SrConfig(
    /** 参与计算的回看 K 线根数，Python 默认 40 个交易日。 */
    val window: Int = 40,
    /** 价格分箱数，越大越细，但峰会更碎。 */
    val bins: Int = 100,
    /** 每个方向（支撑/阻力）最多输出几个位。 */
    val zonesPerSide: Int = 3,
    /** 是否按成交量加权（无成交量的数据自动退回等权）。 */
    val volumeWeighted: Boolean = true,
    /** 高斯平滑 σ（单位：桶），0 表示不平滑。 */
    val smoothSigma: Double = 2.0,
    /** 峰的最小突出度（相对归一化密度），低于它就丢掉。 */
    val minProminence: Double = 0.05,
    /** 时间衰减：0=不看新旧；0.5 表示最老的一根权重只有最新的 50%。 */
    val decay: Double = 0.0,
)

enum class SrKind { SUPPORT, RESISTANCE }


object SrCopy {
    /** 筹码密度 → 人话。禁止出现"守住/胜率/成功率"。 */
    const val DENSITY_NOTE = "粗细＝这一带成交有多密集，不代表守住概率"


    const val EXPECTANCY_NOTE = "成交量剖面测的是价格会在这里停，不是进场就能赚"

    /**
     * 突破质量（[com.ceres.ui.quant.BreakoutQuality] 落地时用）的措辞红线。
     *
     * 六档分类只描述 K 线的形状演化（影线刺穿 / 收盘站上 / 回落 / 存活 N 根），
     * 不预测涨跌，所以文案里不许出现"确认突破可追"这类暗示胜率的说法。
     */
    const val BREAKOUT_NOTE = "突破质量只描述形态演化（影线/收盘/回落/存活），不预测涨跌"
}


data class SRLevel(
    val price: Double,
    val strength: Float,
    val touches: Int,
    val kind: SrKind,
    val low: Double = price,
    val high: Double = price,
    val touchDays: Int = touches,
) {
    val span: Double get() = high - low
}

/** 支撑阻力位检测。纯函数，null 只会出现在数据不足时（返回空列表，不返回假位）。 */
fun supportResistance(bars: List<Bar>, cfg: SrConfig = SrConfig()): List<SRLevel> {
    if (bars.size < 5) return emptyList()
    val data = if (cfg.window > 0 && bars.size > cfg.window) bars.subList(bars.size - cfg.window, bars.size) else bars
    if (data.size < 5) return emptyList()

    val pMin = data.minOf { it.low }
    val pMax = data.maxOf { it.high }
    if (!(pMax > pMin) || !pMin.isFinite()) return emptyList()
    val nBins = cfg.bins.coerceIn(10, 400)
    val binW = (pMax - pMin) / nBins

    // 1) 密度剖面：K 线的价格区间在每个桶里各记一次（成交量加权）
    val density = DoubleArray(nBins)
    val n = data.size
    for ((i, b) in data.withIndex()) {
        var w = if (cfg.volumeWeighted && b.volume > 0) b.volume else 1.0
        if (cfg.decay > 0.0) w *= 1.0 - cfg.decay + cfg.decay * (i + 1).toDouble() / n
        val lo = ((b.low - pMin) / binW).toInt().coerceIn(0, nBins - 1)
        val hi = ((b.high - pMin) / binW).toInt().coerceIn(0, nBins - 1)
        if (hi >= lo) for (k in lo..hi) density[k] += w
    }
    normalize(density)
    if (cfg.smoothSigma > 0 && nBins > 3) {
        val smoothed = gaussianSmooth(density, cfg.smoothSigma)
        for (k in 0 until nBins) density[k] = smoothed[k]
        normalize(density)
    }

    // 2) 找峰：局部极大 + 突出度 + 半高宽
    val distance = max(3, nBins / 20)
    val peaks = findPeaks(density, cfg.minProminence, distance)
    if (peaks.isEmpty()) return emptyList()

    val current = data.last().close
    val levels = peaks.map { idx ->
        val center = pMin + (idx + 0.5) * binW
        // 半高宽外扩：从峰向两侧走到密度跌破半高为止
        val half = density[idx] / 2.0
        var l = idx
        while (l > 0 && density[l] > half) l--
        var r = idx
        while (r < nBins - 1 && density[r] > half) r++
        var low = pMin + l * binW
        var high = pMin + (r + 1) * binW
        if (high - low < binW * 2) {   // 太窄就按 ±1 个桶兜底，否则画出来只是一条线
            low = center - binW
            high = center + binW
        }
        val hits = data.filter { it.low <= high && it.high >= low }
        SRLevel(
            price = center,
            strength = density[idx].toFloat().coerceIn(0f, 1f),
            touches = hits.size,
            kind = if (center < current) SrKind.SUPPORT else SrKind.RESISTANCE,
            low = low,
            high = high,
            // 去重键用交易日自然日（"2026-11-12 10:30" 与 "2026-11-12 14:00" 是同一天），
            // 不用时间戳取整 —— 时区/夏令时都会让取整悄悄差一天。
            touchDays = hits.map { it.date.take(10) }.toSet().size,
        )
    }

    // 3) 各自方向取强度最高的几个；相邻两条价格带重叠过半就算同一个位（平滑后常见双峰），
    //    只留强的，否则图上会出现两条几乎重合的虚线 + 两个几乎相同的价签。
    fun topLevels(kind: SrKind): List<SRLevel> {
        val picked = ArrayList<SRLevel>()
        for (lv in levels.filter { it.kind == kind }.sortedByDescending { it.strength }) {
            val dup = picked.any { p ->
                val overlap = min(p.high, lv.high) - max(p.low, lv.low)
                overlap > 0 && overlap > 0.5 * min(p.span, lv.span)
            }
            if (!dup) picked.add(lv)
            if (picked.size >= cfg.zonesPerSide) break
        }
        return picked.sortedBy { it.price }
    }
    return topLevels(SrKind.SUPPORT) + topLevels(SrKind.RESISTANCE)
}

private fun normalize(a: DoubleArray) {
    val mx = a.maxOrNull() ?: 0.0
    if (mx <= 0.0) return
    for (i in a.indices) a[i] /= mx
}

/** 一维高斯平滑（核半径 3σ，边界按复制延拓），替代 scipy.ndimage.gaussian_filter1d。 */
private fun gaussianSmooth(a: DoubleArray, sigma: Double): DoubleArray {
    val radius = ceil(3.0 * sigma).toInt().coerceIn(1, a.size)
    val kernel = DoubleArray(radius * 2 + 1) { i ->
        val x = (i - radius).toDouble()
        exp(-x * x / (2 * sigma * sigma))
    }
    val sum = kernel.sum()
    for (i in kernel.indices) kernel[i] /= sum
    val out = DoubleArray(a.size)
    for (i in a.indices) {
        var acc = 0.0
        for (k in kernel.indices) {
            val src = (i + k - radius).coerceIn(0, a.size - 1)
            acc += a[src] * kernel[k]
        }
        out[i] = acc
    }
    return out
}

/** 峰检测：比 scipy.signal.find_peaks(prominence, width=2, distance) 的简化版，只保留显著性够的峰。 */
private fun findPeaks(d: DoubleArray, minProminence: Double, distance: Int): List<Int> {
    if (d.size < 3) return emptyList()
    val candidates = ArrayList<Int>()
    for (i in 1 until d.size - 1) {
        if (d[i] > d[i - 1] && d[i] >= d[i + 1]) {
            // 突出度：向两侧走到比它高的点，取两侧最低谷中的较大者
            var leftMin = d[i]
            var j = i - 1
            while (j >= 0 && d[j] <= d[i]) {
                leftMin = min(leftMin, d[j]); j--
            }
            var rightMin = d[i]
            j = i + 1
            while (j < d.size && d[j] <= d[i]) {
                rightMin = min(rightMin, d[j]); j++
            }
            val prominence = d[i] - max(leftMin, rightMin)
            if (prominence >= minProminence) candidates.add(i)
        }
    }
    // 距离约束：挨太近的峰只留高的
    val out = ArrayList<Int>()
    for (i in candidates.sortedByDescending { d[it] }) {
        if (out.none { abs(it - i) < distance }) out.add(i)
    }
    return out.sorted()
}

/**
 * 顶底层：K 线图上要的「价位文字」。
 * 只保留整数位差异足够的价格刻度，避免 1485.7512 这种噪声。
 */
fun SRLevel.label(decimals: Int = 2): String = String.format("%.${decimals}f", price)

/**
 * 这 [window] 根 K 线大致覆盖多少个交易日 —— 只给文案换算用，不参与任何判定。
 *
 * 换算按 A 股常规交易时长：一天 240 分钟 → 60 分钟 4 根、30 分钟 8 根；
 * 周线 1 根约 5 个交易日、月线 1 根约 21 个交易日。日线就是 1 根 1 天。
 */
fun windowTradingDays(window: Int, klt: Int): Int? = when (klt) {
    101 -> window
    60 -> (window / 4).coerceAtLeast(1)
    30 -> (window / 8).coerceAtLeast(1)
    102 -> window * 5
    103 -> window * 21
    else -> null
}


fun bulkTouchText(level: SRLevel, klt: Int, window: Int): String {
    val days = windowTradingDays(window, klt)
    return when {
        klt == 101 -> "近 $window 个交易日里触碰 ${level.touchDays} 次"
        days != null -> "近 $window 根（约 $days 个交易日）里触碰 ${level.touches} 次 · ${level.touchDays} 天"
        else -> "近 $window 根里触碰 ${level.touchDays} 次"
    }
}
