package com.ceres.data.local
import com.ceres.data.units.FastDouble

import com.ceres.data.Bar
import com.ceres.data.Board
import com.ceres.data.BoardCodeKind
import com.ceres.data.Breadth
import com.ceres.data.NewsItem
import com.ceres.data.OrderBook
import com.ceres.data.Quote
import com.ceres.data.StockDetail
import com.ceres.data.TrendPoint
import java.io.File
import java.util.Locale


class SkeletonStore(
    private val dir: File?,
    /** 全部骨架合计上限，超了按最后访问时间（mtime）淘汰到 80%。 */
    private val quotaBytes: Long = DEFAULT_QUOTA_BYTES,
    /** 容量账本层名后缀（见 `RepoCache.ledgerTag`）；空串 = A 股历史名字 `skeleton` 不变。 */
    private val ledgerTag: String = "",
) {
    /** 一个数据集的一条快照。[at] 是**数据自己的时间**（不是读盘时间）。 */
    data class Snap<T>(
        val value: T,
        val at: Long,
        /**
         * 写这份骨架时是哪条腿给的（`tdx`/`tencent`/…）；老骨架没有这一段就是空串。
         *
         * 只用于页面级溯源（`PageBundle.parts[].leg`），**不参与任何取值判断**：
         * 空串是"允许的未知"，绝不在读侧补一个假腿名。
         */
        val leg: String = "",
    )

    interface Codec<T> {
        /** 编码成 TSV 行（不含 header）。 */
        fun encode(value: T): String
        /** [at] 来自文件头，解码时塞进每个对象的 `stale/at/quoteAt`。 */
        fun decode(text: String, at: Long): T?
    }

    private val root: File? = dir?.let { File(it, SUB) }

    init {
        if (dir != null) {
            com.ceres.data.perf.CapacityLedger.register(
                "skeleton" + ledgerTag, com.ceres.data.perf.CapacityLedger.Policy.CACHE, quotaBytes,
            ) { totalBytes() }
        }
    }
    private val lastWrite = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lastTouch = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val writes = java.util.concurrent.atomic.AtomicInteger()
    private val hits = java.util.concurrent.atomic.AtomicInteger()
    private val misses = java.util.concurrent.atomic.AtomicInteger()

    fun fileOf(name: String, market: String? = null): File? {
        val r = root ?: return null
        // CN 走老的扁平路径（skel/quotes.sk），老文件不用迁移；其它市场分目录（skel/hk/quotes.sk）。
        // 为什么必须分目录：一类一文件时，港股 00700 与 A 股 000700 会写进同一个 quotes.sk，

        return if (market.isNullOrBlank()) File(r, safeName(name) + EXT)
        else File(File(r, safeName(market.lowercase())), safeName(name) + EXT)
    }

    fun bytesOf(name: String, market: String? = null): Long =
        fileOf(name, market)?.takeIf { it.isFile }?.length() ?: 0L

    fun readAt(name: String, market: String? = null): Long {
        val f = fileOf(name, market) ?: return 0L
        return runCatching {
            f.bufferedReader(Charsets.UTF_8).use { br -> br.readLine() }
                ?.split('\t')?.getOrNull(2)?.toLongOrNull() ?: 0L
        }.getOrDefault(0L)
    }

    /**
     * 读一个数据集。文件不存在 / 版本不符 / 解码失败 → null（调用方就当没有骨架）。
     *
     * 挂 `IOAudit`：骨架读是**同步**的（首帧要立刻出行，不能等协程调度），所以它有可能是全仓
     * 唯一会在主线程上读盘的地方 —— 必须能被审计看到，否则"主线程压力"永远是猜。
     */
    fun <T> read(name: String, codec: Codec<T>, market: String? = null): Snap<T>? =
        com.ceres.data.perf.IOAudit.track(
            com.ceres.data.perf.IOAudit.Kind.DISK,
            if (market.isNullOrBlank()) "skel/$name" else "skel/$market/$name",
        ) {
            read0(name, codec, market)
        }

    private fun <T> read0(name: String, codec: Codec<T>, market: String? = null): Snap<T>? {
        val f = fileOf(name, market)?.takeIf { it.isFile } ?: run {
            misses.incrementAndGet()
            return null
        }
        var at = 0L
        var leg = ""
        var body = ""
        try {
            val lines = f.bufferedReader(Charsets.UTF_8).use { it.readLines() }
            if (lines.isEmpty()) {
                misses.incrementAndGet()
                return null
            }
            val head = lines[0].split('\t')
            if (head.size < 4 || head[0] != MAGIC || head[1] != VERSION) {
                // 版本升级：整份丢弃，让下一轮重新写
                runCatching { f.delete() }
                misses.incrementAndGet()
                return null
            }
            at = head[2].toLongOrNull() ?: 0L
            // 第 5 段是后加的（leg）；老文件的 head 只有 4 段，读不到就是空串，不算版本不符。
            leg = head.getOrNull(4).orEmpty()
            body = lines.subList(1, lines.size).joinToString("\n")
        } catch (t: Throwable) {
            misses.incrementAndGet()
            return null
        }
        val value: T = codec.decode(body, at) ?: run {
            misses.incrementAndGet()
            return null
        }
        hits.incrementAndGet()
        touch(f)
        return Snap(value, at, leg)
    }

    /**
     * 写一个数据集。
     *
     * [minIntervalMs] 默认 2000：自选/指数 1–3 秒一刷，没必要每帧都写盘；两秒一次足够新，
     * 又能保证"杀掉进程重进"看到的是刚刚的价格。写临时文件再 rename，写一半被杀不会留半截。
     */
    fun <T> write(
        name: String,
        codec: Codec<T>,
        value: T,
        at: Long = System.currentTimeMillis(),
        minIntervalMs: Long = 2_000L,
        market: String? = null,
        leg: String = "",
    ) {
        val f = fileOf(name, market) ?: return
        val key = if (market.isNullOrBlank()) name else "$market/$name"
        val now = System.currentTimeMillis()
        val prev = lastWrite[key] ?: 0L
        if (now - prev < minIntervalMs) return
        lastWrite[key] = now
        write0(f, codec, value, at, leg)
    }

    /** 真正落盘（节流判定在调用方）。 */
    private fun <T> write0(f: File, codec: Codec<T>, value: T, at: Long, leg: String = "") {
        runCatching {
            f.parentFile?.mkdirs()
            val body = codec.encode(value)
            if (body.isEmpty()) return@runCatching
            val rows = body.count { it == '\n' } + 1
            val text = StringBuilder(body.length + 64)
            text.append(MAGIC).append('\t').append(VERSION).append('\t').append(at)
                .append('\t').append(rows)
                // 第 5 段：这份数据是谁给的（空串=未知）。读侧当可选段，老文件天然兼容。
                .append('\t').append(leg.replace('\t', ' ').replace('\n', ' '))
                .append('\n').append(body)
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(text.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
            writes.incrementAndGet()
            pruneIfNeeded()
        }
    }

    /**
     * 合并写入：先**过节流**，再读现有骨架，用 [merge] 合成一份后整体写回。
     *
     * 为什么必须是"先节流、后读、再合并"这三步的顺序（2026-11-24 真机事故）：
     * `write()` 是**整文件替换**。自选页写 24 行骨架，详情页/单票刷新又拿 1 只写了一轮，
     * 于是 24 行被覆盖成 1 行（诊断里 `SKEL quotes hit rows=24` 与 `missing rows=1` 交替出现，
     * 最后停在 `rows=24 read=167ms` 是因为又轮到自选页写回来了）。
     * 而如果"先读后节流"，读到的可能是上一轮还没落盘的旧文件（节流 2 秒内有多轮写入），
     * 合并基数就错了 —— 所以节流判定要放在最前面，判过才读、才合并、才写。
     *
     * 调用方负责保证 `merge(旧, 新)` 的行数不少于旧（本类不做行数校验：`T` 是不透明的）。
     */
    fun <T> writeMerged(
        name: String,
        codec: Codec<T>,
        value: T,
        at: Long = System.currentTimeMillis(),
        minIntervalMs: Long = 2_000L,
        merge: (old: T, new: T) -> T,
    ) {
        val f = fileOf(name) ?: return
        val now = System.currentTimeMillis()
        val prev = lastWrite[name] ?: 0L
        // ① 节流（与 write() 同一份账：合并写也算一次写，不能靠"合并"绕过限频）
        if (now - prev < minIntervalMs) return
        lastWrite[name] = now

        val old = runCatching { read0(name, codec)?.value }.getOrNull()
        // ③ 合并（旧=null 时就是首次写，直接用新值）
        val out = if (old == null) value else runCatching { merge(old, value) }.getOrDefault(value)
        write0(f, codec, out, at)
    }

    /** 清空（设置页"清空缓存"会连带清骨架：离线数据留在盘上只会让人困惑）。返回释放字节。 */
    fun clear(): Long {
        val released = totalBytes()
        root?.listFiles()?.forEach { runCatching { it.delete() } }
        lastWrite.clear()
        lastTouch.clear()
        return released
    }

    fun totalBytes(): Long = root?.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L

    fun fileCount(): Int = root?.listFiles()?.count { it.isFile } ?: 0

    fun stats(): String =
        "骨架 ${fileCount()} 个数据集 · ${fmt(totalBytes())} / ${fmt(quotaBytes)} · 读命中 ${hits.get()} 次 缺失 ${misses.get()} 次 · 写 ${writes.get()} 次"

    // ------------------------------------------------------------------ 内部

    private fun touch(f: File) {
        val now = System.currentTimeMillis()
        val prev = lastTouch[f.name] ?: 0L
        // 5 分钟粒度就够了：淘汰看的是"哪个数据集很久没被读过"
        if (now - prev < TOUCH_MS) return
        lastTouch[f.name] = now
        runCatching { f.setLastModified(now) }
    }

    private fun pruneIfNeeded() {
        val files = root?.listFiles()?.filter { it.isFile } ?: return
        val total = files.sumOf { it.length() }
        if (total <= quotaBytes) return
        val target = (quotaBytes * 80 / 100)
        var cur = total
        for (f in files.sortedBy { it.lastModified() }) {
            if (cur <= target) break
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) cur -= len
        }
    }

    private fun safeName(name: String): String =
        name.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("")

    companion object {
        const val SUB = "skel"
        const val EXT = ".sk"
        const val MAGIC = "ceres-skel"

        /**
         * 升版本 = 老文件全部作废（格式不兼容时不要猜，直接重写，代价只是下一次冷启空一次）。
         *
         * v2（2026-11-22）：`quotes` 从 11 列扩到 19 列 —— 补上总市值/流通市值/市盈率/市净率/
         * 涨跌停价/振幅/主力净流入。原因：个股页冷启首帧走骨架快路径，只带 11 列时
         * 「关键指标」卡只剩「股息率 + 换手率」两格（其余字段全 0 被 UI 按"没有就不占格"跳过），
         * 看起来像丢数据 —— 实际是骨架存得太窄。
         *
         * v3（2026-11-26）：`quotes` 19 列 → 22 列 —— 补 `volumeUnit` + 52 周高低两列。
         * 为什么必须升版本而不是"老行缺列按默认值"：缺列不但让 52 周变 0（=源没给，还会被 UI
         * 读成"这只票没有 52 周数据"），更要命的是**单位**退回 `HANDS` —— 港美骨架回来的
         * 2359 万股会被当成 2359 万手显示，翻 100 倍。**旧骨架不读，代价＝升级后第一次冷启无骨架**
         * （几百毫秒），换来的是不显示错值。这是 lead 2026-11-26 拍的口径。
         *
         * v4（2026-12-19）：行情骨架改成显式列清单，把此前未升版本就追加的 `openInterest/settle`
         * 一并纳入，并追加 `entrustRatio/insideVolume/outsideVolume/suspended/riseSpeed`。
         * 版本不符直接整份丢弃，**禁止**把旧格式缺列按 0 回填当真实值（资金字段的 0 会被读成
         * "内外盘/委比确实为 0"）。旧文件在首次读取时删除，下一次取数重新写 v4。
         */
        const val VERSION = "4"

        /** 全部骨架合计上限 8MB：实测全绿跑一遍所有数据集不到 300KB，8MB 是留给榜单/详情的余量。 */
        const val DEFAULT_QUOTA_BYTES = 8L * 1024 * 1024

        private const val TOUCH_MS = 5 * 60 * 1000L

        internal fun fmt(b: Long): String = when {
            b >= 1024 * 1024 -> String.format(Locale.US, "%.2f MB", b / 1048576.0)
            b >= 1024 -> String.format(Locale.US, "%.1f KB", b / 1024.0)
            else -> "$b B"
        }

        internal fun n(v: Double): String = when {
            v == 0.0 -> "0"
            v.isNaN() || v.isInfinite() -> "0"
            else -> String.format(Locale.US, "%.4f", v).trimEnd('0').trimEnd('.')
        }

        internal fun clean(s: String): String = s.replace('\t', ' ').replace('\n', ' ').trim()
    }
}

/** 各类数据集的骨架编解码。全部 TSV，列顺序写死并随 `SkeletonStore.VERSION` 一起升版本。 */
object Skeletons {

    private fun rows(text: String): List<List<String>> =
        text.split('\n').filter { it.isNotEmpty() }.map { it.split('\t') }

    /**
     * 行情骨架的**显式列清单**：encode 与 decode 都只认这一份，避免两处顺序/列名漂移。
     * 加列必须同时改这里、encode 的取值表、decode 的赋值，并升 [SkeletonStore.VERSION]。
     */
    private val QUOTE_COLUMNS: List<String> = listOf(
        "secid", "code", "name", "price", "prevClose", "open", "high", "low",
        "volume", "amount", "turnover",
        // v2 追加：个股页「关键指标」卡与涨跌停标签
        "marketCap", "floatCap", "pe", "pb", "amplitude", "limitUp", "limitDown", "netInflow",
        // v3 追加：单位 + 52 周高低
        "volumeUnit", "weekHigh52", "weekLow52",
        // 原来的未升版本 v4 列，现在正式归入 v4：期货持仓量/结算价
        "openInterest", "settle",
        // v4 追加：资金面/停牌/涨速
        "entrustRatio", "insideVolume", "outsideVolume", "suspended", "riseSpeed",
    )
    private val QUOTE_INDEX: Map<String, Int> =
        QUOTE_COLUMNS.withIndex().associate { (i, name) -> name to i }
    /** 这些列缺失就不能算一条有效骨架（其余列缺失会在 decode 侧记进 `partialFields`）。 */
    private val QUOTE_REQUIRED: Set<String> = setOf("secid", "code", "name", "price")

    private fun cell(p: List<String>, col: String): String? = QUOTE_INDEX[col]?.let { p.getOrNull(it) }

    /** 行情（自选/指数/榜单共用同一套列）。[at] → `quoteAt` + `stale=true`。 */
    val quotes: SkeletonStore.Codec<List<Quote>> = object : SkeletonStore.Codec<List<Quote>> {
        override fun encode(value: List<Quote>): String = value.joinToString("\n") { q ->
            fun enc(col: String, text: String): String =
                if (col in q.partialFields && col !in QUOTE_REQUIRED) "" else text
            val vals = mapOf(
                "secid" to SkeletonStore.clean(q.secid),
                "code" to SkeletonStore.clean(q.code),
                "name" to SkeletonStore.clean(q.name),
                "price" to SkeletonStore.n(q.price),
                "prevClose" to enc("prevClose", SkeletonStore.n(q.prevClose)),
                "open" to enc("open", SkeletonStore.n(q.open)),
                "high" to enc("high", SkeletonStore.n(q.high)),
                "low" to enc("low", SkeletonStore.n(q.low)),
                "volume" to enc("volume", SkeletonStore.n(q.volume)),
                "amount" to enc("amount", SkeletonStore.n(q.amount)),
                "turnover" to enc("turnover", SkeletonStore.n(q.turnover)),
                "marketCap" to enc("marketCap", SkeletonStore.n(q.marketCap)),
                "floatCap" to enc("floatCap", SkeletonStore.n(q.floatCap)),
                "pe" to enc("pe", SkeletonStore.n(q.pe)),
                "pb" to enc("pb", SkeletonStore.n(q.pb)),
                "amplitude" to enc("amplitude", SkeletonStore.n(q.amplitude)),
                "limitUp" to enc("limitUp", SkeletonStore.n(q.limitUp)),
                "limitDown" to enc("limitDown", SkeletonStore.n(q.limitDown)),
                "netInflow" to enc("netInflow", SkeletonStore.n(q.netInflow)),
                "volumeUnit" to enc("volumeUnit", q.volumeUnit.name),
                "weekHigh52" to enc("weekHigh52", SkeletonStore.n(q.weekHigh52)),
                "weekLow52" to enc("weekLow52", SkeletonStore.n(q.weekLow52)),
                "openInterest" to enc("openInterest", SkeletonStore.n(q.openInterest)),
                "settle" to enc("settle", SkeletonStore.n(q.settle)),
                "entrustRatio" to enc("entrustRatio", SkeletonStore.n(q.entrustRatio)),
                "insideVolume" to enc("insideVolume", SkeletonStore.n(q.insideVolume)),
                "outsideVolume" to enc("outsideVolume", SkeletonStore.n(q.outsideVolume)),
                "suspended" to enc("suspended", if (q.suspended) "1" else "0"),
                "riseSpeed" to enc("riseSpeed", SkeletonStore.n(q.riseSpeed)),
            )
            QUOTE_COLUMNS.joinToString("\t") { col -> vals[col].orEmpty() }
        }

        override fun decode(text: String, at: Long): List<Quote>? {
            val out = ArrayList<Quote>()
            for (p in rows(text)) {
                // 列数不足 = 旧/损坏格式：整行丢弃，绝不把缺列按 0 回填成真实值。
                if (p.size < QUOTE_COLUMNS.size) continue
                val secid = cell(p, "secid") ?: continue
                if (!secid.contains('.')) continue
                val price = FastDouble.parse(cell(p, "price")) ?: continue
                val partial = LinkedHashSet<String>()
                fun dbl(col: String, fallback: Double = 0.0): Double {
                    val raw = cell(p, col)
                    if (raw.isNullOrBlank()) {
                        partial.add(col)
                        return fallback
                    }
                    val v = FastDouble.parse(raw)
                    if (v == null || v.isNaN() || v.isInfinite()) {
                        partial.add(col)
                        return fallback
                    }
                    return v
                }
                val prev = dbl("prevClose")
                val volumeUnit = runCatching {
                    com.ceres.data.VolumeUnit.valueOf(cell(p, "volumeUnit").orEmpty())
                }.getOrNull().also { if (it == null) partial.add("volumeUnit") }
                val suspended = when (cell(p, "suspended")) {
                    "1", "true" -> true
                    "0", "false" -> false
                    else -> {
                        partial.add(Quote.FIELD_SUSPENDED)
                        false
                    }
                }
                out.add(
                    Quote(
                        secid = secid,
                        code = cell(p, "code").orEmpty(),
                        name = cell(p, "name").orEmpty(),
                        price = price,
                        prevClose = if (prev > 0.0) prev else price,
                        open = dbl("open", price),
                        high = dbl("high", price),
                        low = dbl("low", price),
                        volume = dbl("volume"),
                        amount = dbl("amount"),
                        turnover = dbl("turnover"),
                        marketCap = dbl("marketCap"),
                        floatCap = dbl("floatCap"),
                        pe = dbl("pe"),
                        pb = dbl("pb"),
                        amplitude = dbl("amplitude"),
                        limitUp = dbl("limitUp"),
                        limitDown = dbl("limitDown"),
                        netInflow = dbl("netInflow"),
                        volumeUnit = volumeUnit ?: com.ceres.data.VolumeUnit.HANDS,
                        weekHigh52 = dbl("weekHigh52"),
                        weekLow52 = dbl("weekLow52"),
                        openInterest = dbl("openInterest"),
                        settle = dbl("settle"),
                        entrustRatio = dbl("entrustRatio"),
                        insideVolume = dbl("insideVolume"),
                        outsideVolume = dbl("outsideVolume"),
                        suspended = suspended,
                        riseSpeed = dbl("riseSpeed"),
                        partialFields = partial,
                        stale = true,
                        quoteAt = at,
                    ),
                )
            }
            return out.ifEmpty { null }
        }
    }

    /** 市场温度（涨跌家数）。 */
    val breadth: SkeletonStore.Codec<Breadth> = object : SkeletonStore.Codec<Breadth> {
        override fun encode(value: Breadth): String = listOf(
            value.limitDown, value.down, value.flat, value.up, value.limitUp, SkeletonStore.n(value.totalAmount),
        ).joinToString("\t")

        override fun decode(text: String, at: Long): Breadth? {
            val p = rows(text).firstOrNull() ?: return null
            if (p.size < 6) return null
            return Breadth(
                limitDown = p[0].toIntOrNull() ?: 0,
                down = p[1].toIntOrNull() ?: 0,
                flat = p[2].toIntOrNull() ?: 0,
                up = p[3].toIntOrNull() ?: 0,
                limitUp = p[4].toIntOrNull() ?: 0,
                totalAmount = FastDouble.parse(p[5]) ?: 0.0,
                stale = true,
                at = at,
            )
        }
    }

    /** 板块列表。 */
    val boards: SkeletonStore.Codec<List<Board>> = object : SkeletonStore.Codec<List<Board>> {
        override fun encode(value: List<Board>): String = value.joinToString("\n") { b ->
            listOf(
                b.code, SkeletonStore.clean(b.name), SkeletonStore.n(b.pct), b.upCount, b.downCount,
                SkeletonStore.clean(b.leaderName), SkeletonStore.n(b.leaderPct), SkeletonStore.n(b.netInflow),
                b.codeKind.name,
            ).joinToString("\t")
        }

        override fun decode(text: String, at: Long): List<Board>? {
            val out = ArrayList<Board>()
            for (p in rows(text)) {
                if (p.size < 8) continue
                out.add(
                    Board(
                        code = p[0], name = p[1], pct = FastDouble.parse(p[2]) ?: 0.0,
                        upCount = p[3].toIntOrNull() ?: 0, downCount = p[4].toIntOrNull() ?: 0,
                        leaderName = p[5], leaderPct = FastDouble.parse(p[6]) ?: 0.0,
                        netInflow = FastDouble.parse(p[7]) ?: 0.0,
                        stale = true, at = at,
                        codeKind = if (p.size > 8) runCatching { BoardCodeKind.valueOf(p[8]) }.getOrDefault(BoardCodeKind.BK) else BoardCodeKind.BK,
                    ),
                )
            }
            return out.ifEmpty { null }
        }
    }

    /**
     * 个股详情快照：**只存 Q（价格） + 五档**；分时/K 线/逐笔/资讯/公司资料/分红都不进骨架，
     * 由 `StockDetail.skeleton.pending` 标明等待网络补取（不是错误，也不写 `problems`）。
     */
    val detail: SkeletonStore.Codec<StockDetail> = object : SkeletonStore.Codec<StockDetail> {
        override fun encode(value: StockDetail): String {
            val sb = StringBuilder()
            sb.append("Q\t").append(quotes.encode(listOf(value.quote))).append('\n')
            val book = value.book
            if (book != null) {
                for (l in book.bids) sb.append("B\t").append(SkeletonStore.n(l.price)).append('\t').append(SkeletonStore.n(l.volume)).append('\n')
                for (l in book.asks) sb.append("A\t").append(SkeletonStore.n(l.price)).append('\t').append(SkeletonStore.n(l.volume)).append('\n')
            }
            return sb.toString().trimEnd('\n')
        }

        override fun decode(text: String, at: Long): StockDetail? {
            var quote: Quote? = null
            val bids = ArrayList<com.ceres.data.BookLevel>()
            val asks = ArrayList<com.ceres.data.BookLevel>()
            for (line in text.split('\n')) {
                if (line.isEmpty()) continue
                val p = line.split('\t')
                when (p[0]) {
                    "Q" -> quote = quotes.decode(line.substring(2), at)?.firstOrNull()
                    "B" -> if (p.size >= 3) bids.add(
                        com.ceres.data.BookLevel(FastDouble.parse(p[1]) ?: 0.0, FastDouble.parse(p[2]) ?: 0.0),
                    )
                    "A" -> if (p.size >= 3) asks.add(
                        com.ceres.data.BookLevel(FastDouble.parse(p[1]) ?: 0.0, FastDouble.parse(p[2]) ?: 0.0),
                    )
                }
            }
            val q = quote ?: return null
            return StockDetail(
                quote = q,
                trends = emptyList<TrendPoint>(),
                bars = emptyList<Bar>(),
                book = if (bids.isEmpty() && asks.isEmpty()) null else OrderBook(bids, asks),
                news = emptyList<NewsItem>(),
            )
        }
    }
}
