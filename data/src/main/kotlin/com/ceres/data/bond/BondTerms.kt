package com.ceres.data.bond
import com.ceres.data.units.FastDouble


object BondTerms {

    /**
     * 票息阶梯（年利率 %），从 `INTEREST_RATE_EXPLAIN` 抽。
     *
     * 原文样例（113062 常银转债）：
     * `本次发行的可转债票面利率设定为:第一年0.20%、第二年0.40%、第三年0.70%、第四年1.00%、第五年1.30%、第六年1.80%。`
     * → `[0.20, 0.40, 0.70, 1.00, 1.30, 1.80]`
     *
     * 顺序按"第 N 年"里的 **N 排序**，不是按出现顺序（见过倒序写的公告）。
     * 抽不到任何一年 → 空列表（调用方据此判"没有票息数据"，而不是按 0 计息）。
     */
    fun couponRates(explain: String): List<Double> {
        if (explain.isBlank()) return emptyList()
        val byYear = LinkedHashMap<Int, Double>()
        val re = Regex("第([一二三四五六七八九十0-9]{1,3})年\\s*([0-9]+(?:\\.[0-9]+)?)\\s*%")
        for (m in re.findAll(explain)) {
            val year = chineseNumber(m.groupValues[1]) ?: continue
            val rate = FastDouble.parse(m.groupValues[2]) ?: continue
            if (year in 1..30 && rate in 0.0..20.0) byYear[year] = rate
        }
        if (byYear.isEmpty()) return emptyList()
        val maxYear = byYear.keys.max()
        // 缺年（公告只写"第 1–3 年"之类）时按相邻值补，而不是整条丢弃：少一年只影响一年的利息
        return (1..maxYear).map { y -> byYear[y] ?: byYear[y - 1] ?: byYear.values.first() }
    }

    /**
     * 到期赎回价（占面值 %），从 `REDEEM_CLAUSE` 抽。
     *
     * 原文样例：`...公司将以本次发行的可转债债券面值的107%(含最后一期年度利息)的价格向投资者赎回...` → `107.0`
     *
     * 注意括号里那句"含最后一期年度利息"：**107 里已经含了最后一年票息**，算 YTM 时末期现金流
     * 就是 `面值 × 107%`，不能再额外加一次最后一年利息（加了会把 YTM 算高 0.3–0.6pp）。
     */
    fun maturityRedeemPct(redeemClause: String): Double? {
        if (redeemClause.isBlank()) return null
        val re = Regex("面值的\\s*([0-9]{2,3}(?:\\.[0-9]+)?)\\s*%")
        val v = FastDouble.parse(re.find(redeemClause)?.groupValues?.get(1)) ?: return null
        return if (v in 100.0..150.0) v else null
    }

    /**
     * 强赎条款的计数规则，从 `REDEEM_CLAUSE` 抽。
     *
     * 原文样例（113050 南银转债，注意**条款里是中文数字**）：
     * `如果公司A股股票连续三十个交易日中至少有十五个交易日的收盘价格不低于当期转股价格的130%(含130%)`
     * → `RedeemRule(totalDays = 30, needDays = 15, thresholdPct = 130)`
     *
     * 三条硬规矩：
     *  1) **不写死 15/30**：抽不到就 `null`，调用方把"已满足天数"标 `known=false`；
     *  2) 第一个数是"窗口长度"，第二个是"满足几天"，阈值是紧随其后的百分数；
     *  3) 全角括号、顿号、空格都要容忍（公告排版五花八门）。
     */
    fun redeemRule(redeemClause: String): RedeemRule? {
        if (redeemClause.isBlank()) return null
        val text = redeemClause.replace('（', '(').replace('）', ')')
        // 窗口：连续 N 个交易日
        val windowRe = Regex("(?:连续|任意)\\s*([一二三四五六七八九十0-9]{1,3})\\s*个?交易日")
        val windowMatch = windowRe.find(text) ?: return null
        val window = windowMatch.groupValues.getOrNull(1)?.let(::chineseNumber) ?: return null
        // 满足：N 个交易日（"至少有 N 个交易日"）——只在窗口那句**之后**找，避免把窗口长度当成需要天数
        val needRe = Regex("(?:至少|不少于|满足)?\\s*([一二三四五六七八九十0-9]{1,3})\\s*个交易日")
        val after = text.substring(minOf(windowMatch.range.last + 1, text.length))
        val need = needRe.find(after)?.groupValues?.get(1)?.let(::chineseNumber) ?: return null
        // 阈值：转股价格的 130%
        val pctRe = Regex("转股价格的\\s*([0-9]{2,3})\\s*%")
        val pct = pctRe.find(after)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        if (window !in 2..60 || need !in 1..window || pct !in 100..300) return null
        return RedeemRule(totalDays = window, needDays = need, thresholdPct = pct)
    }

    /** 中文数字（一到九十九）→ Int；已经是阿拉伯数字的直接返回。只支持条款里会出现的范围。 */
    fun chineseNumber(s: String): Int? {
        val t = s.trim()
        if (t.isEmpty()) return null
        t.toIntOrNull()?.let { return it }
        val digits = mapOf(
            '零' to 0, '一' to 1, '二' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
        )
        if (t == "十") return 10
        val idx = t.indexOf('十')
        if (idx < 0) return digits[t.singleOrNull() ?: return null]
        val tens = if (idx == 0) 1 else digits[t[0]] ?: return null
        val ones = if (idx == t.lastIndex) 0 else digits[t[idx + 1]] ?: return null
        return tens * 10 + ones
    }
}

/**
 * 强赎计数规则（来自条款原文）。
 *
 * @param totalDays 窗口长度（"连续 N 个交易日"里的 N）
 * @param needDays 触发需要的天数（"至少有 M 个交易日"里的 M）
 * @param thresholdPct 阈值百分数（"转股价格的 130%"里的 130）
 */
data class RedeemRule(val totalDays: Int, val needDays: Int, val thresholdPct: Int) {
    fun text(): String = "连续 $totalDays 个交易日中至少 $needDays 日 ≥ 转股价的 $thresholdPct%"
}
