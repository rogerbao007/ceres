package com.ceres.data.localdb

import com.ceres.data.Bar
import com.ceres.data.clock.MarketClock
import com.ceres.data.local.BarsGate
import com.ceres.data.diag.RuntimeLog
import kotlinx.coroutines.delay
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
) {

    @Volatile
    private var cancelled = false


    @Volatile
    private var rateNow: Double = ratePerSec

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



    /** 下一只票最早什么时候可以发（单调时钟，ms）。逐只对齐而不是按批补时间，见 [pace]。 */
    private var nextSendAtMs = 0L

    /** 取消：**每批检查一次**，当前批会跑完并落盘（保证索引与 pack 一致）。 */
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
        val startedAt = System.currentTimeMillis()
        val clock = MarketClock.now()
        val settled = BarsFreshness.expectedSettledDay(clock)
        val targets = secids.mapNotNull { parseTarget(it) }.distinctBy { it.market to it.code }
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
        // 最近 5 批的"只/毫秒"，用来外推 ETA。用滑动窗口而不是全程平均：
        // 前半程命中的票（跳过）会让全程平均严重低估剩余时间。
        val throughput = ArrayDeque<Double>()
        var lastError: String? = null
        var batchNo = 0
        var cancelledAt = -1

        appendLog("== build start ${stamp()} == target=$total years=$years period=$period adjust=$adjust " +
            "batch=$batchSize rate=${ratePerSec}/s 定稿日=${LocalDbFormat.dateOf(settled.day)}(${settled.source}) 库=${db.dir?.absolutePath ?: "未启用"}")

        for (batch in batching) {
            if (cancelled) {
                cancelledAt = done

                appendLog(
                    if (abortedReason != null) "#$batchNo ABORT at done=$done/$total reason=$abortedReason"
                    else "#$batchNo CANCELLED at done=$done/$total",
                )
                break
            }
            val batchStart = System.nanoTime()
            val items = ArrayList<LocalDb.BarItem>(batch.size)
            val batchFailures = ArrayList<Failure>()
            var batchFetched = 0

            for (t in batch) {
                if (cancelled) {
                    // 批内也早停（不再发新请求），但已拉到的会落盘：批边界的"原子"就是这一批
                    if (cancelledAt < 0) cancelledAt = done
                    break
                }
                val datasetId = datasetOf(t.market, period, LocalDbFormat.ADJUST_NONE)
                val entry = db.entryOf(datasetId, t.code)
                // 判据统一走 BarsGate（与 TDX 腿、东财腿同一套）；复权因子拿得到就优先用它。
                // 为什么要 try：因子是"锦上添花"的判据，它挂了不该让整批建库失败。
                val signal = rebaseSignal?.let { f ->
                    try {
                        f(secidOf(t))
                    } catch (t2: Throwable) {
                        if (RuntimeLog.enabled) RuntimeLog.warn("LOCALDB", "复权因子信号失败 ${secidOf(t)}：${t2.message}")
                        null
                    }
                }
                val decision = BarsGate.judge(
                    period = period,
                    lastLocalDay = entry?.lastDay ?: -1,
                    expectedSettledDay = settled.day,
                    adjust = LocalDbFormat.ADJUST_NONE,
                    clock = clock,
                    // 数据集 id 里已经带了口径（bars-day-1-qfq），所以"本地口径"必然等于请求口径；
                    // 换口径就是换数据集，不会出现拼接两种口径的情况。
                    localAdjust = LocalDbFormat.ADJUST_NONE,
                    overlapMismatchPct = signal,
                )
                val verdict = decision
                if (verdict.action == BarsFreshness.Action.UP_TO_DATE) {
                    skipped++
                    done++
                    continue
                }
                val need = if (verdict.action == BarsFreshness.Action.FULL_RELOAD) {
                    barsForYears(years).coerceAtMost(BarsFreshness.MAX_BARS_PER_REQUEST)
                } else {
                    verdict.fetchBars
                }
                val t0 = System.nanoTime()

                // 连续 [MAX_ATTEMPTS_PER_STOCK] 次失败才计入 failures 并跳过，原因带分类。
                var fresh: List<Bar>? = null
                var lastThrow: Throwable? = null
                var attempts = 0
                while (attempts < MAX_ATTEMPTS_PER_STOCK) {
                    attempts++
                    try {
                        // 逐只限速（见 [paceTo]）：撞墙降速后这里自动变慢，不需要调用方再判断
                        paceTo(System.nanoTime())
                        // 一律要原始价（`adjust = 0`）：折算由读取方按因子表做
                        val got = fetcher.fetch(secidOf(t), t.code, need, LocalDbFormat.ADJUST_NONE, period)
                        fresh = got
                        lastThrow = null
                        recoverOnSuccess()
                        break
                    } catch (e: Throwable) {
                        lastThrow = e
                        val kind = classify(e)
                        if (kind == KIND_NO_SUCH) break // 无此票重试也没用，立刻跳过
                        // 只有"源侧可能因为太频而拒绝"的类别才触发退让：
                        // 解析错（协议变了）跟速率无关，退让只会白等。
                        if (kind == KIND_PERMISSION || kind == KIND_NETWORK || kind == KIND_OTHER) {
                            throttleOnFailure(kind, e.message ?: e.javaClass.simpleName)
                        }
                        if (cancelled) break   // 退让可能已经判定"中止本轮"
                        if (attempts < MAX_ATTEMPTS_PER_STOCK) delay(RETRY_DELAY_MS)
                    }
                }
                try {
                    if (fresh == null) throw lastThrow ?: IllegalStateException("取数失败（未知原因）")
                    if (fresh.isEmpty()) {
                        // 空结果也是失败：必须同时进 batchFailures（日志行）与 failures（结果汇总），
                        // 曾经只加了前者，于是 build.log 的批行写 failed=1、结束行却写 failed=0。
                        val f = Failure(secidOf(t), "服务器返回 0 根", verdict.action, KIND_OTHER, attempts)
                        batchFailures += f
                        failures += f
                        lastError = "${secidOf(t)}: 服务器返回 0 根"
                    } else {
                        // 增量：本地已有就按日期合并（merge 顺带做复权口径自检）
                        val local = if (entry != null) db.readBars(datasetId, t.code) ?: emptyList() else emptyList()
                        val merged = BarsFreshness.merge(local, fresh, period)
                        if (merged.rebase) {
                            // 口径变了：用这次"整份"的数据覆盖（need 已经是满页），不做拼接
                            items += LocalDb.BarItem(t.code, t.decimal, fresh.sortedBy { it.date })
                            appendLog("REBASE ${secidOf(t)} overlap=${merged.overlap} maxShift=${"%.4f".format(merged.maxShift)} → 整份覆盖")
                        } else {
                            items += LocalDb.BarItem(t.code, t.decimal, merged.bars)
                        }
                        batchFetched++
                        fetched++
                    }
                } catch (t2: Throwable) {
                    // 失败必须留痕且能被列出（不许静默跳过）
                    val why = t2.message ?: t2.javaClass.simpleName
                    val kind = classify(t2)
                    val f = Failure(secidOf(t), why, verdict.action, kind, attempts)
                    batchFailures += f
                    failures += f
                    lastError = "${secidOf(t)}: [$kind] $why"
                    if (RuntimeLog.enabled) {
                        RuntimeLog.warn("LOCALDB", "建库失败 ${secidOf(t)}（$kind，试 $attempts 次）：$why")
                    }
                }
                done++
                pace(batchStart, batchFetched)
                if (RuntimeLog.enabled && (System.nanoTime() - t0) > 800_000_000L) {
                    RuntimeLog.warn("LOCALDB", "建库单只慢 ${secidOf(t)} ${(System.nanoTime() - t0) / 1_000_000}ms")
                }
            }

            // ---- 落盘：整包重写（已有票 + 本批新票）
            val written = if (items.isNotEmpty()) writeMergedBatch(items, period, LocalDbFormat.ADJUST_NONE) else 0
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
                    "bytes=$bytes ms=$batchMs failed=${batchFailures.size}" +
                    if (batchFailures.isEmpty()) "" else " [" + batchFailures.joinToString(" ") { "${it.secid}(${it.reason})" } + "]",
            )
            onProgress(Progress(done, total, bytes, etaMs, lastError, skipped, fetched, failures.toList(), cancelledAt, rateNow))
            batchNo++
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
            cancelled = cancelledAt >= 0,
            elapsedMs = System.currentTimeMillis() - startedAt,
            throttles = throttleCount,
            abortedReason = abortedReason,
            // `done` 是"已经做过决定的票"计数（跳过/写入/失败都含），所以剩下的就是真正没碰过的。
            // 中断时它可能停在批中间，这正是我们要的"从这一只接着来"。
            remaining = if (cancelledAt < 0) emptyList() else targets.drop(done).map { secidOf(it) },
        )
        appendLog(
            "== build end ${stamp()} == total=${result.total} done=${result.done} skipped=${result.skipped} " +
                "fetched=${result.fetched} bars=${result.barsWritten} bytesDelta=${result.bytesDelta} " +
                "failed=${result.failed.size} cancelled=${result.cancelled} elapsed=${result.elapsedMs}ms",
        )
        CapacityLedger.report("localdb", result.bytes)
        result
    }


    suspend fun prefetchQuiet(watchlist: List<String>): BuildResult =
        run(secids = watchlist.take(QUIET_PREFETCH_CODES), years = DEFAULT_LIGHT_YEARS)

    // ---------------------------------------------------------------- 内部

    /** 把"本批新票"和"该包里已有的票"拼起来整包重写。返回写入的根数。 */
    private suspend fun writeMergedBatch(items: List<LocalDb.BarItem>, period: Int, adjust: Int): Int {
        var written = 0
        // 按市场分组（一个数据集只能有一个市场）
        for ((market, group) in items.groupBy { marketOf(it.code, items) }) {
            val datasetId = datasetOf(market, period, adjust)
            val packNo = nextPackNo(datasetId)
            val existing = db.itemsInPack(datasetId, packNo)
            val byCode = LinkedHashMap<String, LocalDb.BarItem>()
            for (it in existing) byCode[it.code] = it
            for (it in group) byCode[it.code] = it
            val all = byCode.values.toList()
            // raw = true：包头打 FLAG_ADJ_RAW，与 TdxRepository 写回时的标记规则**完全一致**
            if (db.writePack(datasetId, kindOf(period), market, packNo, adjust, all, raw = true)) {
                written += all.sumOf { it.bars.size }
            }
        }
        return written
    }

    /** 下一个可写的包号：已有包里没满 [codesPerPack] 的优先填满，否则新开一个。 */
    private fun nextPackNo(datasetId: String): Int {
        var n = 0
        while (true) {
            val count = db.entriesInPack(datasetId, n).size
            if (count < codesPerPack) return n
            n++
        }
    }

    private fun marketOf(code: String, items: List<LocalDb.BarItem>): Int = marketCache[code] ?: 1

    private val marketCache = HashMap<String, Int>()

    /** 每包最多多少只：100 只 × 1250 根 × 26B ≈ 3.2MB，符合"单文件别太大，又别碎"。 */
    private val codesPerPack = 100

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

    /**
     * 限速：每秒最多 [ratePerSec] 只。
     *
     * 做法是"按本批已发数量反推应耗时间，不够就 sleep"，而不是计时器/信号量：
     * 请求本身耗时不均（38~200ms），用应耗时间对齐能自动吸收抖动，也不会在慢的时候额外惩罚。
     */
    private suspend fun pace(batchStart: Long, fetchedInBatch: Int) {
        if (ratePerSec <= 0) return
        // 逐只对齐：原来按"本批已发数量 / 速度 × 1000"算，实际效果是**每批先瞬间发满 12 只，
        // 然后一次性 sleep 1.5s** —— 批内瞬时就是 8~10 次连发，比标称 8/s 猛得多，
        // 这正是"撞墙"的形态（对方按瞬时连接数判定，不看你一分钟平均）。
        paceTo(System.nanoTime())
    }

    /**
     * 把**下一只票**的发送时刻对齐到当前速率。每只票之间保证 [间隔]，不再按批补时间。
     *
     * 判据：`nextSendAtMs` 是单调时钟上的绝对时刻；调用方在真正发请求前调它。
     * 速率 <= 0 表示"不限速"（只有探针会这么设）。
     */
    private suspend fun paceTo(nowNanos: Long) {
        val r = rateNow
        if (r <= 0) return
        if (ratePerSec <= 0) return
        val now = nowNanos / 1_000_000
        val wait = nextSendAtMs - now
        if (wait > 0) delay(wait)
        val gap = (1000.0 / r).toLong().coerceAtLeast(1)
        nextSendAtMs = maxOf(now + gap, nextSendAtMs + gap)
    }

    /**
     * 撞墙退让：**速率减半 + 立即停一阵**。
     *
     * 为什么"停一阵"而不是马上按新速率继续：限流桶里还有余额时，减半仍然会撞；
     * 先静默 [THROTTLE_BACKOFF_MS]，再以一半速率恢复，才是对方能接受的节奏。
     * 下限 [MIN_RATE_PER_SEC] 是"再慢就不如不建"的位置，低于它就直接中止（见 [abortedReason]）。
     */
    private suspend fun throttleOnFailure(kind: String, why: String) {
        consecThrottleFail++
        consecOkAfterThrottle = 0
        noteResult(ok = false)
        val failRate = recent.count { !it }.toDouble() / recent.size.coerceAtLeast(1)
        val r0 = rateNow
        // 失败率驱动的退让。阈值取 0.4：低于它说明"偶尔抽风"，靠重试就能过；
        // 高于它说明当前速率确实超过了对方的配额（或被短暂封了）。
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
            delay(backoff)
        } else if (failRate >= 1.0 && r0 <= MIN_RATE_PER_SEC) {
            // 已经最低速、窗口内全是失败 → 此刻这条腿不通，中止本轮（remaining 交给服务层排队）
            abortedReason = "源侧持续拒绝（$kind，连续 $consecThrottleFail 次）：$why"
            appendLog("#abort ${stamp()} $abortedReason")
            cancelled = true
        } else {
            // 偶发失败：轻停一下，不降速
            delay(THROTTLE_BRIEF_PAUSE_MS / 2)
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
        if (rateNow >= ratePerSec) {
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
        val r1 = (rateNow * 1.25).coerceAtMost(ratePerSec)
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
        marketCache[code] = market
        return Target(market, code, decimalOf(code))
    }

    private fun secidOf(t: Target): String = t.secid

    /** 抽一只票的数据。实现放 `tdx` 包（localdb 不依赖网络层）；探针可注入假实现。 */
    fun interface BarFetcher {
        suspend fun fetch(secid: String, code: String, need: Int, adjust: Int, period: Int): List<Bar>
    }

    /** 进度快照。ETA 口径见 [eta]：按最近 5 批的"只/毫秒"均值外推，0 表示还估不出来。 */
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

        val ratePerSec: Double = 0.0,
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
    )

    companion object {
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
                msg.contains("403") || msg.contains("401") || msg.contains("权限") ||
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
