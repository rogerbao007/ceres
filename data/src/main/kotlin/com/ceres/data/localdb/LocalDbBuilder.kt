package com.ceres.data.localdb

import com.ceres.data.Bar
import com.ceres.data.clock.MarketClock
import com.ceres.data.local.BarsGate
import com.ceres.data.diag.RuntimeLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import com.ceres.data.perf.CapacityLedger
import com.ceres.data.perf.Pools
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale


class LocalDbBuilder(
    private val db: LocalDb,
    private val fetcher: BarFetcher,
    /** 建库日志（一行/批）。null = 不写。 */
    private val logFile: File? = null,
    /** 限速：默认 8 只/秒。 */
    private val ratePerSec: Double = DEFAULT_RATE_PER_SEC,
    /** 一批多少只。 */
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    /**
     * 代码 → 价格小数位（A 股 2 / ETF 3 / 转债 4）。只有**写盘**要用它（价格按 10^decimal 定长存），
     * 由调用方从代码表带进来；拿不到就给 2（A 股绝大多数如此，错了只会让这只票的价格差 10 倍，
     * 所以调用方应该真的要传）。
     */
    private val decimalOf: (String) -> Int = { 2 },
    /**
     * 复权因子信号（可选）。返回 >0.5% 的值 = 判定"本地最后一根之后发生过除权，历史前复权价整体平移，
     * 必须整份重拉"；返回 null = 拿不到因子（网络/限流/不支持），此时自动退回
     * `BarsFreshness.merge` 的重叠比价启发式。接线见 `BaostockFactors.rebaseSignal`。
     */
    private val rebaseSignal: (suspend (String) -> Double?)? = null,
    /** 服务层传入已核实的短历史票，启用定稿日缺口复核；独立建库器保留原有按末日续传语义。 */
    private val checked: Set<String>? = null,
    private val clock: MarketClock.ClockNow = MarketClock.now(),
    /** 软截止：停止接收新票或新页，已完成的整票仍提交。 */
    private val stopAfter: () -> Boolean = { false },
) {

    @Volatile
    private var cancelled = false


    private val ceiling = if (fetcher is PagedBarFetcher) {
        ratePerSec.takeIf { it > 0 }?.coerceAtMost(DEFAULT_RATE_PER_SEC) ?: DEFAULT_RATE_PER_SEC
    } else ratePerSec
    @Volatile private var rateNow: Double = ceiling
    private val gate = if (fetcher is PagedBarFetcher) sharedGate else Gate()
    private class Gate { var next: Long? = null }
    private class Stopped : Exception()
    private var requests = 0
    private var pauseUntil: Long? = null

    /** 连续失败次数（只记"网络/权限"这类**源侧**失败；无此票/解析不算撞墙）。 */
    private var consecThrottleFail = 0

    /** 降速后连续成功多少次可以试探性提速。 */
    private var consecOkAfterThrottle = 0

    /** 本轮因为撞墙而降速的次数（诊断用；0 = 一次没撞）。 */
    @Volatile
    private var throttleCount = 0

    /**
     * 最近请求的成败（滑动窗口，最多 [WINDOW] 个）。
     *
     * **为什么是窗口而不是"连续失败计数"**：撞墙有两种形态 ——
     *   ①突发型（一开始就全拒）：连续计数立刻命中，这条能抓到；
     *   ②配额型（按时间窗计数的 429，均匀地拒）：连续计数**永远攒不够**
     *     （成功一次就清零），于是速率一次都不降，继续超配额打对方。
     *     探针用"每 4 只必撞一次"就复现了这个形态：连续计数恒为 1。
     *
     * 真实限流主要是 ②（服务端按窗口计数），所以判据必须是**失败率**，不是连续次数。
     */
    private val recent = ArrayDeque<Boolean>(WINDOW)


    val currentRatePerSec: Double get() = rateNow


    @Volatile
    private var abortedReason: String? = null



    /** 取消会阻止待发页和重试；已经完成的票仍提交。 */
    fun cancel() {
        cancelled = true
    }

    fun isCancelled(): Boolean = cancelled

    // ---------------------------------------------------------------- 对外：跑一次

    /**
     * 建库 / 续传。
     *
     * @param secids 目标票（`"1.600519"`；只接受 6 位数字代码的市场，港美不进程）
     * @param years 取多少年（轻档 1 年 ≈ 250 根/只；标准档 5 年 ≈ 1250 根/只）
     * @param period TDX 周期码，默认 4（日线）
     * @param adjust **已废弃、仅保留签名兼容**：建库一律取**原始价**并存进 `-raw` 数据集。
     *
     * 为什么（2026-11-27 lead 拍板）：复权与行情分离后，"构库"和"浏览"必须同一套语义。
     * 盘上存复权价时，一次除权就让整份历史失效（只能 FULL_RELOAD 重拉）；
     * 存原始价 + 独立因子表后，除权只更新几十字节因子行，K 线一根都不用动。
     * 两套语义并存迟早有人读错 —— 这正是我们踩过的"口径按腿变"同一类坑。
     * 老盘上的 `-qfq` pack 仍然可读（`readBarsEx().raw == false`），**不迁移**。
     * @param onProgress 进度回调（在 [Pools.local] 之外的调用方协程里被调，可直接上 UI）
     */
    suspend fun run(
        secids: List<String>,
        years: Int = DEFAULT_LIGHT_YEARS,
        period: Int = 4,
        adjust: Int = LocalDbFormat.ADJUST_NONE,
        onProgress: (Progress) -> Unit = {},
    ): BuildResult = withContext(Pools.local) {
        val startedAt = System.nanoTime()
        val startRequests = requests
        var fetchNs = 0L
        var mergeNs = 0L
        var writeNs = 0L
        var sliced = false
        val settled = BarsFreshness.expectedSettledDay(clock)
        val targets = secids.mapNotNull { parseTarget(it) }.distinctBy { it.market to it.code }
        val headerDays = hashMapOf<Pair<String, Int>, Int>()
        val targetDate = LocalDbFormat.dateOf(settled.day)
        val trading = hashMapOf<String, Boolean>()
        fun usable(b: Bar) = b.validRawDay(targetDate) &&
            (checked == null || trading.getOrPut(b.date) { MarketClock.isTradeDay(b.date) })
        if (targets.isEmpty()) {
            appendLog("== build skip ${stamp()} == 没有可用目标（港美/非 6 位数字代码不进程）")
            return@withContext BuildResult(0, 0, 0, 0, 0, db.usedBytes(), 0, emptyList(), false, 0)
        }
        val total = targets.size
        val batching = targets.chunked(batchSize.coerceAtLeast(1))

        var done = 0
        var skipped = 0
        var fetched = 0
        var writtenBars = 0
        var bytesAtStart = db.usedBytes()
        val failures = ArrayList<Failure>()
        val exempt = ArrayList<String>()
        val unknown = ArrayList<String>()
        fun gap(id: String, lastDay: Int?) {
            val evidence = gapEvidence(id, targetDate, lastDay)
            if (evidence == null) {
                unknown += id
                appendLog("#gap $id target=$targetDate last=$lastDay 状态待核实")
            } else {
                exempt += id
                appendLog("#exempt $id target=$targetDate last=$lastDay ${evidence.kind} " +
                    "${evidence.fromDay}..${evidence.throughDay} ${evidence.source} fetchedAt=${evidence.fetchedAtMs}")
            }
        }
        // 最近 5 批的"只/毫秒"，用来外推 ETA。用滑动窗口而不是全程平均：
        // 前半程命中的票（跳过）会让全程平均严重低估剩余时间。
        val throughput = ArrayDeque<Double>()
        var lastError: String? = null
        var batchNo = 0
        var cancelledAt = -1

        appendLog("== build start ${stamp()} == target=$total years=$years period=$period adjust=$adjust " +
            "batch=$batchSize rate=${ratePerSec}/s 定稿日=${LocalDbFormat.dateOf(settled.day)}(${settled.source}) 库=${db.dir?.absolutePath ?: "未启用"}")

        val completed = hashSetOf<String>()
        for (batch in batching) {
            if (stopAfter()) { sliced = true; break }
            if (cancelled) {
                cancelledAt = done

                appendLog(
                    if (abortedReason != null) "#$batchNo ABORT at done=$done/$total reason=$abortedReason"
                    else "#$batchNo CANCELLED at done=$done/$total",
                )
                break
            }
            val batchStart = System.nanoTime()
            val items = ArrayList<Pair<Int, LocalDb.BarItem>>(batch.size)
            val batchFailures = ArrayList<Failure>()
            var batchFetched = 0

            data class Plan(val target: Target, val dataset: String, val builtThrough: Int,
                val entry: LocalDbIndex.Entry?, val action: BarsFreshness.Action, val need: Int)
            val plans = ArrayList<Plan>()
            val processed = ArrayList<String>()
            for (t in batch) {
                ensureActive()
                if (cancelled) break
                val datasetId = datasetOf(t.market, period, LocalDbFormat.ADJUST_NONE)
                val indexed = db.entryOf(datasetId, t.code)
                val builtThrough = if (period == 4 && indexed != null) {
                    headerDays.getOrPut(datasetId to indexed.packNo) {
                        db.rawHeader(datasetId, indexed.packNo)?.let {
                            BarsFreshness.expectedSettledDay(MarketClock.at(it.builtAt * 1000L)).day
                        } ?: -1
                    }
                } else settled.day
                val entry = indexed?.takeIf { it.barCount > 0 && builtThrough >= 0 }
                val depth = barsForYears(years)
                val invalidTail = entry != null && entry.lastDay > minOf(settled.day, builtThrough)
                val verified = checked != null && entry != null && !invalidTail &&
                    "${t.secid}:${entry.crc}" in checked
                // 轻档种子裁过盘中半根，243 根并非要整库重拉。明显短于所选档位才回补头部。
                val tooShort = checked != null && entry != null && entry.barCount < depth - 5 && !verified
                // 判据统一走 BarsGate（与 TDX 腿、东财腿同一套）；复权因子拿得到就优先用它。
                // 为什么要 try：因子是"锦上添花"的判据，它挂了不该让整批建库失败。
                val signal = rebaseSignal?.let { f ->
                    try {
                        f(secidOf(t))
                    } catch (t2: Throwable) {
                        if (t2 is CancellationException) throw t2
                        if (RuntimeLog.enabled) RuntimeLog.warn("LOCALDB", "复权因子信号失败 ${secidOf(t)}：${t2.message}")
                        null
                    }
                }
                val decision = BarsGate.judge(
                    period = period,
                    lastLocalDay = when {
                        entry == null || tooShort -> -1
                        invalidTail -> minOf(builtThrough, settled.day - 1)
                        else -> entry.lastDay
                    },
                    expectedSettledDay = settled.day,
                    adjust = LocalDbFormat.ADJUST_NONE,
                    clock = clock,
                    // 数据集 id 里已经带了口径（bars-day-1-qfq），所以"本地口径"必然等于请求口径；
                    // 换口径就是换数据集，不会出现拼接两种口径的情况。
                    localAdjust = LocalDbFormat.ADJUST_NONE,
                    overlapMismatchPct = signal,
                )
                val verdict = decision
                if (verified || verdict.action == BarsFreshness.Action.UP_TO_DATE) {
                    processed += t.secid
                    skipped++
                    done++
                    continue
                }
                val need = if (verdict.action == BarsFreshness.Action.FULL_RELOAD) {
                    // 800 是单页限制，不是总根数；盘中多要一根以便去掉未定稿尾巴。
                    maxOf(depth + if (clock.isTradeDay && !settled.todayIncluded) 1 else 0,
                        if (entry == null) 0 else settled.day - entry.lastDay + BarsFreshness.SLACK_BARS)
                } else {
                    maxOf(verdict.fetchBars, settled.day - (entry?.lastDay ?: settled.day) + BarsFreshness.SLACK_BARS)
                }
                plans += Plan(t, datasetId, builtThrough, entry, verdict.action, need)
            }
            // 仅取数并行，原有单票源默认串行（不假设外部实现线程安全）。
            val fetchStart = System.nanoTime()
            val batchRequests = requests
            val results = if (plans.isEmpty()) emptyList() else if (fetcher !is PagedBarFetcher) {
                withContext(Dispatchers.IO) { plans.map { plan ->
                    if (cancelled || stopAfter()) null else fetchStock(plan.target, plan.need, period)
                } }
            } else coroutineScope {
                val slots = Semaphore(PARALLELISM)
                plans.map { plan -> async(Dispatchers.IO) {
                    slots.withPermit {
                        if (cancelled || stopAfter()) null else fetchStock(plan.target, plan.need, period)
                    }
                } }.awaitAll()
            }
            val mergeStart = System.nanoTime()
            fetchNs += mergeStart - fetchStart
            for ((index, plan) in plans.withIndex()) {
                ensureActive()
                val result = results[index] ?: continue
                val (t, datasetId, builtThrough, entry, action) = plan
                val attempts = result.attempts
                processed += t.secid
                try {
                    result.error?.let { throw it }
                    val got = result.bars
                    val fresh = if (period != 4) got else got.filter { usable(it) }
                        .distinctBy { it.date }.sortedBy { it.date }
                    // 只允许已解析的成功响应进入缺口判定；量为零或今日未定稿均不提供状态证据。
                    val review = period == 4 && checked != null && (fresh.lastOrNull()?.date ?: "") < targetDate
                    if (review) {
                        require(got.all { row ->
                            row.rawShape(clock.date) && !row.stale &&
                                trading.getOrPut(row.date) { MarketClock.isTradeDay(row.date) }
                        }) { "日线解析异常，不能确认缺口" }
                    }
                    if (fresh.isEmpty() && review) {
                        if (entry != null) {
                            require(entry.lastDay < settled.day && entry.lastDay <= builtThrough &&
                                db.readBarsEx(datasetId, t.code)?.let { it.raw && it.adjust == 0 &&
                                    it.bars.lastOrNull()?.let(::usable) == true } == true) { "本地历史异常或回补为空" }
                        }
                        gap(t.secid, entry?.lastDay)
                    } else if (fresh.isEmpty()) {
                        val f = Failure(t.secid, "服务器返回 0 根", action, KIND_OTHER, attempts)
                        batchFailures += f
                        failures += f
                        lastError = "${t.secid}: 服务器返回 0 根"
                    } else {
                        val local = if (entry == null) emptyList() else requireNotNull(db.readBarsEx(datasetId, t.code)
                            ?.takeIf { it.raw && it.adjust == 0 }?.bars) { "本地原始历史不可读，不覆盖" }
                        // 老种子可能在 11:35 生成。仅保留当时已定稿的记录，尾根由新页重新给出。
                        val base = if (period == 4) local.filter { usable(it) && LocalDbFormat.dayOf(it.date) <= builtThrough } else local
                        if (period == 4 && base.isNotEmpty()) checkInterior(base, fresh)
                        val merged = BarsFreshness.merge(base, fresh, period)
                        // 不能拿一个增量小页覆盖整段历史，也不能把有断层的两段硬拼到一起。
                        require(!merged.rebase || fresh.first().date <= base.first().date && fresh.last().date >= base.last().date &&
                            (period != 4 || fresh.mapTo(hashSetOf()) { it.date }.let { dates -> base.all { it.date in dates } })) {
                            "重叠价格冲突，保留原始历史"
                        }
                        require(base.isEmpty() || merged.overlap > 0) { "历史未覆盖本地锚点" }
                        val bars = if (merged.rebase) fresh else merged.bars
                        if (review) require(bars.last().date < targetDate) { "回补页未到本地末日" }
                        if (local.size != base.size || !sameStoredRows(base, bars, t.decimal)) {
                            items += t.market to LocalDb.BarItem(t.code, t.decimal, bars)
                        }
                        if (review) {
                            gap(t.secid, LocalDbFormat.dayOf(bars.last().date))
                        } else {
                            batchFetched++
                            fetched++
                        }
                    }
                } catch (t2: Throwable) {
                    if (t2 is CancellationException) throw t2
                    val why = t2.message ?: t2.javaClass.simpleName
                    val kind = classify(t2)
                    val f = Failure(secidOf(t), why, action, kind, attempts)
                    batchFailures += f
                    failures += f
                    lastError = "${secidOf(t)}: [$kind] $why"
                    if (RuntimeLog.enabled) {
                        RuntimeLog.warn("LOCALDB", "建库失败 ${secidOf(t)}（$kind，试 $attempts 次）：$why")
                    }
                }
                done++
            }
            completed.addAll(processed)
            if (cancelled) cancelledAt = done
            if (processed.size < batch.size && !cancelled) sliced = true
            val writeStart = System.nanoTime()
            mergeNs += writeStart - mergeStart

            // ---- 落盘：整包重写（已有票 + 本批新票）
            ensureActive()
            val written = if (items.isNotEmpty()) writeMergedBatch(items, period, LocalDbFormat.ADJUST_NONE) else 0
            val writeEnd = System.nanoTime()
            writeNs += writeEnd - writeStart
            if (written > 0) headerDays.clear()
            writtenBars += written
            val batchMs = (System.nanoTime() - batchStart) / 1_000_000
            if (batchFetched > 0) {
                throughput.addLast(batchFetched.toDouble() / batchMs.coerceAtLeast(1))
                while (throughput.size > 5) throughput.removeFirst()
            }
            val bytes = db.usedBytes()
            val etaMs = eta(throughput, total - done)
            appendLog(
                "#$batchNo codes=${batch.size} fetched=$batchFetched written=$written bars=$written " +
                    "bytes=$bytes ms=$batchMs failed=${batchFailures.size} requests=${requests - batchRequests} " +
                    "fetchMs=${(mergeStart-fetchStart)/1_000_000} mergeMs=${(writeStart-mergeStart)/1_000_000} writeMs=${(writeEnd-writeStart)/1_000_000}" +
                    if (batchFailures.isEmpty()) "" else " [" + batchFailures.joinToString(" ") { "${it.secid}(${it.reason})" } + "]",
            )
            val rateNow = fetched * 1e9 / (System.nanoTime() - startedAt).coerceAtLeast(1)
            onProgress(Progress(done, total, bytes, etaMs, lastError, skipped, fetched, failures.toList(), cancelledAt, processed, rateNow,
                exempt.toList(), unknown.toList()))
            batchNo++
            if (sliced) break
        }

        val result = BuildResult(
            total = total,
            done = done,
            skipped = skipped,
            fetched = fetched,
            barsWritten = writtenBars,
            bytes = db.usedBytes(),
            bytesDelta = db.usedBytes() - bytesAtStart,
            failed = failures.toList(),
            cancelled = cancelled || cancelledAt >= 0,
            elapsedMs = (System.nanoTime() - startedAt) / 1_000_000,
            requests = requests - startRequests, fetchMs = fetchNs / 1_000_000,
            mergeMs = mergeNs / 1_000_000, writeMs = writeNs / 1_000_000,
            throttles = throttleCount,
            abortedReason = abortedReason,
            // 并发取消会留下非连续空洞，不允许 drop(done) 冒充待办。
            remaining = targets.map { it.secid }.filterNot { it in completed },
            exempt = exempt.toList(), unknown = unknown.toList(),
        )
        appendLog(
            "== build end ${stamp()} == total=${result.total} done=${result.done} skipped=${result.skipped} " +
                "fetched=${result.fetched} bars=${result.barsWritten} bytesDelta=${result.bytesDelta} " +
                "failed=${result.failed.size} exempt=${exempt.size} unknown=${unknown.size} cancelled=${result.cancelled} elapsed=${result.elapsedMs}ms " +
                "requests=${result.requests} fetchMs=${result.fetchMs} mergeMs=${result.mergeMs} writeMs=${result.writeMs} actualRate=${result.actualRatePerSec}",
        )
        CapacityLedger.report("localdb", result.bytes)
        result
    }


    suspend fun prefetchQuiet(watchlist: List<String>): BuildResult =
        run(secids = watchlist.take(QUIET_PREFETCH_CODES), years = DEFAULT_LIGHT_YEARS)

    // ---------------------------------------------------------------- 内部

    /** 写新包 → 原子切索引 → 仅清理已无引用的旧包。中途被杀，旧索引永远仍指向完整包。 */
    private suspend fun writeMergedBatch(items: List<Pair<Int, LocalDb.BarItem>>, period: Int, adjust: Int): Int {
        for ((market, group) in items.groupBy({ it.first }, { it.second })) {
            val dataset = datasetOf(market, period, adjust)
            for (part in group.chunked(100)) {
                val old = part.mapNotNull { db.entryOf(dataset, it.code)?.packNo }.toSet()
                val pack = db.freePack(dataset)
                check(db.writePack(dataset, kindOf(period), market, pack, adjust, part, raw = true)) { "写入失败 $dataset" }
                for (n in old) db.removeUnusedPack(dataset, n)
            }
        }
        return items.sumOf { it.second.bars.size }
    }

    private fun datasetOf(market: Int, period: Int, adjust: Int): String {
        val kind = when (period) {
            4 -> "bars-day"; 5 -> "bars-week"; 6 -> "bars-month"
            else -> "bars-p$period"
        }
        // 不复权（建库的唯一口径）落 `bars-<kind>-<market>-raw`，与 `TdxRepository.rawDatasetIdOf` 逐字一致，
        // 否则"构库"写的包"浏览"读不到（踩过：数据集名差一个后缀 → 永远读空 → 每次重拉）。
        if (adjust == LocalDbFormat.ADJUST_NONE) return "$kind-$market-raw"
        val suffix = when (adjust) {
            LocalDbFormat.ADJUST_NONE -> ""
            LocalDbFormat.ADJUST_QFQ -> "-qfq"
            LocalDbFormat.ADJUST_HFQ -> "-hfq"
            else -> "-a$adjust"
        }
        return "$kind-$market$suffix"
    }

    private fun kindOf(period: Int): Int = when (period) {
        4 -> LocalDbFormat.KIND_BARS
        else -> LocalDbFormat.KIND_BARS
    }

    private fun barsForYears(years: Int): Int = (years * BARS_PER_YEAR).coerceAtLeast(1)

    private data class Reply(val attempts: Int, val bars: List<Bar> = emptyList(), val error: Throwable? = null)

    /** 按 pack 精度比较，金额以万元取整；不能因反复舍入把未更新票记成有写入进展。 */
    private fun sameStoredRows(base: List<Bar>, bars: List<Bar>, decimal: Int): Boolean {
        if (base.size != bars.size) return false
        fun price(value: Double) = LocalDbFormat.priceRaw(value, decimal)
        return base.indices.all { i ->
            val a = base[i]
            val b = bars[i]
            a === b || a.date == b.date && price(a.open) == price(b.open) && price(a.close) == price(b.close) &&
                price(a.high) == price(b.high) && price(a.low) == price(b.low) && a.volume.toInt() == b.volume.toInt() &&
                LocalDbFormat.amountWan(a.amount) == LocalDbFormat.amountWan(b.amount)
        }
    }

    /** 同一根历史内部补点必须有相邻两个原价锚点且价格一致，缺日自身绝不插值。 */
    private fun checkInterior(base: List<Bar>, fresh: List<Bar>) {
        val dates = fresh.associateBy { it.date }
        for (bar in fresh) {
            if (bar.date <= base.first().date || bar.date >= base.last().date) continue
            val pos = base.binarySearchBy(bar.date) { it.date }
            if (pos >= 0) continue
            val right = -pos - 1
            require((right - 1..right).all { i ->
                val anchor = base[i]
                val value = dates[anchor.date] ?: return@all false
                kotlin.math.abs(value.close - anchor.close) < 0.000001
            }) { "缺少一致的历史双锚点" }
        }
    }

    private suspend fun fetchStock(t: Target, need: Int, period: Int): Reply? {
        val context = currentCoroutineContext()
        val permit = { context.ensureActive(); awaitSend(context) }
        for (attempt in 1..MAX_ATTEMPTS_PER_STOCK) {
            context.ensureActive()
            if (cancelled) return null
            try {
                val got = if (fetcher is PagedBarFetcher) {
                    fetcher.fetchPages(t.secid, t.code, need, LocalDbFormat.ADJUST_NONE, period, permit)
                } else {
                    permit()
                    fetcher.fetch(t.secid, t.code, need, LocalDbFormat.ADJUST_NONE, period)
                }
                context.ensureActive()
                if (got.isNotEmpty()) synchronized(gate) { recoverOnSuccess() }
                return Reply(attempt, got)
            } catch (_: Stopped) {
                return null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                context.ensureActive()
                val kind = classify(e)
                if (kind == KIND_PERMISSION || kind == KIND_NETWORK || kind == KIND_OTHER) synchronized(gate) {
                    if (!cancelled) throttleOnFailure(kind, e.message ?: e.javaClass.simpleName)
                }
                if (cancelled || stopAfter() || kind == KIND_NO_SUCH || attempt == MAX_ATTEMPTS_PER_STOCK) return Reply(attempt, error = e)
                delay(RETRY_DELAY_MS)
            }
        }
        error("不可达")
    }

    /** TDX 为阻塞式 IO。在专属会话写帧前领取一次许可；不持闸睡眠，重读全局静默与取消。 */
    private fun awaitSend(context: kotlin.coroutines.CoroutineContext) {
        while (true) {
            val wait = synchronized(gate) {
                context.ensureActive()
                if (cancelled || stopAfter()) throw Stopped()
                val now = System.nanoTime()
                val until = maxOf(gate.next ?: now, pauseUntil ?: now)
                if (until <= now) {
                    val gap = if (rateNow > 0) kotlin.math.ceil(1e9 / rateNow).toLong() else 0L
                    gate.next = now + gap
                    requests++
                    return
                }
                until - now
            }
            Thread.sleep(((wait + 999_999L) / 1_000_000L).coerceIn(1L, 50L))
        }
    }

    /** 锁内更新共享退避水位，所有在排队的会话都会看见。 */
    private fun throttleOnFailure(kind: String, why: String) {
        consecThrottleFail++
        consecOkAfterThrottle = 0
        noteResult(ok = false)
        val failRate = recent.count { !it }.toDouble() / recent.size.coerceAtLeast(1)
        val r0 = rateNow
        // 失败率驱动；即使间歇成功也不能无限重置失败计数。
        if (failRate >= FAIL_RATE_BACKOFF && r0 > MIN_RATE_PER_SEC) {
            val r1 = (r0 * 0.7).coerceAtLeast(MIN_RATE_PER_SEC)
            rateNow = r1
            throttleCount++
            // 静默：按"当前是不是连续失败"分级 —— 突发型要停久一点（对方可能刚把我们拉黑）。
            val backoff = when {
                consecThrottleFail >= THROTTLE_FAILS_TO_BACKOFF -> THROTTLE_BACKOFF_MS * minOf(consecThrottleFail, 3)
                else -> THROTTLE_BRIEF_PAUSE_MS
            }
            appendLog("#throttle ${stamp()} kind=$kind rate ${"%.1f".format(r0)}→${"%.1f".format(r1)}/s " +
                "failRate=${"%.0f".format(failRate * 100)}% 静默 ${backoff}ms why=$why")
            pauseUntil = maxOf(pauseUntil ?: Long.MIN_VALUE, System.nanoTime() + backoff * 1_000_000L)
        } else if (failRate >= 1.0 && r0 <= MIN_RATE_PER_SEC) {
            // 已经最低速、窗口内全是失败 → 此刻这条腿不通，中止本轮（remaining 交给服务层排队）
            abortedReason = "源侧持续拒绝（$kind，连续 $consecThrottleFail 次）：$why"
            appendLog("#abort ${stamp()} $abortedReason")
            cancelled = true
        } else {
            // 偶发失败：轻停一下，不降速
            pauseUntil = maxOf(pauseUntil ?: Long.MIN_VALUE, System.nanoTime() + THROTTLE_BRIEF_PAUSE_MS * 500_000L)
        }
    }

    /** 记一次请求结果进滑动窗口。 */
    private fun noteResult(ok: Boolean) {
        recent.addLast(ok)
        while (recent.size > WINDOW) recent.removeFirst()
    }

    /**
     * 恢复：降速后连续成功 [OK_BEFORE_SPEEDUP] 次，就把速率提高 25%（不超过原始上限）。
     *
     * 为什么是"试探性"提速而不是直接回满：回满会再次撞墙，形成锯齿。
     * 25% 的步子配合 [OK_BEFORE_SPEEDUP]=20，实测能在 ~1 分钟内回到 6~8/s。
     */
    private fun recoverOnSuccess() {
        consecThrottleFail = 0
        consecOkAfterThrottle++
        noteResult(ok = true)
        if (rateNow >= ceiling) {
            // 已经回到标称速率：把"数成功次数"清掉，避免回满之后还继续往里加。
            consecOkAfterThrottle = 0
            return
        }
        // 恢复判据同样是**失败率**：窗口内失败率降到 5% 以下才试探提速。
        // 这样"每 4 只撞一次"（25%）不会反复升降，而"配额解除"（失败率归零）能快速回血。
        val failRate = recent.count { !it }.toDouble() / recent.size.coerceAtLeast(1)
        if (recent.size < WINDOW_MATURE) return   // 窗口还没攒够，别急着提速
        if (failRate > FAIL_RATE_RECOVER) return
        if (consecOkAfterThrottle < OK_BEFORE_SPEEDUP) return
        consecOkAfterThrottle = 0
        val r1 = (rateNow * 1.25).coerceAtMost(ceiling)
        if (r1 > rateNow) {
            rateNow = r1
            appendLog("#recover ${stamp()} rate ${"%.1f".format(rateNow / 1.25)}→${"%.1f".format(r1)}/s failRate=${"%.0f".format(failRate * 100)}%")
        }
    }

    private fun eta(throughput: ArrayDeque<Double>, remaining: Int): Long {
        if (remaining <= 0 || throughput.isEmpty()) return 0
        val avg = throughput.average()
        if (avg <= 0) return 0
        return (remaining / avg).toLong()
    }

    private fun appendLog(line: String) {
        val f = logFile ?: return
        try {
            f.parentFile?.mkdirs()
            f.appendText(line + "\n", Charsets.UTF_8)
        } catch (t: Throwable) {
            // 日志写不了不该让建库失败，但必须留痕
            if (RuntimeLog.enabled) RuntimeLog.warn("LOCALDB", "build.log 写入失败：${t.message}")
        }
    }

    private fun stamp(): String =
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date())

    // ---------------------------------------------------------------- 数据结构

    /** 建库目标（市场 + 6 位代码 + decimal；decimal 由调用方从代码表带进来）。 */
    data class Target(val market: Int, val code: String, val decimal: Int) {
        val secid: String get() = "$market.$code"
    }

    private fun parseTarget(secid: String): Target? {
        val i = secid.indexOf('.')
        if (i <= 0) return null
        val market = secid.substring(0, i).toIntOrNull() ?: return null
        val code = secid.substring(i + 1)
        if (code.length != 6 || !code.all { it.isDigit() }) return null // 港美代码不进本地 K 线库
        if (market !in 0..2) return null
        return Target(market, code, decimalOf(code))
    }

    private fun secidOf(t: Target): String = t.secid

    /** 抽一只票的数据。实现放 `tdx` 包（localdb 不依赖网络层）；探针可注入假实现。 */
    fun interface BarFetcher {
        suspend fun fetch(secid: String, code: String, need: Int, adjust: Int, period: Int): List<Bar>
    }

    /** 可并发的分页源：每页业务请求都必须在写帧前调用 beforeSend。 */
    interface PagedBarFetcher : BarFetcher {
        override suspend fun fetch(secid: String, code: String, need: Int, adjust: Int, period: Int) =
            fetchPages(secid, code, need, adjust, period, null)
        suspend fun fetchPages(secid: String, code: String, need: Int, adjust: Int, period: Int,
            beforeSend: (() -> Unit)?): List<Bar>
    }

    /** 提交后的进度；processed 为本批已处理的准确清单，不以 done 推断前缀。 */
    data class Progress(
        val done: Int,
        val total: Int,
        val bytes: Long,
        val etaMs: Long,
        val lastError: String?,
        val skipped: Int,
        val fetched: Int,
        val failures: List<Failure>,
        val cancelledAt: Int,
        val processed: List<String> = emptyList(),
        /** 本轮实际成功取数只数 / 累计耗时，含等待与落盘，不含跳过。 */
        val ratePerSec: Double = 0.0,
        val exempt: List<String> = emptyList(),
        val unknown: List<String> = emptyList(),
    ) {
        val percent: Int get() = if (total <= 0) 0 else (done * 100 / total)
    }

    /** 一只票为什么没进库。**不许静默跳过**：这份列表会同时进 Progress 与 build.log。 */
    data class Failure(
        val secid: String,
        val reason: String,
        val action: BarsFreshness.Action,
        /** 失败分类，见 [classify]：无此票 / 网络 / 解析 / 权限 / 其它。 */
        val kind: String = KIND_OTHER,
        /** 试了几次（1 = 一次就成功/一次就放弃前的那次；这里是失败时累计的尝试次数）。 */
        val attempts: Int = 1,
    )

    data class BuildResult(
        val total: Int,
        val done: Int,
        val skipped: Int,
        val fetched: Int,
        val barsWritten: Int,
        val bytes: Long,
        val bytesDelta: Long,
        val failed: List<Failure>,
        val cancelled: Boolean,
        val elapsedMs: Long,
        /** 本轮因撞墙主动降速的次数（0 = 一次没撞）。 */
        val throttles: Int = 0,

        val abortedReason: String? = null,
        /** 中止时还没跑的 secid（非空 ⇒ 调用方应当排队重试，而不是当成"建完了"）。 */
        val remaining: List<String> = emptyList(),
        val requests: Int = 0,
        /** 分阶段墙钟时间，fetchMs 含连接、等待、重试与解析。 */
        val fetchMs: Long = 0,
        val mergeMs: Long = 0,
        val writeMs: Long = 0,
        val exempt: List<String> = emptyList(),
        val unknown: List<String> = emptyList(),
    ) {
        val actualRatePerSec: Double get() = if (elapsedMs > 0) fetched * 1000.0 / elapsedMs else 0.0
    }

    companion object {
        internal const val PARALLELISM = 3
        private val sharedGate = Gate()
        /** 单只票最多试几次。2 次是"偶发抖动"与"真挂了"的分界：再多重试只会拖慢整批。 */
        const val MAX_ATTEMPTS_PER_STOCK = 2

        /** 重试之间的等待。不给服务器施压（限速器已经在管），只是让偶发 502 有机会恢复。 */
        const val RETRY_DELAY_MS = 300L

        const val KIND_NO_SUCH = "无此票"
        const val KIND_NETWORK = "网络"
        const val KIND_PARSE = "解析"
        const val KIND_PERMISSION = "权限"
        const val KIND_OTHER = "其它"


        fun classify(t: Throwable): String {
            val msg = (t.message ?: "") + " " + t.javaClass.simpleName
            return when {
                // 顺序有讲究：先认"确定不是网络问题"的，再认网络，最后兜底
                msg.contains("无法解析 secid") || msg.contains("未知证券") ||
                    msg.contains("不存在") || msg.contains("no such") -> KIND_NO_SUCH
                msg.contains("403") || msg.contains("401") || msg.contains("429") || msg.contains("权限") ||
                    msg.contains("限流") || msg.contains("forbidden") -> KIND_PERMISSION
                msg.contains("解析") || msg.contains("越界") || msg.contains("长度不足") ||
                    msg.contains("Protocol") || msg.contains("corrupt") -> KIND_PARSE
                t is java.io.IOException || t is java.net.SocketTimeoutException ||
                    msg.contains("超时") || msg.contains("连接") || msg.contains("timeout") ||
                    msg.contains("reset") || msg.contains("Broken pipe") -> KIND_NETWORK
                else -> KIND_OTHER
            }
        }

        const val DEFAULT_RATE_PER_SEC = 8.0
        const val DEFAULT_BATCH_SIZE = 100


        const val MIN_RATE_PER_SEC = 1.0

        /** 连续多少次源侧失败算"撞墙"。1 次不算（偶发 502 太常见）。 */
        const val THROTTLE_FAILS_TO_BACKOFF = 3

        /** 撞墙后静默时长（连续失败时随次数放大）。 */
        const val THROTTLE_BACKOFF_MS = 5_000L

        /** 单次失败（还没到连续）时的短暂停顿：表态要快，但不能把整轮建库拖成龟速。 */
        const val THROTTLE_BRIEF_PAUSE_MS = 800L

        /** 降速后连续成功多少次提速一档（配合失败率判据，不再单靠计数）。 */
        const val OK_BEFORE_SPEEDUP = 20

        /** 滑动窗口大小（最近多少次请求）。20 次 ≈ 2~20 秒的历史，够看出配额形态。 */
        const val WINDOW = 20

        /** 窗口攒到多少条才允许提速判定：太小会把"刚好没失败"误当成配额解除。 */
        const val WINDOW_MATURE = 10

        /**
         * 窗口内失败率达到这个比例就退让。
         *
         * 0.15 的依据：正常链路抽风（偶发 502/超时）实测在 1~3%；
         * 超过 15% 已经是"每 6 只就有 1 只被拒"，几乎只可能是我方超了配额。
         * 用 0.4 太宽松 —— 实测 24% 的 429 被当成"偶发"，速率一次都不降（探针抓出来的）。
         */
        const val FAIL_RATE_BACKOFF = 0.15

        /** 窗口内失败率低于这个比例才允许提速。 */
        const val FAIL_RATE_RECOVER = 0.05


        const val DEFAULT_LIGHT_YEARS = 1

        /** 标准档 5 年（设置页可选）。 */
        const val STANDARD_YEARS = 5

        /** 一年约 244 个交易日（A 股 2025 年 242 天、2024 年 242 天，取 244 留余量）。 */
        const val BARS_PER_YEAR = 244

        /** 首装静默预取的只数（自选前 20 只 + 1 年）。 */
        const val QUIET_PREFETCH_CODES = 20
    }
}
