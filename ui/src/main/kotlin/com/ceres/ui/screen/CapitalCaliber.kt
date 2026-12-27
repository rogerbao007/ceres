package com.ceres.ui.screen

import com.ceres.data.Capital
import kotlin.math.abs


enum class CapitalCaliber {
    /** 东方财富「主力净流入」：委托单口径。 */
    EASTMONEY,

    /** 新浪 `r0..r3` 资金流向分档（东财不可达时的回落）：档位阈值与东财不同，数值差 1.5~5.5%。 */
    SINA,

    /** 通达信逐笔分档（含我们算的近似值）：成交口径。 */
    TRADES,

    /** 来源字段缺失或无法识别 —— 不许猜，显示「口径未知」。 */
    UNKNOWN,
}

/**
 * 资金卡底部那行小字的全部信息。
 *
 * @property label     口径标签，见 [capitalCaliberNote]
 * @property diffHint  「口径差异较大」，仅在拿到**另一个口径**的同一指标且相对差超阈值时出现
 * @property showNumbers 五档是不是有真实数字。全 0 属于「该源没给」而不是「没有流入」，
 *   必须整卡降级成一句说明 —— 港美资金卡曾因此显示过「0.00 亿 流入」，是假数。
 */
data class CapitalCaliberNote(
    val caliber: CapitalCaliber,
    val label: String,
    val diffHint: String?,
    val showNumbers: Boolean,
)

/** 差异阈值：两个口径的「主力净额」相对差超过它，就在小字后加一句提示。 */
const val CAPITAL_CALIBER_DIFF_THRESHOLD = 0.10


fun capitalCaliberOf(source: String?): CapitalCaliber {
    val s = source?.trim().orEmpty()
    if (s.isEmpty()) return CapitalCaliber.UNKNOWN
    val lower = s.lowercase()
    return when {
        lower == "sina" || s.contains("新浪") -> CapitalCaliber.SINA
        lower == "em" || lower == "eastmoney" || s.contains("东财") || s.contains("东方财富") -> CapitalCaliber.EASTMONEY
        lower == "tdx" || s.contains("逐笔") || s.contains("通达信") -> CapitalCaliber.TRADES
        else -> CapitalCaliber.UNKNOWN
    }
}

/**
 * 口径判定：**先看 `origin`（机器标记），没有再退回 `source` 文案**。
 *
 * 这是唯一应该被 UI 调用的入口。`origin` 是数据层给契约的机器可读标记
 * （`em` / `sina` / `tdx` / 空），语义不许改；`source` 是给人看的措辞，随时会改。
 */
fun capitalCaliberOfCapital(cap: Capital): CapitalCaliber {
    val byOrigin = capitalCaliberOf(cap.origin)
    return if (byOrigin != CapitalCaliber.UNKNOWN) byOrigin else capitalCaliberOf(cap.source)
}

/** 五档 + 主力是否全为 0（= 源没给数据，而不是"没有流入"）。 */
fun capitalIsBlank(cap: Capital): Boolean =
    cap.mainNet == 0.0 && cap.superNet == 0.0 && cap.largeNet == 0.0 &&
        cap.mediumNet == 0.0 && cap.smallNet == 0.0

/**
 * 相对差（用于比较两个口径），分母取两者的最大值 —— 这样「0.5 亿 vs -0.5 亿」
 * 也会被判成 200%（超过阈值），而不是被 `|a-b|/|a|` 的符号问题掩盖。
 */
fun capitalCaliberGap(shown: Double, other: Double): Double {
    val denom = maxOf(abs(shown), abs(other))
    return if (denom <= 0.0) 0.0 else abs(shown - other) / denom
}

/**
 * 生成资金卡的口径说明。
 *
 * @param crossMainNet 用**另一个口径**算出的同日「主力净额」，拿不到就传 null。
 *   只有 `Capital` 本身是东财口径时才值得去取（见 `StockScreen` 的注释：那是"对不对得上"的自检）。
 * @param threshold 相对差阈值，默认 [CAPITAL_CALIBER_DIFF_THRESHOLD]
 */
fun capitalCaliberNote(
    cap: Capital,
    crossMainNet: Double? = null,
    threshold: Double = CAPITAL_CALIBER_DIFF_THRESHOLD,
): CapitalCaliberNote {
    val caliber = capitalCaliberOfCapital(cap)

    //  · 东财 fflow 的超大/大/中/小单是**委托单**分档（按下单金额，含撤单，故会偏大）；
    //  · 逐笔腿是**成交**分档（按真实成交的单笔金额，且要翻全天）；
    //  · 新浪 `r0..r3` 也是**成交**分档，但档位阈值与逐笔不同（差 1.5–5.5%）。

    val label = when (caliber) {
        CapitalCaliber.EASTMONEY -> "东财口径 · 委托单（按下单金额分档，含撤单）"
        CapitalCaliber.SINA -> "新浪口径 · 成交（按单笔成交额分档，阈值与东财不同）"
        CapitalCaliber.TRADES -> "逐笔成交口径（该源无东财数据）"
        // 来源缺失/认不出：宁可说不知道，也不冒充东财。
        CapitalCaliber.UNKNOWN -> "口径未知"
    }
    val blank = capitalIsBlank(cap)
    val hint = if (!blank && crossMainNet != null && crossMainNet != 0.0 &&
        capitalCaliberGap(cap.mainNet, crossMainNet) > threshold
    ) {
        "口径差异较大"
    } else {
        null
    }
    return CapitalCaliberNote(caliber, label, hint, !blank)
}
