package com.ceres.ui.analysis

import com.ceres.data.Bar
import com.ceres.data.units.Units
import com.ceres.data.VolumeUnit
import com.ceres.ui.component.isShareUnit
import com.ceres.ui.component.formatVolume
import com.ceres.ui.component.swingPoints
import com.ceres.ui.indicator.SRLevel
import com.ceres.ui.indicator.SrKind
import com.ceres.ui.indicator.atr
import com.ceres.ui.indicator.boll
import com.ceres.ui.indicator.closes
import com.ceres.ui.indicator.ema
import com.ceres.ui.indicator.macd
import com.ceres.ui.indicator.mas
import com.ceres.ui.indicator.rsis
import com.ceres.ui.indicator.bulkTouchText
import com.ceres.ui.indicator.supportResistance
import com.ceres.ui.indicator.tdSequential
import com.ceres.ui.indicator.volPack
import kotlin.math.abs
import kotlin.math.roundToInt


private const val W_TREND = 26
private const val W_MOMENTUM = 18
private const val W_BOLL = 12
private const val W_VOLATILITY = 8
private const val W_VOLUME = 14
private const val W_STRUCTURE = 12
private const val W_LEVEL = 10

/** 判定「偏多 / 偏空」的门槛：±15 分以内算中性（再多空证据互相抵消时别硬给方向）。 */
private const val SR_WINDOW = 40   // 与 SrConfig() 默认 window 一致
internal const val STANCE_EDGE = 15.0

fun technicalReport(ctx: AnalysisContext): AnalystReport {
    // 数据顺序不保证：东财的分钟/日线回来是「新→旧」，先归一成时间升序再算指标，
    // 否则均线/结构全反（这个坑在图表那边已经踩过一次）。
    val bars = ctx.bars.chronological()
    // 港美个股的成交量单位是「股」（见 Common.kt 的 isShareUnit）：证据句写「手」会差 100 倍
    val volUnit = if (isShareUnit(ctx.secid)) VolumeUnit.SHARES else VolumeUnit.HANDS
    if (bars.size < 20) {
        return AnalystReport(
            role = AnalystRole.TECHNICAL,
            stance = Stance.NEUTRAL,
            score = 0,
            headline = "日线不足 20 根，技术面无法成形",
            weight = 0.0,
            caveats = listOf(NO_DATA),
            source = "本地规则引擎 · 日线指标",
        )
    }

    val n = bars.size
    val last = bars[n - 1]
    // 有实时快照就用现价（盘中还没收盘时最后一根是「未完成 K 线」，收盘价会一直变），

    val live = ctx.quote?.price?.takeIf { it > 0.0 }
    val price = live ?: last.close
    val caveats = ArrayList<String>()
    if (live == null) caveats += "缺实时快照，全部按最后一根收盘价 ${fmt(price)} 计算"
    if (n < 60) caveats += "日线仅 $n 根，MA60/EMA60 证据已跳过（结论权重相应重算）"

    val book = Ledger()

    // ── 1. 趋势：价格 vs 四条均线 + 排列方向 + EMA20/EMA60 关系 ────────────────────────
    run {
        val m = mas(bars)
        val ma5 = m.ma5.lv(n)
        val ma10 = m.ma10.lv(n)
        val ma20 = m.ma20.lv(n)
        val ma60 = m.ma60.lv(n)
        val e20 = ema(bars.closes(), 20).lv(n)
        val e60 = ema(bars.closes(), 60).lv(n)
        if (ma20 != null && ma5 != null && ma10 != null) {
            var s = 0
            val dev20 = (price / ma20 - 1.0) * 100.0
            // 站上 20 日线是「短线趋势未破」的最低门槛，给满 12 分；
            // 60 日线代表中期成本，站上去再多 10 分（中期方向不一致时短多也常是反弹）。
            s += if (price >= ma20) 12 else -12
            if (ma60 != null) s += if (price >= ma60) 10 else -10
            val bullStack = ma5 > ma10 && ma10 > ma20
            val bearStack = ma5 < ma10 && ma10 < ma20
            if (bullStack) s += 12
            if (bearStack) s -= 12
            if (e20 != null && e60 != null) s += if (e20 > e60) 8 else -8
            val stack = when {
                bullStack -> "多头排列"
                bearStack -> "空头排列"
                else -> "缠绕"
            }
            val emaRel = if (e20 != null && e60 != null) {
                "EMA20 ${fmt(e20)} ${if (e20 > e60) ">" else "<"} EMA60 ${fmt(e60)}"
            } else {
                "EMA 样本不足"
            }
            val title = when {
                s >= 20 -> "均线多头排列，价格站稳中期线"
                s <= -20 -> "均线空头排列，反弹受制于均线"
                else -> "均线缠绕，方向未明"
            }
            book.add(
                W_TREND,
                Evidence(
                    role = AnalystRole.TECHNICAL,
                    title = title,
                    detail = "收盘 ${fmt(price)} 位于 MA20（${fmt(ma20)}）${side(dev20)}${absPct(dev20)}，" +
                        "MA5 ${fmt(ma5)} ${cmp(ma5, ma10)} MA10 ${fmt(ma10)}（$stack）；$emaRel",
                    score = s.coerceIn(-100, 100),
                    metrics = listOf(
                        Metric("距 MA20", pctSigned(dev20), tone = if (dev20 >= 0) 1 else -1),
                        Metric("MA5", fmt(ma5), tone = if (ma5 > ma20) 1 else -1),
                        Metric("MA60", ma60?.let { fmt(it) } ?: "—"),
                    ),
                ),
            )
        } else {
            caveats += "均线未成形（样本太少），趋势维度已跳过"
        }
    }

    // ── 2. 动量：MACD（含最近 2 根内的金叉/死叉）+ RSI6/12/24 ────────────────────────────
    run {
        val md = macd(bars)
        val dif = md.dif.lv(n)
        val dea = md.dea.lv(n)
        val hist = md.hist.lv(n)
        val hist1 = md.hist.lv(n, 1)
        val dif1 = md.dif.lv(n, 1)
        val dea1 = md.dea.lv(n, 1)
        val r = rsis(bars)
        val r6 = r.rsi6.lv(n)
        val r12 = r.rsi12.lv(n)
        val r24 = r.rsi24.lv(n)
        if (dif != null && dea != null && hist != null && r6 != null) {
            var s = 0
            s += if (dif >= dea) 10 else -10
            // 刚交叉（前一根还在另一侧）比「早就金叉」信息量大得多，单独再加 8 分
            if (dif1 != null && dea1 != null) {
                if (dif > dea && dif1 <= dea1) s += 8
                if (dif < dea && dif1 >= dea1) s -= 8
            }
            if (hist1 != null) {
                if (hist > 0 && hist > hist1) s += 6
                if (hist > 0 && hist < hist1) s -= 3
                if (hist < 0 && hist < hist1) s -= 6
                if (hist < 0 && hist > hist1) s += 3
            }
            // RSI 在强趋势里会钝化，只在极端区给分，70/80 之间只扣 4 分
            if (r6 >= 80) s -= 10 else if (r6 >= 70) s -= 4 else if (r6 <= 20) s += 10 else if (r6 <= 30) s += 4
            // 刚交叉只标「发生了什么」，不标方向判断 —— 金叉当天 HIST 往往还是负的，
            // 早先写成「按 HIST 正负取名」会金叉标成死叉。
            val cross = when {
                dif1 != null && dea1 != null && dif > dea && dif1 <= dea1 -> "（前一根之后刚金叉）"
                dif1 != null && dea1 != null && dif < dea && dif1 >= dea1 -> "（前一根之后刚死叉）"
                else -> ""
            }
            // 标题必须与分数同向：实拍过「DIF>DEA、HIST 刚回正，但 RSI 偏高扣分」→ 总分 +11，
            // 之前写「动能指标互相抵消」，读起来像算错了。现在按分数正负/强弱取名。
            val title = when {
                s >= 12 -> "MACD 多头动能占优"
                s > 0 -> "动能偏多但强度有限"
                s <= -12 -> "MACD 空头动能占优"
                s < 0 -> "动能偏空但强度有限"
                else -> "动能多空相抵"
            }
            book.add(
                W_MOMENTUM,
                Evidence(
                    role = AnalystRole.TECHNICAL,
                    title = title,
                    detail = "DIF ${fmt(dif)} ${cmp(dif, dea)} DEA ${fmt(dea)}，HIST ${fmt(hist)}" +
                        "（较前一根${if (hist >= (hist1 ?: hist)) "回升" else "回落"} ${fmt(abs(hist - (hist1 ?: hist)))}）$cross；" +
                        "RSI6 ${fmt(r6)}、RSI12 ${fmt(r12 ?: r6)}、" +
                        "RSI24 ${fmt(r24 ?: r6)}；" +
                        // 指标值本身无量纲，读者核不了「在放大还是衰减」，所以再给一个带单位的相对量
                        (md.dif.getOrNull(n - 6)?.let {
                            "DIF 较 5 日前 ${if (dif >= it) "放大" else "衰减"} ${fmt(abs((dif - it) / kotlin.math.max(abs(it), 1e-9) * 100))}%"
                        } ?: "DIF 序列不足 6 根，无法给变化率"),
                    score = s.coerceIn(-100, 100),
                    metrics = listOf(
                        Metric("HIST", fmt(hist), tone = if (hist >= 0) 1 else -1),
                        Metric("DIF-DEA", fmt(dif - dea), tone = if (dif >= dea) 1 else -1),
                        Metric("RSI6", fmt(r6), tone = rsiTone(r6)),
                    ),
                ),
            )
        } else {
            caveats += "MACD/RSI 未成形，动量维度已跳过"
        }
    }

    // ── 3. 通道：BOLL %B（价格在上下轨之间的位置）+ 带宽收缩 ──────────────────────────
    run {
        val b = boll(bars)
        val up = b.upper.lv(n)
        val mid = b.mid.lv(n)
        val low = b.lower.lv(n)
        if (up != null && mid != null && low != null && up > low) {
            val pb = (price - low) / (up - low) * 100.0
            val bandW = (up - low) / mid * 100.0
            val avgBandW = (0 until 20).mapNotNull { k ->
                val i = n - 1 - k
                if (i < 0) null else {
                    val u = b.upper.getOrNull(i)
                    val m = b.mid.getOrNull(i)
                    val l = b.lower.getOrNull(i)
                    if (u != null && m != null && l != null && m > 0) (u - l) / m * 100.0 else null
                }
            }.average()
            var s = when {
                pb > 100 -> 6      // 冲出上轨：强势但也最容易回落，给 6 而不是 10
                pb >= 80 -> 8
                pb >= 50 -> 4
                pb >= 20 -> -4
                pb >= 0 -> -8
                else -> -10        // 跌破下轨：超卖，但趋势里是加速下跌
            }
            val squeeze = bandW < avgBandW * 0.7
            if (squeeze) s += if (pb >= 50) 4 else -4   // 缩口后往上突破才算蓄势
            val title = when {
                pb > 100 -> "价格冲出布林上轨"
                pb >= 80 -> "价格贴近布林上轨"
                pb <= 0 -> "价格跌破布林下轨"
                pb <= 20 -> "价格贴近布林下轨"
                else -> "价格处于布林通道中部"
            }
            book.add(
                W_BOLL,
                Evidence(
                    role = AnalystRole.TECHNICAL,
                    title = title,
                    detail = "上轨 ${fmt(up)}、中轨 ${fmt(mid)}、下轨 ${fmt(low)}，%B=${fmt(pb)}%；" +
                        "带宽 ${fmt(bandW)}%（20 日均 ${fmt(avgBandW)}%，${if (squeeze) "缩口蓄势" else "开口常态"}）",
                    score = s.coerceIn(-100, 100),
                    metrics = listOf(
                        Metric("%B", "${fmt(pb)}%", tone = if (pb >= 80) 1 else if (pb <= 20) -1 else 0),
                        Metric("带宽", "${fmt(bandW)}%"),
                    ),
                ),
            )
        } else {
            caveats += "BOLL 通道未成形，通道维度已跳过"
        }
    }

    // ── 4. 波动：ATR 占现价 % + 近 20 日高低振幅（不指方向，只做风险刻度）──────────────
    run {
        val a = atr(bars).lv(n)
        val win = bars.takeLast(20)
        val hi = win.maxOf { it.high }
        val lo = win.minOf { it.low }
        val amp = if (lo > 0) (hi - lo) / lo * 100.0 else 0.0
        if (a != null && price > 0) {
            val atrPct = a / price * 100.0
            // 波动本身不选边：只在高波动时小幅扣分（同样的仓位在 ATR 6% 的票上风险是 2% 的三倍）
            val s = when {
                atrPct >= 6.0 -> -6
                atrPct >= 4.0 -> -3
                atrPct <= 1.5 -> 3
                else -> 0
            }
            book.add(
                W_VOLATILITY,
                Evidence(
                    role = AnalystRole.TECHNICAL,
                    title = if (atrPct >= 4.0) "波动放大，仓位需收缩" else "波动温和",
                    detail = "ATR14 ${fmt(a)} 占现价 ${fmt(atrPct)}%；近 20 日高低区间 ${fmt(lo)}–${fmt(hi)}，" +
                        "振幅 ${fmt(amp)}%",
                    score = s,
                    metrics = listOf(
                        Metric("ATR%", "${fmt(atrPct)}%"),
                        Metric("20日振幅", "${fmt(amp)}%"),
                    ),
                ),
            )
        } else {
            caveats += "ATR 未成形，波动维度已跳过"
        }
    }

    // ── 5. 量能：对 5 日均量的倍数 + VOL 均线 + 价量配合 ────────────────────────────────
    run {
        val vols = bars.map { it.volume }
        val prev5 = (n - 6 until n - 1).mapNotNull { i -> if (i >= 0) vols[i] else null }
        if (prev5.size >= 3) {
            val avg5 = prev5.average()
            val ratio = if (avg5 > 0) last.volume / avg5 else 0.0
            val rising = last.close >= last.open
            var s = when {
                rising && ratio >= 1.5 -> 10     // 放量上涨：最健康
                rising && ratio >= 1.1 -> 6
                rising && ratio < 0.8 -> -4      // 无量上涨，承接不足
                !rising && ratio >= 1.5 -> -10   // 放量下跌：出货
                !rising && ratio < 0.8 -> 5      // 缩量回踩：卖压不重
                else -> 0
            }
            val vp = volPack(bars)
            val vma5 = vp.ma5.lv(n)
            val vma10 = vp.ma10.lv(n)
            if (vma5 != null && vma10 != null) s += if (vma5 >= vma10) 3 else -3
            book.add(
                W_VOLUME,
                Evidence(
                    role = AnalystRole.TECHNICAL,
                    title = when {
                        rising && ratio >= 1.5 -> "放量上涨，量价齐升"
                        rising && ratio < 0.8 -> "缩量上涨，承接偏弱"
                        !rising && ratio >= 1.5 -> "放量下跌，抛压沉重"
                        !rising && ratio < 0.8 -> "缩量回踩，抛压不重"
                        else -> "量能与前 5 日均值相当"
                    },
                    detail = "今日成交 ${hands(last.volume, volUnit)}（对前 5 日均量 ${hands(avg5, volUnit)} 为 ${fmt(ratio)} 倍）；" +
                        "VOL MA5 ${hands(vma5, volUnit)} vs MA10 ${hands(vma10, volUnit)}；当日${if (rising) "收阳" else "收阴"}",
                    score = s.coerceIn(-100, 100),
                    metrics = listOf(
                        Metric("量能倍数", "${fmt(ratio)}×", tone = if (ratio >= 1.5) 1 else if (ratio < 0.8) -1 else 0),
                        Metric("成交量", hands(last.volume, volUnit)),
                    ),
                ),
            )
        } else {
            caveats += "前 5 日成交量不全，量比维度已跳过"
        }
    }

    // ── 6. 结构：摆动点 HH/HL 与九转计数 ────────────────────────────────────────────────
    run {
        val win = bars.takeLast(40)
        val swings = swingPoints(win, left = 3, right = 3)
        val highs = swings.filter { it.second }.map { it.first }
        val lows = swings.filterNot { it.second }.map { it.first }
        val hh = highs.size >= 2 && highs.last() > highs[highs.size - 2]
        val lh = highs.size >= 2 && highs.last() < highs[highs.size - 2]
        val hl = lows.size >= 2 && lows.last() > lows[lows.size - 2]
        val ll = lows.size >= 2 && lows.last() < lows[lows.size - 2]
        val td = tdSequential(bars).lastOrNull()
        var s = 0
        if (hh && hl) s += 10          // 更高的高点 + 更高的低点：上升结构完整
        if (lh && ll) s -= 10
        if (td != null && td.count >= 7) s += if (td.up) -6 else 6   // 九转 ≥7 是反向提示
        val struct = when {
            hh && hl -> "HH+HL（上升结构）"
            lh && ll -> "LH+LL（下降结构）"
            hh && ll -> "高点抬高、低点下移（扩张）"
            lh && hl -> "高点下移、低点抬高（收敛）"
            else -> "摆动点不足"
        }
        val tdText = if (td == null) {
            "九转无计数"
        } else {
            "九转${if (td.up) "上升" else "下降"}第 ${td.count} 转${if (td.count >= 7) "（接近耗尽）" else ""}"
        }
        book.add(
            W_STRUCTURE,
            Evidence(
                role = AnalystRole.TECHNICAL,
                title = if (s > 0) "上升结构未破坏" else if (s < 0) "结构转弱" else "结构信号矛盾",
                detail = "近 40 根摆动点：$struct；高点 ${highs.takeLast(2).joinToString("→") { fmt(it) }.ifEmpty { "—" }}" +

                    highs.takeLast(2).takeIf { it.size == 2 && it[0] > 0 }
                        ?.let { "（${pctSigned((it[1] - it[0]) / it[0] * 100)}）" }.orEmpty() +
                    "，低点 ${lows.takeLast(2).joinToString("→") { fmt(it) }.ifEmpty { "—" }}" +
                    lows.takeLast(2).takeIf { it.size == 2 && it[0] > 0 }
                        ?.let { "（${pctSigned((it[1] - it[0]) / it[0] * 100)}）" }.orEmpty() +
                    "；$tdText",
                score = s.coerceIn(-100, 100),
                metrics = listOfNotNull(
                    Metric("结构", struct.substringBefore("（")),
                    td?.let { Metric("九转", "${if (it.up) "上" else "下"}${it.count}", tone = if (it.count >= 7) -1 else 0) },
                ),
            ),
        )
    }

    // ── 7. 关键位：最近支撑/阻力与距离 %（1% 内视为「贴着」，因为 A 股日内 1% 是噪声）─────
    run {
        val sr: List<SRLevel> = supportResistance(bars)
        val sup = sr.filter { it.kind == SrKind.SUPPORT && it.price <= price }.maxByOrNull { it.price }
        val res = sr.filter { it.kind == SrKind.RESISTANCE && it.price >= price }.minByOrNull { it.price }
        if (sup == null && res == null) {
            caveats += "近 40 根没有形成密集成交带，支撑阻力维度已跳过"
        } else {
            val dSup = sup?.let { (price - it.price) / price * 100.0 }
            val dRes = res?.let { (it.price - price) / price * 100.0 }
            var s = 0
            if (dSup != null && dSup <= 1.0) s += 8       // 回踩到强支撑附近
            if (dRes != null && dRes <= 1.0) s -= 8       // 顶在阻力下面
            if (dSup != null && dRes != null) {
                if (dRes > dSup * 3) s += 5               // 上方空间明显大
                if (dSup > dRes * 3) s -= 5
            }
            val title = when {
                dRes != null && dRes <= 1.0 -> "上方 ${fmt(res!!.price)} 阻力压制"
                dSup != null && dSup <= 1.0 -> "下方 ${fmt(sup!!.price)} 支撑托底"
                dRes != null && dSup != null -> "处在支撑与阻力之间"
                // 只有一侧时别写「一侧缺失」——那是在描述我们的数据，不是在描述行情。

                dSup != null -> "下方 ${fmt(sup!!.price)} 支撑在 ${fmt(dSup)}% 处"
                else -> "上方 ${fmt(res!!.price)} 阻力在 ${fmt(dRes!!)}% 处"
            }
            book.add(
                W_LEVEL,
                Evidence(
                    role = AnalystRole.TECHNICAL,
                    title = title,
                    // 口径：支撑阻力是在日线上算的（ctx.bars），所以 1 根 = 1 个交易日，
                    // 文案用 touchDays（按天去重）并写明窗口，别让"触碰 12 次"被读成全历史。
                    detail = "最近支撑 ${sup?.let { "${fmt(it.price)}（${fmt(dSup!!)}%，${bulkTouchText(it, 101, SR_WINDOW)}）" } ?: "无"}；" +
                        "最近阻力 ${res?.let { "${fmt(it.price)}（+${fmt(dRes!!)}%，${bulkTouchText(it, 101, SR_WINDOW)}）" } ?: "无"}",
                    score = s.coerceIn(-100, 100),
                    metrics = listOfNotNull(
                        dSup?.let { Metric("距支撑", "${fmt(it)}%", tone = if (it <= 1.0) 1 else 0) },
                        dRes?.let { Metric("距阻力", "${fmt(it)}%", tone = if (it <= 1.0) -1 else 0) },
                    ),
                ),
            )
        }
    }

    if (book.isEmpty) {
        return AnalystReport(
            role = AnalystRole.TECHNICAL,
            stance = Stance.NEUTRAL,
            score = 0,
            headline = "技术面证据不足，按中性处理",
            weight = 0.0,
            caveats = caveats + NO_DATA,
            source = "本地规则引擎 · 日线指标",
        )
    }

    val score = book.score
    val stance = stanceOf(score)
    // headline 刻意只留「结论 + 最重的一条证据 + 它的原始数字」，UI 一行放得下，

    val top = book.strongest()
    return AnalystReport(
        role = AnalystRole.TECHNICAL,
        stance = stance,
        score = score,
        headline = "${stance.label} $score 分 · ${top.title}",
        evidences = book.evidences(),
        weight = 1.0,
        caveats = caveats,
        source = "本地规则引擎 · 日线指标（MA/EMA/BOLL/MACD/RSI/ATR/VOL/九转/支撑阻力）",
    )
}

// ───────────────────────────────────────────────────────────── 内部工具（纯函数）

/**
 * 证据账本：按权重加权的平均分。
 *
 * 为什么用「加权平均」而不是「求和」：七条证据的分值范围不同（趋势能到 ±60，波动只有 ±6），
 * 直接相加会被趋势一项吃掉全部话语权；加权平均让每一维在自己的量纲里说话，
 * 缺数据时把该维**整条剔除**并重算分母（不是补 0），避免缺数据被当成「中性」来稀释结论。
 */
internal class Ledger {
    private val entries = ArrayList<Pair<Evidence, Int>>()

    fun add(weight: Int, evidence: Evidence) {
        entries += evidence to weight
    }

    val isEmpty: Boolean get() = entries.isEmpty()

    val score: Int
        get() {
            val w = entries.sumOf { it.second }
            if (w <= 0) return 0
            val acc = entries.sumOf { it.first.score.toDouble() * it.second } / w
            return acc.roundToInt().coerceIn(-100, 100)
        }

    fun evidences(): List<Evidence> = entries.map { it.first }

    /** 「最重的一条」：权重 × |分数| 最大的那条，用来拼 headline。 */
    fun strongest(): Evidence = entries.maxByOrNull { it.second * abs(it.first.score) }?.first ?: entries.first().first
}

internal fun stanceOf(score: Int): Stance = when {
    score >= STANCE_EDGE -> Stance.BULL
    score <= -STANCE_EDGE -> Stance.BEAR
    else -> Stance.NEUTRAL
}

/** 取第 [back] 根（0 = 最后一根）的有效值；指标暖机期是 null，取不到就返回 null。 */
private fun List<Double?>?.lv(n: Int, back: Int = 0): Double? = this?.getOrNull(n - 1 - back)

/** 东财的分钟线/日线可能倒序返回；隔壁图表为这个坑专门写过 chronological()，这里同理。 */
internal fun List<Bar>.chronological(): List<Bar> =
    if (size < 2 || first().date <= last().date) this else asReversed()

internal fun fmt(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)

private fun absPct(v: Double): String = String.format(java.util.Locale.US, "%.2f%%", abs(v))

private fun pctSigned(v: Double): String = String.format(java.util.Locale.US, "%+.2f%%", v)

private fun side(v: Double): String = if (v >= 0) "上方 " else "下方 "

private fun signed(v: Double): String = String.format(java.util.Locale.US, "%+.2f", v)

private fun cmp(a: Double, b: Double): String = if (a >= b) ">" else "<"

private fun rsiTone(v: Double): Int = when {
    v >= 70.0 -> -1
    v <= 30.0 -> 1
    else -> 0
}


internal fun hands(v: Double?, unit: VolumeUnit = VolumeUnit.HANDS): String =
    if (v == null || !v.isFinite()) "—" else formatVolume(v, unit)

/** 金额：元 → 万/亿（分析文案里一律用中文单位，不受「数字单位」设置影响，保证结论口径稳定）。 */
internal fun yuan(v: Double?): String = when {
    v == null || !v.isFinite() -> "—"
    abs(v) >= 1e8 -> String.format(java.util.Locale.US, "%+.2f亿", v / 1e8)
    abs(v) >= 1e4 -> String.format(java.util.Locale.US, "%+.1f万", v / 1e4)
    else -> String.format(java.util.Locale.US, "%+.0f", v)
}

/** 金额但不带正负号（占成交额比这类语境里「+9.9%」会读成涨跌幅）。 */
internal fun yuanAbs(v: Double?): String = when {
    v == null || !v.isFinite() -> "—"
    abs(v) >= 1e8 -> String.format(java.util.Locale.US, "%.2f亿", v / 1e8)
    abs(v) >= 1e4 -> String.format(java.util.Locale.US, "%.1f万", v / 1e4)
    else -> String.format(java.util.Locale.US, "%.0f", v)
}
