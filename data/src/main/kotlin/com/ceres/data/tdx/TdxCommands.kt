package com.ceres.data.tdx

import java.io.ByteArrayOutputStream

/**
 * 命令码表 + 请求体构造。
 *
 * 为什么把"命令码"和"请求体打包"放在一起：一个命令码的意义只体现在它的 body 布局上，
 * 分开放会让"0x052D 到底是哪个周期的字段"这种问题变成两次跳转。
 * 所有常量与布局逐字段对应 AxData 的 `_tdx_wire/_command_codes.py` 与
 * `_tdx_wire/protocol/commands/` 下的各个 .py，改动前先回那儿对一遍。
 * （注意：Kotlin 的块注释是可嵌套的，注释里别写"斜杠加星号"，否则会一直吞到文件末尾。）
 */
internal object TdxCommand {
    const val HEARTBEAT = 0x0004
    const val HANDSHAKE = 0x000D
    const val CAPITAL_CHANGES = 0x000F
    const val FINANCE_INFO = 0x0010
    const val SECURITY_LIST = 0x044D
    const val SECURITY_COUNT = 0x044E
    const val PRICE_LIMITS = 0x0452
    const val INTRADAY_SUBCHART = 0x051B
    const val KLINES = 0x052D
    const val TODAY_INTRADAY = 0x0537
    const val LEGACY_QUOTES = 0x053E
    const val REFRESH_QUOTES = 0x0547
    const val CATEGORY_QUOTES = 0x054B
    const val EXPLICIT_QUOTES = 0x054C
    const val AUCTION_PROCESS = 0x056A
    const val HISTORICAL_INTRADAY = 0x0FB4
    const val TODAY_TRADES = 0x0FC5
    const val HISTORICAL_TRADES = 0x0FC6
    const val RECENT_HISTORICAL_INTRADAY = 0x0FEB
}

/** 市场号：0=深、1=沪、2=北。TDX 全协议都用这套编号，和东财 secid 的 0/1 恰好同值但语义独立。 */
object TdxMarket {
    const val SZ = 0
    const val SH = 1
    const val BJ = 2

    /** 东财风格 secid("1.600519") 或 "sh600519"/"600519" 都归一化成 (market, code)。 */
    fun parse(any: String): TdxOrder? = TdxOrder.parse(any)
}

/** 一次请求里的单个标的：市场号 + 6 位代码。 */
data class TdxOrder(val market: Int, val code: String) {

    /** 行情里"下一条记录从哪开始"就是靠这个 7 字节标记识别的（market 1 字节 + ASCII 代码）。 */
    val marker: ByteArray
        get() = ByteArray(7).also {
            it[0] = market.toByte()
            System.arraycopy(code.toByteArray(Charsets.US_ASCII), 0, it, 1, 6)
        }

    fun writeTo(out: ByteArrayOutputStream) {
        out.write(market)
        out.write(code.toByteArray(Charsets.US_ASCII))
    }

    companion object {
        /**
         * 归一化入口。支持三种写法：
         *   "1.600519" / "0.000001"（东财 secid，项目内部通用）
         *   "sh600519" / "sz000001" / "bj920001"
         *   "600519"（裸代码，按首位猜市场：6/9→沪，0/1/2/3→深，4/8/92→北）
         * 猜市场只在拿不到代码表时使用，命中转债前缀规则时优先按转债处理。
         */
        fun parse(any: String): TdxOrder? {
            val s = any.trim().lowercase()
            if (s.isEmpty()) return null
            if (s.length > 2 && (s.startsWith("sh") || s.startsWith("sz") || s.startsWith("bj")) &&
                s.substring(2).all { it.isDigit() }
            ) {
                val m = when (s.substring(0, 2)) {
                    "sh" -> TdxMarket.SH
                    "sz" -> TdxMarket.SZ
                    else -> TdxMarket.BJ
                }
                return TdxOrder(m, s.substring(2))
            }
            if (s.contains('.')) {
                val parts = s.split('.')
                if (parts.size == 2) {
                    val a = parts[0]
                    val b = parts[1]
                    // 东财是 "1.600519"，也有 "600519.SH" 的写法，两边都容错
                    val (mText, codeText) = if (a.length == 1) a to b else b to a
                    if (codeText.length == 6 && codeText.all { it.isDigit() }) {
                        val m = when (mText) {
                            "1", "sh" -> TdxMarket.SH
                            "0", "sz" -> TdxMarket.SZ
                            "2", "bj" -> TdxMarket.BJ
                            else -> return null
                        }
                        return TdxOrder(m, codeText)
                    }
                }
                return null
            }
            if (s.length == 6 && s.all { it.isDigit() }) return TdxOrder(guessMarket(s), s)
            return null
        }

        /** 裸代码判市场：与 AxData `_code_utils.normalize_code` 同规则，另补转债（沪 110/111/113/118、深 123/127/128）。 */
        fun guessMarket(code: String): Int = when {
            code.startsWith("6") || code.startsWith("900") || code.startsWith("5") -> TdxMarket.SH
            code.startsWith("11") || code.startsWith("13") -> TdxMarket.SH
            code.startsWith("0") || code.startsWith("1") || code.startsWith("2") || code.startsWith("3") -> TdxMarket.SZ
            code.startsWith("8") || code.startsWith("4") || code.startsWith("920") -> TdxMarket.BJ
            else -> TdxMarket.SH
        }
    }
}

/**
 * 周期码：TDX 用 (period, periodParam) 两个 u16 表达周期，不是单一枚举。
 * 日/周/月/分钟都有固定 pair；"N 分钟"用 period=8,"N 日"用 period=9。
 * klt 入参用东财那套（101 日、102 周、103 月、1/5/15/30/60 分钟），方便和现有 HTTP 层对齐。
 */
internal object TdxPeriod {

    const val MIN5 = 0
    const val MIN15 = 1
    const val MIN30 = 2
    const val MIN60 = 3
    const val DAY = 4
    const val WEEK = 5
    const val MONTH = 6
    const val MIN1 = 7
    const val QUARTER = 10
    const val YEAR = 11
    const val N_MINUTE = 8
    const val N_DAY = 9

    /** 复权：0 不复权、1 前复权、2 后复权、3/4 是"定点"版本（锚定日期固定，换机不漂）。 */
    const val ADJUST_NONE = 0
    const val ADJUST_QFQ = 1
    const val ADJUST_HFQ = 2

    /** 东财 klt → (period, param)。未知一律当 101=日线。 */
    fun fromKlt(klt: Int): Pair<Int, Int> = when (klt) {
        1 -> MIN1 to 1
        5 -> MIN5 to 1
        15 -> MIN15 to 1
        30 -> MIN30 to 1
        60 -> MIN60 to 1
        102, 6 -> WEEK to 1
        103, 7 -> MONTH to 1
        else -> DAY to 1
    }

    /** 分钟周期的 K 线响应里，时间域长得不一样（packedDate + minuteOfDay）。 */
    fun isMinute(period: Int): Boolean =
        period == MIN1 || period == MIN5 || period == MIN15 || period == MIN30 || period == MIN60 || period == N_MINUTE
}

/** 请求体构造器。每个函数只做"按布局写字节"，不做校验之外的任何 I/O。 */
internal object TdxBodies {

    /** 握手：body 只有一个 0x01。服务器回的 payload 里有时间/服务器名，可忽略但必须等回来。 */
    fun handshake(): ByteArray = byteArrayOf(0x01)

    /** 心跳：空 body，用来保活并确认连接还活着。 */
    fun heartbeat(): ByteArray = ByteArray(0)

    /** 代码表总数：market(u16) + 日期(u32 yyyymmdd)，日期传 0 也能拿到当前值。 */
    fun securityCount(market: Int, dateYmd: Int = 0): ByteArray {
        val b = ByteArray(6)
        TdxWire.putU16(b, 0, market)
        TdxWire.putU32(b, 2, dateYmd)
        return b
    }

    /** 代码表分页：market(u16) + start(u32) + limit(u32) + 4 个 0。单页上限实测 1600 条。 */
    fun securityList(market: Int, start: Int, limit: Int): ByteArray {
        val b = ByteArray(14)
        TdxWire.putU16(b, 0, market)
        TdxWire.putU32(b, 2, start)
        TdxWire.putU32(b, 6, limit)
        return b
    }

    /**
     * 报价请求（legacy 0x053E 与 explicit 0x054C 共用）：
     * 8 字节定长前缀(05 00 00 00 00 00 00 00) + count(u16) + 每只(market 1 字节 + 6 位 ASCII)。
     * 单批上限 80，超过就得分批——这是服务端限制，不是协议字段限制。
     */
    fun quotes(orders: List<TdxOrder>): ByteArray {
        val out = ByteArrayOutputStream(8 + 2 + orders.size * 7)
        out.write(byteArrayOf(0x05, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        out.write(byteArrayOf((orders.size and 0xFF).toByte(), ((orders.size ushr 8) and 0xFF).toByte()))
        orders.forEach { it.writeTo(out) }
        return out.toByteArray()
    }

    /**
     * 增量刷新：count(u16) + 每只(market 1 + code 6 + cursor u32)。
     * cursor 传上次拿到的 update_time_raw，服务器会只回"之后发生的成交"，
     * 这就是个股页能做到秒级甚至更快刷新的关键（每次只回几十字节）。
     */
    fun refreshQuotes(items: List<Pair<TdxOrder, Long>>): ByteArray {
        val out = ByteArrayOutputStream(2 + items.size * 11)
        out.write(byteArrayOf((items.size and 0xFF).toByte(), ((items.size ushr 8) and 0xFF).toByte()))
        items.forEach { (order, cursor) ->
            order.writeTo(out)
            val c = cursor.toInt()
            out.write(byteArrayOf(c.toByte(), (c ushr 8).toByte(), (c ushr 16).toByte(), (c ushr 24).toByte()))
        }
        return out.toByteArray()
    }

    /** 当日分时：market(u16) + code(6) + 4 字节保留尾 00 00 00 93（这个 0x93 是协议里的"分时"模式标记）。 */
    fun todayIntraday(market: Int, code: String): ByteArray {
        val b = ByteArray(12)
        TdxWire.putU16(b, 0, market)
        System.arraycopy(code.toByteArray(Charsets.US_ASCII), 0, b, 2, 6)
        b[10] = 0x00
        b[11] = 0x93.toByte()
        return b
    }

    /** 历史分时：date(u32) + market(u8) + code(6)。注意这里 market 是 1 字节，和 today_intraday 不同。 */
    fun historicalIntraday(dateYmd: Int, market: Int, code: String): ByteArray {
        val b = ByteArray(11)
        TdxWire.putU32(b, 0, dateYmd)
        b[4] = market.toByte()
        System.arraycopy(code.toByteArray(Charsets.US_ASCII), 0, b, 5, 6)
        return b
    }

    /**
     * K 线：market(u16) + code(6) + period(u16) + param(u16) + start(u16) + count(u16)
     *      + adjust(u16) + anchorDate(u32) + 20 字节 0 填充。
     * start 是"从最新往前数第几根开始"（0=最近），count 是根数（单次上限 800）。
     */
    fun klines(
        market: Int,
        code: String,
        period: Int,
        periodParam: Int,
        start: Int,
        count: Int,
        adjust: Int,
        anchorDate: Int = 0,
    ): ByteArray {
        val b = ByteArray(8 + 2 + 2 + 2 + 2 + 2 + 4 + 20)
        TdxWire.putU16(b, 0, market)
        System.arraycopy(code.toByteArray(Charsets.US_ASCII), 0, b, 2, 6)
        TdxWire.putU16(b, 8, period)
        TdxWire.putU16(b, 10, periodParam)
        TdxWire.putU16(b, 12, start)
        TdxWire.putU16(b, 14, count)
        TdxWire.putU16(b, 16, adjust)
        TdxWire.putU32(b, 18, anchorDate)
        return b
    }

    /**
     * 当日逐笔：market(u8) + 0x00 + code(6) + start(u16) + count(u16)。
     * 注意 market 这里是单字节（和 quotes 的双字节不同），照抄布局别"统一"。
     * start 是从最新一笔往前数的偏移，count 是笔数（实测 1800 笔起服务端会截断）。
     */
    fun todayTrades(market: Int, code: String, start: Int, count: Int): ByteArray {
        val b = ByteArray(12)
        b[0] = market.toByte()
        b[1] = 0x00
        System.arraycopy(code.toByteArray(Charsets.US_ASCII), 0, b, 2, 6)
        TdxWire.putU16(b, 8, start)
        TdxWire.putU16(b, 10, count)
        return b
    }

    /** 历史逐笔：date(u32) + market(u16) + code(6) + start + count（这里 market 又是 2 字节）。 */
    fun historicalTrades(dateYmd: Int, market: Int, code: String, start: Int, count: Int): ByteArray {
        val b = ByteArray(16)
        TdxWire.putU32(b, 0, dateYmd)
        TdxWire.putU16(b, 4, market)
        System.arraycopy(code.toByteArray(Charsets.US_ASCII), 0, b, 6, 6)
        TdxWire.putU16(b, 12, start)
        TdxWire.putU16(b, 14, count)
        return b
    }

    /** 财务/股本：count(u16) + 每只(market 1 字节 + code 6)。PE、换手、市值全靠它算出来。 */
    fun financeInfo(orders: List<TdxOrder>): ByteArray {
        val out = ByteArrayOutputStream(2 + orders.size * 7)
        out.write(byteArrayOf((orders.size and 0xFF).toByte(), ((orders.size ushr 8) and 0xFF).toByte()))
        orders.forEach { it.writeTo(out) }
        return out.toByteArray()
    }

    /**
     * 集合竞价过程：market(u8) + 0x00 + code(6) + u32 0 + u32 mode + u32 0 + u32 start + u32 count。
     * mode 默认 3（AxData 默认），start/count 用来分页取更长历史。
     */
    fun auctionProcess(market: Int, code: String, start: Int = 0, count: Int = 500, mode: Int = 3): ByteArray {
        val b = ByteArray(8 + 4 + 4 + 4 + 4 + 4)
        var p = 0
        b[p++] = market.toByte()
        b[p++] = 0x00
        System.arraycopy(code.toByteArray(Charsets.US_ASCII), 0, b, 2, 6)
        p = 8
        TdxWire.putU32(b, p, 0); p += 4
        TdxWire.putU32(b, p, mode); p += 4
        TdxWire.putU32(b, p, 0); p += 4
        TdxWire.putU32(b, p, start); p += 4
        TdxWire.putU32(b, p, count)
        return b
    }
}
