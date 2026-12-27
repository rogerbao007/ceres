package com.ceres.data.localdb

import com.ceres.data.Result
import com.ceres.data.local.BarsGate
import com.ceres.data.clock.MarketClock
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.tdx.TdxBarFetcher
import com.ceres.data.tdx.TdxClient
import com.ceres.data.tdx.TdxKind
import com.ceres.data.tdx.TdxRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * 本地库现状。**全部是真数**：读不到时 [reason] 非空、[codes] = 0，调用方要写「尚未建立」而不是 0。
 *
 * 这个类型住在数据层（不是 UI）：它是 [LocalDbService.stats] 的返回值，UI 只读不造。
 */
data class LocalDbStats(
    /** 数据集 id，`bars-day-1` 这种；null = 库里还没有数据集。 */
    val dataset: String? = null,
    val codes: Int = 0,
    val bytes: Long = 0L,
    /** 库里最新的一根 K 线日期（yyyy-MM-dd）。 */
    val lastDay: String? = null,
    /** 索引里记的建库时间（epoch ms），null = 不知道。 */
    val builtAtMs: Long? = null,
    /** 读不到的原因（库还没建 / 目录不可写 / 索引坏了）。 */
    val reason: String? = null,
) {
    val built: Boolean get() = codes > 0
}

/**
 * 读索引得到「已建库 X 只 · Y MB」。同步、纯读，首帧就能算。
 *
 * 只数**汇总数据集**（条目最多的那个）：一个库里可能有 5 年档和 1 年档两份并存的残留，
 * 把两份相加会给出「11240 只」这种不可能的数字。
 */
fun readLocalDbStats(db: LocalDb?): LocalDbStats {
    if (db == null) return LocalDbStats(reason = "未启用本地库")
    return try {
        val ids = db.datasetIds()
        if (ids.isEmpty()) return LocalDbStats(reason = "尚未建立")
        // 日线数据集是**按市场拆的**（`bars-day-0-raw` 深 / `1-raw` 沪 / `2-raw` 北），
        // 不是按档位拆的。旧实现"只取条目最多的那个数据集"，于是设置页把 5221 只显示成

        // 现在对 `bars-day-*` 一律**跨市场求和**；非日线数据集（财务快照等）仍取最大的那份，
        // 避免"1 年档 + 5 年档"并存时被加出 11240 只这种不可能的数字。
        var barsCodes = 0
        var barsLast = 0
        var barsBytes = 0L
        var best: LocalDbStats? = null
        for (id in ids) {
            val dsDir = db.datasetDir(id) ?: continue
            val idx = LocalDbIndex.load(File(dsDir, "index.bin"), id) ?: continue
            if (idx.entries.isEmpty()) continue
            val last = idx.lastDayOverall().takeIf { it > 0 }?.let { LocalDbFormat.dateOf(it).ifEmpty { null } }
            val cand = LocalDbStats(
                dataset = id,
                codes = idx.entries.size,
                bytes = db.usedBytes(),
                lastDay = last,
                builtAtMs = null,
            )
            if (id.startsWith("bars-day")) {
                barsCodes += cand.codes
                barsBytes += cand.bytes
                val l = last?.let { LocalDbFormat.dayOf(it) } ?: 0
                if (l > barsLast) barsLast = l
            }
            if (best == null || cand.codes > best.codes) best = cand
        }
        val pick = best ?: return LocalDbStats(reason = "尚未建立")
        if (barsCodes > 0) {
            // dataset 写"本地日线"，UI 只把它当标签；只数与"最新一根"是所有市场的合计
            LocalDbStats(
                dataset = "bars-day-all-raw",
                codes = barsCodes,
                bytes = pick.bytes,
                lastDay = barsLast.takeIf { it > 0 }?.let { LocalDbFormat.dateOf(it).ifEmpty { null } },
                builtAtMs = pick.builtAtMs,
            )
        } else pick
    } catch (t: Throwable) {
        LocalDbStats(reason = "读索引失败：${t.message ?: t::class.simpleName}")
    }
}

/**
 * 「建库能力」的唯一组装点：TDX 客户端 + 代码表 + [LocalDbBuilder] 在**数据层**拼好。
 *
 * ## 为什么要有这个类（P0-3）
 *
 * 之前这套参数（超时 3000ms、代码表缓存目录、限速 8 只/秒、100 只/批、decimal 从代码表带）
 * 同时存在于三处：设置页的 `HeadlessLocalDbHost`、`tools/smoke/.../BuildDbProbe.kt`、以及宿主
 * `installLocalDb` 的注释里。后果是 UI 侧必须 `import com.ceres.data.tdx.TdxClient` ——
 * 依赖方向反了（`./tools/arch-check.sh` 的「ui 不许自己建数据客户端」就是拦这个）。
 *
 * 现在 UI 只认 [start]/[cancel]/[stats]/[isRunning]，**不知道也不该知道** TDX 有哪些参数；
 * 换实现（比如以后加 baostock 建库）只动这个文件。
 *
 * ## 线程与生命周期
 *
 * 自己持有一个 [scope]（`SupervisorJob + Dispatchers.Default`），**不绑调用方的 composition** ——
 * 所以离开设置页再回来，任务照跑，进度接着报。[LocalDbBuilder.run] 内部已经 `withContext(Pools.local)`
 * 做解析与落盘，这里只负责"装配 + 等它跑完"。
 *
 * 真机可验证的语义：`cancel()` 是"当前批次跑完并落盘后停"（数据侧语义），不是硬中断。
 */
class LocalDbService(
    /** 库根目录。null = 没有可写目录（此时 [unavailableReason] 非空，[start] 不发请求）。 */
    private val root: File?,
    /** TDX 单次请求超时（毫秒）。 */
    private val timeoutMs: Int = 3000,
    /** 建库限速：只/秒。8/s 是实测不会把共享服务器打出连接上限的速度。 */
    private val ratePerSec: Double = LocalDbBuilder.DEFAULT_RATE_PER_SEC,
    /** 一批多少只（批成功才算进度；中途被杀最多丢当前这一批）。 */
    private val batchSize: Int = LocalDbBuilder.DEFAULT_BATCH_SIZE,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var builder: LocalDbBuilder? = null

    @Volatile
    private var job: Job? = null


    @Volatile
    private var cancelRequested = false

    /** 最近一次跑完的结果（手动取消时 `cancelled == true`）。 */
    @Volatile
    var lastResult: LocalDbBuilder.BuildResult? = null
        private set

    /** 最近一次失败的原因（代码表拉不到 / 建库中断 / 目录不可用）。null = 没有失败。 */
    @Volatile
    var lastError: String? = null
        private set

    /** 这一轮计划建多少只（首帧就有分母，不用等第一次进度回调）。0 = 还没开始过。 */
    @Volatile
    var planned: Int = 0
        private set

    /** 库根目录（诊断/日志用；调用方不该拿它去自己拼数据层）。 */
    val rootDir: File? get() = root

    /** 建库器不可用的原因（null = 可用）。比如没接存储、目录不可写。 */
    fun unavailableReason(): String? {
        val r = root ?: return "没拿到可写目录（需要宿主注入 filesDir）"
        if (!r.isDirectory && !r.mkdirs() && !r.isDirectory) return "目录建不出来：${r.path}"
        if (!r.canWrite()) return "目录不可写：${r.path}"
        return null
    }

    /** 现状（索引真数）。同步、纯读，首帧就能算。 */
    fun stats(): LocalDbStats = readLocalDbStats(root?.let { LocalDb(it) })


    fun barsFor(secids: List<String>): Map<String, LocalDb.ReadResult> {
        val r = root ?: return emptyMap()
        if (secids.isEmpty()) return emptyMap()
        val db = LocalDb(r)
        val out = HashMap<String, LocalDb.ReadResult>(secids.size)
        for (secid in secids) {
            val market = secid.substringBefore('.')
            val code = secid.substringAfter('.')
            if (market.isEmpty() || code.isEmpty()) continue
            val res = db.readBarsEx("bars-day-$market-raw", code) ?: continue
            if (res.bars.size >= 21) out[secid] = res   // 21 根是 computeRow 的下限，不够就别占位
        }
        return out
    }

    /**
     * 开始建库（已经是"全市场"语义，已经在跑时直接返回当前那个 Job，不会起第二轮）。
     *
     * @param years 建几年（1 = 轻档、5 = 标准档）
     * @param onProgress 进度回调（**在后台线程调**，调用方自己切主线程/写自身状态）
     * @return 本轮 Job（可 `join()` 等待结束；不等也不影响任务继续跑）
     */
    fun start(years: Int, onProgress: (LocalDbBuilder.Progress) -> Unit = {}): Job =
        launchBuild(secids = null, years = years, onProgress = onProgress)

    /**
     * 只建指定的几只（探针/自检用；真机设置页永远走 [start] 的全市场口径）。
     *
     * 为什么要留这个口子：`tools/smoke/.../BuildDbProbe.kt` 要断言"20 只 × 1 年 = 4880 根 / 6.3KB 每只"，
     * 全市场跑一遍既慢又不可比。装配代码（超时/限速/批大小/代码表缓存）仍然是**同一份**，
     * 只是入参 `secids` 不同 —— 保证探针测的就是真机那条路径。
     */
    fun startFor(secids: List<String>, years: Int, onProgress: (LocalDbBuilder.Progress) -> Unit = {}): Job =
        launchBuild(secids = secids, years = years, onProgress = onProgress)

    private fun launchBuild(
        secids: List<String>?,
        years: Int,
        onProgress: (LocalDbBuilder.Progress) -> Unit,
    ): Job {
        job?.takeIf { it.isActive }?.let { return it }
        val bad = unavailableReason()
        if (bad != null) {
            lastError = bad
            return scope.launch { }   // 已经结束的空 Job：调用方 join() 也不会挂住
        }
        lastError = null
        lastResult = null
        planned = 0
        cancelRequested = false
        val j = scope.launch {
            val tdx = TdxClient(timeoutMs = timeoutMs)
            try {
                // 代码表：拿 secid（建库器入参）与 decimal（写盘定长，错了价格差 10 倍）。
                // 磁盘缓存挂在库根下：同一台机器第二次只剩几十毫秒。
                val codesRepo = TdxRepository(client = tdx, codeCacheDir = root?.let { File(it, "codes") })
                val all = when (val res = codesRepo.codes()) {
                    is Result.Ok -> res.value
                    is Result.Err -> {
                        lastError = "代码表拉取失败：${res.message}"
                        return@launch
                    }
                }
                val decimals = HashMap<String, Int>(all.size)
                for (c in all) decimals[c.code] = c.decimal
                val targets = secids ?: all.filter { it.kind == TdxKind.STOCK }.map { it.secid }
                if (targets.isEmpty()) {
                    lastError = "代码表里没有 A 股标的"
                    return@launch
                }
                val b = LocalDbBuilder(
                    db = LocalDb(root!!),
                    fetcher = TdxBarFetcher(tdx, decimals = { decimals[it] ?: 2 }),
                    logFile = root.let { File(it, "build.log") },
                    ratePerSec = ratePerSec,
                    batchSize = batchSize,
                    decimalOf = { decimals[it] ?: 2 },
                )
                builder = b
                if (cancelRequested) b.cancel()
                planned = targets.size


                //
                // 建库器内部已经会"减半 + 静默 + 试探提速"；这里负责**它自愈不了的那一档**：
                // 连续失败到最低速仍然被拒时，`run()` 会带着 `abortedReason` 与 `remaining` 退出。


                //
                // 为什么退避要递增：被限流后立刻重试等于继续撞；30s→60s→120s 是"给对方喘息"的节奏。
                // 为什么每一轮都重建 builder：`LocalDbBuilder` 内部的 `rateNow` 会停在最低速，
                // 下一轮应当从原速率重新试探（否则一旦降到底就永远回不去）。
                var pending = targets
                var round = 0
                // 多轮累计（续跑轮只看得到自己那一截，界面要的是全局进度）
                var accSkip = 0
                var accFetch = 0
                var accBars = 0
                var accBytesDelta = 0L
                while (true) {
                    val builderImpl: LocalDbBuilder
                    if (round == 0) {
                        builderImpl = b
                    } else {
                        builderImpl = LocalDbBuilder(
                            db = LocalDb(root!!),
                            fetcher = TdxBarFetcher(tdx, decimals = { decimals[it] ?: 2 }),
                            logFile = root.let { File(it, "build.log") },
                            ratePerSec = ratePerSec,
                            batchSize = batchSize,
                            decimalOf = { decimals[it] ?: 2 },
                        )
                        builder = builderImpl
                        if (cancelRequested) builderImpl.cancel()
                    }
                    val r = builderImpl.run(secids = pending, years = years, onProgress = onProgress)
                    accSkip += r.skipped
                    accFetch += r.fetched
                    accBars += r.barsWritten
                    accBytesDelta += r.bytesDelta
                    // Result 是"这一轮"的数；对外报**累计口径**（续跑轮的 total 只是 remaining，
                     // 直接摆给界面会变成"总目标从 5585 掉到 300"那种看不懂的跳变）。
                    lastResult = r.copy(
                        total = targets.size,
                        skipped = accSkip,
                        fetched = accFetch,
                        barsWritten = accBars,
                        bytesDelta = accBytesDelta,
                    )
                    val rest = r.remaining
                    if (rest.isEmpty() || r.abortedReason == null || cancelRequested) break
                    if (round >= MAX_AUTO_RETRIES) {
                        lastError = r.abortedReason + "（已自动重试 $round 轮仍未通过，稍后请手动重试）"
                        break
                    }
                    round++
                    val waitMs = AUTO_RETRY_BASE_MS * (1L shl (round - 1))
                    RuntimeLog.warn(
                        "LOCALDB",
                        "撞墙中止，${waitMs / 1000}s 后自动续跑第 $round 轮（剩 ${rest.size} 只）：${r.abortedReason}",
                    )
                    delay(waitMs)
                    if (cancelRequested) break
                    pending = rest
                }
                // 建完库顺手把派生矩阵算出来（2026-12-02）。
                //
                // 为什么必须挂在这里：`DerivedMatrix.buildMatrix` 原先**只有探针调**，
                // 于是真机上量化页的派生轴（5 日涨幅 / 距 60 日高 / MA 距离 / MA20 斜率）
                // 永远拿到 `Err("还没有算过派生矩阵（先调 buildMatrix）")`，界面上翻成

                // 三条派生轴条件（strict-ultra / strict-trend / trend-observation）因此**从没生效过**。
                //
                // 只在**没有取消**且确实写进东西时算：取消的库是半截的，算出来也不可信。
                val res = lastResult
                if (res != null && !res.cancelled && res.barsWritten > 0) {
                    val t0 = System.currentTimeMillis()
                    val built = DerivedMatrix.buildMatrix(LocalDb(root!!), MarketClock.todayKey())
                    when (built) {
                        is Result.Ok -> RuntimeLog.event(
                            kind = RuntimeLog.Kind.CACHE, api = "derived-matrix",
                            detail = built.value.line(), ms = System.currentTimeMillis() - t0, ok = true,
                        )
                        is Result.Err -> RuntimeLog.warn("derived-matrix", "建库后算派生矩阵失败：${built.message}")
                    }
                }
            } catch (t: Throwable) {
                lastError = "建库中断：${t.message ?: t::class.simpleName}"
            } finally {
                builder = null
                runCatching { tdx.close() }
            }
        }
        job = j
        return j
    }

    /** 请求取消：当前批次跑完并落盘后停（数据侧语义）。没在跑时是空操作。 */
    fun cancel() {
        cancelRequested = true
        builder?.cancel()
    }


    suspend fun clear(): Result<Long> {
        val root = root ?: return Result.Err("没拿到可写目录（需要宿主注入 filesDir）")
        val running = job?.takeIf { it.isActive }
        if (running != null) {
            // 先请求停在批次边界，再等它落盘结束；等不到就如实拒绝，绝不边写边删
            cancel()
            val joined = withTimeoutOrNull(CLEAR_IDLE_TIMEOUT_MS) { running.join() }
            if (joined == null && running.isActive) {
                return Result.Err("建库还在跑（已完成 ${lastResult?.done ?: 0}/${planned} 只），先点「停止」再清")
            }
        }
        return try {
            val db = LocalDb(root)
            val freed = db.clearAll()
            // 文件删了，**内存里的矩阵还在**：不清这一层，`scan()` 会继续用旧副本答 Ok
            // （perf 审计实测：清库后 scanned 仍 5575）。缓存是进程级的，所以必须在这里显式清。
            DerivedMatrix.clearCache()
            lastResult = null
            planned = 0
            lastError = null
            RuntimeLog.event(
                kind = RuntimeLog.Kind.CACHE,
                api = "localdb-clear",
                detail = "清空本地库，释放 $freed 字节",
                ms = 0,
                ok = true,
            )
            Result.Ok(freed)
        } catch (t: Throwable) {
            // 删文件本身不抛（clearAll 逐项 runCatching），能走到这里是更基础的失败（权限/只读盘）
            RuntimeLog.warn("localdb", "清空本地库失败：${t.message ?: t::class.simpleName}")
            Result.Err("清空失败：${t.message ?: t::class.simpleName}")
        }
    }


    suspend fun ensureFactorsUpTo(
        date: String,
        secids: List<String> = emptyList(),
        needBars: Int = 60,
        repo: TdxRepository? = null,
    ): Result<Int> {
        val root = root ?: return Result.Err("没拿到可写目录（需要宿主注入 filesDir）")
        val db = LocalDb(root)
        val r = repo ?: runCatching { TdxRepository(codeCacheDir = File(root, "codes")) }.getOrElse {
            return Result.Err("没有可用的行情客户端：${it.message ?: it::class.simpleName}")
        }
        val codes = secids.ifEmpty {
            // 没指定就扫库里已有的日线数据集（"已经建过库的票"就是要维护因子的票）
            db.datasetIds().filter { it.startsWith("bars-day-") }
                .flatMap { ds -> db.entriesInPack(ds, 0).map { it.code } }
                .distinct()
        }
        if (codes.isEmpty()) return Result.Ok(0)
        var rows = 0
        var okCodes = 0
        // 失败要分开记（2026-11-28 tdx 审计 P1）：原来三类都并进一个 `failed`，于是
        // 新股上市头两天 / 次新股 / 退市整理股（服务端连 3 根都还没给）会让人看到
        // 「因子更新全部失败」——那句话的意思是"我们取不到数"，而实际是"这只票还没有数据"。

        var noData = 0      // 服务端给的 K 线不足（新股/停牌/退市整理）
        var fitFailed = 0   // 拿到了但复权拟合不收敛（不写表，退回重叠比价）
        var ioFailed = 0    // 取数直接报错（网络/源）
        for (secid in codes) {
            // 取数范围必须**盖住库里已有的历史**：因子拟合只覆盖前面那一段时，
            // 更早的 K 线会被套上"缺事件"的折算 → 价格系统性偏掉（实测 1.601318 差 1.75 元）。
            val marketOf = secid.substringBefore('.').toIntOrNull() ?: 1
            val storedBars = db.entryOf("bars-day-$marketOf-raw", secid.substringAfter('.'))?.barCount ?: 0
            val span = (storedBars + 10).coerceIn(needBars, 800)
            val rawRes = r.bars(secid, 101, span, 0)
            val qfqRes = r.bars(secid, 101, span, 1)
            if (rawRes is com.ceres.data.Result.Err || qfqRes is com.ceres.data.Result.Err) {
                val why = (rawRes as? com.ceres.data.Result.Err)?.message
                    ?: (qfqRes as? com.ceres.data.Result.Err)?.message.orEmpty()
                RuntimeLog.warn("localdb", "因子取数失败 $secid：$why")
                ioFailed++
                continue
            }
            val raw = (rawRes as com.ceres.data.Result.Ok).value
            val qfq = (qfqRes as com.ceres.data.Result.Ok).value
            // 一份都拿不到、或两份长度对不上：都算"这只票现在没有可比的数据"，不是我们的失败。
            // 注意**不写任何因子行** —— 一条探针（FactorWatermarkProbe [5]）钉着这条：
            // 拿不到数据却写了水位，等于把"没检查过"伪装成"已检查到最新"。
            if (raw.size < 3 || raw.size != qfq.size) { noData++; continue }
            val events = AdjFit.detectEvents(raw, qfq)
            val fit = AdjFit.fit(raw, qfq, events)
            if (!fit.ok) {
                RuntimeLog.warn("localdb", "复权因子拟合失败 $secid：${fit.reason}（不写表，退回重叠比价）")
                fitFailed++
                continue
            }
            val code = secid.substringAfter('.')
            // 因子表按市场分文件（0=深/1=沪/2=北），与 pack 的分文件策略一致，避免一次写入锁住三张表
            val market = secid.substringBefore('.').toIntOrNull() ?: 1
            val table = db.readFactors(market) ?: AdjFactors.Table(market)
            val checkedTo = raw.lastOrNull()?.let { BarsGate.dayOf(it.date) } ?: -1
            if (fit.events.isEmpty()) {
                // 从来没除过权的票（ETF/转债常见）也要留一行"已检查过"的哑事件：
                // **day = 已检查到的那一根**（不是 0）、k=1、b=0 —— 对任何 K 线都是恒等变换，
                // 但它让读取方拿到"**这只票**的因子可信到哪天"，而不是只能用市场级水位。
                // 2026-11-27 perf 审计：市场级 `syncedThrough` 是"任一票推进就更新"，
                // 于是一只从没检查过的票会显得很新（判据失效）；改成逐票记才如实。
                if (checkedTo > 0) { table.upsert(code, checkedTo, 1.0, 0.0); rows++ }
            } else {
                for (e in fit.events) {
                    table.upsert(code, e.day, e.k, e.b)
                    rows++
                }
            }
            // **有除权的票也必须留一行"已检查到最后一根"**（2026-11-28 tdx 审计 P0）。
            //
            // 症状（`FactorWatermarkProbe [4b]` 实测 0.000001 平安银行，2026-09-24 除权）：
            // `fit.events` 非空时原来只写真实除权事件行，于是 `lastCheckedDay(code)` 停在
            // **除权日**（2026-09-24），永远小于库里最后一根（2026-11-27）→ `factorStale` 恒为真
            // → 每次读前复权 K 线都白打 2 条补因子请求（实测「第二次 bars(120,qfq) 请求 +2」），
            // A 档「零网络」被打破。缺的正是"我已经检查到哪一根"这条**非事件**的记录。
            //
            // 为什么是恒等事件（k=1, b=0）：它不改变任何价格，只推进水位。
            // 为什么不能覆盖真实事件：最后一根恰好就是除权日时，那一行是真的 (k,b)，
            // 拿 1/0 盖掉会让**当天的**前复权价错得没有任何征兆（`events.none { it.day == checkedTo }` 拦这条）。
            //
            // 副作用（tdx 指出，记在这里）：`AdjFactors.Series.lastDay` / `hasEventAfter(day)`
            // 依赖"事件日最大值"，补了恒等行之后它们会变成"总是已更新"。全仓目前**无调用方**
            // （读路径走 `Table.lastCheckedDay(code)`），但谁哪天要用 `hasEventAfter`，必须知道它已被哑事件污染。
            if (checkedTo > 0 && fit.events.none { it.day == checkedTo }) {
                table.upsert(code, checkedTo, 1.0, 0.0)
                rows++
            }
            // 市场级水位只作"这张表最近一次对齐到哪天"的统计用途；
            // **判据不要用它**（见上），判定走 `table.lastCheckedDay(code)` 逐票水位。
            if (checkedTo > table.syncedThrough) table.syncedThrough = checkedTo
            db.writeFactors(table)
            okCodes++
        }
        RuntimeLog.event(
            kind = RuntimeLog.Kind.LOCAL,
            api = "localdb.ensureFactors",
            detail = "date=$date codes=${codes.size} ok=$okCodes noData=$noData fitFailed=$fitFailed " +
                "ioFailed=$ioFailed rows=$rows",
            ms = 0, ok = ioFailed == 0 && fitFailed == 0,
        )

        // "这只票还没有足够的 K 线"和"拟合不收敛"都是数据状态，不是失败。
        return when {
            okCodes > 0 -> Result.Ok(rows)
            ioFailed > 0 -> Result.Err("因子更新失败：$ioFailed 只取不到数据（见日志）")
            fitFailed > 0 -> Result.Err("因子更新未完成：$fitFailed 只复权拟合不通过（没写表，退回重叠比价）")
            noData > 0 -> Result.Err("暂无可算的因子：$noData 只还没有足够的 K 线（新股/停牌）")
            else -> Result.Ok(rows)
        }
    }

    fun isRunning(): Boolean = job?.isActive == true

    companion object {

        const val CLEAR_IDLE_TIMEOUT_MS = 3_000L


        const val MAX_AUTO_RETRIES = 3

        /** 第一轮自动续跑前的等待；后续每轮翻倍。 */
        const val AUTO_RETRY_BASE_MS = 30_000L

        /**
         * 宿主注入的库根目录（`filesDir/localdb`，卸载才清）。
         *
         * 为什么要在数据层留一份：**实时腿（`TdxRepository`）也必须拿到同一个根**，否则
         * 它读的是另一个（空的）库，"本地已有 120 根就不出网"这条永远是死代码——
         * 2026-11-26 tdx 实测发现的就是这个：探针 24/24 通过，但生产装配里 `localDb == null`。
         *
         * 它不是"新造的单例"：写入口仍然是宿主那条既有的 `fromContextFilesDir(root)`，
         * 这里只是把那个 root 记下来给数据层的其它装配点读，不额外持有任何服务实例。
         */
        @Volatile
        private var boundRoot: File? = null

        /** 宿主（`app/`）装配时调用；`null` = 明确不启用本地库。 */
        fun bindRoot(root: File?) {
            boundRoot = root
        }

        /**
         * 当前库根：宿主注入过就用它，否则退回 `java.io.tmpdir/ceres-localdb`
         * （桌面预览/探针），可用系统属性 `ceres.localdb.dir` 覆盖。
         * 与 `ui/.../data/LocalDbHost.kt` 的 `defaultLocalDbRoot()` 同一套办法。
         */
        fun sharedRootOrNull(): File? = boundRoot ?: runCatching {
            val override = System.getProperty("ceres.localdb.dir")
            if (!override.isNullOrBlank()) File(override)
            else File(System.getProperty("java.io.tmpdir") ?: "/tmp", "ceres-localdb")
        }.getOrNull()

        /**
         * 真机入口：`filesDir` 下的子目录（卸载才清）。宿主只提供目录，装配全在这里。
         * **顺带把 root 记进 `boundRoot`** —— 实时腿靠它拿到同一个库。
         */
        fun fromContextFilesDir(root: File?): LocalDbService {
            bindRoot(root)
            return LocalDbService(root)
        }
    }
}
