package com.ceres.ui.quant

import com.ceres.data.FlowSnapshot
import com.ceres.data.FinancialReport
import com.ceres.data.FundamentalBrief
import com.ceres.data.MarketRepository
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.ScreenFilter
import com.ceres.data.ScreenResult
import com.ceres.data.StockDetail
import com.ceres.data.Tri
import com.ceres.data.eastmoney.DividendSnapshot
import com.ceres.data.localdb.DerivedMatrix
import com.ceres.data.screen.LocalScreen
import com.ceres.data.screen.SnapshotBank
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * B1：**一页多预设共享的一次扫描句柄**。
 *
 * 生命周期严格等于一次页面扫描（`loadQuantPage` 调用的局部对象），没有进程级缓存、
 * 不跨页/跨调用复用；句柄随扫描结束被 GC。`key = statusKey + snapshotAt`，同一
 * `statusKey` 但快照时刻变了也不能复用（调用方每次新开一个句柄）。
 *
 * 共享的是**粗筛与确认材料**：`C_panel = LocalScreen.filter(panelScreen.quotes, panel, day)`
 * （panelScreen 由数据层 `screenEx(panel)` 返回，已不截断）；各 preset 仍各自做
 * `LocalScreen.filter(C_panel, effective)`、富判与打分，最终 `ScreenResult/QuantResult` 不缓存。
 * 确认材料按 secid/快照成功结果缓存：derive Row、fundamentals、financials、detail、
 * flowSnapshot 成功结果、dividend 快照；失败/预算耗尽/超时一律不写入缓存。
 */
class QuantScanContext private constructor(
    val panel: ScreenFilter,
    val panelScreen: ScreenResult,
    val statusKey: String,
    val snapshotAt: Long,
) {
    /** 面板粗筛命中集（不截断；`panelScreen.quotes` 是 `LocalScreen.filter(snap.rows, panel, day)` 的结果）。 */
    val panelRows: List<Quote> = panelScreen.quotes
    private val panelIds: Set<String> = panelRows.mapTo(HashSet(panelRows.size)) { it.secid }

    /** 同一份快照的身份：statusKey 相同、snap.at 不同也必须视为两个不同句柄。 */
    val snapshotKey: String get() = keyOf(statusKey, snapshotAt)

    private val derivedLock = Mutex()
    @Volatile private var derivedRowsCache: DerivedMatrix.RowsResult? = null

    private val fundLock = Mutex()
    private val fundCache = ConcurrentHashMap<String, FundamentalBrief>()

    private val finLocks = ConcurrentHashMap<String, Mutex>()
    private val finCache = ConcurrentHashMap<String, FinancialReport>()

    private val detailLocks = ConcurrentHashMap<String, Mutex>()
    private val detailCache = ConcurrentHashMap<String, StockDetail>()

    private val flowLocks = ConcurrentHashMap<String, Mutex>()
    private val flowCache = ConcurrentHashMap<String, FlowSnapshot>()

    private val divLock = Mutex()
    private var divReady: Boolean = false
    private var divCache: Map<String, DividendSnapshot.Brief> = emptyMap()

    /**
     * 当前 preset 在面板超集上的精确粗筛：
     * `C_preset = LocalScreen.filter(C_panel, effective, day)`。
     *
     * 前置条件由调用方分流保证：`effective.suspended == Tri.ANY`（面板只按 ANY 过滤，
     * 若 preset 要 YES，停牌票可能不在 C_panel 里，必须走独立粗筛）；任何异常直接抛出，
     * 不静默用超集/空集代替。
     */
    fun rowsFor(effective: ScreenFilter): List<Quote> {
        check(effective.suspended == Tri.ANY) {
            "B1: effective.suspended=${effective.suspended} != ANY，不能复用 C_panel，必须独立粗筛"
        }
        val rows = LocalScreen.filter(panelRows, effective, LocalScreen.liveDay())
        check(rows.all { it.secid in panelIds }) {
            "B1: C_preset 不是 C_panel 的子集（${rows.size} 行中有不在面板命中集的票）"
        }
        return rows
    }

    /** B1：派生矩阵按面板超集读一次，成功结果在句柄内共享；失败不缓存（下次 preset 可重试）。 */
    suspend fun derivedRows(repo: MarketRepository): Result<DerivedMatrix.RowsResult> =
        derivedLock.withLock {
            derivedRowsCache?.let { return@withLock Result.Ok(it) }
            val r = repo.derivedRows(panelRows.map { it.secid })
            if (r is Result.Ok) derivedRowsCache = r.value
            r
        }

    /**
     * B1：fundamentals 是整表快照，按 secid 缓存成功条目；只请求尚未缓存的 secid。
     * 某个 secid 成功后不再发起第二次请求；整次调用 Err 时保留已缓存值（部分合并不伪造）。
     */
    suspend fun fundamentals(repo: MarketRepository, secids: List<String>): Result<Map<String, FundamentalBrief>> {
        if (secids.isEmpty()) return Result.Ok(emptyMap())
        return fundLock.withLock {
            val missing = secids.filter { !fundCache.containsKey(it) }
            if (missing.isNotEmpty()) {
                when (val r = repo.fundamentals(missing)) {
                    is Result.Ok -> r.value.forEach { (id, b) -> fundCache[id] = b }
                    is Result.Err -> {
                        val partial = LinkedHashMap<String, FundamentalBrief>()
                        for (id in secids) fundCache[id]?.let { partial[id] = it }
                        return@withLock if (partial.isEmpty()) Result.Err(r.message) else Result.Ok(partial)
                    }
                }
            }
            val out = LinkedHashMap<String, FundamentalBrief>()
            for (id in secids) fundCache[id]?.let { out[id] = it }
            Result.Ok(out)
        }
    }

    /** B1：逐只 financials 成功缓存（每只 secid 最多一次网络请求；失败不缓存）。 */
    suspend fun financial(repo: MarketRepository, secid: String): Result<FinancialReport> {
        val lock = lockFor(finLocks, secid)
        return lock.withLock {
            finCache[secid]?.let { return@withLock Result.Ok(it) }
            val r = repo.financials(secid)
            if (r is Result.Ok) finCache[secid] = r.value
            r
        }
    }

    /** B1：逐只 detail 成功缓存（股息确认用；每只 secid 最多一次；失败不缓存）。 */
    suspend fun detail(repo: MarketRepository, secid: String): Result<StockDetail> {
        val lock = lockFor(detailLocks, secid)
        return lock.withLock {
            detailCache[secid]?.let { return@withLock Result.Ok(it) }
            val r = repo.detail(secid)
            if (r is Result.Ok) detailCache[secid] = r.value
            r
        }
    }

    /**
     * B1：资金快照按 secid 成功缓存 + per-secid 单飞；超时/失败不缓存。
     * [deadlineMs] 是绝对时刻（与旧 `fetchFlows` 的预算口径一致）。
     */
    suspend fun flowSnapshot(
        repo: MarketRepository,
        secid: String,
        deadlineMs: Long,
    ): Result<FlowSnapshot> {
        val lock = lockFor(flowLocks, secid)
        return lock.withLock {
            flowCache[secid]?.let { return@withLock Result.Ok(it) }
            val remain = deadlineMs - System.currentTimeMillis()
            if (remain <= 0L) return@withLock Result.Err("超时")
            val r: Result<FlowSnapshot>? = try {
                withTimeoutOrNull(remain) { repo.flowSnapshot(secid) }
            } catch (t: Throwable) {
                Result.Err(t.message ?: t::class.java.simpleName ?: "异常")
            }
            val out = r ?: Result.Err("超时")
            if (out is Result.Ok) flowCache[secid] = out.value
            out
        }
    }

    /**
     * B1：分红快照只加载一次（`loadCached()` 成功即缓存，失败不缓存以便后续 preset 重试）。
     * 返回空表时仍算“成功读到了空表”，用 [divReady] 与失败区分。
     */
    internal suspend fun dividends(): Map<String, DividendSnapshot.Brief> = divLock.withLock {
        if (divReady) return@withLock divCache
        val r = runCatching { DividendSnapshot.loadCached() }.getOrNull()
        if (r is Result.Ok) {
            divCache = r.value
            divReady = true
        }
        divCache
    }

    private fun lockFor(map: ConcurrentHashMap<String, Mutex>, key: String): Mutex {
        map[key]?.let { return it }
        val fresh = Mutex()
        return map.putIfAbsent(key, fresh) ?: fresh
    }

    companion object {
        fun keyOf(statusKey: String, snapshotAt: Long): String = "$statusKey@$snapshotAt"

        /**
         * 开一次扫描句柄；只允许在当前 `statusKey`/快照身份下使用。
         * 生产调用由 [loadQuantPage] 完成，探针可直接传 `statusKey`/`snapshotAt` 验证身份隔离。
         */
        fun open(
            panel: ScreenFilter,
            panelScreen: ScreenResult,
            statusKey: String = LocalScreen.statusKey(),
            snapshotAt: Long = runCatching { SnapshotBank.peekUsable()?.first?.at ?: 0L }.getOrDefault(0L),
        ): QuantScanContext = QuantScanContext(panel, panelScreen, statusKey, snapshotAt)
    }
}
