package com.ceres.data.local
import com.ceres.data.units.FastDouble

import com.ceres.data.Bar
import com.ceres.data.TrendPoint
import com.ceres.data.clock.MarketClock
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs


class MinuteVault(
    private val dir: File?,
    maxBytes: Long = DEFAULT_MAX_BYTES,
    /** 容量账本层名后缀（见 `RepoCache.ledgerTag`）；空串 = A 股历史名字 `vault` 不变。 */
    private val ledgerTag: String = "",
) {

    /** 文件头：`OSMV` + version(u8) + flags(u16)。flags 是字段位图，见 [F_HAS_VOLUME] 等。 */
    private val bytes = AtomicLong(0)
    private val files = AtomicLong(0)
    private val quota = AtomicLong(maxBytes)

    init {
        // 分钟库可分天回收，属于缓存层：配额超了可以由账本点名淘汰。
        if (dir != null) {
            com.ceres.data.perf.CapacityLedger.register(
                "vault" + ledgerTag, com.ceres.data.perf.CapacityLedger.Policy.CACHE, maxBytes,
            ) { usedBytes() }
        }
    }

    /** 未落盘的增量：`date|market|code` → 分钟序号 → 点。TreeMap 保证按分钟升序、天然去重。 */
    private val pending = HashMap<String, TreeMap<Int, TrendPoint>>()

    /**
     * 已经写在磁盘上的分钟号（按 `date|secid`）。
     *
     * 为什么需要它：`pending` 每 60 秒清空一次，清空之后再收到同一批点，如果只跟 `pending` 比
     * 就会当成"新增 240 点"而重写整文件。这里记住"哪些分钟已经在盘上了"，重放就能 O(1) 跳过，
     * 不用为每一分钟去 stat/读一次磁盘。
     */
    private val flushedPoints = HashMap<String, HashMap<Int, TrendPoint>>()

    /** 日线聚合也是先攒后写（收盘后一次整日压缩归档）。 */
    private val pendingDaily = HashMap<String, TreeMap<String, Bar>>()

    private val flushLock = Any()

    @Volatile private var lastFlushAt = 0L
    private val flushes = AtomicLong(0)
    private val writtenPoints = AtomicLong(0)
    private val skippedPoints = AtomicLong(0)

    /** 冷启动加载索引耗时（含最近 2 日分时清单 + 最近 250 日 daily 清单），给 bench 用。 */
    @Volatile var startupLoadMs: Long = -1
        private set
    @Volatile var startupMinuteFiles: Int = 0
        private set
    @Volatile var startupDailyFiles: Int = 0
        private set

    @Volatile private var timer: Thread? = null
    @Volatile private var timerStop = false

    // ------------------------------------------------------------------ 写入


    fun ingest(secid: String, points: List<TrendPoint>, date: String = today()): Int {
        if (points.isEmpty()) return 0
        val key = keyOf(date, secid)
        synchronized(flushLock) {
            val m = pending.getOrPut(key) { TreeMap() }
            var added = 0
            val onDisk = flushedPoints[key]
            for (p in points) {
                val minute = minuteOf(p.time) ?: continue
                if (onDisk != null) {
                    val old = onDisk[minute]
                    if (old != null && samePoint(old, p)) {
                        // 盘上同一分钟同值：真正的重放，跳过（`day` 不落盘，比较只看价/均/量）
                        skippedPoints.incrementAndGet()
                        continue
                    }
                    if (old != null) {
                        // 盘上已有该分钟但值变了：进 pending 修订，不计新增
                        if (m.put(minute, p) != null) skippedPoints.incrementAndGet()
                        continue
                    }
                }
                if (m.put(minute, p) == null) added++ else skippedPoints.incrementAndGet()
            }
            // 全是重放时不要留下空的 pending 条目：否则 flush 会把它当成"有增量"把同一份文件重写一遍
            if (m.isEmpty()) pending.remove(key)
            return added
        }
    }

    /** 分钟库里"同一个点"：看时刻（调用方按 minute 对齐）+ 价/均/量；`day` 不进二进制文件，不参与比较。 */
    private fun samePoint(a: TrendPoint, b: TrendPoint): Boolean =
        a.price == b.price && a.avg == b.avg && a.volume == b.volume

    /** 立即落盘（测试与"退后台"用）。返回写过的文件数与新增点数。 */
    fun flush(): Pair<Int, Int> {
        val snapshot: Map<String, TreeMap<Int, TrendPoint>>
        val dailySnapshot: Map<String, TreeMap<String, Bar>>
        synchronized(flushLock) {
            if (pending.isEmpty() && pendingDaily.isEmpty()) return 0 to 0
            snapshot = HashMap<String, TreeMap<Int, TrendPoint>>().apply {
                for ((k, v) in pending) put(k, TreeMap(v))
            }
            dailySnapshot = HashMap<String, TreeMap<String, Bar>>().apply {
                for ((k, v) in pendingDaily) put(k, TreeMap(v))
            }
            pending.clear()
            pendingDaily.clear()
        }
        var fileCount = 0
        var pointCount = 0
        for ((key, add) in snapshot) {
            val (date, market, code) = splitKey(key) ?: continue
            val f = minuteFile(date, market, code)
            val existing = readFile(f)
            // 增量：把磁盘上已有的点与这次新增的点并起来，只写回"变了的那一天"。
            // 为什么仍然整文件重写：240 点 = 4.9 KB，比设计一套 append-only 日志 + 定期压缩更简单，
            // 而"只写新增点"省下的是**一天里其它 240 次**不必要写，收益已经拿到。
            val merged = TreeMap<Int, TrendPoint>()
            existing.forEach { p -> minuteOf(p.time)?.let { merged[it] = p } }
            var added = 0
            for ((minute, p) in add) {
                if (merged.put(minute, p) == null) added++
            }
            if (merged.isEmpty()) continue
            writeFile(f, merged.values.toList())
            synchronized(flushLock) { flushedPoints[key] = HashMap(merged) }   // 记下盘上已有的分钟与值
            fileCount++
            pointCount += added
            writtenPoints.addAndGet(added.toLong())
        }
        for ((key, addDaily) in dailySnapshot) {
            val (_, market, code) = splitKey(key) ?: continue
            val f = dailyFile(market, code)
            val merged = TreeMap<String, Bar>()
            readDaily(f).forEach { merged[it.date] = it }
            for ((d, bar) in addDaily) merged[d] = bar
            writeDaily(f, merged.values.toList())
            fileCount++
        }
        lastFlushAt = System.currentTimeMillis()
        flushes.incrementAndGet()
        maybePrune()
        return fileCount to pointCount
    }


    fun startAutoFlush(intervalMs: Long = DEFAULT_FLUSH_MS) {
        if (timer != null) return
        timerStop = false
        timer = Thread({
            while (!timerStop) {
                try {
                    Thread.sleep(intervalMs)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                runCatching { flush() }
            }
        }, "os-local-vault").apply { isDaemon = true; start() }
    }

    fun stopAutoFlush() {
        timerStop = true
        timer?.interrupt()
        timer = null
    }

    /**
     * 收盘归档：把当日分时聚合成日线（open/close/high/low 从价格序列取，量额求和），
     * 再写进 `.daily`。调用方在 15:05 之后（或下一次冷启动发现"昨天还有 minute 文件"）触发。
     */
    fun archiveDay(date: String = today()): Int {
        val root = minuteRoot() ?: return 0
        val dayDir = File(root, date)
        if (!dayDir.isDirectory) return 0
        var n = 0
        for (marketDir in dayDir.listFiles().orEmpty()) {
            if (!marketDir.isDirectory) continue
            for (f in marketDir.listFiles().orEmpty()) {
                if (!f.name.endsWith(".bin")) continue
                val code = f.name.removeSuffix(".bin")
                val points = readFile(f)
                if (points.isEmpty()) continue
                val bar = aggregateBar(date, points) ?: continue
                val key = keyOf(date, "${marketDir.name}.$code")
                synchronized(flushLock) {
                    pendingDaily.getOrPut(key) { TreeMap() }[date] = bar
                }
                n++
            }
        }
        if (n > 0) flush()
        return n
    }

    // ------------------------------------------------------------------ 读取

    /** 某天的分时（内存里还没落盘的增量也算）。 */
    fun read(secid: String, date: String = today()): List<TrendPoint> {
        val key = keyOf(date, secid)
        val mem = synchronized(flushLock) { pending[key]?.values?.toList() ?: emptyList() }
        val (_, market, code) = splitKey(key) ?: return mem
        val disk = readFile(minuteFile(date, market, code))
        if (disk.isEmpty()) return mem
        if (mem.isEmpty()) return disk
        val merged = TreeMap<Int, TrendPoint>()
        disk.forEach { p -> minuteOf(p.time)?.let { merged[it] = p } }
        mem.forEach { p -> minuteOf(p.time)?.let { m -> merged[m] = p } }
        return merged.values.toList()
    }

    /** 最近 [days] 天的分时拼起来（冷启动首屏用：默认 2 天）。 */
    fun recent(secid: String, days: Int = RECENT_DAYS): List<TrendPoint> {
        val out = ArrayList<TrendPoint>()
        // 日期按**上海时区**（MarketClock.todayKey），不能用设备时区的 LocalDate.now()：
        // 设备时区不是上海时，北京 00:00–08:00 会算成前一天，读不到刚写进去的当日分时。
        var d = todayLocalDate()
        var i = 0
        while (i < days) {
            val date = d.toString()
            val pts = read(secid, date)
            if (pts.isNotEmpty()) {
                out.addAll(pts)
                i++
            }
            d = d.minusDays(1)
            if (out.isEmpty() && i == 0 && d.isBefore(todayLocalDate().minusDays(10))) break
            if (d.isBefore(todayLocalDate().minusDays(30))) break
        }
        return out
    }

    /**
     * 月度聚合：把 `day/` 层里所有日线按"月"归到 `month/<market>/<code>.<YYYY-MM>.monthly`。
     *
     * 为什么要有这一层：日线文件是"最近 250 个交易日"的滚动窗口，超出春夏秋冬再要回看
     * 2024 年的走势就没地方读了。月层是不可变历史（写完不再改），所以：
     *  - 只搬走"已经不在日线窗口里"的旧日子（[keepDays] 之前的），日层保持小而热；
     *  - 每月一个文件，读历史时按月份区间拼，不用扫几千个小文件；
     *  - 写入是"整月重写"（月内最多 23 条日柱，代价可忽略），避免增量合并的复杂度。
     *
     * @return 搬走的日柱条数
     */
    fun archiveMonths(keepDays: Int = 250, today: LocalDate = todayLocalDate()): Int {
        val dayRoot = dayRoot() ?: return 0
        val cutoff = today.minusDays(keepDays.toLong()).toString()
        var moved = 0
        for (marketDir in dayRoot.listFiles().orEmpty()) {
            if (!marketDir.isDirectory) continue
            for (f in marketDir.listFiles().orEmpty()) {
                if (!f.name.endsWith(".daily")) continue
                val code = f.name.removeSuffix(".daily")
                val all = readDaily(f)
                if (all.isEmpty()) continue
                val old = all.filter { it.date < cutoff }
                if (old.isEmpty()) continue
                // 按月分组，整月重写
                for ((month, bars) in old.groupBy { it.date.substring(0, 7) }) {
                    val target = monthFile(marketDir.name, code, month)
                    val merged = (readDaily(target) + bars).distinctBy { it.date }.sortedBy { it.date }
                    writeDaily(target, merged)
                    moved += bars.size
                }
                val keep = all.filter { it.date >= cutoff }
                if (keep.isEmpty()) f.delete() else writeDaily(f, keep)
            }
        }
        return moved
    }

    /** 月层文件（`month/<market>/<code>.<YYYY-MM>.monthly`）。 */
    private fun monthFile(market: String, code: String, month: String): File =
        File(File(File(monthRoot()!!, market), ""), "$code.$month.monthly").let { f ->
            f.parentFile?.mkdirs(); f
        }

    /**
     * 历史日线：把月层（旧）+ 日层（近 250 日）按日期合并，返回最近 [days] 根。
     *
     * 这是"本地库当历史数据随时调用"的入口：冷启动/离线翻历史/回测都走它，
     * 不联网、不依赖内存缓存。
     */
    fun history(secid: String, days: Int = 800): List<Bar> {
        val (_, market, code) = splitKey("${today()}|$secid") ?: return emptyList()
        val byDate = TreeMap<String, Bar>()
        // 月层：按文件名里的月份排序，只读到够数为止（从新到旧）
        val monthDir = File(monthRoot() ?: return daily(secid, days), market)
        val months = monthDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith("$code.") && it.name.endsWith(".monthly") }
            .sortedByDescending { it.name }
        for (m in months) {
            for (b in readDaily(m)) byDate[b.date] = b
            if (byDate.size >= days) break
        }
        for (b in readDaily(dailyFile(market, code))) byDate[b.date] = b
        // 当日（还没归档的分时 → 一根实时日柱）
        val live = read(secid)
        if (live.isNotEmpty()) aggregateBar(today(), live)?.let { byDate[it.date] = it }
        val all = byDate.values.toList()
        return if (all.size <= days) all else all.subList(all.size - days, all.size)
    }

    /** 日线（最近 [limit] 条，来自 `.daily`）。 */
    fun daily(secid: String, limit: Int = 250): List<Bar> {
        val (_, market, code) = splitKey("${today()}|$secid") ?: return emptyList()
        val list = readDaily(dailyFile(market, code))
        return if (list.size <= limit) list else list.subList(list.size - limit, list.size)
    }

    // ------------------------------------------------------------------ 运维

    fun stats(): String {
        val (mc, mb) = countLayer(minuteRoot())
        val (dc, db) = countLayer(dayRoot())
        val (oc, ob) = countLayer(monthRoot())
        return "分时 ${mc} 个文件/${mb / 1024} KB · 日线 ${dc}/${db / 1024} KB · 月线 ${oc}/${ob / 1024} KB" +
            "（自上次落盘 ${if (lastFlushAt == 0L) "从未" else "${(System.currentTimeMillis() - lastFlushAt) / 1000}s 前"}" +
            " · 落盘 ${flushes.get()} 次 · 新增点 ${writtenPoints.get()} · 重复点 ${skippedPoints.get()}）"
    }

    fun usedBytes(): Long = bytes.get()

    fun setBudget(v: Long) {
        quota.set(v.coerceAtLeast(MIN_BUDGET))
    }

    /**
     * 冷启动只建立"最近 2 日分时 + 最近 250 日 daily"的清单，不读文件内容。
     * 为什么要单独一步：老实现冷启时会 stat 每个分片，几百个文件就是 100 ms+；
     * 分层后目录本身就是索引（日期/市场在路径里），列一目录即可。
     */
    fun warmStartup(maxDailyFiles: Int = 250): Long {
        val t0 = System.nanoTime()
        val root = minuteRoot()
        var mf = 0
        if (root != null) {
            val days = root.listFiles().orEmpty().filter { it.isDirectory }.sortedByDescending { it.name }
            for (d in days.take(RECENT_DAYS + 1)) {
                mf += countFiles(d)
            }
        }
        val dr = dayRoot()
        var df = 0
        if (dr != null) {
            for (m in dr.listFiles().orEmpty()) df += countFiles(m)
        }
        startupMinuteFiles = mf
        startupDailyFiles = minOf(df, maxDailyFiles)
        startupLoadMs = (System.nanoTime() - t0) / 1_000_000
        return startupLoadMs
    }

    /** 配额 + 天数双闸淘汰：先删超过 [KEEP_MINUTE_DAYS] 天的分时（minute 临时层），再按 mtime 删到 80%。 */
    fun maybePrune(force: Boolean = false): Long {
        val now = System.currentTimeMillis()
        if (!force && now - lastPruneAt < PRUNE_INTERVAL_MS) return 0
        lastPruneAt = now

        // 第一闸：天数。分时只在"当天 + 最近 2 天"有用，更老的已经聚合进日线。
        var freed = 0L
        val root = minuteRoot()
        if (root != null) {
            val cutoff = todayLocalDate().minusDays(KEEP_MINUTE_DAYS.toLong())
            for (d in root.listFiles().orEmpty()) {
                val date = runCatching { LocalDate.parse(d.name) }.getOrNull() ?: continue
                if (date.isBefore(cutoff)) {
                    freed += sizeOf(d)
                    d.deleteRecursively()
                }
            }
        }

        // 第二闸：容量。超配额时按 mtime 从老到新删到 80%（日线/月线在最后才动）。
        if (bytes.get() + freed > quota.get() || force) {
            val all = ArrayList<File>()
            dayRoot()?.let { all.addAll(filesOf(it)) }
            monthRoot()?.let { all.addAll(filesOf(it)) }
            root?.let { all.addAll(filesOf(it)) }
            all.sortBy { it.lastModified() }
            var used = all.sumOf { it.length() }
            val target = (quota.get() * PRUNE_TARGET_PCT / 100)
            val it = all.iterator()
            while (used > target && it.hasNext()) {
                val f = it.next()
                val len = f.length()
                if (f.delete()) {
                    used -= len
                    freed += len
                    files.decrementAndGet()
                }
            }
        }
        if (freed > 0) bytes.addAndGet(-freed)
        return freed
    }

    /**
     * 按 mtime 从老到新删到 [targetBytes] 以内（测试与设置页"手动清理到 N MB"用）。
     * 分时层先于日线层被删：日线是聚合结果，重建需要整天分时，代价高得多。
     */
    fun pruneTo(targetBytes: Long): Long {
        val root = minuteRoot()
        val all = ArrayList<File>()
        root?.let { all.addAll(filesOf(it)) }
        dayRoot()?.let { all.addAll(filesOf(it)) }
        monthRoot()?.let { all.addAll(filesOf(it)) }
        all.sortBy { it.lastModified() }
        var used = all.sumOf { it.length() }
        var freed = 0L
        for (f in all) {
            if (used <= targetBytes) break
            val len = f.length()
            if (f.delete()) {
                used -= len
                freed += len
            }
        }
        if (freed > 0) bytes.addAndGet(-freed)
        return freed
    }

    private var lastPruneAt = 0L

    // ------------------------------------------------------------------ 二进制格式

    private fun writeFile(f: File, points: List<TrendPoint>) {
        f.parentFile?.mkdirs()
        val bos = ByteArrayOutputStream(points.size * 24 + 64)
        DataOutputStream(bos).use { out ->
            out.write(MAGIC)                      // 4
            out.writeByte(VERSION)                // 1
            out.writeShort(FLAGS_ALL)             // 2 字段位图
            out.writeByte(0)                      // 保留
            out.writeShort(points.size)
            for (p in points) {
                out.writeShort(minuteOf(p.time) ?: 0)
                out.writeDouble(p.price)
                out.writeDouble(p.avg)
                out.writeDouble(p.volume)
            }
        }
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeBytes(bos.toByteArray())
        // 原子替换：断电/被杀时最多丢掉这一分钟，不会留下半截文件
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        val len = f.length()
        if (!seenFiles.contains(f.path)) {
            seenFiles.add(f.path)
            files.incrementAndGet()
        }
        bytes.addAndGet(len)
    }

    private val seenFiles = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun readFile(f: File): List<TrendPoint> {
        if (!f.isFile) return emptyList()
        val raw = runCatching { f.readBytes() }.getOrNull() ?: return emptyList()
        return parse(raw)
    }

    /**
     * 解析：先认 magic，再按 version 决定字段布局。
     * v1（旧）没有 `avg` 字段 → 读进来 `avg = price`，之后 [writeFile] 一律写 v2，即"读旧写新"的升级路径。
     */
    private fun parse(raw: ByteArray): List<TrendPoint> {
        if (raw.size < 12) return emptyList()
        if (raw[0] != MAGIC[0] || raw[1] != MAGIC[1] || raw[2] != MAGIC[2] || raw[3] != MAGIC[3]) {
            // 不是我们的文件（或被截断）：只丢这一个分片，不影响其它
            corrupt.incrementAndGet()
            return emptyList()
        }
        return runCatching {
            DataInputStream(ByteArrayInputStream(raw)).use { ins ->
                ins.skipBytes(4)
                val version = ins.readByte().toInt()
                val flags = ins.readShort().toInt()
                ins.readByte()
                val count = ins.readShort().toInt()
                val out = ArrayList<TrendPoint>(count)
                for (i in 0 until count) {
                    if (version >= 2) {
                        val minute = ins.readShort().toInt()
                        val price = ins.readDouble()
                        val avg = if (flags and F_HAS_AVG != 0) ins.readDouble() else price
                        val volume = ins.readDouble()
                        out.add(TrendPoint(minuteLabel(minute), price, avg, volume))
                    } else {
                        // v1：minute(u16) + price(double) + volume(int)，没有 avg
                        val minute = ins.readShort().toInt()
                        val price = ins.readDouble()
                        val volume = ins.readDouble()
                        out.add(TrendPoint(minuteLabel(minute), price, price, volume))
                    }
                }
                out
            }
        }.getOrElse {
            corrupt.incrementAndGet()
            emptyList()
        }
    }

    private val corrupt = AtomicLong(0)

    fun corruptCount(): Long = corrupt.get()

    private fun writeDaily(f: File, bars: List<Bar>) {
        f.parentFile?.mkdirs()
        val sb = StringBuilder()
        sb.append("OSDL\t2\n")
        for (b in bars) sb.append(b.date).append('\t').append(b.open).append('\t').append(b.close)
            .append('\t').append(b.high).append('\t').append(b.low).append('\t')
            .append(b.volume).append('\t').append(b.amount).append('\n')
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(sb.toString())
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        bytes.addAndGet(f.length())
    }

    private fun readDaily(f: File): List<Bar> {
        if (!f.isFile) return emptyList()
        return runCatching {
            f.readLines().drop(1).mapNotNull { row ->
                val c = row.split('\t')
                if (c.size < 7) null else Bar(
                    c[0], FastDouble.parse(c[1]) ?: return@mapNotNull null,
                    FastDouble.parse(c[2]) ?: return@mapNotNull null,
                    FastDouble.parse(c[3]) ?: return@mapNotNull null,
                    FastDouble.parse(c[4]) ?: return@mapNotNull null,
                    FastDouble.parse(c[5]) ?: 0.0, FastDouble.parse(c[6]) ?: 0.0,
                    volumeUnit = com.ceres.data.VolumeUnit.HANDS, // B11：A 股/转债/期货这条腿本来就是手
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun aggregateBar(date: String, points: List<TrendPoint>): Bar? {
        val first = points.firstOrNull() ?: return null
        var high = first.price
        var low = first.price
        var vol = 0.0
        var amount = 0.0
        for (p in points) {
            if (p.price > high) high = p.price
            if (p.price < low) low = p.price
            vol += p.volume
            amount += p.price * p.volume
        }
        return Bar(
            date, first.price, points.last().price, high, low, vol, amount,
            volumeUnit = com.ceres.data.VolumeUnit.HANDS, // 本地分钟库只存 A 股分钟，量是手
        )
    }

    // ------------------------------------------------------------------ 路径与工具

    private fun root(): File? = dir

    private fun minuteRoot(): File? = root()?.let { File(it, "minute") }

    private fun dayRoot(): File? = root()?.let { File(it, "day") }

    private fun monthRoot(): File? = root()?.let { File(it, "month") }

    private fun minuteFile(date: String, market: String, code: String): File =
        File(File(File(minuteRoot(), date), market), "$code.bin")

    private fun dailyFile(market: String, code: String): File =
        File(File(dayRoot(), market), "$code.daily")

    /** `date|marketNo.code` → (date, market, code)；secid 缺失市场号时归到 1/0 之外单独一档。 */
    private fun splitKey(key: String): Triple<String, String, String>? {
        val bar = key.indexOf('|')
        if (bar <= 0) return null
        val date = key.substring(0, bar)
        val secid = key.substring(bar + 1)
        val dot = secid.indexOf('.')
        return if (dot <= 0) Triple(date, "x", secid)
        else Triple(date, secid.substring(0, dot), secid.substring(dot + 1))
    }

    private fun keyOf(date: String, secid: String): String = "$date|$secid"

    private fun minuteOf(time: String): Int? {
        // "09:30" / "0930" / "11-22 09:30" 三种都出现在现有链路里，统一成 0..1439 的分钟号
        val t = time.substringAfterLast(' ').replace(":", "")
        if (t.length < 4) return null
        val h = t.substring(0, 2).toIntOrNull() ?: return null
        val m = t.substring(2, 4).toIntOrNull() ?: return null
        return h * 60 + m
    }

    private fun minuteLabel(minute: Int): String =
        String.format(java.util.Locale.US, "%02d:%02d", minute / 60, minute % 60)

    /** 上海时区的今天（`yyyy-MM-dd`）；设备时区不参与，见 [MarketClock.todayKey]。 */
    private fun today(): String = MarketClock.todayKey()

    private fun todayLocalDate(): LocalDate = LocalDate.parse(MarketClock.todayKey())

    private fun countFiles(d: File): Int =
        d.walkTopDown().count { it.isFile && (it.name.endsWith(".bin") || it.name.endsWith(".daily")) }

    private fun filesOf(d: File): List<File> = d.walkTopDown().filter { it.isFile }.toList()

    private fun countLayer(d: File?): Pair<Int, Long> {
        if (d == null || !d.exists()) return 0 to 0L
        var c = 0
        var b = 0L
        d.walkTopDown().forEach { if (it.isFile) { c++; b += it.length() } }
        return c to b
    }

    private fun sizeOf(d: File): Long = d.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    companion object {
        /**
         * 仅供自检/bench：把一组日线直接写成 `.daily`，用来造"已有历史"的库。
         * 生产路径只有 [archiveDay]（由当日分时聚合）。
         */
        fun writeDailyForTest(dir: File, secid: String, bars: List<Bar>) {
            val code = secid.substringAfter('.')
            val f = File(dir, "$code.daily")
            f.parentFile?.mkdirs()
            MinuteVault(dir.parentFile?.parentFile ?: dir).writeDaily(f, bars)
        }

        /** 仅供自检：把 [bars] 里 [keepDays] 之前的搬进月层，返回搬走的条数。 */
        fun dumpMonthsForTest(dir: File, secid: String, bars: List<Bar>, keepDays: Int): Int {
            val root = dir.parentFile?.parentFile ?: dir
            val v = MinuteVault(root)
            val code = secid.substringAfter('.')
            v.writeDaily(File(dir, "$code.daily"), bars)
            return v.archiveMonths(keepDays = keepDays)
        }

        const val DEFAULT_FLUSH_MS = 60_000L
        const val DEFAULT_MAX_BYTES = 512L * 1024 * 1024
        const val MIN_BUDGET = 8L * 1024 * 1024
        const val RECENT_DAYS = 2
        const val KEEP_MINUTE_DAYS = 3
        private const val PRUNE_TARGET_PCT = 80L
        private const val PRUNE_INTERVAL_MS = 2_000L

        /** 魔数：`OSMV` = Ceres Minute Vault。 */
        private val MAGIC = byteArrayOf('O'.code.toByte(), 'S'.code.toByte(), 'M'.code.toByte(), 'V'.code.toByte())

        /** 格式版本。v1 = 无 avg；v2 = 带 flags 位图与 avg 字段。 */
        const val VERSION = 2
        const val VERSION_LEGACY = 1

        /** 字段位图：bit0 有 volume、bit1 有 avg、bit2 有 amount（预留）。 */
        const val F_HAS_VOLUME = 1
        const val F_HAS_AVG = 2
        const val F_HAS_AMOUNT = 4
        const val FLAGS_ALL = F_HAS_VOLUME or F_HAS_AVG

        /** 测试用：按 v1 布局写一个旧文件（证明"读旧→写新"的升级路径）。 */
        fun writeLegacy(file: File, points: List<TrendPoint>) {
            file.parentFile?.mkdirs()
            val bos = ByteArrayOutputStream()
            DataOutputStream(bos).use { out ->
                out.write(MAGIC)
                out.writeByte(VERSION_LEGACY)
                out.writeShort(0)
                out.writeByte(0)
                out.writeShort(points.size)
                for (p in points) {
                    out.writeShort(minuteOfStatic(p.time))
                    out.writeDouble(p.price)
                    out.writeDouble(p.volume)
                }
            }
            file.writeBytes(bos.toByteArray())
        }

        private fun minuteOfStatic(time: String): Int {
            val t = time.substringAfterLast(' ').replace(":", "")
            val h = t.take(2).toIntOrNull() ?: 0
            val m = t.drop(2).take(2).toIntOrNull() ?: 0
            return h * 60 + m
        }
    }
}
