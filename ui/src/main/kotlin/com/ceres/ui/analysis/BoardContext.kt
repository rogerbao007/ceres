package com.ceres.ui.analysis

import com.ceres.data.Board
import com.ceres.data.BoardKind
import com.ceres.data.LimitState
import com.ceres.data.MarketRepository
import com.ceres.data.Quote
import com.ceres.data.RankKind
import com.ceres.data.getOrNull
import com.ceres.data.axdata.ExchangeCalendar
import com.ceres.data.axdata.KphSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 板块分析的上下文：板块自身 + 成分股统计 + 连板梯队 + 轮动位置。
 *
 * 这份类型是本模块的**唯一**定义（不要在别处另起一个同名 data class），
 * 用法见 [collectBoardContext]。
 */
data class BoardContext(
    val code: String,
    val name: String,
    val pct: Double,
    val upCount: Int,
    val downCount: Int,
    val leaderName: String?,
    val leaderPct: Double?,
    val netInflow: Double?,            // 元，拿不到 null
    val turnover: Double?,             // 换手 %，拿不到 null
    val ladder: List<Pair<String, Int>> = emptyList(),   // 连板梯队：股票名 to 连板数
    val rankInMarket: Int? = null,     // 该板块在同类（行业/概念）里的涨幅排名
    val peerCount: Int? = null,
    val notes: List<String> = emptyList(),
)

/** 连板梯队最多带几只：列表是给分析师读的，太长反而看不出"高度"。 */
private const val LADDER_MAX = 8

/**
 * 成分股一次取多少。
 *
 * ⚠️ **2026-11-28 实测推翻了旧注释**（原文写"400 足够覆盖 A 股最大的板块（元件/化工 之类都在
 * 400 以内）"—— 那是错的）：
 *
 * 1. **东财 clist 的 `pz` 被服务端硬夹到 100 行**，传 400 也只回 100（实测 `BK0438 食品饮料`
 *    total=132 → 回 100 行；`BK0447 半导体` total=160 → 回 100 行）。所以这个常量在**东财腿**上
 *    实际只能拿到 100 只，`limit=400` 是个安慰性数字。
 * 2. **A 股最大的行业板块远超 400**：实测 496 个行业板块里，7 个超过 300 只 ——
 *    `BK1205 机械设备 632`、`BK1201 电子 523`、`BK1216 医药生物 512`、`BK1206 基础化工 458`、
 *    `BK1200 电力设备 414`、`BK1207 计算机 361`、`BK1211 汽车 334`；39 个超过 100 只。
 * 3. **"按涨幅序取前 N"是有偏样本，不能用于中位数/均值/分位**：实测 `BK0438` 按 `fid=f3` 前 100
 *    的 PE 中位数 28.49 vs 全量 132 只的 22.97，**偏 +24.0%**；更糟的是 24 只亏损股被挤出前 100，
 *    有效样本只剩 80/132 —— 中位数成了"涨得好的 80 只的中位数"。
 *    `BK1205 机械设备 632 只` 上这个偏差是 +65.9%（前 100）与 +30.5%（前 300）。
 *
 * **正确做法**：`pn` 翻页到全量（`pz=100`、`total` 从第一页拿），排序用 `f20`（总市值）——
 * 市值序在 7 个大板块上的偏差是 0.0%/0.7%/2.5%/0.2%/0.4%（`BK1216`/`BK1200` 那只仍偏 11%，
 * 因为头部市值集中的板块，前 300 与全量的市值分布本身不同）。抬头必须写「有效 N 只 / 共 M 只」。
 *
 * 所以这个常量保留为**目标条数**，但数据层必须翻页；单页只给 100 的腿要把"只取到 100/632"
 * 写进 note，不许当成全量。
 */
private const val CONSTITUENT_LIMIT = 400

/** 同类板块取多少用于排名：沪+深两市行业约 90 个、概念约 300+，取 200 覆盖绝大多数。 */
private const val PEER_LIMIT = 200


suspend fun collectBoardContext(
    repo: MarketRepository,
    code: String,
    name: String,
): BoardContext = withContext(Dispatchers.IO) {
    val notes = ArrayList<String>()
    val started = System.currentTimeMillis()

    coroutineScope {
        // ── 第一波：板块自身（行业 + 概念两份列表并行拉）。

        // 所以不能把 constituents 和 boards 放进同一波 —— 早先就是这么写的，
        // 结果 code 为空时 constituents 直接跳过，成分/换手/连板全空（实测踩过）。
        val industry = async { repo.boards(BoardKind.INDUSTRY, PEER_LIMIT) }
        val concept = async { repo.boards(BoardKind.CONCEPT, PEER_LIMIT) }
        val industryList = industry.await().getOrNull().orEmpty()
        val conceptList = concept.await().getOrNull().orEmpty()

        var peers: List<Board> = industryList
        var self: Board? = pick(industryList, code, name)
        if (self == null) {
            self = pick(conceptList, code, name)
            peers = conceptList
        }
        val boardCode = self?.code ?: code
        if (self == null && code.isNotBlank()) {
            notes.add("板块 $code 不在行业/概念列表里（列表只覆盖前 $PEER_LIMIT 个），板块涨幅与排名缺失")
        } else if (self == null) {
            notes.add("按名字「$name」没在行业/概念列表里找到板块，板块涨幅与排名缺失")
        }

        // ── 第二波：成分股 + 连板榜并行。
        val members = async {
            if (boardCode.isBlank()) com.ceres.data.Result.Ok(emptyList<Quote>())
            else repo.constituents(boardCode, CONSTITUENT_LIMIT)
        }
        val ladderJob = async {
            runCatching { KphSource.limitHistory(recentTradeDate(), "up", 100) }.getOrNull()
        }
        val memberList = members.await().getOrNull().orEmpty()
        val limitUps = ladderJob.await()?.getOrNull().orEmpty()

        val pct = self?.pct ?: 0.0
        var upCount = self?.upCount ?: 0
        var downCount = self?.downCount ?: 0

        // 板块列表的涨跌家数为 0（新浪源就不给）时，用成分股自己数一遍——这是真实统计，不是估算
        if (upCount == 0 && downCount == 0 && memberList.isNotEmpty()) {
            upCount = memberList.count { it.pct > 0 }
            downCount = memberList.count { it.pct < 0 }
            notes.add("涨跌家数由该板块 ${memberList.size} 只成分股全量统计（板块列表未提供这一列）")
        } else if (upCount == 0 && downCount == 0) {
            notes.add("该源未提供成分涨跌家数")
        }

        val limitUpInBoard = memberList.filter { it.limitState == LimitState.UP }
        if (memberList.isNotEmpty()) {
            notes.add(
                "成分股 ${memberList.size} 只（全量）：涨 ${memberList.count { it.pct > 0 }} / " +
                    "跌 ${memberList.count { it.pct < 0 }}，涨停 ${limitUpInBoard.size} 只"
            )
        } else {
            notes.add("成分股为空（板块代码 $boardCode 该源不认），龙头/换手/涨停只能靠板块行本身")
        }

        // ---- 换手：板块没有该字段，用成分股中位数 ----
        val turnovers = memberList.map { it.turnover }.filter { it > 0 }.sorted()
        val turnover = if (turnovers.isEmpty()) null else turnovers[turnovers.size / 2]
        if (turnover != null) notes.add("换手为成分股换手率中位数（板块本身无此字段）")


        // 开盘红的 sectorRank 也不给净流入（它的 index6 形态像净流入但单位未验），故**不接入**，宁可 null。

        // ---- 资金 ----
        val inflow = self?.netInflow ?: 0.0
        val netInflow = if (inflow != 0.0) inflow else null
        // 开盘红 sectorRank 的列口径（2026-11-22 已在 data 层钉死并改好，这里只留结论防后人踩）：

        //     涨幅前 50 个行业合计 5582 亿 ≈ 两市 14222 亿的 39%（只列 50 个行业，占比 <100% 合理）。
        //   index2 = **成分股只数**（38/21/202），不是金额——曾被错塞进 amount，现已剔除。
        //   净流入：该源这一列口径未验，Board.netInflow 一律 null。
        if (netInflow == null) notes.add("该源未提供板块主力净流入（东财被 WAF 拦时只剩新浪，它没有这一列）")

        // ---- 连板梯队 ----
        val boardNames = setOfNotNull(name.takeIf { it.isNotBlank() }, self?.name?.takeIf { it.isNotBlank() })
        val fromKph = limitUps.filter { stock ->
            // 开盘红的 industry 字段是板块名；两边口径常不一致（"白酒" vs "白酒概念"），用双向包含
            stock.industry.isNotBlank() &&
                boardNames.any { bn -> stock.industry.contains(bn) || bn.contains(stock.industry) }
        }
        val ladder: List<Pair<String, Int>>
        if (fromKph.isNotEmpty()) {
            ladder = fromKph.sortedByDescending { it.streak }.take(LADDER_MAX).map { it.name to it.streak }
            notes.add(
                "连板梯队来自开盘红涨停榜（真实连板数）：本板块涨停 ${fromKph.size} 只、" +
                    "最高 ${fromKph.maxOf { it.streak }} 板"
            )
        } else if (limitUpInBoard.isNotEmpty()) {
            ladder = limitUpInBoard.sortedByDescending { it.pct }.take(LADDER_MAX).map { it.name to 1 }
            notes.add("连板数据为推断口径（仅确认今日涨停，连板数未知）")
        } else {
            ladder = emptyList()
            notes.add("该板块今日无涨停股（或连板榜未覆盖到该板块），连板梯队为空")
        }

        // ---- 龙头 ----
        val leader = memberList.maxByOrNull { it.pct }
        val leaderName = when {
            !leader?.name.isNullOrBlank() -> leader!!.name
            !self?.leaderName.isNullOrBlank() -> self!!.leaderName
            else -> null
        }
        val leaderPct = when {
            leader != null && leader.pct != 0.0 -> leader.pct
            self != null && self.leaderPct != 0.0 -> self.leaderPct
            else -> null
        }
        if (leader != null && self?.leaderName?.isNotBlank() == true && leader.name != self.leaderName) {
            notes.add("龙头以成分股涨幅第一为准（${leader.name}），板块行给的是 ${self.leaderName}")
        }

        // ---- 同类排名 ----
        val rankInMarket: Int?
        val peerCount: Int?
        if (peers.isNotEmpty() && self != null) {
            val sorted = peers.sortedByDescending { it.pct }
            rankInMarket = sorted.indexOfFirst { it.code == self.code || it.name == self.name }
                .let { if (it >= 0) it + 1 else null }
            peerCount = peers.size
            rankInMarket?.let {
                notes.add("同类 ${peers.size} 个板块中涨幅排名 $it（口径：${if (peers === industryList) "行业" else "概念"}）")
            }
        } else {
            rankInMarket = null
            peerCount = if (peers.isNotEmpty()) peers.size else null
        }

        val ms = System.currentTimeMillis() - started
        notes.add("取数耗时 ${ms}ms（两波并行：板块列表 → 成分股+连板榜）")

        BoardContext(
            code = boardCode,
            name = self?.name ?: name,
            pct = pct,
            upCount = upCount,
            downCount = downCount,
            leaderName = leaderName,
            leaderPct = leaderPct,
            netInflow = netInflow,
            turnover = turnover,
            ladder = ladder,
            rankInMarket = rankInMarket,
            peerCount = peerCount,
            notes = notes,
        )
    }
}


private fun pick(list: List<Board>, code: String, name: String): Board? {
    if (list.isEmpty()) return null
    if (code.isNotBlank()) {
        list.firstOrNull { it.code.equals(code, ignoreCase = true) }?.let { return it }
    }
    if (name.isNotBlank()) {
        list.firstOrNull { it.name == name }?.let { return it }
        list.firstOrNull { it.name.contains(name) || name.contains(it.name) }?.let { return it }
    }
    return null
}

/**
 * 最近一个交易日（yyyy-MM-dd）。
 *
 * 为什么不自造日历：开盘红的历史接口必须给真实交易日，国庆/春节喂周末日期会返回空，
 * 看上去像"这个板块没涨停股"。用深交所日历（`ExchangeCalendar`），它拿不到时退回"今天"。
 */
private suspend fun recentTradeDate(): String {
    // R9-TZ：`SimpleDateFormat` 未设时区 → 设备时区。北京时间凌晨会取成前一天，
    // 于是"最近交易日"整条链路（涨停池/板块统计）都指向错的那天。市场时钟有唯一出口。
    val today = com.ceres.data.clock.MarketClock.todayKey()
    val isToday = ExchangeCalendar.isTradeDay(today)
    if (isToday == true) return today
    ExchangeCalendar.prevTradeDate(today)?.let { return it }
    var cal = java.util.Calendar.getInstance(com.ceres.data.clock.MarketClock.ZONE)
    while (cal.get(Calendar.DAY_OF_WEEK) == Calendar.SATURDAY ||
        cal.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY
    ) {
        cal.add(Calendar.DAY_OF_MONTH, -1)
    }
    return com.ceres.data.clock.MarketClock.dashOf(cal.timeInMillis)
}
