package com.ceres.data.localdb

import com.ceres.data.Bar
import com.ceres.data.MarketRepository
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.clock.MarketClock
import com.ceres.data.getOrNull
import com.ceres.data.localdb.DerivedMatrix


object LocalDbIncremental {

    /** 一次检查的结论（给界面/探针用；不含猜测）。 */
    data class Plan(
        /** 最近一个交易日 `yyyy-MM-dd`（来自 `MarketClock`）。 */
        val today: String,
        /** 库里所有日线数据集里最新的那天（`yyyy-MM-dd`），空库为 ""。 */
        val libLastDay: String,
        /** 需要更新的数据集（`bars-day-*`）。 */
        val datasets: List<String>,
        /** 至少有一个数据集落后 today。 */
        val stale: Boolean,
        /** 落后几个交易日（0=不落后，1=只差最近一个交易日）。 */
        val gapDays: Int = 0,
    ) {
        fun line(): String =
            "target=$today lib=$libLastDay stale=$stale gap=$gapDays datasets=${datasets.joinToString(",")}"
    }

    /** 合成结果（不写库也算出来，方便探针先看）。 */
    data class Stats(
        val requested: Int,
        val built: Int,
        val skipped: Int,
        val packsRewritten: Int,
        val barsAdded: Int,
        val elapsedMs: Long,
    ) {
        fun line(): String =
            "请求 $requested · 合成 $built · 跳过 $skipped · 重写 $packsRewritten 包 · 新增 $barsAdded 根 · ${elapsedMs}ms"
    }

    private fun dayDatasets(db: LocalDb): List<String> =
        db.datasetIds().filter { it.startsWith("bars-day-") }

    private fun marketOf(dataset: String): Int? =
        dataset.removePrefix("bars-day-").substringBefore("-").toIntOrNull()

    /**
     * 只读检查：库里最新一天 vs **最近已定稿交易日**（不碰网络）。
     *
     * 为什么不用 `MarketClock.todayKey()`（自然日）：周六/节假日启动时库里到周五、
     * `todayKey()` 是周六 → 永远判"落后"，每开一次都白扫一趟全市场报价（105s），
     * 而且非交易日合成的 bar 全是"跳过"，什么也补不上。目标必须取
     * `BarsFreshness.expectedSettledDay()`：交易日 15:05 后算今天，其余回溯到上一交易日。
     */
    fun plan(db: LocalDb): Plan {
        val clock = MarketClock.now()
        val target = LocalDbFormat.dateOf(BarsFreshness.expectedSettledDay(clock).day)
        val ds = dayDatasets(db)
        val last = ds.mapNotNull { d -> db.codesIn(d).firstOrNull()?.let { c -> db.lastDayOf(d, c) } }
        val libLast = last.maxOrNull().orEmpty()
        val stale = libLast.isNotEmpty() && libLast < target
        val gap = if (!stale) 0 else tradingDayGap(libLast, target)
        return Plan(target, libLast, ds, stale = stale, gapDays = gap)
    }

    /** libLast（不含）→ target（含）之间隔了几个交易日；日历异常时按 99 记。 */
    private fun tradingDayGap(libLast: String, target: String): Int {
        val targetDay = LocalDbFormat.dayOf(target)
        var n = 0
        var d = targetDay
        while (n < 99 && targetDay - d < 400) {
            val text = LocalDbFormat.dateOf(d)
            if (text <= libLast) return n
            if (MarketClock.isTradeDay(text)) n++
            d--
        }
        return n
    }

    /**
     * 用批量报价给"只差最近一个交易日"的票补一根当日 bar。
     *
     * @param write false = 只算不写（探针/诊断用）
     */
    suspend fun appendLatestBar(
        db: LocalDb,
        repo: MarketRepository,
        today: String = MarketClock.todayKey(),
        write: Boolean = true,
    ): Result<Stats> {
        val t0 = System.currentTimeMillis()
        val ds = dayDatasets(db)
        if (ds.isEmpty()) return Result.Err("本地库还没有日线数据集")

        // 1) 逐票看"库里到哪天"：只挑 latest < today 的（等于今天的不用再取）
        val pending = LinkedHashMap<String, MutableList<String>>() // dataset -> codes
        var requested = 0
        for (d in ds) {
            val codes = db.codesIn(d)
            for (c in codes) {
                val last = db.lastDayOf(d, c) ?: continue
                if (last < today) {
                    pending.getOrPut(d) { ArrayList() } += c
                    requested++
                }
            }
        }
        if (pending.isEmpty()) {
            return Result.Ok(Stats(0, 0, 0, 0, 0, System.currentTimeMillis() - t0))
        }

        // 2) 批量报价。**必须带市场前缀**：库里的 `codesIn()` 给的是 6 位代码，
        // 而 `MarketRepository.quotes()` 要的 secid 是 "1.600519" 这种带市场的；
        // 直接喂 6 位会被每条腿当成"没有映射"（真实报错：
        // `no tencent mapping for 000501,…` —— 看起来像源挂了，其实是参数形状不对）。
        val secidOf = HashMap<String, String>() // secid -> 6 位代码
        val allSecids = ArrayList<String>()
        for ((d, codes) in pending) {
            for (c in codes) {
                val sid = "${marketOf(d)}.$c"
                secidOf[sid] = c
                allSecids += sid
            }
        }
        val quotes: Map<String, Quote> = buildMap {
            for (chunk in allSecids.chunked(400)) {
                val r = repo.quotes(chunk)
                (r.getOrNull() ?: emptyList()).forEach { put(it.secid, it) }
            }
        }

        // 3) 合成 bar：任何一项为 0 都当"没有成交"，跳过并记账
        val built = HashMap<String, com.ceres.data.Bar>()
        var skipped = 0
        for (sid in allSecids) {
            val code = secidOf[sid] ?: continue
            if (barOf(quotes[sid], today) == null) skipped++ else built[code] = barOf(quotes[sid], today)!!
        }

        if (!write) {
            return Result.Ok(
                Stats(requested, built.size, skipped, 0, 0, System.currentTimeMillis() - t0)
            )
        }

        // 4) 整包重写：包里其它票原样保留，只有命中的票 append 一根
        var packsRewritten = 0
        var barsAdded = 0
        for ((d, codes) in pending) {
            val mk = marketOf(d) ?: continue
            val touched = codes.filter { it in built }
            if (touched.isEmpty()) continue
            val packNos = db.codesIn(d).mapNotNull { c -> db.entryOf(d, c)?.packNo }.distinct()
            for (pn in packNos) {
                val items = db.itemsInPack(d, pn)
                if (items.none { it.code in touched }) continue
                val merged = items.map { bi ->
                    val nb = built[bi.code]
                    if (nb != null) LocalDb.BarItem(bi.code, bi.decimal, bi.bars + nb) else bi
                }
                val ok = db.writePack(d, kindOf(d), mk, pn, ADJUST_NONE, merged, raw = true)
                if (ok) {
                    packsRewritten++
                    barsAdded += touched.count { code -> items.any { it.code == code } }
                }
            }
        }

        return Result.Ok(
            Stats(
                requested = requested,
                built = built.size,
                skipped = skipped,
                packsRewritten = packsRewritten,
                barsAdded = barsAdded,
                elapsedMs = System.currentTimeMillis() - t0,
            )
        )
    }

    /**
     * 一根当日 bar，或 null（= 这只票今天没有可写的成交）。
     *
     * 判据：价格/开/高/低 必须都 > 0 且 成交量 > 0 —— 竞价前与停牌都会给出 0；
     * 写进去就等于在库里放了一根"平盘无成交"的假 K。
     */
    fun barOf(q: Quote?, day: String): com.ceres.data.Bar? {
        if (q == null) return null
        if (q.price <= 0.0 || q.open <= 0.0 || q.high <= 0.0 || q.low <= 0.0) return null
        if (q.volume <= 0.0) return null
        return com.ceres.data.Bar(
            date = day,
            open = q.open,
            close = q.price,
            high = q.high,
            low = q.low,
            volume = q.volume,
            amount = q.amount,
            volumeUnit = q.volumeUnit,
        )
    }

    /** 数据集的 K 线类型（日线 name → `LocalDbFormat.KIND_DAY` 之类）。 */
    private fun kindOf(dataset: String): Int = LocalDbFormat.KIND_BARS

    /** 不复权（raw = true 时此值只进包头元信息）。 */
    private const val ADJUST_NONE = 0

    /** 补完当日 bar 之后，把矩阵里这些行重算一遍（只动末段，不重建全库）。 */
    /**
     * **一条龙**启动自检：构造库 → plan → 补当日 bar → 刷矩阵。
     *
     * 为什么放在 data 层而不是 `:app`：本地库构造器属于 data 层（`arch-check` 的门就是这么写的），
     * 而且这条链路只做"取数 + 落库"，与 Android 无关。`:app` 里只留一个"何时调它"的决定。
     *
     * @return null 表示"不需要更"（库已经是当日/或补不到数据）
     */

    suspend fun backfillGap(
        db: LocalDb,
        repo: MarketRepository,
        target: String,
        write: Boolean = true,
        pauseMsPerCode: Long = 250L,
        /** 只补前 N 只（探针/诊断用；null = 全库）。 */
        maxCodes: Int? = null,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Result<Stats> {
        val t0 = System.currentTimeMillis()
        val ds = dayDatasets(db)
        if (ds.isEmpty()) return Result.Err("本地库还没有日线数据集")

        data class Pending(val dataset: String, val market: Int, val code: String, val last: String)

        val pending = ArrayList<Pending>()
        for (d in ds) {
            val mk = marketOf(d) ?: continue
            for (c in db.codesIn(d)) {
                val last = db.lastDayOf(d, c) ?: continue
                if (last < target) pending += Pending(d, mk, c, last)
            }
        }
        if (pending.isEmpty()) {
            return Result.Ok(Stats(0, 0, 0, 0, 0, System.currentTimeMillis() - t0))
        }
        val work = maxCodes?.let { pending.take(it.coerceAtLeast(1)) } ?: pending

        // 1) 逐只拉历史，攒"缺的那几天"（只收 (last, target] 区间，绝不重复写已有的日子）
        val adds = HashMap<String, MutableList<Bar>>() // "market.code" -> bars
        var fetched = 0
        var noData = 0
        for ((i, p) in work.withIndex()) {
            val r = runCatching { repo.bars("${p.market}.${p.code}", klt = 101, limit = 120) }.getOrNull()
            val bars = r?.getOrNull().orEmpty()
            if (bars.isEmpty()) noData++
            for (b in bars) {
                val day = b.date.take(10)
                if (day > p.last && day <= target) adds.getOrPut("${p.market}.${p.code}") { ArrayList() } += b
            }
            fetched++
            if (i % 50 == 0 || i == work.lastIndex) onProgress(i + 1, work.size)
            if (pauseMsPerCode > 0) kotlinx.coroutines.delay(pauseMsPerCode)
        }
        val updatedCodes = adds.keys.map { it.substringAfter('.') }.toSet()
        if (!write || updatedCodes.isEmpty()) {
            return Result.Ok(
                Stats(work.size, updatedCodes.size, noData, 0, adds.values.sumOf { it.size }, System.currentTimeMillis() - t0)
            )
        }

        // 2) 整包重写：每包只读一次、写一次（把同一包里所有命中的票一起补）
        var packsRewritten = 0
        var barsAdded = 0
        for (d in ds) {
            val mk = marketOf(d) ?: continue
            val codes = db.codesIn(d)
            if (codes.none { it in updatedCodes }) continue
            val packNos = codes.mapNotNull { c -> db.entryOf(d, c)?.packNo }.distinct()
            for (pn in packNos) {
                val items = db.itemsInPack(d, pn)
                if (items.none { it.code in updatedCodes }) continue
                val merged = items.map { bi ->
                    val nb = adds["$mk.${bi.code}"] ?: return@map bi
                    val known = bi.bars.map { it.date.take(10) }.toSet()
                    val fresh = nb.filter { it.date.take(10) !in known }
                    if (fresh.isEmpty()) bi else LocalDb.BarItem(bi.code, bi.decimal, (bi.bars + fresh).sortedBy { it.date })
                }
                val changed = merged.zip(items).any { (a, b) -> a !== b }
                if (!changed) continue
                val ok = db.writePack(d, kindOf(d), mk, pn, ADJUST_NONE, merged, raw = true)
                if (ok) {
                    packsRewritten++
                    barsAdded += merged.zip(items).sumOf { (a, b) -> if (a !== b) a.bars.size - b.bars.size else 0 }
                }
            }
        }

        return Result.Ok(
            Stats(
                requested = pending.size,
                built = updatedCodes.size,
                skipped = noData,
                packsRewritten = packsRewritten,
                barsAdded = barsAdded,
                elapsedMs = System.currentTimeMillis() - t0,
            )
        )
    }

    suspend fun autoUpdateAt(
        root: java.io.File,
        repo: MarketRepository,
        onInfo: (String) -> Unit = {},
    ): Stats? {
        val db = LocalDb(root)
        val p = plan(db)
        if (!p.stale) return null
        // **中间缺日不许合成**（2026-12-17）：落后 ≥2 个交易日时，只补"目标那一天"会在 K 线中间
        // 留洞，MA/涨跌幅/派生矩阵都按错序算。逐只补齐（`LocalDbBuilder` 路径）尚未接进启动流程，
        // 所以这里宁可不补并说清，也不要写出一段"看着连续、其实少几天"的数据。
        if (p.gapDays > 1) {
            // 落后 ≥2 天：走"按缺口补历史"，**静默后台**跑（逐只串行 + 间隔暂停，不抢带宽）。
            onInfo("启动增量：库落后 ${p.gapDays} 个交易日（库到 ${p.libLastDay}，目标 ${p.today}），" +
                "开始静默补齐（逐只补历史，不影响前台）")
            val st = backfillGap(db, repo, p.today, pauseMsPerCode = 250L) { done, total ->
                if (done % 500 == 0 || done == total) {
                    onInfo("静默补库 $done/$total（库到 ${p.libLastDay} → ${p.today}）")
                }
            }.getOrNull() ?: return null
            onInfo("静默补库完成：${st.line()}")
            if (st.barsAdded > 0) refreshMatrix(db, p.today, null)
            return st
        }
        val st = appendLatestBar(db, repo, today = p.today).getOrNull() ?: return null
        onInfo("启动增量：${st.line()}（库原到 ${p.libLastDay}，目标 ${p.today}）")
        if (st.barsAdded > 0) refreshMatrix(db, p.today, null)
        return st
    }

    /** @param codes null = 全市场（`DerivedMatrix.refresh` 的语义就是这样，别在这里擅自替成空集）。 */
    suspend fun refreshMatrix(db: LocalDb, today: String, codes: Collection<String>? = null): Int =
        DerivedMatrix.refresh(db, today, codes?.toList()).getOrNull()?.covered ?: 0
}
