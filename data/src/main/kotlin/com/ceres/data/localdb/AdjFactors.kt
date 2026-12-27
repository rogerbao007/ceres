package com.ceres.data.localdb

import com.ceres.data.diag.RuntimeLog
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption


object AdjFactors {

    /** 文件魔法 `OSAF`（Ceres Adj Factor）。 */
    const val MAGIC = 0x4F534146

    /** 格式版本。**只增不改**：加字段升版本，读侧要求 `version == VERSION`。 */
    const val VERSION = 2

    /** 头：magic4 + version1 + market1 + 保留2 + rows4 + savedAt4 + crc4 = 20。 */
    const val HEADER_BYTES = 20

    /** 行：code6 + day2 + k8 + b8 = 24。 */
    const val ROW_BYTES = 24

    /**
     * 拟合容差：重算的前复权价与 TDX `adjust=1` 的最大允许偏差（元）。
     * 超过就说明这只票的复权不是"逐事件仿射"能表达的（比如期间有配股/缩股），
     * 标记 `factorFit=failed` 并退化成"重叠比价"启发式 —— 绝不带着错因子出图。
     */
    const val FIT_TOLERANCE = 0.005

    /** 一个除权事件：从 `day` 当日起，**早于它**的价格按 `k × raw + b` 折算。 */
    class Event(val day: Int, val k: Double, val b: Double)

    /**
     * 一只票的因子序列（按 `day` 升序）。
     *
     * [applyAt] 是读路径的热函数：一次读库要对几百~几千根各调一次，
     * 事件数是个位数，所以直接顺序复合，不建中间对象、不分配数组。
     */
    class Series(val events: List<Event>) {

        /** 最后一行日期（-1 = 空）。 */
        val lastDay: Int get() = events.lastOrNull()?.day ?: -1

        /**
         * 把原始价折算成"前复权到最新"的价格。
         *
         * 规则：只有**严格晚于** `day` 的事件作用在它身上，且按时间顺序复合：
         * `p1 = k1·p + b1`，`p2 = k2·p1 + b2` …
         *
         * 为什么包含该日自身的事件要排除：实测 `600519` 在除权日 `2026-06-26` 当天
         * `qfq == raw`（差 0.00），该日的分红只作用于**更早**的 bar。若把当日事件也算进去，
         * 除权那根会出现 27 元的假跳空。
         */
        fun applyAt(day: Int, raw: Double): Double {
            if (events.isEmpty()) return raw
            var p = raw
            for (e in events) if (e.day > day) p = e.k * p + e.b
            return p
        }

        /** 该日之后是否还有事件（`BarsFreshness` 判"因子要不要更新"用）。 */
        fun hasEventAfter(day: Int): Boolean = lastDay > day

        /**
         * 复合系数：`applyAt` 的等价 (K, B)，用于"整段批量折算"时省掉每根一次循环。
         * `K` 只由各事件的 `k` 决定，`B` 是常数项累加。
         */
        fun composeAfter(day: Int): DoubleArray {
            var k = 1.0
            var b = 0.0
            for (e in events) if (e.day > day) { k *= e.k; b = e.k * b + e.b }
            return doubleArrayOf(k, b)
        }
    }

    /** 一张表 = 一个市场（沪深北各一个文件，避免一个文件锁住所有写入）。 */
    class Table(val market: Int, val series: HashMap<String, Series> = HashMap()) {

        /**
         * 这张表**已同步到哪一天**（日序号，-1 = 不知道）。
         *
         * 为什么需要它：因子表里"最后一个事件日"天然比今天早（下一次除权可能在明年），
         * 拿事件日跟"最新交易日"比会永远判"落后"，于是每次都白跑一次补因子。
         * 真正该比的是"我们上次对齐到哪根 K 线"，所以单独记一个同步水位，
         * 落在头部原本保留的 2 字节槽位里（不占额外空间、不动版本号）。
         */
        var syncedThrough: Int = -1

        fun of(code: String): Series? = series[code]

        fun put(code: String, events: List<Event>) {
            series[code] = Series(events.sortedBy { it.day })
        }

        /** 插入/更新一个事件（同一天重复写会覆盖 —— 重复同步是幂等的）。 */
        fun upsert(code: String, day: Int, k: Double, b: Double) {
            val old = series[code]?.events.orEmpty().filter { it.day != day }
            series[code] = Series((old + Event(day, k, b)).sortedBy { it.day })
        }

        /**
     * **这只票**的因子可信到哪天（= 它的事件日最大值，含"已检查过"的哑事件）。
     *
     * 为什么不用市场级 `syncedThrough`：那是"任一票检查过就往前推"，一只从没检查过的票
     * 会显得很新。判定必须逐票（2026-11-27 perf 审计结论）。
     * 没有该票的行返回 -1（= 从未检查）→ 应该去拉因子。
     */
    fun lastCheckedDay(code: String): Int {
        val ev = series[code]?.events ?: return -1
        var max = -1
        for (e in ev) if (e.day > max) max = e.day
        return max
    }

    fun rowCount(): Int = series.values.sumOf { it.events.size }

        fun byteSize(): Int = HEADER_BYTES + rowCount() * ROW_BYTES

        /**
         * 表级自检：`k` 必须 > 0 且 ≤ 1（送股让价格变低；`k > 1` 只可能来自缩股，我们没见过，
         * 见到就当写入端算错了）。
         */
        fun firstInvalid(): String? = series.entries.firstOrNull { (_, s) ->
            s.events.any { it.k <= 0.0 || it.k > 1.0 + 1e-9 || !it.k.isFinite() || !it.b.isFinite() }
        }?.key
    }

    /** 文件名：`factors/adj-<market>.bin`。 */
    fun fileName(market: Int): String = "adj-$market.bin"

    /**
     * 读表。文件不存在/魔法不符/版本不符/长度不符/crc 不符 → null（当"没有"）。
     * **绝不抛**：本地库的坏文件不该让页面崩，调用方拿 null 就退化成"没有因子"的老路径。
     */
    fun load(file: File?): Table? {
        if (file == null || !file.isFile) return null
        return try {
            val bytes = file.readBytes()
            if (bytes.size < HEADER_BYTES) return null
            val head = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (head.int != MAGIC) return null
            val version = head.get().toInt() and 0xFF
            if (version != VERSION) return null
            val market = head.get().toInt() and 0xFF
            // 原来保留的 2 字节现在是"已同步到哪天"（u16 日序号，0xFFFF = 不知道）
            val syncRaw = head.short.toInt() and 0xFFFF
            val syncedThrough = if (syncRaw == 0xFFFF) -1 else syncRaw
            val rows = head.int
            val savedAt = head.int
            val crc = head.int
            if (rows < 0 || bytes.size != HEADER_BYTES + rows * ROW_BYTES) return null
            val calc = LocalDbFormat.crc32(bytes, 0, HEADER_BYTES - 4) xor
                LocalDbFormat.crc32(bytes, HEADER_BYTES, rows * ROW_BYTES)
            if (calc != crc) return null
            val table = Table(market)
            table.syncedThrough = syncedThrough
            var pos = HEADER_BYTES
            while (pos < bytes.size) {
                val code = String(bytes, pos, 6, Charsets.US_ASCII)
                val day = (bytes[pos + 6].toInt() and 0xFF) or ((bytes[pos + 7].toInt() and 0xFF) shl 8)
                val k = ByteBuffer.wrap(bytes, pos + 8, 8).order(ByteOrder.LITTLE_ENDIAN).double
                val b = ByteBuffer.wrap(bytes, pos + 16, 8).order(ByteOrder.LITTLE_ENDIAN).double
                table.upsert(code, day, k, b)
                pos += ROW_BYTES
            }
            if (RuntimeLog.enabled) {
                RuntimeLog.event(
                    RuntimeLog.Kind.LOCAL, "localdb.factors.load",
                    "market=$market rows=$rows bytes=${bytes.size} savedAt=$savedAt",
                    ms = 0, bytes = bytes.size, ok = true,
                )
            }
            table
        } catch (t: Throwable) {
            if (RuntimeLog.enabled) RuntimeLog.warn("LOCALDB", "读因子表 ${file.name} 失败：${t.message}")
            null
        }
    }

    /** 写表（tmp + fsync + 原子替换，与 pack 同一套：断电最坏是旧表，不会是半张表）。 */
    fun save(file: File, table: Table): Boolean {
        return try {
            val rows = table.rowCount()
            val bytes = ByteArray(HEADER_BYTES + rows * ROW_BYTES)
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(MAGIC)
            buf.put(VERSION.toByte())
            buf.put(table.market.toByte())
            buf.putShort((if (table.syncedThrough < 0) 0xFFFF else table.syncedThrough).toShort())
            buf.putInt(rows)
            buf.putInt((System.currentTimeMillis() / 1000).toInt())
            buf.putInt(0) // crc 占位，写完回填
            // 行按 code 升序、票内按 day 升序：读侧顺序扫描就能分组，不需要额外索引
            for (code in table.series.keys.sorted()) {
                val s = table.series[code] ?: continue
                val c6 = LocalDbIndex.ascii6(code)
                for (e in s.events) {
                    System.arraycopy(c6, 0, bytes, buf.position(), 6)
                    buf.position(buf.position() + 6)
                    buf.putShort(e.day.toShort())
                    buf.putDouble(e.k)
                    buf.putDouble(e.b)
                }
            }
            val crc = LocalDbFormat.crc32(bytes, 0, HEADER_BYTES - 4) xor
                LocalDbFormat.crc32(bytes, HEADER_BYTES, rows * ROW_BYTES)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(HEADER_BYTES - 4, crc)
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            java.io.RandomAccessFile(tmp, "rw").use { raf ->
                raf.setLength(0)
                raf.write(bytes)
                raf.fd.sync()
            }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (t: Throwable) {
            if (RuntimeLog.enabled) RuntimeLog.warn("LOCALDB", "写因子表 ${file.name} 失败：${t.message}")
            false
        }
    }
}
