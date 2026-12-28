package com.ceres.data.localdb

import com.ceres.data.Bar
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.perf.CapacityLedger
import com.ceres.data.perf.Pools
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter


class LocalDb(
    /** 缓存根（与 `skel/`、`local/` 同级）。null = 不启用（探针/单测里方便）。 */
    private val root: File?,
) {

    /** `localdb/` 目录。 */
    val dir: File? = root?.let { File(it, SUB) }

    init {
        // 向 perf 的分层账本注册（USER 层：不参与 LRU，suggestEvict 永远不会返回 localdb）。
        // root=null 的"未启用"实例不注册，免得设置页凭空多一行 0 字节。
        // 账本只关心"谁占了多少"，配额数值仍以本库 meta.json 的 quotaBytes 为准（账本那份给它做汇总用）。
        if (dir != null) {
            CapacityLedger.register(
                layer = "localdb",
                policy = CapacityLedger.Policy.USER,
                quotaBytes = readMetaQuota() ?: DEFAULT_QUOTA_BYTES,
                usage = { usedBytes() },
            )
        }
    }

    // 同一目录可同时有浏览仓库、建库、统计等多个实例。每次提交同步失效旧索引，
    // 读包与提交互斥，避免旧 offset 命中新包后把好文件误隔离。
    internal val access = dbAccess(root)
    private var generation = -1L
    private val indexes = HashMap<String, LocalDbIndex>()

    /** 已经验证过包头的 pack（相对路径 → true），避免每次读都重读 28 字节头。 */
    private val verifiedPacks = HashSet<String>()

    /** 读/写统计，给探针与设置页用。 */
    var reads = 0L
        private set
    var readMs = 0L
        private set
    var corrupt = 0L
        private set

    fun datasetDir(id: String): File? = dir?.let { File(File(it, "datasets"), id) }

    /** 因子表目录 `localdb/factors/`（与 datasets 平级：它不是行情，生命周期不同）。 */
    fun factorsDir(): File? = dir?.let { File(it, "factors") }

    /** 读某市场的复权因子表（缺失/坏文件 → null，当"没有因子"处理）。 */
    fun readFactors(market: Int): AdjFactors.Table? =
        AdjFactors.load(factorsDir()?.let { File(it, AdjFactors.fileName(market)) })

    /** 写某市场的复权因子表（原子替换）。 */
    fun writeFactors(table: AdjFactors.Table): Boolean {
        val f = factorsDir()?.let { File(it, AdjFactors.fileName(table.market)) } ?: return false
        val ok = AdjFactors.save(f, table)
        if (ok) CapacityLedger.report("localdb", usedBytes())
        return ok
    }

    /**
     * 流通股本轻表 `localdb/float/float-share.tsv`（secid → 股）。
     *
     * 为什么单独放一份而不是塞进量化快照目录：派生矩阵的构建/刷新只认识 [LocalDb]，
     * 而 `quant/finance.tsv` 在 cache 目录；矩阵与 TDX 财务快照通过这张轻表汇合。
     * 缺失/坏文件 → 空表（TURNOVER5 保持 null，绝不伪造 0）。
     */
    private fun floatShareFile(): File? = dir?.let { File(File(it, "float"), "float-share.tsv") }

    fun readFloatShares(): Map<String, Long> {
        val f = floatShareFile() ?: return emptyMap()
        if (!f.isFile) return emptyMap()
        return runCatching {
            val text = f.readText(Charsets.UTF_8)
            val nl = text.indexOf('\n')
            if (nl <= 0 || text.substring(0, nl) != FLOAT_SHARE_MAGIC) return@runCatching emptyMap<String, Long>()
            val out = HashMap<String, Long>(text.length / 16 + 8)
            for (line in text.substring(nl + 1).lineSequence()) {
                if (line.isBlank()) continue
                val t = line.indexOf('\t')
                if (t <= 0) continue
                val secid = line.substring(0, t)
                val shares = line.substring(t + 1).trim().toLongOrNull() ?: continue
                if (shares > 0L && secid.isNotBlank()) out[secid] = shares
            }
            out
        }.getOrElse { emptyMap<String, Long>() }
    }

    /** 原子写流通股本表（全量替换；只接受正股本）。返回是否落盘成功。 */
    fun writeFloatShares(bySecid: Map<String, Long>): Boolean {
        val f = floatShareFile() ?: return false
        val clean = bySecid.filterValues { it > 0L }
        if (clean.isEmpty()) return false
        val text = buildString(clean.size * 20 + 24) {
            append(FLOAT_SHARE_MAGIC).append('\n')
            for ((secid, shares) in clean) append(secid).append('\t').append(shares).append('\n')
        }
        return runCatching {
            LocalDbIndex.atomicWrite(f, text.toByteArray(Charsets.UTF_8))
            CapacityLedger.report("localdb", usedBytes())
            true
        }.getOrElse { false }
    }

    /** 一只票在库里有哪些数据集（回答"我本地有什么"）。 */
    fun datasetsOf(code: String): List<String> =
        indexes.entries.filter { it.value.entries.containsKey(code) }.map { it.key }

    /**
     * 读一只票的 K 线。
     *
     * 返回 **null** 的三种情况：① 库里本来没有这只票；② 索引/包头/记录 crc 任一不过（文件已挪进 quarantine）；
     * ③ 库未启用。调用方一律"当作没有，回去发网络请求"——本地库**永远不该是页面崩掉的原因**。
     */
    fun readBars(datasetId: String, code: String): List<Bar>? = synchronized(access) {
        readBarsLocked(datasetId, code)
    }

    private fun readBarsLocked(datasetId: String, code: String): List<Bar>? {
        val t0 = System.nanoTime()
        try {
            val idx = indexOf(datasetId) ?: return null
            val e = idx.get(code) ?: return null
            val pack = packFile(datasetId, e.packNo) ?: return null
            if (!verifyHeader(pack)) {
                quarantine(pack, "包头校验失败")
                return null
            }
            RandomAccessFile(pack, "r").use { raf ->
                raf.seek((LocalDbFormat.HEADER_BYTES + e.offset).toLong())
                val buf = ByteArray(e.bytes)
                raf.readFully(buf)
                val crc = LocalDbFormat.crc32(buf, 0, buf.size)
                if (crc != e.crc) {
                    // 整包 crc 是"体检"，单条 crc 是"这根能不能信"；单条不过就只丢这一只票
                    quarantine(pack, "记录 crc 不符 code=$code")
                    return null
                }
                return decodeEntry(buf)
            }
        } catch (t: Throwable) {
            if (RuntimeLog.enabled) RuntimeLog.warn("LOCALDB", "读 $datasetId/$code 失败：${t.message}")
            return null
        } finally {
            reads++
            readMs += (System.nanoTime() - t0) / 1_000_000
        }
    }

    /**
     * 读取结果 + **盘上价格的语义**。
     *
     * @param raw true = 盘上是原始价，调用方必须用 [AdjFactors] 折算到目标口径；
     *   false = 盘上是源站给的复权价（老 pack），原样用。
     * @param adjust 包头记录的复权口径（0 不 / 1 前 / 2 后），仅当 [raw] = false 时有意义。
     */
    class ReadResult(val bars: List<Bar>, val raw: Boolean, val adjust: Int)

    /**
     * 「没有数据」的六种原因。
     *
     * 为什么不能继续用 `List<Bar>?`：`null` 把"库没启用 / 没这个数据集 / 没这只票 /
     * 包坏了被隔离 / 记录 crc 不符 / 真读失败"六件事压成一个值 —— 调用方一律回网络，
     * 于是**损坏**（该报警、该重算）与**没有**（正常）在日志里长得一模一样
     * （2026-11-27 perf 审计条目）。这里把原因显式带出来，日志与探针才有话可说。
     */
    sealed interface BarsRead {
        data class Ok(val data: ReadResult) : BarsRead
        /** 没注入本地库目录（桌面预览/部分探针）。 */
        data object Disabled : BarsRead
        /** 该数据集从没建过（例如还没建库）。 */
        data class NoDataset(val datasetId: String) : BarsRead
        /** 数据集在，但没有这只票。 */
        data class NoCode(val datasetId: String, val code: String) : BarsRead
        /** 包/条目校验不过，已隔离（[reason] 带具体哪一步）。 */
        data class Corrupt(val datasetId: String, val code: String, val reason: String) : BarsRead
        /** 读盘抛异常（权限/IO）。 */
        data class Io(val datasetId: String, val code: String, val reason: String) : BarsRead
    }

    /** 带原因的读取（新代码用这个；[readBars]/[readBarsEx] 保持旧语义不动）。 */
    fun readBarsOutcome(datasetId: String, code: String): BarsRead = synchronized(access) {
        readOutcomeLocked(datasetId, code)
    }

    private fun readOutcomeLocked(datasetId: String, code: String): BarsRead {
        val t0 = System.nanoTime()
        try {
            val idx = indexOf(datasetId) ?: return BarsRead.NoDataset(datasetId)
            val e = idx.get(code) ?: return BarsRead.NoCode(datasetId, code)
            val pack = packFile(datasetId, e.packNo)
            ?: return BarsRead.Corrupt(datasetId, code, "包文件缺失 pack=${e.packNo}")
            if (!verifyHeader(pack)) {
                quarantine(pack, "包头校验失败")
                return BarsRead.Corrupt(datasetId, code, "包头校验失败（已隔离）")
            }
            RandomAccessFile(pack, "r").use { raf ->
                raf.seek((LocalDbFormat.HEADER_BYTES + e.offset).toLong())
                val buf = ByteArray(e.bytes)
                raf.readFully(buf)
                if (LocalDbFormat.crc32(buf, 0, buf.size) != e.crc) {
                    quarantine(pack, "记录 crc 不符 code=$code")
                    return BarsRead.Corrupt(datasetId, code, "记录 crc 不符（已隔离整包）")
                }
                val bars = decodeEntry(buf) ?: return BarsRead.Corrupt(datasetId, code, "条目解码失败")
                val h = try {
                    RandomAccessFile(pack, "r").use { r2 ->
                        val hb = ByteArray(LocalDbFormat.HEADER_BYTES)
                        r2.readFully(hb)
                        LocalDbFormat.readHeader(ByteBuffer.wrap(hb), pack.length())
                    }
                } catch (t: Throwable) {
                    return BarsRead.Corrupt(datasetId, code, "包头重复读取失败：${t.message}")
                }
                return BarsRead.Ok(ReadResult(bars, (h.flags and LocalDbFormat.FLAG_ADJ_RAW) != 0, h.adjust))
            }
        } catch (t: Throwable) {
            val msg = t.message ?: t::class.simpleName ?: "未知"
            if (RuntimeLog.enabled) RuntimeLog.warn("LOCALDB", "读 $datasetId/$code 失败：$msg")
            return BarsRead.Io(datasetId, code, msg)
        } finally {
            reads++
            readMs += (System.nanoTime() - t0) / 1_000_000
        }
    }

    /** 与 [readBars] 相同的读取，但把"盘上是不是原始价"一起带出来（禁止调用方自己猜）。 */
    fun readBarsEx(datasetId: String, code: String): ReadResult? =
        (readBarsOutcome(datasetId, code) as? BarsRead.Ok)?.data

    /** 某只票在索引里的条目（建库器判断"本地到哪天"用它，不读 payload）。 */
    fun entryOf(datasetId: String, code: String): LocalDbIndex.Entry? = indexOf(datasetId)?.get(code)

    /**
     * 某个数据集里所有代码（索引里有的，即"已经写好"的）。
     *
     * 为什么需要：全市场派生矩阵要遍历"库里到底有哪些票"，而 `datasetsOf()` 是按代码反查、
     * `entriesInPack()` 是按包查，都不适合"我要这个数据集的全部代码"。
     */
    fun codesIn(datasetId: String): List<String> = indexOf(datasetId)?.entries?.keys?.toList() ?: emptyList()

    /** 一趟扫索引，不为每个候选包号重复过滤、排序整张表。调用方持 writer。 */
    internal fun freePack(datasetId: String): Int {
        val used = indexOf(datasetId)?.entries?.values?.mapTo(hashSetOf()) { it.packNo }.orEmpty()
        return (0..Short.MAX_VALUE.toInt()).first { it !in used }
    }

    /** 某个包里的全部条目（续传时"重写整包"要知道包里已经有哪些票）。 */
    fun entriesInPack(datasetId: String, packNo: Int): List<LocalDbIndex.Entry> =
        indexOf(datasetId)?.entries?.values?.filter { it.packNo == packNo }?.sortedBy { it.code } ?: emptyList()

    /**
     * 读出某个包里已有的全部票（`BarItem` 形式，可直接喂回 [writePack]）。
     *
     * 为什么需要它：`writePack` 是**整包重写**。续传时如果只用"本批新拉到的票"去覆盖 packNo=3，
     * 包里原来那些票就被抹掉了 —— 索引里还留着它们的条目，读的时候 offset 全错。
     * 所以重写前必须先把这个包展开成 items，再和新数据合并。
     */
    fun itemsInPack(datasetId: String, packNo: Int): List<BarItem> =
        entriesInPack(datasetId, packNo).mapNotNull { e ->
            val bars = readBars(datasetId, e.code) ?: return@mapNotNull null
            BarItem(e.code, e.decimal, bars)
        }

    /** 已有数据集的 id 列表（`bars-day-1` 这种；给建库器/设置页展示用）。 */
    fun datasetIds(): List<String> {
        val d = dir ?: return emptyList()
        return File(d, "datasets").listFiles()?.filter { it.isDirectory }?.map { it.name }?.sorted() ?: emptyList()
    }

    /** 一只票里某段日期的切片（K 线增量刷新只需"最后一天之后的新数据"）。 */
    fun lastDayOf(datasetId: String, code: String): String? {
        val e = indexOf(datasetId)?.get(code) ?: return null
        val d = LocalDbFormat.dateOf(e.lastDay)
        return d.ifEmpty { null }
    }

    /** 写入一个包（一批股票）。**整包重写**：同一 packNo 再写一次就是幂等覆盖。 */
    suspend fun writePack(
        datasetId: String,
        kind: Int,
        market: Int,
        packNo: Int,
        adjust: Int,
        items: List<BarItem>,
        /**
         * true = 盘上存的是**原始价**（不带任何复权），读的时候必须用 [AdjFactors] 折算；
         * false = 老语义，"存的是源站按 [adjust] 给的复权价"。
         *
         * 为什么必须显式标：两种语义的价格**看起来都像正常价格**，混用的后果是
         * "同一只票一半复权一半不复权"，图上没有明显异常但 MA/涨跌幅全错。标记落在包头
         * `flags` 第 3 位（[LocalDbFormat.FLAG_ADJ_RAW]），[readBarsEx] 会把语义一起返回。
         */
        raw: Boolean = false,
    ): Boolean = withContext(Pools.local) {
        if (items.isEmpty()) return@withContext false
        val d = dir ?: return@withContext false
        val dsDir = File(File(d, "datasets"), datasetId)
        dsDir.mkdirs()
        val t0 = System.nanoTime()

        // 1) 组 payload：每只票 [code 6][decimal 1][count 2][26B × n]
        // 分两遍：先数"真正能写入的根数"（日期非法被跳过的不算），再落字节。
        // 一遍写不出正确 count —— 子头里的 count 必须在写记录前就定下来，否则要么回填时
        // 踩到别的字段（曾经 putShort(p+6) 把 decimal 盖了，读侧 count=0），要么回填后 crc 全失效。
        val counts = IntArray(items.size)
        val firsts = IntArray(items.size) { -1 }
        val lasts = IntArray(items.size) { -1 }
        for ((i, item) in items.withIndex()) {
            var n = 0
            for (b in item.bars) {
                val day = LocalDbFormat.dayOf(b.date)
                if (day < 0) continue
                if (firsts[i] < 0) firsts[i] = day
                lasts[i] = day
                n++
            }
            counts[i] = n
        }
        var payloadSize = 0
        for (i in items.indices) payloadSize += LocalDbIndex.SUB_HEADER_BYTES + counts[i] * LocalDbFormat.RECORD_BYTES
        val payload = ByteBuffer.allocate(payloadSize).order(ByteOrder.LITTLE_ENDIAN)
        val entries = ArrayList<LocalDbIndex.Entry>(items.size)
        for ((i, item) in items.withIndex()) {
            val start = payload.position()
            payload.put(LocalDbIndex.ascii6(item.code))   // 0..5 代码
            payload.put(item.decimal.toByte())            // 6    decimal
            payload.putShort(counts[i].toShort())         // 7..8 根数（读侧按它循环）
            for (b in item.bars) {
                val day = LocalDbFormat.dayOf(b.date)
                if (day < 0) continue // 解析不了的日期宁可跳过，也不写一个 1970-01-01
                payload.putShort(day.toShort())
                payload.putInt(LocalDbFormat.priceRaw(b.open, item.decimal))
                payload.putInt(LocalDbFormat.priceRaw(b.close, item.decimal))
                payload.putInt(LocalDbFormat.priceRaw(b.high, item.decimal))
                payload.putInt(LocalDbFormat.priceRaw(b.low, item.decimal))
                payload.putInt(b.volume.toInt())
                payload.putInt(LocalDbFormat.amountWan(b.amount))
            }
            val len = payload.position() - start
            val crc = LocalDbFormat.crc32(payload.array(), start, len)
            entries += LocalDbIndex.Entry(
                code = item.code,
                packNo = packNo,
                offset = start,
                barCount = counts[i],
                firstDay = firsts[i],
                lastDay = lasts[i],
                crc = crc,
                decimal = item.decimal,
            )
        }
        val payloadBytes = payload.array()
        val totalCrc = LocalDbFormat.crc32(payloadBytes, 0, payloadBytes.size)

        // 2) 头 + payload 一次写出，原子替换
        val header = ByteBuffer.allocate(LocalDbFormat.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val builtAt = (System.currentTimeMillis() / 1000).toInt()
        LocalDbFormat.writeHeader(
            dst = header,
            kind = kind,
            market = market,
            adjust = adjust,
            flags = LocalDbFormat.FLAG_HAS_AMOUNT or (if (raw) LocalDbFormat.FLAG_ADJ_RAW else 0),
            recordCount = entries.sumOf { it.barCount },
            payloadBytes = payloadBytes.size,
            crc = totalCrc,
            builtAt = builtAt,
        )
        val fileBytes = ByteArray(LocalDbFormat.HEADER_BYTES + payloadBytes.size)
        System.arraycopy(header.array(), 0, fileBytes, 0, LocalDbFormat.HEADER_BYTES)
        System.arraycopy(payloadBytes, 0, fileBytes, LocalDbFormat.HEADER_BYTES, payloadBytes.size)
        val pack = packFile(datasetId, packNo) ?: return@withContext false
        synchronized(access) {
            val old = indexOf(datasetId)
            val idx = LocalDbIndex(datasetId, old?.kind ?: kind, market)
            old?.entries?.values?.filter { it.packNo != packNo }?.forEach(idx::put)
            for (e in entries) idx.put(e)
            try {
                LocalDbIndex.atomicWrite(pack, fileBytes)
                idx.writeTo(File(dsDir, "index.bin"), builtAt)
            } finally {
                access.generation++
            }
            // 提交后的索引为不可变快照，其他读者仍可安全遍历旧条目。
            indexes.clear()
            verifiedPacks.clear()
            generation = access.generation
            indexes[datasetId] = idx
        }

        // 4) 用量报给账本（账本归 perf，这里只上报，不做决策）
        CapacityLedger.report("localdb", usedBytes())

        if (RuntimeLog.enabled) {
            RuntimeLog.event(
                kind = RuntimeLog.Kind.LOCAL,
                api = "localdb.writePack",
                detail = "$datasetId pack=$packNo codes=${items.size} bars=${entries.sumOf { it.barCount }} bytes=${fileBytes.size}",
                ms = (System.nanoTime() - t0) / 1_000_000,
                bytes = fileBytes.size,
                ok = true,
            )
        }
        true
    }

    /** 整包体检：逐条核 crc，返回人类可读报告（设置页"校验本地库"按钮用）。 */
    fun verifyPack(datasetId: String, packNo: Int): String {
        val idx = indexOf(datasetId) ?: return "索引缺失"
        val list = idx.entries.values.filter { it.packNo == packNo }
        if (list.isEmpty()) return "索引里没有 pack=$packNo"
        val pack = packFile(datasetId, packNo) ?: return "文件不存在"
        return try {
            verifyHeader2(pack)
            var bad = 0
            RandomAccessFile(pack, "r").use { raf ->
                for (e in list) {
                    raf.seek((LocalDbFormat.HEADER_BYTES + e.offset).toLong())
                    val buf = ByteArray(e.bytes)
                    raf.readFully(buf)
                    if (LocalDbFormat.crc32(buf, 0, buf.size) != e.crc) bad++
                }
            }
            "pack=$packNo codes=${list.size} bad=$bad bytes=${pack.length()}"
        } catch (t: Throwable) {
            quarantine(pack, "体检失败：${t.message}")
            "体检失败已隔离：${t.message}"
        }
    }

    /** 各数据集占用（字节）。 */
    fun datasetBytes(): Map<String, Long> {
        val d = dir ?: return emptyMap()
        val base = File(d, "datasets")
        val dirs = base.listFiles() ?: return emptyMap()
        return dirs.filter { it.isDirectory }.associate { ds ->
            ds.name to (ds.listFiles()?.sumOf { it.length() } ?: 0L)
        }
    }


    fun usedBytes(): Long {
        val d = dir ?: return 0L
        var total = datasetBytes().values.sum()
        for (sub in listOf("derived", "factors", "float")) {
            val f = File(d, sub)
            total += f.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }
        val log = File(d, "build.log")
        if (log.isFile) total += log.length()
        return total
    }


    fun clearAll(): Long = synchronized(access) { clearLocked() }

    private fun clearLocked(): Long {
        val d = dir ?: return 0L
        val before = usedBytes()
        val quota = readMetaQuota() ?: DEFAULT_QUOTA_BYTES
        runCatching { File(d, "datasets").deleteRecursively() }
            .onFailure { RuntimeLog.warn(SUB, "清空 datasets 失败：${it.message}") }
        runCatching { File(d, "quarantine").deleteRecursively() }
            .onFailure { RuntimeLog.warn(SUB, "清空 quarantine 失败：${it.message}") }
        runCatching { File(d, "build.log").delete() }
            .onFailure { RuntimeLog.warn(SUB, "删 build.log 失败：${it.message}") }
        // 派生矩阵与因子表**也是库的一部分**：不清它们等于"清完还能筛出 5575 只"
        // （2026-11-27 perf 审计 P0：清库后 scan() 仍 Ok scanned=5575、readFactors 水位还是 9827）。
        // 因子表尤其危险：留着它，K 线被删后再去折算等于拿"另一份库的复权"套新数据。
        runCatching { File(d, "derived").deleteRecursively() }
            .onFailure { RuntimeLog.warn(SUB, "清空 derived 失败：${it.message}") }
        runCatching { File(d, "factors").deleteRecursively() }
            .onFailure { RuntimeLog.warn(SUB, "清空 factors 失败：${it.message}") }
        runCatching { File(d, "float").deleteRecursively() }
            .onFailure { RuntimeLog.warn(SUB, "清空 float 失败：${it.message}") }
        // 索引缓存必须跟着失效：否则同一进程里再 readBars() 会拿内存里那份旧索引去查已删的包
        indexes.clear()
        File(d, "maintenance").deleteRecursively()
        access.generation++
        writeMeta(quota)
        val after = usedBytes()
        CapacityLedger.report("localdb", after)
        return (before - after).coerceAtLeast(0)
    }

    /**
     * 读清单里的配额，只认一个数字字段。
     *
     * 刻意不引 JSON 解析器：清单是**人可读**的，一旦被手改坏、或换成新 schema，
     * 这里必须"当作没有配额"继续用库，而不是让构造抛异常把整条数据链带死。
     * 正则匹配失败/文件缺失都返回 null（上层回落 [DEFAULT_QUOTA_BYTES]）。
     */
    private fun readMetaQuota(): Long? {
        val f = dir?.let { File(it, "meta.json") } ?: return null
        if (!f.isFile) return null
        return try {
            Regex("\"quotaBytes\"\\s*:\\s*(\\d+)").find(f.readText(Charsets.UTF_8))
                ?.groupValues?.getOrNull(1)?.toLongOrNull()
        } catch (t: Throwable) {
            RuntimeLog.warn(SUB, "读 meta.json 的配额失败：${t.message}")
            null
        }
    }


    fun writeMeta(quotaBytes: Long) {
        val d = dir ?: return
        d.mkdirs()
        val perDs = datasetBytes()
        val sb = StringBuilder()
        sb.append("{\n")
        sb.append("  \"schema\": ").append(LocalDbFormat.VERSION).append(",\n")
        sb.append("  \"builtAt\": \"").append(now()).append("\",\n")
        sb.append("  \"quotaBytes\": ").append(quotaBytes).append(",\n")
        sb.append("  \"usedBytes\": ").append(perDs.values.sum()).append(",\n")
        sb.append("  \"datasets\": [\n")
        val keys = perDs.keys.sorted()
        keys.forEachIndexed { i, id ->
            val idx = indexOf(id)
            sb.append("    {\"id\": \"").append(id).append("\", ")
            sb.append("\"kind\": ").append(idx?.kind ?: -1).append(", ")
            sb.append("\"market\": ").append(idx?.market ?: -1).append(", ")
            sb.append("\"codes\": ").append(idx?.entries?.size ?: 0).append(", ")
            sb.append("\"bars\": ").append(idx?.entries?.values?.sumOf { it.barCount } ?: 0).append(", ")
            sb.append("\"bytes\": ").append(perDs[id]).append(", ")
            val first = idx?.firstDayOverall() ?: -1
            val last = idx?.lastDayOverall() ?: -1
            sb.append("\"firstDay\": \"").append(LocalDbFormat.dateOf(first)).append("\", ")
            sb.append("\"lastDay\": \"").append(LocalDbFormat.dateOf(last)).append("\", ")
            sb.append("\"source\": \"tdx\"}")
            if (i != keys.lastIndex) sb.append(",")
            sb.append("\n")
        }
        sb.append("  ]\n}\n")
        LocalDbIndex.atomicWrite(File(d, "meta.json"), sb.toString().toByteArray(Charsets.UTF_8))
    }

    fun stats(): String {
        val per = datasetBytes()
        return "localdb(${dir?.absolutePath ?: "未启用"}) 数据集 ${per.size} 个，占用 ${per.values.sum() / 1024}KB，" +
            "读 ${reads} 次/${readMs}ms，坏文件 $corrupt"
    }

    // ------------------------------------------------------------------ 内部


    private fun quarantine(pack: File, reason: String) {
        corrupt++
        if (RuntimeLog.enabled) RuntimeLog.warn("LOCALDB", "隔离 ${pack.name}：$reason")
        try {
            val q = dir?.let { File(it, "quarantine") } ?: return
            q.mkdirs()
            val dst = File(q, pack.name + "." + System.currentTimeMillis() + ".bad")
            if (!pack.renameTo(dst)) pack.copyTo(dst, overwrite = true).also { pack.delete() }
        } catch (t: Throwable) {
            // 连挪都失败（只读目录/空间满）：至少把索引里的这条作废，避免每次都读它
            if (RuntimeLog.enabled) RuntimeLog.warn("LOCALDB", "隔离失败：${t.message}")
        }
    }

    internal fun rawHeader(dataset: String, packNo: Int): LocalDbFormat.Header? = synchronized(access) {
        val file = packFile(dataset, packNo) ?: return null
        runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val bytes = ByteArray(LocalDbFormat.HEADER_BYTES)
                raf.readFully(bytes)
                LocalDbFormat.readHeader(ByteBuffer.wrap(bytes), raf.length()).takeIf {
                    it.adjust == 0 && it.flags and LocalDbFormat.FLAG_ADJ_RAW != 0 &&
                        dataset == "bars-day-${it.market}-raw"
                }
            }
        }.getOrNull()
    }

    private fun indexOf(datasetId: String): LocalDbIndex? = synchronized(access) {
        if (generation != access.generation) {
            indexes.clear()
            verifiedPacks.clear()
            generation = access.generation
        }
        indexes[datasetId]?.let { return it }
        val dsDir = datasetDir(datasetId) ?: return null
        val idx = LocalDbIndex.load(File(dsDir, "index.bin"), datasetId) ?: return null
        indexes[datasetId] = idx
        return idx
    }

    internal fun removeUnusedPack(dataset: String, pack: Int) = synchronized(access) {
        if (indexOf(dataset)?.entries?.values?.none { it.packNo == pack } == true) {
            packFile(dataset, pack)?.delete()
        }
    }

    private fun packFile(datasetId: String, packNo: Int): File? {
        val dsDir = datasetDir(datasetId) ?: return null
        return File(dsDir, "%04d.pack".format(java.util.Locale.ROOT, packNo))
    }

    private fun packKey(datasetId: String, packNo: Int) = "$datasetId#$packNo"

    private fun verifyHeader(pack: File): Boolean {
        val key = packKey(pack.parentFile?.name ?: "", pack.name.removeSuffix(".pack").toIntOrNull() ?: -1)
        if (key in verifiedPacks) return true
        return try {
            verifyHeader2(pack)
            verifiedPacks += key
            true
        } catch (t: Throwable) {
            false
        }
    }

    private fun verifyHeader2(pack: File) {
        RandomAccessFile(pack, "r").use { raf ->
            val head = ByteArray(LocalDbFormat.HEADER_BYTES)
            raf.readFully(head)
            LocalDbFormat.readHeader(ByteBuffer.wrap(head), raf.length())
        }
    }

    private fun decodeEntry(buf: ByteArray): List<Bar> {
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(6)
        val decimal = bb.get().toInt() and 0xFF
        val count = bb.short.toInt()
        val out = ArrayList<Bar>(count)
        for (i in 0 until count) {
            val day = bb.short.toInt()
            val o = bb.int
            val c = bb.int
            val h = bb.int
            val l = bb.int
            val vol = bb.int.toLong() and 0xFFFFFFFFL
            val amt = bb.int.toLong() and 0xFFFFFFFFL
            out += Bar(
                date = LocalDbFormat.dateOf(day),
                open = LocalDbFormat.priceOf(o, decimal),
                close = LocalDbFormat.priceOf(c, decimal),
                high = LocalDbFormat.priceOf(h, decimal),
                low = LocalDbFormat.priceOf(l, decimal),
                volume = vol.toDouble(), // Model.Bar 的 volume/amount 是 Double（手/元），库里按 u32 存以省 8 字节
                amount = LocalDbFormat.amountOf(amt.toInt()),
                volumeUnit = com.ceres.data.VolumeUnit.HANDS, // B11：A 股/转债/期货这条腿本来就是手
            )
        }
        return out
    }

    /**
     * 清单里的时间戳（ISO-8601，带 +08:00 偏移）。
     *
     * 注意必须用 `OffsetDateTime` 而不是 `LocalDateTime`：模式里的 `xxx`（偏移）对 `LocalDateTime`
     * 会抛 `UnsupportedTemporalTypeException: Unsupported field: OffsetSeconds`——
     * 这个错只有在**真正写清单**时才炸，编译期完全看不见，所以这里写清楚原因。
     */
    private fun now(): String =
        OffsetDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx"))

    /** 一只票要写进库的最小单位。 */
    class BarItem(val code: String, val decimal: Int, val bars: List<Bar>)

    companion object {
        const val SUB = "localdb"
        private const val FLOAT_SHARE_MAGIC = "ceres-float\t1"

        /** 默认配额：轻档 1 年全 A ≈37MB，给 500MB 足够放 K 线 + 财务快照 + 未来 10 年。 */
        const val DEFAULT_QUOTA_BYTES = 500L * 1024 * 1024
    }
}
