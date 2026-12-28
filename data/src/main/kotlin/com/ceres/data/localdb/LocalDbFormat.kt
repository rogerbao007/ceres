package com.ceres.data.localdb

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32


object LocalDbFormat {

    /** 文件魔法 `OSLD`（Ceres Local Db）。认不出就当坏文件，不做任何猜测。 */
    const val PACK_MAGIC = 0x4F534C44

    /** 索引魔法 `OSIX`。 */
    const val INDEX_MAGIC = 0x4F534958

    /**
     * 当前格式版本。
     * **只增不改**：加字段就升版本。索引条目在 v2 里多了 `decimal`（1B），
     * 位置/长度全部变化，所以读侧要求 `version == VERSION` 而不是 `<=`——
     * 按旧布局硬解会解出**看起来像价格**的垃圾（比"读不出来"危险得多）。
     */
    const val VERSION = 2

    /** pack 头长度，见 [writeHeader] / [readHeader] 的字段表。 */
    const val HEADER_BYTES = 28

    /** 单根 K 线的字节数。 */
    const val RECORD_BYTES = 26

    /** 索引条目长度：code6 + packNo2 + offset4 + barCount2 + firstDay2 + lastDay2 + crc4。 */
    /** 索引条目 v2：code6 + packNo2 + offset4 + barCount2 + firstDay2 + lastDay2 + decimal1 + crc4 = 23。 */
    const val INDEX_ENTRY_BYTES = 23

    /** 索引头：magic4 + version1 + kind1 + market1 + entries4 + builtAt4 + crc4 = 19 → 对齐到 20。 */
    const val INDEX_HEADER_BYTES = 20

    /** 日序号基准：`dateDay = LocalDate - 2000-01-01`（u16 可表示到 2179 年）。 */
    /** 库内日期原点：2000-01-01 相对 1970-01-01 的天数（定死，永久兼容已写出的文件）。 */
    private const val EPOCH_DAY = 10957

    /** 数据集类别（写进包头，读时用于自检"这个包是不是我想要的类型"）。 */
    const val KIND_BARS = 1
    const val KIND_INDEX_BARS = 4
    const val KIND_ETF_BARS = 5
    const val KIND_BOND_BARS = 6

    /** 复权口径，与 `TdxPeriod.ADJUST_*` 对齐（0 不 / 1 前 / 2 后）。 */
    const val ADJUST_NONE = 0
    const val ADJUST_QFQ = 1
    const val ADJUST_HFQ = 2

    /** flags 位图。 */
    const val FLAG_HAS_AMOUNT = 1
    const val FLAG_INDEX_BREADTH = 2

    /**
     * 第 3 位：盘上是**原始价**（未复权），读时必须用 `localdb/factors/adj-<market>.bin` 折算。
     *
     * 老 pack 没有这一位 = "存的是源站按包头的 `adjust` 给的复权价"。两种语义的价格
     * 看起来都是正常价格，混用不会崩、只会让 MA 与涨跌幅 quietly 错掉，所以**必须显式标**、
     * 绝不靠"猜这只票该不该折算"。
     */
    const val FLAG_ADJ_RAW = 4

    /**
     * `Bar.date` 是 `"yyyy-MM-dd"`（日线）或 `"yyyy-MM-dd HH:mm"`（分钟线）；
     * 库只存日线，取前 10 个字符解析即可。解析不了返回 -1（调用方据此跳过这根，而不是猜 0）。
     */
    /**
     * `day → "yyyy-MM-dd"` 的小缓存。
     *
     * 为什么值得缓存：一次读库要还原几百到几千个日期，而**全市场共用同一批交易日序号**
     * （A 股 5 年 ≈ 1200 个），缓存命中率接近 100%，把每次读的 String 分配与格式化都省掉。
     * 用 ConcurrentHashMap 是因为读库可能在不同 IO 线程并发发生；上限 8192 防止异常输入撑爆内存。
     */
    private val DATE_CACHE = java.util.concurrent.ConcurrentHashMap<Int, String>()

    fun dayOf(date: String): Int {
        if (date.length < 10 || date[4] != '-' || date[7] != '-') return -1
        return try {
            val y = date.substring(0, 4).toInt()
            val m = date.substring(5, 7).toInt()
            val d = date.substring(8, 10).toInt()
            if (y !in 1900..2200 || m !in 1..12 || d !in 1..31) return -1
            val day = daysFromCivil(y, m, d) - EPOCH_DAY
            if (date.startsWith(dateOf(day))) day else -1
        } catch (t: Throwable) {
            -1
        }
    }

    /** 日序号还原成 `"yyyy-MM-dd"`，越界就给空串（宁可不显示，也不显示错日期）。 */
    fun dateOf(day: Int): String {
        if (day < -100_000 || day > 100_000) return ""
        DATE_CACHE[day]?.let { return it }
        // 整数版 civil_from_days 的输入是"以 0000-03-01 为原点"的天数，所以先换成
        // 相对 1970-01-01 的天数，再加 719468。漏掉这个 719468 会整体偏 1970 年
        // （实测表现：1600 根日期全不一致，但价格/量全对——很容易误判成解析错位）。
        val z = day + EPOCH_DAY + 719468
        // 手写格式化，不走 java.time：
        // 读 1600 根 K 线 = 1600 次 dateOf，用 LocalDate.plusDays()+toString() 实测 p50 2.7ms；
        // 换成整数运算后同条件是几十微秒。日期在**每次读**的热路径上，值得这一份手写。
        val era = (if (z >= 0) z else z - 146096) / 146097
        val doe = z - era * 146097                                   // [0, 146096]
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365 // [0, 399]
        val y = yoe + era * 400
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)             // [0, 365]
        val mp = (5 * doy + 2) / 153                                  // [0, 11]
        val d = doy - (153 * mp + 2) / 5 + 1                          // [1, 31]
        val m = if (mp < 10) mp + 3 else mp - 9                       // [1, 12]
        val year = if (m <= 2) y + 1 else y
        if (year < 1900 || year > 2200) return ""
        val sb = StringBuilder(10)
        sb.append(year)
        sb.append('-')
        if (m < 10) sb.append('0')
        sb.append(m)
        sb.append('-')
        if (d < 10) sb.append('0')
        sb.append(d)
        val text = sb.toString()
        if (DATE_CACHE.size < 8192) DATE_CACHE[day] = text
        return text
    }

    /**
     * 公历 → 相对 1970-01-01 的天数（Howard Hinnant 的 days_from_civil）。
     *
     * 为什么不用 `LocalDate.toEpochDay()`：那会为每次调用分配对象，而它在写库（每根一次）
     * 和读库（每根一次）两条热路径上。数学等价、无分配、无时区依赖（纯公历）。
     */
    private fun daysFromCivil(year: Int, month: Int, day: Int): Int {
        val y = if (month <= 2) year - 1 else year
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400                                       // [0, 399]
        val mp = if (month > 2) month - 3 else month + 9              // [0, 11]
        val doy = (153 * mp + 2) / 5 + day - 1                        // [0, 365]
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy               // [0, 146096]
        return era * 146097 + doe - 719468
    }

    fun crc32(bytes: ByteArray, offset: Int, length: Int): Int {
        val c = CRC32()
        c.update(bytes, offset, length)
        return c.value.toInt()
    }


    fun priceRaw(price: Double, decimal: Int): Int {
        var mul = 1.0
        repeat(decimal.coerceIn(0, 6)) { mul *= 10.0 }
        return Math.round(price * mul).toInt()
    }

    /** 定长整数 → 价格。decimal 必须与写入时一致（存在每条记录的子头里）。 */
    fun priceOf(raw: Int, decimal: Int): Double {
        var mul = 1.0
        repeat(decimal.coerceIn(0, 6)) { mul *= 10.0 }
        return raw / mul
    }

    /** 元 → 万元（u32，精度 1 万元；A 股单票单日成交额远小于 4.29 万亿元上限）。 */
    fun amountWan(amount: Double): Int = Math.round(amount / 10_000.0).toInt()

    fun amountOf(wan: Int): Double = wan.toDouble() * 10_000.0

    /** 写包头。`payloadBytes` 与 `crc` 都必须与实际 payload 一致，读侧就靠这两个自证。 */
    fun writeHeader(
        dst: ByteBuffer,
        kind: Int,
        market: Int,
        adjust: Int,
        flags: Int,
        recordCount: Int,
        payloadBytes: Int,
        crc: Int,
        builtAt: Int,
    ) {
        dst.order(ByteOrder.LITTLE_ENDIAN)
        dst.putInt(PACK_MAGIC)
        dst.put(VERSION.toByte())
        dst.put(kind.toByte())
        dst.put(adjust.toByte())
        dst.put(flags.toByte())
        dst.putInt(recordCount)
        dst.putInt(payloadBytes)
        dst.putInt(crc)
        dst.putInt(builtAt)
        dst.putInt(market) // 24..27 预留：market 放这里，省一个字段给未来
    }

    /** 包头解析结果。 */
    class Header(
        val version: Int,
        val kind: Int,
        val adjust: Int,
        val flags: Int,
        val recordCount: Int,
        val payloadBytes: Int,
        val crc: Int,
        val builtAt: Int,
        val market: Int,
    )

    /**
     * 读包头并做**长度自检**：`payloadBytes` 与实际文件长度必须对得上。
     * 对不上说明写到一半断电或文件被截断——这种文件一个字节都不能信。
     */
    fun readHeader(src: ByteBuffer, fileLength: Long): Header {
        src.order(ByteOrder.LITTLE_ENDIAN)
        val magic = src.int
        if (magic != PACK_MAGIC) throw CorruptFileException("magic=0x%08X 不是 OSLD".format(magic))
        val version = src.get().toInt() and 0xFF
        if (version > VERSION) throw CorruptFileException("version=$version 高于本端 $VERSION")
        val kind = src.get().toInt() and 0xFF
        val adjust = src.get().toInt() and 0xFF
        val flags = src.get().toInt() and 0xFF
        val recordCount = src.int
        val payloadBytes = src.int
        val crc = src.int
        val builtAt = src.int
        val market = src.int
        val expect = HEADER_BYTES + payloadBytes.toLong()
        if (fileLength != expect) {
            throw CorruptFileException("长度不符：文件 $fileLength 字节，头里写 ${HEADER_BYTES + payloadBytes}")
        }
        return Header(version, kind, adjust, flags, recordCount, payloadBytes, crc, builtAt, market)
    }
}

/** 坏文件异常：**只用于"这个文件不可用"**，调用方捕获后把文件挪走并回退网络，不是流程控制的常规分支。 */
class CorruptFileException(val reason: String) : Exception(reason)
