package com.ceres.ui.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.ceres.data.MarketRepository
import com.ceres.data.Result
import com.ceres.data.TrendPoint
import com.ceres.data.clock.MarketClock
import com.ceres.ui.chart.sessionFractions
import com.ceres.ui.component.rememberData
import com.ceres.ui.perf.keepRefsSeries
import com.ceres.ui.theme.DisplayPrefs
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope



/** 常态轮转预算：每轮最多刷几只（24 只自选时 3 轮覆盖一遍；避免每 3 秒打 24 个分时请求）。 */
internal const val SPARK_FETCH_BUDGET = 8

/** 缺口/整体补刷上限：默认自选 24 只首屏必须一次补齐（超过 32 只才分轮）。 */
internal const val SPARK_BULK_MAX = 32

/** 分批并发的批大小：4 只一批（交互预算 8 / 常用源 maxQps 6，留一半余量）。 */
internal const val SPARK_CONCURRENCY = 4


internal const val SPARK_RESUME_GAP_MS = 15_000L

/**
 * 曲线的取数结果。**为什么不是裸 `List<Double>?`**：空的原因有两种，自选列表必须分开看 ——
 * - `values == null && staleFrom == null`：真的没取到（没源 / 请求失败）；
 * - `values == null && staleFrom != null`：取到了、但末根太旧，自选里画出来会被读成"今天的走势"
 *   （实测 `1.113050` 转债日线停在 2025-07-14，16 个月前）。
 * 图表页仍按真实历史照常显示，闸门只加在 sparkline 这一层。
 */
data class SparkSeries(
    val values: List<Double>?,
    val staleFrom: String? = null,

    val xs: List<Float>? = null,
)

/**
 * 分时点位的位置必须按**该标的所属市场**的交易时段算：A 股 240 槽、港股 330 槽、美股 390 槽。
 * 一律按 A 股 240 槽算的话，美股 16:00 的点会被钳到 15:00 的位置，
 * 一整天走势在 58dp 的小图里被压成半截（与分时图用同一套映射，见 IntradayChart.sessionFractions）。
 */
internal fun sessionsOfSecid(secid: String): List<IntRange> =
    MarketClock.profile(com.ceres.ui.component.clockMarketOfSecid(secid)).sessions

/** 分时点 → sparkline 形状（4 点取 1 + 按真实时刻落位）。全站只此一份。 */
internal fun sparkSeriesFromTrends(secid: String, pts: List<TrendPoint>): SparkSeries {
    val frac = sessionFractions(pts.map { it.time }, emptyList(), 1, sessionsOfSecid(secid))
    val keep = pts.indices.filter { it % 4 == 0 }
    return SparkSeries(
        values = keep.map { pts[it].price },
        xs = frac?.let { f -> keep.map { f[it] } },
    )
}


internal fun sparkStartsLate(xs: List<Float>?, threshold: Float = 0.12f): Boolean {
    val first = xs?.firstOrNull() ?: return false
    return first > threshold
}


internal data class SparkRefreshPlan(val ids: List<String>, val reason: String)

internal fun planSparkRefresh(
    ids: List<String>,
    fetchedAt: Map<String, Long>,
    nowMs: Long,
    lastRoundAt: Long,
    lastSession: String?,
    session: String,
    periodMs: Long,
    budget: Int = SPARK_FETCH_BUDGET,
    bulkMax: Int = SPARK_BULK_MAX,
    resumeGapMs: Long = SPARK_RESUME_GAP_MS,
): SparkRefreshPlan {
    val uniq = ids.distinct()
    if (uniq.isEmpty()) return SparkRefreshPlan(emptyList(), "empty")
    // 最久没刷的排前面：缺口 / 整体补刷 / 常态轮转都是同一个顺序，不会饿死某几只
    val oldest = uniq.sortedBy { fetchedAt[it] ?: 0L }
    val never = oldest.filter { (fetchedAt[it] ?: 0L) <= 0L }
    if (never.isNotEmpty()) return SparkRefreshPlan(never.take(bulkMax), "fill")
    val gap = nowMs - lastRoundAt
    val resumed = lastRoundAt > 0L && gap > maxOf(periodMs * 2L, resumeGapMs)
    val sessionChanged = lastSession != null && lastSession != session
    if (lastRoundAt <= 0L || resumed || sessionChanged) {
        return SparkRefreshPlan(
            oldest.take(bulkMax),
            when {
                sessionChanged -> "session"
                lastRoundAt <= 0L -> "first"
                else -> "resume"
            },
        )
    }
    return SparkRefreshPlan(oldest.take(budget.coerceAtLeast(1)), "rotate")
}

/** 跨轮持有的取数状态（不参与组合，不需要 mutableState）。 */
private class SparkRound {
    /** 上一轮结束时刻（epoch ms）。 */
    var at: Long = 0L
    /** 上一轮所在的时段名。 */
    var session: String? = null
    /** 上一次看到的页面重试计数（手动刷新 bump 它 → 整批补刷）。 */
    var tick: Any? = null
    /** 上一轮交出去的 SparkSeries（引用复用用）。 */
    var prev: Map<String, SparkSeries> = emptyMap()
    /** A-13a：已经尝试过磁盘补齐（`cachedTrends`）的 secid —— 每只只补一次，不会每轮都去读盘。 */
    val diskTried: MutableSet<String> = HashSet()
}

/**
 * 页面公用：给定一组 secid，返回每只票的 sparkline 数据（`Map<secid, SparkSeries>`）。
 *
 * - 首帧：同步 `cachedTrendsMemory` 种子（**只查内存层，不读盘不解码**，零网络）先画出来；
 *   磁盘里的旧分时在 `rememberData` 的挂起块里补（跑在 IO 线程）—— 冷盘首帧可以暂时没有 spark，
 *   此时留空/占位，不画 0（缺≠0）；
 * - 每轮（与页面同一轮询周期）：由 [planSparkRefresh] 决定刷新名单——
 *   有缺口先补齐（≤ `SPARK_BULK_MAX`）、离开很久回来 / 换时段**整批补刷**、
 *   其余每轮轮转最久没刷的 `SPARK_FETCH_BUDGET` 只；
 * - 取数统一走 [sparkSeriesDetail]（`miniSeries` 契约入口 → trends → bars 降级）；
 * - 内容没变的序列复用原 List 引用（`keepRefsSeries`），滚动期不整屏重组。
 *
 * 注意：`rememberData` 的 `session` 变化会让轮询协程重启并立刻跑第一轮，
 * 所以「10:00 用过 → 11:50 再打开」（时段从 TRADING 变 LUNCH_BREAK，或进程重启后首轮）
 * 一定会触发整体补刷，不会停在 10:00。
 */
@Composable
fun rememberSparkSeries(
    repo: MarketRepository,
    secids: List<String>,
    market: MarketClock.ClockMarket = MarketClock.ClockMarket.CN,
    /** 页面的手动重试计数（自选/行情页的 `retryTick`）：变了就整批补刷（不受轮转预算限制）。 */
    retryTick: Any? = null,
    /**
     * A 方案保活键（不含 ids：拖拽排序不换 key；retained Map 按当前 ids 过滤后再用）。
     * 同一页有多个 `rememberSparkSeries`（榜单走势 / 指数走势）时必须给不同的键。
     */
    retainKey: String? = null,
): Map<String, SparkSeries> {
    val ids = remember(secids) { secids.distinct() }
    // A-13a：首帧种子只取纯内存层（`cachedTrendsMemory`：不读盘、不解码），组合期/主线程零磁盘 IO。
    // 内存未命中（冷盘）的票这里就是没有 spark（Map 里没有键 → 画占位虚线，**不编 0**），
    // 磁盘里的旧分时在下面 rememberData 的挂起块里补（withContext(IO)）。
    val seed = remember(ids) {
        val m = LinkedHashMap<String, SparkSeries>()
        for (sid in ids) {
            val pts = runCatching { repo.cachedTrendsMemory(sid) }.getOrNull().orEmpty()
            if (pts.size > 3) m[sid] = sparkSeriesFromTrends(sid, pts)
        }
        m
    }
    // 跨轮累积：sid → (series, 上次成功刷新时刻)。fetchedAt=0 表示只有种子、本进程还没抓过
    val accum = remember { HashMap<String, Pair<SparkSeries, Long>>() }
    val round = remember { SparkRound() }
    val key = "sparkfeed:" + ids.joinToString(",") + ":" + retryTick
    val raw = rememberData(key, seed, DisplayPrefs.quoteRefreshSeconds, market = market, retainKey = retainKey) {
        val now = System.currentTimeMillis()
        val alive = ids.toHashSet()
        accum.keys.retainAll(alive)
        for ((sid, s) in seed) if (!accum.containsKey(sid)) accum[sid] = s to 0L
        // A-13a：磁盘补齐（本块在 withContext(IO) 里跑，不在主线程）。每只票只尝试一次；
        // 补到的也记 fetchedAt=0（本进程还没抓过）——与旧「磁盘种子」同一语义：首轮 fill 照常刷新。
        val diskNow = ids.filter { !accum.containsKey(it) && round.diskTried.add(it) }
        for (sid in diskNow) {
            val pts = runCatching { repo.cachedTrends(sid) }.getOrNull().orEmpty()
            if (pts.size > 3) accum[sid] = sparkSeriesFromTrends(sid, pts) to 0L
        }
        val session = MarketClock.sessionState(market).session.name
        val byAge = { sid: String -> accum[sid]?.second ?: 0L }
        val plan = if (round.at > 0L && round.tick != retryTick) {

            SparkRefreshPlan(ids.sortedBy(byAge).take(SPARK_BULK_MAX), "retry")
        } else {
            planSparkRefresh(
                ids = ids,
                fetchedAt = accum.mapValues { it.value.second },
                nowMs = now,
                lastRoundAt = round.at,
                lastSession = round.session,
                session = session,
                periodMs = DisplayPrefs.quoteRefreshSeconds * 1000L,
            )
        }
        val fetched: List<Pair<String, SparkSeries>> = when {
            plan.ids.isEmpty() -> emptyList()
            plan.ids.size <= 1 -> plan.ids.map { sid -> sid to sparkSeriesDetail(repo, sid) }
            else -> coroutineScope {
                plan.ids.chunked(SPARK_CONCURRENCY).flatMap { chunk ->
                    chunk.map { sid -> async { sid to sparkSeriesDetail(repo, sid) } }.awaitAll()
                }
            }
        }
        for ((sid, detail) in fetched) {
            val old = accum[sid]?.first
            val merged = when {
                detail.values != null -> detail
                detail.staleFrom != null -> detail
                // 本次取数失败：保留上一条好线比清成虚线更诚实（陈旧由 fetchedAt 轮转尽快重试）
                old != null -> old
                else -> detail
            }
            accum[sid] = merged to now
        }
        // 内容没变就复用旧 List 引用（见 `ui/perf/SparkKeep.kt` 的长注释）
        val next = LinkedHashMap<String, SparkSeries>(accum.size)
        for ((sid, entry) in accum) next[sid] = entry.first
        val kept = keepRefsSeries(round.prev, next)
        round.prev = kept
        round.at = now
        round.session = session
        round.tick = retryTick
        Result.Ok(kept)
    }
    // 保活下来的 Map 可能含已不在当前 ids 里的 secid（榜单换档/自选增删）：按当前 ids 过滤。
    // 没有多余键时直接返回原引用（滚动期引用复用不能断）。
    return remember(raw, ids) {
        if (raw.keys.all { it in ids }) raw else raw.filterKeys { it in ids }
    }
}

internal suspend fun sparkSeriesOf(
    repo: MarketRepository,
    secid: String,
): List<Double>? = sparkSeriesDetail(repo, secid).values

/**
 * 单只票的 sparkline 取数（四档降级：miniSeries → trends → 60 分 K → 日 K → 美股指数）。
 * 契约入口优先（T-073）：`miniSeries()` 是"这条迷你走势该走哪条腿"的唯一答案；
 * UI 不再自己挑源、也不再自己拼 `trends()/bars()` 的先后顺序。
 */
suspend fun sparkSeriesDetail(
    repo: MarketRepository,
    secid: String,
): SparkSeries {
    run {
        val mini = repo.miniSeries(secid)
        // 「旧线比空白更糟」这条规则必须在这里执行：数据层给的 `at` 是**这条线的最后一天**
        // （日K 档就是末根日期），超过 30 天的日线口径不许当成"现在还在走"画出来，
        // 否则退市转债（1.113050，最后一根在一年前）会被画成一条"今天的走势"。
        // 分时档不受此限（它本身就是"今天/上一场"的曲线，场次另有图例交代）。
        val drawable = mini is Result.Ok && mini.value.points.size > 3 &&
            (mini.value.source == "trends" || !com.ceres.data.Freshness.isStaleBar(mini.value.at))
        if (drawable && mini is Result.Ok) {
            val pts = mini.value.points
            if (mini.value.source == "trends") {
                // 平线过滤：港美指数某些腿会回一串**完全相同**的点，画出来是一条完美水平线，

                if (pts.map { it.price }.distinct().size >= 3) return sparkSeriesFromTrends(secid, pts)
            } else {
                // 日 K 档（points 的 time 是"MM-DD"末段）：没有分钟坐标，按点等分画
                return SparkSeries(pts.map { it.price })
            }
        }
        // 只有单点（数据层退到快照档，`stale = true`）：连不成线，交给下面的降级链再试一次
        if (mini is Result.Ok && mini.value.points.size == 1 && mini.value.stale) {
            // 理论上不该走到这——单点必然来自 `quote` 档，而那档前面已试过所有腿
            return SparkSeries(null, mini.value.at.ifEmpty { null })
        }
    }
    val t = repo.trends(secid)
    if (t is Result.Ok && t.value.size > 3 && t.value.map { it.price }.distinct().size >= 3) {
        return sparkSeriesFromTrends(secid, t.value)
    }
    // 盘中（含集合竞价/午休）分时拿不到 → 留占位虚线，不许降到 K 线等分铺满冒充"今日走势"：

    // 而同票点进详情页（走 trendsLive）一切正常。与分时页同口径：没有分时就空着。
    if (runCatching {
            com.ceres.data.clock.MarketClock.isTradingWindow(
                com.ceres.data.clock.MarketClock.now(com.ceres.ui.component.clockMarketOfSecid(secid))
            )
        }.getOrDefault(false)
    ) {
        return SparkSeries(null)
    }
    // 60 分钟线**故意不判陈旧**，与下面日线口径不同，原因有两条：
    //   ① 它回答的是"当天/最近几个交易日怎么走的"，停牌两周的股票它的末根本来就在两周前，
    //      按 30 天判会误杀成"无数据"；
    //   ② 1200 点分时/分钟线不会出现"停在 16 个月前还画得像今天"的误导 —— 那种误导只发生在
    //      日线口径（回购/退市/转债停牌的日线可能几年不动）。
    // 所以：分钟线只要求"有 > 3 根"，日线与美股指数兜底两条才过数据层的陈旧闸门（`Freshness.isStaleBar` / `BARS_STALE_DAYS`）。
    run {
        val b = repo.bars(secid, 60, 32)
        if (b is Result.Ok && b.value.size > 3) return SparkSeries(b.value.map { it.close })
    }
    // 日线口径要过陈旧闸门：自选列表里一条 16 个月前的线比空白更糟。
    // 判据完全交给数据层 `com.ceres.data.Freshness.isStaleBar`（它自己持有 `BARS_STALE_DAYS = 30`），
    // UI 这边只把末根日期写成可读文本 —— 层里不再有任何"多少天算旧"的第二个答案。
    var staleFrom: String? = null
    run {
        val b = repo.bars(secid, 101, 32)
        if (b is Result.Ok && b.value.size > 3) {
            val last = b.value.lastOrNull()?.date.orEmpty()
            val stale = sparkStaleLabel(last)
            if (stale != null) staleFrom = stale else return SparkSeries(b.value.map { it.close })
        }
    }
    // 第四档：美股指数（道指/纳指/标普）。数据层现在**两条路都接好了**——
    // `EastmoneyRepository.barsUncached` 的 hook 与 `GlobalRepository.barsUncached` 顶部（真机 UI 走的
    // 就是 `SwitchableRepository → GlobalRepository`）都会在 `klt == 101` 时先问 `UsIndexSource`，
    // 且都在 `cache.get` 内部（第二次起 0 出网）。`UsIndexBarsProbe` 三条路径 × 三个指数 PASS=40。
    // 所以正常情况下**这里命中不到**，留作降级路径（双保险）：它绕过 repo 缓存，
    // 连取三只指数会撞新浪 4QPS + 冷却（历史实测三只里挂 1~2 只）。
    // 若哪天这里又开始命中，先查数据层那两处 hook 是否被改坏，而不是在这里加 sleep。
    if (com.ceres.data.sina.UsIndexSource.supports(secid)) {
        val us = com.ceres.data.sina.UsIndexSource.bars(secid, 32)
        if (us is Result.Ok && us.value.size > 3) {
            val last = us.value.lastOrNull()?.date.orEmpty()
            val stale = sparkStaleLabel(last)
            if (stale != null) staleFrom = staleFrom ?: stale
            else return SparkSeries(us.value.map { it.close })
        }
    }
    return SparkSeries(null, staleFrom)
}

/**
 * 末根日期的"是否太旧"由数据层判（[com.ceres.data.Freshness.isStaleBar]），
 * UI 只负责把它写成可读日期 —— 这样「30 天」只剩数据层那一份，
 * 某天改成 45 天不会出现两个答案打架。
 *
 * @return 陈旧时返回归一化的末根日期（`yyyy-MM-dd`），否则 null
 */
private fun sparkStaleLabel(lastDate: String): String? {
    if (!com.ceres.data.Freshness.isStaleBar(lastDate)) return null
    val digits = lastDate.replace("-", "").take(8)
    return if (digits.length == 8 && digits.all { it.isDigit() }) {
        digits.substring(0, 4) + "-" + digits.substring(4, 6) + "-" + digits.substring(6, 8)
    } else {
        lastDate
    }
}
