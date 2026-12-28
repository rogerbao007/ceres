package com.ceres.data.tdx

/**
 * TDX 层的「线上模型」：字段就是协议给的字段，单位已归一成人类单位（元/手/股），
 * 但不做任何跨接口拼装（例如快照里没有 PE，PE 就出现在 TdxFinance 里而不是硬塞进 TdxQuote）。
 *
 * 为什么不全用 com.ceres.data.Model 里的类型：Model 是给 UI 用的"东财口径"契约
 * （secid、turnover、limitUp…），而 TDX 拿不到其中一部分字段（PE/换手/市值都需要二次计算）。
 * 两边分开，TdxRepository 里再显式转换，谁缺什么一目了然，也避免因为契约变更被动返工。
 */

/** 五档里的一档。volume 单位=手（与 total_hand 一致，实测 1 手=100 股）。 */
data class TdxLevel(val price: Double, val volume: Long)

/** 快照。价格单位=元（已按代码表的 decimal 换算），量=手，额=元。 */
data class TdxQuote(
    val market: Int,
    val code: String,
    val name: String = "",
    val price: Double,
    val prevClose: Double,
    val open: Double,
    val high: Double,
    val low: Double,
    /** 总成交量，手。 */
    val volumeLots: Long,
    /** 现手（最后一笔的成交量），手。 */
    val currentLots: Long,
    /** 成交额，元。 */
    val amount: Double,
    /** 内盘（主动卖），手。 */
    val insideLots: Long,
    /** 外盘（主动买），手。 */
    val outsideLots: Long,
    val bids: List<TdxLevel> = emptyList(),
    val asks: List<TdxLevel> = emptyList(),
    /**
     * 服务端"时间"字段的**原始值**，编码未解开 —— **不要拿它当行情时刻用**。
     *
     * 实测（2026-11-24 收盘后同一批量）：600519=14,968,301、000001=15,121,771、
     * 上证指数=14,671,064、兴业转债=1,498,908,858。两种"按秒计"的候选基准都自相矛盾：
     * 若以 09:20 开盘前为基准并扣掉午休，600519 的 14,968 秒对应 14:54:28、000001 的 15,122 秒
     * 对应 15:02 —— 两笔其实都是 15:00 收盘竞价成交（`0x0FC5` 逐笔的 `lastMinute` 都是 1500），
     * 所以这个字段既不是 HHMMSS 也不是统一基准的秒计数。上游 AxData 也只把它存成
     * `server_time_raw`、`snapshot_normalize` 的输出里没有时间字段。
     *
     * 结论：**该源不提供可用时间戳**，`Quote.quoteAt` 一律填 0，调用方必须按 session（交易日 +
     * 是否 15:05 之后）自己判新鲜度，不能用"取数时刻"冒充 —— 那样陈旧判断永远是新。
     * 真需要"最后一笔成交时刻"就走 `0x0FC5` 的 `TdxFlow.lastMinute()`（已验证 1500/1430 可靠）。
     */
    val timeRaw: Int = 0,
    /** 涨速（百分比，explicit 才有，legacy 为 null）。 */
    val riseSpeed: Double? = null,
    /** 两分钟涨幅/短周期换手一类指标（explicit 尾部，不确定语义就不猜，保留原始值）。 */
    val entrustRatio: Double? = null,
) {
    val change: Double get() = if (price > 0.0 && prevClose > 0.0) price - prevClose else 0.0
    val pct: Double get() = if (price > 0.0 && prevClose > 0.0) (price - prevClose) / prevClose * 100.0 else 0.0

    /** 均价 = 成交额 / 成交量(股)，量不足时返回现价，避免除零。 */
    val avg: Double get() = if (volumeLots > 0) amount / (volumeLots * 100.0) else price

    fun bid(level: Int): TdxLevel? = bids.getOrNull(level)
    fun ask(level: Int): TdxLevel? = asks.getOrNull(level)
}

/** 增量刷新的一条记录：与 TdxQuote 同构，但带 update_time_raw 作为下一次的 cursor。 */
data class TdxQuoteDelta(
    val market: Int,
    val code: String,
    val price: Double,
    val prevClose: Double,
    val open: Double,
    val high: Double,
    val low: Double,
    val volumeLots: Long,
    val currentLots: Long,
    val amount: Double,
    val insideLots: Long,
    val outsideLots: Long,
    val bids: List<TdxLevel>,
    val asks: List<TdxLevel>,
    /** 下一次刷新要原样回传的游标。 */
    val cursor: Long,
)

/** 分时点。time="HH:mm"，volume 是该分钟增量（手）。 */
data class TdxTrendPoint(val time: String, val price: Double, val avg: Double, val volume: Long)

/** K 线。date 日线为 "yyyy-MM-dd"，分钟线带 " HH:mm"。volume=手，amount=元。 */
data class TdxBar(
    val date: String,
    val open: Double,
    val close: Double,
    val high: Double,
    val low: Double,
    val volume: Long,
    val amount: Double,
)

/** 逐笔成交。status: 0=买(外盘) 1=卖(内盘) 2=中性；volume=手。 */
data class TdxTrade(
    val time: String,
    val price: Double,
    val volume: Long,
    val orderCount: Int,
    val status: Int,
    /**
     * 每手多少「股/份/张」：A股与 ETF/LOF 是 100，**可转债是 10**（1 手 = 10 张，面值 1000 元）。
     *
     * 为什么不在 [amount] 里写死 100：逐笔报文的 volume 单位是「手」，换算金额必须乘每手股数。
     * 写死 100 对 A 股/ETF 正好，对转债会把每一笔放大 10 倍——实测兴业转债 1.113052
     * 逐笔合计 9.1913e9，而快照成交额 9.1912e8，**正好差 10.000 倍**。
     * 更难发现的是它不报错：`mainPct`（分子分母同乘 10）依然正确，但 `mainNet`/`superNet`/
     * `tradedAmount` 全错 10 倍，100 万/20 万/4 万的分档阈值也被顶穿——
     * 所有委托都被算成「超大单」，分档结构直接失效。
     */
    val handSize: Int = 100,
) {
    val amount: Double get() = price * volume * handSize
    val isBuy: Boolean get() = status == 0
    val isSell: Boolean get() = status == 1
}

/**
 * 财务/股本（0x0010）。这是"快照里没有 PE/换手/市值"的补丁来源：
 * floatShare/totalShare 是股数，eps/bps 是每股指标，其余都是元。
 */
data class TdxFinance(
    val market: Int,
    val code: String,
    /** 流通股本，股。 */
    val floatShare: Long,
    /** 总股本，股。 */
    val totalShare: Long,
    val eps: Double,
    val bps: Double,
    val netProfit: Double,
    val revenue: Double,
    val netAssets: Double,
    val totalAssets: Double,
    val industry: Int,
    val province: Int,
    val updatedDate: Int,
    val ipoDate: Int,
) {
    /** 按现价算流通市值/总市值/PE，price 由调用方传入（快照与财务是两次请求，价格以快照为准）。 */
    fun floatCap(price: Double): Double = floatShare * price
    fun totalCap(price: Double): Double = totalShare * price
    fun pe(price: Double): Double = if (eps > 0.0001) price / eps else 0.0
    fun pb(price: Double): Double = if (bps > 0.0001) price / bps else 0.0
}

/** 集合竞价（0x056A）的一个时间片：matched=已匹配量(手)，unmatched=未匹配量(手，正买负卖)。 */
data class TdxAuctionTick(
    val time: String,
    val price: Double,
    val matched: Long,
    val unmatched: Long,
)

/** 代码表条目。decimal 是价格小数位（个股 2、ETF/部分基金 3），决定原始整数怎么换算。 */
data class TdxCode(
    val market: Int,
    val code: String,
    val name: String,
    val decimal: Int,
    val prevClose: Double,
    /** A股 / 指数 / ETF / LOF / 转债 / 其它，用于筛"沪深 A 股 + 可转债"。 */
    val kind: TdxKind,
) {
    val secid: String get() = "${if (market == TdxMarket.SH) 1 else if (market == TdxMarket.SZ) 0 else 2}.$code"
    val symbol: String get() = (if (market == TdxMarket.SH) "sh" else if (market == TdxMarket.SZ) "sz" else "bj") + code
}

/** 证券类别。转债单独成一类，因为它既不在 A 股前缀里也不在基金前缀里（AxData 原版把它落在 unknown）。 */
enum class TdxKind(val label: String) {
    STOCK("A股"),
    INDEX("指数"),
    ETF("ETF"),
    LOF("LOF"),
    BOND("可转债"),
    OTHER("其它"),
    ;

    companion object {
        /**
         * 前缀分类。规则来自 AxData `_security_classification.py`，
         * 转债部分是本项目补的（沪 110/111/113/118、深 123/127/128）。
         */
        fun classify(market: Int, code: String): TdxKind {
            if (code.length != 6) return OTHER
            val p3 = code.substring(0, 3)
            val p2 = code.substring(0, 2)
            if (market == TdxMarket.SH) {
                if (code.startsWith("000") || code.startsWith("880") || code.startsWith("881") ||
                    code.startsWith("999")
                ) {
                    return INDEX
                }
            }
            if (market == TdxMarket.SZ && code.startsWith("399")) return INDEX
            if (market == TdxMarket.BJ && code.startsWith("899")) return INDEX

            // 可转债：沪 110xxx/111xxx/113xxx/118xxx，深 123xxx/127xxx/128xxx（含 12 开头的私募/定向转债）
            if (market == TdxMarket.SH && (p3 == "110" || p3 == "111" || p3 == "113" || p3 == "118")) return BOND
            if (market == TdxMarket.SZ && (p3 == "123" || p3 == "127" || p3 == "128")) return BOND
            if (market == TdxMarket.BJ && (p3 == "810" || p3 == "821")) return BOND

            if (market == TdxMarket.SH) {
                if (p3 == "510" || p3 == "511" || p3 == "512" || p3 == "513" || p3 == "515" ||
                    p3 == "516" || p3 == "517" || p3 == "518" || p3 == "520" || p3 == "560" ||
                    p3 == "561" || p3 == "562" || p3 == "563" || p3 == "588"
                ) {
                    return ETF
                }
                if (p3 == "501" || p3 == "502" || p3 == "506" || p3 == "508") return LOF
                if (p3 == "600" || p3 == "601" || p3 == "603" || p3 == "605" || p3 == "688" || p3 == "689") {
                    return STOCK
                }
                return OTHER
            }
            if (market == TdxMarket.SZ) {
                if (p3 == "158" || p3 == "159") return ETF
                if (p3 == "150" || p3 == "184" || (p3 >= "160" && p3 <= "167")) return LOF
                if (p3 == "000" || p3 == "001" || p3 == "002" || p3 == "003" || p3 == "004" ||
                    p3 == "300" || p3 == "301" || p3 == "302"
                ) {
                    return STOCK
                }
                return OTHER
            }
            // 北交所 A 股共三段：920xxx（新代码段）、43xxxx/83xxxx/87xxxx（新三板精选层平移过来的）。
            // 只认 92 会把 83/87 开头的北交所股票全归到 OTHER，codes()/bonds() 都筛不出来
            // （实测代码表里找不到任何 920xxx，全靠 83xxxx 才是真实情况）。
            if (market == TdxMarket.BJ && (p2 == "92" || p2 == "43" || p2 == "83" || p2 == "87")) return STOCK
            return OTHER
        }
    }
}
