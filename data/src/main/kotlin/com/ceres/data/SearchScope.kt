package com.ceres.data


enum class SecurityKind(val label: String) {
    /** 沪深/北交所股票。 */
    STOCK("股票"),

    /** 可转债（沪 11x、深 12x）。 */
    BOND("转债"),

    /** 场内基金/ETF/LOF（沪 5xx、深 15x/16x）。 */
    FUND("基金"),

    /** 指数（沪深 `1.000001`/`0.399001`、恒指 `100.HSI`、美股 `100.NDX`）。 */
    INDEX("指数"),

    /** 外盘期货。 */
    FUTURES("期货"),

    /** 港股个股。 */
    HK_STOCK("港股"),

    /** 美股个股。 */
    US_STOCK("美股"),

    /** 认不出来的一律到这里（宁可显示，也不静默丢）。 */
    OTHER("其他"),
}


enum class SearchScope(val label: String) {
    /** 不限市场（默认；调试/全局搜索用）。 */
    ALL("全部"),

    /** A 股模式：股票 + 转债 + 基金 + 指数 + 期货除外的全部沪深京标的。 */
    A_SHARE("A股"),

    HK("港股"),
    US("美股"),
    FUT("期货"),
    ;

    /** 这条 secid 该不该出现在当前 scope 的结果里。 */
    fun allows(secid: String): Boolean = when (this) {
        ALL -> true
        A_SHARE -> Markets.isCnContent(secid)
        HK -> Markets.marketOf(secid) == MarketMode.HK
        US -> Markets.marketOf(secid) == MarketMode.US
        FUT -> Markets.marketOf(secid) == MarketMode.FUT
    }

    /** 过滤 + 保持原顺序（结果本身已经是"相关度序"，过滤不能重排）。 */
    fun filter(hits: List<SearchHit>): List<SearchHit> = if (this == ALL) hits else hits.filter { allows(it.secid) }

    companion object {

        fun looksExact(keyword: String): Boolean {
            val k = keyword.trim()
            if (k.isEmpty()) return false
            if (k.length >= 6 && k.all { it.isDigit() }) return true
            return k.contains('.') && k.substringBefore('.').toIntOrNull() != null
        }

        fun fromKey(raw: String?): SearchScope =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: ALL

        /** 跟随当前市场模式（UI 的默认用法：在港股模式里搜就只搜港股）。 */
        fun of(mode: MarketMode): SearchScope = when (mode) {
            MarketMode.CN -> A_SHARE
            MarketMode.HK -> HK
            MarketMode.US -> US
            MarketMode.FUT -> FUT
        }
    }
}

object Markets {

    /** secid → 市场。认不出市场号时按 A 股（与 `MarketMode.of` 的历史行为一致，避免搜索突然全空）。 */
    fun marketOf(secid: String): MarketMode = MarketMode.of(secid)

    /**
     * 期货的 secid 头（市场号）。与 `MarketMode.FUT_MARKET_NOS` 同源，写成字符串是为了在这里直接比 `head`。
     *
     * `8` 是早期写进去的通达信风格市场号（`8.RB0`），只做兼容。
     */
    private val FUT_HEADS: Set<String> =
        MarketMode.FUT_MARKET_NOS.map { it.toString() }.toSet() + "8"

    /** secid → 品种。只做"看代码就能确定"的判断，不猜。 */
    fun kindOf(secid: String): SecurityKind {
        val s = secid.trim()
        if (s.isEmpty()) return SecurityKind.OTHER
        val head = s.substringBefore('.', "")
        val code = s.substringAfter('.', "")
        return when (head) {
            "116" -> SecurityKind.HK_STOCK
            "105", "106", "107" -> SecurityKind.US_STOCK
            // 期货 = 东财的五个市场号（113/114/115/142/225，见 `MarketMode.FUT_MARKET_NOS`）+ 通达信风格 8。
            // **114/115 不是"港股指数变体"**（2026-11-28 实测 `114.HSI`/`115.HSI`/`114.00700` 全部 `data:null`）：
            // 114 是大商所（302 个合约）、115 是郑商所（301 个）。当年按"猜"写进注释，把
            // `114.im`（铁矿石主力）判成"认不出"，界面上就没有品种标记。
            in FUT_HEADS -> SecurityKind.FUTURES
            // 100.* 才是东财的全球指数（100.HSI/100.NDX）
            "100" -> SecurityKind.INDEX
            // 150.* = 场外基金（东财 suggest 对基金名称只回这一族）。它们不进行情层，
            // 只走基金模块；不单独认的话 `kindOf` 会落到 OTHER，界面上就没有品种标记。
            "150" -> SecurityKind.FUND
            "0", "1" -> cnKind(code, head)
            else -> SecurityKind.OTHER
        }
    }

    /**
     * 沪深代码前缀 → 品种。**北交所排在股票之前判**：`0.920001` 也是"股票"，
     * 但很多筛选（比如"只看沪深主板"）要能把它分出来，所以前缀表里单独列。
     */
    private fun cnKind(code: String, head: String): SecurityKind = when {
        code.isEmpty() -> SecurityKind.OTHER
        // 指数：沪 000xxx（`1.000001` 上证指数）、深 399xxx（`0.399001`）。
        // 必须连市场号一起看：`1.000001` 是指数，`0.000001` 是平安银行 —— 同名不同市场。
        code.startsWith("399") -> SecurityKind.INDEX
        head == "1" && code.startsWith("000") -> SecurityKind.INDEX
        // 转债：沪 110/111/113/118、深 12x（123/127/128）
        code.startsWith("110") || code.startsWith("111") || code.startsWith("113") ||
            code.startsWith("118") || code.startsWith("123") || code.startsWith("127") ||
            code.startsWith("128") -> SecurityKind.BOND
        // 基金：沪 50x/51x/56x/58x、深 15x/16x（LOF/ETF）
        code.startsWith("50") || code.startsWith("51") || code.startsWith("56") ||
            code.startsWith("58") || code.startsWith("15") || code.startsWith("16") -> SecurityKind.FUND
        else -> SecurityKind.STOCK
    }


    fun fundSecidOf(code: String): String {
        val c = code.trim()
        if (c.contains('.')) return c
        return when {
            c.startsWith("50") || c.startsWith("51") || c.startsWith("56") || c.startsWith("58") -> "1.$c"
            c.startsWith("15") || c.startsWith("16") -> "0.$c"
            else -> "150.$c"
        }
    }


    fun isCn(secid: String): Boolean = marketOf(secid) == MarketMode.CN


    fun isCnContent(secid: String): Boolean {
        val head = secid.trim().substringBefore('.', "")
        return head == "0" || head == "1" || head == "90" || head == "150"
    }
}
