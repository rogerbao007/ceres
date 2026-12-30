package com.ceres.data
import com.ceres.data.units.FastDouble

import com.ceres.data.clock.CacheRevalidate
import com.ceres.data.local.LocalStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean


import java.util.concurrent.atomic.AtomicLong


internal fun isCancelT(t: Throwable): Boolean = t is kotlinx.coroutines.CancellationException


object PeerRetry : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    object Key : kotlin.coroutines.CoroutineContext.Key<PeerRetry>
}


class RepoCache(
    private val dir: File?,
    private val scope: CoroutineScope,
    private val maxEntries: Int = 8192,
    /**
     * 内存 LRU 的字节预算。为什么不再按"条数"算：一条 QUOTES(30 只) 和一条 BARS(500 根)
     * 体积差 4 倍，按 256 条算既可能装得太少（几千条小对象也不到 10MB），也可能爆内存。
     * 64MB 是 Android 侧 `memoryClass/8` 的保守值（中端机 memoryClass 多是 256–512MB）。
     */
    memoryBudgetBytes: Long = DEFAULT_MEMORY_BUDGET_BYTES,
    quotaBytes: Long = DEFAULT_DISK_QUOTA_BYTES,
    /** 自动配额：true 时用 `max(512MB, min(可用空间×15%, 8GB))` 覆盖 [quotaBytes]，每 10 分钟复算。 */
    quotaAuto: Boolean = true,
    private val onStored: (() -> Unit)? = null,
    /**
     * 按类型覆盖 TTL。为什么要这个：[CacheKind] 的表是**A 股口径**（分时 3 秒、日 K 1 小时）；
     * 港股/美股的日线一天只出一个新点、期货夜盘跨日，同一张表用下去会让详情页每秒都去
     * 重拉一份根本不会变的日 K。调用方按市场传 `mapOf(CacheKind.BARS to …)` 即可，不必动枚举。
     */
    private val ttlOverrides: Map<CacheKind, Long> = emptyMap(),
    /** 本地库（按 symbol 同步秒查）的容量上限；[local] 与磁盘缓存共用同一目录。 */
    localMaxBytes: Long = LocalStore.DEFAULT_MAX_BYTES,
    /** 冷路径（真打网络）跑在哪个 dispatcher：默认 os-net，见 [get] 里的注释。 */
    private val fetchDispatcher: kotlinx.coroutines.CoroutineDispatcher =
        com.ceres.data.perf.Pools.net,

    private val ledgerTag: String = "",
) {

    /**
     * 「像 axdata 那样的本地库」：**同步**读、按 symbol 秒查。
     *
     * 为什么和磁盘缓存放一起但不合并：磁盘缓存的对象是"一次请求的结果"（批量 key、TTL、SWR 都在它那儿），
     * 本地库的对象是"一只票的快照"（按 secid 精准命中、首帧阻塞 0）。同一份 payload 写两次，
     * 只是多一个索引文件；要是合并，`cachedQuotes(只问一只)` 就得扫十几个批量 key。
     */
    val local: LocalStore? = dir?.let {
        LocalStore(it, localMaxBytes, ledgerTag).also { s -> s.warmIndexAsync() }
    }

    /** 实际生效的 TTL：[ttlOverrides] 优先，其次枚举里那张 A 股口径的表。 */
    fun ttlOf(kind: CacheKind): Long = ttlOverrides[kind] ?: kind.ttlMs

    init {
        // 唯一账本：磁盘 + 内存一起报，配额只算磁盘（内存另有一套 [DEFAULT_MEMORY_BUDGET_BYTES]）。
        if (dir != null) {
            com.ceres.data.perf.CapacityLedger.register(
                "cache" + ledgerTag, com.ceres.data.perf.CapacityLedger.Policy.CACHE, quotaBytes,
            ) { diskUsageBytes() }
        }
    }

    /**
     * 只读访问：不触发网络、不算命中、不写任何计数。
     *
     * 给"历史日 K 增量补全"用 —— 判断本地有没有足够旧的数据，本身不该被当成一次缓存命中
     * （否则 `cacheStats` 的命中率会被这种内部查询污染）。
     */
    /**
     * key 是否存在（内存有、或磁盘文件在）。**只读、不计数**，给预取调度器判断"要不要跳过"。
     * 不做 decode——预取只需要知道"有没有"，解码一次反而白花 CPU。
     */
    fun containsKey(key: String, kind: CacheKind): Boolean {
        synchronized(lock) {
            val e = mem[key]
            if (e != null && e.kind == kind) return true
        }
        if (!kind.persist) return false
        val f = fileFor(key) ?: return false
        return f.isFile
    }

    fun <T> peek(key: String, kind: CacheKind, codec: CacheCodec<T>): T? {
        synchronized(lock) {
            val hit = mem[key]?.value
            if (hit is com.ceres.data.Result.Ok<*>) {
                @Suppress("UNCHECKED_CAST")
                (hit.value as? T)?.let { return it }
            }
        }
        if (!kind.persist) return null
        return readDisk(key, kind, codec)?.value
    }

    /**
     * 写入侧的溯源"记录器"：调用方（`HybridRepository` 的腿编排）在**赢家分支**里填它，
     * `get()` 落库时把它写进 [Entry] 与磁盘。
     *
     * 为什么是可变的记录器而不是给 `get()` 加三个参数：`RepoCache` 有 31 个调用点，
     * 绝大多数不喂页面级 `parts`（搜索、榜单、热榜…），给它们都补参数只是噪音；
     * 而"谁赢的"这个信息只有腿编排知道，只能由它在闭包里回填。
     *
     * **忘了传 `tag` 的调用点，`parts` 里的 `leg` 会是空串 —— 这是允许的未知**，
     * 不许用数据集名或 `"multi"` 兜底。
     */
    class CacheTag {
        @Volatile var leg: String = ""
        @Volatile var tier: com.ceres.data.gate.LegTier? = null
        @Volatile var fetchedAt: Long = 0L

        companion object {
            /** 不关心溯源的调用点用的共享空标记。 */
            val NONE: CacheTag = CacheTag()
        }
    }

    /**
     * 一次取值命中了什么（[getT] 的第二个返回值）。
     *
     * [fromCache] 为真的五种来源：内存新鲜命中 / 内存过期（SWR 发旧值）/ 磁盘命中 /
     * 骨架命中（骨架在 `HybridRepository` 侧，用 [CacheTag] 之外的通道）/ 失败冷却期发旧值。
     * [at] 是这条值的**落盘/入内存时刻**，[fetchedAt] 是**数据时刻**，两者别混。
     */
    data class Hit(
        val fromCache: Boolean,
        val leg: String,
        val tier: com.ceres.data.gate.LegTier?,
        val fetchedAt: Long,
        val at: Long,
    )

    private class Entry(
        val kind: CacheKind,
        val at: Long,
        val value: Any,
        val bytes: Int,
        /** 失败冷却到期时刻（0=健康）。冷却期内这一条不再去真打网络（见 [FAILURE_TTL_MS]）。 */
        val failedUntilMs: Long = 0L,
        /** 最近一次失败的原因，冷却期内对外/对日志都用它，避免同一句话刷屏。 */
        val lastError: String = "",
        /**
         * 这条值**当初**是哪条腿给的（[CacheTag.leg]）。空串 = 不知道：
         * 1.9.48 之前落盘的 `.oc` 文件没有这个字段，读回来就是空串 —— 不猜。
         */
        val leg: String = "",
        /** 层的机器判定（[CacheTag.tier]）。`null` = 未知（历史缓存/代码腿），**不许**给默认层。 */
        val tier: com.ceres.data.gate.LegTier? = null,
        /** 这批数据的**数据时刻**（不是落盘时刻 [at]）。0 = 未知。 */
        val fetchedAt: Long = 0L,
    )

    private val mem = LinkedHashMap<String, Entry>(64, 0.75f, true)

    /**
     * 失败冷却（对标上游 `fetchJSON` 的 `RecentFailure` / `FAILURE_TTL_MS = 60s`）。
     *
     * 为什么要有：源挂掉之后老实现每来一次刷新就真打一次网络、每失败一次打一行日志，
     * 真机上 `em-push2`/`em-his` 出过"4 分钟 15 次失败"的刷屏 —— 每个访客都付满超时。
     * 现在的语义：失败写 60s 冷却；冷却期内**不再发请求**，有旧值就继续发旧值（带陈旧标记），
     * 没有旧值立刻返回可读 Err；同一个 key 在冷却期内只记一条日志。
     */
    private val failureHits = java.util.concurrent.atomic.AtomicLong()

    /** key → 冷却到期时刻。0/缺失表示健康。 */
    private val failureUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 冷却期内只记一条日志：用它做"这个 key 已经报过"的标记。 */
    private val reportedFailure = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 最近一次失败原因（key → 可读文本）。
     *
     * 为什么不复用 `mem[key].lastError`：**没有旧值**的那条路径根本没写 Entry（直接返 Err），
     * 于是诊断行会变成「还剩 60s」但说不出原因 —— 而"为什么在冷却"才是读日志的人最想知道的。
     */
    private val failureMsg = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 内存占用估算（字节），只在 [lock] 内改。 */
    private var memBytes = 0L
    private var memBudget = memoryBudgetBytes.coerceAtLeast(MIN_MEMORY_BUDGET)
    private val lock = Any()

    /** 必须在 [lock] 内调用：写入 + 按字节预算从最旧开始淘汰。 */
    private fun putLocked(key: String, e: Entry) {
        mem.remove(key)?.let { memBytes -= it.bytes }
        mem[key] = e
        memBytes += e.bytes
        val it = mem.entries.iterator()
        while ((memBytes > memBudget || mem.size > maxEntries) && it.hasNext()) {
            val eldest = it.next()
            memBytes -= eldest.value.bytes
            it.remove()
        }
    }

    /** 内存预算（设置页/Android 侧按 `memoryClass/8` 调）。 */
    fun setMemoryBudget(bytes: Long) {
        synchronized(lock) {
            memBudget = bytes.coerceAtLeast(MIN_MEMORY_BUDGET)
            putLocked("\u0000trim", Entry(CacheKind.SEARCH, 0L, 0, 0))
            mem.remove("\u0000trim")?.let { memBytes -= it.bytes }
        }
    }

    fun memoryBudget(): Long = memBudget

    /**
     * 按条件淘汰内存条目，返回被淘汰的条数与字节数（[MemoryBudget] 的超预算回收用）。
     * 为什么给谓词而不是按 key 删：超预算时要淘汰的是"非自选的分时/日K"这种**类别**，
     * 调用方不该知道 key 长什么样。
     */
    fun evictWhere(predicate: (key: String, kind: CacheKind) -> Boolean): Pair<Int, Long> {
        synchronized(lock) {
            var n = 0
            var freed = 0L
            val it = mem.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (predicate(e.key, e.value.kind)) {
                    freed += e.value.bytes
                    memBytes -= e.value.bytes
                    it.remove()
                    n++
                }
            }
            return n to freed
        }
    }

    /** 裁到指定字节以内（按访问序从最旧删）。 */
    fun trimTo(targetBytes: Long): Pair<Int, Long> {
        synchronized(lock) {
            var n = 0
            var freed = 0L
            val it = mem.entries.iterator()
            while (memBytes > targetBytes && it.hasNext()) {
                val e = it.next()
                freed += e.value.bytes
                memBytes -= e.value.bytes
                it.remove()
                n++
            }
            return n to freed
        }
    }

    fun memoryBytes(): Long = synchronized(lock) { memBytes }

    /** 正在后台刷新的 key（single-flight：同一 key 同时只发一次刷新请求）。 */
    private val refreshing = ConcurrentHashMap<String, AtomicBoolean>()

    /**
     * 冷路径 single-flight：同一 key 的第二个调用者不再发请求，而是等第一个的结果。
     * 为什么需要：搜索框每按一个键就会穿过一层（甚至几层）调用，UI 重组/防抖边界重叠时
     * 同一关键词可能同时有 2–8 个请求在飞；合并后网络请求数 = 1，且所有调用者拿到同一份结果。
     */
    private val inflight = ConcurrentHashMap<String, CompletableDeferred<Any>>()

    /** 上次发起刷新的时间，[REFRESH_COOLDOWN_MS] 内不重复发起（防止磁盘旧值导致每次都刷）。 */
    private val lastRefreshAt = ConcurrentHashMap<String, Long>()

    private val hits = AtomicLong()
    private val staleHits = AtomicLong()
    private val diskHits = AtomicLong()
    private val misses = AtomicLong()
    private val refreshes = AtomicLong()
    private val refreshFails = AtomicLong()
    private val coalesced = AtomicLong()
    /** 因"结果残缺"而拒绝落盘的次数（探针据此断言磁盘文件数不增加）。 */
    private val diskSkipped = AtomicLong()
    /** B5：同值且磁盘文件仍在，跳过 encode/writeDisk/onStored 的次数。 */
    private val storeSkippedSameCount = AtomicLong()
    /** B5：实际进入落盘路径（encode + writeDisk + onStored）的次数。 */
    private val storeDiskWritesCount = AtomicLong()
    private var version = 0L
    private var writes = 0

    /** 磁盘配额（字节），运行期可调（设置页给档位用）。 */
    @Volatile
    private var quota = quotaBytes

    /** 自动配额开关 + 上次复算时刻 + 最近一次算出的"可用空间"（设置页要显示它）。 */
    @Volatile
    private var quotaAuto = quotaAuto
    @Volatile
    private var lastQuotaAt = 0L
    @Volatile
    private var lastFreeBytes = 0L

    /** 磁盘已用字节 / 文件数：增量记账，`cacheStats()` 因此不需要每次 listFiles()。 */
    private val diskBytes = AtomicLong(0)
    private val diskFiles = AtomicLong(0)
    private var diskScanned = false
    private var lastPruneAt = 0L

    // ------------------------------------------------------------------ 配额


    fun setQuotaBytes(bytes: Long) {
        quotaAuto = false
        quota = if (bytes < MIN_QUOTA_BYTES) MIN_QUOTA_BYTES else bytes
        prune(force = true)
    }

    /** 打开/关闭自动配额（设置页"跟着磁盘走"开关）。打开后立刻复算一次。 */
    fun setQuotaAuto(on: Boolean) {
        quotaAuto = on
        if (on) refreshAutoQuota(force = true)
    }

    fun isQuotaAuto(): Boolean = quotaAuto

    /**
     * 复算自动配额。冷启第一次强制算，之后最多每 [QUOTA_REFRESH_MS] 一次——
     * 不能每次写盘都 stat 一遍文件系统（那才是真把 IO 花在刀刃外）。
     */
    private fun refreshAutoQuota(force: Boolean) {
        if (!quotaAuto) return
        val now = System.currentTimeMillis()
        if (!force && now - lastQuotaAt < QUOTA_REFRESH_MS) return
        lastQuotaAt = now
        val d = dir ?: run {
            quota = DEFAULT_DISK_QUOTA_BYTES
            return
        }
        // 目录可能还没建（冷启第一发就在算配额）：退到最近的已存在上级目录问可用空间。
        var probe: File? = d
        while (probe != null && !probe.exists()) probe = probe.parentFile
        val free = try {
            probe?.usableSpace ?: 0L
        } catch (t: Throwable) {
            0L
        }
        lastFreeBytes = free
        val auto = autoQuotaBytes(free)
        if (auto != quota) {
            quota = auto
            // 缩配额要立刻淘汰（磁盘被别人占了 15% 变小的情况真的会发生）
            prune(force = true)
        }
    }

    fun quotaBytes(): Long = quota

    /** 字节 → 人读（KB/MB/GB，一位小数）。缓存自己的统计串全用它，避免各处格式不一。 */
    fun human(v: Long): String = com.ceres.data.perf.MemoryBudget.fmt(v)

    /** 设置页一行：`已用 12.4 MB / 上限 3.00 GB（可用 20.0 GB，自动）`。 */
    fun storageLine(): String {
        refreshAutoQuota(force = false)
        val used = diskUsageBytes()
        val body = "已用 " + human(used) + " / 上限 " + human(quota)
        return if (quotaAuto) "$body（可用 ${human(lastFreeBytes)}，自动）" else "$body（固定）"
    }

    fun diskUsageBytes(): Long {
        scanDiskOnce()
        return diskBytes.get()
    }

    fun diskFileCount(): Long {
        scanDiskOnce()
        return diskFiles.get()
    }

    /**
     * 取 [key]：命中返回旧值，未命中才等待 [fetch]。
     * [codec] 为 null 的类型（例如 StockDetail、Capital）只在内存里待着，不落盘。
     */
    /**
     * 与 [getT] 同一件事，只返回结果：**31 个既有调用点全部走它，行为一字未变**。
     */
    suspend fun <T> get(
        key: String,
        kind: CacheKind,
        codec: CacheCodec<T>?,
        tag: CacheTag = CacheTag.NONE,
        /**
         * 这次最少要**多少条**。
         *
         * 2026-12-24（缓存键去 `n`）：列表类 key 不再把条数拼进键（`boards:$kind` 而不是
         * `boards:$kind:$n`），于是同一个键会先被 10 条的调用方种下、再被 500 条的调用方请求。
         * 缓存里只有 10 条时**不能当命中**——那不是"稍旧"，那是"不够"（把 10 个板块当 500 个交付，
         * 页面会说"共 10 个"）。所以这里加一条条数下限：值不够长 → 落回真实取数（fetch 会用更大的 n），
         * 内存里那条短值仍留着做"取数失败时的兜底"。非列表值（Map/单对象）没有条数概念，一律视为够。
         */
        minSize: Int = 0,
        fetch: suspend () -> Result<T>,
    ): Result<T> = getT(key, kind, codec, tag, minSize, fetch).first

    /**
     * 带溯源信息的取值：结果 + "命中没命中/谁给的"（页面级 `parts` 用）。
     *
     * [tag] 由腿编排在赢家分支回填（见 [CacheTag]）：落库时写进内存条目与磁盘 v2 的 meta 行，
     * 命中时原样带回来。**没传 tag 的调用点 `leg` 就是空串**，那是允许的未知。
     */
    suspend fun <T> getT(
        key: String,
        kind: CacheKind,
        codec: CacheCodec<T>?,
        tag: CacheTag = CacheTag.NONE,
        minSize: Int = 0,
        fetch: suspend () -> Result<T>,
    ): Pair<Result<T>, Hit> = getInternal(key, kind, codec, tag, minSize, false, fetch)

    /** 只有行情、榜单的休市首帧需要等旧盘刷新，其他数据集仍走原始 SWR。 */
    internal suspend fun quoteRows(
        key: String, kind: CacheKind, closed: Boolean, fetch: suspend () -> Result<List<Quote>>,
    ): Result<List<Quote>> {
        require(kind == CacheKind.QUOTES || kind == CacheKind.RANK)
        return getInternal(key, kind, CacheCodecs.quotes, CacheTag.NONE, 0, closed, fetch).first
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> getInternal(
        key: String, kind: CacheKind, codec: CacheCodec<T>?, tag: CacheTag, minSize: Int,
        awaitAgedQuotes: Boolean, fetch: suspend () -> Result<T>,
    ): Pair<Result<T>, Hit> {
        val now = System.currentTimeMillis()
        // 冷却期内绝不真打网络：有旧值发旧值（陈旧标记由 stampAged 保证），没有就立刻给可读 Err。
        // 这一支必须放在最前面：内存命中也可能是"刚失败过的那份旧值"，照样不该触发刷新。
        val cool = inFailureCooldown(key, now)
        if (cool > 0L) {
            failureHits.incrementAndGet()
            val cachedEntry = synchronized(lock) { mem[key] }
            val cached = cachedEntry?.value as? Result<T>
            if (cached is Result.Ok) {
                staleHits.incrementAndGet()
                // 冷却期发出去的一定是"旧值"：不管它是 3 秒前的还是 3 天前的，都必须带陈旧标记，
                // 否则界面会把一份"源挂了之后一直在发的同一份数据"当成实时行情（1.9.29 事故同类）。
                val shown = codec?.stampAged?.invoke(cached.value, cachedEntry.at) ?: cached.value
                return ret(key, Result.Ok(shown), cachedEntry.meta(fromCache = true))
            }
            if (codec != null) {
                val disk = kotlinx.coroutines.withContext(com.ceres.data.perf.Pools.local) { readDisk(key, kind, codec) }
                if (disk != null) {
                    diskHits.incrementAndGet()
                    val aged = codec.stampAged?.invoke(disk.value, disk.at) ?: disk.value
                    val e = Entry(kind, disk.at, Result.Ok(aged) as Any, estBytes(kind, aged as Any),
                        failedUntilMs = cool, lastError = synchronized(lock) { mem[key]?.lastError } ?: "",
                        leg = disk.leg, tier = disk.tier, fetchedAt = disk.fetchedAt)
                    synchronized(lock) { putLocked(key, e) }
                    return ret(key, Result.Ok(aged), e.meta(fromCache = true))
                }
            }
            val note = (synchronized(lock) { mem[key] }?.lastError ?: "").ifBlank { "最近一次请求失败" }
            return ret(key, Result.Err("$key ${(cool - now) / 1000} 秒后重试（冷却中：$note）"), Hit(false, "", null, 0L, now))
        }
        // **失败结果不算命中**（2026-12-09，与上面那段冷却分流同一件事）。
        // 冷路径失败时会把 `Result.Err` 也 `store` 进 mem（那是为了让冷却分支读得到 lastError），
        // 于是它带着 `at = 失败时刻` 躺在 mem 里。原判据只看 `now - hit.at < ttlOf(kind)`：
        // TTL 一过冷却（TRENDS 20s ≫ 冷冷却 5s）就把这条 **Err 当成"新鲜命中"直接返回**，

        // 现在：Err 直接当"没有内存条目"，让它落进磁盘/冷路径重新取一次，当次调用就能拿到真数据。
        val hit0 = synchronized(lock) { mem[key] }
        val hit = if (hit0 != null && hit0.value is Result.Err) {
            synchronized(lock) { if (mem[key] === hit0) mem.remove(key)?.let { memBytes -= it.bytes } }
            null
        } else {
            hit0
        }
        val retryPeers = (kind == CacheKind.BOARDS_OF || key.startsWith("constituentsFull:")) &&
            kotlin.coroutines.coroutineContext[PeerRetry.Key] != null
        var refreshAged = awaitAgedQuotes && hit != null && now - hit.at > DISK_STALE_MS &&
            ((hit.value as? Result.Ok<*>)?.value as? List<*>)?.all { (it as? Quote)?.stale == true } == true
        if (!retryPeers && !refreshAged && hit != null && sizeOfValue(hit.value) >= minSize) {
            if (now - hit.at < ttlOf(kind)) {
                hits.incrementAndGet()
                return ret(key, hit.value as Result<T>, hit.meta(fromCache = true))
            }
            staleHits.incrementAndGet()
            scheduleRefresh(key, kind, codec, tag, hit.at, fetch)
            return ret(key, hit.value as Result<T>, hit.meta(fromCache = true))
        }
        // 走到这里但 `hit != null` ⇒ 内存里那条**条数不够**（见 [get] 的 minSize）：不是命中，
        // 但也不能把它删掉——磁盘/网络都失败时还要拿它顶一下（冷路径的失败兜底读 `mem[key]`）。

        if (codec != null && !refreshAged && (!retryPeers || hit == null)) {
            // 磁盘读也切到 os-local：审计实测一次分时文件冷读要 29–39ms（NAS 元数据 + 页缓存未热），
            // 它发生在哪个线程上，那个线程就白等 30ms（原先落在 DefaultDispatcher，正好是渲染算力池）。
            val disk = kotlinx.coroutines.withContext(com.ceres.data.perf.Pools.local) { readDisk(key, kind, codec) }
            // 磁盘值也要过条数下限：盘上可能是"上一轮 10 条的旧键内容"，交出去同样会把 10 当 500。
            if (disk != null && sizeOfValue(disk.value) >= minSize) {
                diskHits.incrementAndGet()
                // 磁盘档的作用只是"重启后先有一条能看的行"：落盘超 90s 就必须如实标陈旧，
                // 否则界面上分不清"这一行是 09:30 的"还是"刚才的"（1.9.29 事故同类）。
                val aged = if (now - disk.at > DISK_STALE_MS) {
                    codec.stampAged?.invoke(disk.value, disk.at) ?: disk.value
                } else {
                    disk.value
                }
                // at 用落盘时刻：这样“重启后拿到的旧值”保留真实年龄，下一次调用会立刻安排刷新
                // 注意：内存里存的一律是 Result（和网络/刷新路径一致），只存裸值的话
                // 下一次命中会 hit.value as Result<T> 抛 ClassCastException: ArrayList cannot be cast to Result
                val e = Entry(kind, disk.at, Result.Ok(aged) as Any, estBytes(kind, aged as Any),
                    leg = disk.leg, tier = disk.tier, fetchedAt = disk.fetchedAt)
                synchronized(lock) { putLocked(key, e) }
                refreshAged = awaitAgedQuotes && now - disk.at > DISK_STALE_MS
                if (!retryPeers && !refreshAged) {
                    scheduleRefresh(key, kind, codec, tag, disk.at, fetch)
                    return ret(key, Result.Ok(aged), e.meta(fromCache = true))
                }
            }
        }

        // 冷路径 single-flight：同一 key 只允许一个请求在飞，其余调用者等它的结果。
        val mine = CompletableDeferred<Any>()
        val prior = inflight.putIfAbsent(key, mine)
        if (prior != null) {
            coalesced.incrementAndGet()
            val shared = try {
                prior.await()
            } catch (t: Throwable) {
                Result.Err(describe(t))
            }
            return ret(key, shared as Result<T>, Hit(true, tag.leg, tag.tier, tag.fetchedAt, now))
        }

        misses.incrementAndGet()
        var fresh: Result<T> = Result.Err("cancelled")
        try {
            fresh = try {
                // 冷路径统一切到 os-net：fetch 内部全是阻塞 HTTP（HttpURLConnection），
                // 如果调用方在主线程/渲染线程上，直接调就会卡帧。命中/磁盘/单飞路径**不切线程**，
                // 所以"内存命中"仍然是 0 次调度的 0.1ms 级。
                if (!refreshAged) kotlinx.coroutines.withContext(fetchDispatcher) { fetch() }
                else {
                    // 阻塞 HTTP 不能靠取消 withContext 限时；仅限前台等待，留出首屏 1500ms 预算余量。
                    val request = scope.async(fetchDispatcher) { fetch() }
                    try {
                        kotlinx.coroutines.withTimeoutOrNull(1_200L) { request.await() }
                            ?: Result.Err("休市行情刷新超时")
                    } finally {
                        request.cancel()
                    }
                }
            } catch (t: Throwable) {
                // R4 B-04：`CancellationException` 不是"取数失败"——它是**调用方不要了**


                // 攒到阈值就冷静 60s/5s，回来后自己把自己锁在门外。取消必须原样抛回去。
                if (isCancelT(t)) throw t
                Result.Err(describe(t))
            }
            if (fresh is Result.Err) {
                noteFailure(key, fresh.message)
                // 上游第 2 条：失败时如果手里有旧值，继续发旧值，只把下一次刷新推迟到冷却之后。
                // 这样界面不会因为一次抖动从"有数"变成"空白"。
                val old = synchronized(lock) { mem[key] }?.value as? Result<T>
                if (old is Result.Ok) {
                    val oldVal = old.value
                    val stamped = codec?.stampAged?.invoke(oldVal, now) ?: oldVal
                    var e: Entry? = null
                    synchronized(lock) {
                        e = Entry(kind, now, Result.Ok(stamped) as Any, estBytes(kind, stamped as Any),
                            failedUntilMs = now + FAILURE_TTL_MS, lastError = fresh.message,
                            leg = tag.leg, tier = tag.tier, fetchedAt = tag.fetchedAt)
                        putLocked(key, e!!)
                    }
                    if (refreshAged) mine.complete(Result.Ok(stamped))
                    return ret(key, Result.Ok(stamped), e!!.meta(fromCache = true))
                }
            } else {
                clearFailure(key)
            }
            store(key, kind, codec, fresh, tag)
            return ret(key, fresh, Hit(false, tag.leg, tag.tier, tag.fetchedAt, System.currentTimeMillis()))
        } finally {
            // 无论成功/抛错/被取消，都要唤醒等待者并释放占位，否则后面对这个 key 的调用会永久挂住
            if (!mine.isCompleted) mine.complete(fresh as Any)
            inflight.remove(key, mine)
        }
    }


    suspend fun <T> getStrict(
        key: String,
        kind: CacheKind,
        codec: CacheCodec<T>?,
        tag: CacheTag = CacheTag.NONE,
        fetch: suspend () -> Result<T>,
    ): Result<T> {
        val now = System.currentTimeMillis()
        val cool = inFailureCooldown(key, now)
        if (cool > 0L) {
            failureHits.incrementAndGet()
            val err = synchronized(lock) { mem[key]?.lastError }.orEmpty().ifBlank { "最近一次请求失败" }
            return Result.Err("$key ${(cool - now) / 1000} 秒后重试（冷却中：$err）")
        }
        val hit = synchronized(lock) { mem[key] }
        if (hit != null && hit.value is Result.Ok<*> && now - hit.at < ttlOf(kind)) {
            hits.incrementAndGet()
            @Suppress("UNCHECKED_CAST")
            return ret(key, hit.value as Result<T>, hit.meta(fromCache = true)).first
        }
        val fresh: Result<T> = try {
            kotlinx.coroutines.withContext(fetchDispatcher) { fetch() }
        } catch (t: Throwable) {
            if (isCancelT(t)) throw t
            Result.Err(describe(t))
        }
        if (fresh is Result.Err) {
            noteFailure(key, fresh.message)
            return fresh
        }
        clearFailure(key)
        store(key, kind, codec, fresh, tag)
        return ret(key, fresh, Hit(false, tag.leg, tag.tier, tag.fetchedAt, System.currentTimeMillis())).first
    }

    /**
     * 值里"有多少条"（[get] 的条数下限判据）。
     *
     * 只认 `List`：`Result.Ok(List)`（内存/磁盘统一是 Result 包装）与裸 `List` 都算；
     * 其它类型（Map/单对象/字符串）**没有**条数概念 → `Int.MAX_VALUE`（永远"够"）。
     */
    private fun sizeOfValue(v: Any?): Int =
        ((v as? Result.Ok<*>)?.value as? List<*>)?.size
            ?: (v as? List<*>)?.size
            ?: Int.MAX_VALUE

    /**
     * 只读一眼缓存里现在有多少条（**内存**；不触发刷新、不读磁盘）。
     *
     * 给"取更大的那一份"用：键去条数之后，缓存里可能已有 500 条，而这次只是行情页要 10 条。
     * 若后台刷新直接用 `n=10` 去取，就会把 500 条的好缓存缩成 10 条（下次热力图又得重取 500）。
     * 调用方在 fetch 闭包里现读它、取 `max(n, 已存)`，才真正实现"值存取到的最多条数"。
     * 现读（而不是在调用 `get` 之前读一次）很关键：磁盘命中分支会先把盘上那份 `putLocked`
     * 再 `scheduleRefresh`，闭包执行时内存里已经有盘上条数了。
     */
    fun peekCount(key: String): Int {
        val v = synchronized(lock) { mem[key] }?.value ?: return 0
        val inner = (v as? Result.Ok<*>)?.value ?: v
        return (inner as? List<*>)?.size ?: 0
    }

    /** 轻量计数器快照（设置页显示"内存/磁盘/网络各打了多少次"）。 */
    fun counters(): CacheCounters = CacheCounters(
        hits = hits.get(),
        staleHits = staleHits.get(),
        diskHits = diskHits.get(),
        misses = misses.get(),
        coalesced = coalesced.get(),
        refreshes = refreshes.get(),
        refreshFails = refreshFails.get(),
        entries = synchronized(lock) { mem.size },
        diskBytes = diskUsageBytes(),
        diskFiles = diskFileCount(),
        diskSkipped = diskSkipped.get(),
        quotaBytes = quota,
        memBytes = synchronized(lock) { memBytes },
        memBudgetBytes = memBudget,
        storeSkippedSame = storeSkippedSameCount.get(),
        storeDiskWrites = storeDiskWritesCount.get(),
        decodedHits = local?.decodedHits() ?: 0L,
        decodedMisses = local?.decodedMisses() ?: 0L,
        decodedEvictions = local?.decodedEvictions() ?: 0L,
        decodedBytes = local?.decodedCacheBytes() ?: 0L,
    )

    fun storeSkippedSame(): Long = storeSkippedSameCount.get()
    fun storeDiskWrites(): Long = storeDiskWritesCount.get()

    /**
     * 给人看的一行（设置页直接显示）：
     * `已用 12.3 MB / 上限 1.00 GB · 文件 523 · 命中 42 · 未命中 7 · 条目 31（陈旧 3 · 磁盘 4 · 后台刷新 5 失败 0 · 命中率 76.2%）`
     */
    /**
     * 内存占用粗估：不做深拷贝统计（那本身就要遍历），只按类型给一个每元素系数 ——
     * 目的只是"别让 500 根 K 线和平铺 30 只行情算成一样大"，偏差 ±20% 完全够用。
     */
    private fun estBytes(kind: CacheKind, value: Any): Int = when (value) {
        is List<*> -> when (kind) {
            CacheKind.QUOTES, CacheKind.INDICES, CacheKind.RANK, CacheKind.SCREEN -> value.size * 320 + 64
            CacheKind.TRENDS -> value.size * 56 + 64
            CacheKind.BARS, CacheKind.BARS_MIN -> value.size * 96 + 64
            CacheKind.NEWS, CacheKind.SEARCH, CacheKind.HOT -> value.size * 240 + 64
            else -> value.size * 160 + 64
        }
        is com.ceres.data.StockDetail -> 2_048 + value.trends.size * 56 + value.bars.size * 96
        is com.ceres.data.Result.Ok<*> -> 512
        else -> 256
    }

    fun stats(): String {
        scanDiskOnce()
        val h = hits.get()
        val s = staleHits.get()
        val d = diskHits.get()
        val m = misses.get()
        val total = h + s + d + m
        val rate = if (total > 0) (h + s + d) * 100.0 / total else 0.0
        val entries = synchronized(lock) { mem.size }
        val memUsed = synchronized(lock) { memBytes }
        val memCap = memBudget
        return "内存 " + fmtBytes(memUsed) + " / " + fmtBytes(memCap) + "（$entries 条）" +
            " · 磁盘 " + fmtBytes(diskBytes.get()) + " / " + fmtBytes(quota) + "（" + diskFiles.get() + " 个文件）" +
            " · 命中 $h · 未命中 $m" +
            "（陈旧 $s · 磁盘 $d · 合并 ${coalesced.get()} · 后台刷新 ${refreshes.get()} 失败 ${refreshFails.get()}" +
            // 冷却中的 key 数：这是"为什么数据看着没变"的第一手线索（源挂了、我们在 60s 内静默复用旧值）
            (if (failureUntil.isNotEmpty()) " · 冷却 ${failureUntil.size} 个" else "") +
            " · 命中率 " + String.format(Locale.US, "%.1f%%", rate) + "）"
    }


    fun cooldownLine(): String {
        val now = System.currentTimeMillis()
        val live = failureUntil.entries.filter { it.value > now }
        if (live.isEmpty()) return "冷却中 0 个 key"
        // "最近"取到期最晚的那个：所有冷却都是 now+60s 起的，到期最晚 = 失败得最晚。
        val recent = live.maxByOrNull { it.value } ?: return "冷却中 " + live.size + " 个 key"
        val remain = ((recent.value - now) + 999) / 1000
        val msg = (synchronized(lock) { mem[recent.key]?.lastError }.orEmpty())
            .ifBlank { failureMsg[recent.key].orEmpty() }
        val tail = if (msg.isBlank()) "" else "，" + msg.take(60)
        return "冷却中 " + live.size + " 个 key（最近：" + recent.key + " 还剩 " + remain + "s" + tail + "）"
    }


    fun invalidatePrefix(prefixes: List<String>): Int {
        if (prefixes.isEmpty()) return 0
        fun hit(k: String) = prefixes.any { k.startsWith(it) }
        var removed = 0
        synchronized(lock) {
            val it = mem.keys.iterator()
            val dead = ArrayList<String>()
            while (it.hasNext()) {
                val k = it.next()
                if (hit(k)) dead += k
            }
            dead.forEach { k ->
                val e = mem.remove(k)
                if (e != null) {
                    memBytes -= e.bytes
                    removed++
                }
                // 冷却状态跟着 key 走：不清掉的话，刚被作废的 key 还会在冷却期内直接返回 Err，

                failureUntil.remove(k)
                failureMsg.remove(k)
                reportedFailure.remove(k)
            }
        }
        // 磁盘：一批文件里第二行是 key；读到匹配的就删（删完更新记账）
        val d = readableDir() ?: return removed
        runCatching {
            d.listFiles()?.forEach { f ->
                if (!f.name.endsWith(".oc")) return@forEach
                val key = runCatching { f.readLines(Charsets.UTF_8).getOrNull(1) }.getOrNull() ?: return@forEach
                if (!hit(key)) return@forEach
                val len = f.length()
                if (f.delete()) {
                    diskFiles.decrementAndGet()
                    diskBytes.addAndGet(-len)
                    removed++
                }
            }
        }
        return removed
    }

    /** 清内存 + 清磁盘，返回释放的磁盘字节数。设置页的“清空缓存”用。 */
    fun clear(): Long {
        synchronized(lock) {
            mem.clear()
            // 必须同时把记账清零：以前只 clear 容器，`memBytes` 保留旧值，
            // 于是设置页点完"清空缓存"会看到「内存 512 B（0 条）」——看上去没清干净，

            memBytes = 0L
            version++
        }
        refreshing.clear()
        inflight.clear()
        lastRefreshAt.clear()
        failureUntil.clear()
        reportedFailure.clear()
        failureMsg.clear()
        var freed = 0L
        try {
            dir?.listFiles()?.forEach { f ->
                val len = f.length()
                if (f.delete()) freed += len
            }
        } catch (ignored: Throwable) {
        }
        diskBytes.set(0)
        diskFiles.set(0)
        diskScanned = true
        return freed
    }

    // ---------------------------------------------------------------- internals

    /** 同一 key 的失败冷却：60s 内不再真打网络（上游 `FAILURE_TTL_MS` 同值）。 */
    private fun inFailureCooldown(key: String, now: Long): Long {
        val until = failureUntil[key] ?: 0L
        return if (until > now) until else 0L
    }


    private fun noteFailure(key: String, msg: String) {
        val now = System.currentTimeMillis()
        val hasOldValue = (synchronized(lock) { mem[key] }?.value as? Result<*>) is Result.Ok
        val ttl = if (hasOldValue) FAILURE_TTL_MS else COLD_FAILURE_TTL_MS
        failureUntil[key] = now + ttl
        failureMsg[key] = msg
        if (reportedFailure.add(key)) {
            com.ceres.data.diag.RuntimeLog.warn(
                "cache",
                key + " 失败，之后 " + (ttl / 1000) + " 秒内不再重试" +
                    (if (hasOldValue) "（旧值照发）：" else "（手上没有旧值，冷却要短，好让自动刷新自己重试）：") + msg,
            )
        }
    }

    /**
     * 测试专用：把某条 key 的冷却直接判为已过期（**不**清 `failureMsg`，诊断行仍能说出上次为什么失败）。
     *
     * 为什么要它：`FailureCooldownProbe` 要验"冷却结束后自动刷新能自己拿到数据"，
     * 而真等 [COLD_FAILURE_TTL_MS] 会让整支探针从秒级变成"卡 5 秒"，全量跑时乘以几十支就是分钟级。
     * 只拨时钟、不改判定逻辑，所以"冷却之后会不会真的重试"仍然是被测代码在回答。
     */
    fun clearCooldownForTest(key: String) {
        synchronized(lock) { failureUntil.remove(key) }
    }

    /** 成功一次就清冷却与日志去重标记。 */
    private fun clearFailure(key: String) {
        failureMsg.remove(key)
        failureUntil.remove(key)
        reportedFailure.remove(key)
    }

    private fun <T> scheduleRefresh(
        key: String,
        kind: CacheKind,
        codec: CacheCodec<T>?,
        tag: CacheTag = CacheTag.NONE,
        /** 这条旧值是**什么时候取的**（内存条目 `at` / 磁盘 `at`）：时段门要按它判断"够不够新"。 */
        storedAtMs: Long,
        fetch: suspend () -> Result<T>,
    ) {
        val now = System.currentTimeMillis()
        if (inFailureCooldown(key, now) > 0L) return   // 冷却期内连后台刷新也不发（上游语义）

        // 重启后 48 个热力图 key 全磁盘命中 → 48 次后台刷新全是同值重取（源若被 WAF 掐还是 48 次
        // 失败冷却 + 日志噪声）。判据抽在 [CacheRevalidate]（纯函数，探针直接钉）。
        if (kind.revalidateOffHours && !CacheRevalidate.shouldRevalidate(storedAtMs, now)) return
        val last = lastRefreshAt[key]
        if (last != null && now - last < REFRESH_COOLDOWN_MS) return
        val flag = refreshing.computeIfAbsent(key) { AtomicBoolean(false) }
        if (!flag.compareAndSet(false, true)) return
        lastRefreshAt[key] = now
        refreshes.incrementAndGet()
        scope.launch {
            try {
                val fresh = try {
                    fetch()
                } catch (t: Throwable) {
                    // 同 B-04：后台刷新被取消（页面关了/作用域取消）不算失败，别写进失败冷却。
                    if (isCancelT(t)) throw t
                    Result.Err(describe(t))
                }
                if (fresh is Result.Err) {
                    refreshFails.incrementAndGet()
                    noteFailure(key, fresh.message)
                    // 手里还有好数据时**不要**把 Err 写进缓存：写了就等于"刷新一次把自己的旧值也弄没了"，

                    val keepOld = synchronized(lock) { mem[key]?.value as? Result<T> } is Result.Ok
                    if (!keepOld) store(key, kind, codec, fresh, tag)
                } else {
                    clearFailure(key)
                    store(key, kind, codec, fresh, tag)
                }
            } finally {
                flag.set(false)
                refreshing.remove(key, flag)
            }
        }
    }

    /**
     * 落库。**磁盘那一段必须切到 `Pools.local`**：运行审计（2026-11-22）实测 62 次磁盘写入跑在
     * `DefaultDispatcher-*` 上（均 4.9ms、最慢 46.7ms）—— 那是组合/图表算力池，一次写盘就能顶掉一帧。
     * 内存那一段仍然原地做（0.1ms 级，切线程反而更贵）。
     */
    private suspend fun <T> store(
        key: String,
        kind: CacheKind,
        codec: CacheCodec<T>?,
        value: Result<T>,
        tag: CacheTag = CacheTag.NONE,
    ) {
        // 变化率采样（调度引擎 ⑤）：写之前先看一眼"上一轮真值"，比对结果喂给 Cadence。
        // 只在这里采样的原因：①它是**所有数据集**的必经之路；②拿到旧值的位置只有这里；
        // ③UI 有十几个轮询入口，漏一个就少一路反馈。失败/陈旧标记也会走 store，
        // 所以只对「新旧都是 Ok」的情况比较，其余一律不计（不是"值变了"，是"这次没取到"）。
        val prevOk = synchronized(lock) { mem[key]?.value as? Result<T> }
        val newOk = value as? Result.Ok<T>
        val sameValue = newOk != null && prevOk is Result.Ok && prevOk.value == newOk.value
        if (newOk != null && prevOk is Result.Ok) {
            com.ceres.data.perf.Cadence.onSample(key, changed = !sameValue)
        }
        synchronized(lock) {
            putLocked(
                key,
                Entry(kind, System.currentTimeMillis(), value as Any, estBytes(kind, value),
                    leg = tag.leg, tier = tag.tier, fetchedAt = tag.fetchedAt),
            )
            version++
        }
        val ok = value as? Result.Ok<T>
        if (ok != null && kind.persist && codec != null) {
            // B5（B12）：同值且磁盘文件仍在 → 只刷新内存 Entry 的 at/fetchedAt/TTL/version 与 Cadence，
            // 不重复 encode、不写盘、不重灌本地库。磁盘缺失/首次/值变仍照常落盘（onStored 回调也不跳）。
            if (sameValue && fileFor(key)?.isFile == true) {
                storeSkippedSameCount.incrementAndGet()
                return
            }
            // 只编一次：磁盘文件与「本地库索引」用的是同一份 payload，
            // 否则同一份 K 线会被序列化两次（十只自选 × 120 根，编码开销不小）
            val payload = try {
                codec.encode(ok.value)
            } catch (t: Throwable) {
                null
            }
            // 残缺结果不落盘：只留在内存里撑过这 3 秒，绝不写进 2 小时的磁盘档。
            val safe = payload != null && (codec.diskSafe?.invoke(ok.value) ?: true)
            if (payload != null && !safe) diskSkipped.incrementAndGet()
            if (payload != null && safe) {
                storeDiskWritesCount.incrementAndGet()
                kotlinx.coroutines.withContext(com.ceres.data.perf.Pools.local) {
                    writeDisk(key, kind, payload, tag)
                    local?.onStored(key, payload)
                    // 分时同时喂给分钟级分层库（当日归档）：key 形如 `trends:1.600519:1`，
                    // 只有 days == 1 才是"今天这 240 点"，多日分时是拼接视图，不该按分钟归档。
                    if (kind == CacheKind.TRENDS && ok.value is List<*>) {
                        // 键形如 `[<market>:]trends:<secid>:<days>:<yyyy-MM-dd>`（旧键无日期末段）。

                        //  ① 旧判据 `daysIdx in 3 until parts.size` 只对带市场前缀的键成立，无前缀的
                        //     `trends:<secid>:1:<date>`（daysIdx=2）判假 → 分钟库一直没喂到新数据；
                        //  ② 日期一律 today() → 盘前拿到的**上一交易日**整日分时被写进今天的分钟库，
                        //     开盘后被"盘上已有该分钟"挡住。现在按数据自带的 `TrendPoint.day`（没有才用键日期）。
                        val raw = key.substringAfterLast('/')
                        val body = listOf("cn:", "hk:", "us:", "fut:")
                            .firstOrNull { raw.startsWith(it) }?.let { raw.removePrefix(it) } ?: raw
                        if (body.startsWith("trends:")) {
                            val p = body.removePrefix("trends:").split(':')
                            if (p.size >= 2 && p[1] == "1") {
                                @Suppress("UNCHECKED_CAST")
                                val pts = ok.value as List<com.ceres.data.TrendPoint>
                                val keyDate = p.getOrNull(2)?.takeIf { it.length == 10 }
                                val dataDay = pts.firstOrNull { it.day.isNotBlank() }?.day?.take(10)
                                local?.ingestTrends(p[0], pts, dataDay ?: keyDate)
                            }
                        }
                    }
                }
            }
        }
        onStored?.invoke()
    }

    /**
     * 外部已经拿到的数据，直接灌进缓存（内存 + 磁盘 + 本地库），不走网络。
     *
     * 为什么需要：`HybridRepository` 的快腿是通达信，它返回的 K 线/分时**不经过这里**，
     * 于是 `cachedBars`/`cachedTrends` 这类"同步首帧种子"平时是空的 —— 图表第一帧只能等协议往返。
     * 预取（见 `HybridRepository.prefetchCharts`）拿到数据后调用这里补灌，图表首帧就能同步出线。
     */
    suspend fun <T> seed(
        key: String,
        kind: CacheKind,
        codec: CacheCodec<T>?,
        value: T,
        tag: CacheTag = CacheTag.NONE,
    ) {
        store(key, kind, codec, Result.Ok(value), tag)
    }

    private fun readableDir(): File? {
        val d = dir ?: return null
        if (d.isDirectory) return d
        return if (d.mkdirs()) d else null
    }

    private fun fileFor(key: String): File? {
        val d = readableDir() ?: return null
        return File(d, "k" + Integer.toHexString(key.hashCode()) + ".oc")
    }

    private fun <T> readDisk(key: String, kind: CacheKind, codec: CacheCodec<T>): DiskRec<T>? =
        com.ceres.data.perf.IOAudit.track(com.ceres.data.perf.IOAudit.Kind.DISK, "cache-r/" + key.take(48)) {
            readDisk0(key, kind, codec)
        }

    /** 磁盘档读出来的那些"顺带信息"（[leg]/[tier]/[fetchedAt] 在 v1 文件里恒为空）。 */
    /**
     * 把这次取值的结果报给页面级溯源收集器（[PartsSink]，不在页面请求里时为 null，等于不报）。
     *
     * 为什么在缓存层报而不是在各仓库：`fromCache` 只有这里**真正**知道（内存新鲜/内存过期/
     * 磁盘/冷却旧值四条路径都在 `getT` 里分流），各仓库外面看只能猜。
     */
    private suspend fun report(key: String, hit: Hit) {
        val sink = PartsSink.Key.current() ?: return
        sink.onServed(datasetOf(key), hit)
    }

    /** 返回值 + 顺手上报（少写 7 处 `report(...); return ...`）。 */
    private suspend fun <T> ret(key: String, r: Result<T>, hit: Hit): Pair<Result<T>, Hit> {
        report(key, hit)
        return Pair(r, hit)
    }

    /**
     * 缓存 key → 数据集名（`"quotes:1.600519,…"` → `"quotes"`）。
     *
     * 认不出来就返回空串（搜索、热榜这类不进 `PageBundle.parts` 的 key 会落到这里）：
     * 与其硬塞一个数据集名，不如不报 —— `parts` 里少一个键比多一个假键好。
     */
    private fun datasetOf(key: String): String {
        val i = key.indexOf(':')
        val head = if (i > 0) key.substring(0, i) else key
        return if (head.lowercase() in KNOWN_DATASETS) head.lowercase() else ""
    }

    /** 内存条目 → 对外的命中信息（[Hit.at] 用**入内存/落盘时刻**，不是数据时刻）。 */
    private fun Entry.meta(fromCache: Boolean): Hit = Hit(fromCache, leg, tier, fetchedAt, at)

    private class DiskRec<T>(
        val at: Long,
        val value: T,
        val leg: String,
        val tier: com.ceres.data.gate.LegTier?,
        val fetchedAt: Long,
    )

    private fun <T> readDisk0(key: String, kind: CacheKind, codec: CacheCodec<T>): DiskRec<T>? {
        val f = fileFor(key) ?: return null
        if (!f.isFile) return null
        return try {
            // limit=5：v1 的 payload 掐在 lines[3]+lines[4]（payload 自己带换行），v2 的 payload 在 lines[4]
            val lines = f.readText(Charsets.UTF_8).split('\n', limit = 5)
            if (lines.size < 4) return null
            val v2 = lines[0] == HEADER_V2
            if (!v2 && lines[0] != HEADER_V1) return null
            if (lines[1] != key) return null
            val at = lines[2].toLongOrNull() ?: return null
            var leg = ""
            var tier: com.ceres.data.gate.LegTier? = null
            var fetchedAt = 0L
            val payload: String
            if (v2) {
                val meta = lines.getOrNull(3)?.split('\t').orEmpty()
                leg = meta.getOrNull(0).orEmpty()
                tier = meta.getOrNull(1)?.takeIf { it.isNotBlank() }
                    ?.let { runCatching { com.ceres.data.gate.LegTier.valueOf(it) }.getOrNull() }
                fetchedAt = meta.getOrNull(2)?.toLongOrNull() ?: 0L
                payload = lines.getOrNull(4) ?: return null
            } else {
                payload = if (lines.size == 5) lines[3] + "\n" + lines[4] else lines[3]
            }
            if (System.currentTimeMillis() - at > kind.diskMaxAgeMs) {
                val len = f.length()
                if (f.delete()) {
                    diskBytes.addAndGet(-len)
                    diskFiles.decrementAndGet()
                }
                return null
            }
            val value = codec.decode(payload) ?: return null
            // 最近访问时间 = LRU 淘汰依据；每 5 分钟才 touch 一次，免得读一次写一次盘
            val now = System.currentTimeMillis()
            if (now - f.lastModified() > TOUCH_MS) f.setLastModified(now)
            DiskRec(at, value, leg, tier, fetchedAt)
        } catch (t: Throwable) {
            null
        }
    }

    private fun writeDisk(key: String, kind: CacheKind, payload: String, tag: CacheTag = CacheTag.NONE) =
        com.ceres.data.perf.IOAudit.track(com.ceres.data.perf.IOAudit.Kind.DISK, "cache-w/" + key.take(48)) {
            writeDisk0(key, kind, payload, tag)
        }

    private fun writeDisk0(key: String, kind: CacheKind, payload: String, tag: CacheTag = CacheTag.NONE) {
        val f = fileFor(key) ?: return
        try {
            val d = f.parentFile ?: return
            val prev = if (f.isFile) f.length() else 0L
            val tmp = File(d, f.name + ".tmp")
            val meta = tag.leg + "\t" + (tag.tier?.name ?: "") + "\t" + tag.fetchedAt
            tmp.writeText(
                HEADER_V2 + "\n" + key + "\n" + System.currentTimeMillis() + "\n" + meta + "\n" + payload,
                Charsets.UTF_8,
            )
            var ok = tmp.renameTo(f)
            if (!ok) {
                f.delete()
                ok = tmp.renameTo(f)
                if (!ok) tmp.delete()
            }
            if (ok) {
                if (prev == 0L) diskFiles.incrementAndGet()
                diskBytes.addAndGet(f.length() - prev)
            }
            if (++writes % PRUNE_CHECK_EVERY == 0) prune(force = false)
        } catch (t: Throwable) {
            // 磁盘不可写就退化成纯内存缓存，不要因为缓存把业务搞挂
        }
    }

    /** 首次使用时扫一遍目录把已用量补上（进程重启后磁盘里已有的文件也要记账）。 */
    private fun scanDiskOnce() {
        if (diskScanned) return
        synchronized(this) {
            if (diskScanned) return
            var bytes = 0L
            var count = 0L
            try {
                dir?.listFiles()?.forEach { f ->
                    if (f.name.endsWith(".oc")) {
                        bytes += f.length()
                        count++
                    }
                }
            } catch (ignored: Throwable) {
            }
            diskBytes.set(bytes)
            diskFiles.set(count)
            diskScanned = true
        }
    }

    /**
     * LRU 淘汰：超配额（或文件数超上限）时按 mtime 从老到新删到配额的 80%。
     * 删到 80% 而不是刚好等于配额：否则下一次写入就又超限，目录扫描会变成每次写入都做。
     */
    private fun prune(force: Boolean) {
        scanDiskOnce()
        val over = diskBytes.get() > quota || diskFiles.get() > MAX_FILES
        if (!over) return
        val now = System.currentTimeMillis()
        if (!force && now - lastPruneAt < PRUNE_INTERVAL_MS) return
        lastPruneAt = now
        try {
            val files = dir?.listFiles()?.filter { it.name.endsWith(".oc") } ?: return
            val targetBytes = quota * PRUNE_TARGET_PCT / 100
            var cur = diskBytes.get()
            var curFiles = diskFiles.get()
            val sorted = files.sortedBy { it.lastModified() }
            for (f in sorted) {
                if (cur <= targetBytes && curFiles <= MAX_FILES) break
                val len = f.length()
                if (f.delete()) {
                    cur -= len
                    curFiles--
                }
            }
            diskBytes.set(cur)
            diskFiles.set(curFiles)
        } catch (ignored: Throwable) {
        }
    }

    private fun fmtBytes(v: Long): String = when {
        v >= GB -> String.format(Locale.US, "%.2f GB", v / GB.toDouble())
        v >= MB -> String.format(Locale.US, "%.1f MB", v / MB.toDouble())
        v >= KB -> String.format(Locale.US, "%.1f KB", v / KB.toDouble())
        else -> "$v B"
    }

    private fun describe(t: Throwable): String =
        "cache refresh " + t.javaClass.simpleName + ": " + (t.message ?: "")

    companion object {
        /** 内存预算默认 64MB（见构造参数注释）。 */
        const val DEFAULT_MEMORY_BUDGET_BYTES = 64L * 1024 * 1024

        /** 下限 8MB：再低连自选 30 只 × 两个周期的 K 线都放不下。 */
        const val MIN_MEMORY_BUDGET = 8L * 1024 * 1024


        const val DEFAULT_DISK_QUOTA_BYTES = 1024L * 1024 * 1024

        /** 自动配额下限 512MB：低于这个数，连"自选 30 只 × 两个周期 K 线 + 4 天分时"都装不下。 */
        const val AUTO_QUOTA_MIN = 512L * 1024 * 1024

        /** 自动配额上限 8GB：再大有收益递减（缓存命中率在 1–2GB 就饱和），而且备份/迁移会变慢。 */
        const val AUTO_QUOTA_MAX = 8L * 1024 * 1024 * 1024


        const val AUTO_QUOTA_PCT = 15L

        /** 配额复算间隔：10 分钟（冷启算一次，之后定期跟着磁盘变化走）。 */
        const val QUOTA_REFRESH_MS = 10 * 60 * 1000L


        fun autoQuotaBytes(freeBytes: Long): Long {
            if (freeBytes <= 0L) return AUTO_QUOTA_MIN
            val pct = freeBytes / 100L * AUTO_QUOTA_PCT
            return pct.coerceIn(AUTO_QUOTA_MIN, AUTO_QUOTA_MAX)
        }

        /** 文件数上限：20000 个 × 平均 12 KB ≈ 240 MB，再大的对象靠字节配额兜住。 */
        const val MAX_FILES = 20_000L

        /** 缓存 key 首段里认得的那些数据集（与 `BundlePart`/`SourceMatrix.Api` 同一套名字，小写）。 */
        val KNOWN_DATASETS: Set<String> = setOf(
            "quotes", "indices", "trends", "bars", "breadth", "boards", "rank", "news",
            "detail", "capital", "book", "trades", "screen", "constituents", "financials", "bonds",
        )

        /** 磁盘档格式 v1（1.9.48 及之前）：`header / key / at / payload`，没有"谁给的"这一行。 */
        const val HEADER_V1 = "ceres-cache\t1"


        const val HEADER_V2 = "ceres-cache\t2"
        const val REFRESH_COOLDOWN_MS = 1_500L

        private const val KB = 1024L
        private const val MB = 1024L * 1024
        private const val GB = 1024L * 1024 * 1024

        /** 配额下限 4 MB：再小连一次 detail 的三层都装不下，没有意义。 */
        private const val MIN_QUOTA_BYTES = 4L * 1024 * 1024

        /** 每 32 次写入、最多每 2 秒检查一次是否该淘汰。 */
        private const val PRUNE_CHECK_EVERY = 32
        private const val PRUNE_INTERVAL_MS = 2_000L

        /** 淘汰目标：配额的 80%。 */
        private const val PRUNE_TARGET_PCT = 80L

        /** 读命中后最多每 5 分钟 touch 一次 mtime（招 LRU 用，别把读变成写）。 */
        private const val TOUCH_MS = 5 * 60 * 1000L
    }
}


enum class CacheKind(
    val ttlMs: Long,
    val persist: Boolean,
    val diskMaxAgeMs: Long,
    /**
     * 非交易时段要不要做磁盘/过期命中后的后台再验证。
     *
     * 收盘后到次日 09:15 之前，行情类数据再取一次只会得到同样的值（源若被限流还要付失败冷却）；
     * 所以这些类型打开本开关，交给 [CacheRevalidate] 判"盘上那份是不是已经晚于最近一次收盘"。
     * 反例（**关**）：交易日历 [CALENDAR]、`TICKER_META` 之类一年改几次的东西本来就该慢刷。
     */
    val revalidateOffHours: Boolean = false,
) {
    /** 盘口五档：最敏感，1s。不落盘（盘口落盘毫无意义）。 */
    BOOK(1_000L, false, 0L),
    /** 个股快照（quote）：1s，内存不落盘——它由 [quotes]/[QUOTES] 的批量行情兜底。 */
    SNAPSHOT(1_000L, false, 0L),
    QUOTES(3_000L, true, 2 * 60 * 60 * 1000L),
    INDICES(3_000L, true, 2 * 60 * 60 * 1000L),
    BREADTH(3_000L, true, 2 * 60 * 60 * 1000L),

    TRENDS(3_000L, true, 4 * 24 * 60 * 60 * 1000L),
    /** 详情聚合结果本身：和快照同频，1s；真正重的 K线/资讯在各自 key 上长 TTL。 */
    DETAIL(1_000L, false, 0L),
    CAPITAL(5_000L, false, 0L),
    BOARDS(15_000L, true, 24 * 60 * 60 * 1000L, revalidateOffHours = true),
    RANK(15_000L, true, 24 * 60 * 60 * 1000L, revalidateOffHours = true),
    CONSTITUENTS(15_000L, true, 24 * 60 * 60 * 1000L, revalidateOffHours = true),
    /**
     * 个股 → 所属板块反查（东财 `qt/slist?spt=3`）。
     *
     * 60s 内存：板块归属日内基本不变，但**板块涨幅（`f3`）在变**，卡 5–10 分钟会让
     * "同业对比"卡片上的板块涨幅看起来像实时值却是 10 分钟前的。60s 是"连点几次不重复打网"
     * 与"数字别太旧"的折中。
     *
     * 磁盘 1d：归属关系极端稳定（季度调整），冷启动直接有值；`Board.pct` 落盘后由
     * `readDisk0` 的 TTL 判断兜底，超过 1d 就是 miss。
     */
    BOARDS_OF(60_000L, true, 24 * 60 * 60 * 1000L),
    SCREEN(15_000L, true, 24 * 60 * 60 * 1000L),
    SEARCH(30_000L, false, 0L),

    HOT(10 * 60 * 1000L, true, 10 * 60 * 1000L),

    BARS(60 * 60 * 1000L, true, 30L * 24 * 60 * 60 * 1000L),
    /** 分钟 K（`klt` 1/5/15/30/60）：分钟级数据当天就定型、但补起来便宜，磁盘留 24 小时。 */
    BARS_MIN(60 * 60 * 1000L, true, 24L * 60 * 60 * 1000L),
    NEWS(60_000L, true, 24 * 60 * 60 * 1000L),


    FINANCIALS(6 * 60 * 60 * 1000L, true, 24 * 60 * 60 * 1000L),


    VALUATION(6 * 60 * 60 * 1000L, true, 24 * 60 * 60 * 1000L),


    CALENDAR(24 * 60 * 60 * 1000L, true, 30L * 24 * 60 * 60 * 1000L),

    /**
     * 涨停池：盘中每秒都在变（内存 60s），但收盘后就定型了，磁盘留 1 天给"晚上复盘/次日早看"。
     */
    LIMITPOOL(60_000L, true, 24 * 60 * 60 * 1000L),

    /**
     * 代码表 / 名字映射（secid ⇄ 代码 ⇄ 名称 ⇄ 拼音）：一天变几次（新股、改名），
     * 内存 24 小时、磁盘 7 天。它是"搜索结果里的名字"和"自选行标题"的来源，缺了就只能显示代码。
     */
    TICKER_META(24 * 60 * 60 * 1000L, true, 7L * 24 * 60 * 60 * 1000L),

    /**
     * 个股公告风险档（`risk/AnnounceRisk.kt`）。
     *
     * 内存 15 分钟：公告一天出几条，短线档一屏最多查 24 只，15 分钟足够"连点几次不重复打网"；
     * 磁盘留 1 天——公告是**历史事实**，不会因为过了一天就变成另一条。
     * 不落盘会更糟：重启后第一轮筛选要为 24 只票各打一次巨潮（每只 100–300ms + 首次 700KB 代码表）。
     */
    ANNOUNCE_RISK(15 * 60 * 1000L, true, 24 * 60 * 60 * 1000L),
}


const val DISK_STALE_MS = 90_000L

/**
 * 同一 key 失败后的冷却时长（对标上游 `fetchJSON` 的 `FAILURE_TTL_MS = 60_000`）。
 *
 * 上游注释的理由原样适用：一个卡住的端点在一分钟内对每个访客都**快速失败**，
 * 而不是让每个访客都付满超时。我们额外多一条：有旧值时继续发旧值（带陈旧标记）。
 */
const val FAILURE_TTL_MS = 60_000L


const val COLD_FAILURE_TTL_MS = 5_000L

/** 一行的编解码器：encode 出单行 payload，decode 反解（失败返回 null 当作没命中）。 */
class CacheCodec<T>(
    val encode: (T) -> String,
    val decode: (String) -> T?,

    val diskSafe: ((T) -> Boolean)? = null,

    val stampAged: ((T, Long) -> T)? = null,
)

/**
 * 各模型类型的行式编解码。格式极简：字段用 TAB，记录用 0x1E（RS），字符串里的
 * `\`、TAB、换行、RS 都转义——所以整份 payload 永远是单行，磁盘文件就是 4 行文本。
 */
/**
 * 缓存计数器快照（数据层 → UI 的唯一出口）。
 * 只读值对象，设置页/自检脚本拿来显示"命中多少、网络打了几次"，不需依赖 RepoCache 内部。
 */
data class CacheCounters(
    val hits: Long,
    val staleHits: Long,
    val diskHits: Long,
    val misses: Long,
    val coalesced: Long,
    val refreshes: Long,
    val refreshFails: Long,
    val entries: Int,
    val diskBytes: Long,
    val diskFiles: Long,
    val quotaBytes: Long,
    val memBytes: Long = 0L,
    val memBudgetBytes: Long = 0L,
    /** 因结果残缺（缺 name/换手/PE/涨跌停）而拒绝落盘的次数。 */
    val diskSkipped: Long = 0L,
    /** B5：同值且盘上文件仍在，跳过 encode/writeDisk/onStored 的次数。 */
    val storeSkippedSame: Long = 0L,
    /** B5：实际进入落盘路径（encode + writeDisk + onStored）的次数。 */
    val storeDiskWrites: Long = 0L,
    /** B5：解码缓存计数（来自 LocalStore，随 Cache.counters() 一并汇总）。 */
    val decodedHits: Long = 0L,
    val decodedMisses: Long = 0L,
    val decodedEvictions: Long = 0L,
    val decodedBytes: Long = 0L,
) {
    /** 真正打到网络的次数 = 同步取数 + 后台刷新（合并掉的调用不算）。 */
    val networkCalls: Long get() = misses + refreshes

    val lookups: Long get() = hits + staleHits + diskHits + misses

    val hitRate: Double
        get() = if (lookups == 0L) 0.0 else (hits + staleHits + diskHits) * 100.0 / lookups

    /** 界面上一行：`命中 42（内存 38 · 陈旧 3 · 磁盘 1）· 未命中 7 · 合并 9 · 网络 12 · 命中率 85.7%` */
    fun summary(): String {
        val rate = String.format(Locale.US, "%.1f%%", hitRate)
        return "命中 ${hits + staleHits + diskHits}（内存 $hits · 陈旧 $staleHits · 磁盘 $diskHits）" +
            " · 未命中 $misses · 合并 $coalesced · 网络 $networkCalls · 命中率 $rate"
    }
}

object CacheCodecs {

    private const val RS = '\u001E'

    /** `announceRisk` 的口径魔法（见 [announceRisk] 的注释）。 */
    private const val AR_MAGIC = "ar1"

    /**
     * `screen` codec 的口径头版本魔法。
     *
     * 单独一个常量而不是沿用 `HEADER_V2` 的原因：`HEADER_V2` 描述的是**文件外壳**（哪一代磁盘格式），
     * 而这里要区分的是**payload 内部**"有没有 `scannedFull` 这一层口径"。老 SCREEN 磁盘文件
     * （24 小时 TTL，升级前写下的）payload 是纯行情行，用新 codec 解时第一格是 secid 而不是这个魔法
     * → 解不出 → 当 miss 重取。**这就是"改落盘格式后老文件不许解成 false"的落点。**
     */
    private const val SF_MAGIC = "sf1"

    /**
     * `constituents` codec 的口径头版本魔法（见 [constituents]）。同一套思路：
     * 改落盘格式后，老文件第一格是 secid 而不是这个标记 → 解不出 → 当 miss 重取。
     */
    private const val CF_MAGIC = "cf1"

    private fun esc(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (c in s) when (c) {
            '\\' -> sb.append("\\\\")
            '\t' -> sb.append("\\t")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            RS -> sb.append("\\s")
            else -> sb.append(c)
        }
        return sb.toString()
    }

    private fun unesc(s: String): String {
        // 快路径：99% 的字段没有转义字符，直接返回原串（冷启动解 300 只行情时省下几千次 StringBuilder）
        if (s.indexOf('\\') < 0) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    '\\' -> { sb.append('\\'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    's' -> { sb.append(RS); i += 2 }
                    else -> { sb.append(n); i += 2 }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    private fun num(v: Double): String = if (v.isFinite()) v.toString() else "0.0"

    private fun row(vararg cells: String): String = cells.joinToString("\t")

    private fun rows(list: List<String>): String = list.joinToString(RS.toString())

    private fun splitRows(body: String): List<String> =
        if (body.isEmpty()) emptyList() else body.split(RS)

    private fun cells(row: String): List<String> = row.split('\t')

    private fun String.num(): Double {
        val t = if (indexOf(' ') < 0) this else trim()
        return FastDouble.parse(t) ?: 0.0
    }

    // ------------------------------------------------------------------ quotes

    /**
     * 一条行情是否"完整到可以落盘"。
     *
     * 判据刻意宽松（否则指数、停牌票都会被判残缺而丢掉磁盘档）：
     * 只要**名称、现价、成交额**都有，就认为这条腿把该给的都给了；
     * 换手/PE/涨跌停全为 0 只在**非指数**票上才说明这条腿缺字段（hithink 就是这种）。
     * 指数（`100.*`、`1.000*`、`0.399*`）天生没有换手/涨跌停，不能因此判残缺。
     */
    fun quoteDiskSafe(q: Quote): Boolean {
        if (q.name.isBlank() || q.price <= 0.0) return false
        val looksIndex = q.secid.startsWith("100.") || q.secid.startsWith("1.000") || q.secid.startsWith("0.399")
        if (looksIndex) return true
        val hasAnyDetail = q.turnover > 0.0 || q.pe != 0.0 || q.pb != 0.0 || q.limitUp > 0.0 || q.limitDown > 0.0
        return hasAnyDetail
    }

    val quotes: CacheCodec<List<Quote>> = CacheCodec(
        diskSafe = { list -> list.all { quoteDiskSafe(it) } },
        stampAged = { list, at -> list.map { if (it.stale) it else it.copy(stale = true, quoteAt = at) } },
        encode = { list ->
            rows(
                list.map { q ->
                    row(
                        esc(q.secid), esc(q.code), esc(q.name),
                        num(q.price), num(q.prevClose), num(q.open), num(q.high), num(q.low),
                        num(q.volume), num(q.amount), num(q.turnover), num(q.pe), num(q.pb),
                        num(q.marketCap), num(q.floatCap), num(q.amplitude),
                        num(q.limitUp), num(q.limitDown), q.suspended.toString(),
                        // 20 列（1.9.5）：净流入（元，0 = 源不给）。老缓存行只有 19 列，
                        // 解码按 c.size >= 19 兼容，缺列时用 0 —— 不会因为升级后旧文件而全丢。
                        num(q.netInflow),
                        // 21/22 列（2026-11-25）：陈旧标记也要落盘，否则"stale 的值写进去、读回来变新鲜"。
                        q.stale.toString(), q.quoteAt.toString(),
                        // 23 列（2026-11-26，B1）：成交量单位也要落盘。不落盘的后果很具体——
                        // 港美报价缓存读回来会被当成"手"，同一只票热启一次单位就翻 100 倍。
                        q.volumeUnit.name,
                        // 24/25 列（2026-11-26）：52 周高低（源给的）。不落盘会让"离线首帧"把
                        // 这两格显示成 0，而 0 在契约里是"源没给" —— 有数据说没有，比空白更坏。
                        num(q.weekHigh52), num(q.weekLow52),
                        // 26/27 列（2026-12-04）：期货专属的持仓量与结算价。不落盘的后果很具体 ——
                        // 期货详情页命中缓存后 `openInterest`/`settle` 恒为 0（`GlobalPartsProbe`

                        // 于是一屏真数据被读成"这个源不提供持仓量"。
                        num(q.openInterest), num(q.settle),
                        // 28/29 列（2026-12-08）：内外盘。**这是本轮最典型的一个"修好了却被缓存吃掉"**：
                        // 先在 `Tencent.parseQuotes` 里补了 f7/f8 → `tdx toQuote()` 里补了 insideLots，
                        // 但缓存编解码只到 27 列，读回来时 `if (c.size > N)` 判缺失 → 归 0，
                        // 于是 `quotes()` 命中缓存的行内外盘恒为 0，探针（走 HybridRepository）
                        // 一直是 0%，而直连 TDX 的探针却是 100% 有值 —— 两条探针打架就是缓存这一层的证据。
                        // **教训**：补任何 Quote 字段，必须同时改 ①各腿解析 ②缓存 encode/decode ③骨架 encode/decode。
                        num(q.insideVolume), num(q.outsideVolume),
                        // 30 列（2026-12-23）：partialFields（缺失列名，逗号分隔）。不落盘的后果：
                        // 换腿报价命中缓存后缺失位丢光，UI 又把"源没给"画成 0（B-FMT-02）。
                        esc(q.partialFields.sorted().joinToString(","))
                    )
                }
            )
        },
        decode = { body ->
            splitRows(body).mapNotNull { r ->
                val c = cells(r)
                if (c.size < 19) return@mapNotNull null
                Quote(
                    secid = unesc(c[0]), code = unesc(c[1]), name = unesc(c[2]),
                    price = c[3].num(), prevClose = c[4].num(), open = c[5].num(),
                    high = c[6].num(), low = c[7].num(), volume = c[8].num(), amount = c[9].num(),
                    turnover = c[10].num(), pe = c[11].num(), pb = c[12].num(),
                    marketCap = c[13].num(), floatCap = c[14].num(), amplitude = c[15].num(),
                    limitUp = c[16].num(), limitDown = c[17].num(), suspended = c[18] == "true",
                    netInflow = if (c.size > 19) c[19].num() else 0.0,
                    stale = if (c.size > 20) c[20] == "true" else false,
                    quoteAt = if (c.size > 21) c[21].toLongOrNull() ?: 0L else 0L,
                    // 老缓存行（≤22 列）没有单位，按 HANDS —— 与升级前 A 股口径一致
                    volumeUnit = if (c.size > 22) {
                        com.ceres.data.VolumeUnit.entries.firstOrNull { it.name == c[22] }
                            ?: com.ceres.data.VolumeUnit.HANDS
                    } else com.ceres.data.VolumeUnit.HANDS,
                    // 24/25 列（2026-11-26）：52 周高低。老行缺列按 0（= 源没给）
                    weekHigh52 = if (c.size > 23) c[23].num() else 0.0,
                    weekLow52 = if (c.size > 24) c[24].num() else 0.0,
                    // 26/27 列（2026-12-04）：期货持仓量/结算价。老行缺列按 0（= 源没给）
                    openInterest = if (c.size > 25) c[25].num() else 0.0,
                    settle = if (c.size > 26) c[26].num() else 0.0,
                    // 28/29 列（2026-12-08）：内外盘。老行（≤27 列）缺列按 0（= 源没给，
                    // 与"东财不提供内外盘"同义），绝不拿 0 冒充"内外盘均衡"。
                    insideVolume = if (c.size > 27) c[27].num() else 0.0,
                    outsideVolume = if (c.size > 28) c[28].num() else 0.0,
                    // 30 列（2026-12-23）：缺失列名；老行（≤29 列）为空集。
                    partialFields = if (c.size > 29 && c[29].isNotBlank()) {
                        c[29].split(',').filter { it.isNotBlank() }.toSet()
                    } else emptySet(),
                )
            }
        }
    )

    /**
     * 条件筛选的**整份结果**（不只是行情）：`(quotes, note, scannedFull, scanned, unscanned, scanNote)`。
     *
     * 为什么必须单开一个 codec（2026-11-28，Lead 插队 P0）：筛选取样的"不全"是**这次取数的事实**，
     * 而 `CacheCodecs.quotes` 只存行情行。以前 `EastmoneyRepository.screenEx` 的 `scannedFull`
     * 是从 fetch 闭包里的局部 `notes` 推出来的，命中缓存时闭包根本不跑 → `notes` 恒空 →
     * **`scannedFull` 恒 true**，UI 会对着一条 24 小时前的缓存宣称「全市场扫描」，而实际只有
     * 240 只取样。这是 `note` 时代的同一个 P0 换了个字段名复活，根治只能把口径和值一起落盘。
     *
     * 落盘格式（`RS` 分隔的行，第一行是口径头）：
     * ```
     * sf1 \t note \t scannedFull \t scanned \t unscanned \t scanNote
     * <行情行>…（复用 [quotes] 的 26 列格式）
     * ```
     * 头里的 `sf1` 是**口径魔法**：升级前写下的老 SCREEN 文件（24h TTL）第一行是行情行、首格是 secid，
     * 对不上 → `decode` 返回 null → `readDisk0` 当 miss 重取，**不会**把"不知道"静默解成 false。
     *
     * [ScreenResult.hits] 是富轴用的大结构（每条带 reasons/missing 两组字符串），
     * 这里**故意不落盘**：读回时置空。理由——富轴那条腿（`HybridRepository.screenEx` 的 TDX 分支）
     * 不走这个缓存，而 `QuantData` 的 RANK 分支自带 `fullScan = false`；把它序列化进来会让
     * 一个 SCREEN 文件从几 KB 涨到上百 KB，换来的只是"离线时能看到上次的命中理由"。
     */
    val screen: CacheCodec<ScreenResult> = CacheCodec(
        diskSafe = { r -> r.quotes.all { quoteDiskSafe(it) } },
        stampAged = { r, at ->
            r.copy(quotes = r.quotes.map { if (it.stale) it else it.copy(stale = true, quoteAt = at) })
        },
        encode = { r ->
            val head = row(
                SF_MAGIC,
                esc(r.note ?: ""),
                r.scannedFull.toString(),
                r.scanned?.toString() ?: "",
                "",
                esc(r.scanNote ?: ""),
            )
            val body = quotes.encode(r.quotes)
            if (body.isEmpty()) head else head + RS + body
        },
        decode = { payload ->
            if (payload.isEmpty()) return@CacheCodec null
            val parts = payload.split(RS)
            val head = cells(parts[0])
            // 口径魔法对不上 = 老格式（或别的 kind 的文件）→ miss，绝不猜。
            if (head.size < 6 || head[0] != SF_MAGIC) return@CacheCodec null
            // 行情行复用同一个解码器，避免两套列定义漂移（列数改一次忘一处就是静默丢字段）。
            val quotes = if (parts.size <= 1) emptyList() else quotes.decode(parts.drop(1).joinToString(RS.toString())).orEmpty()
            ScreenResult(
                quotes = quotes,
                note = unesc(head[1]).takeIf { it.isNotEmpty() },
                scannedFull = head[2] == "true",
                scanned = head[3].toIntOrNull(),
                scanNote = unesc(head[5]).takeIf { it.isNotEmpty() },
            )
        }
    )

    /**
     * 公告风险档（`risk/AnnounceRisk.kt`）。
     *
     * ```
     * ar1 \t level \t scanned \t keywords… \t note \t titles…
     * ```
     * 头里的 `ar1` 是口径魔法：`RiskLevel` 的枚举名与判定规则以后可能调整，
     * 老文件对不上就作废重取，**绝不**把老口径的 AVOID 当成新口径的结论。
     */
    val announceRisk: CacheCodec<com.ceres.data.risk.AnnounceRisk> = CacheCodec(
        encode = { r ->
            row(
                AR_MAGIC,
                r.level.name,
                r.scanned.toString(),
                esc(r.keywords.joinToString("|")),
                esc(r.note ?: ""),
                esc(r.titles.joinToString("|")),
            )
        },
        decode = { payload ->
            val head = cells(payload)
            if (head.size < 6 || head[0] != AR_MAGIC) return@CacheCodec null
            val level = runCatching { com.ceres.data.RiskLevel.valueOf(head[1]) }.getOrNull()
                ?: return@CacheCodec null
            com.ceres.data.risk.AnnounceRisk(
                level = level,
                keywords = unesc(head[3]).split('|').filter { it.isNotEmpty() },
                titles = unesc(head[5]).split('|').filter { it.isNotEmpty() },
                note = unesc(head[4]).takeIf { it.isNotEmpty() },
                scanned = head[2].toIntOrNull() ?: 0,
            )
        },
    )

    /**
     * 全量成分股（`Constituents`：行 + 总数 + 止损说明）。
     *
     * 为什么不复用 [quotes]：`total` 与 `note` 是**这次取数的口径事实**，和 `scannedFull` 同族 ——
     * 只存行的话，缓存命中时调用方拿不到总数，只能拿 `rows.size` 冒充，于是「有效 106 只 / 共 132 只」
     * 那张抬头会退化成「共 106 只」，而 106 是"PE 有值的条数"不是成分股数。
     *
     * 落盘格式（同 [screen] 的写法，第一行口径头）：
     * ```
     * cf1 \t total \t note
     * <行情行>…（复用 [quotes] 的列定义，避免两套列定义漂移）
     * ```
     * 头里的 `cf1` 是口径魔法：升级前的同名键（如果有）第一格是 secid，对不上 → miss 重取。
     */
    val constituents: CacheCodec<Constituents> = CacheCodec(
        diskSafe = { c -> c.exactMembership && c.rows.all { quoteDiskSafe(it) } },
        stampAged = { c, at ->
            c.copy(rows = c.rows.map { if (it.stale) it else it.copy(stale = true, quoteAt = at) })
        },
        encode = { c ->
            val head = row(CF_MAGIC, c.total.toString(), esc(c.note))
            val body = quotes.encode(c.rows)
            if (body.isEmpty()) head else head + RS + body
        },
        decode = { payload ->
            if (payload.isEmpty()) return@CacheCodec null
            val parts = payload.split(RS)
            val head = cells(parts[0])
            if (head.size < 3 || head[0] != CF_MAGIC) return@CacheCodec null
            val quotes = if (parts.size <= 1) emptyList()
            else quotes.decode(parts.drop(1).joinToString(RS.toString())).orEmpty()
            Constituents(
                rows = quotes,
                total = head[1].toIntOrNull() ?: -1,
                note = unesc(head[2]),
            ).takeIf { it.exactMembership }
        },
    )

    // ------------------------------------------------------------------ trends

    val trends: CacheCodec<List<TrendPoint>> = CacheCodec(
        encode = { list ->
            // 第 5 列是**这一份属于哪个交易日**（2026-12-04）。追加在末尾：旧的 4 列缓存仍可解
            // （缺列按空串 = 日期未知），否则升级后热启会把"上一场"读成"今天"。
            rows(list.map { row(esc(it.time), num(it.price), num(it.avg), num(it.volume), esc(it.day)) })
        },
        decode = { body ->
            splitRows(body).mapNotNull { r ->
                val c = cells(r)
                if (c.size < 4) return@mapNotNull null
                TrendPoint(
                    time = unesc(c[0]), price = c[1].num(), avg = c[2].num(), volume = c[3].num(),
                    day = if (c.size > 4) unesc(c[4]) else "",
                )
            }
        }
    )

    // -------------------------------------------------------------------- bars

    val bars: CacheCodec<List<Bar>> = CacheCodec(
        encode = { list ->
            // 第 8 列是单位（B11）。**追加在末尾**：旧的 7 列缓存仍可解（缺列按 HANDS），
            // 否则升级后热启会读到"港美 K 线量被当成手"的旧行。
            rows(list.map {
                row(
                    esc(it.date), num(it.open), num(it.close), num(it.high), num(it.low),
                    num(it.volume), num(it.amount), it.volumeUnit.name,
                )
            })
        },
        decode = { body ->
            splitRows(body).mapNotNull { r ->
                val c = cells(r)
                if (c.size < 7) return@mapNotNull null
                Bar(
                    date = unesc(c[0]), open = c[1].num(), close = c[2].num(), high = c[3].num(),
                    low = c[4].num(), volume = c[5].num(), amount = c[6].num(),
                    volumeUnit = com.ceres.data.VolumeUnit.entries
                        .firstOrNull { it.name == (c.getOrNull(7) ?: "") } ?: com.ceres.data.VolumeUnit.HANDS,
                )
            }
        }
    )

    // -------------------------------------------------------------------- book

    val book: CacheCodec<OrderBook> = CacheCodec(
        encode = { b ->
            fun side(levels: List<BookLevel>) =
                levels.joinToString(";") { num(it.price) + "," + num(it.volume) }
            row(side(b.bids), side(b.asks))
        },
        decode = { body ->
            val c = cells(body)
            if (c.size < 2) return@CacheCodec null
            fun side(s: String): List<BookLevel> =
                if (s.isEmpty()) emptyList()
                else s.split(';').mapNotNull { lv ->
                    val p = lv.split(',')
                    if (p.size < 2) null else BookLevel(p[0].num(), p[1].num())
                }
            OrderBook(side(c[0]), side(c[1]))
        }
    )

    // ------------------------------------------------------------------ boards

    val boards: CacheCodec<List<Board>> = CacheCodec(
        stampAged = { list, at -> list.map { if (it.stale) it else it.copy(stale = true, at = at) } },
        encode = { list ->
            rows(
                list.map {
                    row(
                        esc(it.code), esc(it.name), num(it.pct), it.upCount.toString(), it.downCount.toString(),
                        esc(it.leaderName), num(it.leaderPct), num(it.netInflow),
                        it.stale.toString(), it.at.toString(), num(it.amount),
                        // B-04：第 12 列起记代码体系；老缓存（<=11 列）按 BK 读回，向后兼容。
                        it.codeKind.name, it.boardKind?.name.orEmpty()
                    )
                }
            )
        },
        decode = { body ->
            splitRows(body).mapNotNull { r ->
                val c = cells(r)
                if (c.size < 8) return@mapNotNull null
                Board(
                    code = unesc(c[0]), name = unesc(c[1]), pct = c[2].num(),
                    upCount = c[3].toIntOrNull() ?: 0, downCount = c[4].toIntOrNull() ?: 0,
                    leaderName = unesc(c[5]), leaderPct = c[6].num(), netInflow = c[7].num(),
                    stale = if (c.size > 8) c[8] == "true" else false,
                    at = if (c.size > 9) c[9].toLongOrNull() ?: 0L else 0L,
                    amount = if (c.size > 10) c[10].num() else 0.0,
                    codeKind = if (c.size > 11) runCatching { BoardCodeKind.valueOf(c[11]) }.getOrDefault(BoardCodeKind.BK) else BoardCodeKind.BK,
                    boardKind = c.getOrNull(12)?.let { value -> BoardKind.values().firstOrNull { it.name == value } },
                )
            }
        }
    )

    // -------------------------------------------------------------------- news

    val news: CacheCodec<List<NewsItem>> = CacheCodec(
        encode = { list ->
            rows(list.map { row(esc(it.id), esc(it.title), esc(it.summary), esc(it.source), esc(it.time), esc(it.url)) })
        },
        decode = { body ->
            splitRows(body).mapNotNull { r ->
                val c = cells(r)
                if (c.size < 6) return@mapNotNull null
                NewsItem(
                    id = unesc(c[0]), title = unesc(c[1]), summary = unesc(c[2]),
                    source = unesc(c[3]), time = unesc(c[4]), url = unesc(c[5])
                )
            }
        }
    )

    // ----------------------------------------------------------------- breadth

    val breadth: CacheCodec<Breadth> = CacheCodec(
        stampAged = { b, at -> if (b.stale) b else b.copy(stale = true, at = at) },
        encode = { b ->
            row(
                b.limitDown.toString(), b.down.toString(), b.flat.toString(),
                b.up.toString(), b.limitUp.toString(), num(b.totalAmount),
                b.stale.toString(), b.at.toString()
            )
        },
        decode = { body ->
            val c = cells(body)
            if (c.size < 6) return@CacheCodec null
            Breadth(
                limitDown = c[0].toIntOrNull() ?: 0, down = c[1].toIntOrNull() ?: 0,
                flat = c[2].toIntOrNull() ?: 0, up = c[3].toIntOrNull() ?: 0,
                limitUp = c[4].toIntOrNull() ?: 0, totalAmount = c[5].num(),
                stale = if (c.size > 6) c[6] == "true" else false,
                at = if (c.size > 7) c[7].toLongOrNull() ?: 0L else 0L
            )
        }
    )

    // -------------------------------------------------------------- financials

    /**
     * 可空数值的编解码：空串 = 未披露（null）。
     * **不能**复用上面的 [num]：它把非有限值写成 "0.0"，落盘再读回来就成了"营收 0 元"这种假数据。
     */
    private fun optNum(v: Double?): String = if (v != null && v.isFinite()) v.toString() else ""

    private fun String.optNum(): Double? = FastDouble.parse(trim())

    val financials: CacheCodec<FinancialReport> = CacheCodec(
        encode = { rep ->
            val lines = ArrayList<String>(rep.rows.size + 1)
            for (r in rep.rows) {
                lines += row(
                    esc(r.period), optNum(r.revenue), optNum(r.netProfit), optNum(r.grossMargin),
                    optNum(r.roe), optNum(r.debtRatio), optNum(r.eps), optNum(r.ocf),
                )
            }
            // source 放最后一行并用 "S" 打头，省掉一套"头部+正文"的解析状态机。
            lines += row("S", esc(rep.source))
            rows(lines)
        },
        decode = { body ->
            var source = ""
            val out = ArrayList<FinancialRow>()
            for (line in splitRows(body)) {
                val c = cells(line)
                if (c.size >= 2 && c[0] == "S") {
                    source = unesc(c[1])
                    continue
                }
                if (c.size < 8) continue
                out += FinancialRow(
                    period = unesc(c[0]),
                    revenue = c[1].optNum(),
                    netProfit = c[2].optNum(),
                    grossMargin = c[3].optNum(),
                    roe = c[4].optNum(),
                    debtRatio = c[5].optNum(),
                    eps = c[6].optNum(),
                    ocf = c[7].optNum(),
                )
            }
            if (out.isEmpty()) return@CacheCodec null
            FinancialReport(out, source)
        },
    )

    // ------------------------------------------------------------------- hits

    val hits: CacheCodec<List<SearchHit>> = CacheCodec(
        encode = { list ->
            rows(list.map { row(esc(it.secid), esc(it.code), esc(it.name), esc(it.market), esc(it.pinyin)) })
        },
        decode = { body ->
            splitRows(body).mapNotNull { r ->
                val c = cells(r)
                if (c.size < 5) return@mapNotNull null
                SearchHit(secid = unesc(c[0]), code = unesc(c[1]), name = unesc(c[2]), market = unesc(c[3]), pinyin = unesc(c[4]))
            }
        }
    )
}
