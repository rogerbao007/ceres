package com.ceres.ui.analysis

import com.ceres.data.Board
import com.ceres.data.BoardKind
import com.ceres.data.Breadth
import com.ceres.data.MarketRepository
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.ui.component.MarketSession

/**
 * 当日市场环境采集 —— 只做「取数 + 折算成档位」，不做任何判断。
 *
 * 为什么单独一个 suspend 函数而不是塞进分析师里：契约里写明分析师是**纯函数**
 * （`AnalystFn = (AnalysisContext) -> AnalystReport`），它们不许自己发请求。
 * 采集归采集：先并发把数据备齐，再喂给规则引擎，这样超时可控、可整体取消，
 * 也不会出现「技术面分析师自己跑去拉分时，把整个分析拖死」的情况。
 *
 * 数据来源（全部是已上线接口，失败只降级不抛）：
 *  - 涨跌家数 / 涨停跌停：`MarketRepository.breadth()`（东财 clist 优先，失败用新浪逐页二分）
 *  - 三大指数：`quotes(listOf("1.000001","0.399001","0.399006"))`
 *  - 热门板块：`boards(BoardKind.INDUSTRY, 20)` 取涨幅前后各 3
 */
private val INDEX_SECIDS = listOf("1.000001", "0.399001", "0.399006")


private fun labelOf(upRatio: Double, limitUp: Int, limitDown: Int): String = when {
    upRatio >= 0.65 && limitUp >= 60 -> "情绪火热"
    upRatio >= 0.60 -> "情绪偏多"
    upRatio >= 0.40 -> "多空平衡"
    upRatio >= 0.25 -> "情绪偏空"
    else -> "情绪冰点"
}

/**
 * 采集当日市场环境。任何一个子请求失败都只是让对应字段留空，
 * [MarketEnvironment.note] 里会写清「哪一块没取到、用的是哪一天的数据」。
 */
suspend fun collectEnvironment(repo: MarketRepository): MarketEnvironment {
    val notes = ArrayList<String>(4)

    val breadth: Breadth? = when (val r = repo.breadth()) {
        is Result.Ok -> r.value
        is Result.Err -> { notes.add("涨跌家数取不到：${r.message.take(40)}"); null }
    }

    val indexQuotes: List<Quote> = when (val r = repo.quotes(INDEX_SECIDS)) {
        is Result.Ok -> r.value
        is Result.Err -> { notes.add("指数取不到：${r.message.take(40)}"); emptyList() }
    }

    val boards: List<Board> = when (val r = repo.boards(BoardKind.INDUSTRY, 20)) {
        is Result.Ok -> r.value
        is Result.Err -> { notes.add("板块取不到：${r.message.take(40)}"); emptyList() }
    }

    // 成交额：breadth().totalAmount 经常是 0（东财那股被 WAF 拦下来时就没人累加），
    // 所以用「上证 + 深证成指」的 amount 相加兜底。为什么只加这两只：399001 的 amount

    val breadthAmount = breadth?.totalAmount ?: 0.0
    val indexAmount = indexQuotes
        .filter { it.secid == "1.000001" || it.secid == "0.399001" }
        .sumOf { it.amount }
    val amount = if (breadthAmount > 0.0) breadthAmount else indexAmount
    if (breadthAmount <= 0.0 && indexAmount > 0.0) notes.add("成交额由指数 amount 相加兜底")

    val indices = indexQuotes.map { it.name to it.pct }
    val hot = if (boards.isEmpty()) emptyList() else {
        val sorted = boards.sortedByDescending { it.pct }
        (sorted.take(3) + sorted.takeLast(3)).distinctBy { it.code }.map { it.name to it.pct }
    }

    val up = breadth?.up ?: 0
    val down = breadth?.down ?: 0
    val limitUp = breadth?.limitUp ?: 0
    val limitDown = breadth?.limitDown ?: 0
    val total = up + down
    val ratio = if (total <= 0) 0.0 else up.toDouble() / total

    // 休市判断：只有"当前不在交易时段"时才需要提示"这是上一交易日的收盘快照"。
    val session = MarketSession.now()
    if (!session.isOpen) notes.add("当前为${session.label}（${session.clock}），行情为最近一次撮合的收盘快照")

    val label = if (total <= 0) "涨跌家数缺失" else
        "${labelOf(ratio, limitUp, limitDown)}（涨 $up 家 / 跌 $down 家 / 涨停 $limitUp / 跌停 $limitDown）"

    return MarketEnvironment(
        label = label,
        breadthUp = up,
        breadthDown = down,
        limitUp = limitUp,
        limitDown = limitDown,
        amountYuan = amount,
        indices = indices,
        hotBoards = hot,
        note = notes.joinToString("；"),
    )
}

/** 成交额档位：以万亿为尺，A 股近一年的常态区间大致 8000 亿 – 2 万亿。 */
internal fun amountTier(amountYuan: Double): Pair<String, Int> = when {
    amountYuan <= 0.0 -> "成交额未知" to 0
    amountYuan < 8.0e11 -> "明显缩量（不足 8000 亿）" to -1
    amountYuan < 1.1e12 -> "温和量能（8000 亿–1.1 万亿）" to 0
    amountYuan < 1.6e12 -> "放量（1.1–1.6 万亿）" to 1
    else -> "显著放量（超 1.6 万亿）" to 2
}

/** 元 → 中文可读（万亿 / 亿）。分析师证据里统一用它，避免各处各写一份格式化。 */
internal fun amountText(amountYuan: Double): String = when {
    amountYuan <= 0.0 -> "—"
    amountYuan >= 1.0e12 -> String.format(java.util.Locale.US, "%.2f 万亿", amountYuan / 1.0e12)
    amountYuan >= 1.0e8 -> String.format(java.util.Locale.US, "%.0f 亿", amountYuan / 1.0e8)
    else -> String.format(java.util.Locale.US, "%.0f 万", amountYuan / 1.0e4)
}
