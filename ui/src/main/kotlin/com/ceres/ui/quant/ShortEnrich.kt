package com.ceres.ui.quant

import com.ceres.data.Board
import com.ceres.data.FlowSnapshot
import com.ceres.data.MarketRepository
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.clock.MarketClock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope


internal data class ShortEnrichment(
    /** 已算出信号的票（键 = secid）。只有真正取到盘口+板块的票才会出现。 */
    val signals: Map<String, ShortSignal>,
    /** 这一轮实际参与判定的只数（`cap`）。 */
    val considered: Int,
    /** 想判但没轮到的只数（行数超出 [cap] 的部分）。 */
    val beyondCap: Int,

    val dropped: Int,
    /** 抬头上必须写清的一句交代；没有要说的就是 null。 */
    val note: String?,
)

/** 一次最多给多少只取盘口：每只 1 次逐笔 + 1 次板块反查，24 只并行实测 ~4s。 */
internal const val SHORT_ENRICH_CAP = 24

/**
 * 每块并发几只。实测（2026-11-29，24 只样张）：
 * | 并发 | 成功 | 用时 |
 * |---|---|---|
 * | 24 路 | 1/24 | 3.3s |
 * | 8 路 | 12/24 | 1.9s |
 * | 4 路 | **24/24** | 4.9s |
 * 所以固定 4：宁可慢 3 秒，也不让一半票因为并发被拒而"缺数据"消失。
 */
internal const val SECTOR_CONCURRENCY = 4

/**
 * 补齐短线档的盘中项。**并行**，但每只的两次请求都走数据层的闸门（`repo.*` → `NetGate`），
 * 不绕过限速、不自己拼 URL。
 */
internal suspend fun enrichShort(
    repo: MarketRepository,
    rows: List<Quote>,
    cap: Int = SHORT_ENRICH_CAP,
): ShortEnrichment {
    val take = rows.take(cap)
    val beyond = rows.size - take.size
    if (take.isEmpty()) {
        return ShortEnrichment(emptyMap(), 0, beyond, 0, null)
    }
    val now = MarketClock.now()
    // **必须分块**：实测 `boardsOf` 24 路并发时 24 只只成功 1 只（8 路 12/24、4 路 24/24），
    // 原因是这条腿（`slist`）和其它请求共用 NetGate 的 token 桶、且服务端对并发很敏感。
    // 并发 4 + 逐块等待：24 只 ~5s，换到的是 100% 命中，比"快 2 秒但一半票消失"划算。
    val perChunk = SECTOR_CONCURRENCY
    // 四样东西（标的/资金/板块/公告）没有现成的 Quad 类型，用命名 data class 而不是嵌套 Pair：
    // 嵌套 Pair 在 destructuring 里读成 `val (a, b) = b`，半年后没人记得第三层装的是什么。
    data class Enriched(
        val secid: String,
        val flow: FlowSnapshot?,
        val boards: List<Board>?,
        val ann: com.ceres.data.risk.AnnounceRisk?,
    )
    val pair = ArrayList<Enriched>(take.size)
    for (batch in take.chunked(perChunk)) {
        val got = coroutineScope {
            batch.map { q ->
                async {
                    // 两次请求都失败也要往下走：失败=缺该项，不是整只消失（判据在 evaluate 里）
                    val flow = (repo.flowSnapshot(q.secid) as? Result.Ok)?.value
                    val boards = (repo.boardsOf(q.secid) as? Result.Ok)?.value
                    // 公告风险：短线档的一票否决来源。取不到也返回 Ok(UNKNOWN)，所以这里
                    // 只需把 level 翻成标签；**不能**把 null 当"干净"（那是把失败洗成合规）。
                    val ann = (repo.announceRisk(q.secid) as? Result.Ok)?.value
                    Enriched(q.secid, flow, boards, ann)
                }
            }.awaitAll()
        }
        pair.addAll(got)
    }
    val flows = HashMap<String, FlowInputs>(take.size)
    val intraday = HashMap<String, IntradaySnapshot>(take.size)
    val announce = HashMap<String, String>(take.size)
    for (e in pair) {
        val secid = e.secid
        val flow = e.flow
        val boards = e.boards
        val ann = e.ann
        flow?.let { flows[secid] = it.toInputs() }
        // 公告标签：只有真的读到过公告才给 CLEAN（classify 里 scanned>0）或风险词；
        // 拿不到公告时 AnnouncePolicy 已经回 UNKNOWN，原样传下去由 ShortRules 判否决。
        ann?.let { announce[secid] = it.tag }
        val q = take.first { it.secid == secid }
        // 回落幅度：当日最高价到现价的跌幅。high<=0 表示"这个源没给最高价"，那是缺，不是 0%。
        val pullback = if (q.high > 0.0 && q.price > 0.0 && q.high >= q.price) {
            (q.high - q.price) / q.high * 100.0
        } else null
        intraday[secid] = IntradaySnapshot(
            sectorLinks = sectorLinksOf(boards),
            pullbackPct = pullback,

            triggerPrice = null,
        )
    }
    val signals = evaluate(take, flows, intraday, announce, now.minutes).associateBy { it.secid }

    val kept = signals.filterValues { it.missing.isEmpty() }
    val dropped = signals.size - kept.size
    val flowMiss = signals.values.count { s -> s.missing.any { it in FLOW_KEYS } }
    val secMiss = signals.values.count { "sectorLinks" in it.missing }
    val note = buildString {
        if (beyond > 0) {
            append("仅前 ${take.size} 只做了盘口/板块补齐（每只两次请求），其余 $beyond 只未纳入本轮结果")
        }
        if (dropped > 0) {
            if (isNotEmpty()) append("；")
            append("$dropped 只因缺数据未列入结果")
            val why = listOfNotNull(
                if (flowMiss > 0) "逐笔资金 $flowMiss 只" else null,
                if (secMiss > 0) "板块归属 $secMiss 只" else null,
            )
            if (why.isNotEmpty()) append("（${why.joinToString("、")}）")
        }
    }.ifBlank { null }
    return ShortEnrichment(kept, take.size, beyond, dropped, note)
}

/** 判"缺的是不是盘口那六项"用的键集合（与 `ShortPool` 的 missing 键同一套）。 */
private val FLOW_KEYS = setOf("mainPct", "superNet", "mainNet", "flow5m", "buyRatio", "superRatio")

/**
 * 板块联动只数 = 该股所属**成员最少**的那块板块里上涨的只数。
 *
 * 没有 `upCount` 的板块（`upCount==0 && downCount==0`，说明这条腿没给家数）不参与挑选——
 * 否则会挑到一块全是 0 的板块，把"没数据"当成"0 只上涨"。
 */
private fun sectorLinksOf(boards: List<Board>?): Int? {
    if (boards.isNullOrEmpty()) return null
    val usable = boards.filter { it.upCount > 0 || it.downCount > 0 }
    if (usable.isEmpty()) return null
    return usable.minByOrNull { it.upCount + it.downCount }?.upCount
}
