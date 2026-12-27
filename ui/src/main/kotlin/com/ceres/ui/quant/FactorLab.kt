package com.ceres.ui.quant

import com.ceres.data.Bar
import com.ceres.data.perf.ComputePipeline
import com.ceres.ui.indicator.tdSequential
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import com.ceres.data.units.PctBasis
import com.ceres.data.units.pctChange



/** 因子分组，对应 AlphaMaster `features.py` 的 category 字段（trend/reversal/volatility/volume/...）。 */
enum class FactorGroup(val label: String) {
    TREND("趋势"),
    REVERSAL("反转"),
    VOLATILITY("波动"),
    VOLUME("量能"),
}

/** 组权重：决定「综合评分」里各组的分量（趋势主导，与国内软件默认口径一致）。 */
private fun FactorGroup.weight(): Double = when (this) {
    FactorGroup.TREND -> 1.0
    FactorGroup.REVERSAL -> 0.8
    FactorGroup.VOLUME -> 0.8
    FactorGroup.VOLATILITY -> 0.6
}

/**
 * 单个因子的打分结果。
 *
 * @param name 中文显示名（因子名可点击切排序）
 * @param value 原始值，[unit] 是其单位（% / 倍 / 无量纲）
 * @param ts 计算时用到的 K 线根数（= bars.size，界面标「样本 N 根」防止拿 30 根当结论）
 * @param note 一句话解读（随数值变化，不是固定文案）
 * @param score [-1,1] 多空/强弱强度，负=偏空，正=偏多，用于着色与排序
 */
data class FactorScore(
    val name: String,
    val value: Double,
    val ts: Int,
    val note: String,
    val id: String = "",
    val score: Double = 0.0,
    val unit: String = "",
    val group: FactorGroup = FactorGroup.TREND,
) {
    /** |score| < 0.2 视为弱因子（设置页「显示弱因子」关掉时隐藏）。 */
    val isWeak: Boolean get() = abs(score) < WEAK_THRESHOLD
}

private const val WEAK_THRESHOLD = 0.2

/** 因子计算参数。窗口单位是「K 线根数」，日线即交易日。 */
data class FactorConfig(
    /** 回看窗口：K 线根数（设置页给 20/60/120 三档，对应约 1 个月/1 季度/半年）。 */
    val window: Int = 60,
    /** 参与打分/展示的因子组（设置页「因子集多选」）。 */
    val groups: Set<FactorGroup> = FactorGroup.entries.toSet(),
    /** 弱因子阈值：|score| 低于它就当噪声（设置页「显示弱因子」用它）。 */
    val weakThreshold: Double = WEAK_THRESHOLD,
)

/** 少于这个根数不算因子：MA30/新高60 都还没暖机，算出来的数只会误导。 */
const val FACTOR_MIN_BARS = 30

/**
 * 对一只标的的日线算一整套因子，按「组顺序 + 绝对值降序」返回。
 *
 * bars 尾部对齐（最新一根 = 信号日）；数据不足 [FACTOR_MIN_BARS] 返回空列表，
 * 由界面渲染「K 线不足」，不要返回一堆 0 假装算过。
 */
fun factorRank(allBars: List<Bar>, cfg: FactorConfig = FactorConfig()): List<FactorScore> {
    // 回看窗口 = 只取最近 cfg.window 根（设置页 20/60/120）。数据比窗口短就整段用，
    // 但根数仍要够 FACTOR_MIN_BARS，否则 MA30/新高60 还没暖机，算出来的数只会误导。
    val bars = if (cfg.window > 0 && cfg.window < allBars.size) allBars.takeLast(cfg.window) else allBars
    if (bars.size < FACTOR_MIN_BARS) return emptyList()
    val t = bars.size - 1
    val ts = bars.size
    val out = ArrayList<FactorScore>(16)

    fun keep(s: FactorScore?) {
        if (s != null && s.group in cfg.groups) out += s
    }

    keep(momentum(bars, t, ts))
    keep(reversal(bars, t, ts))
    keep(maBias(bars, t, ts))
    keep(maCross(bars, t, ts))
    keep(newHighDistance(bars, t, ts))
    keep(rsiDeviation(bars, t, ts))
    keep(bollPosition(bars, t, ts))
    keep(tdCount(bars, t, ts))
    keep(volumeRatio(bars, t, ts))
    keep(volumeZ(bars, t, ts))
    keep(volumeSlope(bars, t, ts))
    keep(priceVolumeCorr(bars, t, ts))
    keep(volatility(bars, t, ts))
    keep(rangeCompression(bars, t, ts))

    return out.sortedWith(compareBy({ it.group.ordinal }, { -abs(it.score) }))
}

/** 综合评分 = 各组强度按组权重加权平均（AlphaMaster backtest.py 的 final_score 精神：多目标加权）。 */
fun compositeScore(scores: List<FactorScore>): Double {
    if (scores.isEmpty()) return 0.0
    var num = 0.0
    var den = 0.0
    for (s in scores) {
        val w = s.group.weight()
        num += s.score * w
        den += w
    }
    return if (den == 0.0) 0.0 else num / den
}

// ── 因子实现 ────────────────────────────────────────────────────────────

/**
 * 动量（20 日）：`ln(close[t] / close[t-20])`
 * 原始：features.py `_c_ret20` → `ret20_raw = torch.log(close[:, 20:] / (close[:, :-20] + eps))`
 */
private fun momentum(bars: List<Bar>, t: Int, ts: Int): FactorScore? {
    if (t < 20) return null
    val ref = bars[t - 20].close
    if (ref <= 0.0) return null
    val pct = ln(bars[t].close / ref) * 100.0
    val score = clampUnit(pct / 15.0)
    return FactorScore(
        name = "动量20",
        value = pct,
        ts = ts,
        note = when {
            pct >= 10 -> "20日涨 ${fmt(pct)}%，动量强但注意追高"
            pct >= 3 -> "20日涨 ${fmt(pct)}%，趋势向上"
            pct <= -10 -> "20日跌 ${fmt(pct)}%，动量向下"
            pct <= -3 -> "20日跌 ${fmt(pct)}%，弱势"
            else -> "20日 ${fmt(pct)}%，方向不明"
        },
        id = "RET20",
        score = score,
        unit = "%",
        group = FactorGroup.TREND,
    )
}

/**
 * 短期反转（5 日）：`-ln(close[t] / close[t-5])`
 * 原始：features.py `_c_ret5` 的取负（反转类因子在 AlphaGPT 的算子集里就是 RET 取负参与搜索）。
 * 口径说明：A 股短周期动量常反转为反转，5 日跌幅越深，反弹预期越强。
 */
private fun reversal(bars: List<Bar>, t: Int, ts: Int): FactorScore? {
    if (t < 5) return null
    val ref = bars[t - 5].close
    if (ref <= 0.0) return null
    val ret = ln(bars[t].close / ref) * 100.0
    val score = clampUnit(-ret / 8.0)
    return FactorScore(
        name = "反转5",
        value = -ret,
        ts = ts,
        // 文案必须和 value 同号读得通：value = -ret（反转读数），所以这里一律用「5日涨/跌」的原值措辞。
        note = when {
            ret <= -6 -> "5日跌 ${fmt(-ret)}%，超跌反弹候选"
            ret <= -2 -> "5日跌 ${fmt(-ret)}%，弱反弹预期"
            ret >= 8 -> "5日涨 ${fmt(ret)}%，短线过热"
            ret >= 2 -> "5日涨 ${fmt(ret)}%，短线偏空"
            ret <= 2 && ret >= -2 -> "5日 ${fmt(ret)}%，偏离不大"
            else -> "5日 ${fmt(ret)}%"
        },
        id = "REV5",
        score = score,
        unit = "%",
        group = FactorGroup.REVERSAL,
    )
}

/**
 * MA 乖离：`(close - MA20) / MA20`
 * 原始：features.py `_c_dev` → `(close - ma20c) / (ma20c + eps)`；参数 `_MA_WINDOW = 20`
 */
private fun maBias(bars: List<Bar>, t: Int, ts: Int): FactorScore? {
    val ma20 = meanClose(bars, t, 20) ?: return null
    if (ma20 <= 0.0) return null
    val dev = (bars[t].close - ma20) / ma20 * 100.0
    return FactorScore(
        name = "MA乖离",
        value = dev,
        ts = ts,
        note = when {
            dev >= 8 -> "高于 MA20 ${fmt(dev)}%，偏离过大"
            dev >= 1 -> "站上 MA20 ${fmt(dev)}%"
            dev <= -8 -> "低于 MA20 ${fmt(dev)}%，深跌"
            dev <= -1 -> "跌破 MA20 ${fmt(dev)}%"
            else -> "贴 MA20（${fmt(dev)}%）"
        },
        id = "DEV",
        score = clampUnit(dev / 8.0),
        unit = "%",
        group = FactorGroup.TREND,
    )
}

/**
 * 均线差：`MA10 / MA30 - 1`
 * 原始：features.py `_c_ma_diff` → `cls._ma(close, 10) / (cls._ma(close, 30) + eps) - 1.0`
 */
private fun maCross(bars: List<Bar>, t: Int, ts: Int): FactorScore? {
    val ma10 = meanClose(bars, t, 10) ?: return null
    val ma30 = meanClose(bars, t, 30) ?: return null
    if (ma30 <= 0.0) return null
    val diff = pctChange(ma10, ma30, PctBasis.REF) ?: return null   // 口径：10 日均线相对 30 日均线
    return FactorScore(
        name = "均线差",
        value = diff,
        ts = ts,
        note = if (diff >= 0) "MA10 在 MA30 上方 ${fmt(diff)}%（多头排列）" else "MA10 在 MA30 下方 ${fmt(diff)}%（空头排列）",
        id = "MA_DIFF",
        score = clampUnit(diff / 6.0),
        unit = "%",
        group = FactorGroup.TREND,
    )
}

/**
 * 布林带位置：`(close - MA20) / (2 * STD20)`
 * 原始：features.py `_c_boll_pos`（`_boll_pos(close)` 返回位置与宽度两列，这里只取位置，保留 ±1.5 不裁剪）。
 */
private fun bollPosition(bars: List<Bar>, t: Int, ts: Int): FactorScore? {
    val ma20 = meanClose(bars, t, 20) ?: return null
    val sd = stdevClose(bars, t, 20)
    if (sd <= 1e-9 || ma20 <= 0.0) return null
    val pos = (bars[t].close - ma20) / (2.0 * sd)
    return FactorScore(
        name = "布林位置",
        value = pos,
        ts = ts,
        note = when {
            pos >= 1.0 -> "触上轨（${fmt(pos)}σ），短线过热"
            pos <= -1.0 -> "触下轨（${fmt(pos)}σ），短线超卖"
            else -> "带内 ${fmt(pos)}σ"
        },
        id = "BOLL_POS",
        score = clampUnit(pos),
        unit = "σ",
        group = FactorGroup.VOLATILITY,
    )
}


private fun newHighDistance(bars: List<Bar>, t: Int, ts: Int): FactorScore? {
    if (t < 59) return null
    var hh = Double.NEGATIVE_INFINITY
    for (i in t - 59..t) hh = max(hh, bars[i].high)
    if (hh <= 0.0) return null
    val gap = pctChange(bars[t].close, hh, PctBasis.REF) ?: return null   // 口径：相对 60 日最高
    return FactorScore(
        name = "新高距离",
        value = gap,
        ts = ts,
        note = when {
            gap >= -0.5 -> "就在 60 日新高，突破形态"
            gap >= -5 -> "距 60 日新高 ${fmt(gap)}%，贴前高"
            else -> "距 60 日新高 ${fmt(gap)}%"
        },
        id = "PRICE_POS_50",
        score = clampUnit((gap + 15.0) / 15.0),
        unit = "%",
        group = FactorGroup.TREND,
    )
}

/**
 * RSI 偏离：`(RSI14 - 50) / 50`（反转口径：超卖偏多、超买偏空）
 * 原始：features.py `_c_rsi14` → `(rsi - 50) / 50`，RSI 用 `_rolling_mean` 的简单均值版本（非 Wilder 平滑）。
 * 手机端反过来定义 score（`(50 - rsi)/50`），因为页面要表达的是「现在该偏多还是偏空」。
 */
private fun rsiDeviation(bars: List<Bar>, t: Int, ts: Int): FactorScore? {
    if (t < 14) return null
    var gain = 0.0
    var loss = 0.0
    for (i in t - 13..t) {
        val d = bars[i].close - bars[i - 1].close
        if (d >= 0) gain += d else loss += -d
    }
    val avgG = gain / 14.0
    val avgL = loss / 14.0
    val rsi = if (avgL <= 1e-12) 100.0 else 100.0 - 100.0 / (1.0 + avgG / avgL)
    return FactorScore(
        name = "RSI14",
        value = rsi,
        ts = ts,
        note = when {
            rsi >= 80 -> "RSI ${fmt(rsi, 0)} 严重超买"
            rsi >= 70 -> "RSI ${fmt(rsi, 0)} 超买"
            rsi <= 20 -> "RSI ${fmt(rsi, 0)} 严重超卖"
            rsi <= 30 -> "RSI ${fmt(rsi, 0)} 超卖"
            else -> "RSI ${fmt(rsi, 0)} 中性"
        },
        id = "RSI14",
        score = clampUnit((50.0 - rsi) / 50.0),
        unit = "",
        group = FactorGroup.REVERSAL,
    )
}

/**
 * 九转计数（TD Sequential setup 段）：`count / 9`，上升计数偏空、下降计数偏多。
 * 原始：本项目 `ui/.../indicator/Indicators.kt:570 tdSequential()`（同花顺「神奇九转」口径）——
 * AlphaMaster 里没有这个因子，属于国内软件惯例，作为补充放进反转组。
 */
private fun tdCount(bars: List<Bar>, t: Int, ts: Int): FactorScore? {
    val pts = tdSequential(bars)
    val last = pts.lastOrNull { it.index == t } ?: return FactorScore(
        name = "九转",
        value = 0.0,
        ts = ts,
        note = "无计数（方向不连续）",
        id = "TD9",
        score = 0.0,
        unit = "",
        group = FactorGroup.REVERSAL,
    )
    val signed = if (last.up) last.count else -last.count
    return FactorScore(
        name = "九转",
        value = signed.toDouble(),
        ts = ts,
        note = when {
            last.up && last.count >= 9 -> "上升 9 转完整，警惕见顶"
            last.up -> "上升 ${last.count} 转（未走完）"
            last.count >= 9 -> "下降 9 转完整，关注见底"
            else -> "下降 ${last.count} 转（未走完）"
        },
        id = "TD9",
        score = clampUnit(-signed / 9.0),
        unit = "转",
        group = FactorGroup.REVERSAL,
    )
}

/**
 * 量比：`volume[t] / MA20(volume)`
 * 原始：features.py `_c_vol_ratio` → `volume / (cls._ma20(volume) + eps)`
 */
private fun volumeRatio(bars: List<Bar>, t: Int, ts: Int): FactorScore? {
    val ma20 = meanVolume(bars, t, 20) ?: return null
    if (ma20 <= 1e-9) return null
    val r = bars[t].volume / ma20
    return FactorScore(
        name = "量比",
        value = r,
        ts = ts,
        note = when {
            r >= 2.0 -> "放量 ${fmt(r)} 倍，资金异动"
            r >= 1.2 -> "温和放量 ${fmt(r)} 倍"
            r <= 0.6 -> "缩量 ${fmt(r)} 倍"
            else -> "量能持平（${fmt(r)} 倍）"
        },
        id = "VOL_RATIO",
        score = clampUnit((r - 1.0)),
        unit = "倍",
        group = FactorGroup.VOLUME,
    )
}

/**
 * 量能 Z 分：`(volume - MA20(volume)) / STD20(volume)`，clamp ±5
 * 原始：features.py `_c_vol_z`
 */
private fun volumeZ(bars: List<Bar>, t: Int, ts: Int): FactorScore? {
    val ma20 = meanVolume(bars, t, 20) ?: return null
    val sd = stdevVolume(bars, t, 20)
    if (sd <= 1e-9) return null
    val z = ((bars[t].volume - ma20) / sd).coerceIn(-5.0, 5.0)
    return FactorScore(
        name = "量能Z",
        value = z,
        ts = ts,
        note = when {
            z >= 2.0 -> "量能 ${fmt(z)}σ，异常放量"
            z <= -2.0 -> "量能 ${fmt(z)}σ，异常缩量"
            else -> "量能 ${fmt(z)}σ，正常区间"
        },
        id = "VOL_Z",
        score = clampUnit(z / 2.0),
        unit = "σ",
        group = FactorGroup.VOLUME,
    )
}

/**
 * 量能斜率（换手趋势）：对 `volume / MA20(volume)` 做 5 根因果线性回归斜率，再除以均值
 * 原始：features.py `_linear_slope()`（`_c_slope20` 用它算价格斜率，这里换成量能比），窗口 5。
 */
private fun volumeSlope(bars: List<Bar>, t: Int, ts: Int): FactorScore? {
    if (t < 25) return null
    val ratios = ArrayList<Double>(5)
    for (i in t - 4..t) {
        val ma = meanVolume(bars, i, 20) ?: return null
        ratios += if (ma > 1e-9) bars[i].volume / ma else 1.0
    }
    val m = ratios.average()
    if (m <= 1e-9) return null
    val slope = linearSlope(ratios) / m * 100.0
    return FactorScore(
        name = "量能斜率",
        value = slope,
        ts = ts,
        note = when {
            slope >= 30 -> "量能快速抬升（+${fmt(slope)}%/根）"
            slope <= -30 -> "量能快速萎缩（${fmt(slope)}%/根）"
            else -> "量能斜率 ${fmt(slope)}%/根"
        },
        id = "SLOPE5",
        score = clampUnit(slope / 40.0),
        unit = "%/根",
        group = FactorGroup.VOLUME,
    )
}

/**
 * 量价相关（背离）：`corr(logRet, log(volume / MA20(volume)), 10)`
 * 原始：features.py `_c_pv_corr` → `cls._ts_corr(ret, log_vol_ratio, 10)`，窗口 10。
 * 正=量价配合，负=量增价跌/量缩价涨（背离），背离在 AlphaMaster 里是重点剪枝对象。
 */
private fun priceVolumeCorr(bars: List<Bar>, t: Int, ts: Int): FactorScore? {
    if (t < 30) return null
    val w = 10
    val xs = ArrayList<Double>(w)
    val ys = ArrayList<Double>(w)
    for (i in t - w + 1..t) {
        xs += if (bars[i - 1].close > 0) ln(bars[i].close / bars[i - 1].close) else 0.0
        val ma = meanVolume(bars, i, 20) ?: return null
        val r = if (ma > 1e-9) bars[i].volume / ma else 1.0
        ys += ln(r.coerceAtLeast(1e-6))
    }
    val corr = pearson(xs, ys)
    return FactorScore(
        name = "量价相关",
        value = corr,
        ts = ts,
        note = when {
            corr >= 0.5 -> "量价配合（${fmt(corr)}），趋势健康"
            corr <= -0.5 -> "量价背离（${fmt(corr)}），警惕假动作"
            else -> "量价相关 ${fmt(corr)}，弱相关"
        },
        id = "PV_CORR",
        score = clampUnit(corr),
        unit = "",
        group = FactorGroup.VOLUME,
    )
}

/**
 * 波动率（20 日）：`std(logRet, 20)`
 * 原始：features.py `_rvol(close, 20)` → 收益率标准差（`_c_rvol` 再套 log1p + 归一化）。
 * 方向：波动不是多空信号，这里按「风险」给分——日波动 2% 为基准，越高越扣分。
 */
private fun volatility(bars: List<Bar>, t: Int, ts: Int): FactorScore? {
    if (t < 21) return null
    val rets = ArrayList<Double>(20)
    for (i in t - 19..t) {
        if (bars[i - 1].close > 0) rets += ln(bars[i].close / bars[i - 1].close)
    }
    if (rets.size < 20) return null
    val sd = stdev(rets) * 100.0
    return FactorScore(
        name = "波动率",
        value = sd,
        ts = ts,
        note = when {
            sd >= 4.0 -> "日波动 ${fmt(sd)}%，高波动高风险"
            sd <= 1.5 -> "日波动 ${fmt(sd)}%，低波动稳健"
            else -> "日波动 ${fmt(sd)}%，常态"
        },
        id = "RVOL",
        score = clampUnit(-(sd - 2.0) / 3.0),
        unit = "%",
        group = FactorGroup.VOLATILITY,
    )
}

/**
 * 振幅压缩：`mean((high-low)/close, 5) / mean((high-low)/close, 20) - 1`
 * 原始：features.py `_c_hl_range` → `(high - low) / (close + eps)`；
 * 压缩比是本项目在它上面加的 5/20 组合（箱体收口、蓄势突破的经验口径）。
 */
private fun rangeCompression(bars: List<Bar>, t: Int, ts: Int): FactorScore? {
    if (t < 20) return null
    var r5 = 0.0
    var r20 = 0.0
    for (i in t - 19..t) {
        val b = bars[i]
        val r = if (b.close > 0) (b.high - b.low) / b.close else 0.0
        r20 += r
        if (i >= t - 4) r5 += r
    }
    r5 /= 5.0
    r20 /= 20.0
    if (r20 <= 1e-9) return null
    val ratio = r5 / r20
    val pct = (ratio - 1.0) * 100.0
    return FactorScore(
        name = "振幅压缩",
        value = pct,
        ts = ts,
        note = when {
            ratio <= 0.7 -> "近 5 日振幅比 20 日均值小 ${fmt(-pct)}%，箱体收口蓄势"
            ratio >= 1.4 -> "振幅放大 ${fmt(pct)}%，多空分歧加大"
            else -> "振幅变化 ${fmt(pct)}%"
        },
        id = "HL_RANGE",
        score = clampUnit((1.0 - ratio) / 0.4),
        unit = "%",
        group = FactorGroup.VOLATILITY,
    )
}

// ── 小工具（纯 Kotlin，无依赖；刻意不复用 chart/indicator 的滚动实现，
//    因为那边返回 List<Double?> 的暖机语义会让因子值被 null 稀释）────────────────

/** 末尾 [n] 根收盘均值（不含未来数据）。 */
private fun meanClose(bars: List<Bar>, t: Int, n: Int): Double? {
    if (t < n - 1) return null
    var s = 0.0
    for (i in t - n + 1..t) s += bars[i].close
    return s / n
}

private fun stdevClose(bars: List<Bar>, t: Int, n: Int): Double {
    val m = meanClose(bars, t, n) ?: return 0.0
    var s = 0.0
    for (i in t - n + 1..t) {
        val d = bars[i].close - m
        s += d * d
    }
    return sqrt(s / n)
}

private fun meanVolume(bars: List<Bar>, t: Int, n: Int): Double? {
    if (t < n - 1) return null
    var s = 0.0
    for (i in t - n + 1..t) s += bars[i].volume
    return s / n
}

private fun stdevVolume(bars: List<Bar>, t: Int, n: Int): Double {
    val m = meanVolume(bars, t, n) ?: return 0.0
    var s = 0.0
    for (i in t - n + 1..t) {
        val d = bars[i].volume - m
        s += d * d
    }
    return sqrt(s / n)
}

private fun stdev(xs: List<Double>): Double {
    if (xs.isEmpty()) return 0.0
    val m = xs.sum() / xs.size
    var s = 0.0
    for (x in xs) s += (x - m) * (x - m)
    return sqrt(s / xs.size)
}

/** 因果线性回归斜率（x = 0..n-1），与 features.py `_linear_slope` 同口径（除以均值前的那一版）。 */
private fun linearSlope(xs: List<Double>): Double {
    val n = xs.size
    if (n < 2) return 0.0
    val xm = (n - 1) / 2.0
    val ym = xs.sum() / n
    var num = 0.0
    var den = 0.0
    for (i in 0 until n) {
        val dx = i - xm
        num += dx * (xs[i] - ym)
        den += dx * dx
    }
    return if (den <= 1e-12) 0.0 else num / den
}

/** 皮尔逊相关（退化序列返回 0，与 evaluator.py `_ts_corr` 的 mask 行为一致）。 */
private fun pearson(xs: List<Double>, ys: List<Double>): Double {
    val n = min(xs.size, ys.size)
    if (n < 3) return 0.0
    val mx = xs.take(n).sum() / n
    val my = ys.take(n).sum() / n
    var cov = 0.0
    var sx = 0.0
    var sy = 0.0
    for (i in 0 until n) {
        val dx = xs[i] - mx
        val dy = ys[i] - my
        cov += dx * dy
        sx += dx * dx
        sy += dy * dy
    }
    if (sx <= 1e-12 || sy <= 1e-12) return 0.0
    return cov / sqrt(sx * sy)
}

private fun clampUnit(v: Double): Double = when {
    v.isNaN() -> 0.0
    v > 1.0 -> 1.0
    v < -1.0 -> -1.0
    else -> v
}


internal fun fmt(v: Double, decimals: Int = 1): String {
    val neg = v < 0
    val p = Math.pow(10.0, decimals.toDouble())
    val r = Math.round(abs(v) * p) / p
    // Locale.US：部分系统区域把小数点点成逗号，数字列会跟着错位（对齐靠 tnum，符号必须稳）。
    val s = if (decimals == 0) r.toLong().toString() else String.format(java.util.Locale.US, "%.${decimals}f", r)
    return if (neg && r != 0.0) "-$s" else s
}

/**
 * 设置页 `factorSets` 的逗号串 → 因子组集合。
 *
 * 代号用全称（TREND/REVERSAL/VOLATILITY/VOLUME，见 DisplayPrefs.FactorIds）：
 * 缩写 VOL 会和成交量指标撞名。空串或全是未知代号时回落到全开，与 DisplayPrefs.load() 一致。
 */
fun factorGroupsFrom(csv: String): Set<FactorGroup> {
    val picked = csv.split(',')
        .map { it.trim().uppercase() }
        .mapNotNull { name -> FactorGroup.entries.firstOrNull { it.name == name } }
        .toSet()
    return picked.ifEmpty { FactorGroup.entries.toSet() }
}

/** 设置页 `factorRank` 的三种排序口径。 */
object FactorRankMode {
    const val SCORE = "SCORE"
    const val STRENGTH = "STRENGTH"
    const val PCT = "PCT"

    fun label(mode: String): String = when (mode) {
        STRENGTH -> "因子强度"
        PCT -> "数值大小"
        else -> "综合贡献"
    }
}

/**
 * 按设置口径排因子表 —— **保持分组连续**，这是界面分组头的前提。
 *
 * 不能只做一次全局排序：SCORE/STRENGTH 口径下因子会跨组交错，界面就会重复画
 * 「趋势 / 量能 / 反转 / 趋势…」这些组头，每组数字还对不上行数。
 * 所以先按 [FactorGroup] 固定顺序分组（趋势→反转→波动→量能），组内再按口径排序：
 *
 * · SCORE：按「对综合评分的贡献」= 组权重 × |score| 降序（趋势组权重最高）；
 * · STRENGTH：纯 |score| 降序，谁最极端谁在前；
 * · PCT：按 value 降序（数值本身，方便看「动量 8.1% → 量比 1.3 倍」这种量级）。
 */
fun arrangeScores(scores: List<FactorScore>, mode: String): List<FactorScore> {
    val cmp: Comparator<FactorScore> = when (mode) {
        FactorRankMode.STRENGTH -> compareByDescending { abs(it.score) }
        FactorRankMode.PCT -> compareByDescending { it.value }
        else -> compareByDescending { it.group.weight() * abs(it.score) }
    }
    val byGroup = scores.groupBy { it.group }
    return FactorGroup.entries.flatMap { g -> byGroup[g].orEmpty().sortedWith(cmp) }
}

/**
 * 时序 IC（样本内）：每个因子的分数与「将来 [horizon] 日收益」的相关系数，值域 [-1, 1]。
 *
 * 出处：AlphaMaster `model_core/evaluator.py:_compute_ic_rankic` —— 原实现对每个品种算时间维
 * Pearson 当 IC、Spearman 当 RankIC，再跨品种取均值。手机端只有一只票的一条日线序列，
 * 所以这里是**单品种、样本内**的近似：取最近 [samples] 个截面，每个截面 t 用
 * `allBars.subList(0, t + 1)` 复用 [factorRank] 同一套公式（保证 IC 里算的就是表里显示的，
 * 不另写一份），再和 `close[t+horizon]/close[t]-1` 求 Pearson。
 *
 * 用途：设置页 `factorIcGate`（×100 存）拿它当入选门槛 —— |IC| 低于门槛的因子说明在这只票
 * 这段历史上没有预测力，默认折叠。**不是**全市场 IC，不能拿来当选股依据。
 */
fun factorIc(
    allBars: List<Bar>,
    cfg: FactorConfig = FactorConfig(),
    horizon: Int = 5,
    samples: Int = 20,
    parallel: Boolean = true,
): Map<String, Double> {
    // 截面太少（默认 20 个）时并行的唤醒成本 ≈ 收益，实测 20 截面 10ms→10ms、还偶发 0.85×，
    // 所以门槛定在 PARALLEL_MIN_SECTIONS：低于它老实串行，别为了"看起来并行"去抢线程。
    if (!parallel || samples < PARALLEL_MIN_SECTIONS) return factorIcSerial(allBars, cfg, horizon, samples)
    val n = allBars.size
    if (n < FACTOR_MIN_BARS + horizon + 3 || samples < 3) return emptyMap()
    // 先把「有效截面」挑出来（这步很便宜，但必须与串行口径一致：顺序、跳过条件、used 计数都一样）
    val sections = ArrayList<Int>(samples)
    for (s in 0 until samples) {
        val t = n - 1 - horizon - s
        if (t + 1 < FACTOR_MIN_BARS) break
        val base = allBars[t].close
        val fwd = allBars[t + horizon].close / base - 1.0
        if (base <= 0.0 || !fwd.isFinite()) continue
        sections.add(t)
    }
    if (sections.size < 3) return emptyMap()
    // 20 个截面彼此独立 → fan-out 到 os-compute；每段在自己的分片里算完，不做跨线程求和。
    val parts = ComputePipeline.mapBlocking(sections, tag = "factorIc", chunk = 1) { t ->
        val base = allBars[t].close
        val fwd = allBars[t + horizon].close / base - 1.0
        val snapshot = factorRank(allBars.subList(0, t + 1), cfg)
        if (snapshot.isEmpty()) null else {
            val m = LinkedHashMap<String, Double>(snapshot.size * 2)
            for (f in snapshot) if (f.id.isNotEmpty()) m[f.id] = f.score
            m to fwd
        }
    }
    // 合并顺序 = 截面顺序（sections 从近到远），与串行版往 xs/ys 追加的顺序完全一致
    val xs = LinkedHashMap<String, MutableList<Double>>()
    val ys = LinkedHashMap<String, MutableList<Double>>()
    var used = 0
    for (p in parts) {
        if (p == null) continue
        used++
        val (scores, fwd) = p
        for ((id, score) in scores) {
            xs.getOrPut(id) { ArrayList(samples) }.add(score)
            ys.getOrPut(id) { ArrayList(samples) }.add(fwd)
        }
    }
    if (used < 3) return emptyMap()
    val out = HashMap<String, Double>(xs.size)
    for ((id, series) in xs) {
        val target = ys[id] ?: continue
        out[id] = pearson(series, target)
    }
    return out
}


private const val PARALLEL_MIN_SECTIONS = 40

/** 批量打分并行门槛：总 K 线数低于这个值（≈ 2400 只 × 250 根）就串行，理由见 factorRankBatch 注释。 */
private const val PARALLEL_MIN_BARS = 600_000

/**
 * 分块大小：让每块大致够 1ms 的活，块数 ≈ 线程数 × 2（多一倍抗负载不均，又不至于提交几百个任务）。
 * 逐位一致性不受分块影响 —— 每块的边界与串行循环的起点完全一致，合并时按块顺序展平。
 */
private fun chunkOf(count: Int, threads: Int = com.ceres.data.perf.Pools.computeLimit): Int =
    (count / (threads * 2)).coerceAtLeast(1)

/**
 * `factorIc` 的串行版本：**保留在代码里是有意的** —— 并行版每次改动都要跟它对一遍逐位结果
 * （`tools/smoke/com/ceres/preview/PipelineBench.kt` 里断言 bit-equal），
 * 否则"提速"很容易顺手改了数值而没人发现。
 */
fun factorIcSerial(
    allBars: List<Bar>,
    cfg: FactorConfig = FactorConfig(),
    horizon: Int = 5,
    samples: Int = 20,
): Map<String, Double> {
    val n = allBars.size
    if (n < FACTOR_MIN_BARS + horizon + 3 || samples < 3) return emptyMap()
    val xs = HashMap<String, MutableList<Double>>()
    val ys = HashMap<String, MutableList<Double>>()
    var used = 0
    for (s in 0 until samples) {
        val t = n - 1 - horizon - s
        // 截面还必须够长，否则 factorRank 会返回空表（它自己会挡住 < FACTOR_MIN_BARS）
        if (t + 1 < FACTOR_MIN_BARS) break
        val base = allBars[t].close
        val fwd = allBars[t + horizon].close / base - 1.0
        if (base <= 0.0 || !fwd.isFinite()) continue
        val snapshot = factorRank(allBars.subList(0, t + 1), cfg)
        if (snapshot.isEmpty()) continue
        used++
        for (f in snapshot) {
            if (f.id.isEmpty()) continue
            xs.getOrPut(f.id) { ArrayList(samples) }.add(f.score)
            ys.getOrPut(f.id) { ArrayList(samples) }.add(fwd)
        }
    }
    if (used < 3) return emptyMap()
    val out = HashMap<String, Double>(xs.size)
    for ((id, series) in xs) {
        val target = ys[id] ?: continue
        out[id] = pearson(series, target)
    }
    return out
}

// ── 批量与异步入口（多线程管线对外面）────────────────────────────────────────────

/**
 * 多标的批量打分：自选 30 只、板块成分 500 只这类场景一次算完。
 *
 * 为什么单个标的不用并行：`factorRank` 一只票只有 14 个小因子、每段几十微秒，
 * fan-out 的提交唤醒成本比计算本身还贵（bench：1 只需要 0.3ms，并行反而 0.9ms）。
 * 所以这里的并行粒度是**按标的**，一只标的一个任务，结果按输入顺序返回。
 *
 * @return `LinkedHashMap<secid, List<FactorScore>>`，顺序与入参一致（UI 的榜单顺序因此稳定）
 */
fun factorRankBatch(
    series: List<Pair<String, List<Bar>>>,
    cfg: FactorConfig = FactorConfig(),
    parallel: Boolean = true,
): Map<String, List<FactorScore>> {
    if (series.isEmpty()) return emptyMap()
    // 并行门槛：总 K 线数太少就别开线程池。实测 300 只 × 250 根（7.5 万根）串行 27ms、
    // 每只只有 0.09ms 的活，提交+唤醒反而更贵（并行 0.77–1.4× 来回抖）；
    // 3000 只 × 250 根（75 万根）串行 ~270ms 时并行走 2.5–3×。门槛取 60 万根。
    val totalBars = if (parallel) series.sumOf { it.second.size } else 0
    if (!parallel || series.size < 2 || totalBars < PARALLEL_MIN_BARS) {
        val out = LinkedHashMap<String, List<FactorScore>>(series.size)
        for ((id, bars) in series) out[id] = factorRank(bars, cfg)
        return out
    }
    val parts = ComputePipeline.mapBlocking(series, tag = "factorRankBatch", chunk = chunkOf(series.size)) { (_, bars) ->
        factorRank(bars, cfg)
    }
    val out = LinkedHashMap<String, List<FactorScore>>(series.size)
    for (i in series.indices) out[series[i].first] = parts.getOrNull(i) ?: emptyList()
    return out
}

/**
 * `factorIc` 的 suspend 版：**真正把计算搬出组合线程**。
 * UI 侧把 `remember(bars) { factorIc(bars) }` 换成
 * `rememberLiveData(listOf("ic", bars)) { factorIcAsync(bars) }`（返回 Result），
 * 组合线程就一格都不占。本轮只提供入口，QuantScreen 由 Lead 接。
 */
suspend fun factorIcAsync(
    allBars: List<Bar>,
    cfg: FactorConfig = FactorConfig(),
    horizon: Int = 5,
    samples: Int = 20,
): Map<String, Double> = ComputePipeline.mapAsyncBlocking("factorIcAsync") {
    factorIc(allBars, cfg, horizon, samples, parallel = true)
}

/** `factorRank` 的 suspend 版（同上，给"一只票但 K 线很长"的场景）。 */
suspend fun factorRankAsync(allBars: List<Bar>, cfg: FactorConfig = FactorConfig()): List<FactorScore> =
    ComputePipeline.mapAsyncBlocking("factorRankAsync") { factorRank(allBars, cfg) }
