package com.ceres.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.Bar
import com.ceres.ui.indicator.SRLevel
import com.ceres.ui.indicator.SrConfig
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.indicator.SrKind
import com.ceres.ui.indicator.atr
import com.ceres.ui.indicator.ema
import com.ceres.ui.theme.Pal
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import com.ceres.ui.theme.OsShapes


enum class TrendBias(val label: String) {
    LONG("偏多"),
    SHORT("偏空"),
    NEUTRAL("观望"),
}


data class TrendPart(val label: String, val points: Int)


data class TrendVerdict(
    val bias: TrendBias,
    val score: Int,
    val parts: List<TrendPart>,
    val structure: String,
    val position: String,
    val volume: String,
    val volatility: String,
    val keyLevels: String,
    val reasons: List<String>,
    val risks: List<String>,
)


data class TrendConfig(
    val biasThreshold: Int = 40,
    val volumeSurge: Double = 1.5,
    val volumeShrink: Double = 0.7,
    val structWindow: Int = 40,
    val showRisk: Boolean = true,
)

/** 设置页「趋势分析」组 → [TrendConfig]。 */
fun trendConfigFromPrefs(): TrendConfig = TrendConfig(
    biasThreshold = when (DisplayPrefs.paSensitivity) {
        1 -> 50
        3 -> 30
        else -> 40
    },
    volumeSurge = DisplayPrefs.paVolumeSurge / 10.0,
    volumeShrink = DisplayPrefs.paVolumeShrink / 10.0,
    structWindow = DisplayPrefs.paStructWindow.coerceIn(10, 120),
    showRisk = DisplayPrefs.paRiskHint,
)

/**
 * 设置页「支撑阻力」组 → [SrConfig]。
 *
 * 说明：设置页的 `srTolerance`（ATR 倍数）在原 Python 项目里用于**多周期聚类容差**，
 * 当前 Kotlin 实现是单周期密度剖面，没有聚类步骤，所以这里不假装支持它；
 * 能一一对应的是分箱密度（srBinWidth）、峰显著性（srMinTouches）、半衰期（srHalfLife）、
 * 输出条数（srLevels）与成交量加权（srVolumeWeighted）。
 */
fun srConfigFromPrefs(): SrConfig {
    val bins = when (DisplayPrefs.srBinWidth) {
        15 -> 150
        50 -> 70
        else -> 100
    }
    val prominence = when (DisplayPrefs.srMinTouches) {
        2 -> 0.05
        5 -> 0.10
        else -> 0.07
    }
    val window = 40
    val decay = when (val half = DisplayPrefs.srHalfLife) {
        0 -> 0.0
        else -> 1.0 - Math.pow(0.5, window.toDouble() / half)
    }
    return SrConfig(
        window = window,
        bins = bins,
        zonesPerSide = DisplayPrefs.srLevels.coerceIn(1, 5),
        volumeWeighted = DisplayPrefs.srVolumeWeighted,
        minProminence = prominence,
        decay = decay.coerceIn(0.0, 0.9),
    )
}

/** 区间位置回看的 K 线根数（约 3 个月日线）。 */
private const val POSITION_LOOKBACK = 60

/** 打分满分：EMA 排列 30 + 摆动结构 25 + 区间位置 10 + 量价 15（波动只出文字，不计分）。 */
private const val TREND_MAX_SCORE = 80

/** 打分阈值：超过它才给方向。40 是「多数维度同向」的经验值，低于它会频繁在两个方向间跳。 */
private const val BIAS_THRESHOLD = 40

/**
 * 趋势分析主入口。数据不足 [POSITION_LOOKBACK] 根返回 null（卡片显示"数据不足"，不要编结论）。
 *
 * @param sr 支撑阻力位（由 `indicator/SupportResistance.kt` 算出），用于拼"关键位"那句话；
 *           传空列表也可以，只是关键位一栏会退回"未识别到密集区"。
 */
fun analyzeTrend(
    bars: List<Bar>,
    sr: List<SRLevel> = emptyList(),
    cfg: TrendConfig = trendConfigFromPrefs(),
): TrendVerdict? {
    if (bars.size < POSITION_LOOKBACK) return null
    val window = bars.takeLast(POSITION_LOOKBACK)
    val price = bars.last().close
    if (!price.isFinite() || price <= 0.0) return null

    val closes = bars.map { it.close }
    val e20 = ema(closes, 20).lastOrNull()
    val e60 = ema(closes, 60).lastOrNull()
    val atr14 = atr(bars, 14).lastOrNull()

    var score = 0

    var emaPts = 0
    var structPts = 0
    var posPts = 0
    var volPts = 0
    val reasons = mutableListOf<String>()
    val risks = mutableListOf<String>()

    // ── 维度 1：EMA 排列 ────────────────────────────────────────────────
    val emaText: String
    if (e20 != null && e60 != null) {
        when {
            e20 > e60 && price > e20 -> {
                score += 30
                emaPts = 30
                emaText = "多头排列，价格在 EMA20 之上"
                reasons += "EMA20 ${fmt(e20)} > EMA60 ${fmt(e60)}，且现价在 EMA20 上方"
            }
            e20 < e60 && price < e20 -> {
                score -= 30
                emaPts = -30
                emaText = "空头排列，价格在 EMA20 之下"
                reasons += "EMA20 ${fmt(e20)} < EMA60 ${fmt(e60)}，且现价在 EMA20 下方"
            }
            else -> {
                emaText = "均线缠绕，方向不明"
                reasons += "EMA20 ${fmt(e20)} 与 EMA60 ${fmt(e60)} 交错，价格夹在中间"
            }
        }
    } else {
        emaText = "样本不足，均线未成形"
    }

    // ── 维度 2：结构（最近两个摆动高/低点）────────────────────────────────
    val swings = swingPoints(bars.takeLast(cfg.structWindow.coerceAtLeast(10)), left = 3, right = 3)
    val highs = swings.filter { it.second }.takeLast(2)
    val lows = swings.filter { !it.second }.takeLast(2)
    val structure: String
    if (highs.size == 2 && lows.size == 2) {
        val hh = highs[1].first > highs[0].first
        val hl = lows[1].first > lows[0].first
        val lh = highs[1].first < highs[0].first
        val ll = lows[1].first < lows[0].first
        structure = when {
            hh && hl -> "上升结构（更高的高点 + 更高的低点）"
            lh && ll -> "下降结构（更低的高点 + 更低的低点）"
            hh && ll -> "扩张震荡（高点更高、低点更低）"
            else -> "收敛震荡（高点更低、低点更高）"
        }
        if (hh && hl) { score += 25; structPts = 25 }
        if (lh && ll) { score -= 25; structPts = -25 }
        reasons += "摆动高点 ${fmt(highs[0].first)} → ${fmt(highs[1].first)}，" +
            "摆动低点 ${fmt(lows[0].first)} → ${fmt(lows[1].first)}"
    } else {
        structure = "摆动点不足，结构待确认"
    }

    // ── 维度 3：区间位置 ────────────────────────────────────────────────
    val hi = window.maxOf { it.high }
    val lo = window.minOf { it.low }
    // 整段没有波动（hi==lo，常见于停牌/一字板/只有 1 根有效 K）时**不判分位**：
    // 以前兜底成 50%，界面读起来像"算出来的中线位置"，其实是"没数据"（R4 C-03）。
    val flat = hi <= lo
    val pct = if (!flat) ((price - lo) / (hi - lo) * 100).coerceIn(0.0, 100.0) else 0.0
    val position = if (flat) "区间位置不判（本段 ${fmt(lo)} 无波动）"
    else "区间 ${pct.toInt()}% 分位（${fmt(lo)} ~ ${fmt(hi)}）"
    when {
        flat -> Unit
        pct >= 80 -> {
            score += 10
            posPts = 10
            risks += "已在区间上沿附近，追高的回撤风险大"
        }
        pct <= 20 -> {
            score -= 10
            posPts = -10
            risks += "已在区间下沿附近，注意破位加速"
        }
    }

    // ── 维度 4：量价一致性 ──────────────────────────────────────────────
    val recentVol = window.takeLast(5).map { it.volume }.average()
    val baseVol = window.takeLast(25).take(20).map { it.volume }.average()
    // 基准段量能为 0（缺量数据/全停牌）时**不判量价**：以前兜底成比值 1.0 → 文案「量能平稳」，
    // 等于用"没有数据"给出一个结论（R4 C-03）。这里留 null，后面既不打分也不写结论。
    val volRatio: Double? = if (baseVol > 0 && recentVol > 0) recentVol / baseVol else null
    val up5 = window.last().close >= window[window.size - 5].close
    val surge = cfg.volumeSurge
    val shrink = cfg.volumeShrink
    val volume = when {
        volRatio == null -> "量能基准缺失，不判量价"
        volRatio >= surge && up5 -> "价涨量增，量价一致"
        volRatio >= surge && !up5 -> "价跌量增，抛压偏重"
        volRatio <= shrink && up5 -> "缩量上涨，追多意愿不足"
        volRatio <= shrink && !up5 -> "缩量下跌，抛压收敛"
        else -> "量能平稳"
    }
    if (volRatio != null && volRatio >= surge) {
        if (up5) { score += 15; volPts = 15 } else { score -= 15; volPts = -15 }
        reasons += "近 5 根均量是前 20 根的 ${"%.2f".format(volRatio)} 倍，价格 ${if (up5) "上行" else "下行"}"
    } else if (volRatio != null && volRatio <= shrink) {
        reasons += "近 5 根均量只有前 20 根的 ${"%.2f".format(volRatio)} 倍，属于缩量"
    }

    // ── 维度 5：波动（ATR 占价比）────────────────────────────────────────
    val atrPct = if (atr14 != null) atr14 / price * 100 else Double.NaN
    val volatility = if (atrPct.isFinite()) "ATR14 ${fmt(atr14 ?: 0.0)}（占现价 ${"%.2f".format(atrPct)}%）" else "ATR 未成形"
    if (atrPct.isFinite() && atrPct > 4.0) risks += "日均波动 ${"%.1f".format(atrPct)}%，止损位要放宽或减仓"

    // ── 关键位 ─────────────────────────────────────────────────────────
    val sup = sr.filter { it.kind == SrKind.SUPPORT && it.price <= price }.maxByOrNull { it.price }
    val res = sr.filter { it.kind == SrKind.RESISTANCE && it.price >= price }.minByOrNull { it.price }
    val keyLevels = buildString {
        append(sup?.let { "支撑 ${fmt(it.price)}" } ?: "支撑 未识别")
        append(" · ")
        append(res?.let { "阻力 ${fmt(it.price)}" } ?: "阻力 未识别")
    }
    // 关键位离得越近，越不适合顺势追单 —— 这是价格行为里最常用的一条纪律
    if (res != null && abs(res.price - price) / price < 0.01) risks += "距上方阻力 ${fmt(res.price)} 不足 1%，突破前追多性价比低"
    if (sup != null && abs(price - sup.price) / price < 0.01) risks += "距下方支撑 ${fmt(sup.price)} 不足 1%，破位要果断"

    val bias = when {
        score >= cfg.biasThreshold -> TrendBias.LONG
        score <= -cfg.biasThreshold -> TrendBias.SHORT
        else -> TrendBias.NEUTRAL
    }
    if (bias == TrendBias.NEUTRAL) risks += "各维度不同向，方向性交易胜率低"
    if (risks.isEmpty()) risks += "结构清晰时也应设好止损，本卡不构成投资建议"
    if (reasons.isEmpty()) reasons += emaText

    if (!cfg.showRisk) risks.clear()
    return TrendVerdict(
        bias = bias,
        score = score.coerceIn(-100, 100),
        parts = listOf(
            TrendPart("EMA 排列", emaPts),
            TrendPart("摆动结构", structPts),
            TrendPart("区间位置", posPts),
            TrendPart("量价", volPts),
        ),
        structure = structure,
        position = position,
        volume = volume,
        volatility = volatility,
        keyLevels = keyLevels,
        reasons = reasons,
        risks = risks,
    )
}

/**
 * 分形摆动点：某根的高点高于左右各 [left]/[right] 根 -> 摆动高点（second = true）；
 * 低点同理。返回 (price, isHigh) 序列，按时间升序。
 */
internal fun swingPoints(bars: List<Bar>, left: Int = 3, right: Int = 3): List<Pair<Double, Boolean>> {
    if (bars.size < left + right + 1) return emptyList()
    val out = ArrayList<Pair<Double, Boolean>>()
    for (i in left until bars.size - right) {
        var isHigh = true
        var isLow = true
        for (j in i - left..i + right) {
            if (j == i) continue
            if (bars[j].high >= bars[i].high) isHigh = false
            if (bars[j].low <= bars[i].low) isLow = false
        }
        if (isHigh) out += bars[i].high to true
        if (isLow) out += bars[i].low to false
    }
    return out
}

private fun fmt(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)


@Composable
fun TrendAnalysisCard(
    verdict: TrendVerdict?,
    modifier: Modifier = Modifier,

    periodLabel: String? = null,
) {
    val pal = Pal.current
    OsCard(modifier.fillMaxWidth()) {
        Column {
            SectionHeader(if (periodLabel != null) "趋势分析 · $periodLabel" else "趋势分析")
            Spacer(Modifier.height(10.dp))
            if (verdict == null) {
                Text(
                    "K 线不足 ${POSITION_LOOKBACK} 根，暂不给出结构判断。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                return@Column
            }
            val biasColor = when (verdict.bias) {
                TrendBias.LONG -> pal.up
                TrendBias.SHORT -> pal.down
                TrendBias.NEUTRAL -> pal.flat
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    verdict.bias.label,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = biasColor,
                )
                Spacer(Modifier.width(8.dp))
                Box(
                    Modifier
                        .clip(OsShapes.badge)
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        // 「结构分」会让人以为是"摆动结构"这一项（其实只占 25/80），改名综合分并写明满分
                        "综合分 ${verdict.score} · 满分 ${TREND_MAX_SCORE}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }


            val partsText = verdict.parts.joinToString(" · ") {
                val sign = if (it.points > 0) "+" else ""
                "${it.label} $sign${it.points}"
            }
            Text(
                partsText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
            )
            Text(
                // 单独一行：跟分项挤在一行时会在「波动只」处折行（实拍过），读起来像被截断
                "波动只看文字，不计分",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            )
            Spacer(Modifier.height(8.dp))
            DiagnosticRow("结构", verdict.structure)
            DiagnosticRow("位置", verdict.position)
            DiagnosticRow("量价", verdict.volume)
            DiagnosticRow("波动", verdict.volatility)
            DiagnosticRow("关键位", verdict.keyLevels)
            if (verdict.reasons.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text("依据", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                verdict.reasons.forEach {
                    Text(
                        "· $it",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("风险", style = MaterialTheme.typography.labelMedium, color = pal.limitUp)
            verdict.risks.forEach {
                Text(
                    "· $it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "规则化的价格行为诊断 · 先看结构再看结论 · 只描述当前客观状态，不构成投资建议。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                lineHeight = 14.sp,
            )
        }
    }
}

@Composable
private fun DiagnosticRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(48.dp),
        )
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
    }
}
