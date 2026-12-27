package com.ceres.data.tdx

/**
 * 资金流口径：把当日逐笔成交（`0x0FC5`）按**单笔金额**分档，算主力/超大单净额与几组比率。
 *
 * 为什么放在 tdX 源层而不是 Repository 里：
 *  · 这是**纯函数**（进 [TdxTrade] 列表、出数字），没有网络也没有缓存。放在这里，
 *    探针可以直接喂 10 条假逐笔验算，也可以喂真数据对账，不需要连服务器；
 *  · 东方财富/同花顺的资金流是**交易所口径**（按委托单大小分档，含撤单），
 *    我们这条是**成交口径近似**（按成交笔金额分档）——两者数字不会完全一致，
 *    所以口径必须写在能看见的地方，不能埋在某次 HTTP 调用后面。
 *
 * 分档阈值（元，单笔成交额 = 价 × 量 × 100）：
 *  · 超大单 ≥ 100 万（主力的一部分，也是"机构在动手"的常用阈值）
 *  · 大单   ≥ 20 万
 *  · 中单   ≥ 4 万
 *  · 小单   其余（散户）
 * 主力 = 超大单 + 大单，与东财 `f62`（主力净流入）的定义同构，但分档依据不同（见上）。
 *
 * 方向：`TdxTrade.status` 0=主动买、1=主动卖、2=中性（集合竞价/盘后）；中性单**不计入净额**，
 * 但计入成交额——把它算成买或卖会让收盘竞价那一笔（常是全天最大单）决定净流入的正负。
 */
object TdxFlow {


    const val SUPER_AMOUNT = 1_000_000.0
    const val LARGE_AMOUNT = 200_000.0
    const val MID_AMOUNT = 40_000.0

    /**
     * 分档汇总结果。
     *
     * 字段顺序按"从大到小"排，和界面上资金流条形的顺序一致，避免调用方来回映射。
     * 所有金额单位都是**元**；[mainPct]/[superRatio]/[buyRatio] 是**百分比**（0~100），
     * 不是 0~1 的小数——这条在接 UI 时最容易错一代十。
     */
    data class Buckets(
        /** 超大单净额（买 − 卖），元，可正可负。 */
        val superNet: Double,
        /** 大单净额，元。 */
        val largeNet: Double,
        /** 中单净额，元。 */
        val midNet: Double,
        /** 小单净额，元。 */
        val smallNet: Double,
        /** 主动买 + 主动卖的总成交额，元（中性单不计入）。 */
        val activeAmount: Double,
        /** 主动买成交额，元。 */
        val buyAmount: Double,
        /** 主动卖成交额，元。 */
        val sellAmount: Double,
        /** 主动买成交量，手。 */
        val buyLots: Long = 0L,
        /** 主动卖成交量，手。 */
        val sellLots: Long = 0L,
        /** 一共用了几笔逐笔（含中性单），用于判断"服务端是不是只给了最近 1800 笔"。 */
        val trades: Int,
        /** 逐笔里出现的最晚分钟数（距 0 点的分钟），用于判断数据新鲜度。 */
        val lastMinute: Int,
    ) {
        /** 主力净额 = 超大单 + 大单（与东财"主力净流入"同构）。 */
        val mainNet: Double get() = superNet + largeNet

        /**
         * 主力净占比（%）= 主力净额 ÷ 主动成交额。
         *
         * 分母用**主动成交额**而不是全天成交额：中性单（收盘竞价）进来会把分母撑大、
         * 把占比稀释成 0.x%，而主力根本没参与那笔撮合。
         */
        val mainPct: Double get() = if (activeAmount > 0.0) mainNet / activeAmount * 100.0 else 0.0

        /** 超大单净占比（%），口径同上。 */
        val superRatio: Double get() = if (activeAmount > 0.0) superNet / activeAmount * 100.0 else 0.0

        /**
         * 主买/主卖比 = 主动买额 ÷ 主动卖额。
         *
         * 卖额为 0 时返回 `Double.POSITIVE_INFINITY` 而不是 0 或 1：
         * "只有买没有卖"和"买卖各一半"是两件事，返回 0 会让界面显示成完全没有买盘。
         * 调用方渲染前应判 `isFinite()`。
         */
        val buyRatio: Double get() = if (sellAmount > 0.0) buyAmount / sellAmount else Double.POSITIVE_INFINITY

        /**
         * 主买/主卖**量**比（手比手）。
         *
         * 与 [buyRatio]（金额比）分开给：短线档规格书写的是"主买量/主卖量"，
         * 而金额比会被高价股的单价放大（同样是 1 手，茅台 14 万、平安 1200 元）。
         * 两个数都留，让调用方按口径取，别在这里替调用方选一个。
         */
        val buyRatioByLots: Double get() = if (sellLots > 0L) buyLots.toDouble() / sellLots else Double.POSITIVE_INFINITY
    }


    data class Snapshot(
        /** 主力净占比（%），分母是主动成交额。 */
        val mainPct: Double,
        /** 超大单净额（元，正=净流入）。 */
        val superNet: Double,
        /** 主力净额（元）= 超大单 + 大单。 */
        val mainNet: Double,
        /** 近 5 分钟主力净增量（元），锚点=最后一笔有方向的成交。 */
        val flow5m: Double,
        /** 主买/主卖金额比。 */
        val buyRatio: Double,
        /** 超大单净占比（%）。 */
        val superRatio: Double,
        /** 主买/主卖量比（手）。 */
        val buyRatioByLots: Double,
        /** 逐笔笔数与最后成交分钟，便于调用方判"数据到哪一分钟"。 */
        val trades: Int,
        /**
         * `flow5m` 窗口（锚点往前 5 分钟）内的**主动成交额**（元）。
         *
         * 用途：自检"近 5 分钟主力净额不可能超过这 5 分钟里主动成交的总额"——
         * 这是数学上的硬约束，违反了只能是翻页/锚点错了。
         */
        val flow5mWindowAmount: Double,
        /** 最后一笔成交的分钟数（**含**盘后固定价格交易，用于判断数据新鲜度）。 */
        val lastMinute: Int,
        /** 最后一笔**有方向**（主动买/卖）成交的分钟数；`flow5m` 的锚点就是它。 */
        val lastDirectionalMinute: Int,
        /**
         * 当日**正常交易时段**最后一笔成交的分钟数（含中性单，**不含**盘后固定价格交易）。
         *
         * 契约里的 `lastMinute` 用它：A 股 14:57~15:00 是收盘集合竞价，那一笔打印出来是
         * **中性单**（status=2），按"有方向"取会停在 14:56，界面就会标"数据到 14:56"；
         * 而 15:25 那笔盘后固定价格交易（status=5）根本不是当日行情，算进去会标"数据到 15:25"。
         * 两个都不对，所以单独按"时段"取：status != 5 的最大分钟数。
         */
        val lastSessionMinute: Int,
        /** 逐笔合计成交额（元），用来和快照成交额对账（覆盖率 <95% 说明只拿到一页）。 */
        val tradedAmount: Double,
    )

    /** 一次遍历同时得到分档与 5 分钟增量，供 `flowSnapshot` 直接使用。 */
    fun snapshot(trades: List<TdxTrade>): Snapshot {
        val b = buckets(trades)
        val f5 = flow5mDetail(trades)
        val traded = trades.sumOf { it.amount }
        return Snapshot(
            mainPct = b.mainPct,
            superNet = b.superNet,
            mainNet = b.mainNet,
            flow5m = f5.net,
            flow5mWindowAmount = f5.windowAmount,
            buyRatio = b.buyRatio,
            superRatio = b.superRatio,
            buyRatioByLots = b.buyRatioByLots,
            trades = b.trades,
            lastMinute = b.lastMinute,
            lastDirectionalMinute = lastDirectionalMinute(trades),
            lastSessionMinute = lastSessionMinute(trades),
            tradedAmount = traded,
        )
    }

    /**
     * 一次遍历算完全部分档。
     *
     * 复杂度 O(n)、零分配（只有 4 个累加器），10 万笔也只要几毫秒——这就是为什么
     * `flow5m` 可以直接复用同一份逐笔列表，不需要另发请求。
     */
    fun buckets(trades: List<TdxTrade>): Buckets {
        var superNet = 0.0
        var largeNet = 0.0
        var midNet = 0.0
        var smallNet = 0.0
        var buy = 0.0
        var sell = 0.0
        var buyLots = 0L
        var sellLots = 0L
        var lastMinute = 0
        for (t in trades) {
            val amt = t.amount
            if (amt <= 0.0) continue
            // 中性单（status=2）只更新新鲜度，不进任何档位（见 KDoc 的方向说明）
            if (t.status == 2 || t.status == 5) {
                if (t.minuteOfDay() > lastMinute) lastMinute = t.minuteOfDay()
                continue
            }
            val signed = if (t.isBuy) amt else -amt
            when {
                amt >= SUPER_AMOUNT -> superNet += signed
                amt >= LARGE_AMOUNT -> largeNet += signed
                amt >= MID_AMOUNT -> midNet += signed
                else -> smallNet += signed
            }
            if (t.isBuy) {
                buy += amt
                buyLots += t.volume
            } else {
                sell += amt
                sellLots += t.volume
            }
            if (t.minuteOfDay() > lastMinute) lastMinute = t.minuteOfDay()
        }
        return Buckets(
            superNet = superNet,
            largeNet = largeNet,
            midNet = midNet,
            smallNet = smallNet,
            activeAmount = buy + sell,
            buyAmount = buy,
            sellAmount = sell,
            buyLots = buyLots,
            sellLots = sellLots,
            trades = trades.size,
            lastMinute = lastMinute,
        )
    }

    /**
     * 近 [minutes] 分钟的主力净增量（元）。
     *
     * 锚点用**逐笔里最晚的那一分钟**，不是系统时间：
     *  · 收盘后逐笔停在 15:00，用系统时间算会得到"最近 5 分钟没有任何成交"，看着像数据丢了；
     *  · 盘中逐笔有 1~3 秒延迟，用最晚分钟做锚点，窗口永远非空。
     *
     * 这也就意味着它衡量的是"最后这 5 分钟有没有大单在动"，而不是严格意义的时钟窗口——
     * 界面上叫"近 5 分钟主力净额"要带一句"按最后成交时刻对齐"。
     */
    fun flow5m(trades: List<TdxTrade>, minutes: Int = 5): Double = flow5mDetail(trades, minutes).net

    /** `flow5m` 的详细结果：净额 + 窗口内主动成交额（后者用于自检"净额不可能超过窗口成交额"）。 */
    data class Flow5mDetail(val net: Double, val windowAmount: Double, val anchor: Int)

    /**
     * 近 [minutes] 分钟主力净增量 + 窗口信息。
     *
     * 逻辑与 [flow5m] 同一份实现（[flow5m] 就是它的 `.net`），拆出来是为了把
     * [Flow5mDetail.windowAmount] 一起带出去做自检：**净额 ≤ 窗口内主动成交额** 是硬约束，
     * 违反了说明锚点或翻页错了，比净额本身有用。
     */
    fun flow5mDetail(trades: List<TdxTrade>, minutes: Int = 5): Flow5mDetail {
        if (trades.isEmpty()) return Flow5mDetail(0.0, 0.0, -1)
        // 锚点只认"有方向"的成交（主动买/卖）。实测 600519 的最后一条逐笔是 15:25 的盘后固定价格交易
        // （status=5），拿它当锚点会把窗口挪到 15:21~15:25，那一段全是盘后单 → 主力净额恒为 0，
        // 界面就会显示"最近 5 分钟没有主力动作"，而实际上 14:55~15:00 一直在放量。
        val anchor = trades.filter { it.status == 0 || it.status == 1 }.maxOfOrNull { it.minuteOfDay() }
            ?: trades.maxOf { it.minuteOfDay() }
        val from = anchor - minutes + 1
        var net = 0.0
        var window = 0.0
        for (t in trades) {
            if (t.minuteOfDay() < from) continue
            if (t.status == 2 || t.status == 5) continue
            val amt = t.amount
            window += amt
            if (amt >= LARGE_AMOUNT) net += if (t.isBuy) amt else -amt
        }
        return Flow5mDetail(net, window, anchor)
    }


    fun violation(s: Snapshot, strictWeak: Boolean = STRICT_WEAK_FLOW_VS_MAIN): String? {
        if (s.trades == 0) return null // 空逐笔由上层判 Err，这里不重复报
        if (s.flow5mWindowAmount > 0.0 && kotlin.math.abs(s.flow5m) > s.flow5mWindowAmount + 1.0) {
            return "近 5 分钟净额 ${s.flow5m} 超过窗口成交额 ${s.flow5mWindowAmount}（锚点或翻页错了）"
        }
        if (s.lastSessionMinute >= 0 && s.lastDirectionalMinute > s.lastSessionMinute) {
            return "正常时段末笔 ${s.lastSessionMinute} 早于有方向末笔 ${s.lastDirectionalMinute}（翻页顺序错了）"
        }
        // 第三条（弱约束，默认关闭）：5 分钟净额不应超过全天净额。
        // 它是统计相关性不是物理约束（早盘大额流出 + 尾盘反向流入就能合法撞上），
        // 所以默认只由 flowSnapshot() 记 warn；把 STRICT_WEAK_FLOW_VS_MAIN 改 true 才会拒数。
        if (strictWeak && s.flow5mWindowAmount > 0.0 &&
            kotlin.math.abs(s.flow5m) > kotlin.math.abs(s.mainNet) + 1.0
        ) {
            return "近 5 分钟净额 ${s.flow5m} 超过全天主力净额 ${s.mainNet}（$WEAK_FLOW_VS_MAIN，多半是翻页少了）"
        }
        return null
    }


    const val STRICT_WEAK_FLOW_VS_MAIN = false

    /** 弱约束的名字：`|flow5m| > |mainNet|`。只用于日志与文档，不拒数（它不是恒真的，见 [violation]）。 */
    const val WEAK_FLOW_VS_MAIN = "|flow5m| > |mainNet|"

    /** 正常交易时段内最后一笔成交的分钟数（含中性单，不含 status=5 盘后）；空返回 -1。 */
    fun lastSessionMinute(trades: List<TdxTrade>): Int =
        trades.filter { it.status != 5 }.maxOfOrNull { it.minuteOfDay() } ?: -1

    /** 最后一笔有方向的成交的分钟数；全是中性单（或空）时返回 -1。 */
    fun lastDirectionalMinute(trades: List<TdxTrade>): Int =
        trades.filter { it.status == 0 || it.status == 1 }.maxOfOrNull { it.minuteOfDay() } ?: -1

    /**
     * 逐笔的分钟数（距 0 点的分钟）。
     *
     * `TdxTrade.time` 是解析层格式化好的 `HH:mm` 字符串（`data/.../tdx/TdxParsers.kt` 里由
     * `0x0FC5` 的 `u16 分钟数` 转来）。这里反解成分钟而不是再存一个字段：
     * 逐笔一天几千条，多一个 Int 字段就多 4 字节/条，为了 flow5m 这么算一次不值得。
     * 解析失败（空串/格式变了）返回 -1，排序时自然沉底，不会把窗口算错。
     */
    private fun TdxTrade.minuteOfDay(): Int {
        val h = time.substringBefore(':').toIntOrNull() ?: return -1
        val m = time.substringAfter(':', "").toIntOrNull() ?: return -1
        return h * 60 + m
    }
}
