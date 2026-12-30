package com.ceres.data.localdb

import com.ceres.data.Bar
import com.ceres.data.Result
import com.ceres.data.VolumeUnit
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.localdb.AdjFactors
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 量化选股用的**全市场派生指标矩阵**：一次算好、批量读。
 *
 * ## 为什么要有这个东西
 * 量化的条件从"几个数值区间"升级成多维之后（量比、5 日涨幅、距 60 日高、MA 距离、振幅…），
 * 这些量**全部由日 K 派生**，而日 K 已经在本地库里（26.00B/根、raw 存储 + 仿射复权）。
 * 让 UI 每次筛一遍去算 = 一次筛选要读 130 万根 K 线；让 5000 只各打一次网络 = 直接不可用
 * （实测一次快照 80 只 91ms、5000 只要 5.7s 且会把共享服务器打出限流）。
 * 所以：**收盘后算一次、落盘成列存、筛选时按代码批量读**。
 *
 * ## 格式（`localdb/derived/derived.bin`，单文件始终只保存"最新一版"）
 * ```
 * 头 28B： "OSDM" | version u16 | cols u16 | rows u32 | requested u32 | asOfDay u16 | flags u16
 *          | savedAt u32 | crc32 u32
 * `requested`（本次想要多少只）与 `rows`（算出来了多少）一起构成**覆盖率**，随文件一起存，
 * 这样读的人永远知道"这份矩阵盖了多大面"—— quant 界面该显示"已覆盖 N 只"，不是"全市场"。
 * 代码区： rows × 7B（code 6B ASCII + market 1B）
 * 列区：   cols × rows × 4B（float32，**NaN = 缺失**，不用单独位图）
 * 计数区： cols × 4B（u32，每列非空数；v6 起；flags bit0=1）
 * ```
 * - `asOfDay` 是"这份矩阵算到哪个交易日"（`LocalDbFormat.dayOf`），**增量判据**就是它。
 * - 缺失用 `NaN` 表达而不是 0：0 是"正好是 0"（比如距 60 日高 0% = 正在 60 日新高），
 *   与"算不出来"必须区分开 —— 这是 B9/B13 那两次"值不校验"的同一个教训。
 * - 校验：`crc32` 覆盖头之后所有字节；长度不符/版本不符/crc 不符一律返回 null，绝不抛。
 *
 * ## 口径（单位与定义，全部写死在 [COLUMNS] 里）
 * 价格一律**前复权**（与 `MarketRepository.bars()` 的 KDoc 契约一致，B9 广播）：
 * 本地库存的是原始价 + 逐事件仿射因子，这里读出来先按 `AdjFactors.Series.composeAfter(day)` 折算。
 * 除权后要不要重算，判据是 `AdjFactors.Table.syncedThrough`（同步水位）**大于**矩阵的 `asOfDay`，
 * 不是"最后一个事件日"——事件日天然早于今天，拿它比会永远判"要重算"。
 */
object DerivedMatrix {

    /** B2 探针计数：全表 scan 次数 / readRows（readMatrix 路径）次数。生产只增不减，探针可重置。 */
    @Volatile
    var scanCallsForProbe: Int = 0
        private set

    @Volatile
    var readRowsCallsForProbe: Int = 0
        private set

    fun resetProbeCounters() {
        scanCallsForProbe = 0
        readRowsCallsForProbe = 0
    }

    /**
     * 落盘格式版本。**加列必须 +1**（2026-12-05 修）。
     *
     * 为什么这不是"顺手写个数字"：`Col` 只能追加不能插入，所以老文件读进来时
     * 「列少了」是靠 `cols` 字段（而不是 version）识别并补 null 的。但这只解决了"老文件能读"，
     * 解决不了"新文件被当成老文件"—— 一旦 v5 的 21 列与本版 VERSION 不匹配，
     * 任何按版本分派的读方（含外部工具、探针、未来的迁移逻辑）都会走错分支。
     * 2026-12-04 加 11 列时忘了改这里，版本号停在 4，与 21 列的事实不符。
     */
    /**
     * v6（2026-12-19）：29 列（v6 八列早先已加但版本号没跟上）+ 每列 nonNull 计数尾区。
     * 读方要求 **version == VERSION 且 cols == Col.ALL.size**；旧 v5 文件直接报
     * 「旧版本 v5（N列）需重建」，不再静默补 null（那样新判据会悄悄失效）。
     */
    const val VERSION = 6
    /** 文件头 flags：尾区带每列 nonNull 计数（v6 起）。 */
    private const val FLAG_COUNTS = 1
    const val FILE_NAME = "derived.bin"
    const val SUB = "derived"

    /** 列定义。顺序即落盘顺序，**只能追加不能插入**（否则老文件会被读成错列）。 */
    enum class Col(
        val id: String,
        val label: String,
        /**
         * 唯一的「矩阵列 → 判定层 Derived 字段」键。UI 的 `axisWireOf`/`axisCondOf`
         * 都只按这个键查唯一接线表，不再各写一份 when（消除两处漂移）。
         * null 时必须显式声明 [scoreOnly] 或 [unwiredReason]。
         */
        val wireKey: String? = null,
        /** 只喂 v2 打分、判定层没有同名轴（v6 八列）。 */
        val scoreOnly: Boolean = false,
        /** 明确不接线的理由（口径不同等）。 */
        val unwiredReason: String? = null,
    ) {
        FIVE_RET("fiveRet", "5 日涨幅%", wireKey = "pct5d"),
        DIST60("dist60", "距 60 日高%", wireKey = "distTo60dHigh"),
        MA5_DIST("ma5Dist", "距 MA5%", wireKey = "distToMa5"),
        MA10_DIST("ma10Dist", "距 MA10%", wireKey = "distToMa10"),
        MA20_DIST("ma20Dist", "距 MA20%", wireKey = "distToMa20"),
        AMPLITUDE20(
            "amplitude20", "20 日平均振幅%",
            unwiredReason = "20 日平均振幅与判定层的当日振幅口径不同，不映射 Derived",
        ),
        TURNOVER5("turnover5", "5 日平均换手%", wireKey = "turnover5"),

        // ---- v3 追加（lead 2026-11-27 批准）：这两列原来只能现算，缺值走 SKIP 会把
        // "量比 ≥ 2" 变成"量比未参与判定"，返回量比 0.6 的票 —— 假命中比多花 400KB 严重得多。
        // 只许追加在末尾：索引位一旦挪动，老文件会被读成错列。
        VOL_RATIO("volumeRatio", "量比", wireKey = "volumeRatio"),
        AMPLITUDE(
            "amplitude", "当日振幅%",
            unwiredReason = "矩阵是收盘口径，盘中会低估；判定层取实时 quote.amplitude",
        ),

        // ---- v4 追加（2026-12-01，双池交集需要）：上游 `strict_trend` 与 `trend_observation`
        // 都有一条 "MA20 斜率向上"（`ma20 > prev_ma20`）。这条以前在 UI 里根本算不出来
        // （页面手里只有"距 MA20 的百分比"，没有前一日 MA20），于是趋势池的那一项只能
        // 记成"未参与"——而它恰恰是趋势确认里最关键的一项。列里存的是
        // `(ma20 / prevMa20 - 1) × 100`（>0 就是向上）。
        MA20_SLOPE("ma20Slope", "MA20 斜率%", wireKey = "ma20Slope"),


        // 前面那 10 列本质都是"当日快照 + 几条均线距离"，长线/中线/短线只能靠同一套数

        // 是三条腿各自真正的判据（口径参考 SimpleQuant / QVM 三分法 / aimoon Alpha Zoo）：
        //   长线要"质量 + 低波 + 真正的动量"，中线要"趋势结构 + 相对强度"，短线要"量能节奏"。
        // 仍然**只许追加在末尾**（索引位挪动会让老文件被读成错列）。
        //
        // RET20 / RET60: 20/60 个交易日的复权收益率%（动量）。与 FIVE_RET 同口径（×100）。
        RET20("ret20", "20 日收益%", wireKey = "ret20"),
        RET60("ret60", "60 日收益%", wireKey = "ret60"),
        // 长线核心：跳过最近 20 日的动量（近端反转会污染长线排序，SimpleQuant 的 120-20 同法）
        MOM_120_20("mom120_20", "120日动量(跳过近20日)%", wireKey = "mom120_20"),
        // 相对强度：60 日收益减去同期市场（用全样本中位数当代理，不依赖指数字段）
        REL_STRENGTH_60("rel60", "60日相对强度%", wireKey = "relStrength60"),
        // 已实现波动率：60 日收益率标准差%（年化前的日频值）。长线要低波。
        VOL_60("vol60", "60日波动率%", wireKey = "vol60"),
        // 60 日最大回撤%：从滚动峰值算最大回落。稳健性判据，越小越好。
        MDD_60("mdd60", "60日最大回撤%", wireKey = "mdd60"),
        // 距 250 日最高价%：长线看"离历史高位多远"，负得太多说明趋势没起来。
        DIST_HIGH_250("distHigh250", "距250日高%", wireKey = "distHigh250"),
        // 250 日区间位置：0=区间最低，100=最高。中线看"是否在区间上半部"。
        POS_IN_RANGE_250("pos250", "250日区间位置%", wireKey = "pos250"),
        // ATR14 / 收盘%：真实波幅占价格比。中短线用来剔"抖得没法做"的票。
        ATR_PCT("atrPct", "ATR14占价%", wireKey = "atrPct"),
        // 50 日上涨天数占比%：短线看"上涨日是否占多数"（趋势的持续性，不是幅度）
        UP_DAYS_50("upDays50", "50日上涨日占比%", wireKey = "upDays50"),
        // 量能趋势：5 日均量 / 20 日均量。>1 说明量在放大（中线趋势确认用）。
        VOL_TREND("volTrend", "量能趋势(5/20日均量)", wireKey = "volTrend"),


        // 这 8 列是"经典技术指标"，与 v5 那批"统计量"互补：v5 回答"涨了多少/抖得厉害吗"，
        // v6 回答"趋势在加速还是衰竭"（指标背离/超买超卖只能靠它们）。
        // 口径全部**百分比化**（MACD 用 (ema12-ema26)/收盘 ×100），这样不同价位的票可比较，
        // 也避免"一只 300 元的票 MACD 绝对值天然更大"这种假差异。
        // 仍然**只许追加在末尾**：索引位一挪，老文件会被读成错列。
        MACD_DIF("macdDif", "MACD DIF%", scoreOnly = true, unwiredReason = "仅喂 v2 打分，判定层无同名轴"),
        MACD_DEA("macdDea", "MACD DEA%", scoreOnly = true, unwiredReason = "仅喂 v2 打分，判定层无同名轴"),
        MACD_HIST("macdHist", "MACD 柱%", scoreOnly = true, unwiredReason = "仅喂 v2 打分，判定层无同名轴"),
        RSI14("rsi14", "RSI14", scoreOnly = true, unwiredReason = "仅喂 v2 打分，判定层无同名轴"),
        KDJ_K("kdjK", "KDJ K", scoreOnly = true, unwiredReason = "仅喂 v2 打分，判定层无同名轴"),
        KDJ_D("kdjD", "KDJ D", scoreOnly = true, unwiredReason = "仅喂 v2 打分，判定层无同名轴"),
        BOLL_PB("bollPb", "BOLL %b", scoreOnly = true, unwiredReason = "仅喂 v2 打分，判定层无同名轴"),
        BOLL_BW("bollBw", "BOLL 带宽%", scoreOnly = true, unwiredReason = "仅喂 v2 打分，判定层无同名轴"),
        ;

        init {
            require(wireKey != null || scoreOnly || !unwiredReason.isNullOrBlank()) {
                "派生矩阵列 $id 必须声明 wireKey / scoreOnly / unwiredReason 之一"
            }
            require(wireKey == null || (!scoreOnly && unwiredReason == null)) {
                "派生矩阵列 $id 不能同时声明 wireKey 与 scoreOnly/unwiredReason"
            }
        }

        val wired: Boolean get() = wireKey != null

        companion object {
            val ALL: List<Col> = entries.toList()
            private val byId = ALL.associateBy { it.id }
            fun of(id: String): Col? = byId[id]
        }
    }

    /** 列元数据自检（纯函数，探针/脚本可复跑）：违反时返回非空列表。 */
    fun metadataViolations(): List<String> {
        val out = ArrayList<String>()
        val ids = HashSet<String>()
        val keys = HashSet<String>()
        for (c in Col.ALL) {
            if (!ids.add(c.id)) out.add("列 id 重复：${c.id}")
            val declared = listOf(c.wireKey != null, c.scoreOnly, !c.unwiredReason.isNullOrBlank()).count { it }
            if (declared == 0) out.add("列 ${c.id} 未声明 wireKey/scoreOnly/unwiredReason")
            if (c.wireKey != null && declared > 1) out.add("列 ${c.id} 同时声明 wireKey 与 scoreOnly/unwiredReason")
            if (c.wireKey != null && !keys.add(c.wireKey)) out.add("wireKey 重复：${c.wireKey}")
            if (c.wireKey != null && c.wireKey.isBlank()) out.add("列 ${c.id} wireKey 为空")
        }
        return out
    }

    /**
     * 一行指标。缺失字段以 `NaN` 存在 `values` 数组里，对外仍返回 `null`
     * （**不是 0**）。数组按 [Col.ALL] 的 ordinal 定长存储，避免每行
     * `HashMap<Node>` + 装箱 `Double` 的堆开销（5578 行约省 8MB）。
     */
    class Row(
        val secid: String,
        internal val values: DoubleArray,
    ) {
        operator fun get(c: Col): Double? {
            val v = values[c.ordinal]
            return if (v.isNaN()) null else v
        }

        fun missingCols(): List<Col> = Col.ALL.filter { values[it.ordinal].isNaN() }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Row) return false
            if (secid != other.secid) return false
            if (values.size != other.values.size) return false
            for (i in values.indices) {
                val a = values[i]
                val b = other.values[i]
                if (a.isNaN() || b.isNaN()) {
                    if (a.isNaN() != b.isNaN()) return false
                } else if (a.toRawBits() != b.toRawBits()) {
                    return false
                }
            }
            return true
        }

        override fun hashCode(): Int {
            var h = secid.hashCode()
            for (v in values) {
                val bits = if (v.isNaN()) Double.NaN.toRawBits() else v.toRawBits()
                h = 31 * h + bits.hashCode()
            }
            return h
        }

        companion object {
            /** 从稀疏列映射构造一行；未出现的列与 null 都存为 NaN（缺失）。 */
            fun of(secid: String, map: Map<Col, Double?>): Row {
                val arr = DoubleArray(Col.ALL.size) { Double.NaN }
                for ((c, v) in map) {
                    arr[c.ordinal] = if (v == null || v.isNaN()) Double.NaN else v
                }
                return Row(secid, arr)
            }
        }
    }

    /** 一次构建的结果（给探针/体检行用的自述）。 */
    data class Stats(
        val requested: Int,
        val covered: Int,
        /** 库里没有这只票的日线（缺库票）。 */
        val noBars: Int,
        /** 有 K 线但根数不够算某列（通常 <21 根的新股）。 */
        val tooShort: Int,
        /** 缺流通股本（或股本 ≤0）→ `turnover5` 为 null 的票数。 */
        val noTurnover: Int,
        val asOfDay: Int,
        val bytes: Int,
        val elapsedMs: Long,
        /** 每列非空数（n/Col.ALL.size 可展示）；与产物尾区计数同源。 */
        val colNonNull: Map<Col, Int> = emptyMap(),
    ) {
        val coveragePct: Double get() = if (requested == 0) 0.0 else covered * 100.0 / requested
        fun line(): String = "覆盖 $covered/$requested(${"%.1f".format(coveragePct)}%) " +
            "缺库 $noBars 根数不足 $tooShort 无换手 $noTurnover " +
            "asOf=${LocalDbFormat.dateOf(asOfDay)} ${bytes}B ${elapsedMs}ms"
    }

    /**
     * 内存矩阵 = **一份不可变快照**（`@Volatile` 整体替换）。
     *
     * 为什么不是几个可变字段 + 一个 `HashMap`：2026-11-27 perf 审计指出两件事——
     * ①`cache/cacheAsOf/cacheDayKey/loadedLastMod` 四个字段没有同步，`refresh()` 改行、
     * `readMatrix()` 同时读，会读到"行是新的、水位是旧的"；
     * ②`scan()` 直接迭代 `HashMap`，并发下会 `ConcurrentModificationException`。
     * 改成"一次构建一份快照，之后只读"：写路径（build/refresh/load）在最后一步整体替换引用，
     * 读路径（readMatrix/scan）拿到的是稳定对象，既能并发也不需要锁。
     */
    private class Snapshot(
        val dir: String?,
        val lastMod: Long,
        val asOf: Int,
        val rows: Map<String, Row>,
        val list: List<Pair<String, Row>>,

        val colsWritten: Int = Col.ALL.size,
        /** 每列非空数（从落盘尾区读回；缺失时为空）。 */
        val colNonNull: Map<Col, Int> = emptyMap(),
    )

    @Volatile
    private var snap: Snapshot? = null

    /** 常驻行数上限：5200 行 × 8 列 × ~48B/列（Map 开销）≈ 2MB，留 4 倍余量。 */
    private const val CACHE_MAX = 20_000

    /**
     * 全市场（或指定子集）构建矩阵并落盘。
     *
     * @param date 目标交易日 `yyyy-MM-dd`（决定 `asOfDay`；只作为水位标记，不参与选票）
     * @param codes `"1.600519"` 形态；null = 库里所有建过日线 raw 数据集的票
     */
    suspend fun buildMatrix(db: LocalDb, date: String, codes: List<String>? = null): Result<Stats> {
        if (RuntimeLog.enabled) {
            RuntimeLog.event(RuntimeLog.Kind.LOCAL, "gpu-matrix", "buildMatrix 开始：$date", 0, 0, true)
        }
        val startedAt = System.currentTimeMillis()
        val dir = db.dir
            ?: return Result.Err("本地库未启用（没有可写目录），无法构建派生矩阵")
        val asOfDay = LocalDbFormat.dayOf(date)
        if (asOfDay <= 0) return Result.Err("日期不合法：$date")

        // 目标票：显式给就按给的，否则扫库里已有的 raw 日线数据集
        val targets: List<Pair<String, String>> = if (codes != null) {
            codes.mapNotNull { secid ->
                val market = secid.substringBefore('.').toIntOrNull() ?: return@mapNotNull null
                val code = secid.substringAfter('.')
                if (code.length == 6) secid to code else null
            }
        } else {
            val universe = MaintenanceState(db).universe()
            db.dailyEntries().filter { (id, e) ->
                e.lastDay <= asOfDay && (universe == null || id in universe)
            }.keys.map { it to it.substringAfter('.') }
        }
        if (targets.isEmpty()) return Result.Err("本地库里没有任何日线数据（先建库再算矩阵）")

        val factorTables = HashMap<Int, AdjFactors.Table?>()
        fun factorsOf(market: Int): AdjFactors.Table? = factorTables.getOrPut(market) { db.readFactors(market) }
        // 流通股本（股）：随 `localdb/float/float-share.tsv` 落盘，由 TDX 财务快照同步。
        // 缺票/缺文件 → 空表 → TURNOVER5 仍为 null（不伪造 0）。
        val floatShares: Map<String, Long> = db.readFloatShares()

        // 5 年档全市场超过 600 万个 Bar，不得一起常驻 Android 堆。指标最多看 250 根及前收，
        // 按批执行 GPU（或 CPU 回退），横截面排名仍只在全部行收齐后计算一次。
        var noBars = 0
        var tooShort = 0
        var noTurnover = 0
        val rows = ArrayList<Row>(targets.size)
        val accel = PanelAccel.impl?.takeIf { targets.size >= PanelAccel.minCodes && it.available() }
        if (accel == null) PanelAccel.notePath("CPU（未启用或未达批量阈值）")
        for (batch in targets.chunked(256)) {
            val cands = ArrayList<Cand>(batch.size)
            for ((secid, code) in batch) {
                currentCoroutineContext().ensureActive()
                val market = secid.substringBefore('.').toInt()
                val res = db.readBarsEx("bars-day-$market-raw", code)
                if (res == null || !res.raw || res.adjust != 0 || res.bars.isEmpty()) { noBars++; continue }
                val bars = res.bars.takeLast(251)
                val table = factorsOf(market)
                val series = table?.takeIf { it.lastCheckedDay(code) >= LocalDbFormat.dayOf(bars.last().date) }
                    ?.of(code)?.let { AdjFactors.Series(it.events) }
                cands.add(Cand(secid, bars, true, series))
            }
            if (cands.isEmpty()) continue
            val accelerated = accel?.let {
                runCatching { gpuRows(it, cands, floatShares) }.getOrNull()?.takeIf { list -> list.size == cands.size }
            }
            for ((i, c) in cands.withIndex()) {
                val row = if (accelerated != null) accelerated[i]
                    else computeRow(c.secid, c.bars, c.raw, c.series, floatShares)
                if (row == null) { tooShort++; continue }
                if (row[Col.TURNOVER5] == null) noTurnover++
                rows.add(row)
            }
        }
        currentCoroutineContext().ensureActive()
        if (rows.isEmpty()) return Result.Err("没有任何一只能算出指标（库里 ${targets.size} 只都缺数据）")

        val finalRows = withRelativeStrength(rows)
        val bytes = write(db, dir, asOfDay, finalRows, targets.size)
        val counts = countNonNull(finalRows)
        install(dir, derivedFile(dir).lastModified(), asOfDay, finalRows, colNonNull = counts)
        val stats = Stats(
            requested = targets.size, covered = rows.size, noBars = noBars, tooShort = tooShort,
            noTurnover = noTurnover, asOfDay = asOfDay, bytes = bytes,
            elapsedMs = System.currentTimeMillis() - startedAt,
            colNonNull = counts,
        )
        return Result.Ok(stats)
    }

    /**
     * 读矩阵。命中内存直接返回；否则读盘（整份一次性装进内存）。
     *
     * 只返回请求的代码：`codes` 里库中没有的行**不会出现在结果里**（调用方据此判定"未参与"）。
     */
    /** B7：`readRows` 的结果——请求码的只读视图 + 全表行数/水位（不拷贝 Row）。 */
    data class RowsResult(
        val rows: Map<String, Row>,
        val scanned: Int,
        val asOfDay: Int,
    )

    /**
     * 只读子集视图：`get` 查既有 `loaded.rows`，**不新建 HashMap、不拷贝 Row**。
     * 保留旧 `readMatrix` 语义：只返回请求的代码；库中没有的码不出现（取到 size=0）。
     */
    private class RowsView(
        private val source: Map<String, Row>,
        codes: List<String>,
    ) : Map<String, Row> {
        private val requested: Set<String> = if (codes.isEmpty()) emptySet() else LinkedHashSet(codes)
        private val matched: Int by lazy { requested.count { source.containsKey(it) } }
        override val size: Int get() = matched
        override fun isEmpty(): Boolean = size == 0
        override fun containsKey(key: String): Boolean = key in requested && source.containsKey(key)
        override fun containsValue(value: Row): Boolean = requested.any { source[it] == value }
        override fun get(key: String): Row? = if (key in requested) source[key] else null
        override val keys: Set<String>
            get() = requested.filterTo(LinkedHashSet()) { source.containsKey(it) }
        override val values: Collection<Row>
            get() = requested.mapNotNull { source[it] }
        override val entries: Set<Map.Entry<String, Row>>
            get() = object : kotlin.collections.AbstractSet<Map.Entry<String, Row>>() {
                override val size: Int get() = matched
                override fun iterator(): Iterator<Map.Entry<String, Row>> = object : Iterator<Map.Entry<String, Row>> {
                    private val it = requested.iterator()
                    private var next: Map.Entry<String, Row>? = null
                    private fun advance() {
                        while (it.hasNext()) {
                            val c = it.next()
                            val r = source[c]
                            if (r != null) {
                                next = java.util.AbstractMap.SimpleImmutableEntry(c, r)
                                return
                            }
                        }
                        next = null
                    }
                    override fun hasNext(): Boolean {
                        if (next == null) advance()
                        return next != null
                    }
                    override fun next(): Map.Entry<String, Row> {
                        if (next == null) advance()
                        val e = next ?: throw NoSuchElementException()
                        next = null
                        return e
                    }
                }
            }
    }

    /**
     * B7：按 secid 读矩阵行（O(请求码数)，不扫全表）。返回只读视图 + 矩阵总行数/水位。
     * 量化面板粗筛与打分共用这一次读取，不再每页两次 `scan`。
     */
    fun readRows(db: LocalDb, codes: List<String>): Result<RowsResult> {
        readRowsCallsForProbe++
        val loaded = ensureLoaded(db) ?: return Result.Err(problemOf(db))
        val day = loaded.asOf
        if (day <= 0) return Result.Err("矩阵水位异常")
        return Result.Ok(RowsResult(RowsView(loaded.rows, codes), loaded.list.size, day))
    }

    fun readMatrix(db: LocalDb, codes: List<String>): Result<Map<String, Row>> {
        return when (val r = readRows(db, codes)) {
            is Result.Ok -> Result.Ok(r.value.rows)
            is Result.Err -> r
        }
    }

    /** 扫描结果：命中列表 + 每只缺了哪些列（缺失是**信息**，不是失败）。 */
    data class ScanResult(
        val scanned: Int,
        val hits: List<Hit>,
        val asOfDay: Int,
        val elapsedMs: Long,
    ) {
        data class Hit(val secid: String, val missing: List<Col>)
    }


    fun scan(db: LocalDb, predicate: (String, Row) -> Boolean): Result<ScanResult> {
        scanCallsForProbe++
        val startedAt = System.currentTimeMillis()
        val loaded = ensureLoaded(db) ?: return Result.Err(problemOf(db))
        val day = loaded.asOf
        val hits = ArrayList<ScanResult.Hit>(64)
        var missCnt = 0
        // 迭代**不可变列表**而不是 HashMap：并发下不会 CME，顺序也稳定（同输入同输出）
        for ((secid, row) in loaded.list) {
            val ok = predicate(secid, row)
            if (!ok) continue
            val missing = row.missingCols()
            if (missing.isNotEmpty()) missCnt++
            hits.add(ScanResult.Hit(secid, missing))
        }
        // 命中多的先按代码排序，保证同样输入给同样的顺序（UI 后续还会按自己的 key 排）
        hits.sortBy { it.secid }
        return Result.Ok(
            ScanResult(
                scanned = loaded.list.size, hits = hits, asOfDay = day,
                elapsedMs = System.currentTimeMillis() - startedAt,
            ),
        )
    }

    /** 矩阵算到哪天（`yyyy-MM-dd`）；没算过返回 null。 */
    fun asOfDate(db: LocalDb): String? {
        val day = ensureLoaded(db)?.asOf ?: return null
        return if (day > 0) LocalDbFormat.dateOf(day) else null
    }

    /**
     * 增量：只重算"库里日线末根 **新于** 矩阵水位"的票，其余沿用旧值。
     *
     * **诚实说明**（给量化同事看）：交易日收盘后全市场的末根都会前进，所以那时增量 ≈ 全量，
     * 只省掉"没变的票"。真正省时间的场景是：盘中对自选子集刷新、或只有部分票补到了当天。
     */
    suspend fun refresh(db: LocalDb, date: String, codes: List<String>? = null): Result<Stats> {
        val oldSnap = ensureLoaded(db)
        val oldDay = oldSnap?.asOf ?: 0
        if (oldDay <= 0 || codes == null) return buildMatrix(db, date)
        val asOfDay = LocalDbFormat.dayOf(date)
        val all = codes ?: db.codesIn("bars-day-2-raw").map { "2.$it" } +
            db.codesIn("bars-day-0-raw").map { "0.$it" } +
            db.codesIn("bars-day-1-raw").map { "1.$it" }
        val stale = all.filter { secid ->
            val market = secid.substringBefore('.').toIntOrNull() ?: return@filter false
            val code = secid.substringAfter('.')
            val last = db.entryOf("bars-day-$market-raw", code)?.lastDay ?: 0
            last >= oldDay || oldSnap?.rows?.containsKey(secid) != true
        }
        val startedAt = System.currentTimeMillis()
        if (stale.isEmpty()) {
            return Result.Ok(
                Stats(all.size, oldSnap?.rows?.size ?: 0, 0, 0, 0, oldDay, 0,
                    System.currentTimeMillis() - startedAt,
                    oldSnap?.colNonNull ?: emptyMap()),
            )
        }
        // 只重算 stale，其余从旧快照里捞回来拼一份完整矩阵（旧快照只读，新列表另建）
        val merged = LinkedHashMap<String, Row>(oldSnap?.rows ?: emptyMap())
        val factorTables = HashMap<Int, AdjFactors.Table?>()
        val floatShares = db.readFloatShares()
        for (secid in stale) {
            val market = secid.substringBefore('.').toInt()
            val code = secid.substringAfter('.')
            val res = db.readBarsEx("bars-day-$market-raw", code) ?: continue
            val series = factorTables.getOrPut(market) { db.readFactors(market) }
                ?.of(code)?.let { AdjFactors.Series(it.events) }
            val row = computeRow(secid, res.bars, res.raw, series, floatShares) ?: continue
            merged[secid] = row
        }
        val rows = withRelativeStrength(merged.values.toList())
        val bytes = write(db, db.dir!!, asOfDay, rows, all.size)
        val counts = countNonNull(rows)
        install(db.dir!!, derivedFile(db.dir!!).lastModified(), asOfDay, rows, colNonNull = counts)
        return Result.Ok(
            Stats(
                requested = all.size, covered = rows.size, noBars = 0, tooShort = 0,
                noTurnover = rows.count { it[Col.TURNOVER5] == null },
                asOfDay = asOfDay, bytes = bytes,
                elapsedMs = System.currentTimeMillis() - startedAt,
                colNonNull = counts,
            ),
        )
    }

    // ------------------------------------------------------------------ 计算

    /**
     * 单只计算（纯函数，探针要拿它跟"直接手算"逐字段对拍）。
     *
     * @param raw true = [bars] 是原始价，需要按 [series] 折算成前复权；false = 已经是复权价
     */
    /** 第一相读到的候选：secid + 原始 K 线 + 是否原始价 + 复权序列。 */
    private class Cand(val secid: String, val bars: List<Bar>, val raw: Boolean, val series: AdjFactors.Series?)


    /**
     * 探针入口（internal）：对一批 (secid, K 线) 直接走 GPU 批量路径。
     *
     * 为什么留这个口子：`gpuRows` 要 `Cand`（含复权序列），探针造不出真实复权表，
     * 但"批量拼数组 → 内核 → 抽样复核 → 构行"这段代码必须在**真 GPU** 上被跑到，
     * 否则生产路径的验证只剩"编译通过"。
     */
    internal fun computeRowsViaAccel(accel: PanelAccel.Impl, items: List<Pair<String, List<Bar>>>): List<Row?>? =
        gpuRows(accel, items.map { Cand(it.first, it.second, false, null) })

    /**
     * v6 的 8 列（纯函数，**CPU 与 GPU 两条路径共用同一份实现**）。
     *
     * 为什么共用：如果只在 CPU 侧算，GPU 路径这 8 列会是 null，而抽样复核会立刻判"缺失不一致"
     * → 每轮整轮回退 CPU，GPU 等于被悄悄关掉。所以**两条路径都调用它**：
     * GPU 仍承担 v1–v5 那 19 列（最贵的一段），这 8 列在这里按同一份代码补。
     *
     * 口径（全部相对收盘价，百分比化，见 Col 注释）：
     *  · MACD(12,26,9)：EMA 以首根收盘为种子；DIF/DEA/柱 = (ema12-ema26)/c、ema9(DIF)、DIF-DEA
     *  · RSI14：最近 14 个涨跌幅的平均涨幅/平均跌幅 → 100-100/(1+RS)
     *  · KDJ(9,3,3)：RSV=(c-LL9)/(HH9-LL9)×100；K=⅔K+⅓RSV、D=⅔D+⅓K（初值 50）
     *  · BOLL(20,2)：%b=(c-lower)/(upper-lower)×100；带宽=(upper-lower)/mid×100
     * 长度不足一律 null（不拿 20 根硬算 26 日 EMA）。
     */
    internal fun extrasOf(bars: List<com.ceres.data.Bar>): Map<Col, Double?> {
        val out = LinkedHashMap<Col, Double?>(8)
        for (c in listOf(Col.MACD_DIF, Col.MACD_DEA, Col.MACD_HIST, Col.RSI14,
                         Col.KDJ_K, Col.KDJ_D, Col.BOLL_PB, Col.BOLL_BW)) out[c] = null
        val n = bars.size
        if (n < 2) return out
        val cl = DoubleArray(n) { bars[it].close }
        val c0 = cl[n - 1]
        if (!(c0 > 0.0)) return out

        fun ema(period: Int): DoubleArray {
            val k = 2.0 / (period + 1.0)
            val e = DoubleArray(n)
            e[0] = cl[0]
            for (i in 1 until n) e[i] = cl[i] * k + e[i - 1] * (1 - k)
            return e
        }
        if (n >= 26) {
            val e12 = ema(12); val e26 = ema(26)
            val dif = DoubleArray(n) { i -> e12[i] - e26[i] }
            val k9 = 2.0 / 10.0
            val dea = DoubleArray(n)
            dea[0] = dif[0]
            for (i in 1 until n) dea[i] = dif[i] * k9 + dea[i - 1] * (1 - k9)
            out[Col.MACD_DIF] = dif[n - 1] / c0 * 100.0
            out[Col.MACD_DEA] = dea[n - 1] / c0 * 100.0
            out[Col.MACD_HIST] = (dif[n - 1] - dea[n - 1]) / c0 * 100.0
        }
        if (n >= 15) {
            var gain = 0.0; var loss = 0.0
            for (i in n - 14 until n) {
                val d = cl[i] - cl[i - 1]
                if (d > 0) gain += d else loss -= d
            }
            out[Col.RSI14] = when {
                // 平盘（涨跌都为 0）：RSI 没有定义，按中性 50 —— 印 100 会变成"超买"假信号
                gain == 0.0 && loss == 0.0 -> 50.0
                loss == 0.0 -> 100.0
                gain == 0.0 -> 0.0
                else -> 100.0 - 100.0 / (1.0 + gain / loss)
            }
        }
        if (n >= 9) {
            var k = 50.0; var d = 50.0
            // 从第 9 根起逐日推进（KDJ 是递推量，只算最后一天也必须把历史走一遍）
            for (i in 8 until n) {
                var hh = Double.NEGATIVE_INFINITY; var ll = Double.POSITIVE_INFINITY
                for (j in i - 8..i) { if (bars[j].high > hh) hh = bars[j].high; if (bars[j].low < ll) ll = bars[j].low }
                val rsv = if (hh > ll) (cl[i] - ll) / (hh - ll) * 100.0 else 50.0
                k = k * 2.0 / 3.0 + rsv / 3.0
                d = d * 2.0 / 3.0 + k / 3.0
            }
            out[Col.KDJ_K] = k; out[Col.KDJ_D] = d
        }
        if (n >= 20) {
            var sum = 0.0
            for (i in n - 20 until n) sum += cl[i]
            val mid = sum / 20.0
            var varSum = 0.0
            for (i in n - 20 until n) { val x = cl[i] - mid; varSum += x * x }
            val sd = kotlin.math.sqrt(varSum / 20.0)
            val upper = mid + 2 * sd; val lower = mid - 2 * sd
            if (upper > lower) out[Col.BOLL_PB] = (c0 - lower) / (upper - lower) * 100.0
            if (mid > 0.0) out[Col.BOLL_BW] = (upper - lower) / mid * 100.0
        }
        return out
    }

    private fun gpuRows(
        accel: PanelAccel.Impl,
        cands: List<Cand>,
        floatShares: Map<String, Long> = emptyMap(),
    ): List<Row?>? {
        val started = System.currentTimeMillis()
        val qfqAll = cands.map { qfqOf(it.bars, it.raw, it.series) }
        var maxM = 1
        for (q in qfqAll) {
            val n = q.size
            val len = n - maxOf(1, n - 250)
            if (len > maxM) maxM = len
        }
        if (maxM > 250) maxM = 250
        val k = cands.size
        val cl = FloatArray(maxM * k); val hi = FloatArray(maxM * k)
        val lo = FloatArray(maxM * k); val vo = FloatArray(maxM * k)
        val aux = FloatArray(8 * k)
        val eligible = ArrayList<Int>(k)          // 参与 GPU 的票
        val cpuOnly = ArrayList<Int>()            // 窗口 <21 根的票：交给 CPU
        for (i in 0 until k) {
            val q = qfqAll[i]; val n = q.size
            // 窗口起点与 CPU 的 `win250`（`maxOf(1, n - 250)`）逐字一致：
            // 全部 29 列都必须同窗口同种子，否则 v6 的递推量（EMA/KDJ）会各算各的。
            val wstart = maxOf(1, n - 250)
            val len = n - wstart
            if (len < 21) { cpuOnly.add(i); continue }
            eligible.add(i)
            for (j in 0 until len) {
                val b = q[wstart + j]
                cl[i * maxM + j] = b.close.toFloat()
                hi[i * maxM + j] = b.high.toFloat()
                lo[i * maxM + j] = b.low.toFloat()
                vo[i * maxM + j] = b.volume.toFloat()
            }
            fun ref(back: Int): Float = if (n >= back && q[n - back].close > 0.0) q[n - back].close.toFloat() else Float.NaN
            var hi60 = Float.NaN
            if (n >= 1) {
                var h = 0.0
                for (j in maxOf(0, n - 60) until n) if (q[j].high > h) h = q[j].high
                if (h > 0.0) hi60 = h.toFloat()
            }
            aux[i * 8 + 0] = len.toFloat()
            aux[i * 8 + 1] = ref(6)
            aux[i * 8 + 2] = ref(21)
            aux[i * 8 + 3] = ref(61)
            aux[i * 8 + 4] = ref(121)
            aux[i * 8 + 5] = q[wstart - 1].close.toFloat()
            aux[i * 8 + 6] = hi60
            aux[i * 8 + 7] = 0f
        }
        // GPU 只算 eligible 那批：把它们的行紧凑排在前面，省得为 cpuOnly 的票也传一次
        val kk = eligible.size
        val cg = FloatArray(maxM * kk); val hg = FloatArray(maxM * kk)
        val lg = FloatArray(maxM * kk); val vg = FloatArray(maxM * kk)
        val ag = FloatArray(8 * kk)
        for ((pos, i) in eligible.withIndex()) {
            System.arraycopy(cl, i * maxM, cg, pos * maxM, maxM)
            System.arraycopy(hi, i * maxM, hg, pos * maxM, maxM)
            System.arraycopy(lo, i * maxM, lg, pos * maxM, maxM)
            System.arraycopy(vo, i * maxM, vg, pos * maxM, maxM)
            System.arraycopy(aux, i * 8, ag, pos * 8, 8)
        }
        val tCompute = System.nanoTime()
        val outv = accel.compute(maxM, kk, cg, hg, lg, vg, ag) ?: run {
            PanelAccel.notePath("CPU（GPU 计算失败，整轮回退：" + accel.summary() + "）")
            RuntimeLog.warn("gpu-matrix", "compute 返回 null（k=$kk maxM=$maxM）→ 整轮回退 CPU：" + accel.summary())
            return null
        }
        val computeMs = (System.nanoTime() - tCompute) / 1_000_000

        // 从 GPU 结果构行
        val result = arrayOfNulls<Row>(k)
        for ((pos, i) in eligible.withIndex()) {
            val vals = LinkedHashMap<Col, Double?>(Col.ALL.size)
            // 核现在产出全部 PanelAccel.COLS(=29) 列（2026-12-14 起含 v6 八列），CPU 侧不再补算。
            // 抽样复核仍然是"核 vs computeRow"逐列对拍 —— 那是唯一能证明这 8 列搬对了的东西。
            for (ci in 0 until PanelAccel.COLS) {
                val v = outv[pos * PanelAccel.COLS + ci]
                vals[Col.ALL[ci]] = if (v.isNaN()) null else v.toDouble()
            }
            // 内核换手列恒 NaN（ocl_bridge.c 不算换手，无股本入参），这里用与 CPU 同一函数补
            vals[Col.TURNOVER5] = turnover5Of(cands[i].bars, floatShares[cands[i].secid])
            vals[Col.REL_STRENGTH_60] = null // 由 withRelativeStrength 批量回填
            result[i] = Row.of(cands[i].secid, vals)
        }
        for (i in cpuOnly) result[i] = computeRow(cands[i].secid, cands[i].bars, cands[i].raw, cands[i].series, floatShares)

        // ── 抽样复核（不一致 → 返回空列表，调用方整轮回退 CPU） ──
        var checked = 0
        var bad = 0
        var firstBadLogged = false
        var firstBadText: String? = null
        if (kk > 0) {
            val step = maxOf(1, kk / PanelAccel.SAMPLE_CODES)
            var pos = 0
            while (pos < kk && checked < PanelAccel.SAMPLE_CODES) {
                val i = eligible[pos]
                val cpuRow = computeRow(cands[i].secid, cands[i].bars, cands[i].raw, cands[i].series, floatShares)
                val gpuRow = result[i]
                checked++
                if (cpuRow == null || gpuRow == null) { bad++; pos += step; continue }
                var sampleBad: String? = null
                for (col in Col.ALL) {
                    if (col == Col.REL_STRENGTH_60) continue
                    val a = cpuRow[col]; val b = gpuRow[col]
                    if ((a == null) != (b == null)) { bad++; sampleBad = "${cands[i].secid} ${col.id} cpu=$a gpu=$b（缺失不一致）"; break }
                    if (a == null) continue
                    val d = kotlin.math.abs(a - b!!)
                    if (d > 1e-3 && d / kotlin.math.abs(a) > 1e-4) { bad++; sampleBad = "${cands[i].secid} ${col.id} cpu=$a gpu=$b diff=$d"; break }
                }
                if (sampleBad != null && !firstBadLogged) {
                    firstBadLogged = true
                    firstBadText = sampleBad
                }
                pos += step
            }
        }
        if (bad > 0) {
            PanelAccel.notePath("CPU（GPU 抽样复核 $checked 只里 $bad 只不一致，整轮回退）")
            RuntimeLog.warn("gpu-matrix",
                "抽样复核不一致 $checked 只里 $bad 只 → 整轮回退 CPU；首例：${firstBadText ?: "无"}；" + accel.summary())
            return null
        }
        val ms = System.currentTimeMillis() - started
        PanelAccel.notePath("GPU（$kk 只 · ${ms}ms · 抽样复核 $checked/$checked 一致 · CPU 兜底 ${cpuOnly.size} 只）")
        RuntimeLog.event(RuntimeLog.Kind.LOCAL, "gpu-matrix",
            "GPU 批量成功：$kk 只 · 传${maxM}根 · compute ${computeMs}ms · 总 ${ms}ms · 抽样复核 $checked/$checked 一致", ms, 96 * kk, true)
        return result.toList()
    }

    /**
     * 前复权折算（computeRow 与 GPU 批量**共用同一个函数**）。
     *
     * 为什么要抽出来：GPU 批量必须拿到"和前复权后一模一样的价"，如果两边各写一份折算，
     * 一处漏了 `composeAfter` 的加法项，GPU 与 CPU 就会在"有除权事件"的票上系统性错开——
     * 而这批票恰好是最值得看的那批（除权前后）。
     */
    private fun qfqOf(bars: List<Bar>, raw: Boolean, series: AdjFactors.Series?): List<Bar> {
        if (!raw || series == null || series.events.isEmpty()) return bars
        return bars.map { b ->
            val d = LocalDbFormat.dayOf(b.date)
            if (d < 0) b else {
                val k = series.composeAfter(d)
                b.copy(open = b.open * k[0] + k[1], close = b.close * k[0] + k[1],
                    high = b.high * k[0] + k[1], low = b.low * k[0] + k[1])
            }
        }
    }

    fun computeRow(
        secid: String,
        bars: List<Bar>,
        raw: Boolean,
        series: AdjFactors.Series?,
        floatShares: Map<String, Long> = emptyMap(),
    ): Row? {
        if (bars.size < 21) return null // MA20 至少要 20 根 + 当日；不足就整行不要，交给 tooShort 计数
        val qfq: List<Bar> = qfqOf(bars, raw, series)

        val n = qfq.size
        val last = qfq[n - 1]
        val close = last.close
        if (close <= 0.0) return null
        val vals = LinkedHashMap<Col, Double?>(Col.ALL.size)

        // 5 日涨幅：与 5 个交易日前的收盘比
        vals[Col.FIVE_RET] = if (n >= 6 && qfq[n - 6].close > 0) {
            (close / qfq[n - 6].close - 1.0) * 100.0
        } else null

        // 距 60 日高：用最近 60 根（含当日）的最高价，负值表示低于高点
        val hi = qfq.subList(maxOf(0, n - 60), n).maxOf { it.high }
        vals[Col.DIST60] = if (hi > 0) (close / hi - 1.0) * 100.0 else null

        fun maDistBack(k: Int): Double? {
            if (n < k) return null
            var sum = 0.0
            for (i in n - k until n) sum += qfq[i].close
            val ma = sum / k
            return if (ma > 0) (close / ma - 1.0) * 100.0 else null
        }
        vals[Col.MA5_DIST] = maDistBack(5)
        vals[Col.MA10_DIST] = maDistBack(10)
        vals[Col.MA20_DIST] = maDistBack(20)

        // MA20 斜率：今天这根算出的 MA20 与"截止到前一根"的 MA20 之比。
        // 需要 n ≥ 21：MA20 要 20 根，前一日 MA20 要 closes[n-21 … n-2]（同样 20 根）。
        vals[Col.MA20_SLOPE] = run {
            if (n < 21) return@run null
            fun maAt(lastIndex: Int): Double {
                var sum = 0.0
                for (i in lastIndex - 19..lastIndex) sum += qfq[i].close
                return sum / 20.0
            }
            val cur = maAt(n - 1)
            val prev = maAt(n - 2)
            if (prev <= 0.0) null else (cur / prev - 1.0) * 100.0
        }

        // 20 日平均振幅：每天 (high-low)/昨收 的均值
        var amp = 0.0
        var ampN = 0
        for (i in maxOf(1, n - 20) until n) {
            val prev = qfq[i - 1].close
            if (prev > 0) { amp += (qfq[i].high - qfq[i].low) / prev * 100.0; ampN++ }
        }
        vals[Col.AMPLITUDE20] = if (ampN > 0) amp / ampN else null

        // 5 日平均换手 = mean(最近 5 个交易日 成交量(股) / 流通股本(股) × 100)
        // 缺流通股本仍为 null（不伪造 0）；口径与 Units.turnoverPct 一致（手 ×100 → 股）。
        vals[Col.TURNOVER5] = turnover5Of(qfq, floatShares[secid])

        // 量比 = 当日量 / 前 5 日均量（**不含当日**：含进去会把"今天放量"平均掉，
        // 与 `ui/.../quant/Screening.kt` 的 `Derived.volumeRatio` 同口径）。
        vals[Col.VOL_RATIO] = if (n >= 6) {
            var sum = 0.0
            for (i in n - 6 until n - 1) sum += qfq[i].volume
            val base = sum / 5.0
            if (base > 0.0 && qfq[n - 1].volume > 0.0) qfq[n - 1].volume / base else null
        } else null

        // 当日振幅 = (最高 − 最低) / 昨收 × 100；昨收取**前一根**（与 `Quote.amplitude` 同义）
        vals[Col.AMPLITUDE] = if (n >= 2 && qfq[n - 2].close > 0.0) {
            (qfq[n - 1].high - qfq[n - 1].low) / qfq[n - 2].close * 100.0
        } else null


        //
        // 与上面那些"当日快照"不同，这 10 列全部要遍历最近 250 根。
        // 写法上刻意**单趟循环里累加**（不是每列各扫一遍）：250 根 × 10 列如果各扫一遍
        // 就是 2500 次访问，合并成一趟只要 250 次——这条在 GPU 上同样成立（见 ocl_bridge.c
        // 的 panel 内核，那里是同一个循环结构）。
        //
        // 缺失语义与全库一致：**算不出来就是 null，不许填 0**。

        //   填 0 会让"波动率 0"的票排在最前面——那是假数据，比缺失更危险。
        run {
            val win250 = qfq.subList(maxOf(1, n - 250), n)
            if (win250.size < 20) return@run   // 不足 20 根就别算了，十列全 null

            var sumR20 = 0.0; var sumR20sq = 0.0
            var sumR60 = 0.0; var sumR60sq = 0.0
            var sumV20 = 0.0; var sumV5 = 0.0
            var maxH250 = Double.NEGATIVE_INFINITY
            var minL250 = Double.POSITIVE_INFINITY
            var maxC60 = Double.NEGATIVE_INFINITY
            var mdd60 = 0.0
            var atr14 = 0.0; var atrN = 0
            var up50 = 0; var upN = 0
            val m = win250.size
            for (i in 0 until m) {
                val b = win250[i]
                if (b.high > maxH250) maxH250 = b.high
                if (b.low < minL250) minL250 = b.low
                if (i >= m - 20) sumV20 += b.volume
                if (i >= m - 5) sumV5 += b.volume
                val prevClose = if (i > 0) win250[i - 1].close else 0.0
                if (prevClose > 0.0) {
                    val r = b.close / prevClose - 1.0
                    if (i >= m - 20) { sumR20 += r; sumR20sq += r * r }
                    if (i >= m - 60) { sumR60 += r; sumR60sq += r * r }
                    if (i >= m - 50) { upN++; if (b.close > prevClose) up50++ }
                }
                if (i >= m - 60) {
                    if (b.close > maxC60) maxC60 = b.close
                    if (maxC60 > 0.0) {
                        val dd = (1.0 - b.close / maxC60) * 100.0
                        if (dd > mdd60) mdd60 = dd
                    }
                }
                if (i >= m - 14) { atr14 += (b.high - b.low); atrN++ }
            }
            if (atrN < 10) atrN = 0    // ATR 要有足够样本

            // RET20 / RET60：多周期动量（与 FIVE_RET 同口径 ×100）
            vals[Col.RET20] = if (n >= 21 && qfq[n - 21].close > 0.0) {
                (close / qfq[n - 21].close - 1.0) * 100.0
            } else null
            vals[Col.RET60] = if (n >= 61 && qfq[n - 61].close > 0.0) {
                (close / qfq[n - 61].close - 1.0) * 100.0
            } else null

            // MOM_120_20：跳过最近 20 日的 120 日动量（长线要"中期趋势"，不要近端反转）
            //   = (20 日前的收盘 / 120 日前的收盘 - 1) × 100
            vals[Col.MOM_120_20] = if (n >= 121 && qfq[n - 121].close > 0.0 && qfq[n - 21].close > 0.0) {
                (qfq[n - 21].close / qfq[n - 121].close - 1.0) * 100.0
            } else null

            // VOL_60：60 日收益率标准差。**样本标准差**的分母用 n（日频收益率，不做年化）
            vals[Col.VOL_60] = if (m >= 60 && sumR60sq > 0.0) {
                val mean = sumR60 / 60.0
                val v = sumR60sq / 60.0 - mean * mean
                if (v <= 0.0) null else Math.sqrt(v) * 100.0
            } else null

            vals[Col.MDD_60] = if (m >= 60 && maxC60 > 0.0) mdd60 else null

            // ⚠ 口径闸（2026-12-04，探针 H2 抓出来的真缺陷）：
            // `DIST_HIGH_250` 与 `POS_IN_RANGE_250` 的**名字就是口径**。历史不足 250 根时，
            // `win250` 会退化成"有多少算多少"，此时算出来的其实是「距 25 日高」「25 日区间位置」，
            // 却仍按 250 日的语义去和其它票排序 —— 那是最难查的一类错：数字看着正常、
            // 只是不同票的口径不一样。所以不足 200 根（留 20% 容差给停牌/新股）一律 null，

            val enoughFor250 = m >= 200
            vals[Col.DIST_HIGH_250] = if (enoughFor250 && maxH250 > 0.0) (close / maxH250 - 1.0) * 100.0 else null

            vals[Col.POS_IN_RANGE_250] = if (enoughFor250 && maxH250 > minL250) {
                (close - minL250) / (maxH250 - minL250) * 100.0
            } else null

            vals[Col.ATR_PCT] = if (atrN > 0 && close > 0.0) (atr14 / atrN) / close * 100.0 else null

            vals[Col.UP_DAYS_50] = if (upN >= 40) up50.toDouble() / upN * 100.0 else null

            vals[Col.VOL_TREND] = if (m >= 20 && sumV20 > 0.0) {
                (sumV5 / 5.0) / (sumV20 / 20.0)
            } else null
        }

        // v6 的 8 列：**与 GPU 路径共用 extrasOf**（同一份实现，抽样复核因此不会误判）。
        // 2026-12-14 修正：传 `win250` 而不是整条 `qfq` —— 其余 21 列都用 win250（起点 max(1,n-250)，
        // 永远跳掉 bar[0]），EMA/KDJ 是递推量、**种子差一根就是另一个数**；v6 若用整条序列，
        // 与内核（只能拿到 250 窗口）就不是同一个种子，对拍会差 1e-2（实测 macdDif 1.599e-2）。
        // 窗口必须与上面的 `win250` 同起点（那是 run {} 里的局部变量，这里按同一表达式重建一次，
        // 只取引用不复制数据：subList 是视图）。
        vals.putAll(extrasOf(qfq.subList(maxOf(1, n - 250), n)))

        // REL_STRENGTH_60：60 日相对强度 = 自己的 RET60 减去市场基准。
        // **基准取全样本中位数**而不是指数字段：本库在建矩阵时手里只有这批票的日线，
        // 没有指数序列；用中位数当代理是诚实的选择（写进 missing 说明里，
        // 界面会显示"相对强度以全样本中位数为基准"）。由 computeRows 批量算完后回填，
        // 所以这里先留 null（见 resolveRelativeStrength）。
        vals[Col.REL_STRENGTH_60] = null

        return Row.of(secid, vals)
    }

    /**
     * 5 日平均换手率（%）：最近 5 个交易日的 `成交量(股) / 流通股本(股) × 100` 的均值。
     *
     * - 成交量单位按 [Bar.volumeUnit] 换算：HANDS → 股（×100），SHARES 原值；
     *   与 `Units.turnoverPct` 同口径。
     * - `floatShare` 缺失/≤0、K 线不足 5 根、量非有限/负 → null（缺就是不参与，不是 0）。
     */
    internal fun turnover5Of(bars: List<Bar>, floatShare: Long?): Double? {
        if (floatShare == null || floatShare <= 0L) return null
        val n = bars.size
        if (n < 5) return null
        val fs = floatShare.toDouble()
        var sum = 0.0
        for (i in n - 5 until n) {
            val b = bars[i]
            val v = b.volume
            if (!v.isFinite() || v < 0.0) return null
            val shares = when (b.volumeUnit) {
                VolumeUnit.HANDS -> v * 100.0
                VolumeUnit.SHARES -> v
            }
            sum += shares / fs * 100.0
        }
        val avg = sum / 5.0
        return if (avg.isFinite()) avg else null
    }

    /** 每列非空计数（Rows → Col → n）。 */
    internal fun countNonNull(rows: List<Row>): Map<Col, Int> {
        val out = LinkedHashMap<Col, Int>(Col.ALL.size)
        for (c in Col.ALL) out[c] = rows.count { it[c] != null }
        return out
    }

    /**
     * 批量回填 60 日相对强度：自己的 `RET60` 减去**全样本中位数**（代理市场基准）。
     *
     * 为什么不拿指数：建矩阵时手里只有这批票的日线，指数序列要走网络才有。
     * 用中位数当代理是**诚实的选择**，代价是它变成"相对这批票的中位表现"，
     * 所以 `Col.REL_STRENGTH_60` 的 label 与界面提示都必须说清基准是什么。
     *
     * `Row.values` 是定长 DoubleArray（内部仍按不可变使用），所以这里是
     * **返回新列表**而不是就地改。
     */
    private fun withRelativeStrength(rows: List<Row>): List<Row> {
        val ret60 = rows.mapNotNull { it[Col.RET60] }.sorted()
        if (ret60.size < 5) return rows
        val median = if (ret60.size % 2 == 1) ret60[ret60.size / 2]
        else (ret60[ret60.size / 2 - 1] + ret60[ret60.size / 2]) / 2.0
        return rows.map { r ->
            val v = r[Col.RET60]
            if (v == null) r else {
                val copy = r.values.copyOf()
                copy[Col.REL_STRENGTH_60.ordinal] = v - median
                Row(r.secid, copy)
            }
        }
    }



    // ------------------------------------------------------------------ 落盘

    private fun write(db: LocalDb, dir: File, asOfDay: Int, rows: List<Row>, requestedN: Int = rows.size): Int {
        val cols = Col.ALL.size
        val n = rows.size
        val codesBytes = n * 7
        val countsBytes = Col.ALL.size * 4
        val total = 28 + codesBytes + cols * n * 4 + countsBytes
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.put('O'.code.toByte()); buf.put('S'.code.toByte()); buf.put('D'.code.toByte()); buf.put('M'.code.toByte())
        buf.putShort(VERSION.toShort())
        buf.putShort(cols.toShort())
        buf.putInt(n)
        buf.putInt(requestedN)
        buf.putShort(asOfDay.toShort())
        buf.putShort(FLAG_COUNTS.toShort()) // flags: bit0 = 尾区带每列 nonNull 计数
        buf.putInt((System.currentTimeMillis() / 1000L).toInt())
        buf.putInt(0) // crc 占位，最后回填
        for (r in rows) {
            val secid = r.secid
            val code = secid.substringAfter('.')
            val market = secid.substringBefore('.').toIntOrNull() ?: 0
            for (i in 0 until 6) buf.put(if (i < code.length) code[i].code.toByte() else 0)
            buf.put(market.toByte())
        }
        // 列存：先写满一列再写下一列（同一列的数在磁盘上连续，未来分段读只读需要的列）
        for (c in Col.ALL) {
            for (r in rows) {
                val v = r[c]
                buf.putFloat(if (v == null || !v.isFinite()) Float.NaN else v.toFloat())
            }
        }
        // 计数区：每列非空数（u32，按 Col.ALL 顺序）
        val counts = countNonNull(rows)
        for (c in Col.ALL) buf.putInt(counts[c] ?: 0)
        val bytes = buf.array()
        // crc 覆盖**数据区**（24 字节头之后）：头里只有魔数/版本/列数/行数/水位，另有逐项显式自检，
        // 把 crc 字段本身排除在外是必须的——否则写进 crc 之后校验值就变了（第一版就踩了这个：
        // 文件写得出来、读回永远 null、零报错）。
        val crc = LocalDbFormat.crc32(bytes, 28, bytes.size - 28)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(24, crc)
        val target = File(File(dir, SUB), FILE_NAME)
        LocalDbIndex.atomicWrite(target, bytes)
        return bytes.size
    }

    /** 读盘并装缓存；返回 `asOfDay`（0 = 文件不存在）。 */
    private fun ensureLoaded(db: LocalDb): Snapshot? {
        val localDir = db.dir ?: return null
        val file = derivedFile(localDir)
        val path = file.absolutePath
        // 文件不存在 = "还没算过"：**清掉内存副本**再返回 null。
        // 不清的话，清库之后 readMatrix/scan 还会用旧快照答 Ok（perf 审计 P0 的最后一环）。
        if (!file.isFile) {
            if (snap?.dir == localDir.absolutePath) snap = null
            return null
        }
        val lastMod = file.lastModified()
        val cur = snap
        // 同一目录 + 同一 mtime → 直接复用（换目录会因 dir 不等而重读，不会串库）
        if (cur != null && cur.dir == localDir.absolutePath && cur.lastMod == lastMod) return cur
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        val rows = decode(bytes) ?: return null
        install(localDir, lastMod, rows.asOfDay, rows.rows, rows.cols, rows.colNonNull)
        return snap
    }
    private fun derivedFile(localDir: File): File = File(File(localDir, SUB), FILE_NAME)

    private class Decoded(
        val asOfDay: Int,
        val rows: List<Row>,
        val cols: Int,
        val colNonNull: Map<Col, Int>,
    )

    /**
     * 解析整份矩阵文件；任何自检不符都返回 null（调用方据此报"文件不可用"，而不是"没算过"）。
     *
     * 自检顺序：长度 → 魔数 → 版本（==当前）→ 列数（==Col.ALL.size）→ 尺寸公式 → crc。
     */
    private fun decode(bytes: ByteArray): Decoded? {
        if (bytes.size < 28) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (bytes[0] != 'O'.code.toByte() || bytes[1] != 'S'.code.toByte() ||
            bytes[2] != 'D'.code.toByte() || bytes[3] != 'M'.code.toByte()
        ) return null
        val version = bb.getShort(4).toInt() and 0xFFFF
        if (version != VERSION) return null // v6 起严格同版本：旧 v5 一律重建
        val cols = bb.getShort(6).toInt() and 0xFFFF
        if (cols != Col.ALL.size) return null // 列数必须与当前 Col.ALL 一致
        val n = bb.getInt(8)
        val requestedN = bb.getInt(12)
        val asOfDay = bb.getShort(16).toInt() and 0xFFFF
        val flags = bb.getShort(18).toInt() and 0xFFFF
        val crc = bb.getInt(24)
        val countsBytes = if ((flags and FLAG_COUNTS) != 0) Col.ALL.size * 4 else 0
        if (n < 0 || requestedN < n || bytes.size != 28 + n * 7 + cols * n * 4 + countsBytes) return null
        if (LocalDbFormat.crc32(bytes, 28, bytes.size - 28) != crc) return null

        val codes = arrayOfNulls<Pair<String, Int>>(n)
        var p = 28
        for (i in 0 until n) {
            val sb = StringBuilder(6)
            for (j in 0 until 6) {
                val b = bytes[p + j].toInt() and 0xFF
                if (b != 0) sb.append(b.toChar())
            }
            codes[i] = sb.toString() to (bytes[p + 6].toInt() and 0xFF)
            p += 7
        }
        val colVals = Array(cols) { FloatArray(n) }
        for (ci in 0 until cols) {
            for (i in 0 until n) {
                colVals[ci][i] = bb.getFloat(p)
                p += 4
            }
        }
        val counts = LinkedHashMap<Col, Int>(Col.ALL.size)
        if ((flags and FLAG_COUNTS) != 0) {
            for (c in Col.ALL) counts[c] = bb.getInt(p).also { p += 4 }
        }
        val rows = ArrayList<Row>(n)
        for (i in 0 until n) {
            val (code, market) = codes[i]!!
            val arr = DoubleArray(cols)
            for (ci in 0 until cols) {
                // v6 起只接受同版本同列数（decode 已校验 cols == Col.ALL.size），不再补 null。
                val f = colVals[ci][i]
                arr[ci] = if (f.isNaN()) Double.NaN else f.toDouble()
            }
            rows.add(Row("$market.$code", arr))
        }
        return Decoded(asOfDay, rows, cols, counts)
    }


    /** 安装一份新快照（唯一的写入口；只替换引用，读方永远看到完整对象）。 */
    private fun install(
        localDir: File,
        lastMod: Long,
        asOfDay: Int,
        rows: List<Row>,
        colsWritten: Int = Col.ALL.size,
        colNonNull: Map<Col, Int> = emptyMap(),
    ) {
        val keep = if (rows.size > CACHE_MAX) rows.subList(0, CACHE_MAX) else rows
        val map = LinkedHashMap<String, Row>(keep.size * 2)
        val list = ArrayList<Pair<String, Row>>(keep.size)
        for (r in keep) { map[r.secid] = r; list.add(r.secid to r) }
        snap = Snapshot(localDir.absolutePath, lastMod, asOfDay, map, list, colsWritten, colNonNull)
    }

    /**
     * 「为什么没有矩阵」要说清楚是**没算过**还是**文件坏了**：
     * 前者是正常首次状态（UI 提示"去建库/去算矩阵"），后者是故障（要提示"矩阵文件损坏，重算一次"）。
     * `null` 返回值只表示"没有可用矩阵"，具体原因走 [problemOf]。
     */
    private fun problemOf(db: LocalDb): String {
        val localDir = db.dir ?: return "本地库未启用（没有可写目录）"
        val f = derivedFile(localDir)
        if (!f.isFile) return "还没有算过派生矩阵（先调 buildMatrix）"
        // 旧版本/列数不符要说准：v5 文件读方会直接拒绝（version != VERSION），
        // 这里把文件头里的实际版本/列数读出来写进 problem，供 UI 显示「需要重建」。
        val hdr = runCatching {
            val bytes = java.io.RandomAccessFile(f, "r").use { raf ->
                if (raf.length() < 8) ByteArray(0) else ByteArray(8).also { raf.readFully(it) }
            }
            if (bytes.size < 8) null else {
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                Triple(bb.getShort(4).toInt() and 0xFFFF, bb.getShort(6).toInt() and 0xFFFF, true)
            }
        }.getOrNull()
        if (hdr != null && (hdr.first != VERSION || hdr.second != Col.ALL.size)) {
            if (hdr.first != VERSION) {
                return "派生矩阵是旧版本 v${hdr.first}（${hdr.second}列）需重建（当前 v$VERSION，${Col.ALL.size} 列）"
            }
            return "派生矩阵列数不符（${hdr.second}/${Col.ALL.size} 列），需要重建"
        }
        return "派生矩阵文件不可用（损坏或版本不支持）：${f.absolutePath}"
    }


    /**
     * 就绪度（给量化页与探针用）：**一处的真相**，不要把 codes/cols 在界面上另算一遍。
     *
     * `ready` 的判据是"能扫且有列"，不是"文件存在"：老版本矩阵（列数不足）能加载但新列全 null，
     * 那种状态对量化来说等于没就绪（2026-12-04 就吃过这个静默失效）。
     */
    data class Ready(val codes: Int, val cols: Int, val needed: Int, val problem: String?) {
        val ready: Boolean get() = problem == null && codes > 0

        fun line(): String = if (ready) {
            "派生量引擎就绪：$codes 只 / $cols 列（需要 $needed 列）"
        } else {
            "派生量引擎未就绪：" + (problem ?: "矩阵里没有可用的行") + "（$cols/$needed 列）"
        }
    }

    fun readiness(db: LocalDb): Ready {
        val loaded = ensureLoaded(db)
        return Ready(
            codes = loaded?.list?.size ?: 0,
            cols = loaded?.colsWritten ?: 0,
            needed = Col.ALL.size,
            problem = problem(db),
        )
    }

    fun problem(db: LocalDb): String? {
        val loaded = ensureLoaded(db) ?: return problemOf(db)
        if (loaded.colsWritten < Col.ALL.size) {
            return "派生矩阵是旧版本 v$VERSION（${loaded.colsWritten}/${Col.ALL.size} 列）需重建"
        }
        return null
    }

    /** 每列非空计数（当前落盘矩阵；未就绪/旧版/无尾区时返回空表）。UI 可展示「n/29」。 */
    fun nonNullCounts(db: LocalDb): Map<Col, Int> {
        val loaded = ensureLoaded(db) ?: return emptyMap()
        if (loaded.colsWritten != Col.ALL.size) return emptyMap()
        return loaded.colNonNull
    }

    /** 测试/清缓存用（清库后必须调用，否则内存副本会让 scan 继续答 Ok）。 */
    fun clearCache() {
        snap = null
    }

    fun cachedRows(): Int = snap?.list?.size ?: 0
}
