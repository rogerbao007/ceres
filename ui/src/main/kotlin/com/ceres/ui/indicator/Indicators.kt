package com.ceres.ui.indicator

import com.ceres.data.Bar
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 技术指标库 —— 纯函数，无 Compose / Android 依赖，:app 与 :preview 共用。
 *
 * 口径（全部对齐通达信/同花顺的公式定义，见 [IndicatorsDoc] 与 tools/smoke/IndicatorCheck.kt 自检输出）：
 *  - 输入 List<Bar> 按时间升序（oldest → newest），输出与输入等长；
 *  - 暖机期一律 null，**不用 0 冒充**，图表按 null 断线；
 *  - MA = 简单算术平均；EMA = 通达信 EMA(X,N)，首值 X[0]，递推系数 2/(N+1)；
 *  - SMA(X,N,M) = (M*X + (N-M)*Y')/N，首值取第一个有效 X —— KDJ 的 K/D 就是 SMA(...,3,1)，
 *    即「2/3 旧值 + 1/3 新值」；
 *  - MACD 的柱 = 2*(DIF-DEA)（通达信 MACD.HIST 带 2 倍），不是 DIF-DEA；
 *  - 标准差用总体口径（除以 N），与通达信 STD 一致。
 */
object IndicatorsDoc {
    const val BOLL_PERIOD = 20
    const val BOLL_MULT = 2.0
    const val MACD_FAST = 12
    const val MACD_SLOW = 26
    const val MACD_SIGNAL = 9
    const val KDJ_N = 9
    const val KDJ_M1 = 3
    const val KDJ_M2 = 3
    const val WR_PERIOD = 14
    const val CCI_PERIOD = 14
    const val DMI_N = 14
    const val DMI_M = 6
    const val ATR_PERIOD = 14
}

// ─────────────────────────────────────────────────────────────────────────────── 基础序列

fun List<Bar>.closes(): List<Double> = map { it.close }
fun List<Bar>.highs(): List<Double> = map { it.high }
fun List<Bar>.lows(): List<Double> = map { it.low }
fun List<Bar>.volumes(): List<Double> = map { it.volume }

/** MA(N) 简单移动平均。 */
fun ma(values: List<Double>, period: Int): List<Double?> {
    if (period <= 0) return List(values.size) { null }
    val out = ArrayList<Double?>(values.size)
    var sum = 0.0
    for (i in values.indices) {
        sum += values[i]
        if (i >= period) sum -= values[i - period]
        out.add(if (i >= period - 1) sum / period else null)
    }
    return out
}

/** EMA(N)：首值 = X[0]，然后 ema = ema' + 2/(N+1) * (X - ema')。 */
fun ema(values: List<Double>, period: Int): List<Double?> {
    if (period <= 0) return List(values.size) { null }
    val k = 2.0 / (period + 1.0)
    val out = ArrayList<Double?>(values.size)
    var prev = Double.NaN
    for (i in values.indices) {
        val v = values[i]
        prev = if (prev.isNaN()) v else prev + k * (v - prev)
        out.add(if (i >= period - 1) prev else null)
    }
    return out
}

/** 通达信 SMA(X,N,M) = (M*X + (N-M)*Y')/N。输入 null 视为未开始。 */
fun sma(values: List<Double?>, n: Int, m: Int): List<Double?> {
    if (n <= 0) return List(values.size) { null }
    val out = ArrayList<Double?>(values.size)
    var prev: Double? = null
    for (v in values) {
        if (v == null) {
            out.add(prev)   // 前值保持：与通达信「无效周期沿用上一值」一致
            continue
        }
        val next = if (prev == null) v else (m * v + (n - m) * prev!!) / n
        prev = next
        out.add(next)
    }
    return out
}

/** 滚动最高/最低（含当期）。 */
fun hhv(values: List<Double>, period: Int): List<Double?> {
    val out = ArrayList<Double?>(values.size)
    for (i in values.indices) {
        if (i < period - 1) { out.add(null); continue }
        var hi = Double.NEGATIVE_INFINITY
        for (j in i - period + 1..i) hi = max(hi, values[j])
        out.add(hi)
    }
    return out
}

fun llv(values: List<Double>, period: Int): List<Double?> {
    val out = ArrayList<Double?>(values.size)
    for (i in values.indices) {
        if (i < period - 1) { out.add(null); continue }
        var lo = Double.POSITIVE_INFINITY
        for (j in i - period + 1..i) lo = min(lo, values[j])
        out.add(lo)
    }
    return out
}

/** 滚动求和。 */
fun sum(values: List<Double?>, period: Int): List<Double?> {
    val out = ArrayList<Double?>(values.size)
    for (i in values.indices) {
        if (i < period - 1) { out.add(null); continue }
        var s = 0.0
        var ok = true
        for (j in i - period + 1..i) {
            val v = values[j]
            if (v == null) { ok = false; break }
            s += v
        }
        out.add(if (ok) s else null)
    }
    return out
}

/** 总体标准差（除以 N），对齐通达信 STD。 */
fun std(values: List<Double>, period: Int): List<Double?> {
    val out = ArrayList<Double?>(values.size)
    for (i in values.indices) {
        if (i < period - 1) { out.add(null); continue }
        var mean = 0.0
        for (j in i - period + 1..i) mean += values[j]
        mean /= period
        var acc = 0.0
        for (j in i - period + 1..i) {
            val d = values[j] - mean
            acc += d * d
        }
        out.add(sqrt(acc / period))
    }
    return out
}

/** 平均绝对偏差 AVEDEV，CCI 用。 */
fun avedev(values: List<Double>, period: Int): List<Double?> {
    val out = ArrayList<Double?>(values.size)
    for (i in values.indices) {
        if (i < period - 1) { out.add(null); continue }
        var mean = 0.0
        for (j in i - period + 1..i) mean += values[j]
        mean /= period
        var acc = 0.0
        for (j in i - period + 1..i) acc += abs(values[j] - mean)
        out.add(acc / period)
    }
    return out
}

/** 交叉序列：当前值与上一根（第一根用自身）。 */
fun diff(values: List<Double>): List<Double> = values.indices.map { i ->
    if (i == 0) 0.0 else values[i] - values[i - 1]
}

// ─────────────────────────────────────────────────────────────────────────────── 指标

data class MaPack(val ma5: List<Double?>, val ma10: List<Double?>, val ma20: List<Double?>, val ma60: List<Double?>)

fun mas(bars: List<Bar>): MaPack {
    val c = bars.closes()
    return MaPack(ma(c, 5), ma(c, 10), ma(c, 20), ma(c, 60))
}

data class Boll(val mid: List<Double?>, val upper: List<Double?>, val lower: List<Double?>)

/** BOLL(20,2)：中轨 = MA20，上下轨 = 中轨 ± 2×总体标准差。 */
fun boll(
    bars: List<Bar>,
    period: Int = IndicatorsDoc.BOLL_PERIOD,
    mult: Double = IndicatorsDoc.BOLL_MULT,
): Boll {
    val c = bars.closes()
    val mid = ma(c, period)
    val sd = std(c, period)
    val up = ArrayList<Double?>(c.size)
    val dn = ArrayList<Double?>(c.size)
    for (i in c.indices) {
        val m = mid[i]
        val s = sd[i]
        if (m == null || s == null) { up.add(null); dn.add(null) } else {
            up.add(m + mult * s)
            dn.add(m - mult * s)
        }
    }
    return Boll(mid, up, dn)
}

data class Macd(val dif: List<Double?>, val dea: List<Double?>, val hist: List<Double?>)

/** MACD(12,26,9)：DIF = EMA12-EMA26，DEA = EMA(DIF,9)，柱 = 2*(DIF-DEA)。 */
fun macd(
    bars: List<Bar>,
    fast: Int = IndicatorsDoc.MACD_FAST,
    slow: Int = IndicatorsDoc.MACD_SLOW,
    signal: Int = IndicatorsDoc.MACD_SIGNAL,
): Macd {
    val c = bars.closes()
    // EMA 内部已从第 fast-1 / slow-1 根起有值；DIF 取两者都有值的区间
    val e1 = ema(c, fast)
    val e2 = ema(c, slow)
    val dif = ArrayList<Double?>(c.size)
    for (i in c.indices) {
        val a = e1[i]
        val b = e2[i]
        dif.add(if (a == null || b == null) null else a - b)
    }
    // DEA = EMA(DIF, 9)，通达信对 DIF 序列做 EMA，暖机从 DIF 首个有效值起算
    val deaRaw = emaOnNullable(dif, signal)
    val dea = ArrayList<Double?>(c.size)
    val hist = ArrayList<Double?>(c.size)
    for (i in c.indices) {
        val d = dif[i]
        val s = deaRaw[i]
        if (d == null || s == null) {
            dea.add(if (i < slow - 1 + signal - 1) null else s)
            hist.add(if (i < slow - 1 + signal - 1) null else null)
        } else {
            dea.add(s)
            hist.add(2.0 * (d - s))
        }
    }
    return Macd(dif, dea, hist)
}

/** 对含 null 的序列做 EMA：从第一个有效值起算，暖机 period 根后再输出。 */
private fun emaOnNullable(values: List<Double?>, period: Int): List<Double?> {
    val out = ArrayList<Double?>(values.size)
    val k = 2.0 / (period + 1.0)
    var prev = Double.NaN
    var seen = 0
    for (v in values) {
        if (v == null) { out.add(null); continue }
        prev = if (prev.isNaN()) v else prev + k * (v - prev)
        seen++
        out.add(if (seen >= period) prev else null)
    }
    return out
}

data class Kdj(val k: List<Double?>, val d: List<Double?>, val j: List<Double?>)

/** KDJ(9,3,3)：RSV=(C-LLV(L,9))/(HHV(H,9)-LLV(L,9))*100，K=SMA(RSV,3,1)，D=SMA(K,3,1)，J=3K-2D。 */
fun kdj(
    bars: List<Bar>,
    n: Int = IndicatorsDoc.KDJ_N,
    m1: Int = IndicatorsDoc.KDJ_M1,
    m2: Int = IndicatorsDoc.KDJ_M2,
): Kdj {
    val hh = hhv(bars.highs(), n)
    val ll = llv(bars.lows(), n)
    val rsv = bars.indices.map { i ->
        val h = hh[i]
        val l = ll[i]
        if (h == null || l == null) null
        else {
            val span = h - l
            if (span <= 1e-12) 50.0 else (bars[i].close - l) / span * 100.0
        }
    }
    val k = sma(rsv, m1, 1)
    val d = sma(k, m2, 1)
    val j = k.indices.map { i ->
        val kk = k[i]
        val dd = d[i]
        if (kk == null || dd == null) null else 3 * kk - 2 * dd
    }
    return Kdj(k, d, j)
}

/** RSI(N) = SMA(MAX(C-LC,0),N,1) / SMA(ABS(C-LC),N,1) * 100。 */
fun rsi(bars: List<Bar>, period: Int): List<Double?> {
    val c = bars.closes()
    val up = ArrayList<Double?>(c.size)
    val absd = ArrayList<Double?>(c.size)
    for (i in c.indices) {
        if (i == 0) { up.add(null); absd.add(null); continue }
        val delta = c[i] - c[i - 1]
        up.add(max(delta, 0.0))
        absd.add(abs(delta))
    }
    val su = sma(up, period, 1)
    val sa = sma(absd, period, 1)
    return c.indices.map { i ->
        val u = su[i]
        val a = sa[i]
        when {
            i < period -> null
            u == null || a == null || a <= 1e-12 -> if (a != null && a <= 1e-12) 50.0 else null
            else -> (u / a * 100.0).coerceIn(0.0, 100.0)
        }
    }
}

data class RsiPack(val rsi6: List<Double?>, val rsi12: List<Double?>, val rsi24: List<Double?>) {
    val lines: List<Pair<String, List<Double?>>> get() = listOf("RSI6" to rsi6, "RSI12" to rsi12, "RSI24" to rsi24)
}

fun rsis(bars: List<Bar>): RsiPack = RsiPack(rsi(bars, 6), rsi(bars, 12), rsi(bars, 24))

/** WR(N) = (HHV(H,N)-C)/(HHV(H,N)-LLV(L,N))*100，0=最强 100=最弱（通达信口径）。 */
fun wr(bars: List<Bar>, period: Int = IndicatorsDoc.WR_PERIOD): List<Double?> {
    val hh = hhv(bars.highs(), period)
    val ll = llv(bars.lows(), period)
    return bars.indices.map { i ->
        val h = hh[i]
        val l = ll[i]
        if (h == null || l == null || h - l <= 1e-12) null
        else (h - bars[i].close) / (h - l) * 100.0
    }
}

/** CCI(14) = (TP - MA(TP,14)) / (0.015 * AVEDEV(TP,14))，TP=(H+L+C)/3。 */
fun cci(bars: List<Bar>, period: Int = IndicatorsDoc.CCI_PERIOD): List<Double?> {
    val tp = bars.map { (it.high + it.low + it.close) / 3.0 }
    val m = ma(tp, period)
    val dev = avedev(tp, period)
    return bars.indices.map { i ->
        val mm = m[i]
        val dd = dev[i]
        if (mm == null || dd == null || dd <= 1e-12) null else (tp[i] - mm) / (0.015 * dd)
    }
}

/** OBV：收涨 +量、收跌 -量，累计（单位 手）。窗口内绝对值无意义，看形状与零轴。 */
fun obv(bars: List<Bar>): List<Double?> {
    val out = ArrayList<Double?>(bars.size)
    var acc = 0.0
    for (i in bars.indices) {
        if (i > 0) {
            val c = bars[i].close
            val p = bars[i - 1].close
            acc += if (c > p) bars[i].volume else if (c < p) -bars[i].volume else 0.0
        }
        out.add(acc)
    }
    return out
}

data class Dmi(
    val pdi: List<Double?>,
    val mdi: List<Double?>,
    val adx: List<Double?>,
    val adxr: List<Double?>,
)

/**
 * DMI(14,6)：TR = MAX(H-L, |H-C'|, |L-C'|)；
 * DMP = IF(HD>0 AND HD>LD, HD, 0)，DMM = IF(LD>0 AND LD>HD, LD, 0)；
 * PDI = 100*SUM(DMP,N)/SUM(TR,N)，MDI = 100*SUM(DMM,N)/SUM(TR,N)；
 * ADX = MA(|MDI-PDI|/(MDI+PDI)*100, M)，ADXR = (ADX+REF(ADX,M))/2。
 */
fun dmi(bars: List<Bar>, n: Int = IndicatorsDoc.DMI_N, m: Int = IndicatorsDoc.DMI_M): Dmi {
    val tr = ArrayList<Double?>(bars.size)
    val dmp = ArrayList<Double?>(bars.size)
    val dmm = ArrayList<Double?>(bars.size)
    for (i in bars.indices) {
        val b = bars[i]
        if (i == 0) {
            tr.add(b.high - b.low); dmp.add(null); dmm.add(null); continue
        }
        val pc = bars[i - 1].close
        val ph = bars[i - 1].high
        val pl = bars[i - 1].low
        tr.add(max(b.high - b.low, max(abs(b.high - pc), abs(b.low - pc))))
        val hd = b.high - ph
        val ld = pl - b.low
        dmp.add(if (hd > 0 && hd > ld) hd else 0.0)
        dmm.add(if (ld > 0 && ld > hd) ld else 0.0)
    }
    val str = sum(tr, n)
    val sdp = sum(dmp, n)
    val sdm = sum(dmm, n)
    val pdi = ArrayList<Double?>(bars.size)
    val mdi = ArrayList<Double?>(bars.size)
    for (i in bars.indices) {
        val t = str[i]; val a = sdp[i]; val b = sdm[i]
        if (t == null || a == null || b == null || t <= 1e-12) { pdi.add(null); mdi.add(null) } else {
            pdi.add(100.0 * a / t)
            mdi.add(100.0 * b / t)
        }
    }
    val dx = ArrayList<Double?>(bars.size)
    for (i in bars.indices) {
        val p = pdi[i]; val q = mdi[i]
        if (p == null || q == null || p + q <= 1e-12) dx.add(null) else dx.add(abs(q - p) / (p + q) * 100.0)
    }
    val adxMa = ma(dx.map { it ?: 0.0 }, m)   // 通达信 MA(...) 用简单均线
    val adxFixed = ArrayList<Double?>(bars.size)
    for (i in bars.indices) if (dx[i] == null) adxFixed.add(null) else adxFixed.add(adxMa[i])
    val adxr = ArrayList<Double?>(bars.size)
    for (i in bars.indices) {
        val a = adxFixed[i]
        val b = if (i >= m) adxFixed[i - m] else null
        adxr.add(if (a == null || b == null) null else (a + b) / 2.0)
    }
    return Dmi(pdi, mdi, adxFixed, adxr)
}

/** ATR(14) = MA(TR,14)（通达信为简单平均，不是 Wilder 平滑）。 */
fun atr(bars: List<Bar>, period: Int = IndicatorsDoc.ATR_PERIOD): List<Double?> {
    val tr = ArrayList<Double>(bars.size)
    for (i in bars.indices) {
        val b = bars[i]
        if (i == 0) { tr.add(b.high - b.low); continue }
        val pc = bars[i - 1].close
        tr.add(max(b.high - b.low, max(abs(b.high - pc), abs(b.low - pc))))
    }
    return ma(tr, period)
}

data class VolPack(val vol: List<Double?>, val ma5: List<Double?>, val ma10: List<Double?>, val ma20: List<Double?>)

fun volPack(bars: List<Bar>, periods: List<Int> = listOf(5, 10)): VolPack {
    val v = bars.volumes()
    val m = periods.associateWith { ma(v, it) }
    return VolPack(
        vol = v.map { it },
        ma5 = m[5] ?: List(v.size) { null },
        ma10 = m[10] ?: List(v.size) { null },
        ma20 = m[20] ?: List(v.size) { null },
    )
}

// ─────────────────────────────────────────────────────────────────────────────── 副图装配

/** 副图指标枚举。名字与 ui/theme/DisplayPrefs.subIndicator 存盘的字符串一致。 */
enum class SubIndicator(val label: String) {
    MACD("MACD"), KDJ("KDJ"), RSI("RSI"), VOL("VOL"), OBV("OBV"), DMI("DMI"), WR("WR"), CCI("CCI"),

    ATR("ATR");

    companion object {
        fun of(name: String?): SubIndicator =
            entries.firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) } ?: MACD
    }
}

/** 副图一条线：tone 0/1/2 对应调用方传入的三色，HIST 画柱。 */
data class SubLine(
    val name: String,
    val values: List<Double?>,
    val tone: Int = 0,
    val hist: Boolean = false,
    /** 柱色跟 K 线涨跌走（成交量），而不是跟数值正负走（MACD）。 */
    val histByCandle: Boolean = false,
)

/** 一条参考线（虚线）：MACD 零轴、KDJ 20/80、RSI 30/70 等。 */
data class SubGuide(val value: Double, val dashed: Boolean = true)

data class SubPane(
    val title: String,
    val lines: List<SubLine>,
    val guides: List<SubGuide> = emptyList(),
    /** 强制纵轴范围（部分指标天然有界，写死更稳，避免单根毛刺把图压扁）。 */
    val fixedRange: Pair<Double, Double>? = null,
    val decimals: Int = 2,
    /**
     * 自动范围必须包含的区间。KDJ/RSI/WR 把 0~100、CCI 把 ±100 保住，
     * 否则数据挤在中间一小条，纵轴出现 200/-100 这种根本没意义的刻度。
     */
    val include: Pair<Double, Double>? = null,
)

/** 把 [IndicatorLine.values] 的最后有效值格式化成图例文本（[full] 见 [fmtValue]）。 */
fun SubLine.lastText(full: Boolean = false): String = fmtValue(values.lastOrNull { it != null }, full)


fun fmtValue(v: Double?, full: Boolean = false): String = when {
    v == null || !v.isFinite() -> "--"
    abs(v) >= 1e4 && full -> com.ceres.data.units.Units.fmtAmountFull(v)
    abs(v) >= 1e8 -> String.format(java.util.Locale.US, "%.2f亿", v / 1e8)
    abs(v) >= 1e4 -> String.format(java.util.Locale.US, "%.2f万", v / 1e4)
    abs(v) >= 1000 -> String.format(java.util.Locale.US, "%.1f", v)
    else -> String.format(java.util.Locale.US, "%.2f", v)
}

/** 构造某个副图指标的完整绘制数据（含图例、参考线、纵轴范围）。 */
fun SubIndicator.build(bars: List<Bar>): SubPane = when (this) {
    SubIndicator.MACD -> {
        val m = macd(bars)
        SubPane(
            title = "MACD(12,26,9)",
            lines = listOf(
                SubLine("DIF", m.dif, 0),
                SubLine("DEA", m.dea, 1),
                // r7s-08：柱是 2×(DIF−DEA)（通达信口径），标签必须写口径，否则和"DIF−DEA"那套差一倍
                SubLine("MACD=2×(DIF−DEA)", m.hist, 0, hist = true),
            ),
            guides = listOf(SubGuide(0.0)),
        )
    }
    SubIndicator.KDJ -> {
        val k = kdj(bars)
        SubPane(
            title = "KDJ(9,3,3)",
            lines = listOf(SubLine("K", k.k, 0), SubLine("D", k.d, 1), SubLine("J", k.j, 2)),
            guides = listOf(SubGuide(20.0), SubGuide(80.0)),
            include = 0.0 to 100.0,
        )
    }
    SubIndicator.RSI -> {
        val r = rsis(bars)
        SubPane(
            title = "RSI(6,12,24)",
            lines = listOf(SubLine("RSI6", r.rsi6, 0), SubLine("RSI12", r.rsi12, 1), SubLine("RSI24", r.rsi24, 2)),
            guides = listOf(SubGuide(30.0), SubGuide(70.0)),
            include = 0.0 to 100.0,
        )
    }
    SubIndicator.VOL -> {
        val v = volPack(bars)
        SubPane(
            title = "VOL",
            lines = listOf(
                SubLine("VOL", v.vol, 0, hist = true, histByCandle = true),
                SubLine("MA5", v.ma5, 0),
                SubLine("MA10", v.ma10, 1),
            ),
        )
    }
    SubIndicator.OBV -> SubPane(
        title = "OBV",
        lines = listOf(SubLine("OBV", obv(bars), 0)),
        guides = listOf(SubGuide(0.0)),
    )
    SubIndicator.DMI -> {
        val d = dmi(bars)
        SubPane(
            title = "DMI(14,6)",
            lines = listOf(SubLine("+DI", d.pdi, 0), SubLine("-DI", d.mdi, 1), SubLine("ADX", d.adx, 2)),
            guides = listOf(SubGuide(20.0)),
        )
    }
    SubIndicator.WR -> SubPane(
        title = "WR(14)",
        lines = listOf(SubLine("WR", wr(bars), 0)),
        guides = listOf(SubGuide(20.0), SubGuide(80.0)),
        include = 0.0 to 100.0,
    )
    SubIndicator.CCI -> SubPane(
        title = "CCI(14)",
        lines = listOf(SubLine("CCI", cci(bars), 0)),
        guides = listOf(SubGuide(-100.0), SubGuide(100.0)),
        include = -100.0 to 100.0,
    )
    // ATR 是价格量纲（茅台二十几元、低价股几毛钱），两位小数即可；不加参考线与均线 ——
    // 波动率没有天然的"高/低"门槛，多画一条线只会挤占本来就矮的副图。
    SubIndicator.ATR -> SubPane(
        title = "ATR(14)",
        lines = listOf(SubLine("ATR", atr(bars), 0)),
        decimals = 2,
    )
}

// ─────────────────────────────────────────────────────────────────────── 神奇九转（TD Sequential）

/** 九转序列上的一个计数点：[index] 是 bar 下标，[up] 表示上升计数（收盘高于前第 4 根）。 */
data class TdPoint(val index: Int, val up: Boolean, val count: Int)

/**
 * 神奇九转（TD Sequential 的 setup 段）：收盘价与前第 4 根的收盘比大小，连续满足就累加 1..9。
 *
 * 为什么是「前第 4 根」而不是前一根：TD 的 setup 段本身就是 9 根为一组、比较对象固定回退 4 根，
 * 这样计数才不会被单根阴阳线打断；同花顺「神奇九转」也是这个口径。
 *  - close > close[i-4] → 上升计数 +1（多于前 4 根，动量延续，到 9 提示可能见顶）
 *  - close < close[i-4] → 下降计数 +1（到 9 提示可能见底）
 *  - 相等或方向翻转 → 该方向归 0，另一方向从 1 重新开始
 * 前 4 根没有比较对象，不产生计数点。返回值只包含 count>=1 的点，图表按 index 对位绘制。
 */
fun tdSequential(bars: List<Bar>): List<TdPoint> {
    if (bars.size <= 4) return emptyList()
    val out = ArrayList<TdPoint>(bars.size)
    var upCount = 0
    var downCount = 0
    for (i in 4 until bars.size) {
        val c = bars[i].close
        val ref = bars[i - 4].close
        when {
            c > ref -> {
                upCount += 1
                downCount = 0
                out.add(TdPoint(i, up = true, count = upCount))
                // 数到 9 这一组就结束了，之后重新从 1 开始，而不是继续 10、11（画面只认 1..9）
                if (upCount == 9) upCount = 0
            }
            c < ref -> {
                downCount += 1
                upCount = 0
                out.add(TdPoint(i, up = false, count = downCount))
                if (downCount == 9) downCount = 0
            }
            else -> {
                upCount = 0
                downCount = 0
            }
        }
    }
    return out
}
