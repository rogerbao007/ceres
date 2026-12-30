package com.ceres.ui.quant

import com.ceres.data.Bar
import com.ceres.data.FlowSnapshot
import com.ceres.data.MarketMode
import com.ceres.data.Quote
import com.ceres.data.clock.MarketClock
import com.ceres.data.units.FastDouble
import java.util.Calendar
import com.ceres.ui.data.WatchlistKvStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ceres.ui.data.WatchlistStorage


enum class PoolKind(val label: String) {
    /** 观察池：跨日保留，3 个交易日未再命中标 `EXPIRED`。 */
    WATCH("观察池"),

    /** 明日池：收盘 15:05 从观察池结转，次日 09:25 复核。 */
    NEXT("明日池"),
}


data class PoolItem(
    val secid: String,
    val name: String,
    val addedAtMs: Long,
    val priceAtAdd: Double = 0.0,
    val reason: String = "",
    val lastHitMs: Long = 0L,
    val hitCount: Int = 1,
    val intersectAtMs: Long = 0L,
    val expired: Boolean = false,
    /** 次日复核时刻（0 = 还没复核过）。见 [PoolReview]。 */
    val reviewedAtMs: Long = 0L,
    /** 次日复核结论（[ReviewState] 的 name；空串 = 未知）。 */
    val reviewState: String = "",
) {
    val hasIntersect: Boolean get() = intersectAtMs > 0L
}

/**
 * 打分结果（**看法**，不落盘）。`missing = true` 表示这次没取到行情：
 * 分数保持 0 但**不参与排序**（规矩 2：抓不到不剔除、也不按 0 分垫底）。
 */
data class PoolScore(
    val total: Int = 0,
    val fund: Int = 0,
    val shape: Int = 0,
    val resonance: Int = 0,
    val fresh: Int = 0,
    val state: Int = 0,
    val note: String = "",
    val missing: Boolean = false,

    val parts: Int = 0,

    val reachable: Int = 0,
) {
    /** 一行理由：只写这次真正拿到并计分的项，缺的字段不出现（规矩 3：不做假结论）。 */
    fun reasonText(): String = if (missing) "取不到行情" else note.ifBlank { "—" }
}

object PoolStore {


    const val KEY = "quant.pools.v1"

    /** 新键前缀：`quant.pools.v2.<market>.watch` / `.next`（池子必须跟自选一样按市场隔离）。 */
    const val KEY_V2 = "quant.pools.v2"

    /** 迁移只做一次的标记（裁决②）。 */
    private const val MIGRATED_KEY = "quant.pools.migrated.v2"

    /**
     * 当前市场（由 `:app` 注入；预览/探针可显式设置）。
     *
     * 为什么池子必须分市场：自选早就按市场分键（`watchlist.cn.v2` …），池子却是全局的 ——
     * 切到港股时池子里仍是 A 股票，而且「次日复核/收盘结转」是按 `MarketClock` 与交易日跑的，
     * 混着跑会把 A 股票在港股的交易日历上算一遍（lead 2026-11-27 裁决：走拆票，不许只藏显示）。
     */
    var market: MarketMode = MarketMode.CN


    const val MAX = 200

    /** 超过这么多个交易日没再命中就标 `EXPIRED`（规矩 5：只标不删）。 */
    const val EXPIRE_DAYS = 3

    private var kv: WatchlistKvStore? = null
    private val memory = HashMap<PoolKind, MutableList<PoolItem>>()

    /**
     * 外部写入的版本号（UI 审计 UI-B-120）：备份恢复会直接改写 kv，而池子页按
     * `remember(kind, tick)` 缓存了旧的 `PoolItem` 列表 → 恢复后进池子页仍是恢复前的数据，
     * 与"已恢复量化池 N 份"的回执互相打脸。恢复流程调 [notifyExternalWrite] 即可让界面重读。
     */
    var revision by mutableStateOf(0)
        private set

    fun notifyExternalWrite() {
        memory.clear()
        revision++
    }

    /** 注入存储（`:app` 侧用自选同一条 SharedPreferences；预览/探针可传内存桩）。 */
    fun install(store: WatchlistKvStore?, market: MarketMode = MarketMode.CN) {
        kv = store
        this.market = market
        memory.clear()
    }

    private fun backing(): WatchlistKvStore? = kv ?: WatchlistStorage.kv


    private fun putOrWarn(what: String, key: String, value: String): Boolean = try {
        backing()?.put(key, value)
        true
    } catch (t: Throwable) {
        com.ceres.data.diag.RuntimeLog.warn(
            "pools.put",
            "$what 落盘失败 key=$key bytes=${value.length}：${t.javaClass.simpleName}: ${t.message?.take(60)}",
        )
        false
    }

    fun load(kind: PoolKind): List<PoolItem> {
        val store = backing()
        if (store == null) return memory[kind]?.toList().orEmpty()
        migrateIfNeeded()
        val raw = runCatching { store.get(kindKey(kind)) }.getOrNull()

        // 以前这里直接 emptyList()，于是"写失败 + 写成功后没读回过"两个条件同时命中时，

        if (raw.isNullOrBlank()) return memory[kind]?.toList().orEmpty()
        return decode(kind, raw)
    }

    /** 新键：`quant.pools.v2.<market>.<kind>`。 */
    private fun kindKey(kind: PoolKind) = "$KEY_V2.${market.tag}.${kind.name.lowercase()}"

    /** 旧键：只在迁移里读，**不再写**。 */
    private fun legacyKindKey(kind: PoolKind) = "$KEY.${kind.name.lowercase()}"


    fun migrateIfNeeded(): Int {
        val store = backing() ?: return 0
        val done = runCatching { store.get(MIGRATED_KEY) }.getOrNull()
        if (done == "1") return 0
        var moved = 0
        for (kind in PoolKind.entries) {
            val raw = runCatching { store.get(legacyKindKey(kind)) }.getOrNull()
            if (raw.isNullOrBlank()) continue
            val items = decode(kind, raw)
            if (items.isEmpty()) continue
            // ③ 脏数据落 cn（`Markets.marketOf` 认不出时按 A 股，与全仓既有口径一致），但要留痕。
            val grouped = items.groupBy { item ->
                val m = runCatching { com.ceres.data.Markets.marketOf(item.secid) }.getOrNull()
                if (m == null) {
                    com.ceres.data.diag.RuntimeLog.warn(
                        "pools.migrate", "拆不出市场的 secid=${item.secid}（落 cn）",
                    )
                    MarketMode.CN
                } else {
                    m
                }
            }
            for ((m, group) in grouped) {
                val target = "$KEY_V2.${m.tag}.${kind.name.lowercase()}"
                // ④ 与目标键已有内容按 secid 合并（旧数据优先保留更早的 addedAtMs 语义：先到先得）
                val existing = runCatching { store.get(target) }.getOrNull().orEmpty()
                val merged = if (existing.isBlank()) {
                    group
                } else {
                    val old = decode(kind, existing)
                    (old + group).distinctBy { it.secid }
                }
                putOrWarn("迁移合并", target, encode(merged))
                moved += group.size
            }
        }
        putOrWarn("迁移标记", MIGRATED_KEY, "1")
        return moved
    }

    fun save(kind: PoolKind, items: List<PoolItem>) {
        val trimmed = items
            .distinctBy { it.secid }
            .sortedByDescending { maxOf(it.lastHitMs, it.addedAtMs) }
            .take(MAX)
        val store = backing()
        if (store == null) {
            memory[kind] = trimmed.toMutableList()
            return
        }
        if (putOrWarn("保存池子 ${kind.name}", kindKey(kind), encode(trimmed))) {
            memory.remove(kind)
        } else {
            // 落盘失败 → 这次的值留在内存里（界面继续显示，诊断面板有 warn），下次成功写会覆盖掉。
            memory[kind] = trimmed.toMutableList()
        }
    }

    /**
     * 加一只票（规矩 4：secid 去重，重复命中只累加次数与时刻，不产生第二条）。
     *
     * @return true = 新加进来的；false = 本来就在，只更新了命中信息
     */
    fun add(
        kind: PoolKind,
        secid: String,
        name: String,
        nowMs: Long,
        price: Double = 0.0,
        reason: String = "",
        intersect: Boolean = false,
    ): Boolean {
        if (secid.isBlank()) return false
        val items = load(kind).toMutableList()
        val idx = items.indexOfFirst { it.secid == secid }
        if (idx >= 0) {
            val old = items[idx]
            items[idx] = old.copy(
                name = name.ifBlank { old.name },
                // r8p-06：再次命中时**必须刷新 reason**。旧实现漏了这一行，于是同一只票
                // 上一轮被"超跌反弹"收进来、这一轮被"量比放大"命中，行内仍显示旧理由

                reason = reason.ifBlank { old.reason },
                lastHitMs = nowMs,
                hitCount = old.hitCount + 1,
                intersectAtMs = if (intersect) nowMs else old.intersectAtMs,
                expired = false, // 又命中了，撤销过期标记
            )
            save(kind, items)
            return false
        }
        items.add(
            PoolItem(
                secid = secid,
                name = name,
                addedAtMs = nowMs,
                priceAtAdd = price,
                reason = reason,
                lastHitMs = nowMs,
                hitCount = 1,
                intersectAtMs = if (intersect) nowMs else 0L,
            )
        )
        save(kind, items)
        return true
    }

    /**
     * 给某只票打「交集」标记（资金判据与形态判据**这一次同时成立**）。
     *
     * 谁调用：池子页每次重算时，如果 `PoolRank` 同时给出「资金有正分」与「形态≥站上 MA20」，
     * 就补一个时刻。标记只累加不撤销——它记的是"曾经有过交集"这个事实（`intersectAtMs`）。
     */
    fun markIntersect(kind: PoolKind, secid: String, nowMs: Long) {
        val items = load(kind)
        val idx = items.indexOfFirst { it.secid == secid }
        if (idx < 0) return
        val old = items[idx]
        if (nowMs <= old.intersectAtMs) return
        save(kind, items.toMutableList().also { it[idx] = old.copy(intersectAtMs = nowMs) })
    }

    fun remove(kind: PoolKind, secid: String) {
        save(kind, load(kind).filterNot { it.secid == secid })
    }

    /**
     * 把超过 [EXPIRE_DAYS] 个**交易日**没再命中的标 `EXPIRED`（不删，规矩 5）。
     *
     * 为什么按交易日算而不是自然日：周末与节假日不开盘，"3 个自然日"会在**周日晚**就把周五的票
     * 判过期，而周一 09:25 的复核根本等不到它。交易日序由 [MarketClock.isTradeDay] 推（唯一时间源）。
     *
     * @return 本次真正标成过期的条数（第二次调用返回 0 = 幂等）
     */
    fun expireStale(kind: PoolKind, nowMs: Long): Int {
        var changed = 0
        val items = load(kind).map { it ->
            val anchor = maxOf(it.lastHitMs, it.addedAtMs)
            if (!it.expired && PoolClock.tradeDaysBetween(anchor, nowMs) >= EXPIRE_DAYS) {
                changed++
                it.copy(expired = true)
            } else it
        }
        if (changed > 0) save(kind, items)
        return changed
    }

    /**
     * 把 [PoolReview] 的结论写成标记（**只改标记、不删票**，与 [expireStale] 同一规矩）。
     *
     * 为什么单独一个方法：判定是纯函数（[PoolReview.reviewNext]，可单测、无时钟依赖），
     * 落盘是副作用，两件事分开才不会为了测一条规则去碰存储。
     *
     * @return 真正发生变化的条数（重复调用第二次返回 0 = 幂等）
     */
    fun applyReviews(kind: PoolKind, reviews: List<PoolReviewResult>, nowMs: Long): Int {
        if (reviews.isEmpty()) return 0
        val byId = reviews.associateBy { it.secid }
        var changed = 0
        val items = load(kind).map { it ->
            val r = byId[it.secid] ?: return@map it
            // 已过期的不覆盖：过期是"3 个交易日没再命中"的结论，复核只是开盘一瞬的事实，不能改写它
            if (it.expired) return@map it
            if (it.reviewState == r.state.name) return@map it
            changed++
            it.copy(reviewState = r.state.name, reviewedAtMs = nowMs)
        }
        if (changed > 0) save(kind, items)
        return changed
    }


    fun settleNext(nowMs: Long, today: String): Int {
        if (lastSettle(today)) return 0
        val watch = load(PoolKind.WATCH).filterNot { it.expired }
        if (watch.isEmpty()) {
            markSettled(today)
            return 0
        }
        val next = load(PoolKind.NEXT).toMutableList()
        watch.forEach { w ->
            val idx = next.indexOfFirst { it.secid == w.secid }
            val reason = buildString {
                append("收盘结转")
                if (w.hasIntersect) append(" · 含交集")
            }
            if (idx >= 0) {
                next[idx] = next[idx].copy(name = w.name, lastHitMs = nowMs, reason = reason)
            } else {
                next.add(
                    PoolItem(
                        secid = w.secid, name = w.name, addedAtMs = nowMs, priceAtAdd = w.priceAtAdd,
                        reason = reason, lastHitMs = nowMs, hitCount = 1, intersectAtMs = w.intersectAtMs,
                    )
                )
            }
        }
        save(PoolKind.NEXT, next)
        markSettled(today)
        return watch.size
    }

    /** 上一次「次日复核」跑在哪一天（`yyyy-MM-dd`）；空串 = 从未跑过。 */
    fun lastReviewDay(): String {
        val store = backing() ?: return memoryReview
        return runCatching { store.get(reviewKey()) }.getOrNull().orEmpty()
    }

    fun markReviewed(day: String) {
        val store = backing()
        if (store == null) {
            memoryReview = day
            return
        }
        putOrWarn("复核日期", reviewKey(), day)
    }

    private var memoryReview: String = ""

    fun lastSettleDay(): String {
        val store = backing() ?: return memorySettle
        return runCatching { store.get(settleKey()) }.getOrNull().orEmpty()
    }

    private var memorySettle: String = ""

    private fun lastSettle(today: String): Boolean = lastSettleDay() == today

    private fun markSettled(today: String) {
        val store = backing()
        if (store == null) {
            memorySettle = today
            return
        }
        putOrWarn("结转日期", settleKey(), today)
    }

    fun clear(kind: PoolKind) = save(kind, emptyList())

    // ------------------------------------------------------------------ 编解码

    /**
     * 结转/复核去重键也**必须按市场**：`MarketClock` 的交易日对每个市场是同一套（都按上海），
     * 但结转的池子内容不同 —— 用同一个键会让"CN 结转过了"把港股当天的结转一并标成已完成。
     */
    private fun settleKey() = "$KEY_V2.${market.tag}.settled"

    /** 复核去重键：与结转分开存，避免"结转跑过"被当成"复核跑过"。 */
    private fun reviewKey() = "$KEY_V2.${market.tag}.reviewedOn"

    /** 编解码：`internal` 是为了让探针能直接写"旧键"来测迁移（同模块 friend-paths）。 */
    internal fun encode(items: List<PoolItem>): String = items.joinToString("\n") { i ->
        listOf(
            i.secid.esc(),
            i.name.esc(),
            i.addedAtMs.toString(),
            i.priceAtAdd.toString(),
            i.reason.esc(),
            i.lastHitMs.toString(),
            i.hitCount.toString(),
            i.intersectAtMs.toString(),
            if (i.expired) "1" else "0",
            i.reviewedAtMs.toString(),
            i.reviewState,
        ).joinToString("\u0001")
    }

    private fun decode(kind: PoolKind, raw: String): List<PoolItem> = raw.lineSequence()
        .filter { it.isNotBlank() }
        .mapNotNull { line ->
            val f = line.split('\u0001')
            if (f.size < 9) return@mapNotNull null
            PoolItem(
                secid = f[0],
                name = f[1],
                addedAtMs = f[2].toLongOrNull() ?: 0L,
                priceAtAdd = FastDouble.parse(f[3]) ?: 0.0,
                reason = f[4],
                lastHitMs = f[5].toLongOrNull() ?: 0L,
                hitCount = f[6].toIntOrNull() ?: 1,
                intersectAtMs = f[7].toLongOrNull() ?: 0L,
                expired = f[8] == "1",
                reviewedAtMs = f.getOrNull(9)?.toLongOrNull() ?: 0L,
                reviewState = f.getOrNull(10).orEmpty(),
            )
        }
        .distinctBy { it.secid }
        .take(MAX)
        .toList()

    /** 只清洗会破坏结构的字符；**不要**动 `\u0001`（那是字段分隔符，见 `AnalysisBriefs` 的同一个坑）。 */
    private fun String.esc() = replace('|', '∣').replace('\n', ' ')
}



object PoolDiag {

    /** 数据层此刻的并行档位。[degree] 是**上限**，实际并行度还受条数（<2 条不值得 fan-out）影响。 */
    data class Parallel(val enabled: Boolean, val degree: Int, val cores: Int) {
        val label: String get() = if (enabled) "开" else "关"
        val line: String get() = "并行档位：$label · 实际并行度 $degree（核数 $cores）"
    }

    fun parallel(): Parallel {
        val on = com.ceres.data.perf.ComputePipeline.enabled
        val cores = com.ceres.data.perf.Pools.cores
        return Parallel(enabled = on, degree = if (on) com.ceres.data.perf.Pools.computeLimit else 1, cores = cores)
    }
}

object PoolRank {

    // ── 五个维度的上限（[SCORE_MAX] 由它们相加算出，**不许写死 98/100**）──
    const val MAX_FUND = 40
    const val MAX_SHAPE = 30
    const val MAX_RESONANCE = 15
    const val MAX_FRESH = 10

    const val MAX_STATE = 5

    /** 理论满分（五维相加）。1.9.39 起共振维由 `resonance(...)` 真实判定，所以上限就是它。 */
    const val SCORE_MAX = MAX_FUND + MAX_SHAPE + MAX_RESONANCE + MAX_FRESH + MAX_STATE


    fun resonance(
        quote: Quote,
        flow: FlowSnapshot?,
        bars: List<Bar>?,
        intersect: Boolean,
    ): Boolean {
        if (!intersect) return false
        val net = flow?.mainNet ?: return false
        if (!net.isFinite() || net <= 0.0) return false
        val vols = bars.orEmpty().map { it.volume }.filter { it > 0.0 }
        if (vols.size < 6 || quote.volume <= 0.0) return false
        val avg5 = vols.dropLast(1).takeLast(5).average()
        if (!avg5.isFinite() || avg5 <= 0.0) return false
        return quote.volume / avg5 > 1.0
    }

    /** 三档新鲜分：满档 / 次新 / 偏旧（0 分留给"数据层判定过期"与"没有时间戳"）。 */
    const val FRESH_FULL = MAX_FRESH
    const val FRESH_MID = 6
    const val FRESH_LOW = 3

    /** 没有任何一项能算时，界面不显示 0 分而是显示「取不到行情」。 */
    fun score(
        quote: Quote?,
        flow: FlowSnapshot?,
        bars: List<Bar>?,
        intersect: Boolean,
        expired: Boolean,
        resonance: Boolean = false,
        // 不用 System.currentTimeMillis()：陈旧判定的基准只该有一处（`Freshness` / `MarketClock`），
        // 墙钟在非交易日会被当成"盘中过去了很久"，同一屏里和行情页的判旧口径会打架（R0.2）。
        nowMs: Long = com.ceres.data.clock.MarketClock.now().epochMillis,
        // 新鲜档位由数据层定（`DataTier`）：「该多新」随会话变化，UI 不许自己写 60/300/900。
        // 默认值按 `nowMs` 推，所以探针传定钟时刻时结果仍然确定。
        tier: com.ceres.data.DataTier = com.ceres.data.DataTier.of(
            com.ceres.data.perf.DayPolicy.Dataset.QUOTES,
            com.ceres.data.clock.MarketClock.sessionState(
                com.ceres.data.clock.MarketClock.at(nowMs),
            ).session,
        ),
    ): PoolScore {
        if (quote == null || quote.price <= 0.0) return PoolScore(missing = true)

        val notes = ArrayList<String>(4)
        // 资金项 0..40 = 短线档那张资金表的 40% 折算（[ShortRules.CapitalScale]）。
        // 以前这里另写一套"10/5/3/1% → 20/16/12/8"的台阶，改了那边忘了这边，
        // 同一只票在两个页面拿到不同评价（1.9.34 合并成一份刻度）。
        val fund = if (flow == null) 0 else ShortRules.CapitalScale.poolFund(
            mainPct = flow.mainPct,
            flow5m = flow.flow5m,
            buyRatio = flow.buyRatio,
            superRatio = flow.superRatio,
        )
        if (flow != null) {
            val mainPct = flow.mainPct
            if (mainPct.isFinite() && mainPct > 0.0) notes.add("主力 ${String.format(java.util.Locale.US, "%.1f", mainPct)}%")
            val f5 = flow.flow5m
            if (f5.isFinite() && f5 > 0.0) notes.add("5 分钟净流入 ${wan(f5)}")
            val buyRatio = flow.buyRatio.takeIf { it.isFinite() && it > 0.0 }
            if (buyRatio != null && buyRatio >= 1.2) notes.add("买卖比 ${String.format(java.util.Locale.US, "%.2f", buyRatio)}")
        }

        var shape = 0
        val closes = bars?.map { it.close }?.filter { it > 0.0 }.orEmpty()
        if (closes.size >= 20) {
            val ma5 = closes.takeLast(5).average()
            val ma20 = closes.takeLast(20).average()
            shape += when {
                quote.price > ma5 && ma5 > ma20 -> 10
                quote.price > ma20 -> 6
                else -> 2
            }
            if (quote.price > ma20) notes.add(if (ma5 > ma20) "站上 MA5/MA20" else "站上 MA20")

            val vols = bars.orEmpty().map { it.volume }.filter { it > 0.0 }
            if (vols.size >= 6 && quote.volume > 0.0) {
                val avg5 = vols.dropLast(1).takeLast(5).average()
                if (avg5 > 0.0) {
                    val ratio = quote.volume / avg5
                    shape += when {
                        ratio >= 1.5 -> 8
                        ratio >= 1.2 -> 6
                        ratio >= 1.0 -> 4
                        ratio >= 0.8 -> 2
                        else -> 0
                    }
                    if (ratio >= 1.2) notes.add("量比 ${String.format(java.util.Locale.US, "%.2f", ratio)}")
                }
            }

            val low20 = bars.orEmpty().takeLast(20).minOfOrNull { it.low } ?: 0.0
            if (low20 > 0.0) {
                val gap = (quote.price - low20) / low20 * 100.0
                shape += when {
                    gap <= 3.0 -> 12
                    gap <= 6.0 -> 9
                    gap <= 10.0 -> 6
                    gap <= 15.0 -> 3
                    else -> 0
                }
                if (gap <= 10.0) notes.add("距 20 日低点 ${String.format(java.util.Locale.US, "%.1f", gap)}%")
            }
        }

        val resonanceScore = if (resonance) 15 else 0
        if (resonance) notes.add("三元共振（交集 + 资金净流入 + 量比 > 1）")

        // 新鲜：看**行情快照自己的时间戳**（`Quote.quoteAt`），而不是逐笔的 lastMinute——
        // 以前这里是常数 10，等于"没数据也拿满分"，和"缺的项从 note 里消失"自相矛盾（quant 盘中审计 P2）。
        // 时间来源两级：`Quote.quoteAt`（有的腿给）→ `FlowSnapshot.lastMinute`（TDX 逐笔的当日最后一分钟，
        // 已由 tdx 验证 1500/1430 可靠）。TDX 快照本身**不给**时间字段（`quoteAt=0` 是证实过的事实，

        // `lastMinute` 是 `"1500"` 这样的 HHmm 字符串（见 FlowSnapshot 的 KDoc）。
        val flowMinute: Int = flow?.lastMinute.orEmpty().filter { it.isDigit() }.let { d ->
            if (d.length >= 4) d.substring(0, 4).toIntOrNull() ?: -1 else -1
        }
        val flowDateNoteSource: FlowSnapshot? = if (quote.quoteAt <= 0L && flowMinute >= 900) flow else null
        // 快照日期（2026-11-26 自查 A3）：`lastMinute` 只有 HHmm，隔日 09:20 若拿到昨日收盘快照，
        // 昨日净流入会被当今日算进 40 分。契约 1.9.42 起给 `FlowSnapshot.tradeDate`（取不到是空串，
        // **不许用"今天"兜底**）。这里两条判据分开写，理由也要能区分：
        //   · 空串        → 「快照没有日期」
        //   · ≠ 今天      → 「快照不是今天（2026-11-25）」
        // 只在"行情自己没时间戳、要靠逐笔补"时才用（`quote.quoteAt <= 0`）——
        // 行情自带时间戳时，它的新鲜度与逐笔快照无关。
        val today = com.ceres.data.clock.MarketClock.at(nowMs).date
        val flowDateNote: String? = when {
            quote.quoteAt > 0L -> null
            flowDateNoteSource == null -> null
            flowDateNoteSource.tradeDate.isEmpty() -> "快照没有日期，新鲜分不计"
            flowDateNoteSource.tradeDate != today -> "快照不是今天（${flowDateNoteSource.tradeDate}），新鲜分不计"
            else -> null
        }
        val ageMs: Long = when {
            quote.quoteAt > 0L -> (nowMs - quote.quoteAt).coerceAtLeast(0L)
            flowMinute >= 900 -> {
                val hh = flowMinute / 100
                val mm = flowMinute % 100
                // 2026-11-26 自查修：原来这里是 `(nowMs / 60_000) % 1440` —— 那是 **UTC** 的
                // 当日第几分钟，而 `lastMinute` 是**上海**时区的 HHmm。两者差 8 小时，
                // lag 永远落在 0..600 之外 → 一律判"没有时间戳"→ 新鲜分白送 10 分。
                // 时区只该有一个来源：`MarketClock`（它固定 Asia/Shanghai）。
                val nowMin = com.ceres.data.clock.MarketClock.at(nowMs).minutes
                val lag = nowMin - (hh * 60 + mm)
                // 跨零点或明显在未来（口径不一致）时不给分
                if (lag in 0..600) lag * 60_000L else -1L
            }
            else -> -1L
        }
        // 梯度只是"新鲜程度"的展示档，**0 分门槛必须用数据层的判据**：
        // 原来这里自己写到 900s，而 `Freshness.QUOTE_STALE_MS` 是 5 分钟 —— 同一份报价在池子里

        // 新鲜度是**数据层的结论**，UI 只拿三档：`FreshBucket.FRESH / AGING / OLD`。
        // 以前这里写死 60s/300s/900s、后来又改成自己读档位的年龄上限分档——
        // 两次都是"UI 知道多少秒算旧"，arch-check 有一条规则专门挡它（R0.2）。
        // 0 分仍然只由数据层的"明确过期"判定给，UI 不再自己形成第二套判据。
        val bucket = com.ceres.data.bucketOf(
            tier,
            quote.quoteAt.takeIf { it > 0L } ?: (nowMs - ageMs).takeIf { ageMs >= 0L } ?: 0L,
            nowMs,
        )
        // 两个来源都要认：数据层在 `Quote.stale` 上的显式标记（"盘前/收盘后的旧值"这种时间戳
        // 看不出来的情形就靠它），以及时间戳本身超龄。只看时间戳会把"标了陈旧但时间戳很新"的票
        // 当成新鲜（2026-11-25 探针抓到：传 stale=true 仍得满分）。
        val staleNow = quote.stale || com.ceres.data.Freshness.isStaleQuote(
            quote.quoteAt.takeIf { it > 0L } ?: (nowMs - ageMs), nowMs,
        )
        val fresh = when {
            // 数据层判"过期"：不给分（比三档更硬的结论）。这一条必须在"无时间戳"之前：
            // 老代码先看 ageMs<0，于是所有 stale 标记都被当成"没有时间戳"。
            staleNow -> 0
            // 逐笔快照跨天/没日期：这不是"过期与否"的问题，而是**这一份资金数据不是今天的**，
            // 给满分等于把昨天的净流入算进今天的 40 分（自查 A3）。
            flowDateNote != null -> 0
            // 没有时间戳 ≠ 不新鲜。通达信（我们的**首腿**）协议里就没有成交时刻，数据层因此
            // 显式 `quoteAt=0` 且 `stale=false`——把它按 0 分算，等于让首腿的票统统少 10 分，
            // 池子里 5/5 行都写「没有行情时间，新鲜分不计」（2026-11-25 盘中实测）。
            // 判据交给数据层：没标陈旧就算新鲜，理由如实写"该源不提供时间戳"。
            ageMs < 0L -> FRESH_FULL
            bucket == com.ceres.data.FreshBucket.FRESH -> FRESH_FULL
            bucket == com.ceres.data.FreshBucket.AGING -> FRESH_MID
            else -> FRESH_LOW
        }
        if (fresh == 0) {
            // 理由要能区分三种 0 分：数据源标了不新鲜 / 快照没有日期 / 快照不是今天。
            notes.add(flowDateNote ?: "行情已被数据源标为不新鲜，新鲜分不计")
        } else if (ageMs < 0L) {
            // **"实时"与"没有时间戳"不能写在同一句里**：没有时间戳就是无法判断新旧，
            // 说成"实时"是凭空多给了一条结论（2026-12-11 读图审计：五行副标都这么写）。
            notes.add("行情已取到，但该源不带时间戳，无法判断新旧")
        } else {
            notes.add(
                when (bucket) {
                    com.ceres.data.FreshBucket.FRESH -> "行情在当前刷新周期内"
                    com.ceres.data.FreshBucket.AGING -> "行情比一个刷新周期旧"
                    com.ceres.data.FreshBucket.OLD -> "行情明显过期"
                },
            )
        }

        // 事实原始值只有 0..3（交集 +3）与 -5（过期扣分）；按 [MAX_STATE] 折算成 0..5，扣分原样保留。
        val stateRaw = (if (intersect) 3 else 0) + (if (expired) -5 else 0)
        val state = if (stateRaw >= 0) Math.round(stateRaw * MAX_STATE / 3.0).toInt() else stateRaw
        if (intersect) notes.add("资金·形态同时命中")

        // 上限由五个维度相加得出（[SCORE_MAX]），不是"顺手写的 98/100"——
        // 写死 100 会让"88 分"看着离满分还差 12，其实只差 10；写死 98 则改一项上限就过期。
        val total = (fund + shape + resonanceScore + fresh + state).coerceIn(0, SCORE_MAX)
        // parts = **真正参与了打分的大项数**（界面写「N/5 项参与打分」，N 必须名副其实）：
        //   资金（有逐笔=1）· 形态（≥20 根 K 线=1）· 共振（传了板块联动=1）· 新鲜（fresh>0，含无时间戳按满分）· 状态（恒 1）
        // 原实现是 `3 + flow + bars`，把「共振」无条件算作参与——`resonance=false`（默认）时它压根没算分，
        // 于是 3 项就能显示成 3/5，看着像"五维里做了三项"，其实只做了两项（2026-11-25 深度自读 P1-1，
        // lead 已裁决按实算改，探针三条旧期望值同步改）。
        // r3q-10：**分子与分母必须同一套维度**。`fresh` 在 `ageMs < 0L`（该源不带时间戳）时
        // 按"无时间戳 ≠ 不新鲜"给满分（见上面那条判据），所以它**进了 total**；而
        // parts/reachable 却按 `ageMs >= 0L` 把它排除 → 分子含一维、分母不含同一维，
        // 于是出现「33 / 35 可判」这种 total 已超出可判上限的读数（形态 30 + 新鲜 10 + 状态 5 = 45 > 35）。
        // 修法：承认"按新鲜计入"（`fresh > 0` 即该维参与），分子分母同时计这一维；
        // `fresh == 0`（数据源标了不新鲜 / 快照跨天）时两边都不计 —— 仍保持对称。
        val freshCounted = fresh > 0
        val parts = 1 +
            (if (flow != null) 1 else 0) +
            (if (closes.size >= 20) 1 else 0) +
            (if (resonance) 1 else 0) +
            (if (freshCounted) 1 else 0)
        // 可判上限 = 参与维的上限之和（状态维恒参与、共振维参与才有 15 分）
        val reachable = MAX_STATE +
            (if (flow != null) MAX_FUND else 0) +
            (if (closes.size >= 20) MAX_SHAPE else 0) +
            (if (resonance) MAX_RESONANCE else 0) +
            // 同 parts：该维只在"真的给了分"时计入分母（r3q-10）
            (if (freshCounted) MAX_FRESH else 0)
        return PoolScore(
            total = total, fund = fund, shape = shape, resonance = resonanceScore,
            fresh = fresh, state = state, note = notes.joinToString(" + "), missing = false,
            parts = parts,
            reachable = reachable,
        )
    }

    /** 金额人话化：≥1 亿给「X.XX 亿」，否则给「X 万」。**固定 Locale.US**——默认 Locale 在
     * 俄语/法语等区域会把小数点写成逗号（`1,23 亿`），同屏其它数字却是点，看着像两个数据源。 */
    private fun wan(v: Double): String {
        val w = v / 10_000.0
        val loc = java.util.Locale.US
        return if (w >= 10_000) "${String.format(loc, "%.2f", w / 10_000.0)} 亿"
        else "${String.format(loc, "%.0f", w)} 万"
    }
}


enum class ReviewState(val label: String) {
    /** 开盘正常：没跳空破位，昨天的理由仍然成立。 */
    OPEN_OK("开盘正常"),

    /** 跳空低开或跌破入池价：昨日的理由今天不成立，需要重看。 */
    GAP_DOWN("低开破位"),

    /** 拿不到当时的报价（未开盘 / 停牌 / 快照不新鲜）：**不下结论**，下次再看。 */
    NO_QUOTE("无行情"),

    /** 3 个交易日没再命中（[PoolStore.EXPIRE_DAYS]），复核不改写这个结论。 */
    EXPIRED("已过期"),
}

/** 一只票的复核结果（纯事实 + 人话理由）。 */
data class PoolReviewResult(
    val secid: String,
    val state: ReviewState,
    /** 今开较昨收的百分比（拿不到 = null，不补 0）。 */
    val gapPct: Double? = null,
    /** 现价较入池价的百分比（拿不到 = null）。 */
    val vsAddPct: Double? = null,
    val reason: String = "",
)

object PoolReview {

    /** 低开阈值（%，正数表示"跌这么多"）。见 [ReviewState] 的 KDoc。 */
    const val GAP_DOWN_PCT = 2.0

    /** 相对入池价的跌破阈值（%）。出处 `ShortRules.PULLBACK_TIERS` 第三档。 */
    const val BELOW_ADD_PCT = 3.0


    const val REVIEW_FROM_MINUTE = 565

    /** 时钟未知时传这个值：不做"是否已到 09:25"的判断，只看行情本身。 */
    const val NO_MINUTE = -1

    fun judge(item: PoolItem, quote: Quote?, nowMs: Long, minuteOfDay: Int = NO_MINUTE): PoolReviewResult {
        if (item.expired) {
            return PoolReviewResult(item.secid, ReviewState.EXPIRED, reason = "已过期（${PoolStore.EXPIRE_DAYS} 个交易日没再命中）")
        }
        val day = com.ceres.data.screen.SnapshotBank.sessionKeyFor(nowMs)
        val status = com.ceres.data.status.SecurityStatusStore.lookup(item.secid, day)
        if (status?.blocksTrading == true) {
            return PoolReviewResult(item.secid, ReviewState.NO_QUOTE, reason = "${status.label}，本轮不下结论")
        }
        if (quote == null || quote.price <= 0.0 || quote.open <= 0.0 || quote.prevClose <= 0.0 || quote.stale) {
            val why = when {
                quote == null -> "取不到报价"
                quote.stale -> "报价是缓存快照（数据源标为不新鲜）"
                quote.price <= 0.0 -> "无有效价格"
                else -> "还没有今开价"
            }
            return PoolReviewResult(item.secid, ReviewState.NO_QUOTE, reason = "$why，本轮不下结论")
        }
        if (quote.secid != item.secid || !com.ceres.data.screen.LocalScreen.accepts(quote, day = day)) {
            return PoolReviewResult(item.secid, ReviewState.NO_QUOTE, reason = "未取得可用于复核的报价，本轮不下结论")
        }
        if (minuteOfDay in 0 until REVIEW_FROM_MINUTE) {
            return PoolReviewResult(item.secid, ReviewState.NO_QUOTE, reason = "还没到 09:25 复核时间（集合竞价未出开盘价）")
        }

        val gapPct = (quote.open / quote.prevClose - 1.0) * 100.0
        val vsAddPct = if (item.priceAtAdd > 0.0) (quote.price / item.priceAtAdd - 1.0) * 100.0 else null

        val brokenByGap = gapPct <= -GAP_DOWN_PCT
        val brokenByPrice = vsAddPct != null && vsAddPct <= -BELOW_ADD_PCT
        if (brokenByGap || brokenByPrice) {
            val reason = buildString {
                if (brokenByGap) append("今开较昨收 ${pct(gapPct)}（低开超 ${fmtPct(GAP_DOWN_PCT)}）")
                if (brokenByPrice) {
                    if (isNotEmpty()) append("；")
                    append("现价较入池价 ${pct(vsAddPct!!)}（跌破超 ${fmtPct(BELOW_ADD_PCT)}）")
                }
            }
            return PoolReviewResult(item.secid, ReviewState.GAP_DOWN, gapPct, vsAddPct, reason)
        }
        val reason = buildString {
            append("今开较昨收 ${pct(gapPct)}")
            if (vsAddPct != null) append("，现价较入池价 ${pct(vsAddPct)}")
        }
        return PoolReviewResult(item.secid, ReviewState.OPEN_OK, gapPct, vsAddPct, reason)
    }

    /**
     * 次日复核（纯函数）：给明日池里每只票一条结论。**不删票、不落盘**，落盘走 [PoolStore.applyReviews]。
     *
     * @param quotes 本次拿到的行情（key = secid）；缺的票给出 [ReviewState.NO_QUOTE]，不当成 0 分或"正常"
     * @param minuteOfDay 当天第几分钟（`MarketClock` 给的），未知传 [NO_MINUTE]
     */
    fun reviewNext(
        items: List<PoolItem>,
        quotes: Map<String, Quote>,
        nowMs: Long,
        minuteOfDay: Int = NO_MINUTE,
    ): List<PoolReviewResult> = items.map { judge(it, quotes[it.secid], nowMs, minuteOfDay) }

    private fun pct(v: Double): String = String.format(java.util.Locale.US, "%+.2f%%", v)

    private fun fmtPct(v: Double): String = String.format(java.util.Locale.US, "%.1f%%", v)
}


// ---------------------------------------------------------------------------- 交易日序

/**
 * 池子用到的"交易日序"算术（**唯一出处**，全部走 [MarketClock]，不自己编日历）。
 *
 * 为什么单独一个 object：`expireStale` 要数"过了几个交易日"、`settleNext` 要知道
 * "上一个已收盘的交易日是哪天"、复核要知道"今天是否已过 09:25"，三处若各写一遍 `Calendar`，
 * 周末/节假日/时区会各错各的。
 */
object PoolClock {

    private const val MAX_SCAN_DAYS = 400

    /** 两个时刻之间经过的**交易日**数（不含起点当日，含终点当日）。同一天内返回 0。 */
    fun tradeDaysBetween(fromMs: Long, toMs: Long): Int {
        if (toMs <= fromMs) return 0
        // 按**日期**比，不按时刻比：`+3 天` 落在当天 10:00，而行走锚点在正午，
        // 直接用时刻比较会把第 3 天整个漏掉（探针里就是这么抓到 2 而不是 3 的）。
        val from = MarketClock.at(fromMs).date
        val to = MarketClock.at(toMs).date
        if (from == to) return 0
        val cal = Calendar.getInstance(MarketClock.ZONE).apply { timeInMillis = fromMs }
        cal.set(Calendar.HOUR_OF_DAY, 12) // 正午锚点：避开日界抖动（上海无 DST，仍按规矩来）
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        var count = 0
        var guard = 0
        while (guard++ < MAX_SCAN_DAYS) {
            cal.add(Calendar.DAY_OF_MONTH, 1)
            val d = MarketClock.at(cal.timeInMillis)
            if (d.date > to) break
            if (d.date > from && d.isTradeDay) count++
        }
        return count
    }

    /**
     * 「最近一个**已收盘**的交易日」：今天既是交易日又过了 15:00 就是今天，否则往前找。
     *
     * 用在结转上：键必须是"已收盘的那一天"，否则早盘打开 App 会把今天当成"该结转了"。
     */
    fun lastClosedTradeDay(now: MarketClock.ClockNow): String {
        if (now.isTradeDay && now.minutes >= MarketClock.CLOSE) return now.date
        val cal = Calendar.getInstance(MarketClock.ZONE).apply { timeInMillis = now.epochMillis }
        cal.set(Calendar.HOUR_OF_DAY, 12)
        repeat(45) {
            cal.add(Calendar.DAY_OF_MONTH, -1)
            val c = MarketClock.at(cal.timeInMillis)
            if (c.isTradeDay) return c.date
        }
        return now.date
    }

    /** 今天是否已过复核时刻（09:25，[PoolReview.REVIEW_FROM_MINUTE]）。 */
    fun reviewWindowOpen(now: MarketClock.ClockNow): Boolean =
        now.isTradeDay && now.minutes >= PoolReview.REVIEW_FROM_MINUTE
}

// ---------------------------------------------------------------------------- 生产路径入口

/**
 * 池子的**日常维护**：过期标记 → 收盘结转 → 次日复核。三条以前都只在探针里被调用过
 * （`expireStale` / `PoolReview.reviewNext` 全仓零调用点），页面上永远等不到它们的效果。
 *
 * 调用者只有一个：`App.kt` 的 `CeresRoot`，在 `LaunchedEffect` 里每 60 秒跑一次
 * （分钟级足够，全部是本地存储 + 一次可选行情请求）。去重靠两个落盘键
 * （`quant.pools.v1.settled` / `.reviewedOn`），所以重复调用安全。
 */
object PoolMaintenance {

    /** 这一轮需要做什么（纯读，不改任何状态）。 */
    data class Plan(
        /** 需要结转到哪一天（`yyyy-MM-dd`）；null = 不用结转。 */
        val settleTo: String? = null,
        val reviewNeeded: Boolean = false,
        /** 复核要用的 secid（空 = 不用取行情）。 */
        val reviewSecids: List<String> = emptyList(),
    )

    fun plan(now: MarketClock.ClockNow = MarketClock.now()): Plan {
        if (!now.isTradeDay) return Plan()
        val closedDay = PoolClock.lastClosedTradeDay(now)
        val settleTo = if (PoolStore.lastSettleDay() != closedDay) closedDay else null
        val nextPool = PoolStore.load(PoolKind.NEXT).filterNot { it.expired }
        val reviewNeeded = PoolClock.reviewWindowOpen(now) &&
            PoolStore.lastReviewDay() != now.date &&
            nextPool.isNotEmpty()
        return Plan(
            settleTo = settleTo,
            reviewNeeded = reviewNeeded,
            reviewSecids = if (reviewNeeded) nextPool.map { it.secid } else emptyList(),
        )
    }

    /**
     * 跑一轮维护，返回一句人话摘要（探针与日志用）。
     *
     * @param quotes 供复核用的行情；为空只表示"这轮拿不到行情"，此时**不**记复核日，
     *   下一分钟还会再试——不能因为一次网络失败就把今天标成"已复核"。
     */
    fun apply(now: MarketClock.ClockNow = MarketClock.now(), quotes: Map<String, Quote> = emptyMap()): String {
        if (!now.isTradeDay) return "非交易日 · 不做维护"
        val p = plan(now)
        val expired = PoolStore.expireStale(PoolKind.WATCH, now.epochMillis) +
            PoolStore.expireStale(PoolKind.NEXT, now.epochMillis)
        val settled = p.settleTo?.let { PoolStore.settleNext(now.epochMillis, it) } ?: 0
        var reviewed = 0
        if (p.reviewNeeded && quotes.isNotEmpty()) {
            val results = PoolReview.reviewNext(
                items = PoolStore.load(PoolKind.NEXT),
                quotes = quotes,
                nowMs = now.epochMillis,
                minuteOfDay = now.minutes,
            )
            reviewed = PoolStore.applyReviews(PoolKind.NEXT, results, now.epochMillis)
            PoolStore.markReviewed(now.date)
        }
        return "过期 $expired 只 · 结转 $settled 只 · 复核 $reviewed 只"
    }
}
