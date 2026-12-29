package com.ceres.data.localdb

import com.ceres.data.clock.MarketClock


object BarsFreshness {

    /**
     * 当日 K 线在收盘后多久才算"定稿"：A 股收盘分钟 + `settleMinutes`（5，留给收盘竞价撮合与
     * 交易所推送延迟）。从 `MarketProfile` 派生，不再写死 15:05（2026-12-28 1-7）。
     */
    val SETTLE_MINUTES: Int = MarketClock.profile(MarketClock.ClockMarket.CN).let { it.lastCloseMinute + it.settleMinutes }

    /**
     * 重叠区间比价容差：同一天的收盘价，本地与服务器差超过这个比例，就认为**不是同一套复权口径**
     * （或者服务器修正过数据），此时必须整份重拉。
     *
     * 0.5% 是刻意选的：正常的价格修正（比如更正一笔错误成交）极少超过 0.5%，
     * 而前复权/后复权切换、除权除息会让整段历史整体平移，通常远超 0.5%。
     */
    const val REBASE_TOLERANCE = 0.005

    /**
     * 该拿本地这份数据怎么办。
     *
     * 只有四种，且互斥——刻意不给"部分补 + 部分重拉"这种模糊态：
     * 一旦发现口径不一致，整份重拉比"修一半"便宜（1600 根也就 35KB）。
     */
    enum class Action {
        /** 本地已经是最新的（含"今天盘中的那根已经在了"）。不用发请求。 */
        UP_TO_DATE,

        /** 只在尾部追加：从 [Verdict.fromDay] 开始拉 [Verdict.missingDays] 根即可。 */
        APPEND,

        /** 整份重拉：本地没有、复权口径变了、或本地数据比服务器还新（换过复权参数）。 */
        FULL_RELOAD,

        /**
         * **只更新复权因子**，K 线不动。
         *
         * 用于"盘上存的是原始价"（`FLAG_ADJ_RAW`）的 pack：K 线本身已经到最新，
         * 只是除权之后因子表还没跟上。这时**一根 K 线都不该重拉**，
         * 只需补因子行（几十字节），这正是"复权与行情分离"要省掉的那 183MB。
         */
        FETCH_FACTORS,

        /** 这个周期不该进本地库（分钟线走 MinuteVault 的当日 + 250 日窗口）。 */
        NOT_APPLICABLE,
    }

    /**
     * 判定结果。
     *
     * @param missingDays 需要补的**自然日跨度**（不是交易日数）。TDX 的 `count` 参数要的是"根数"，
     *   用自然日跨度当上界是安全的：交易日 ≤ 自然日，多要几根不会有副作用（下面 +[SLACK_BARS]）。
     * @param fromDay 需要补的起点（含），日序号；[Action.UP_TO_DATE]/[Action.NOT_APPLICABLE] 时为 -1。
     * @param partialToday 本地最后一根是否是"今天、但还没到 [SETTLE_MINUTES]"，即未定稿的当日线。
     * @param keepLocalTail 补数据时是否要**覆盖**本地最后一根（今天是交易日且已开盘，昨天存的那根今天可能变了）。
     */
    data class Verdict(
        val action: Action,
        val missingDays: Int,
        val fromDay: Int,
        val partialToday: Boolean,
        val keepLocalTail: Boolean,
        val reason: String,
    ) {
        /** 实际该向服务器要的根数（自然日跨度 + 余量，且不超过 TDX 单次上限 800）。 */
        val fetchBars: Int
            get() = when (action) {
                Action.APPEND -> (missingDays + SLACK_BARS).coerceIn(1, MAX_BARS_PER_REQUEST)
                Action.FULL_RELOAD -> MAX_BARS_PER_REQUEST
                Action.FETCH_FACTORS -> 0 // 只补因子，不拉 K 线
                else -> 0
            }
    }

    /** 追加时多要几根：节假日/停牌会让"自然日跨度"对不上，多要几根由 [merge] 去重。 */
    const val SLACK_BARS = 5

    /** TDX `klines` 单次最多 800 根（实测请求 1800 会被截断）。 */
    const val MAX_BARS_PER_REQUEST = 800

    /**
     * 判定。
     *
     * @param period TDX 周期码：0/1/2/3/7/8=分钟类，4=日，5=周，6=月，10=季，11=年
     * @param lastLocalDay 本地已有的最后一天（日序号，-1 表示没有）
     * @param expectedSettledDay 最近一个"已定稿"的交易日（日序号）。由 [expectedSettledDay] 算，
     *   调用方负责（它需要日历/网络）；这里只做比较，保证本函数可表驱动测试。
     * @param adjust 复权口径（[LocalDbFormat.ADJUST_NONE]/[LocalDbFormat.ADJUST_QFQ]/[LocalDbFormat.ADJUST_HFQ]）
     * @param clock 市场时钟（用它的日期与分钟数判断"今天是否已定稿"）
     */
    fun judge(
        period: Int,
        lastLocalDay: Int,
        expectedSettledDay: Int,
        adjust: Int,
        clock: MarketClock.ClockNow,
        localAdjust: Int = adjust,
        /**
         * 盘上是不是**原始价**（[LocalDbFormat.FLAG_ADJ_RAW]）。true 时价格不随除权作废，
         * 只有因子表需要维护 —— 这是新语义；老 pack 传 false 走原来的整份重拉。
         */
        rawStore: Boolean = false,
        /**
         * 因子表**已同步到哪一天**（日序号，-1 = 不知道）。
         *
         * **不是**"最后一个事件日"：事件发生时间永久早于今天，拿它比会永远判落后
         * （实测：每次 `bars()` 都白打两条补因子请求，A 档判据直接失效）。
         */
        factorLastDay: Int = -1,
    ): Verdict {
        // 1) 分钟线不进本地库：1 只 5 年 1 分钟 ≈ 30 万根 = 7.8MB，全 A 44GB，且 MinuteVault 已覆盖当日+250 日。
        if (period in MINUTE_PERIODS) {
            return Verdict(Action.NOT_APPLICABLE, 0, -1, false, false, "分钟线不进本地库，走 MinuteVault")
        }

        val today = LocalDbFormat.dayOf(clock.date)

        // 2) 本地没有 → 整份拉。注意这里不算"只补 N 天"：没有尾巴就没法判断复权口径，也没有可续的锚点。
        if (lastLocalDay < 0) {
            return Verdict(Action.FULL_RELOAD, 0, -1, false, false, "本地没有这只票的该周期数据")
        }


        if (adjust != localAdjust) {
            return Verdict(
                Action.FULL_RELOAD, 0, -1, false, false,
                "复权口径不一致：本地=${adjustName(localAdjust)} 请求=${adjustName(adjust)}",
            )
        }

        // 4) 本地比"已定稿的最近交易日"还新：说明本地存了今天（盘中）那根。
        //    今天是否定稿决定它是"已最新"还是"要重取这一根"。
        val settled =
            if (clock.isTradeDay && clock.minutes >= SETTLE_MINUTES) maxOf(expectedSettledDay, today)
            else expectedSettledDay
        val partial = clock.isTradeDay && lastLocalDay >= today && clock.minutes < SETTLE_MINUTES

        if (lastLocalDay > settled) {
            // 只可能发生在"盘中先存了今天"但收盘还没到（或日历把今天算成非交易日，而服务器给了今天）。
            return Verdict(
                Action.UP_TO_DATE, 0, -1, true, true,
                "本地含未定稿的 ${LocalDbFormat.dateOf(lastLocalDay)}（${clock.hhmm} 未到 ${SETTLE_MINUTES / 60}:05）",
            )
        }

        // 5) 周/月/季/年线的"最后一根"天然是本周期未完成的。判据换成"本地这根属不属于当前周期"：
        //    同周期 → 不必拉（当天盘中由行情刷新管）；跨周期 → 只需补 1~2 根。
        if (period in LONG_PERIODS) {
            if (bucketOf(lastLocalDay, period) >= bucketOf(settled, period)) {
                return Verdict(
                    Action.UP_TO_DATE, 0, -1, true, true,
                    "${periodName(period)}线：本地最后一根已属当前周期（${LocalDbFormat.dateOf(lastLocalDay)}），无需补",
                )
            }
            return Verdict(
                Action.APPEND, settled - lastLocalDay, lastLocalDay + 1, false, true,
                "${periodName(period)}线跨周期：本地到 ${LocalDbFormat.dateOf(lastLocalDay)}，补到 ${LocalDbFormat.dateOf(settled)}",
            )
        }

        // 5.5) 原始价口径：K 线已最新 → 先看因子表要不要更新（除权后 K 线一根都不用动）。
        //      这就是"复权与行情分离"的收益点：以前这里会判 FULL_RELOAD，现在只判 FETCH_FACTORS。
        if (rawStore && lastLocalDay >= settled && factorLastDay < settled) {
            return Verdict(
                Action.FETCH_FACTORS, 0, factorLastDay + 1, partial, false,
                "K 线已到 ${LocalDbFormat.dateOf(settled)}，但因子只到 ${LocalDbFormat.dateOf(factorLastDay)}（原始价口径，只需补因子）",
            )
        }

        // 6) 日线：本地到 settled 就算最新；否则只补尾巴。
        if (lastLocalDay >= settled) {
            return Verdict(
                Action.UP_TO_DATE, 0, -1, partial, partial,
                if (partial) "日线含今天（${clock.hhmm}，未定稿）" else "日线已到最近的已定稿交易日 ${LocalDbFormat.dateOf(settled)}",
            )
        }
        return Verdict(
            Action.APPEND,
            missingDays = settled - lastLocalDay,
            fromDay = lastLocalDay + 1,
            partialToday = false,
            keepLocalTail = true, // 本地最后一根当天可能被服务器修正过，重取一次最省心
            reason = "日线缺 ${settled - lastLocalDay} 个自然日：本地 ${LocalDbFormat.dateOf(lastLocalDay)} → 定稿 ${LocalDbFormat.dateOf(settled)}",
        )
    }

    /**
     * 最近一个"已定稿"的交易日（日序号）。今天已过 [SETTLE_MINUTES] 且是交易日 → 今天；
     * 否则往前找最近一个交易日（最多回溯 [MAX_LOOKBACK_DAYS] 天，长假 11 天足够）。
     *
     * 用 [MarketClock.isTradeDay]（同步、只查内存：交易所日历缓存 → 内置节假日表 → 周末），
     * 因此**不产生网络请求**；但表外年份是"按周末猜"的，所以返回时把来源一起给出（见 [Settled]）。
     */
    fun expectedSettledDay(clock: MarketClock.ClockNow): Settled {
        val today = LocalDbFormat.dayOf(clock.date)
        val todaySettled = clock.isTradeDay && clock.minutes >= SETTLE_MINUTES
        var day = if (todaySettled) today else today - 1
        var source = MarketClock.DaySource.EXCHANGE
        var back = 0
        while (back < MAX_LOOKBACK_DAYS) {
            val text = LocalDbFormat.dateOf(day)
            if (MarketClock.isTradeDay(text)) {
                source = MarketClock.tradeDaySource(text)
                return Settled(day, source, todaySettled)
            }
            day--
            back++
        }
        // 回溯不到（理论上只有日历整段缺失才会发生）：把昨天当定稿，宁可多重拉一轮。
        return Settled(today - 1, MarketClock.DaySource.WEEKDAY_FALLBACK, false)
    }

    /**
     * 已定稿交易日 + 它的可信度来源。
     *
     * @param todayIncluded 今天本身是否算"定稿"（15:05 之后且是交易日）
     */
    data class Settled(val day: Int, val source: MarketClock.DaySource, val todayIncluded: Boolean)

    /** 长假最长 11 天（春节），留到 30 天足够。 */
    const val MAX_LOOKBACK_DAYS = 30

    // ---------------------------------------------------------------- 合并（只补增量）

    /**
     * 合并结果。
     *
     * @param rebase 发现**复权基准变了**（重叠区间价格整体偏移），调用方必须整份重拉。
     * @param overlap 重叠了几根（用于日志/断言）
     * @param maxShift 重叠区间里最大的相对价差（rebase 的判据）
     */
    data class Merge(
        val bars: List<com.ceres.data.Bar>,
        val rebase: Boolean,
        val overlap: Int,
        val maxShift: Double,
    )

    /**
     * 把新拉的一小段接到本地尾巴上。
     *
     * 关键在**复权自检**：TDX 的 `adjust=1`（前复权）在每次除权除息后会重算全部历史，
     * 于是"昨天存的 1450.00"会变成"今天的 1402.93"。只看日期是发现不了的（日期一根没少），
     * 必须靠重叠区间比价：同一交易日的收盘价差超过 [REBASE_TOLERANCE] 就认定口径变了 → 整份重拉。
     *
     * 这也是为什么判据不依赖"复权基准日"这种元数据：TDX 协议里**没有**直接的除权日/复权因子命令
     * （AxData 的 `stock_adj_factor` 属于 tdx-ext，需要本地 TDX 安装目录，纯网络做不到）。
     * 重叠比价是"用数据自己证明口径"，不需要额外请求，也不怕服务器偷偷修数据。
     */
    fun merge(
        local: List<com.ceres.data.Bar>,
        fresh: List<com.ceres.data.Bar>,
        /**
         * 周期码（与 TDX `0x052D` 一致）：**周/月/季/年必须传**，否则同一根线会被当成两根。
         *
         * 实测依据（2026-11-25 01:3x，最近交易日 11-24）：`klt=102` 末根 `date=2026-11-24`、
         * `klt=103` 末根 `date=2026-11-24` —— 服务端给"进行中的周/月线"标的是**最近交易日**，
         * 不是本周/本月最后一天。按 `date` 做键的话，今天合并成一根 11-24、
         * 明天同一根就变成 11-25，于是**同一周/同一月里攒出两根**，图上就是一段假跳空 +
         * 均线整体错位。所以长周期一律按"日历桶号"做键（[bucketOf]），短周期才按日期。
         */
        period: Int = 4,
    ): Merge {
        if (local.isEmpty()) return Merge(fresh.sortedBy { it.date }, false, 0, 0.0)
        if (fresh.isEmpty()) return Merge(local, false, 0, 0.0)

        // 键：长周期用桶号（同一周/月/季/年 → 同一键），其它用日期原串
        fun keyOf(b: com.ceres.data.Bar): String =
            if (period in LONG_PERIODS) "b${bucketOf(LocalDbFormat.dayOf(b.date), period)}" else b.date

        val byDate = HashMap<String, com.ceres.data.Bar>(local.size + fresh.size)
        for (b in local) byDate[keyOf(b)] = b

        var overlap = 0
        var maxShift = 0.0
        for (b in fresh) {
            val k = keyOf(b)
            val old = byDate[k]
            if (old == null) {
                // 新日期：直接并进去。**这一步曾经漏了**（只在重叠分支写回），
                // 结果"追加"变成"什么都不加"，探针里表现为 size 不增、末根还是旧的。
                byDate[k] = b
                continue
            }
            overlap++
            val base = if (old.close > 0) old.close else continue
            val shift = kotlin.math.abs(b.close - old.close) / base
            if (shift > maxShift) maxShift = shift
            // 新数据覆盖旧的（同一天/同一桶服务器更新过，以服务器为准）
            byDate[k] = b
        }

        if (overlap > 0 && maxShift > REBASE_TOLERANCE) {
            // 发现口径不一致就别合并：拼出来的线会在除权日出现一个假缺口。
            return Merge(local, true, overlap, maxShift)
        }

        val merged = byDate.values.sortedBy { it.date }
        if (merged.size < local.size) {
            // 理论上不会发生（只覆盖不删）；真发生了说明本地有更早的、fresh 里没有——保留它们。
            return Merge(merged, false, overlap, maxShift)
        }
        return Merge(merged, false, overlap, maxShift)
    }

    // ---------------------------------------------------------------- 小工具

    private val MINUTE_PERIODS = setOf(0, 1, 2, 3, 7, 8, 9, 13)

    /** 周/月/季/年（TDX 周期码 5/6/10/11）。 */
    private val LONG_PERIODS = setOf(5, 6, 10, 11)

    /**
     * 某一根"周/月/季/年线"的桶号：同一根线 → 同一桶号。
     *
     * 为什么不用 `day / 7`、`day / 31` 这种粗粒度除法：我第一版就是这么写的，
     * 月线在"本地 10-31 / 最近 11-23"时算出同一个桶（days/31 相等），判成"已最新"，
     * 于是**月线永远不补**。桶必须按真实日历切：周按周一、月按年月、季按年季、年按年。
     */
    private fun bucketOf(day: Int, period: Int): Int {
        if (day < 0) return -1
        return when (period) {
            5 -> {
                // java 的星期：1=周一 … 7=周日；日序号 0 = 2000-01-01 = 周六。
                val dow = ((day + 6) % 7 + 7) % 7 + 1
                day - (dow - 1)
            }
            6 -> {
                val text = LocalDbFormat.dateOf(day)
                text.take(4).toInt() * 12 + (text.substring(5, 7).toInt() - 1)
            }
            10 -> {
                val text = LocalDbFormat.dateOf(day)
                text.take(4).toInt() * 4 + (text.substring(5, 7).toInt() - 1) / 3
            }
            else -> LocalDbFormat.dateOf(day).take(4).toInt()
        }
    }

    private fun periodName(period: Int): String = when (period) {
        5 -> "周"
        6 -> "月"
        10 -> "季"
        11 -> "年"
        else -> "日"
    }

    private fun adjustName(adjust: Int): String = when (adjust) {
        LocalDbFormat.ADJUST_NONE -> "不复权"
        LocalDbFormat.ADJUST_QFQ -> "前复权"
        LocalDbFormat.ADJUST_HFQ -> "后复权"
        else -> "口径$adjust"
    }
}
