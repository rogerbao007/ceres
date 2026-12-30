package com.ceres.data.local
import com.ceres.data.units.FastDouble

import com.ceres.data.Bar
import com.ceres.data.CacheCodecs
import com.ceres.data.NewsItem
import com.ceres.data.OrderBook
import com.ceres.data.Quote
import com.ceres.data.StockDetail
import com.ceres.data.StockProfile
import com.ceres.data.TrendPoint
import com.ceres.data.bond.ConvertibleBond
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong


class LocalStore(
    private val dir: File?,
    /** 这一层自己的容量上限。和 RepoCache 的 1 GiB 是同一块磁盘，但这里只放"按符号能秒查"的东西。 */
    maxBytes: Long = DEFAULT_MAX_BYTES,
    /**
     * 容量账本里的层名后缀（如 `":hk"`）。见 `RepoCache.ledgerTag` 的注释：
     * 账本按名字覆盖，四个市场都叫 `local` 时只剩最后一个，总量看着只有四分之一。
     */
    private val ledgerTag: String = "",
) {

    /**
     * 分钟级分层库（v1.7.0 需求 A）：分时按天/市场/代码分层增量落盘，收盘聚合成日线。
     *
     * 为什么挂在 [LocalStore] 上而不是独立单例：两者共用同一个目录与同一份容量配额，
     * 分开放会出现"两套预算互相看不见、一起把磁盘写满"的情况。
     */
    val vault: MinuteVault? = dir?.let { MinuteVault(it, ledgerTag = ledgerTag) }

    init {

        if (dir != null) {
            com.ceres.data.perf.CapacityLedger.register(
                "local" + ledgerTag, com.ceres.data.perf.CapacityLedger.Policy.USER, maxBytes,
            ) { usedBytes() }
        }
    }


    init {
        // 冷启动只列目录建清单（不读内容），并把 60 秒增量落盘的守护线程拉起来。
        runCatching { vault?.warmStartup() }
        runCatching { vault?.startAutoFlush() }
    }


    fun ingestTrends(secid: String, points: List<TrendPoint>, date: String? = null) {
        if (points.isEmpty()) return
        runCatching { if (date != null) vault?.ingest(secid, points, date) else vault?.ingest(secid, points) }
    }

    // ------------------------------------------------------------------ 保留期（淘汰必须真的执行）


    private fun retentionMsOfShard(shard: String): Long {
        val body = shard.substringAfterLast('/').let { raw ->
            MARKET_PREFIXES.firstOrNull { raw.startsWith(it) }?.let { raw.removePrefix(it) } ?: raw
        }
        return when {
            body.startsWith("trends:") -> if (isTodayShard(body)) Long.MAX_VALUE else TRENDS_DISK_KEEP_MS
            body.startsWith("bars:") -> BARS_DISK_KEEP_MS
            body.startsWith("quotes:") || body == "indices" ||
                body.startsWith("hot:") -> HOT_DISK_KEEP_MS
            else -> Long.MAX_VALUE
        }
    }

    /** 这个分片是不是"今天那份"（必须保留）。只有带日期的 trends 键才可能是今天。 */
    private fun isTodayShard(shard: String): Boolean {
        val body = shard.substringAfterLast('/').let { raw ->
            MARKET_PREFIXES.firstOrNull { raw.startsWith(it) }?.let { raw.removePrefix(it) } ?: raw
        }
        if (!body.startsWith("trends:")) return false
        val p = body.removePrefix("trends:").split(':')
        return p.size >= 3 && p[2] == com.ceres.data.clock.MarketClock.todayKey()
    }

    /**
     * 按保留期清理过期分片。**与"超配额"无关**，这是它和 [maybePrune] 的区别。
     *
     * 返回删掉的条数。`force=true` 时忽略 [PRUNE_INTERVAL_MS] 节流（探针与"清空缓存"用）。
     * 铁律：只动 `shards` 里已知的分片，且**绝不碰** [isTodayShard] 的那些 —— 交易时段里
     * 当日分时是首帧的唯一来源，删了就是白屏。
     */
    fun pruneExpired(force: Boolean = false): Int {
        val now = System.currentTimeMillis()
        if (!force && now - lastPruneAt < PRUNE_INTERVAL_MS) return 0
        ensureIndex()
        lastPruneAt = now
        var removed = 0
        // 顺手收掉"同票同周期更窄的 bars 残骸"（它们不进索引、也不受容量淘汰约束）。
        removed += pruneNarrowBars()
        val snapshot = shards.values.toList()
        for (m in snapshot) {
            if (isTodayShard(m.shard)) continue
            val keep = retentionMsOfShard(m.shard)
            if (keep == Long.MAX_VALUE) continue
            val age = now - m.mtime
            if (age <= keep) continue
            val len = runCatching { m.file.length() }.getOrDefault(0L)
            if (runCatching { m.file.delete() }.getOrDefault(false)) {
                bytes.addAndGet(-len)
                shards.remove(m.shard)
                symbols.entries.removeAll { it.value == m.shard }
                barWide.entries.removeAll { it.value == m.shard }
                invalidateDecoded(m.shard)
                removed++
            }
        }
        if (removed > 0) {
            compactJournal()
        }
        return removed
    }

    /**
     * 收掉同一 (secid, klt) 下比 [barWide] 登记的那份更窄的所有分片。
     *
     * 这些是历史写入留下的残骸：索引不指向它们（所以读不到），`maybePrune` 又只看总容量
     * （所以永远不会被淘汰）。实测 67 个 bars 分片里 limit=90 有 25 个、limit=240 有 27 个。
     */
    private fun pruneNarrowBars(): Int {
        var removed = 0
        for ((id, widest) in barWide.entries.toList()) {
            val cut = id.lastIndexOf('|')
            if (cut <= 0) continue
            val secid = id.substring(0, cut)
            val klt = id.substring(cut + 1)
            removed += pruneBarWidths(secid, klt.toIntOrNull() ?: continue, widest, quiet = true)
        }
        return removed
    }

    /** 分层库一行（设置页/bench 用）。 */
    /** 最近一分钟内是否有分钟级数据（bench/设置页用）。 */
    fun vaultLivePoints(secid: String): Int = runCatching { vault?.read(secid)?.size ?: 0 }.getOrDefault(0)

    fun vaultStats(): String = vault?.let { it.stats() + " · 启动清单 " + it.startupLoadMs + "ms" } ?: "分层库未启用"

    private class Meta(
        val shard: String,
        val file: File,
        val mtime: Long,
        val bytes: Long,
    )

    /** 分片 ID（= RepoCache 的 key）→ 文件与元信息。 */
    private val shards = ConcurrentHashMap<String, Meta>()

    /** 符号键（`q|1.600519` / `t|1.600519|1` …）→ 分片 ID。 */
    private val symbols = ConcurrentHashMap<String, String>()


    private val barWide = ConcurrentHashMap<String, String>()

    /** 解码缓存：同一分片在一屏里被问很多次（自选 10 行 × 每帧），别每次都解文本。 */
    /** 分时合并结果（盘上 + 分钟库）的 1 秒缓存。 */
    private val mergedMem = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<TrendPoint>>>()

    /** 盘上分时的短时内存缓存（见 [cachedTrends] 的注释）。 */
    private val trendsMem = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<TrendPoint>>>()

    /** 分片磁盘读取计数（探针判据：纯内存入口不得让它增加）。 */
    private val diskReads = AtomicLong()

    /** 盘上分时缓存多久：3 秒。够挡住"一帧问一次"，又不至于让新落盘的分时看不见。 */
    private val TRENDS_MEM_TTL_MS = 3_000L

    /**
     * B5：解码缓存改为**字节预算 LRU**（起始 16MB，硬上限 24MB），同时保留 96 条计数上限。
     * 键仍是分片名（或 `detail:$secid`）；写盘/删除/淘汰时按分片名 `invalidateDecoded` 逐项失效。
     */
    private val decoded = LinkedHashMap<String, Any>(32, 0.75f, true)
    private var decodedBytes: Long = 0L
    private var decodedBudget: Long = DECODED_BUDGET_BYTES
    private val decodedHits = AtomicLong()
    private val decodedMisses = AtomicLong()
    private val decodedEvictions = AtomicLong()


    private val mainHop: java.util.concurrent.ExecutorService? by lazy {
        Executors.newFixedThreadPool(2) { r ->
            Thread(r, "os-localhop-" + hopSeq.incrementAndGet()).apply { isDaemon = true }
        }
    }
    private val hopSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private val hops = AtomicLong()

    /** 被搬到后台的本地读次数（诊断面板用；正常应为 0，出现就说明有调用点在主线程上取同步种子）。 */
    fun mainHops(): Long = hops.get()

    /**
     * [block] 若当前在 UI 线程上，就搬到 [mainHop] 执行并等结果，否则就地执行。
     *
     * 返回 `T?` 而不是 `T`：被搬走的那次若抛异常，宁可返回"这次没读到"（调用方本来就把
     * 本地种子当可选），也不能把异常当值返回——`Unit` 之类的无值类型无处安放。
     */
    private fun <T> offMain(block: () -> T): T? {
        if (!com.ceres.data.perf.IOAudit.isUiThread(Thread.currentThread().name)) return block()
        hops.incrementAndGet()
        val pool = mainHop ?: return block()
        return try {
            pool.submit(java.util.concurrent.Callable { block() }).get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (e: Throwable) {
            null
        }
    }

    /** 无返回值的版本：只为 [ensureIndex] 这种"搬走跑一遍"的用法。 */
    private fun offMainUnit(block: () -> Unit) {
        if (!com.ceres.data.perf.IOAudit.isUiThread(Thread.currentThread().name)) return block()
        hops.incrementAndGet()
        val pool = mainHop ?: return block()
        try {
            pool.submit(java.util.concurrent.Callable { block() }).get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Throwable) {
        }
    }

    private val lock = Any()
    private val indexLoaded = AtomicBoolean(false)

    private var budget = maxBytes
    private val bytes = AtomicLong()
    private val writeCount = AtomicLong()
    private var lastPruneAt = 0L

    // 计数器（设置页/自检要看"冷启动到底读了几次盘"）
    private val hits = AtomicLong()
    private val misses = AtomicLong()
    private val writes = AtomicLong()

    /** 索引加载耗时（毫秒）。报告"冷启动 < 300ms"时要能把它单独摘出来。 */
    @Volatile
    var indexLoadMs: Long = -1
        private set

    /**
     * 分片数。**故意做成派生属性**，不是一个被赋值的字段。
     *
     * 2026-12-03 门里抓到的竞态：原来它是 `var`，只在 `ensureIndex0`/`pruneExpired`/`rebuild`
     * 里赋值；而 `warmIndexAsync()` 可能先把**空**索引加载完（当时 0 条），之后写入分片只走
     * `writeShard0`（那里也补了一次赋值，但只要有任何一条新路径忘了补就过期）。
     * 症状是"单独跑探针 22/22、进门 19/3"——诊断面板上的分片数也会跟着显示旧值。
     * 派生之后不存在"忘记更新"这种可能。
     */
    val indexShards: Int get() = shards.size

    /** 索引是"读 index.log"还是"扫目录重建"（后者只在日志丢失时发生）。 */
    @Volatile
    var indexRebuilt: Boolean = false
        private set

    // ------------------------------------------------------------------ 写（由 RepoCache/仓库调用）

    /**
     * RepoCache 落盘成功后调用：把这个 key 的 payload 登记成一个可分片读取的本地条目。
     *
     * 只登记 [SHARD_PREFIXES] 里的 key（行情/分时/K 线）——资讯、搜索、板块这类
     * "整页一次性消费"的数据不需要按 symbol 秒查，登记了只会把索引撑大。
     */
    fun onStored(key: String, payload: String) {
        val syms = symbolsOf(key) ?: return
        writeShard(key, syms, payload, System.currentTimeMillis())
    }

    /**
     * 个股详情（RepoCache 不落盘 detail，所以由仓库在成功后显式交过来）。
     *
     * **分片格式 v2（1.9.6）**：v1 是 5 行（quote/trends/bars/news/book），v2 在前面加一行版本标记、
     * 后面加两行（股息三件套 + 公司简介）。加版本行而不是只看行数，是因为 v1 的第 6 行本来不存在，
     * 将来再加第 8 行时"按行数猜格式"迟早会猜错；版本行让"读旧文件"变成一次字符串比较。
     */
    fun putDetail(detail: StockDetail) {
        val body = buildString {
            append(DETAIL_V2)
            append('\n')
            append(CacheCodecs.quotes.encode(listOf(detail.quote)))
            append('\n')
            append(CacheCodecs.trends.encode(detail.trends))
            append('\n')
            append(CacheCodecs.bars.encode(detail.bars))
            append('\n')
            append(CacheCodecs.news.encode(detail.news))
            append('\n')
            append(detail.book?.let { CacheCodecs.book.encode(it) } ?: "-")
            append('\n')
            // 第 7 行：股息（每股分红元 / 年度 / known）。全数字，不需要转义。
            append(fmtDouble(detail.dividendPerShare))
            append('\t').append(detail.dividendYear)
            append('\t').append(if (detail.dividendKnown) 1 else 0)
            append('\n')
            // 第 8 行：简介（主营业务文案里有 tab/换行，必须转义后再落盘，否则整份分片会被切碎）
            append(profileToLine(detail.profile))
        }
        writeShard("detail:" + detail.quote.secid, listOf("d|" + detail.quote.secid), body, System.currentTimeMillis())
        putDecoded("detail:" + detail.quote.secid, detail)
    }

    // ------------------------------------------------------------------ 详情分片的字段编解码

    /** 简介一行：`-` 表示没有；否则 5 个转义后的字段用 tab 连接。 */
    private fun profileToLine(p: StockProfile?): String {
        if (p == null) return "-"
        return listOf(p.fullName, p.industry, p.business, p.listDate, p.region)
            .joinToString("\t") { escField(it) }
    }

    private fun lineToProfile(line: String): StockProfile? {
        if (line == "-" || line.isEmpty()) return null
        val f = line.split('\t')
        if (f.size < 5) return null      // 半截行（旧格式/写盘中断）按"没有"处理，别抛
        return StockProfile(
            fullName = unescField(f[0]),
            industry = unescField(f[1]),
            business = unescField(f[2]),
            listDate = unescField(f[3]),
            region = unescField(f[4]),
        )
    }

    /**
     * 字段内转义。`CacheCodecs` 里那套 esc/unesc 是 private，改可见性等于动别人的文件，
     * 这里保持 4 个字符（反斜杠、tab、换行、回车）的等价实现，语义与它一致。
     */
    private fun escField(s: String): String {
        if (s.indexOf('\\') < 0 && s.indexOf('\t') < 0 && s.indexOf('\n') < 0 && s.indexOf('\r') < 0) return s
        val sb = StringBuilder(s.length + 8)
        for (c in s) when (c) {
            '\\' -> sb.append("\\\\")
            '\t' -> sb.append("\\t")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            else -> sb.append(c)
        }
        return sb.toString()
    }

    private fun unescField(s: String): String {
        if (s.indexOf('\\') < 0) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    '\\' -> { sb.append('\\'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    else -> { sb.append(c); i++ }
                }
            } else { sb.append(c); i++ }
        }
        return sb.toString()
    }

    private fun fmtDouble(v: Double): String =
        if (v == 0.0) "0" else String.format(Locale.US, "%.6f", v).trimEnd('0').trimEnd('.')

    /**
     * 解析详情分片 payload。**兼容 v1**：
     * - 首行不是版本标记 → 按 v1 的 5 行解析，股息/简介给默认值（`dividendKnown = false`）；
     * - 行数不够 → 返回 null（当作没有本地详情），绝不把第 6 行当股息去猜。
     *
     * `internal` 是为了让 preview 的探针能直接喂一段假 payload 验"旧格式不崩"。
     */
    internal fun parseDetailPayload(raw: String): StockDetail? {
        val lines = raw.split('\n')
        if (lines.isEmpty()) return null
        val v2 = lines[0] == DETAIL_V2
        val base = if (v2) 1 else 0
        if (lines.size < base + 5) return null
        val quote = CacheCodecs.quotes.decode(lines[base])?.firstOrNull() ?: return null
        var dps = 0.0
        var year = 0
        var known = false
        var profile: StockProfile? = null
        if (v2 && lines.size >= base + 7) {
            val d = lines[base + 5].split('\t')
            if (d.size >= 3) {
                dps = FastDouble.parse(d[0]) ?: 0.0
                year = d[1].toIntOrNull() ?: 0
                known = d[2] == "1"
            }
            profile = runCatching { lineToProfile(lines[base + 6]) }.getOrNull()
        }
        return StockDetail(
            quote = quote,
            trends = CacheCodecs.trends.decode(lines[base + 1]).orEmpty(),
            bars = CacheCodecs.bars.decode(lines[base + 2]).orEmpty(),
            news = CacheCodecs.news.decode(lines[base + 3]).orEmpty(),
            book = if (lines[base + 4] == "-") null else CacheCodecs.book.decode(lines[base + 4]),
            dividendPerShare = dps,
            dividendYear = year,
            dividendKnown = known,
            profile = profile,
        )
    }

    /** 转债全表（转债仓库自己有一层内存缓存，但冷启动要在本地就有内容）。 */
    fun putBonds(list: List<ConvertibleBond>) {
        if (list.isEmpty()) return
        writeShard("bonds", listOf("n|bonds"), bondCodec.encode(list), System.currentTimeMillis())
    }

    private fun writeShard(shard: String, syms: List<String>, payload: String, at: Long) =
        com.ceres.data.perf.IOAudit.track(com.ceres.data.perf.IOAudit.Kind.DISK, "local-w/" + shard.take(24)) {
            writeShard0(shard, syms, payload, at)
        }

    private fun writeShard0(shard: String, syms: List<String>, payload: String, at: Long) {
        val f = fileFor(shard) ?: return
        // 不在这里同步加载索引：repo 刚起来就可能写盘，等 100ms 的索引没必要。
        // 淘汰需要完整索引，所以只在索引已就绪时才做（否则交给后台线程加载完再淘汰）。
        warmIndexAsync()
        try {
            val prev = if (f.isFile) f.length() else 0L
            val text = HEADER + "\n" + shard + "\n" + at + "\n" + payload
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(text, Charsets.UTF_8)
            var ok = tmp.renameTo(f)
            if (!ok) {
                f.delete()
                ok = tmp.renameTo(f)
                if (!ok) tmp.delete()
            }
            if (!ok) return
            val size = f.length()
            if (prev == 0L) writes.incrementAndGet()
            bytes.addAndGet(size - prev)
            shards[shard] = Meta(shard, f, at, size)
            noteSymbols(shard, syms)
            // 同一个分片被重写（新分时/新 K 线）后，解码缓存必须失效：
            // `decodeDirect`/`decode` 按分片名缓存解码结果、写盘时不清 → `cachedTrends` 永远

        invalidateDecoded(shard)
            val ti = shard.substringAfterLast('/').indexOf("trends:")
            if (ti >= 0) {
                val p = shard.substring(shard.length - shard.substringAfterLast('/').length + ti).split(':')
                if (p.size >= 3) {
                    val memKey = p[1] + ":" + p[2]
                    trendsMem.remove(memKey)
                    mergedMem.remove("merged:" + memKey)
                }
            }
            // 冷启动第一帧要的是"上次的行情"，但行情是按批次落盘（key 含整批 secid），
            // 没法从单只 secid 反推文件名 → 额外镜像一份固定名热点文件，直读一次就够。
            if (shard.startsWith("quotes:") || shard == "indices") {
                val hotSign = if (shard == "indices") "hot:indices" else "hot:quotes"
                runCatching { mergeHot(hotSign, payload, at) }
            }
            appendJournal(shard, syms, at)
            maybePrune()
        } catch (t: Throwable) {
            // 本地库写失败就当没这层，绝不让它影响行情刷新
        }
    }

    // ------------------------------------------------------------------ 读（同步，UI 首帧用）

    /** 单只股票的本地快照（进程重启后也能立刻拿到上一次的行情）。 */
    fun cachedQuote(secid: String): Quote? =
        cachedQuotes(listOf(secid)).firstOrNull()

    /** 批量本地快照：命中几只返回几只，**不会**用空值占位（调用方按 secid 自己对齐）。 */
    fun cachedQuotes(secids: List<String>): List<Quote> {
        if (secids.isEmpty()) return emptyList()
        // ① 先试热点文件（上一次行情批次，通常就覆盖自选/指数）
        val hotAt = fileFor("hot:quotes")?.lastModified() ?: 0L
        decodeDirect("hot:quotes", CacheCodecs.quotes)?.let { list ->
            if (list.isNotEmpty()) {
                val want = secids.toHashSet()
                val out = list.filter { it.secid in want }
                if (out.size == secids.size) {
                    hits.addAndGet(out.size.toLong())
                    return aged(out, hotAt)
                }
                if (out.isNotEmpty()) {
                    // 部分命中：热点文件补齐一部分，剩下走索引
                    val rest = secids - out.map { it.secid }.toSet()
                    val more = cachedQuotesIndexed(rest)
                    hits.addAndGet(out.size.toLong())
                    return aged(out, hotAt) + more
                }
            }
        }
        return cachedQuotesIndexed(secids)
    }

    private fun cachedQuotesIndexed(secids: List<String>): List<Quote> {
        ensureIndex()
        val out = ArrayList<Quote>(secids.size)
        for (id in secids) {
            val shard = symbols["q|" + id] ?: run { misses.incrementAndGet(); null } ?: continue
            val list = decode(shard, CacheCodecs.quotes) ?: continue
            val hit = list.firstOrNull { it.secid == id } ?: continue
            hits.incrementAndGet()
            out.addAll(aged(listOf(hit), shards[shard]?.mtime ?: 0L))
        }
        return out
    }


    private fun aged(list: List<Quote>, at: Long): List<Quote> {
        val now = System.currentTimeMillis()
        val fresh = at > 0L && now - at <= CACHED_FRESH_MS
        if (fresh) return list
        return list.map { if (it.stale) it else it.copy(stale = true, quoteAt = at) }
    }

    /**
     * 分时（同步、可在首帧直接调）。
     *
     * v1.7.0 起，当日分时会和分钟库 [MinuteVault] 合并：分层库每 60 秒落增量，
     * 内存里还留着"最后一次落盘之后"的点，所以这里能拿到**最近一分钟内**的数据 ——
     * 这是"先用本地数据出画面、再立刻刷新"的前提（否则首帧永远是 1 分钟前的旧点）。
     */
    fun cachedTrends(secid: String, days: Int = 1): List<TrendPoint> {
        // 盘上那部分单独做 3 秒内存缓存：解码 242 个点在这台 NAS 上要 15–22ms（文件页 + 字符串切分），
        // 而分时轮询一秒一次、每帧都可能问一次 —— 每次都解码等于把"本地命中"做成了"本地也慢"。
        // 只缓存盘上那份，分钟库（vault）的增量仍然实时合并，所以不会把新点挡在外面。
        val memKey = secid + ":" + days
        val now = System.currentTimeMillis()
        // 最前面就查合并缓存：分钟库读盘（vault.read）才是那 15–20ms 的来源，
        // 放到后面查等于每次都白读一遍盘（这轮实测就是靠这个把 17ms 压到 <1ms）。
        val mergedKey = "merged:" + memKey
        mergedMem[mergedKey]?.takeIf { now - it.first <= 1_000L }?.let { return it.second }
        val cachedDisk = trendsMem[memKey]?.takeIf { now - it.first <= TRENDS_MEM_TTL_MS }?.second
        val disk = cachedDisk
            ?: decodeDirect(TrendsKey.of(secid, days), CacheCodecs.trends)?.takeIf { it.isNotEmpty() }
            ?: run {
                ensureIndex()
                val shard = symbols["t|" + secid + "|" + days + "|" + com.ceres.data.clock.MarketClock.todayKey()]
                if (shard == null) null else decode(shard, CacheCodecs.trends)?.takeIf { it.isNotEmpty() }
            }
        if (disk != null) trendsMem[memKey] = now to disk
        val live = if (days == 1) runCatching { vault?.read(secid) }.getOrNull() else null
        val trendingNow = isTrending(days)
        if (live.isNullOrEmpty()) {
            // 分钟库还没有这一天（刚冷启/刚清缓存）时用盘上值。注意这里的 `disk` 只可能来自**带日期的键**
            // （见 `TrendsKey`），也就是"今天早些时候存的那份"，不是昨天的整日 —— 这也是把
            // "交易时段一律不给盘上值"那条临时护栏撤掉的原因：键带了日期之后，盘上值不再有跨天风险，
            // 撤掉它才不会让分钟库没建好时首帧凭空变空白。
            if (disk != null) hits.incrementAndGet()
            return disk ?: emptyList()
        }
        if (disk.isNullOrEmpty()) {
            if (live.isNotEmpty()) mergedMem[mergedKey] = now to live
            return live
        }
        // 合并：分钟号为键，分钟库优先（它更新）
        //
        // **但交易时段里不能合**：`TrendPoint.time` 只有 "09:31" 这种时刻，**没有日期**，所以盘上那份
        // 分时可能是**昨天**的整日（241 点、一直到 15:00）。按 time 合并的结果是「今天的上午 +

        // 判据：分钟库（vault）里只有今天的点，所以交易时段（含集合竞价）**直接信 vault**，
        // 盘上那份此时只可能更旧。非交易时段才允许合并/回退到盘上值（那时曲线本来不再变）。
        val trading = trendingNow
        hits.incrementAndGet()
        val out = mergeTrends(disk, live, trending = days == 1 && trading)
        mergedMem[mergedKey] = now to out
        return out
    }

    /**
     * A-13a：分时的**纯内存**读取入口（组合期 / 主线程同步调用）。
     *
     * 只查 `mergedMem`（1s 合并缓存）与 `trendsMem`（3s 盘上分时缓存），不读盘、不解码、
     * 不碰分钟库 vault（vault.read 是 15–20ms 的磁盘读）。未命中返回空表；调用方在
     * suspend block 里再走 [cachedTrends] 做磁盘补齐，随后这里即可命中内存结果。
     */
    fun cachedTrendsMemory(secid: String, days: Int = 1): List<TrendPoint> {
        val memKey = secid + ":" + days
        val now = System.currentTimeMillis()
        mergedMem["merged:" + memKey]?.takeIf { now - it.first <= 1_000L }?.let { return it.second }
        trendsMem[memKey]?.takeIf { now - it.first <= TRENDS_MEM_TTL_MS }?.let { return it.second }
        return emptyList()
    }

    /** A-13a 探针：实际 readText 的分片读取次数（仅磁盘路径递增）。 */
    fun diskReadCount(): Long = diskReads.get()

    /** 这条曲线此刻是否还在变（决定能不能用盘上那份旧分时）。 */
    private fun isTrending(days: Int): Boolean {
        if (days != 1) return false
        return runCatching {
            when (com.ceres.data.clock.MarketClock.sessionState().session) {
                com.ceres.data.clock.MarketClock.Session.TRADING,
                com.ceres.data.clock.MarketClock.Session.CALL_AUCTION,
                com.ceres.data.clock.MarketClock.Session.AUCTION_GAP,
                com.ceres.data.clock.MarketClock.Session.LUNCH_BREAK,
                -> true
                else -> false
            }
        }.getOrDefault(false)
    }


    internal fun mergeTrends(
        disk: List<TrendPoint>?,
        live: List<TrendPoint>?,
        trending: Boolean,
    ): List<TrendPoint> {
        if (live.isNullOrEmpty()) return disk ?: emptyList()
        if (trending) return live
        if (disk.isNullOrEmpty()) return live
        val merged = java.util.TreeMap<String, TrendPoint>()
        for (p in disk) merged[p.time] = p
        for (p in live) merged[p.time] = p
        return merged.values.toList()
    }

    fun cachedBars(secid: String, klt: Int = 101): List<Bar> {
        // 分片名带 limit，而实际宽度是"调用方要多少就写多少"（真机上出现过 3/6/20/32/40/60/90/120/240/500）。
        // 必须**从宽到窄**试：旧顺序 `[120,60,250,500]` 在同时存在 60 与 240 时会先命中 60，

        // 列表按实测量到的宽度降序写死，新增宽度只会让"漏命中"而不是"命错"，后者更危险。
        for (limit in BAR_READ_WIDTHS) {
            decodeDirect("bars:$secid:$klt:$limit", CacheCodecs.bars)?.let { list ->
                if (!list.isNullOrEmpty()) {
                    hits.incrementAndGet()
                    return list
                }
            }
        }
        ensureIndex()
        // 索引里只登记**最宽**的那份（见 barWide）：同一票同周期曾有 60/90/120/240/500 五份并存，
        // 按 `b|secid|klt` 查会随机命中其中之一，于是"要 240 根拿到 60 根"。
        val shard = barShardOf(secid, klt) ?: return emptyList()
        return decode(shard, CacheCodecs.bars) ?: emptyList()
    }

    /** 读一份 K 线：优先索引里最宽的那份，其次旧的三段键（迁移期兜底）。 */
    private fun barShardOf(secid: String, klt: Int): String? =
        barWide["$secid|$klt"] ?: symbols["b|" + secid + "|" + klt]

    /**
     * 把 `bars:<secid>:<klt>:*` 的**所有宽度**都清掉（除了刚写的这份）。
     *
     * 为什么要清：写入方可能有十几种宽度（60/90/120/240/500），每写一次就多一个分片、
     * 而索引只留最宽的一个 —— 窄的那份从此既读不到（索引不指向它）也不被淘汰
     * （`maybePrune` 只看总容量，真机 0.8% 占用下永不触发）。实测 67 个 bars 分片里
     * limit=90 有 25 个、limit=240 有 27 个，大多数是这种"写了就忘"的残骸。
     *
     * `keepShard` 为 null 时全清；否则只删比它更窄的。
     */
    fun pruneBarWidths(secid: String, klt: Int, keepShard: String?, quiet: Boolean = false): Int {
        ensureIndex()
        val body = "bars:$secid:$klt:"
        var removed = 0
        for (m in shards.values.toList()) {
            val b = bodyOf(m.shard)
            if (!b.startsWith(body)) continue
            if (keepShard != null) {
                // 只留最宽的那份时，绝不把比它更宽的那份当窄的删掉
                val w = b.removePrefix(body).toIntOrNull() ?: continue
                val keepW = bodyOf(keepShard).removePrefix(body).toIntOrNull() ?: -1
                if (w > keepW) continue
                if (m.shard == keepShard) continue
            }
            val len = runCatching { m.file.length() }.getOrDefault(0L)
            if (runCatching { m.file.delete() }.getOrDefault(false)) {
                bytes.addAndGet(-len)
                shards.remove(m.shard)
                invalidateDecoded(m.shard)
                removed++
            }
        }
        if (removed > 0 && !quiet) {
            compactJournal()
        }
        return removed
    }

    /**
     * 本地详情：优先用 [putDetail] 存的整份；没有就用行情/分时/K 线拼一份
     * （资讯、盘口缺失，[StockDetail] 里给空值 —— 界面先有内容，网络回来再补）。
     */
    fun cachedDetail(secid: String): StockDetail? {
        val cacheKey = "detail:$secid"
        decodedGet<StockDetail>(cacheKey)?.let {
            hits.incrementAndGet()
            return it
        }
        // 直读优先：分片名可从 secid 推出来，不需要索引
        readShardDirect("detail:$secid")?.let { raw ->
            parseDetailPayload(raw)?.let {
                putDecoded(cacheKey, it)
                hits.incrementAndGet()
                return it
            }
        }
        ensureIndex()
        symbols["d|" + secid]?.let { shard ->
            val raw = readShard(shard) ?: return@let
            parseDetailPayload(raw)?.let {
                putDecoded(cacheKey, it)
                hits.incrementAndGet()
                return it
            }
        }
        val quote = cachedQuote(secid) ?: return null
        return StockDetail(
            quote = quote,
            trends = cachedTrends(secid, 1),
            bars = cachedBars(secid, 101),
            book = symbols["bk|" + secid]?.let { decode(it, CacheCodecs.book) },
            news = emptyList(),
        )
    }

    fun cachedBonds(): List<ConvertibleBond> {
        decodeDirect("bonds", bondCodec)?.let { list ->
            if (!list.isNullOrEmpty()) {
                hits.incrementAndGet()
                return list
            }
        }
        ensureIndex()
        val shard = symbols["n|bonds"] ?: return emptyList()
        return decode(shard, bondCodec) ?: emptyList()
    }

    // ------------------------------------------------------------------ 运维

    /**
     * 热点行情文件：把每次落盘的行情批次**合并**进去（自选/指数/异动是不同批次，
     * 只留最后一次的话，冷启动问别的批次就等于没缓存）。上限 [HOT_MAX] 只，最旧的先丢。
     */
    private fun mergeHot(sign: String, payload: String, at: Long) {
        val fresh = CacheCodecs.quotes.decode(payload).orEmpty()
        if (fresh.isEmpty()) return
        val merged = LinkedHashMap<String, Quote>(256)
        // 先放旧的（保持"最近写的在后面"，裁剪时从头部丢）
        decodeDirect(sign, CacheCodecs.quotes).orEmpty().forEach { merged[it.secid] = it }
        fresh.forEach { merged[it.secid] = it }
        while (merged.size > HOT_MAX) {
            val first = merged.keys.firstOrNull() ?: break
            merged.remove(first)
        }
        val text = CacheCodecs.quotes.encode(merged.values.toList())
        fileFor(sign)?.writeText(HEADER + "\n" + sign + "\n" + at + "\n" + text, Charsets.UTF_8)
        invalidateDecoded(sign)
    }

    /** 后台把索引加载好（首帧只靠直读，索引是给统计/淘汰/转债全表用的）。 */
    fun warmIndexAsync() {
        if (indexLoaded.get()) return
        // 走 os-local 池（上限 2）：索引加载是纯磁盘活，别占网络线程
        runCatching {
            com.ceres.data.perf.Pools.localPool.execute {
                runCatching { ensureIndex() }
                // 索引就绪后立刻按保留期清一次：这是 [pruneExpired] 的**唯一生产挂载点**。
                // 为什么挂在"索引刚建好"而不是每次写盘：`writeShard` 已经调过 `maybePrune`
                // （只管超配额），而保留期淘汰是"与占用无关的定期清理"，一个进程生命周期里
                // 做一次就够（一次覆盖上一次运行留下的陈货）。没有这条挂载，`pruneExpired`
                // 就只是一支只有探针会调的 API —— 那正是本轮要消灭的"造好了没车"。
                runCatching { pruneExpired(force = true) }
            }
        }
    }

    fun stats(): String {
        ensureIndex()
        val mb = String.format(Locale.US, "%.1f", bytes.get() / 1048576.0)
        val cap = String.format(Locale.US, "%.0f", budget / 1048576.0)
        val total = hits.get() + misses.get()
        val rate = if (total == 0L) "0.0%" else String.format(Locale.US, "%.1f%%", hits.get() * 100.0 / total)
        val dmb = String.format(Locale.US, "%.1f", decodedCacheBytes() / 1048576.0)
        return "本地库：已用 $mb MB / 上限 $cap MB · 分片 $indexShards 个 · 符号 ${symbols.size} 条" +
            " · 命中 ${hits.get()} 未命中 ${misses.get()}（$rate）· 写 ${writes.get()} 次" +
            " · 解码缓存 $dmb MB/${decodedCacheSize()} 条（命中 ${decodedHits.get()} 未命中 ${decodedMisses.get()}" +
            " 淘汰 ${decodedEvictions.get()} · 读盘 ${diskReads.get()}）" +
            " · 索引 ${if (indexLoadMs < 0) "未加载" else "${indexLoadMs}ms"}" +
            if (indexRebuilt) "（扫目录重建）" else ""
    }

    /** 清空本地库，返回释放的字节数。 */
    fun clear(): Long {
        ensureIndex()
        var freed = 0L
        for (m in shards.values.toList()) {
            val len = m.file.length()
            if (m.file.delete()) freed += len
        }
        shards.clear()
        symbols.clear()
        trendsMem.clear()
        mergedMem.clear()
        clearDecoded()
        bytes.set(0)
        indexFile().delete()
        return freed
    }

    fun setBudget(v: Long) {
        budget = v.coerceAtLeast(MIN_BUDGET)
    }

    fun usedBytes(): Long = bytes.get()

    /** 丢掉解码缓存（内存紧张时的最后一档回收：只丢内存里解出来的对象，文件不动）。 */
    fun dropDecodedCache(): Int {
        synchronized(decoded) {
            val n = decoded.size
            if (n > 0) decodedEvictions.addAndGet(n.toLong())
            clearDecodedLocked()
            return n
        }
    }

    /** 丢掉索引（省内存；下次统计/淘汰会重新加载，直读路径不受影响）。 */
    fun dropIndex(): Int {
        if (!indexLoaded.get()) return 0
        val n = shards.size
        shards.clear()
        symbols.clear()
        barWide.clear()
        clearDecoded()
        indexLoaded.set(false)
        indexLoadMs = -1
        return n
    }

    fun decodedCacheSize(): Int = synchronized(decoded) { decoded.size }

    /** B5 探针/账本：解码缓存当前估算字节。 */
    fun decodedCacheBytes(): Long = synchronized(decoded) { decodedBytes }

    fun decodedHits(): Long = decodedHits.get()
    fun decodedMisses(): Long = decodedMisses.get()
    fun decodedEvictions(): Long = decodedEvictions.get()

    /** 探针用：缩小预算以验证 LRU 字节上限（不越过 24MB 硬上限）。 */
    fun setDecodedBudgetForProbe(bytes: Long) {
        synchronized(decoded) {
            decodedBudget = bytes.coerceIn(0L, DECODED_HARD_CAP_BYTES)
            trimDecodedLocked()
        }
    }

    internal fun decodedBudgetForProbe(): Long = synchronized(decoded) { decodedBudget }

    private fun estimateDecodedBytes(v: Any): Long = when (v) {
        is StockDetail -> 2_048L + v.trends.size * 200L + v.bars.size * 160L +
            v.news.size * 320L + 320L
        is List<*> -> {
            val n = v.size.toLong()
            when (v.firstOrNull()) {
                is TrendPoint -> 64L + n * 200L
                is Quote -> 64L + n * 320L
                is Bar -> 64L + n * 160L
                else -> 64L + n * 160L
            }
        }
        is Map<*, *> -> 64L + v.size * 128L
        else -> 512L
    }

    private fun invalidateDecoded(shard: String) {
        synchronized(decoded) {
            decoded.remove(shard)?.let { decodedBytes -= estimateDecodedBytes(it) }
            if (decodedBytes < 0L) decodedBytes = 0L
        }
    }

    private fun clearDecodedLocked() {
        decoded.clear()
        decodedBytes = 0L
    }

    private fun clearDecoded() {
        synchronized(decoded) { clearDecodedLocked() }
    }

    private fun trimDecodedLocked() {
        while (decoded.isNotEmpty() && (decoded.size > DECODE_CACHE || decodedBytes > decodedBudget)) {
            val it = decoded.entries.iterator()
            val eldest = it.next()
            decodedBytes -= estimateDecodedBytes(eldest.value)
            it.remove()
            decodedEvictions.incrementAndGet()
        }
        if (decodedBytes < 0L) decodedBytes = 0L
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> decodedGet(key: String): T? = synchronized(decoded) {
        val v = decoded[key] as? T
        if (v != null) decodedHits.incrementAndGet() else decodedMisses.incrementAndGet()
        v
    }

    private fun putDecoded(key: String, value: Any) {
        val bytes = estimateDecodedBytes(value)
        synchronized(decoded) {
            decoded.remove(key)?.let { decodedBytes -= estimateDecodedBytes(it) }
            if (bytes > DECODED_HARD_CAP_BYTES) return
            decoded[key] = value
            decodedBytes += bytes
            trimDecodedLocked()
        }
    }

    // ------------------------------------------------------------------ 内部

    /** 分片目录只解析一次（冷启动时索引里几千条都要拼路径，每条 stat 两次会白白多花上百毫秒）。 */
    @Volatile
    private var shardDir: File? = null

    private fun fileFor(shard: String): File? {
        val local = shardDir ?: run {
            val d = dir ?: return null
            val l = File(d, SUB)
            if (!l.isDirectory && !l.mkdirs()) return null
            shardDir = l
            l
        }
        return File(local, "s" + Integer.toHexString(shard.hashCode()) + ".lc")
    }

    private fun indexFile(): File = File(dir ?: File(System.getProperty("java.io.tmpdir") ?: "."), SUB + ".log")

    /**
     * 索引加载：优先读 index.log（顺序读，不 stat 上千文件）；
     * 日志不在时扫目录重建（只在日志被删/首次升级时发生，成本一次性）。
     */
    private fun ensureIndex() = offMainUnit { ensureIndex0() }

    private fun ensureIndex0() {
        if (indexLoaded.get()) return
        synchronized(this) {
            if (indexLoaded.get()) return
            val t0 = System.nanoTime()
            val log = indexFile()
            if (log.isFile) {
                try {
                    log.forEachLine { line ->
                        val p = line.split('\t')
                        if (p.size >= 4 && p[0] == "S") {
                            val shard = p[2]
                            noteSymbols(shard, listOf(p[1]))
                            if (!shards.containsKey(shard)) {
                                fileFor(shard)?.let { f ->
                                    // 字节数直接取日志里的（避免冷启动对每个分片 stat 一次：
                                    // 900 个分片在机械盘/NAS 上逐个 length() 要几十毫秒）
                                    val size = p.getOrNull(4)?.toLongOrNull() ?: f.length()
                                    val at = p[3].toLongOrNull() ?: 0L
                                    if (size > 0) {
                                        shards[shard] = Meta(shard, f, at, size)
                                        bytes.addAndGet(size)
                                    }
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    rebuild()
                }
            } else {
                rebuild()
            }
            // 日志与磁盘对账（2026-12-02 实测出来的自毁）：
            //
            // `compactJournal()` 是按**当前内存 symbols** 重写整份日志的。只要内存里只有一部分
            // 分片（例如某次只加载了 2 条就判了 `indexLoaded`），一次 compaction 就会把其余
            // 690 条的登记**永久抹掉** —— 实测 `local/` 有 692 个 .lc、`local.log` 只剩 2 行，
            // 那 4.9MB 从此既读不到（`symbols` 查不到就返回 null）也删不掉（`maybePrune` 只遍历
            // `shards`）。所以加载结束时补一遍"磁盘有、索引没有"的扫描：只为补齐索引，
            // 代价是一次 listFiles + 每个孤儿读前两行。
            adoptOrphans()
            indexLoadMs = (System.nanoTime() - t0) / 1_000_000
            indexLoaded.set(true)
            maybePrune(force = false)
        }
    }


    private fun adoptOrphans(): Int {
        val d = dir?.let { File(it, SUB) } ?: return 0
        val files = runCatching { d.listFiles() }.getOrNull() ?: return 0
        var adopted = 0
        for (f in files) {
            if (f.isDirectory) continue
            if (!f.name.endsWith(".lc")) continue
            val size = runCatching { f.length() }.getOrDefault(0L)
            if (size <= 0L) continue
            val (shard, at) = runCatching {
                f.bufferedReader(Charsets.UTF_8).use { r ->
                    val header = r.readLine() ?: return@use null
                    if (header != HEADER) return@use null
                    val shard = r.readLine() ?: return@use null
                    // 第一行是 header，说明我们**没**真正读过内容；只有 header 对得上才算自家文件。
                    // `HEADER` 是 `"L1"` 这类短串，撞上的概率可以忽略；宁可漏收养也不违法读。
                    if (shard.isEmpty()) return@use null
                    shard to (r.readLine()?.toLongOrNull() ?: f.lastModified())
                }
            }.getOrNull() ?: continue
            if (shards.containsKey(shard)) continue
            shards[shard] = Meta(shard, f, at, size)
            bytes.addAndGet(size)
            noteSymbols(shard, symbolsOf(shard))
            adopted++
        }
        if (adopted > 0) {
            // 补上来的条目要落回日志，否则下一次 compaction 又把它们抹掉（闭环）。
            compactJournal()
        }
        return adopted
    }

    /**
     * 把"分片名 → 符号"写进索引，`bars` 走"只留最宽"的规则（见 [barWide]）。
     *
     * 所有写入索引的地方都必须经过这里，而不是直接 `symbols[s] = shard`：
     * 2026-12-02 的实测坑正是"七个写入点各写各的"，`bars` 于是只记得最后那份。
     */
    private fun noteSymbols(shard: String, rawSyms: List<String>?) {
        val syms = rawSyms ?: return
        val body = bodyOf(shard)
        if (body.startsWith("bars:")) {
            val p = body.removePrefix("bars:").split(':')
            if (p.size >= 3) {
                val id = p[0] + "|" + p[1]
                // 2026-12-29 修（GlobalPrefetchProbe 红：cachedBars=0）：
                // 港美 K 线键的第三段是**单位版本** `u2s`（`hk:bars:116.00700:101:u2s`，见
                // GlobalRepository.barsCacheKey），不是宽度。旧写法 `p[2].toIntOrNull() ?: return`
                // 在登记 symbols 之前就返回 → 港美 bars 从不进索引 → `cachedBars()` 恒空
                // （预取明明跑成功）。版本段没有宽度含义，按"最宽"（Int.MAX_VALUE）参与 barWide 比较。
                fun widthOf(seg: String?): Int =
                    seg?.toIntOrNull() ?: if (seg == BARS_VERSION_SUFFIX) Int.MAX_VALUE else -1
                val width = widthOf(p[2])
                if (width < 0) return
                val cur = barWide[id]
                val curWidth = cur?.let { widthOf(bodyOf(it).removePrefix("bars:").split(':').getOrNull(2)) } ?: -1
                // 更窄的来了：不登记（读路径从最宽那份切片就能拿到它）
                if (width < curWidth) return
                barWide[id] = shard
            }
        }
        for (s in syms) symbols[s] = shard
    }

    /** 剥掉已知市场前缀（`cn:`/`hk:`/`us:`/`fut:`）后的分片正文。 */
    private fun bodyOf(shard: String): String = shard.substringAfterLast('/').let { raw ->
        MARKET_PREFIXES.firstOrNull { raw.startsWith(it) }?.let { raw.removePrefix(it) } ?: raw
    }

    /** 扫目录重建索引：每个文件读前 3 行（header/shard/mtime），再按 key 反推符号。 */
    private fun rebuild() {
        indexRebuilt = true
        val d = dir?.let { File(it, SUB) } ?: return
        val files = d.listFiles() ?: return
        for (f in files) {
            if (!f.name.endsWith(".lc")) continue
            try {
                f.bufferedReader(Charsets.UTF_8).use { r ->
                    val header = r.readLine() ?: return@use
                    if (header != HEADER) return@use
                    val shard = r.readLine() ?: return@use
                    val at = r.readLine()?.toLongOrNull() ?: f.lastModified()
                    val size = f.length()
                    shards[shard] = Meta(shard, f, at, size)
                    bytes.addAndGet(size)
                    val syms = symbolsOf(shard)
                    // 统一走 noteSymbols：它同时维护 barWide（只留最宽那份），直接写 symbols 会漏掉。
                    if (syms != null) noteSymbols(shard, syms)
                }
            } catch (t: Throwable) {
            }
        }
        // 重建后立刻重写日志，下次冷启动就不用再扫
        for ((shard, m) in shards) appendJournal(shard, symbolsOf(shard).orEmpty(), m.mtime)
    }

    private fun appendJournal(shard: String, syms: List<String>, at: Long) {
        try {
            val log = indexFile()
            log.parentFile?.mkdirs()
            val size = shards[shard]?.bytes ?: fileFor(shard)?.length() ?: 0L
            log.appendText(buildString {
                for (s in syms) {
                    append("S\t").append(s).append('\t').append(shard).append('\t').append(at)
                        .append('\t').append(size).append('\n')
                }
            }, Charsets.UTF_8)
            // 日志行数远远多于索引条目时压一次（追加写会无限长，压缩=按当前内存索引重写）
            if (writeCount.incrementAndGet() % COMPACT_EVERY == 0L) compactJournal()
        } catch (t: Throwable) {
        }
    }

    private fun compactJournal() {
        // 索引还没加载时 compaction 只会写出半截日志（把别的分片全丢掉）—— 必须挡掉
        if (!indexLoaded.get()) return
        try {
            val log = indexFile()
            val tmp = File(log.parentFile, log.name + ".tmp")
            tmp.writeText(buildString {
                for (s in symbols.entries.toList()) {
                    val shard = s.value
                    val m = shards[shard] ?: continue
                    append("S\t").append(s.key).append('\t').append(shard).append('\t').append(m.mtime)
                        .append('\t').append(m.bytes).append('\n')
                }
            }, Charsets.UTF_8)
            if (!tmp.renameTo(log)) {
                log.delete()
                if (!tmp.renameTo(log)) tmp.delete()
            }
        } catch (t: Throwable) {
        }
    }

    /** 直读 + 解码缓存（同一屏里自选 10 行会被问很多次，解一次就够）。 */
    private fun <T> decodeDirect(shard: String, codec: com.ceres.data.CacheCodec<T>): T? {
        decodedGet<T>(shard)?.let { return it }
        val raw = readShardDirect(shard) ?: return null
        val v = try {
            codec.decode(raw)
        } catch (t: Throwable) {
            null
        } ?: return null
        putDecoded(shard, v)
        return v
    }

    private fun <T> decode(shard: String, codec: com.ceres.data.CacheCodec<T>): T? {
        decodedGet<T>(shard)?.let { return it }
        val raw = readShard(shard) ?: return null
        val v = try {
            codec.decode(raw)
        } catch (t: Throwable) {
            null
        } ?: return null
        putDecoded(shard, v)
        return v
    }

    /** 读一个分片的 payload（第 4 行）；文件没了就把索引项清掉。 */
    /**
     * 直读分片（不碰索引）：详情/分时/K线/盘口/转债/热点行情的分片名都可以从参数推出来，
     * 冷启动时省掉整个索引加载 —— 这是"进程重启首帧 < 5ms"的关键。
     */
    private fun readShardDirect(shard: String): String? = offMain { readShardDirect0(shard) }

    private fun readShardDirect0(shard: String): String? {
        val f = fileFor(shard) ?: return null
        if (!f.isFile) return null
        diskReads.incrementAndGet()
        return try {
            val lines = f.readText(Charsets.UTF_8).split('\n', limit = 4)
            if (lines.size < 4 || lines[0] != HEADER || lines[1] != shard) return null
            val now = System.currentTimeMillis()
            if (now - f.lastModified() > TOUCH_MS) f.setLastModified(now)
            lines[3]
        } catch (t: Throwable) {
            null
        }
    }

    private fun readShard(shard: String): String? = offMain {
        com.ceres.data.perf.IOAudit.track(com.ceres.data.perf.IOAudit.Kind.DISK, "local-r/" + shard.take(24)) {
            readShard0(shard)
        }
    }

    private fun readShard0(shard: String): String? {
        val m = shards[shard] ?: return null
        diskReads.incrementAndGet()
        return try {
            val text = m.file.readText(Charsets.UTF_8)
            val lines = text.split('\n', limit = 4)
            if (lines.size < 4 || lines[0] != HEADER || lines[1] != shard) {
                shards.remove(shard)
                return null
            }
            // 读命中即"最近使用"：只按 5 分钟粒度 touch，避免读一次写一次盘
            val now = System.currentTimeMillis()
            if (now - m.file.lastModified() > TOUCH_MS) m.file.setLastModified(now)
            lines[3]
        } catch (t: Throwable) {
            shards.remove(shard)
            null
        }
    }


    private fun maybePrune(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && bytes.get() <= budget) return
        if (!force && now - lastPruneAt < PRUNE_INTERVAL_MS) return
        lastPruneAt = now
        val target = (budget * 80 / 100)
        val sorted = shards.values.sortedBy { it.mtime }
        for (m in sorted) {
            if (bytes.get() <= target) break
            val len = m.file.length()
            if (m.file.delete()) {
                bytes.addAndGet(-len)
                shards.remove(m.shard)
                symbols.entries.removeAll { it.value == m.shard }
                barWide.entries.removeAll { it.value == m.shard }
                invalidateDecoded(m.shard)
            }
        }
        compactJournal()
    }

    // ------------------------------------------------------------------ 键解析

    /** 从一个 RepoCache key 反推它包含哪些符号；返回 null 表示"这种 key 不值得按符号秒查"。 */
    private fun symbolsOf(key: String): List<String>? {
        // GlobalRepository 会加市场前缀，只解析最后一个 '/' 之后的部分
        val raw = key.substringAfterLast('/')
        // **市场前缀是 `tag:` 不是 `tag/`**（`GlobalRepository.k()` = `mode.tag + ":" + name`，
        // 实测 key = `hk:trends:116.00700:1:2026-11-28`）。这里原来只按 '/' 切，于是港美期货的
        // 每一条写入都 `body` 以 "hk:" 开头 → 下面所有分支都不匹配 → 返回 null → **整条数据
        // 从不进本地库索引**，`cachedTrends/cachedBars` 对港美恒为空。
        // 症状（2026-11-28 `GlobalPrefetchProbe` 实测）：`warmFor` 后等 8s，
        // 预取账本「入队 1 · 完成 1 · 失败 0」，而 `cachedTrends=0 cachedBars=0` ——
        // 预取明明跑成功了，热开那一次却拿不到同步种子（`StockScreen:1363` 的 `trendSeed` 空）。
        // 只剥已知市场号（cn/hk/us/fut），别用"像不像前缀"猜：A 股 secid 里也有冒号结构。
        val body = MARKET_PREFIXES.firstOrNull { raw.startsWith(it) }?.let { raw.removePrefix(it) } ?: raw
        return when {
            body.startsWith("quotes:") -> body.removePrefix("quotes:")
                .split(',', '|')
                .filter { it.isNotBlank() }
                .map { "q|" + it.trim() }

            // trends:<secid>:<days>:<yyyy-MM-dd>（见 TrendsKey）。旧的两段键不再索引：
            // 它们不可判定日期，读了就是把昨天的曲线当今天。
            body.startsWith("trends:") -> body.removePrefix("trends:").split(':').let { p ->
                if (p.size >= 3 && p[2].length == 10) listOf("t|" + p[0] + "|" + p[1] + "|" + p[2]) else null
            }

            body.startsWith("bars:") -> body.removePrefix("bars:").split(':').let { p ->
                if (p.size >= 2) listOf("b|" + p[0] + "|" + p[1]) else null
            }

            body.startsWith("book:") -> listOf("bk|" + body.removePrefix("book:"))

            body == "bonds" || body.startsWith("bonds:") -> listOf("n|bonds")

            body.startsWith("detail:") -> listOf("d|" + body.removePrefix("detail:"))

            else -> null
        }
    }

    companion object {

        private val BAR_READ_WIDTHS = intArrayOf(500, 250, 240, 120, 90, 60, 40, 32, 20, 6, 3)
        /** 港美 bars 缓存键第三段的单位版本标记（不是宽度；见 [noteSymbols] 与 GlobalRepository.barsCacheKey）。 */
        private const val BARS_VERSION_SUFFIX = "u2s"
        /** `MarketMode.tag` 的市场前缀（`GlobalRepository.k()` 拼出来的），见 [symbolsOf]。 */
        private val MARKET_PREFIXES = listOf("cn:", "hk:", "us:", "fut:")

        /** 本地快照多久算"还算新鲜"（超过就打 `stale`）。理由见 [aged]。 */
        const val CACHED_FRESH_MS = 90_000L
        /** 详情分片格式版本行（v1.9.6 起）。读到它才按 v2 的 7 行解析，否则按 v1 的 5 行。 */
        private const val DETAIL_V2 = "V2"


        const val DEFAULT_MAX_BYTES = 256L * 1024 * 1024

        // ---- 保留期（[pruneExpired] 用；此前只有 `CacheKind` 里写了数字、没有代码读）
        private const val HOT_DISK_KEEP_MS = 1L * 24 * 60 * 60 * 1000
        private const val TRENDS_DISK_KEEP_MS = 4L * 24 * 60 * 60 * 1000
        private const val BARS_DISK_KEEP_MS = 30L * 24 * 60 * 60 * 1000

        /** 下限：低于 4 MB 就没法装下一只票的 120 根日线 + 分时。 */
        const val MIN_BUDGET = 4L * 1024 * 1024

        private const val HEADER = "ceres-local\t1"
        private const val SUB = "local"
        private const val TOUCH_MS = 5 * 60 * 1000L

        private const val DECODE_CACHE = 96

        /** B5：解码缓存起始字节预算 16MB；单条超过 24MB 不放入，硬上限 24MB。 */
        private const val DECODED_BUDGET_BYTES = 16L * 1024 * 1024
        private const val DECODED_HARD_CAP_BYTES = 24L * 1024 * 1024

        /** 供探针断言"容量够不够装一屏 × 3 类"（改这个数必须同步改判据）。 */
        const val DECODE_CACHE_FOR_PROBE: Int = DECODE_CACHE
        private const val COMPACT_EVERY = 512L
        private const val PRUNE_INTERVAL_MS = 2_000L

        /** 热点行情文件最多存多少只（自选 + 指数 + 异动榜 300 只足够覆盖首屏）。 */
        private const val HOT_MAX = 60

        /** 转债列表的编解码（27 个字段，TAB 分隔，单行；转债仓库原先只有内存缓存，没有 codec）。 */
        private val bondCodec = com.ceres.data.CacheCodec<List<ConvertibleBond>>(
            encode = { list -> list.joinToString("\u001E") { bond -> enc(bond) } },
            decode = { text ->
                if (text.isEmpty()) emptyList()
                else text.split('\u001E').mapNotNull { dec(it) }
            },
        )

        private fun enc(b: ConvertibleBond): String = listOf(
            b.code, b.name, b.price.toString(), b.pct.toString(), b.amount.toString(),
            b.turnover.toString(), b.stockCode, b.stockName, b.stockPct.toString(),
            b.stockPrice.toString(), b.convPrice.toString(), b.convValue.toString(),
            b.convPremium.toString(), b.purePremium?.toString() ?: "",
            b.remainSize.toString(), if (b.remainEstimated) "1" else "0",
            b.remainYears.toString(), b.rating, b.listed, b.issueSize.toString(),
            b.resaleTrigger.toString(), b.redeemTrigger.toString(),
            if (b.hasRedeemClause) "1" else "0", if (b.hasResaleClause) "1" else "0", b.source,
            // 2026-11-24 追加（B 项）：到期日与"这两列到底在不在响应里"。
            // 追加在**末尾**而不是插中间：老缓存文件（25 列）仍然能解出来，只是这三格为空。
            b.expireDate,
            if (b.isRedeemColumnPresent) "1" else "0",
            if (b.isSellbackColumnPresent) "1" else "0",
        ).joinToString("\t") { it.replace('\t', ' ').replace('\u001E', ' ') }

        private fun dec(row: String): ConvertibleBond? {
            val c = row.split('\t')
            if (c.size < 25) return null
            fun n(i: Int) = FastDouble.parse(c[i].trim()) ?: 0.0
            return try {
                ConvertibleBond(
                    code = c[0], name = c[1], price = n(2), pct = n(3), amount = n(4),
                    turnover = n(5), stockCode = c[6], stockName = c[7], stockPct = n(8),
                    stockPrice = n(9), convPrice = n(10), convValue = n(11), convPremium = n(12),
                    purePremium = FastDouble.parse(c[13].trim()), remainSize = n(14),
                    remainEstimated = c[15] == "1", remainYears = n(16), rating = c[17],
                    listed = c[18], issueSize = n(19), resaleTrigger = n(20),
                    redeemTrigger = n(21), hasRedeemClause = c[22] == "1",
                    hasResaleClause = c[23] == "1", source = c[24],
                    // 兼容老缓存：没有第 25–27 列时按"未知"处理（"" 与 false）；
                    // 老文件里这两列曾经是"没记"，绝不能补成 true。
                    expireDate = c.getOrNull(25)?.trim() ?: "",
                    isRedeemColumnPresent = c.getOrNull(26) == "1",
                    isSellbackColumnPresent = c.getOrNull(27) == "1",
                )
            } catch (t: Throwable) {
                null
            }
        }
    }
}
