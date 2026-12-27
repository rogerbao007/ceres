package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.ui.analysis.AnalystReport
import com.ceres.ui.analysis.AnalysisReport
import com.ceres.ui.analysis.DebateTurn
import com.ceres.ui.analysis.Evidence
import com.ceres.ui.analysis.MarketEnvironment
import com.ceres.ui.analysis.Metric
import com.ceres.ui.analysis.PortfolioDecision
import com.ceres.ui.analysis.Rating
import com.ceres.ui.analysis.ResearchPlan
import com.ceres.ui.analysis.RiskLevel
import com.ceres.ui.analysis.RiskView
import com.ceres.ui.analysis.Stance
import com.ceres.ui.analysis.TargetResult
import com.ceres.ui.analysis.TradeAction
import com.ceres.ui.analysis.TradeProposal
import com.ceres.ui.component.NumText
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.SectionHeader
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.StockPalette
import com.ceres.ui.theme.fadeSlideIn
import com.ceres.ui.theme.pressScale
import com.ceres.ui.component.formatAmount
import com.ceres.ui.component.formatPct
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState


@Composable
fun AnalysisReportView(
    report: AnalysisReport,
    modifier: Modifier = Modifier,
    currentPrice: Double? = null,
    onCeres: (secid: String, name: String) -> Unit = { _, _ -> },
) {
    val pal = Pal.current
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ConclusionCard(report, pal)
        // R12-P4：量化批量的「来源 + 双时间」必须紧跟在结论后面 —— 读者第一眼要知道
        // "这些分是筛选器算的、不是模型给的"，以及"筛的时候是几点的数据、分析时又是几点"。
        report.quantProvenance?.let { QuantSourceCard(it, pal) }
        EnvironmentCard(report.environment, pal, report.createdAtMs)
        report.plan?.let { plan ->
            DebateCard(plan, pal)
            ResearchPlanCard(plan, pal)
        }
        report.trade?.let { TradeCard(it, currentPrice, pal) }
        report.risk?.let { RiskCard(it, report.decision, pal) }
        if (report.analysts.isNotEmpty()) AnalystsCard(report.analysts, pal)
        if (report.perTarget.isNotEmpty()) PerTargetCard(report.perTarget, onCeres)
        if (report.notes.isNotEmpty()) NotesCard(report.notes)
        Text(
            "规则化分析，不构成投资建议",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 8.dp),
            textAlign = TextAlign.Center,
        )
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// ① 结论卡
// ─────────────────────────────────────────────────────────────────────────────────────────────

/**
 * 量化批量的来源卡（R12-P4）。
 *
 * 这个卡只说四件事，一件都不许多说：分是谁给的（本地规则分，非模型）、筛的是几点那版数据、
 * 分析取数又是几点、这一池命中多少/只分析了多少。**没有的数就不出现那一行**（不许拿 0 顶）。
 */
@Composable
private fun QuantSourceCard(prov: com.ceres.ui.analysis.QuantProvenance, pal: StockPalette) {
    val cs = MaterialTheme.colorScheme
    OsCard(radius = 18.dp) {
        SectionHeader("量化批量来源", Modifier.padding(bottom = 4.dp))
        Text(
            prov.sourceLabel + " · 评分与策略标签由筛选器本地规则算出，不是模型置信度；与下方 AI 评级不可比",
            style = MaterialTheme.typography.labelSmall,
            color = pal.accent,
        )
        Spacer(Modifier.height(6.dp))
        val snap = com.ceres.ui.quant.AnalysisTime.fmt(prov.snapshotAt)
        val fetch = com.ceres.ui.quant.AnalysisTime.fmt(prov.fetchedAt)
        Text(
            "筛选快照 $snap ｜ 本次分析取数 $fetch" +
                if (prov.snapshotAt > 0 && prov.fetchedAt > 0 && prov.fetchedAt - prov.snapshotAt > 5 * 60_000) {
                    "（两者不同：用旧盘筛出来的票、被新数据评价）"
                } else "",
            style = MaterialTheme.typography.labelSmall,
            color = cs.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        val scope = buildString {
            append("池内命中 ${prov.totalHits} 只，本轮分析 ${prov.analyzedCount} 只")
            if (prov.totalHits > prov.analyzedCount) append("（批量上限 ${prov.cap}）")
            if (prov.unscoredCount > 0) append(" · 其中 ${prov.unscoredCount} 只未评分（规则算不出，不是 0 分）")
            if (prov.wide) append(" · 含宽条件行")
        }
        Text(scope, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
    }
}

@Composable
private fun ConclusionCard(report: AnalysisReport, pal: StockPalette) {
    val decision = report.decision
    val cs = MaterialTheme.colorScheme
    val rating = decision?.rating ?: Rating.HOLD
    val tone = ratingColor(rating, pal)
    OsCard(radius = 20.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RatingPill(rating, tone, big = true)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.fillMaxWidth()) {
                Text(
                    report.request.scope.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                )
                // 多标的报告：评级/入场/止损只来自代表标的，卡头必须指名（ai-1，P0）。
                // 只印范围名（「自选股分析」）会被读成"整个自选都增持"。
                // B-061：单标的报告原来整屏只有范围名（「个股分析」），不写是哪只票 ——
                // 分享/回看时无法确认"这份结论对应谁"。单标的也把名字与代码印出来。
                // 单标的的名称优先取 perTarget（它带 secid，能印展示代码）；perTarget 为空时
                // 退回 `decision.targetName`（预览/旧报告只有它）——总比整屏不写标的好。
                val onlyTarget = report.perTarget.singleOrNull()
                val targetLabel = when {
                    onlyTarget != null -> onlyTarget.name + " · " + onlyTarget.secid.substringAfterLast('.')
                    decision != null && report.perTarget.isEmpty() && !decision.targetName.isNullOrBlank() ->
                        decision.targetName
                    else -> null
                }
                if (targetLabel != null && report.perTarget.size <= 1) {
                    // ui-size-ok: 范围名与标的名之间的光学间距，与卡内其它 2dp 同一档
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "标的 $targetLabel",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface,
                        maxLines = 1,
                    )
                }
                val rep = decision?.targetName
                if (rep != null && report.perTarget.size > 1) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "代表标的 $rep · 共 ${report.perTarget.size} 只",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface,
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    "置信度 ${decision?.confidence ?: 0}",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        // 置信度：细进度条（4dp 轨道），不用环形 —— 环形在深色下圆心空、读不出数值
        ConfidenceBar(decision?.confidence ?: 0, tone)
        Spacer(Modifier.height(10.dp))
        Text(
            decision?.summary ?: "本次没有给出组合结论。",
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurface,
        )
        // 上方评级 / 价位 / 判断都只针对代表标的：把"其余几只只给了评级"写在结论下面，
        // 不伪造聚合（不平均、不并成一句"整体增持"）。
        val repName = decision?.targetName
        if (repName != null && report.perTarget.size > 1) {
            Spacer(Modifier.height(6.dp))
            Text(
                "以上评级、入场/止损与判断只针对代表标的 $repName；" +
                    "其余 ${report.perTarget.size - 1} 只只给评级（见「逐标的结论」），未逐只给价位。",
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
            )
        }
        if (decision != null) {
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "研判周期",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    decision.horizon,
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurface,
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "生成 ${clockText(report.createdAtMs)} · 耗时 ${secondsText(report.elapsedMs)}",
            style = MaterialTheme.typography.labelSmall,
            color = cs.onSurfaceVariant,
        )
        if (decision != null && decision.risks.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                decision.risks.forEach { RiskLine(it, cs.onSurfaceVariant) }
            }
        }
    }
}

@Composable
private fun ConfidenceBar(value: Int, color: Color) {
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    val v = value.coerceIn(0, 100)
    Box(
        Modifier
            .fillMaxWidth()
            .height(4.dp)
            .background(track, OsShapes.micro),
    ) {
        if (v > 0) {
            Box(
                Modifier
                    .fillMaxWidth(v / 100f)
                    .fillMaxHeight()
                    .background(color, OsShapes.micro),
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// ② 当日市场情绪
// ─────────────────────────────────────────────────────────────────────────────────────────────

@Composable
private fun EnvironmentCard(env: MarketEnvironment, pal: StockPalette, reportAtMs: Long = 0L) {
    // 判据只看「有没有数」：以前把 `note.isBlank()` 也算进去，于是关掉「结合当日市场情绪」时
    // 引擎塞的 `note = "未启用市场环境"`（非空）骗过了守卫，情绪卡照渲（ai-3）。
    // 关掉的说明在过程日志里已经有了，不需要一张空卡来代替。
    if (env.total == 0 && env.indices.isEmpty() && env.hotBoards.isEmpty() && env.amountYuan <= 0.0) return
    val cs = MaterialTheme.colorScheme
    OsCard(radius = 20.dp) {
        // r7c-02：「当日」是**错的**断言。这张卡里的涨跌家数/三大指数/两市成交额是**报告生成那一刻**
        // 的环境快照（11-22 生成的那份报告里就写着 11-21 的读数），而同一台机器今天的盘面
        // 可能三个指数方向全相反。旧报告没有任何一处标出时点，读者会把旧环境当成今天的盘面。
        // 修法只改措辞、不伪造"当前"：标题按"报告时点 + 日期"说清，卡内数字仍原样（它们确实是那天的）。
        SectionHeader(
            if (reportAtMs > 0) "报告时点市场情绪 · ${clockText(reportAtMs).substringBefore(' ')}"
            else "报告时点市场情绪",
            Modifier.padding(bottom = 2.dp),
        ) {
            // 标题行只放数字：`情绪偏空（跌 5235 家 / 涨停 28）` 在 1.15× 字号下会把「28)」挤到第二行。
            // 定性词（偏空/偏多）已由下面的涨跌家数条与四格数字表达，这里收成 `跌 5235 · 涨停 28`。
            // A-035：这一格原来塞的是 `跌 5235 · 涨停 28` 这类长串，标题行右侧只剩 ~70dp，
            // 大字号下会被逐字换成竖排（读起来像四个孤立的数字）。标题行只留**定性词**，
            // 具体家数在下面的 BreadthBar 与四格数字里，不在这里重复。
            Text(
                moodWord(env),
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
            )
        }
        BreadthBar(env, pal)
        Spacer(Modifier.height(8.dp))
        Row {
            // 缺 != 0：涨跌家数没取到时印「—」且不染涨跌色（ai-3）。
            // 以前这一格是 `0` + 涨色/跌色，同屏还配一条整满的跌色条 —— 读者会以为"今天全跌"。
            val known = env.total > 0
            val dim = cs.onSurfaceVariant
            // A-034：四格原来排成「涨 / 跌 / 涨停 / 跌停」——涨与跌被"涨停"隔开，
            // 同一张卡的条形又是「涨在左、跌在右」，两处方向与分组都对不上。
            // 统一成 **跌（跌停）在左、涨（涨停）在右**，与行情页/自选温度条同一读法。
            EnvCell("下跌", if (known) "${env.breadthDown}" else "—", if (known) pal.down else dim, Modifier.weight(1f))
            EnvCell("跌停", if (known) "${env.limitDown}" else "—", if (known) pal.down else dim, Modifier.weight(1f))
            EnvCell("上涨", if (known) "${env.breadthUp}" else "—", if (known) pal.up else dim, Modifier.weight(1f))
            EnvCell("涨停", if (known) "${env.limitUp}" else "—", if (known) pal.up else dim, Modifier.weight(1f))
        }
        if (env.amountYuan > 0) {
            Spacer(Modifier.height(8.dp))
            // A-024：同一张卡里原来把「两市成交额 1.42万亿」印了**两遍** ——
            // 结构化那一行 + 引擎 `note` 里那句「两市成交 1.42 万亿（指数成交额合计口径）」。
            // 现在数字只留结构化这一行，note 里的**口径**抽出来挂在这里，note 本体不再重复印数字。
            val caliber = env.note.substringAfter('（', "").substringBefore('）')
                .takeIf { env.note.contains("成交") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("两市成交额", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                NumText(formatAmount(env.amountYuan), cs.onSurface, 13.sp, FontWeight.SemiBold)
                if (!caliber.isNullOrBlank()) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "（$caliber）",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }
        }
        if (env.indices.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                env.indices.take(3).forEach { (name, pct) ->
                    IndexPill(name, pct, pal)
                }
            }
        }
        if (env.hotBoards.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text("热门板块", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
            Spacer(Modifier.height(6.dp))
            // A-023：4 个 chip 在 360dp 上放不下，第 4 个被右缘硬裁（半个字都没有）。
            // 改成横向滚动 + 两端渐隐，第 4 个滑得到，也不假装"只有三个热门板块"。
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                env.hotBoards.take(4).forEach { (name, pct) ->
                    val c = if (pct >= 0) pal.up else pal.down
                    BoardChip(name, pct, c)
                }
            }
        }
        // 与上面成交额重复的那句 note 不再整句印（A-024）；其余 note（来源/口径说明）照旧
        val noteRest = env.note.takeUnless { env.amountYuan > 0 && it.contains("成交") }
        if (!noteRest.isNullOrBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                noteRest,
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
            )
        }
    }
}

/**
 * 标题行副标题收敛：取括号内文（若有），去掉「家」量词，把 ` / ` 换成 ` · `。
 * `情绪偏空（跌 5235 家 / 涨停 28）` → `跌 5235 · 涨停 28`；本来就是短语的原样返回。
 */
/** 定性词（2–3 字）：涨跌家数比 ≥1.5 偏多、≤0.67 偏空，其余均衡；家数缺失返回空串。 */
internal fun moodWord(env: MarketEnvironment): String {
    if (env.total <= 0) return ""
    val up = env.breadthUp.toDouble()
    val down = env.breadthDown.toDouble()
    return when {
        down <= 0.0 -> "普遍上涨"
        up <= 0.0 -> "普遍下跌"

        // 原来写 1.5 会把这个盘面判成"均衡"——定性词与四格数字打架。
        up / down >= 1.25 -> "偏多"
        up / down <= 0.80 -> "偏空"
        else -> "多空均衡"
    }
}

/**
 * 涨跌家数双向条：**左跌右涨**（与 `MarketScreen`/`WatchlistScreen` 的温度条、以及本卡四格
 * 数字同一方向），按比例分；两根色块之间留 2dp，避免色差被读成渐变。
 *
 * A-034 同型：这张卡原本是"左涨右跌"，与另外两页正好相反 —— 同一批数字换页就换方向。
 */
@Composable
private fun BreadthBar(env: MarketEnvironment, pal: StockPalette) {
    val total = env.total
    Row(Modifier.fillMaxWidth().height(8.dp)) {
        if (total <= 0) {
            // 没有涨跌家数时画中性轨道：`coerceAtLeast(1)` 的老写法让 upF=0，
            // 剩下那条"跌"色块吃满 100% —— 缺数据被画成"全线下跌"（ai-3）。
            // 用 HorizontalDivider 而不是裸 .background(：底色归骨架组件管（arch-check 门）。
            HorizontalDivider(thickness = 8.dp, color = MaterialTheme.colorScheme.surfaceContainerHighest)
        } else {
            val downF = env.breadthDown.toFloat() / total
            // 左=跌（绿）：宽度按家数比例
            Box(
                Modifier
                    .fillMaxWidth(downF.coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .background(pal.down, RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp)),
            )
            Spacer(Modifier.width(2.dp))
            // 右=涨（红）：吃掉剩余宽度（含涨家数之外的部分按比例仍是涨的份额）
            Box(
                Modifier
                    .fillMaxHeight()
                    .weight(1f)
                    .background(pal.up, RoundedCornerShape(topEnd = 4.dp, bottomEnd = 4.dp)),
            )
        }
    }
}

@Composable
private fun EnvCell(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.Start) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(1.dp))
        NumText(value, color, 14.sp, FontWeight.SemiBold, align = TextAlign.Start)
    }
}

@Composable
private fun IndexPill(name: String, pct: Double, pal: StockPalette) {
    val c = if (pct > 0.001) pal.up else if (pct < -0.001) pal.down else pal.flat
    Row(
        Modifier
            .background(
                c.copy(alpha = 0.12f).compositeOver(MaterialTheme.colorScheme.surfaceContainerLow),
                OsShapes.thumb,
            )
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(name, style = MaterialTheme.typography.labelSmall, color = c, maxLines = 1)
        Spacer(Modifier.width(6.dp))
        NumText(formatPct(pct), c, 11.sp, FontWeight.SemiBold)
    }
}

@Composable
private fun BoardChip(name: String, pct: Double, color: Color) {
    Row(
        Modifier
            .background(color.copy(alpha = 0.10f).compositeOver(MaterialTheme.colorScheme.surfaceContainerLow), OsShapes.thumb)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(name, style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1)
        Spacer(Modifier.width(6.dp))
        NumText(formatPct(pct), color, 11.sp, FontWeight.SemiBold)
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// ③ 多空辩论时间线
// ─────────────────────────────────────────────────────────────────────────────────────────────

@Composable
private fun DebateCard(plan: ResearchPlan, pal: StockPalette) {
    if (plan.turns.isEmpty()) return
    val cs = MaterialTheme.colorScheme
    OsCard(radius = 20.dp) {
        SectionHeader("多空辩论", Modifier.padding(bottom = 2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                NumText("多头 ${plan.bullScore}", pal.up, 11.sp, FontWeight.SemiBold)
                Spacer(Modifier.width(8.dp))
                NumText("空头 ${plan.bearScore}", pal.down, 11.sp, FontWeight.SemiBold)
            }
        }
        var lastRound = 0
        plan.turns.forEachIndexed { i, turn ->
            if (turn.round != lastRound) {
                lastRound = turn.round
                Row(
                    Modifier.fillMaxWidth().padding(top = if (i == 0) 2.dp else 10.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "第 ${turn.round} 轮",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(8.dp))
                    Box(
                        Modifier
                            .weight(1f)
                            .height(1.dp)
                            .background(cs.outlineVariant.copy(alpha = 0.6f)),
                    )
                }
            }
            DebateRow(turn, pal, index = i, isLast = i == plan.turns.lastIndex)
        }
    }
}

/**
 * 一条辩词：左侧圆点 + 竖线（时间线的视觉锚），右侧「谁 + 立场 pill + 论点 + ↳ 回应」。
 * 竖线画在评价高度上（`fillMaxHeight`），所以每条长度自适应内容，不会断。
 */
@Composable
private fun DebateRow(turn: DebateTurn, pal: StockPalette, index: Int, isLast: Boolean) {
    val cs = MaterialTheme.colorScheme
    val c = stanceColor(turn.stance, pal)
    Row(Modifier.fillMaxWidth().fadeSlideIn(index)) {
        Column(Modifier.width(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(6.dp))
            Box(Modifier.size(7.dp).background(c, OsShapes.dot))
            if (!isLast) {
                Box(
                    Modifier
                        .width(1.dp)
                        .weight(1f)
                        .background(cs.outlineVariant.copy(alpha = 0.7f)),
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Column(Modifier.fillMaxWidth().padding(bottom = if (isLast) 0.dp else 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    turn.speaker,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onSurface,
                    maxLines = 1,
                )
                Spacer(Modifier.width(6.dp))
                SmallPill(turn.stance.label, c)
                Spacer(Modifier.width(6.dp))
                if (turn.strength != 0) {
                    NumText("力度 ${turn.strength}", cs.onSurfaceVariant, 11.sp, FontWeight.Medium)
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(
                turn.claim,
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurface,
            )
            if (!turn.rebuttal.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Row {
                    Text("↳ ", style = MaterialTheme.typography.bodySmall, color = c)
                    Text(
                        "回应：${turn.rebuttal}",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// ④ 研究计划 / ⑤ 交易提案 / ⑥ 风控
// ─────────────────────────────────────────────────────────────────────────────────────────────

@Composable
private fun ResearchPlanCard(plan: ResearchPlan, pal: StockPalette) {
    val cs = MaterialTheme.colorScheme
    OsCard(radius = 20.dp) {
        SectionHeader("研究经理的投资计划", Modifier.padding(bottom = 2.dp)) {
            RatingPill(plan.rating, ratingColor(plan.rating, pal))
        }
        Text(plan.rationale, style = MaterialTheme.typography.bodySmall, color = cs.onSurface)
        if (plan.strategicActions.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Row {
                Box(
                    Modifier
                        .width(2.dp)
                        .height(16.dp)
                        .background(pal.accent, RoundedCornerShape(1.dp)),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    plan.strategicActions,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun TradeCard(trade: TradeProposal, currentPrice: Double?, pal: StockPalette) {
    val cs = MaterialTheme.colorScheme
    val c = when (trade.action) {
        TradeAction.BUY -> pal.up
        TradeAction.SELL -> pal.down
        TradeAction.HOLD -> pal.flat
    }
    OsCard(radius = 20.dp) {
        SectionHeader("交易提案", Modifier.padding(bottom = 2.dp)) {
            SmallPill(trade.action.label, c)
        }
        Text(trade.reasoning, style = MaterialTheme.typography.bodySmall, color = cs.onSurface)
        if (trade.entry != null || trade.stopLoss != null) {
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (trade.entry != null) {
                    PriceCell("入场", trade.entry, currentPrice, pal.flat, Modifier.weight(1f))
                }
                if (trade.stopLoss != null) {
                    PriceCell("止损", trade.stopLoss, currentPrice, pal.down, Modifier.weight(1f))
                }
            }
        }
        if (trade.positionSizing != null || trade.atr != null) {
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                trade.positionSizing?.let { Text("仓位 · $it", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant) }
                trade.atr?.let { NumText("ATR ${formatPriceDec(it)}", cs.onSurfaceVariant, 11.sp) }
            }
        }
    }
}

@Composable
private fun PriceCell(label: String, price: Double, current: Double?, color: Color, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Column(
        modifier
            .background(cs.surfaceContainerHigh, OsShapes.control)
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
        Spacer(Modifier.height(2.dp))
        NumText(formatPriceDec(price), cs.onSurface, 16.sp, FontWeight.SemiBold, align = TextAlign.Start)
        if (current != null && current > 0.0) {
            val gap = (price - current) / current * 100.0
            Spacer(Modifier.height(2.dp))
            NumText(
                "距现价 ${if (gap >= 0) "+" else ""}${formatPctBarePublic(gap)}%",
                if (gap >= 0) cs.onSurfaceVariant else color,
                11.sp,
                FontWeight.Medium,
                align = TextAlign.Start,
            )
        }
    }
}

@Composable
private fun RiskCard(risk: RiskView, decision: PortfolioDecision?, pal: StockPalette) {
    val cs = MaterialTheme.colorScheme
    val c = riskLevelColor(risk.level)
    OsCard(radius = 20.dp) {
        SectionHeader("风控复核", Modifier.padding(bottom = 2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("风险等级", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                Spacer(Modifier.width(6.dp))
                SmallPill(risk.level.label, c, filled = risk.level == RiskLevel.EXTREME)
            }
        }
        if (risk.veto) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(c.copy(alpha = 0.12f).compositeOver(cs.surfaceContainerLow), OsShapes.control)
                    .border(1.dp, c.copy(alpha = 0.55f), OsShapes.control)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("风控否决", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = c)
                Spacer(Modifier.width(8.dp))
                Text(
                    "最终评级已压到${decision?.rating?.label ?: Rating.HOLD.label}",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
        }
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            risk.points.forEach { RiskLine(it, cs.onSurface) }
        }
    }
}

@Composable
private fun RiskLine(text: String, color: Color) {
    Row {
        Text("· ", style = MaterialTheme.typography.bodySmall, color = color)
        Text(text, style = MaterialTheme.typography.bodySmall, color = color)
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// ⑦ 分析师
// ─────────────────────────────────────────────────────────────────────────────────────────────

@Composable
private fun AnalystsCard(analysts: List<AnalystReport>, pal: StockPalette) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionHeader("分析师团队", Modifier.padding(horizontal = 4.dp)) {
            Text(
                "${analysts.size} 位",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        analysts.forEachIndexed { i, a -> AnalystCard(a, pal, i) }
    }
}

@Composable
private fun AnalystCard(a: AnalystReport, pal: StockPalette, index: Int) {
    val cs = MaterialTheme.colorScheme
    var open by remember(a.role, a.score) { mutableStateOf(false) }
    val stanceC = stanceColor(a.stance, pal)
    val src = remember { MutableInteractionSource() }
    OsCard(radius = 18.dp, modifier = Modifier.fadeSlideIn(index)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                a.role.label,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = cs.onSurface,
                maxLines = 1,
            )
            Spacer(Modifier.width(8.dp))
            SmallPill(a.stance.label, stanceC)
            Spacer(Modifier.weight(1f))
            // 打分条：中轴在 0，左负右正，颜色跟立场走
            ScoreBar(a.score, stanceC, Modifier.width(72.dp))
            Spacer(Modifier.width(6.dp))
            NumText(
                if (a.score > 0) "+${a.score}" else "${a.score}",
                stanceC,
                13.sp,
                FontWeight.SemiBold,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(a.headline, style = MaterialTheme.typography.bodySmall, color = cs.onSurface)
        if (a.evidences.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .clickable(interactionSource = src, indication = null) { open = !open }
                    .pressScale(src)
                    .padding(horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (open) "收起 ${a.evidences.size} 条证据" else "展开 ${a.evidences.size} 条证据",
                    style = MaterialTheme.typography.labelLarge,
                    color = pal.accent,
                    maxLines = 1,
                )
                Spacer(Modifier.width(4.dp))
                Icon(
                    if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = null,
                    tint = pal.accent,
                    modifier = Modifier.size(18.dp),
                )
            }
            if (open) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    a.evidences.forEach { EvidenceItem(it, pal) }
                }
            }
        }
        if (a.caveats.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            a.caveats.forEach { caveat ->
                Text(
                    caveat,
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.tertiary,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "权重 ${formatWeight(a.weight)}",
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            Text(a.source, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 1)
        }
    }
}

@Composable
private fun EvidenceItem(e: Evidence, pal: StockPalette) {
    val cs = MaterialTheme.colorScheme
    val c = if (e.score > 0) pal.up else if (e.score < 0) pal.down else pal.flat
    Column(
        Modifier
            .fillMaxWidth()
            .background(cs.surfaceContainerHigh, OsShapes.control)
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                e.title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = cs.onSurface,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            NumText(if (e.score > 0) "+${e.score}" else "${e.score}", c, 12.sp, FontWeight.SemiBold)
        }
        Spacer(Modifier.height(3.dp))
        Text(e.detail, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        if (e.metrics.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                e.metrics.take(4).forEach { MetricChip(it, pal) }
            }
        }
    }
}

@Composable
private fun MetricChip(m: Metric, pal: StockPalette) {
    val cs = MaterialTheme.colorScheme
    val c = when {
        m.tone > 0 -> pal.up
        m.tone < 0 -> pal.down
        else -> cs.onSurfaceVariant
    }
    Row(
        Modifier
            .background(cs.surfaceContainerLowest, OsShapes.badge)
            .border(1.dp, cs.outlineVariant.copy(alpha = 0.6f), OsShapes.badge)
            .padding(horizontal = 6.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(m.label, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 1)
        Spacer(Modifier.width(4.dp))
        NumText(m.value, c, 11.sp, FontWeight.SemiBold)
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// ⑧ 逐标的结论 / ⑨ 备注
// ─────────────────────────────────────────────────────────────────────────────────────────────

@Composable
private fun PerTargetCard(
    targets: List<TargetResult>,
    onCeres: (String, String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val sorted = remember(targets) { targets.sortedByDescending { it.decision.rating.tone } }
    OsCard(radius = 20.dp, padding = 0.dp) {
        SectionHeader("逐标的结论", Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text("按评级排序", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
        }
        sorted.forEachIndexed { i, t ->
            val (secid, name, d) = Triple(t.secid, t.name, t.decision)
            // R12-P4：量化档的每一行都要能看到"它凭什么在这儿"（名次/规则分/策略标签）。
            // 未评分写「未评分」——绝不是 0 分。
            val q = t.quantHit
            val quantLine = q?.let {
                val score = it.score?.let { v -> "规则分 " + com.ceres.ui.analysis.QuantHits.fmtScore(v) }
                    ?: "未评分"
                val labels = if (it.strategyLabels.isEmpty()) "无策略标签（宽条件）"
                    else it.strategyLabels.joinToString("、")
                "#${it.rank} · $score · $labels"
            }
            val src = remember { MutableInteractionSource() }
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(if (quantLine != null) 62.dp else 52.dp)
                    // 第一个参数是**真 secid**、第二个才是展示名：早先这里把 name 当 secid 传下去（r3s-15）
                    .clickable(interactionSource = src, indication = null) { onCeres(secid, name) }
                    .pressScale(src)
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        name,
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurface,
                        maxLines = 1,
                    )
                    if (quantLine != null) {
                        Text(
                            quantLine,
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
                NumText("置信 ${d.confidence}", cs.onSurfaceVariant, 12.sp)
                Spacer(Modifier.width(10.dp))
                RatingPill(d.rating, ratingColor(d.rating, Pal.current))
            }
            if (i != sorted.lastIndex) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp)
                        .height(1.dp)
                        .background(cs.outlineVariant.copy(alpha = 0.5f)),
                )
            }
        }
    }
}

@Composable
private fun NotesCard(notes: List<String>) {
    val cs = MaterialTheme.colorScheme
    OsCard(radius = 18.dp) {
        SectionHeader("过程日志", Modifier.padding(bottom = 2.dp))
        notes.forEach { n ->
            Text("· $n", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 原子件
// ─────────────────────────────────────────────────────────────────────────────────────────────

@Composable
private fun RatingPill(rating: Rating, color: Color, big: Boolean = false) {
    val cs = MaterialTheme.colorScheme
    val bg = color.copy(alpha = if (big) 0.16f else 0.12f).compositeOver(cs.surfaceContainerLow)
    Row(
        Modifier
            .background(bg, RoundedCornerShape(if (big) 12.dp else 8.dp))
            .padding(horizontal = if (big) 12.dp else 8.dp, vertical = if (big) 7.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            rating.label,
            style = if (big) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color = color,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun SmallPill(text: String, color: Color, filled: Boolean = false) {
    val cs = MaterialTheme.colorScheme
    val bg = if (filled) color else color.copy(alpha = 0.14f).compositeOver(cs.surfaceContainerLow)
    val fg = if (filled) Color(0xFF0B0C0E) else color
    Row(
        Modifier
            .background(bg, OsShapes.badge)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/** 打分条：-100..+100，中轴 0。负向左长、正向右长，颜色 = 立场色。 */
@Composable
private fun ScoreBar(score: Int, color: Color, modifier: Modifier = Modifier) {
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    val v = score.coerceIn(-100, 100) / 100f
    val f = kotlin.math.abs(v) * 0.5f
    Box(modifier.height(4.dp)) {
        Box(Modifier.fillMaxWidth().height(4.dp).background(track, OsShapes.micro))
        if (f > 0.001f) {
            Box(
                Modifier
                    .fillMaxWidth(f)
                    .height(4.dp)
                    .align(if (v > 0) Alignment.CenterEnd else Alignment.CenterStart)
                    .background(color, OsShapes.micro),
            )
        }
        Box(
            Modifier
                .align(Alignment.Center)
                .width(1.dp)
                .height(4.dp)
                .background(MaterialTheme.colorScheme.outlineVariant),
        )
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 配色与格式化
// ─────────────────────────────────────────────────────────────────────────────────────────────

/** 评级配色：tone>0 涨色、tone<0 跌色、0 = 平色。跟着「涨红跌绿」开关走，不写死。 */
fun ratingColor(rating: Rating, pal: StockPalette): Color = when {
    rating.tone > 0 -> pal.up
    rating.tone < 0 -> pal.down
    else -> pal.flat
}

/** 立场配色：偏多/偏空/中性 —— 同样跟随涨跌开关。 */
fun stanceColor(stance: Stance, pal: StockPalette): Color = when (stance) {
    Stance.BULL -> pal.up
    Stance.BEAR -> pal.down
    Stance.NEUTRAL -> pal.flat
}


@Composable
fun riskLevelColor(level: RiskLevel): Color {
    val pal = Pal.current
    return when (level) {
        RiskLevel.LOW -> MaterialTheme.colorScheme.onSurfaceVariant
        RiskLevel.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
        RiskLevel.MEDIUM -> pal.ma5
        RiskLevel.HIGH -> pal.limitUp
        RiskLevel.EXTREME -> pal.limitUp
    }
}

private fun formatWeight(w: Double): String =
    if (w <= 0.0) "0" else String.format(Locale.US, "%.1f", w)

/** 价格保留 2 位（A 股报价习惯），不带千分位以外的修饰。 */
internal fun formatPriceDec(v: Double): String = String.format(Locale.US, "%.2f", v)

/** 百分比数值（不带 % 号），保留 2 位。 */
internal fun formatPctBarePublic(v: Double): String = String.format(Locale.US, "%.2f", v)

/**
 * 生成时刻。**不显示秒**：报告会进历史（默认留 10 次），跨天再打开时「05:10:00」看不出是哪天，
 * 而秒级精度对研判没有意义；`MM-dd HH:mm` 一眼能判断"这份分析是不是今天的"。
 */
private fun clockText(ms: Long): String =
    if (ms <= 0L) "—" else ReportClockFormat.format(Date(ms))

/**
 * 报告时间格式。提成文件级常量：原来每次 `clockText()` 都 `new SimpleDateFormat(...)`，
 * 一屏十几行报告行就是十几次格式化对象分配。只在主线程用，不需要同步。
 */
private val ReportClockFormat = SimpleDateFormat("MM-dd HH:mm", Locale.US)
    .apply { timeZone = com.ceres.data.clock.MarketClock.ZONE }

private fun secondsText(ms: Long): String =
    if (ms <= 0L) "—" else if (ms < 1000) "${ms}ms" else String.format(Locale.US, "%.1fs", ms / 1000.0)
