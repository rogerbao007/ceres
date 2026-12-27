package com.ceres.data.tdx

import com.ceres.data.units.Units

/**
 * 通达信 `0x054B category_quotes`（类别行情）—— 榜单、涨跌家数、板块列表三条腿的共同底座。
 *
 * 为什么这三件事能共用一个命令：服务器端按"类别 + 排序键 + 起止"返回一段**已排序**的行情，
 * 所以"取涨幅榜前 50"是**一次请求**（不用拉全市场自己排）；而"涨跌家数"就是**按类别把全市场
 * 扫完再本地统计**。板块列表则是把类别换成"行业/概念/地区"，返回的就是板块自己那一行行情。
 *
 * 协议要点（逐字段对照 `axdata-source-tdx` 的 `_tdx_wire/protocol/commands/quotes.py`）：
 * - 请求体 **18 字节 = 9×u16 LE**：`category, sortType, start, count, sortReverse, 5, filterRaw, 1, 0`；
 *   `sortReverse`：`sortType == 0` 时传 0，否则降序 1 / 升序 2（不是 bool，传错顺序就反了）。
 * - 响应：`u16 填充 + u16 条数`，随后是**定长结构**的记录（比 0x053E 好解：尾部固定 56 字节），
 *   因此不需要像旧快照那样"扫下一条记录的 market 字节"来找边界。
 * - **每页最多 80 条**：`count=500` 服务端也只回 80（实测，`TdxLegsCheck` §3）。翻页是硬需求。
 * - 价格是 `raw / 10^decimal`（与 0x053E 同口径，不是固定 /100；A 股 decimal=2，ETF/LOF=3）。
 */
internal object TdxCategory {

    // ── category：全市场与各板块（服务端枚举，不是板块 id）──────────────────────
    const val ALL_A = 6          // 全部 A 股（沪深北，5584 只；实测含 ST/退市整理）
    const val SH_A = 0           // 上证 A
    const val SZ_A = 2           // 深证 A
    const val B_SHARE = 7        // B 股
    const val STAR = 8           // 科创板
    const val BSE = 12           // 北证 A
    const val CHINEXT = 14       // 创业板
    const val HGT = 0x2AF9       // 沪股通
    const val SGT = 0x2B01       // 深股通
    const val ETF = 0x2AFD
    const val LOF = 0x2B04
    const val INDEX = 0x2B2C
    const val INDUSTRY_L1 = 10001
    const val INDUSTRY_L2 = 10002
    const val CONCEPT = 10004
    const val STYLE = 10005
    const val REGION = 10006

    // ── sortType：排序键（服务器排序，本地不再排）──────────────────────────────
    const val SORT_CODE = 0x0000
    const val SORT_PRICE = 0x0006
    const val SORT_VOLUME = 0x0009
    const val SORT_AMOUNT = 0x000A
    const val SORT_CHANGE_PCT = 0x000E
    const val SORT_VOL_RATIO = 0x0023
    const val SORT_TURNOVER = 0x0024
    const val SORT_FLOAT_CAP = 0x0026
    const val SORT_TOTAL_CAP = 0x0027
    const val SORT_STRENGTH = 0x002D
    const val SORT_RISE_SPEED = 0x002E

    /** 服务端单页硬上限（实测：请求 500 也只回 80）。 */
    const val PAGE_SIZE = 80

    /**
     * `0x044D security_list` 的单页上限（实测 1600，要更多也只回 1600）。
     *
     * 和 [PAGE_SIZE] 是两个**完全不同**的服务端上限（榜单 80 / 代码表 1600），
     * 早期是 `TdxRepository` 里的字面量，混用一次就会让代码表少拉一半票。
     */
    const val CODE_PAGE_SIZE = 1600

    /** 请求体。`count` 传超过 [PAGE_SIZE] 也不会多给，所以调用方按 80 翻页。 */
    fun body(category: Int, sortType: Int, start: Int, count: Int, ascending: Boolean): ByteArray {
        val b = ByteArray(18)
        // sortType==0（按代码）时服务端不排序，sortReverse 必须给 0；否则 1=降序、2=升序
        val sortReverse = if (sortType == 0) 0 else if (ascending) 2 else 1
        val fields = intArrayOf(category, sortType, start, count, sortReverse, 5, 0, 1, 0)
        for (i in fields.indices) TdxWire.putU16(b, i * 2, fields[i])
        return b
    }

    /**
     * 解析回包。
     *
     * @param decimals 代码 → 小数位数。**必须按代码表给**，否则 ETF（3 位）会被当 A 股（2 位）放大 10 倍。
     */
    fun parse(payload: ByteArray, decimals: (String) -> Int): List<TdxCatRow> {
        val c = Cursor(payload)
        c.u16() // 填充位，无意义
        val n = c.u16()
        // 防御：一条记录最少 9(头) + 5(五个价格变长) + 1+1+1+1 + 4(额) + 4 + 4 + 56 ≈ 82 字节，
        // 条数明显超出 payload 容量时直接抛协议错，别让下面的逐条读越界（那会变成越界异常，看不出根因）。
        if (n > 0 && payload.size < 4 + n * 40) {
            throw TdxProtocolException("0x054B 条数 $n 与回包 ${payload.size} 字节不符")
        }
        val out = ArrayList<TdxCatRow>(n)
        repeat(n) {
            val market = c.u8()
            val code = String(c.bytes(6), Charsets.US_ASCII)
            c.u16() // active1
            val closeRaw = c.varint()
            val preDiff = c.varint()
            val openDiff = c.varint()
            val highDiff = c.varint()
            val lowDiff = c.varint()
            val timeRaw = c.varint()
            c.varint() // 负数价格位（-0.01 元之类的修正位），本版未用
            val totalHand = c.varint().toLong() and 0xFFFFFFFFL
            val currentHand = c.varint().toLong() and 0xFFFFFFFFL
            val amountRaw = c.u32()
            c.varint() // insideDish（内盘）
            c.varint() // outerDisc（外盘）
            c.varint() // afterOuter
            c.varint() // openAmountRaw
            c.varint() // bid1Diff
            c.varint() // ask1Diff
            c.varint() // bid1Volume
            c.varint() // ask1Volume
            c.skip(56) // 尾部指标块（涨速/封单/量比/两分钟金额…），本版不用
            val d = decimals(code)
            out += TdxCatRow(
                market = market,
                code = code,
                price = Units.tdxPrice(closeRaw, d),
                prevClose = Units.tdxPrice(closeRaw + preDiff, d),
                open = Units.tdxPrice(closeRaw + openDiff, d),
                high = Units.tdxPrice(closeRaw + highDiff, d),
                low = Units.tdxPrice(closeRaw + lowDiff, d),
                timeRaw = timeRaw,
                volumeLots = totalHand,
                currentLots = currentHand,
                amount = TdxWire.compactFloat(amountRaw.toInt()),
            )
        }
        // 记录之间没有分隔符，多出来的字节说明布局判断错了（或服务端换了版本），必须暴露而不是吞掉
        if (c.remaining() != 0) {
            throw TdxProtocolException("0x054B 尾部多出 ${c.remaining()} 字节，布局可能变了")
        }
        return out
    }
}

/**
 * 类别行情的一行。
 *
 * 注意它是**原始快照**，不是 [com.ceres.data.Quote]：榜单要 50 只、涨跌家数要 5000 只，
 * 前者需要 PE/换手（要另发 `0x0010`），后者完全不需要 —— 统一转 Quote 会把成本乘上去。
 */
internal data class TdxCatRow(
    val market: Int,
    val code: String,
    val price: Double,
    val prevClose: Double,
    val open: Double,
    val high: Double,
    val low: Double,
    val timeRaw: Int,
    val volumeLots: Long,
    val currentLots: Long,
    val amount: Double,
) {
    /** 东财风格 secid（1=沪 0=深 2=北），与 [com.ceres.data.Quote.secid] 同一套。 */
    val secid: String
        get() = "${if (market == TdxMarket.SH) 1 else if (market == TdxMarket.SZ) 0 else 2}.$code"

    val pct: Double
        // price<=0 = 无价（盘前/集合竞价前整批 0）：pct 按 0 兜底，不许算成 -100%（2026-12-22）
        get() = if (price <= 0.0 || prevClose <= 0.0) 0.0 else (price - prevClose) / prevClose * 100.0
}
