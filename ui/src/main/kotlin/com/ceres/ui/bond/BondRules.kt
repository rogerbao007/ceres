package com.ceres.ui.bond



/** 转债分档。顺序即"从便宜到危险"，但判定优先级是 RISK 最高（见 [classify]）。 */
enum class BondTier(val label: String) {
    DEEP_VALUE("双低"),
    BALANCED("平衡"),
    STOCK_LIKE("股性"),
    RISK("风险"),
}

/**
 * 转债输入模型——**字段全部可空**，因为数据层这 8 个字段有的腿没有
 * （`bondFloor` 需要评级+剩余期限粗算，`redeemDays` 需要逐日收盘序列）。
 *
 * 与契约 `com.ceres.data.ConvertibleBond` 的区别：契约用默认值（0.0/""）表示"没有"，
 * 这在转债上极其危险——`premiumPct = 0` 是"平价"，`scaleYi = 0` 是"已兑付"，
 * 都是**真实的极端值**，绝不能和"未披露"混为一谈。所以判定层单独用一个可空模型。
 */
data class BondInputs(
    /** 转股溢价率（%，`TRANSFER_PREMIUM_RATIO`）。越高股性越弱。 */
    val premiumPct: Double? = null,
    /** 转股价值（元，`TRANSFER_VALUE` = 100 × 正股价 / 转股价）。强赎线基准。 */
    val convValue: Double? = null,
    /** 纯债价值/债底（元），由票息+剩余期限+评级粗算；**拿不到就 null，不显示**。 */
    val bondFloor: Double? = null,
    /** 剩余年限（年，`EXPIRE_DATE` − 今天）。 */
    val yearsLeft: Double? = null,
    /** 剩余规模（亿元，`ACTUAL_ISSUE_SCALE`）。 */
    val scaleYi: Double? = null,
    /** 强赎进度：已满足「收盘 ≥ 转股价 ×130%」的连续交易日数（交易所条款要求 15 个交易日中的 15 个）。 */
    val redeemDays: Int? = null,
    /** 正股当日涨跌幅（%），用来解释"跟涨/跟不动"。 */
    val stockPct: Double? = null,
    /** 评级：`AAA` / `AA+` / `AA` / `AA-` / `A+` / …… 大小写不敏感。 */
    val rating: String? = null,
    /** 转债现价（元）。 */
    val price: Double? = null,
) {
    /** 双低值 = 价格 + 溢价率（点数）。任一项缺失时为 null（**不补 0**）。 */
    val doubleLow: Double? get() {
        val p = price ?: return null
        val r = premiumPct ?: return null
        return p + r
    }
}

/** 一条判定结果。[reasons] 逐条带数字，[missing] 列出缺哪些字段。 */
data class BondVerdict(
    val tier: BondTier,
    val reasons: List<String>,
    val missing: List<String>,
    /** 双低值（算不出来时 null）。 */
    val doubleLow: Double? = null,
    /** 强赎进度 0..1（`redeemDays / 15`，封顶 1）；没有进度数据时 null。 */
    val redeemProgress: Double? = null,

    val headline: String = "",
) {
    /** 双低值算不算得出来 —— 界面上"算不出"与"缺某个说明字段"必须长得不一样。 */
    val doubleLowKnown: Boolean get() = doubleLow != null
}

/**
 * 全部阈值。每一条都写出处——**改数字之前先读理由**，否则"双低"会变成市场噪音。
 */
object BondThresholds {
    // ── 双低值（价格 + 溢价率点数）──
    /** 双低值「偏低」上限。可转债圈惯例：双低 <150 算便宜，150–170 算合理。 */
    const val DOUBLE_LOW_DEEP = 150.0
    /** 双低值「合理」上限；超过它就既没债底保护又涨不动。 */
    const val DOUBLE_LOW_BALANCED = 170.0

    // ── 股性 ──
    /** 溢价率低于这个数才算"跟涨"（>50% 基本跟涨不动是圈内共识；我们取更严的 20%，宁可少报）。 */
    const val PREMIUM_STOCK_LIKE = 20.0
    /** 价格高于这个数才谈得上"股性"——120 以下债底占比大，涨跌都钝。 */
    const val PRICE_STOCK_LIKE = 120.0

    // ── 强赎（交易所条款：连续 30 个交易日中至少 15 个交易日收盘 ≥ 转股价 130%）──
    /** 强赎触发倍数：收盘价 ≥ 转股价 × 130%。 */
    const val REDEEM_TRIG_MULT = 1.30
    /** 条款要求的交易日数。 */
    const val REDEEM_REQUIRED_DAYS = 15
    /** 进度"过半"的天数（15 的一半向上取整 = 8）。过半即视为明确风险提示，而不是等凑满 15 天。 */
    const val REDEEM_RISK_DAYS = 8
    /** 价格高于它才算"强赎风险区"（转债价 130 元附近正是转股价值 130 的镜像）。 */
    const val PRICE_REDEEM_RISK = 130.0

    // ── 尾部风险 ──
    /**
     * 评级**低于等于**它即判 RISK（AA- 及以上才允许进 DEEP_VALUE）。
     *
     * 规格书 §四写的是「评级 ≤A」——A+ 不在此列。盘中实测把门槛放到 A+ 会误伤一大片：
     * 2026-11-24 14:29 全市场 308 只在交易转债里有 **109 只（35.4%）**因「评级不高于 A+」被判 RISK，
     * 而 A+/A 是转债最常见的评级区间，等于把三分之一的样本直接打成风险档。
     */
    const val RATING_RISK_MAX = "A"
    /** DEEP_VALUE 要求的最低评级（含）。 */
    const val RATING_DEEP_MIN = "AA-"
    /** 剩余规模小于它 → 流动性/兑付风险（1 亿元以下的小盘债经常一天没量）。 */
    const val SCALE_MIN_YI = 1.0
    /** 剩余期限短于它 → 兑付/停牌风险，直接 RISK。 */
    const val YEARS_RISK = 1.0
    /** 剩余期限短于它 → 只做提示（规格书 §四：<1.5 年属流动性/赎回风险区间）。 */
    const val YEARS_WARN = 1.5

    /** 唯一文案来源：任何卡片的免责声明都引用它，别自己写。 */
    const val NOT_ADVICE = "四档只是分类，不构成买卖建议"

    /** 缺数据占位（与短线的 `ShortRules.MISSING_MARK` 同一个字符，界面口径统一）。 */
    const val MISSING_MARK = "—"

    /** 评级高低序（数值越大越安全）。不在表里的评级视为"未知"，不参与判定。 */
    val RATING_ORDER: Map<String, Int> = mapOf(
        "AAA" to 9,
        "AA+" to 8,
        "AA" to 7,
        "AA-" to 6,
        "A+" to 5,
        "A" to 4,
        "A-" to 3,
        "BBB+" to 2,
        "BBB" to 1,
        "BBB-" to 0,
    )

    /** 评级 → 序数；未知/缺失返回 null（**不参与判定**）。 */
    fun ratingRank(rating: String?): Int? =
        rating?.trim()?.uppercase()?.let { RATING_ORDER[it] }

    /**
     * 阈值表自洽校验。改错数字会立刻抛错，而不是等分档结果看着诡异才发现。
     *
     * @throws IllegalStateException 任一条不成立
     */
    fun validate() {
        require(DOUBLE_LOW_DEEP < DOUBLE_LOW_BALANCED) {
            "双低值的「偏低」上限必须小于「合理」上限：$DOUBLE_LOW_DEEP vs $DOUBLE_LOW_BALANCED"
        }
        require(REDEEM_TRIG_MULT > 1.0) { "强赎触发倍数必须 >1：$REDEEM_TRIG_MULT" }
        require(REDEEM_RISK_DAYS in 1..REDEEM_REQUIRED_DAYS) {
            "过半天数必须落在 1..$REDEEM_REQUIRED_DAYS：$REDEEM_RISK_DAYS"
        }
        require(REDEEM_RISK_DAYS * 2 >= REDEEM_REQUIRED_DAYS) {
            "过半天数不能低于条款的一半：$REDEEM_RISK_DAYS × 2 < $REDEEM_REQUIRED_DAYS"
        }
        require(PRICE_REDEEM_RISK >= PRICE_STOCK_LIKE) {
            "强赎风险价不应低于股性价：$PRICE_REDEEM_RISK vs $PRICE_STOCK_LIKE"
        }
        require(YEARS_RISK < YEARS_WARN) { "直接的期限风险线必须短于提示线：$YEARS_RISK vs $YEARS_WARN" }
        val deep = ratingRank(RATING_DEEP_MIN)
        val risk = ratingRank(RATING_RISK_MAX)
        require(deep != null && risk != null) {
            "评级阈值必须在 RATING_ORDER 里：$RATING_DEEP_MIN / $RATING_RISK_MAX"
        }
        require(deep!! > risk!!) {
            "DEEP_VALUE 的最低评级必须高于 RISK 的上限评级：$RATING_DEEP_MIN($deep) vs $RATING_RISK_MAX($risk)"
        }
        require(SCALE_MIN_YI > 0.0) { "剩余规模门槛必须 >0：$SCALE_MIN_YI" }
        require(PREMIUM_STOCK_LIKE < 50.0) {
            "股性溢价上限应明显低于「>50% 跟涨不动」的圈内共识：$PREMIUM_STOCK_LIKE"
        }
    }
}

/** 两位小数，`Locale.US`（部分区域会把小数点点成逗号，数字列会错位）。 */
private fun f2(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)

/** 带符号的百分比。 */
private fun pct2(v: Double): String =
    String.format(java.util.Locale.US, "%+.2f%%", v)


fun classify(input: BondInputs): BondVerdict {
    val missing = buildList {
        if (input.price == null) add("price")
        if (input.premiumPct == null) add("premiumPct")
        if (input.convValue == null) add("convValue")
        if (input.bondFloor == null) add("bondFloor")
        if (input.yearsLeft == null) add("yearsLeft")
        if (input.scaleYi == null) add("scaleYi")
        if (input.redeemDays == null) add("redeemDays")
        if (input.stockPct == null) add("stockPct")
        if (input.rating == null) add("rating")
    }
    val doubleLow = input.doubleLow
    val progress = input.redeemDays?.let { (it.toDouble() / BondThresholds.REDEEM_REQUIRED_DAYS).coerceIn(0.0, 1.0) }
    val rank = BondThresholds.ratingRank(input.rating)

    fun verdict(tier: BondTier, reasons: List<String>) =
        BondVerdict(tier, reasons, missing, doubleLow, progress, headlineFor(tier, input, doubleLow))

    // ── 1. RISK：四条尾部风险，命中任一即判 ─────────────────────────────
    val riskReasons = mutableListOf<String>()
    input.price?.let { p ->
        if (p > BondThresholds.PRICE_REDEEM_RISK) {
            val days = input.redeemDays
            if (days != null && days >= BondThresholds.REDEEM_RISK_DAYS) {
                riskReasons += "价格 ${f2(p)} 元已过强赎风险价 ${f2(BondThresholds.PRICE_REDEEM_RISK)}" +
                    "（条款是收盘 ≥ 转股价 ×${f2(BondThresholds.REDEEM_TRIG_MULT * 100)}%，" +
                    "已连续满足 ${days}/${BondThresholds.REDEEM_REQUIRED_DAYS} 天，过半即提示）"
                // Lead 派单要求把这句话写进卡片正文（不只是 KDoc）：便宜是假的那种感觉必须解释清楚。
                riskReasons += "便宜的报价是假的：一旦公告强赎，价格会向 100.00 元面值附近收敛，" +
                    "现在的高价只是尚未落地的强赎预期"
            }
        }
    }
    rank?.let { r ->
        val riskMax = BondThresholds.ratingRank(BondThresholds.RATING_RISK_MAX)!!
        if (r <= riskMax) {
            riskReasons += "评级 ${input.rating!!.uppercase()} 已跌到 ${BondThresholds.RATING_RISK_MAX} 及以下（兑付能力存疑）"
        }
    }
    input.scaleYi?.let { s ->
        if (s < BondThresholds.SCALE_MIN_YI) {
            riskReasons += "剩余规模 ${f2(s)} 亿已低于 ${f2(BondThresholds.SCALE_MIN_YI)} 亿（盘子太小，买卖容易砸出价差）"
        }
    }
    input.yearsLeft?.let { y ->
        if (y < BondThresholds.YEARS_RISK) {
            riskReasons += "剩余期限 ${f2(y)} 年已不足 ${f2(BondThresholds.YEARS_RISK)} 年（临近到期/停止交易）"
        }
    }
    if (riskReasons.isNotEmpty()) return verdict(BondTier.RISK, riskReasons)

    val reasons = mutableListOf<String>()

    // ── 2. DEEP_VALUE：双低值够低 + 评级够好（两条都要有，缺一条就不判）──────
    if (doubleLow != null && rank != null) {
        val deepRank = BondThresholds.ratingRank(BondThresholds.RATING_DEEP_MIN)!!
        if (doubleLow <= BondThresholds.DOUBLE_LOW_DEEP && rank >= deepRank) {
            reasons += "双低值 ${f2(doubleLow)} ≤ ${f2(BondThresholds.DOUBLE_LOW_DEEP)}" +
                "（价格 ${f2(input.price!!)} + 溢价率 ${f2(input.premiumPct!!)} 点）"
            reasons += "评级 ${input.rating!!.uppercase()} 不低于 ${BondThresholds.RATING_DEEP_MIN}"
            input.bondFloor?.let { floor ->
                if (input.price!! > floor) {
                    reasons += "债底 ${f2(floor)} 元，现价高出 ${f2(input.price!! - floor)} 元"
                }
            }
            return verdict(BondTier.DEEP_VALUE, reasons)
        }
    }

    // ── 3. STOCK_LIKE：低溢价 + 价格够高（跟涨为主）──────────────────────
    val p = input.price
    val prem = input.premiumPct
    if (p != null && prem != null &&
        prem < BondThresholds.PREMIUM_STOCK_LIKE && p > BondThresholds.PRICE_STOCK_LIKE
    ) {
        reasons += "溢价率 ${f2(prem)}% 低于 ${f2(BondThresholds.PREMIUM_STOCK_LIKE)}%，价格 ${f2(p)} 元高于 ${f2(BondThresholds.PRICE_STOCK_LIKE)} 元"
        reasons += if (prem < 0.0) {
            "溢价率为负（转股有折价），价格基本跟着正股走"
        } else {
            "涨跌主要看正股，债底保护很薄"
        }
        input.stockPct?.let { reasons += "正股当日 ${pct2(it)}" }
        input.redeemDays?.let { d ->
            if (d > 0) {
                reasons += "已在强赎计数 ${d}/${BondThresholds.REDEEM_REQUIRED_DAYS} 天（未过半，先提示）"
            }
        }
        return verdict(BondTier.STOCK_LIKE, reasons)
    }

    // ── 4. BALANCED：兜底（含"双低值在 150–170 之间"与"缺关键字段"两种情况）──
    when {
        doubleLow == null -> {
            reasons += "缺价格或溢价率，算不出双低值 —— 按中性档处理"
        }
        doubleLow <= BondThresholds.DOUBLE_LOW_BALANCED -> {
            reasons += "双低值 ${f2(doubleLow)} 落在 ${f2(BondThresholds.DOUBLE_LOW_DEEP)}–" +
                "${f2(BondThresholds.DOUBLE_LOW_BALANCED)} 之间（既不便宜也不算贵）"
        }
        else -> {
            reasons += "双低值 ${f2(doubleLow)} 高于 ${f2(BondThresholds.DOUBLE_LOW_BALANCED)}" +
                "（债底保护和股性两头都不占）"
        }
    }
    if (doubleLow != null && rank == null) {
        reasons += "评级缺失，无法确认是否满足双低的评级要求"
    } else if (doubleLow != null && rank != null && doubleLow <= BondThresholds.DOUBLE_LOW_DEEP) {
        reasons += "双低值虽低（${f2(doubleLow)}），但评级 ${input.rating!!.uppercase()} 低于 " +
            "${BondThresholds.RATING_DEEP_MIN}，不按双低处理"
    }
    input.yearsLeft?.let { y ->
        if (y < BondThresholds.YEARS_WARN) {
            reasons += "剩余期限 ${f2(y)} 年偏短（<${f2(BondThresholds.YEARS_WARN)} 年）"
        } else {
            // 中性档也要给出"为什么没被判风险"的数字，否则卡片上只剩一句区间说明。
            reasons += "剩余期限 ${f2(y)} 年（不低于 ${f2(BondThresholds.YEARS_RISK)} 年，不触发期限风险）"
        }
    }
    return verdict(BondTier.BALANCED, reasons)
}

/**
 * 卡片正文的一句话理由（[BondVerdict.headline]）。
 *
 * 为什么单独成函数：卡片上只留一句，而 [classify] 的 `reasons` 是给"展开详情"看的逐条技术依据。
 * 两者都带数字，但一句话要有**主次** —— 先说最要紧的那个数，再说它意味着什么。
 *
 * 禁止出现的词（探针里有断言）：买入 / 卖出 / 推荐 / 可买 / 建议 / 抄底。
 * 我们要说的是"这是什么"，不是"你该怎么做"。
 */
private fun headlineFor(tier: BondTier, input: BondInputs, doubleLow: Double?): String = when (tier) {
    BondTier.RISK -> riskHeadline(input)
    BondTier.DEEP_VALUE -> {
        val p = input.price
        val prem = input.premiumPct
        val rating = input.rating
        if (doubleLow != null && p != null && prem != null && rating != null) {
            "双低值 ${f2(doubleLow)}（价格 ${f2(p)} + 溢价率 ${f2(prem)} 点）、评级 ${rating.uppercase()}：" +
                "低价低溢价，往下跌时有债底与转股价两条托底"
        } else {
            "双低值 ${doubleLow?.let { f2(it) } ?: BondThresholds.MISSING_MARK}：低价低溢价，往下有债底托着"
        }
    }
    BondTier.STOCK_LIKE -> {
        val p = input.price
        val prem = input.premiumPct
        val stockPart = input.stockPct?.let { "，正股当日 ${pct2(it)}" } ?: ""
        "溢价率 ${prem?.let { f2(it) } ?: BondThresholds.MISSING_MARK}%、价格 " +
            "${p?.let { f2(it) } ?: BondThresholds.MISSING_MARK} 元：涨跌基本跟着正股走，债底保护很薄$stockPart"
    }
    BondTier.BALANCED -> when {
        doubleLow == null -> "缺价格或溢价率，双低值算不出（${BondThresholds.MISSING_MARK}）：按中性档处理，" +
            "不给「偏贵/偏便宜」的结论"
        doubleLow <= BondThresholds.DOUBLE_LOW_BALANCED -> "双低值 ${f2(doubleLow)} 落在 " +
            "${f2(BondThresholds.DOUBLE_LOW_DEEP)}–${f2(BondThresholds.DOUBLE_LOW_BALANCED)} 之间：既不便宜也不算贵"
        else -> "双低值 ${f2(doubleLow)} 高于 ${f2(BondThresholds.DOUBLE_LOW_BALANCED)}：" +
            "债底保护与股性两头都不占"
    }
}

/** RISK 的一句话：先说"为什么这条被标风险"，最后给一句人话解释。 */
private fun riskHeadline(input: BondInputs): String {
    val p = input.price
    val days = input.redeemDays
    val rank = BondThresholds.ratingRank(input.rating)
    // 顺序与 classify 里的判定一致：强赎 > 评级 > 规模 > 期限
    if (p != null && days != null && p > BondThresholds.PRICE_REDEEM_RISK &&
        days >= BondThresholds.REDEEM_RISK_DAYS
    ) {
        // 不写「已满足 N/15 天」：集思录免费接口的 redeem_count 恒为 null（游客只给前 30 条 +

        return "价格 ${f2(p)} 元已在强赎观察区：" +
            "便宜的报价是假的，一旦公告强赎会向 100.00 元面值收敛"
    }
    if (rank != null && input.rating != null) {
        val riskMax = BondThresholds.ratingRank(BondThresholds.RATING_RISK_MAX) ?: 0
        if (rank <= riskMax) {
            return "评级 ${input.rating.uppercase()}（不高于 ${BondThresholds.RATING_RISK_MAX}）：" +
                "兑付能力存疑，价格再低也可能换不回本金"
        }
    }
    input.scaleYi?.let { s ->
        if (s < BondThresholds.SCALE_MIN_YI) {
            return "剩余规模 ${f2(s)} 亿（低于 ${f2(BondThresholds.SCALE_MIN_YI)} 亿）：" +
                "盘中常常几手就算大单，进出都会被价差咬一口"
        }
    }
    input.yearsLeft?.let { y ->
        if (y < BondThresholds.YEARS_RISK) {
            return "剩余期限 ${f2(y)} 年（不足 ${f2(BondThresholds.YEARS_RISK)} 年）：" +
                "临近到期，价格会向赎回价收敛"
        }
    }
    return "多条尾部风险叠加：${input.price?.let { "价格 ${f2(it)} 元" } ?: "价格缺数据"}"
}
