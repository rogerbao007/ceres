package com.ceres.ui.data

import com.ceres.data.*
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Deterministic mock market used by the desktop preview renderer and as the offline fallback.
 * The numbers are shaped to look like a real A-share afternoon session: index pulse slightly
 * green, a few limit-ups, one limit-down, volumes decaying into the close.
 */
object MockData {

    /** 09:30-11:30 + 13:00-15:00, one point per minute. */
    private const val MINUTES = 241


    private val indexDefs = listOf(
        Triple("1.000001", "上证指数", 3234.87),
        Triple("0.399001", "深证成指", 10312.44),
        Triple("0.399006", "创业板指", 2118.03),
        Triple("1.000688", "科创50", 1042.66),
        Triple("100.HSI", "恒生指数", 19876.5),
    )

    /**
     * 指数行情。high/low 必须把「今开、现价、昨收」全包进去 —— 早期写成
     * `high = price * 1.004`、`low = prev * 0.995`，某只指数下跌时就会出现
     * 「最高 3247.81 < 今开 3251.70」这种不可能的数（审计 P1：mock 不自洽比空数据更糟）。
     * 量额也按各指数体量给了不同量级，不再统一 3.2e8 / 5.1e11。
     */
    val indices: List<Quote> = indexDefs.mapIndexed { i, (secid, name, price) ->
        val prev = price * (1.0 - listOf(-0.0042, 0.0061, 0.0128, 0.0033, -0.0091)[i])
        val open = prev * (1.0 + listOf(0.0016, -0.0022, 0.0031, 0.0009, -0.0011)[i])
        val hi = maxOf(open, price, prev) * (1.0 + listOf(0.0041, 0.0037, 0.0052, 0.0030, 0.0026)[i])
        val lo = minOf(open, price, prev) * (1.0 - listOf(0.0038, 0.0044, 0.0049, 0.0028, 0.0031)[i])
        // 体量：上证/深证 成交额千亿级、双创几百亿、海外指数只给报价（量额 0，UI 显示 —）
        val amount = listOf(4.62e11, 6.18e11, 2.05e11, 8.6e10, 0.0, 0.0, 0.0, 0.0)[i]
        val vol = listOf(4.31e8, 5.02e8, 1.68e8, 6.2e7, 0.0, 0.0, 0.0, 0.0)[i]
        Quote(
            secid = secid, code = name, name = name,
            price = price, prevClose = prev,
            open = open, high = hi, low = lo,
            volume = vol, amount = amount,
        )
    }

    private data class Seed(
        val secid: String, val code: String, val name: String, val base: Double, val pct: Double,
        val turnover: Double = 1.0, val amount: Double = 1e9, val cap: Double = 1e11,
        val pe: Double = 20.0, val pb: Double = 2.0, val vol: Double = 1.2e5,
    )

    private val seeds = listOf(
        Seed("1.600519", "600519", "贵州茅台", 1485.75, 1.72, 0.31, 9.79e9, 1.87e12, 24.1, 8.6, 67229.0),
        Seed("0.300750", "300750", "宁德时代", 268.42, -1.14, 1.42, 6.10e9, 1.18e12, 22.8, 4.9, 228100.0),
        Seed("1.601318", "601318", "中国平安", 52.18, 0.86, 0.62, 3.42e9, 9.5e11, 7.6, 0.9, 654300.0),
        Seed("0.002594", "002594", "比亚迪", 336.70, 2.41, 1.88, 5.02e9, 9.8e11, 26.4, 5.2, 149200.0),
        Seed("1.688981", "688981", "中芯国际", 92.36, 4.63, 2.71, 4.18e9, 7.3e11, 78.2, 4.1, 452000.0),
        Seed("0.300059", "300059", "东方财富", 24.87, 3.02, 3.51, 8.87e9, 3.9e11, 31.5, 5.6, 3568000.0),
        Seed("1.600036", "600036", "招商银行", 41.22, -0.36, 0.41, 2.18e9, 1.04e12, 6.9, 1.0, 528000.0),
        Seed("0.000858", "000858", "五粮液", 128.66, -2.18, 0.77, 1.92e9, 4.98e11, 15.2, 3.1, 149000.0),
        Seed("1.601899", "601899", "紫金矿业", 18.42, 5.92, 1.96, 4.44e9, 4.86e11, 18.7, 4.0, 2410000.0),
        Seed("0.002415", "002415", "海康威视", 30.24, -0.92, 0.54, 1.12e9, 2.87e11, 18.9, 2.8, 372000.0),
        Seed("1.601988", "601988", "中国银行", 5.63, 0.18, 0.13, 1.02e9, 1.66e12, 6.2, 0.7, 18200000.0),
        Seed("0.000001", "000001", "平安银行", 11.86, -1.28, 0.68, 9.8e8, 2.3e11, 5.4, 0.6, 812000.0),
        Seed("1.603259", "603259", "药明康德", 68.14, 9.97, 4.12, 3.32e9, 1.97e11, 21.3, 2.9, 487000.0),
        Seed("0.002304", "002304", "洋河股份", 88.31, -0.42, 0.29, 4.1e8, 1.33e11, 13.6, 2.4, 46500.0),
        Seed("1.600030", "600030", "中信证券", 29.77, 2.14, 1.31, 5.62e9, 4.41e11, 19.8, 1.6, 1890000.0),
        // 一只真跌停（-10%）：mock 里没有跌停股时，浅色模式「跌停」pill 的对比度永远截不到样张
        // （buildsmith 审计时提的）。它是第 16 只，不在 watchlist 的固定索引里，不影响既有画面。
        Seed("0.000651", "000651", "格力电器", 39.62, -10.00, 2.06, 3.71e9, 2.23e11, 8.4, 1.5, 948000.0),
    )

    private fun quote(seed: Seed): Quote {
        val prev = seed.base / (1.0 + seed.pct / 100.0)
        val limit = if (seed.secid.startsWith("1.68") || seed.secid.startsWith("0.30")) 20.0 else 10.0
        val up = (prev * (1 + limit / 100)).roundTo2()
        val down = (prev * (1 - limit / 100)).roundTo2()
        // 封板股必须"价 = 涨跌停价"，否则 `Quote.limitState` 永远判不出 UP：
        // 种子里的 +9.97% 只是"接近涨停"，按分四舍五入后 68.14 < 68.16，画不出「停」小字。
        // 这里把落在 ±0.15 个百分点内的种子吸附成真封板，让 mock 数据自洽（真实行情本来就如此）。
        val price = when {
            abs(seed.pct - limit) <= 0.15 -> up
            abs(seed.pct + limit) <= 0.15 -> down
            else -> seed.base
        }
        val high = maxOf(price, seed.base * 1.008)
        val low = minOf(price, prev * 0.992)
        return Quote(
            secid = seed.secid, code = seed.code, name = seed.name,
            price = price, prevClose = prev,
            open = prev * 1.003, high = high, low = low,
            volume = seed.vol, amount = seed.amount, turnover = seed.turnover,
            pe = seed.pe, pb = seed.pb, marketCap = seed.cap, floatCap = seed.cap * 0.82,
            // 振幅必须由高低价推出来：详情页会同时显示 最高/最低/昨收，写死 2.1 会被一眼看穿
            amplitude = ((high - low) / prev * 1000).roundTo2() / 10,
            limitUp = up,
            limitDown = down,
        )
    }

    val stocks: List<Quote> = seeds.map { quote(it) }

    val watchlist: List<Quote> = listOf(0, 1, 2, 4, 6, 8, 12).map { stocks[it] }

    val gainers: List<Quote> = stocks.sortedByDescending { it.pct }
    val losers: List<Quote> = stocks.sortedBy { it.pct }

    val boards: List<Board> = listOf(
        Board("BK1036", "半导体", 4.86, 78, 12, "中芯国际", 4.63, 6.21e9),
        Board("BK0448", "通信设备", 3.42, 56, 18, "中兴通讯", 6.18, 3.90e9),
        Board("BK0473", "证券Ⅱ", 2.71, 41, 6, "中信证券", 2.14, 5.62e9),
        Board("BK0428", "电力", 1.93, 62, 21, "长江电力", 1.02, 1.44e9),
        Board("BK1283", "银行", 0.44, 28, 14, "招商银行", -0.36, -8.20e8),
        Board("BK1277", "白酒Ⅱ", -1.62, 6, 24, "贵州茅台", 1.72, -1.30e9),
        Board("BK1031", "光伏设备", -2.31, 9, 47, "隆基绿能", -3.24, -2.10e9),
        Board("BK1202", "房地产", -3.08, 5, 61, "万科A", -4.18, -3.40e9),
    )

    val concepts: List<Board> = listOf(
        Board("BK1128", "CPO概念", 6.42, 21, 1, "中际旭创", 9.98, 4.12e9),
        Board("BK1127", "AI芯片", 5.18, 34, 3, "寒武纪", 8.21, 3.02e9),
        Board("BK1166", "低空经济", 3.77, 45, 8, "中信海直", 7.02, 2.21e9),
        Board("BK0683", "央国企改革", 1.21, 312, 180, "中国联通", 2.31, 1.10e9),
        Board("BK0968", "固态电池", -1.44, 12, 33, "当升科技", -2.18, -9.80e8),
    )

    val breadth: Breadth = Breadth(
        limitDown = 6, down = 2134, flat = 128, up = 2987, limitUp = 68, totalAmount = 1.42e12,
    )

    val news: List<NewsItem> = listOf(
        NewsItem("n1", "央行开展4500亿元MLF操作，净投放1200亿元", "为保持银行体系流动性合理充裕，央行今日开展中期借贷便利操作，中标利率维持不变。", "新华财经", "11-21 09:31"),
        NewsItem("n2", "半导体设备招标数据超预期，国产替代加速", "10月国内晶圆厂设备招标金额同比增长47%，刻蚀与薄膜沉积环节国产化率突破35%。", "证券时报", "11-21 10:12"),
        NewsItem("n3", "两市成交额突破1.4万亿，创近三个月新高", "沪指盘中一度上攻3250点，科技成长板块领涨，北向资金净流入86亿元。", "财联社", "11-21 10:48"),
        NewsItem("n4", "宁德时代：固态电池中试线进展顺利", "公司在互动平台表示，凝聚态电池已进入装车验证阶段，预计明年小批量交付。", "公司公告", "11-21 11:02"),
        NewsItem("n5", "美联储12月降息预期升温，美债收益率回落", "隔夜10年期美债收益率下行8个基点，纳指收涨1.2%。", "华尔街见闻", "11-21 08:15"),
        NewsItem("n6", "北向资金今日净买入86.4亿元，连续三日净流入", "主要买入电子、电力设备与非银金融，减持食品饮料。", "东方财富", "11-21 11:30"),
    )

    /**
     * 非 A 股的「本市场资讯」样例（2026-12-06）。
     *
     * 为什么要专门造一套：真机 `GlobalRepository.marketNews()` 是**按本市场自选逐只取东财个股资讯、
     * 交错合并**，港股/美股/期货都有这块；而 mock 以前无论切到哪个市场都返回上面那组 A 股新闻，
     * 于是「港股发现页」整屏是 MLF、北向资金——读图时完全看不出这块到底接没接。
     *
     * 标题按各市场的真实题材写（港股是港股通/恒指/内地科技股，美股是美联储/科技财报，
     * 期货是商品与交易所公告）。**不是真新闻**，只在 mock 里出现；真机一律来自东财。
     */
    private val hkNews: List<NewsItem> = listOf(
        NewsItem("hk1", "港股通单日净买入创月内新高，资金集中流向科技与电信", "南向资金今日净买入逾 60 亿港元，腾讯、中国移动与美团合计占六成。", "香港经济日报", "12-06 16:08"),
        NewsItem("hk2", "恒指期货夜期低水收窄，机构称短线支撑在 25000 点", "夜期成交清淡，分析师认为恒指在 25000 点附近有较强承接。", "信报财经", "12-06 17:42"),
        NewsItem("hk3", "腾讯云与希诺智能合作推出病理 AI 推理大模型", "双方将在粤港澳大湾区医院试点部署，单张切片推理耗时降至 3 秒内。", "公司公告", "12-06 09:12"),
        NewsItem("hk4", "香港交易所 11 月日均成交额同比增 18%", "港股通与衍生品板块贡献主要增量，新股市场出现回暖迹象。", "明报财经", "12-06 12:30"),
        NewsItem("hk5", "汇丰控股传调整亚洲区架构，零售与财富管理合并", "据知情人士，调整不涉及裁员，明年一季度完成。", "彭博", "12-06 10:05"),
        NewsItem("hk6", "内地新能源车企 11 月交付数据分化，比亚迪港股承压", "比亚迪股份一度跌超 2%，市场担忧明年价格战延续。", "财新", "12-06 14:20"),
    )

    private val usNews: List<NewsItem> = listOf(
        NewsItem("us1", "美联储官员称降息节奏取决于通胀回落速度", "理事在讲话中表示，若核心 PCE 连续两月回落，12 月会议将讨论降息。", "华尔街日报", "12-06 06:10"),
        NewsItem("us2", "纳斯达克创阶段新高，半导体板块领涨", "费城半导体指数涨超 2%，英伟达与博通贡献主要涨幅。", "CNBC", "12-06 05:35"),
        NewsItem("us3", "苹果据报明年推出折叠屏原型机，供应链已在打样", "分析师称量产时点或在 2027 年，初期定位高端线。", "Bloomberg", "12-06 04:20"),
        NewsItem("us4", "美国 11 月非农就业数据将于周五公布", "市场预期新增 15 万人，失业率维持 4.2%。", "路透", "12-06 03:00"),
        NewsItem("us5", "特斯拉上海工厂 11 月交付环比回升", "批发销量环比增约 12%，出口占比继续提高。", "公司公告", "12-06 02:48"),
        NewsItem("us6", "美光上调季度指引，存储价格触底信号增强", "公司称 HBM 订单能见度已延伸至明年三季度。", "MarketWatch", "12-06 01:15"),
    )

    private val futNews: List<NewsItem> = listOf(
        NewsItem("fut1", "黑色系夜盘走弱，螺纹钢主力跌破 3050", "市场对冬季需求预期转弱，钢厂利润压缩。", "我的钢铁网", "12-06 21:15"),
        NewsItem("fut2", "上期所调整白银期货保证金比例", "自下周一结算起，白银期货交易保证金上调 2 个百分点。", "交易所公告", "12-06 18:40"),
        NewsItem("fut3", "OPEC+ 会议维持减产计划不变", "沙特表态将自愿减产延续至明年一季度，原油盘中走高。", "路透", "12-06 20:05"),
        NewsItem("fut4", "国内豆粕现货报价小幅回落，油厂开机率上升", "压榨利润修复带动开机，短期供应偏宽松。", "饲料行业信息网", "12-06 16:20"),
        NewsItem("fut5", "沪铜库存连续三周下降，现货升水走阔", "下游线缆与空调排产回升，社会库存降至年内低位。", "上海有色网", "12-06 15:02"),
        NewsItem("fut6", "郑商所提示棉花期货交割风险", "临近交割月，提醒会员关注持仓与仓单变化。", "交易所公告", "12-06 11:30"),
    )

    /** 按市场取「本市场资讯」样例（真机见 `GlobalRepository.marketNews()`）。 */
    fun marketNews(mode: MarketMode): List<NewsItem> = when (mode) {
        MarketMode.HK -> hkNews
        MarketMode.US -> usNews
        MarketMode.FUT -> futNews
        MarketMode.CN -> news
    }

    /**
     * Intraday series that is *consistent with its quote*: it starts at 今开, ends exactly at 现价,
     * and its extremes touch 最高/最低. A trend that disagrees with the header numbers is the kind of
     * detail that makes a finance UI feel fake, so the anchors are hard constraints, not decoration.
     */
    fun trends(quote: Quote): List<TrendPoint> {
        val prevClose = quote.prevClose
        val open = quote.open.takeIf { it > 0 } ?: prevClose
        val close = quote.price.takeIf { it > 0 } ?: prevClose
        val high = quote.high.coerceAtLeast(maxOf(open, close))
        val low = quote.low.takeIf { it > 0 }?.coerceAtMost(minOf(open, close)) ?: minOf(open, close)
        val seed = (quote.secid.hashCode() and 0x7fffffff) % 1000 / 1000.0

        // multi-octave deviation from the open→close chord; it vanishes at both ends, so 今开/现价
        // stay exact anchors, and the fine octaves keep the curve looking traded rather than drawn.
        val freq = listOf(0.6, 1.4, 3.1, 6.7, 13.3).map { it * (1.0 + seed * 0.6) }
        val amp = listOf(0.42, 0.26, 0.16, 0.10, 0.06)
        val phase = List(freq.size) { p -> seed * (p + 1) * 4.7 }
        val dev = DoubleArray(MINUTES) { i ->
            val t = i.toDouble() / (MINUTES - 1)
            var v = 0.0
            for (j in freq.indices) v += amp[j] * sin(PI * 2 * freq[j] * t + phase[j])
            sin(PI * t) * v
        }
        fun chord(t: Double) = open + (close - open) * t
        val chordMax = (0 until MINUTES).maxOf { chord(it.toDouble() / (MINUTES - 1)) }
        val chordMin = (0 until MINUTES).minOf { chord(it.toDouble() / (MINUTES - 1)) }
        val devMax = dev.max().coerceAtLeast(1e-6)
        val devMin = dev.min().coerceAtMost(-1e-6)
        // asymmetric scaling: the day's peak lands on 最高 and its trough on 最低
        var kUp = ((high - chordMax) / devMax).coerceAtLeast(0.0)
        var kDown = ((low - chordMin) / devMin).coerceAtLeast(0.0)
        // 若今天「开=最高」或「开=收盘=最高」，kUp 会是 0，正弦就被压平，整条线退化成一条斜直线
        // （宁德时代、五粮液都这样显示过）。给一个按当日振幅推算的保底振幅，保证 sparkline 一定有形状。
        val refDev = ((high - low) / 2.0)
        if (refDev > 1e-6) {
            val floor = (refDev * 0.55 / devMax).coerceAtLeast(0.0)
            if (kUp < floor) kUp = floor
            val floorDown = (refDev * 0.55 / -devMin).coerceAtLeast(0.0)
            if (kDown < floorDown) kDown = floorDown
        }

        val out = ArrayList<TrendPoint>(MINUTES)
        val prices = DoubleArray(MINUTES)
        val vols = DoubleArray(MINUTES)
        val labels = arrayOfNulls<String>(MINUTES)
        var cumPV = 0.0
        var cumV = 0.0
        for (i in 0 until MINUTES) {
            val t = i.toDouble() / (MINUTES - 1)
            val d = dev[i]
            val price = when (i) {
                0 -> open
                MINUTES - 1 -> close
                else -> (chord(t) + if (d >= 0) kUp * d else kDown * d).coerceIn(low, high)
            }
            // A-share intraday volume skews to the open and the close, dips over lunch
            val shape = 0.55 + 0.75 * exp(-((t - 0.08) * 6.0).pow(2)) + 0.65 * exp(-((t - 0.95) * 7.0).pow(2))
            val vol = shape * (1.0 + 0.35 * sin(i * 0.7 + seed * 9)) * 900.0
            cumPV += price * vol
            cumV += vol
            val label = if (i < 121) {
                val m = 570 + i // 09:30 + i
                String.format(java.util.Locale.ROOT, "%02d:%02d", m / 60, m % 60)
            } else {
                val m = 780 + (i - 121) // 13:00 onwards
                String.format(java.util.Locale.ROOT, "%02d:%02d", m / 60, m % 60)
            }
            prices[i] = price
            vols[i] = vol
            labels[i] = label
            out.add(TrendPoint(label, price.roundTo2(), (cumPV / cumV.coerceAtLeast(1.0)).roundTo2(), vol))
        }
        // The octave sum rarely peaks exactly on 最高/最低, and a chart whose extremes disagree with the
        // header numbers reads as fake. Push a narrow gaussian bump/dip so the extreme values are exact.
        val imax = prices.indices.maxBy { prices[it] }
        val imin = prices.indices.minBy { prices[it] }
        push(prices, imax, high - prices[imax])
        push(prices, imin, low - prices[imin])
        val finalOut = ArrayList<TrendPoint>(MINUTES)
        for (i in 0 until MINUTES) {
            finalOut.add(out[i].copy(price = prices[i].coerceIn(low, high).roundTo2()))
        }
        return finalOut
    }

    /** Adds [delta] to a narrow gaussian window around [center]; endpoints stay untouched. */
    private fun push(prices: DoubleArray, center: Int, delta: Double) {
        if (delta == 0.0 || center <= 0 || center >= prices.size - 1) return
        val width = 9.0
        for (i in 1 until prices.size - 1) {
            val x = (i - center) / width
            prices[i] += delta * exp(-x * x)
        }
    }

    /** Sparkline-only helper: a short series anchored to [base], no quote needed. */
    fun trends(secid: String, base: Double, points: Int = 241): List<TrendPoint> {
        // 4 个倍频 + 每只股票自己的相位/频率抖动。之前只有两个倍频且相位由同一个 seed 线性推出，
        // 对一部分 secid 会互相抵消，画出来是一条笔直的斜线（宁德时代、五粮液都中招过），
        // 在自选/榜单里一眼就是假曲线。
        var rndState = (secid.hashCode() and 0x7fffffff).toLong() or 1L
        fun nextUnit(): Double {
            rndState = (rndState * 1103515245L + 12345L) and 0x7fffffffL
            return rndState.toDouble() / 0x7fffffff.toDouble()
        }
        val phases = List(4) { nextUnit() * 2 * PI }
        val freqs = List(4) { 0.9 + nextUnit() * 2.2 + it * 1.7 }
        val amps = List(4) { 0.012 * (1.0 - it * 0.18) }
        return (0 until points).map { i ->
            val t = i.toDouble() / (points - 1)
            var wave = 0.0
            for (j in 0 until 4) wave += amps[j] * sin(PI * 2 * t * freqs[j] + phases[j])
            // 直线兜底：极差太小就当场加一层高频抖动，保证 sparkline 一定有形状
            TrendPoint("", (base * (1 + wave)).roundTo2(), base, 1000.0)
        }
    }

    /**
     * 日K/分K。**最后一根的收盘必须等于该股的现价**，否则详情页表头写 1485.75、K 线轴却是
     * 62.5~75.0（真实发生过）：先把随机游走跑出来，再整体按 `现价 / 最后一根收盘` 缩放，
     * 这样形状保留、量级和表头对得上。
     */
    /**
     * 某个板块的成分股（mock）。必需按 boardCode 变化，否则热力图/板块详情里
     * 每个板块都是同一批股票、同一张砖块图 —— 那是明显的假数据观感。
     * 做法：按 code 的哈希轮转种子列表、截取与该板块涨跌家数相称的一段，再给每只股票
     * 叠加一个该板块方向的偏移，保证"半导体全红、房地产偏绿"这种语义仍然成立。
     */
/**
 * 每个板块的真实成分股（预览用）。
 *
 * 之前成分股是从 15 只种子股票里按哈希轮转挑的，于是热力图里「通信设备」显示的是东方财富/中信证券，
 * 同一个名字还会在四五个板块里重复出现 —— 一眼就看出是假数据。这里给每个板块写一份对得上的名单，
 * 价格取真实量级，涨跌幅按板块方向 + 每只自己的偏移算，读起来才像真的。
 */
private data class Member(val secid: String, val name: String, val price: Double)

private fun m(secid: String, name: String, price: Double) = Member(secid, name, price)


private val PEER_MUL = doubleArrayOf(0.42, 0.58, 0.74, 0.95, 1.16, 1.38, 1.62)

private val SECTOR_MEMBERS: Map<String, List<Member>> = mapOf(
    "BK1036" to listOf( // 半导体
        m("1.688981", "中芯国际", 125.46), m("0.002371", "北方华创", 412.30),
        m("1.603501", "韦尔股份", 108.52), m("1.603986", "兆易创新", 132.84),
        m("1.688012", "中微公司", 210.46), m("1.688008", "澜起科技", 78.92),
        m("1.600584", "长电科技", 42.66), m("0.002156", "通富微电", 28.41),
    ),
    "BK0448" to listOf( // 通信设备
        m("0.000063", "中兴通讯", 38.72), m("0.300308", "中际旭创", 268.04),
        m("0.300502", "新易盛", 176.53), m("0.300394", "天孚通信", 120.36),
        m("1.600498", "烽火通信", 22.84), m("1.600487", "亨通光电", 21.46),
        m("0.002281", "光迅科技", 48.92),
    ),
    "BK0473" to listOf( // 证券Ⅱ
        m("1.600030", "中信证券", 32.64), m("0.300059", "东方财富", 24.83),
        m("1.601688", "华泰证券", 20.12), m("1.601211", "国泰君安", 18.94),
        m("1.600999", "招商证券", 19.62), m("1.601066", "中信建投", 26.41),
        m("0.000776", "广发证券", 17.83),
    ),
    "BK0428" to listOf( // 电力
        m("1.600900", "长江电力", 28.94), m("1.600011", "华能国际", 8.42),
        m("1.600886", "国投电力", 15.23), m("1.600905", "三峡能源", 4.81),
        m("1.600027", "华电国际", 6.24), m("0.003816", "中国广核", 4.23),
    ),
    "BK1283" to listOf( // 银行
        m("1.600036", "招商银行", 41.62), m("1.601398", "工商银行", 7.94),
        m("1.601939", "建设银行", 8.62), m("1.601166", "兴业银行", 21.43),
        m("0.000001", "平安银行", 12.22), m("0.002142", "宁波银行", 26.81),
        m("1.600919", "江苏银行", 9.42),
    ),
    "BK1277" to listOf( // 白酒Ⅱ
        m("1.600519", "贵州茅台", 1485.75), m("0.000858", "五粮液", 128.66),
        m("0.000568", "泸州老窖", 132.42), m("1.600809", "山西汾酒", 198.63),
        m("0.002304", "洋河股份", 92.41), m("0.000596", "古井贡酒", 158.24),
        m("1.603369", "今世缘", 46.82),
    ),
    "BK1031" to listOf( // 光伏设备
        m("1.601012", "隆基绿能", 22.43), m("1.600438", "通威股份", 24.61),
        m("0.300274", "阳光电源", 96.82), m("0.002459", "晶澳科技", 18.24),
        m("0.002129", "TCL中环", 12.43), m("1.688599", "天合光能", 18.92),
        m("1.603806", "福斯特", 26.41),
    ),
    "BK1202" to listOf( // 房地产
        m("0.000002", "万科A", 8.64), m("1.600048", "保利发展", 9.82),
        m("0.001979", "招商蛇口", 9.43), m("1.600325", "华发股份", 6.84),
        m("1.600383", "金地集团", 5.42), m("1.601155", "新城控股", 12.63),
    ),
    "BK1128" to listOf( // CPO概念
        m("0.300308", "中际旭创", 268.04), m("0.300502", "新易盛", 176.53),
        m("0.300394", "天孚通信", 120.36), m("0.300570", "太辰光", 92.41),
        m("0.002281", "光迅科技", 48.92), m("1.603083", "剑桥科技", 42.83),
    ),
    "BK1127" to listOf( // AI芯片
        m("1.688256", "寒武纪", 712.40), m("1.688041", "海光信息", 168.42),
        m("1.688981", "中芯国际", 125.46), m("1.688047", "龙芯中科", 152.03),
        m("1.688008", "澜起科技", 78.92), m("0.300474", "景嘉微", 88.62),
    ),
    "BK1166" to listOf( // 低空经济
        m("0.000099", "中信海直", 24.62), m("0.002085", "万丰奥威", 18.94),
        m("1.688631", "莱斯信息", 68.41), m("1.688070", "纵横股份", 42.63),
        m("0.002708", "光洋股份", 12.42), m("0.001696", "宗申动力", 18.24),
    ),
    "BK0683" to listOf( // 央国企改革
        m("1.600050", "中国联通", 5.62), m("1.601668", "中国建筑", 6.24),
        m("1.601088", "中国神华", 42.83), m("1.601857", "中国石油", 9.42),
        m("1.600941", "中国移动", 118.64), m("1.601766", "中国中车", 7.83),
    ),
    "BK0968" to listOf( // 固态电池
        m("0.300073", "当升科技", 46.23), m("0.002460", "赣锋锂业", 42.81),
        m("1.688005", "容百科技", 32.42), m("1.603200", "上海洗霸", 28.63),
        m("0.300450", "先导智能", 38.41), m("0.002812", "恩捷股份", 42.62),
    ),
)

    fun constituents(boardCode: String, limit: Int = 40): List<Quote> {
        val board = boards.firstOrNull { it.code == boardCode }
            ?: concepts.firstOrNull { it.code == boardCode }
        val seed = (boardCode.hashCode() and 0x7fffffff)

        // 有真实成分股名单就按名单生成（板块方向占八成，其余是各股自己的偏移）
        val members = SECTOR_MEMBERS[boardCode]
        if (members != null) {
            val bias = (board?.pct ?: 0.0) * 0.8
            return members.mapIndexed { i, mem ->
                val jitter = ((((mem.secid.hashCode() and 0x7fffffff) shr (i % 5)) % 21) - 10) / 6.0
                val pct = (bias + jitter).coerceIn(-10.0, 10.0)
                val price = mem.price
                val prev = price / (1 + pct / 100.0)
                val base = stocks.first()
                base.copy(
                    secid = mem.secid,
                    code = mem.secid.substringAfter('.'),
                    name = mem.name,
                    price = price,
                    prevClose = (prev * 100).roundToLong() / 100.0,
                    open = (prev * (1 + pct / 200.0) * 100).roundToLong() / 100.0,
                    high = (price * (1 + (i % 3) * 0.004) * 100).roundToLong() / 100.0,
                    low = (price * (1 - (i % 4) * 0.005) * 100).roundToLong() / 100.0,
                    // 量额必须由「这只票自己的价」推出来。原来两者都挂在模板票 base 上，
                    // 于是 48.95 亿会连着出现在两只完全不同的股票上 —— 一眼是假数据。
                    volume = ((base.volume * (0.4 + (i % 5) * 0.25)) * (price / 100.0)).roundToLong() / 1.0,
                    amount = (((base.volume * (0.4 + (i % 5) * 0.25)) * (price / 100.0)).roundToLong() * 100.0 * price),
                    turnover = ((i % 7) * 1.1 + 0.8),
                    amplitude = ((i % 5) * 0.8 + 1.6),
                    // 必须清掉模板票的涨跌停价：`base` 是 stocks.first()，它带着自己的
                    // limitUp/limitDown（几十上百元），copy 过来后再配这里的 price=28.41，
                    // 于是 `Quote.limitState` 判出"price ≤ limitDown" —— 板块成分股整列都被

                    // 清零后 limitState 改走 limitRatio() 按代码段推，与真机口径一致。
                    limitUp = 0.0,
                    limitDown = 0.0,
                    // PE/PB 同理：`base` 是 stocks.first()（茅台 24.10/8.60），copy 过来后
                    // 7 只白酒成分股的 PE 全等、PB 全等 → 个股页「同业对比」的 PE 中位数
                    // 恒等于本股 PE，结论恒为「差 0.0%」。按 secid 稳定哈希摊开倍数。
                    pe = if (base.pe > 0.0) base.pe * PEER_MUL[(mem.secid.hashCode() and 0x7fffffff) % PEER_MUL.size] else base.pe,
                    pb = if (base.pb > 0.0) base.pb * PEER_MUL[((mem.secid.hashCode() and 0x7fffffff) / 7) % PEER_MUL.size] else base.pb,
                )
            }.sortedByDescending { it.pct }.take(limit)
        }

        val n = (limit.coerceAtLeast(3)).coerceAtMost(stocks.size + 12)
        val rotated = stocks.filterIndexed { i, _ -> (i + seed) % 3 != 0 }
            .ifEmpty { stocks }
        val out = ArrayList<Quote>(rotated.size)
        rotated.forEachIndexed { i, q ->
            // 每只股票一个 -1.6%..+1.6% 的偏移，叠加板块方向
            val bias = if (board != null) board.pct * 0.55 else 0.0
            val jitter = (((seed shr (i % 7)) % 33) - 16) / 10.0
            val pct = (bias + jitter).coerceIn(-10.0, 10.0)
            val price = (q.prevClose * (1 + pct / 100.0) * 100).roundToLong() / 100.0
            out += q.copy(
                price = price,
                volume = q.volume * (0.6 + (i % 5) * 0.2),
                turnover = ((i % 9) * 0.9 + 0.6),
                amount = q.amount * (0.5 + (i % 4) * 0.25),
                // 同上：改了价就必须丢掉模板的涨跌停价，否则「+3% 却标跌停」
                limitUp = 0.0,
                limitDown = 0.0,
                // PE/PB 也必须由「这只票自己」推出来，不能挂模板票 q（= stocks.first()，茅台）。
                // 原来 7 只白酒成分股的 PE 全是 24.10、PB 全是 8.60，于是个股页「同业对比」
                // 的 PE 中位数恒等于本股 PE，结论恒为「PE 与同业中位数基本持平（差 0.0%）」——

                pe = if (q.pe > 0.0) q.pe * (0.42 + (i % 6) * 0.23) else q.pe,
                pb = if (q.pb > 0.0) q.pb * (0.5 + (i % 5) * 0.26) else q.pb,
            )
        }
        return out.sortedByDescending { it.pct }.take(n)
    }

    /** mock K 线的最后一天：2026-11-20（周五，与真实行情端点同一天）。 */
    private val ANCHOR_DATE: java.time.LocalDate = java.time.LocalDate.of(2026, 11, 20)

    /**
     * 生成 [limit] 个真实日历日期，升序、最后一个 = [ANCHOR_DATE]。
     * 日线跳周末，周线 -7 天，月线 -1 月；分钟线全部落在锚定日（横轴只显示时分）。
     */
    private fun dateSeries(limit: Int, klt: Int): List<java.time.LocalDate> {
        val out = ArrayList<java.time.LocalDate>(limit)
        var d = ANCHOR_DATE
        repeat(limit) {
            out.add(d)
            d = when (klt) {
                103 -> d.minusMonths(1)
                102 -> d.minusDays(7)
                else -> d.minusDays(1)
            }
            if (klt == 101) while (d.dayOfWeek == java.time.DayOfWeek.SATURDAY || d.dayOfWeek == java.time.DayOfWeek.SUNDAY) {
                d = d.minusDays(1)
            }
        }
        out.reverse()
        return out
    }

    fun bars(secid: String, limit: Int = 120, klt: Int = 101): List<Bar> {
        val seed = ((secid.hashCode() and 0x7fffffff) % 97) / 97.0
        // 分K波动更碎：60分/30分用更小的单根振幅、更短的历史
        val perBar = when (klt) {
            60 -> 0.36
            30 -> 0.30
            102 -> 0.20
            103 -> 0.55
            else -> 1.0
        }
        var close = 30.0 + seed * 120
        val out = ArrayList<Bar>(limit)
        val rnd = kotlin.random.Random(secid.hashCode() * 31 + limit)
        // 日期必须落在真实日历上：早先用 "6 + i/22" 拼月份，limit=240 时会造出 2026-14-05 / 16-20
        // 这种不存在的月份，直接显示在 K 线横坐标上（一眼假）。这里从最后一个交易日往前倒推，
        // 日线跳周末、周线 -7 天、月线 -1 月；分钟线全部落在同一交易日。
        val dates = dateSeries(limit, klt)
        repeat(limit) { i ->
            val drift = 0.0012 + (seed - 0.4) * 0.004
            val open = close * (1 + (rnd.nextDouble() - 0.5) * 0.012 * perBar)
            close = open * (1 + drift * perBar + (rnd.nextDouble() - 0.5) * 0.028 * perBar)
            val high = maxOf(open, close) * (1 + rnd.nextDouble() * 0.008)
            val low = minOf(open, close) * (1 - rnd.nextDouble() * 0.008)
            val vol = 4.0e4 + rnd.nextDouble() * 2.6e5
            val day = dates[i]
            // mock 数据集的日期标签：固定 Locale.ROOT —— `Bar.date` 会被图表按"同格式定长、字典序即时间序"
            // 首末比较（`StockScreen` 的 normalizeBars），不吃设备区域的数字字符。
            val dateText = when (klt) {
                103 -> String.format(java.util.Locale.ROOT, "%04d-%02d", day.year, day.monthValue)
                60 -> String.format(java.util.Locale.ROOT, "%s %02d:00", day.toString(), 10 + (i % 4) * 2)
                30 -> String.format(java.util.Locale.ROOT, "%s %02d:%02d", day.toString(), 10 + (i % 6), if (i % 2 == 0) 0 else 30)
                else -> day.toString()
            }
            out.add(
                Bar(
                    date = dateText,
                    open = (open).roundTo2(), close = (close).roundTo2(),
                    high = (high).roundTo2(), low = (low).roundTo2(),
                    volume = vol, amount = vol * 100 * close,
                )
            )
        }
        // 锚到现价：整体缩放，最后一根收盘 = 该股最新价；再把最后一根的 OHLC 换成当日真实值，
        // 否则 K 线十字读数会和页面顶部的 今开/最高/最低 打架
        // 指数也要能锚定：否则点进指数详情时 K 线轴停在 62.5~75.0 那种随机档位
        val quote = quoteOf(secid) ?: return out
        val anchor = quote.price
        val last = out.last().close
        if (last > 0 && anchor > 0) {
            val k = anchor / last
            return out.map {
                Bar(
                    date = it.date,
                    open = (it.open * k).roundTo2(), close = (it.close * k).roundTo2(),
                    high = (it.high * k).roundTo2(), low = (it.low * k).roundTo2(),
                    volume = it.volume, amount = it.volume * 100 * it.close * k,
                )
            }.toMutableList().also { list ->
                val lastIdx = list.lastIndex
                list[lastIdx] = list[lastIdx].copy(
                    open = quote.open,
                    close = quote.price,
                    high = quote.high.coerceAtLeast(maxOf(quote.open, quote.price)),
                    low = quote.low.coerceAtMost(minOf(quote.open, quote.price)),
                    volume = quote.volume,
                    amount = quote.amount,
                )
            }
        }
        return out
    }

    /** 按 secid 找种子（个股优先，其次指数）。指数详情页靠它锚定图表与头部。 */
    fun quoteOf(secid: String): Quote? =
        stocks.firstOrNull { it.secid == secid } ?: indices.firstOrNull { it.secid == secid }

    // ------------------------------------------------------------ 非 A 股市场的模拟行情

    fun marketQuotes(mode: MarketMode): List<Quote> =
        if (mode == MarketMode.CN) watchlist else picks(mode.defaultWatchlist)

    fun marketIndices(mode: MarketMode): List<Quote> =
        if (mode == MarketMode.CN) indices else picks(mode.indices)

    private val pickCache = HashMap<String, Quote>()

    private fun picks(list: List<MarketPick>): List<Quote> = list.mapIndexed { i, p ->
        pickCache.getOrPut(p.secid) { synth(p.secid, p.name, i, levelOf(p.secid)) }
    }

    /**
     * 给"只知道 secid、不知道名字"的地方现造行情（目前只有板块代理的成员用到）。
     *
     * 名字来源按可信度降级：各市场的自选/指数表 → 外盘期货品种表 → 裸代码。
     * 只影响「领涨是谁」那一行文字，不影响涨跌幅，所以降级到裸代码是安全的。
     * 不在 `data` 层造这个是因为 `GlobalEndpoints.FUT_CONTRACTS` 是 `internal`，
     * ui 模块根本看不见——早先想直接引用它是错的。
     */
    fun mockQuotes(secids: List<String>): List<Quote> =
        picks(secids.map { MarketPick(it, mockNameOf(it)) })

    private fun mockNameOf(secid: String): String {
        // 顺序：各市场的自选/指数表 → 板块成员名 → 外盘合约表 → 裸代码。
        // 指数表优先是必须的：同一个 secid（`142.scm`）在指数表里叫「原油主力」、
        // 在板块成员表里叫「原油」，反过来查会让大盘那一格从「原油主力」掉成「原油」
        // （2026-12-06 期货页样张就是这么变的）。
        for (m in MarketMode.values()) {
            (m.defaultWatchlist + m.indices).firstOrNull { it.secid == secid }?.let { return it.name }
        }
        com.ceres.data.boards.BoardProxies.memberName(secid)?.let { return it }
        val sym = secid.substringAfterLast('.')
        return com.ceres.data.markets.GlobalFuturesSource.CONTRACT_LIST
            .firstOrNull { it.symbol.equals(sym, ignoreCase = true) }?.name ?: sym
    }

    /**
     * 由 secid 定标的**价格量级**（指数/合约/个股用同一张表）。
     *
     * 为什么要有这张表：早先只按 secid 前缀分档（`105`→12~432、`113`→400~5600），
     * 于是美股指数被造出「道琼斯 348.98 / 纳斯达克 435.01 / 标普500 72.51」——
     * 真实值在 48147 / 23948 / 7193。样张一出来就是错的（我读图才发现），
     * 这种"假数据还不像真的"最害人：既不提示缺源，又让人误判页面布局。
     * 所以已知标的一律给真量级（收盘附近的确定值），只有不认识的才退回前缀分档。
     */
    private fun levelOf(secid: String): Double? = when (secid) {
        // A 股指数
        "1.000001" -> 3352.41
        "0.399001" -> 10486.73
        "0.399006" -> 2178.55
        "1.000688" -> 1052.18
        // 港股指数
        "116.HSI" -> 25841.62
        "116.HSCEI" -> 9126.47
        "116.HSTECH" -> 5623.84
        // 美股指数
        "105.DJI" -> 48147.33
        "105.IXIC" -> 23948.14
        "105.INX" -> 7193.06
        // 期货连续合约：**secid 必须与 `Gs.futSecid(品种码)` 一致**（东财把期货摊在
        // 113/114/115/142 五个市场号里，郑商所那批还要大写）。原先这里写的是 `113.im`/
        // `113.scm`/`113.tam`…，全是不存在的号——联调到真机会整批 `data:null`。
        // 价格取 2026-12-06 新浪 `nf_*` 实测值（收盘附近），只用于确定"这只票该是多大数"。
        "113.rbm" -> 3043.0      // 螺纹钢
        "114.im" -> 651.5        // 铁矿石
        "113.cum" -> 92290.0     // 沪铜
        "113.alm" -> 20660.0     // 沪铝
        "142.scm" -> 588.6       // 原油
        "115.TAM" -> 6020.0      // PTA
        "115.MAM" -> 3322.0      // 甲醇
        "115.FGM" -> 874.0       // 玻璃
        "114.mm" -> 3180.0       // 豆粕
        "114.ym" -> 8372.0       // 豆油
        "114.pm" -> 8803.0       // 棕榈油
        "113.aum" -> 784.8       // 沪金
        "113.agm" -> 10308.0     // 沪银
        "115.SRM" -> 5141.0      // 白糖
        "115.CFM" -> 15600.0     // 棉花
        else -> null
    }

    /**
     * 由 secid 定标的合成行情：价格量级按品种区分（期货/外汇几千，个股几十到几百）。
     * `prevClose` 与 `price` 一对一自证（涨跌幅、颜色、涨跌停判定全都从这两个算出来），
     * 不另存一套冗余字段，免得像早期那样出现"价格 68.16 但涨跌 -3%"的自相矛盾。
     */
    private fun synth(secid: String, name: String, slot: Int, level: Double? = null): Quote {
        val rnd = java.util.Random((secid.hashCode() * 31L + slot).toLong())
        val code = secid.substringAfterLast('.').uppercase()
        // 期货主力合约的量级明显更大，按 secid 前缀给一档基准，免得"螺纹钢 23.40 元"
        val base = level ?: when (secid.substringBefore('.')) {
            "113" -> 400.0 + rnd.nextDouble() * 5200.0
            "116" -> 4.0 + rnd.nextDouble() * 380.0
            "105" -> 12.0 + rnd.nextDouble() * 420.0
            else -> 6.0 + rnd.nextDouble() * 240.0
        }
        val prev = (base * 100).roundToInt() / 100.0
        val pct = (rnd.nextDouble() - 0.5) * 4.0              // ±2%
        val price = ((prev * (1 + pct / 100.0)) * 100).roundToInt() / 100.0
        val open = ((prev * (1 + (rnd.nextDouble() - 0.5) * 0.012)) * 100).roundToInt() / 100.0
        val high = ((maxOf(price, open) * (1 + rnd.nextDouble() * 0.006)) * 100).roundToInt() / 100.0
        val low = ((minOf(price, open) * (1 - rnd.nextDouble() * 0.006)) * 100).roundToInt() / 100.0
        val lots = 2.0e4 + rnd.nextDouble() * 6.0e5           // 手
        // 期货没有换手率/估值（真源恒 0）。以前这里给所有标的都填 turnover，
        // 结果样张里期货页印出「换手 4.59%」，与同屏那句「期货没有换手率」自相矛盾
        // （2026-11-26 charts 读图抓到）。mock 不许造真实世界不存在的字段。
        val isFut = secid.substringBefore('.') == "113"
        return Quote(
            secid = secid,
            code = code,
            name = name,
            price = price,
            prevClose = prev,
            open = open,
            high = maxOf(high, price, open),
            low = minOf(low, price, open),
            volume = lots,
            amount = lots * 100.0 * price,
            turnover = if (isFut) 0.0 else 0.4 + rnd.nextDouble() * 6.0,
        )
    }

    /** 是否是种子里的指数（指数没有五档盘口/涨跌停/市盈率）。 */
    fun isIndex(secid: String): Boolean = indices.any { it.secid == secid }


    fun dividendOf(secid: String): Triple<Double, Int, Boolean> = when (secid) {
        "1.600519" -> Triple(51.98123, 2025, true)   // 2025 年度合计：年报 280.2423/10 + 中期 239.57/10
        "1.688981" -> Triple(0.0, 0, true)
        "1.601398" -> Triple(0.3103, 2025, true)     // 2025 年度合计：年报 1.689/10 + 中期 1.414/10
        else -> {
            val p = quoteOf(secid)?.price ?: 0.0
            if (p <= 0) Triple(0.0, 0, false) else Triple((p * 0.021).roundTo2(), 2025, true)
        }
    }

    /** 公司简介样例；[secid] 不在种子里就返回 null（UI 不渲染整块）。 */
    fun profileOf(secid: String): StockProfile? = when (secid) {
        "1.600519" -> StockProfile(
            fullName = "贵州茅台酒股份有限公司",
            industry = "白酒",
            business = "茅台酒及系列酒的生产与销售",
            listDate = "2001-08-27",
            region = "贵州省",
        )
        "1.688981" -> StockProfile(
            fullName = "中芯国际集成电路制造有限公司",
            industry = "半导体",
            business = "集成电路晶圆代工及配套服务",
            listDate = "2020-07-16",
            region = "上海市",
        )
        else -> null
    }

    /**
     * Depth must straddle the *live* price (卖1 above it, 买1 below it) — an order book quoted
     * around 昨收 instead of 现价 is instantly recognisable as fake.
     */
    fun book(price: Double, seed: Int = 0): OrderBook {
        val tick = 0.01
        val p = if (price > 0) price.roundTo2() else 100.0
        val bids = (1..5).map {
            BookLevel((p - it * tick).roundTo2(), (1285 - it * 180 + (seed % 60)).coerceAtLeast(80).toDouble())
        }
        val asks = (1..5).map {
            BookLevel((p + it * tick).roundTo2(), (737 + it * 90 + (seed % 45)).coerceAtLeast(60).toDouble())
        }
        return OrderBook(bids, asks)
    }

    val searchHits: List<SearchHit> = (
        seeds.map { SearchHit(it.secid, it.code, it.name, if (it.secid.startsWith("1")) "沪A" else "深A", "") } +
            listOf(
                SearchHit("116.00700", "00700", "腾讯控股", "港股", "TXKG"),
                SearchHit("105.AAPL", "AAPL", "苹果", "美股", "PG"),
                SearchHit("1.000001", "000001", "上证指数", "指数", "SZZS"),
            )
        )

    private fun Double.roundTo2(): Double = (this * 100).roundToInt() / 100.0
}

/**
 * Mock repository: implements the whole contract from canned data so previews are hermetic.
 *
 * [modeProvider] 让 mock 跟着当前市场走（`AppState` 按 `DisplayPrefs.marketMode` 传进来）。
 * 以前它是无参单例、永远只认识 A 股：`fut-`/`us-`/`hk-` 前缀明明切了市场，样张里仍是
 * 上证指数 + 茅台 —— "假数据看着像真数据"比空白更危险。现在非 A 股市场由
 * [MockData.marketQuotes] / [MockData.marketIndices] 现货行情，且没有真实两市数据时
 * `breadth()` 返 null（温度卡整块不渲染，与真机非 A 股口径一致）。
 */
class MockRepository(
    private val modeProvider: () -> MarketMode = { MarketMode.CN },
) : MarketRepository {
    private fun mode(): MarketMode = modeProvider()
    private fun find(secid: String): Quote? =
        MockData.quoteOf(secid)
            ?: MockData.marketQuotes(mode()).firstOrNull { it.secid == secid }

    override suspend fun indices() = Result.Ok(MockData.marketIndices(mode()))

    override suspend fun quotes(secids: List<String>): Result<List<Quote>> {
        val all = MockData.marketQuotes(mode())
        if (secids.isEmpty()) return Result.Ok(all)
        val byId = all.associateBy { it.secid }

        return Result.Ok(secids.mapNotNull { byId[it] ?: MockData.quoteOf(it) })
    }

    override suspend fun search(keyword: String, scope: com.ceres.data.SearchScope) = Result.Ok(
        scope.filter(
            MockData.searchHits.filter { it.name.contains(keyword) || it.code.contains(keyword) || it.pinyin.contains(keyword.uppercase()) }
                .ifEmpty { MockData.searchHits.take(6) }
        )
    )

    // **至少 12 只**：热榜 chip 的两位数序号（10 起）是排版缺陷的高发区

    // 只给 8 只的话样张永远碰不到两位数序号 —— 样张骗人的又一种形态：**缺陷对话框之外**。
    /**
     * 热门搜索。
     *
     * 真机 `GlobalRepository.hotSearch()`（`:1011`）的口径是**本市场自选按 |涨跌幅| 排前 12**，
     * 不是全市场热搜榜。旧 mock 直接拿 A 股 `searchHits` 复制 12 条，于是港股/美股/期货模式的
     * 发现页顶栏排着「贵州茅台 宁德时代 中国平安」——A 股名字配港股标题（2026-12-06 读图抓到）。
     * 这里照真机口径现造：`MarketMode.defaultWatchlist` 取行情 → 按 |pct| 降序 → 前 12。
     * **条数必须 ≥12**：热搜 chip 前面的序号在第 10 名之后才变两位数，
     * 那条排版判据（`RefusalFallbackProbe`）就是拿两位数序号当用例的，给 6 条会让它永远绿不了。
     */
    override suspend fun hotSearch(): Result<List<SearchHit>> {
        if (mode() == MarketMode.CN) {
            return Result.Ok(MockData.stocks.sortedByDescending { kotlin.math.abs(it.pct) }.take(12).map {
                SearchHit(secid = it.secid, code = it.code, name = it.name, market = "沪A", pinyin = "")
            })
        }
        val qs = MockData.marketQuotes(mode())
        if (qs.isEmpty()) return Result.Err(mode().label + "热门搜索获取失败")
        return Result.Ok(
            qs.sortedByDescending { kotlin.math.abs(it.pct) }.take(12).map {
                SearchHit(secid = it.secid, code = it.code, name = it.name, market = mode().label, pinyin = "")
            },
        )
    }
    // 指数也要有自己的形状：否则行情页「指数走势」三张图会长得一模一样（都退回 stocks.first()）
    override suspend fun trends(secid: String, days: Int) = Result.Ok(
        MockData.trends(
            find(secid) ?: MockData.stocks.first()
        )
    )

    override suspend fun bars(secid: String, klt: Int, limit: Int) = Result.Ok(MockData.bars(secid, limit, klt))
    override suspend fun book(secid: String): Result<OrderBook> {
        val q = find(secid)
        return Result.Ok(MockData.book(q?.price ?: 100.0, seed = secid.hashCode()))
    }

    /**
     * 资金分档（样张用）。
     *
     * 为什么 mock 也要给：非 live 样张里资金卡以前**整块不出现**（`MarketRepository.capital` 默认 Err），
     * 于是"口径标注长什么样""差异提示长什么样"没有离线可看的画面，改版只能靠真机碰运气。
     * 这里给的是**明确标记为东财口径**的假数（`origin = "em"`），只用于看版式；
     * 真实数值永远来自 live 仓库。
     *
     * 港美/指数给 Err：与真机同口径（东财 fflow 对 116./105. 通常给不出这几档，
     * 通达信也没有港美逐笔），UI 那边要能处理"整卡不渲染"而不是显示「0.00 亿 流入」。
     */
    override suspend fun capital(secid: String): Result<Capital> {
        if (MockData.isIndex(secid) || !mode().supports(MarketFeature.CAPITAL)) {
            return Result.Err(mode().unsupported("资金分档"))
        }
        val seed = kotlin.math.abs(secid.hashCode())
        // 用有个性的比例：超大单主导、中单小单流出，和真实盘面常见的形状一致。
        val main = 3.1e8 + seed % 4.5e8
        return Result.Ok(
            Capital(
                secid = secid,
                mainNet = main,
                superNet = main * 0.62,
                largeNet = main * 0.38,
                mediumNet = -main * 0.21,
                smallNet = -main * 0.34,
                source = "东方财富·主力净流入",
                origin = "em",
            ),
        )
    }

    // 板块/榜单/成分股/资讯只有 A 股有——非 A 股一律 `Err(unsupported)`，与真机
    // `GlobalRepository` 完全同口径。不这么做的话，美股模式会显示「半导体 +4.86%
    // 中芯国际」这种 A 股板块（`tz-us-market.png` 里就是这个样子），看着像数据源给错了，
    // 实际是 mock 在编。硬约束：市场能给的才给，给不了的让 UI 隐藏整块。
    override suspend fun boards(kind: BoardKind, limit: Int): Result<List<Board>> =
        if (!mode().supports(MarketFeature.BOARDS)) Result.Err(mode().unsupported("板块"))
        else Result.Ok(if (kind == BoardKind.CONCEPT) MockData.concepts else MockData.boards)

    /**
     * 板块代理（港美/期货）。
     *
     * 2026-12-06 补：`MockRepository` 以前没实现它，落到 `MarketRepository` 的默认实现
     * 「当前数据实现未接入板块代理」—— 于是**离屏样张里的港股/美股行情页永远显示这句话**，
     * 而真机 `GlobalRepository.marketBoards()` 是会算出 SPDR ETF / 代表股等权代理的。
     * 结果是港美行情页"有没有板块代理卡、长什么样"在预览里根本核不了（截图骗人）。
     *
     * 现在的口径与真机一致：按 `BoardProxies.of(mode)` 取成员行情 → 等权平均 → 标 `proxy` 种类。
     * A 股返回真实行业板块（`proxy="index"`），这与 `MarketSwitchProbe` 的判据一致：
     * 非代理市场允许 Ok，但不许出现 etf/basket/category。
     */
    override suspend fun marketBoards(): Result<MarketBoards> {
        if (mode() == MarketMode.CN) {
            return Result.Ok(MarketBoards(rows = MockData.boards.take(16).map { b ->
                // A 股是真实行业板块，`members` 用家数（涨+跌），`leader` 取样例里的领涨股。
                BoardQuote(
                    label = b.name, code = b.code, pct = b.pct,
                    leaderName = b.leaderName, leaderPct = b.leaderPct,
                    proxy = "index", members = b.upCount + b.downCount,
                )
            }, note = "", known = true))
        }
        val proxies = com.ceres.data.boards.BoardProxies.of(mode().name)
        if (proxies.isEmpty()) return Result.Err(mode().label + "没有板块代理表")
        val all = proxies.flatMap { it.members }.distinct()
        // 成员名从真实名表取（自选/指数/期货品种表），取不到就退回裸代码——
        // 名字只影响「领涨是谁」那一行，不影响涨跌幅本身，所以降级是安全的。
        val byId = MockData.mockQuotes(all).associateBy { it.secid }
        val rows = proxies.mapNotNull { p ->
            val qs = p.members.mapNotNull { byId[it] }.filter { it.price > 0.0 }
            if (qs.isEmpty()) return@mapNotNull null
            val leader = qs.maxByOrNull { it.pct }
            BoardQuote(
                label = p.label, code = p.code, pct = qs.sumOf { it.pct } / qs.size,
                leaderName = leader?.name.orEmpty(), leaderPct = leader?.pct ?: 0.0,
                proxy = p.kind, members = qs.size,
            )
        }
        if (rows.isEmpty()) {
            return Result.Ok(MarketBoards(emptyList(), mode().label + "板块代理取不到行情（实为 mock 无此标的）", false))
        }
        val note = when (mode()) {
            MarketMode.US -> "SPDR 行业 ETF 代理（11 个 GICS 板块），不是官方行业指数"
            MarketMode.HK -> "行业代表股等权组合（恒生行业指数取不到），不是官方行业指数"
            else -> "同品种合约等权平均（分类来自本地品种表），不是官方板块指数"
        }
        return Result.Ok(MarketBoards(rows, note, true))
    }

    override suspend fun rank(kind: RankKind, limit: Int): Result<List<Quote>> =
        if (!mode().supports(MarketFeature.RANK)) Result.Err(mode().unsupported("排行榜"))
        else Result.Ok(
            when (kind) {
                RankKind.GAINERS, RankKind.AMOUNT, RankKind.NET_INFLOW -> MockData.gainers.take(limit)
                RankKind.LOSERS -> MockData.losers.take(limit)
                RankKind.TURNOVER -> MockData.stocks.sortedByDescending { it.turnover }.take(limit)
            }
        )

    /**
     * 条件筛选（2026-12-19 起量化页的唯一数据入口就是 `screenEx`，榜单兜底已拆）：
     * mock 的"全市场"就是 [MockData.stocks] 这十几只样张——**不标 `scannedFull`**
     * （界面会照实写「取样（非全市场）」，预览页不会把 16 只样张印成"全市场"）。
     */
    override suspend fun screenEx(filter: ScreenFilter): Result<ScreenResult> {
        if (!mode().supports(MarketFeature.SCREEN)) return Result.Err(mode().unsupported("条件筛选"))
        val rows = MockData.stocks
        val hits = com.ceres.data.screen.LocalScreen.filter(rows, filter)
        return Result.Ok(
            ScreenResult(
                quotes = hits,
                note = "本地样张（mock ${rows.size} 只，非真实全市场）",
                scanned = rows.size,
                scannedFull = false,
                scanNote = "样张：${rows.size} 只里命中 ${hits.size} 只",
            )
        )
    }

    override suspend fun constituents(boardCode: String, limit: Int): Result<List<Quote>> =
        if (!mode().supports(MarketFeature.CONSTITUENTS)) Result.Err(mode().unsupported("板块成分股"))
        else Result.Ok(MockData.constituents(boardCode, limit))
    /**
     * 资讯：传 secid 时按代码挑「像这只票的」标题（指数走市场级资讯）。
     *
     * 早期对所有 secid 都返回同一组个股新闻，于是指数页里出现「贵州茅台上调出厂价」
     * 这种串味内容（审计 P1）。这里用 secid 的哈希做稳定轮转，保证同一只票每次一致。
     */
    override suspend fun news(secid: String?, limit: Int): Result<List<NewsItem>> {
        if (!mode().supports(MarketFeature.NEWS)) return Result.Err(mode().unsupported("资讯"))
        // 不传 secid = 「本市场资讯」。真机 `GlobalRepository.marketNews()`（2026-12-06 新接）
        // 用本市场自选逐只取东财个股资讯、交错合并，所以三个非 A 股市场都**有**这块。
        // 旧 mock 不论哪个市场都返回同一组 A 股新闻（「央行开展4500亿元MLF操作」配港股标题），
        // 读图时看不出「这块到底接没接」——样张骗人的老毛病，这次反着来：mock 必须比真机更早暴露口径。
        val all = when (mode()) {
            MarketMode.CN -> MockData.news
            else -> MockData.marketNews(mode())
        }
        if (secid.isNullOrBlank()) return Result.Ok(all.take(limit))
        if (MockData.isIndex(secid)) {
            // 指数只看宏观/市场级：取前三条「大盘/资金/政策」性质的
            return Result.Ok(all.filterIndexed { i, _ -> i % 2 == 0 }.take(limit))
        }
        val start = (secid.hashCode() % all.size + all.size) % all.size
        val rotated = all.drop(start) + all.take(start)
        return Result.Ok(rotated.take(limit))
    }
    // 两市成交/涨跌家数只有 A 股有。非 A 股口径与真机一致：`GlobalRepository.breadth()`
    // 就是 `Result.Err(mode.unsupported("涨跌家数"))`，温度卡因此整块不渲染。
    // （别在这里返 `Result.Ok(null)` —— 契约是 `Result<Breadth>`，编译期就拦住了。）
    override suspend fun breadth() =
        if (mode() == MarketMode.CN) Result.Ok(MockData.breadth) else Result.Err(mode().unsupported("涨跌家数"))

    /**
     * 分红记录（离屏样张用，2026-11-29）。
     *
     * 为什么必须补这两个 override：不补就会落到契约默认体 `Err("分红记录未接入")`，
     * 样张上那一节永远印"取不到"——而真机走 `HybridRepository`（东财 `RPT_SHAREBONUS_DET`）
     * 是**有数据**的。样张骗人的第七种形态就是"mock 缺一个 override 把有数据的块渲染成空"。
     * 这里的数据形状照真源（`CompanySource.dividendRecords` 只会给已实施、有现金派息的行）。
     */
    override suspend fun dividendsEx(secid: String, limit: Int): Result<com.ceres.data.DividendList> {
        if (MockData.isIndex(secid)) {
            return Result.Ok(
                com.ceres.data.DividendList(known = false, note = "该标的是价格指数，没有分红记录")
            )
        }
        val rows = listOf(
            com.ceres.data.DividendRecord(
                period = "2025末期", exDate = "2026-06-19", planText = "每股派现金红利 5.28 元",
                status = "实施分配", cashPerShare = 5.28, currency = "CNY",
            ),
            com.ceres.data.DividendRecord(
                period = "2024末期", exDate = "2025-06-20", planText = "每股派现金红利 4.96 元",
                status = "实施分配", cashPerShare = 4.96, currency = "CNY",
            ),
            com.ceres.data.DividendRecord(
                period = "2023末期", exDate = "2024-06-21", planText = "每股派现金红利 4.32 元",
                status = "实施分配", cashPerShare = 4.32, currency = "CNY",
            ),
        ).take(if (limit <= 0) 3 else limit)
        return Result.Ok(com.ceres.data.DividendList(rows = rows, known = rows.isNotEmpty()))
    }

    override suspend fun dividends(secid: String) =
        when (val r = dividendsEx(secid, 10)) {
            is Result.Ok -> Result.Ok(r.value.rows)
            is Result.Err -> r
        }

    /**
     * 个股异动原因（离屏样张用）。
     *
     * 真源（同花顺 `anomaly-analysis-stock`）**只在当日有异动时才回行**，盘后常是空表，
     * 所以样张里必须能截到"有异动"的样子（否则这一节永远只能看到空态）。
     * 数据形状照真源：`tag_name` + `analysis_content` + `keyword_list`。
     */
    override suspend fun anomalies(secids: List<String>): Result<com.ceres.data.hithink.AnomalyList> {
        val target = secids.firstOrNull() ?: return Result.Err("没有可查询的代码")
        if (MockData.isIndex(target)) {
            return Result.Err("没有可查询的同花顺代码（异动接口只认沪深北；本次 1 只里 A 股 0 只）")
        }
        val name = find(target)?.name ?: "贵州茅台"
        return Result.Ok(
            com.ceres.data.hithink.AnomalyList(
                rows = listOf(
                    com.ceres.data.hithink.AnomalyItem(
                        secid = target, name = name, tag = "大涨",
                        content = "白酒板块午后集体走强，公司作为高端白酒龙头跟随放量上行；机构认为中秋动销数据好于预期。",
                        keywords = listOf("白酒", "消费复苏", "放量"),
                    ),
                    com.ceres.data.hithink.AnomalyItem(
                        secid = target, name = name, tag = "快速拉升",
                        content = "14:05 起连续三笔万手大单把股价从 +1.8% 拉至 +4.6%，同期板块整体上行 1.1%。",
                        keywords = listOf("大单", "快速拉升"),
                    ),
                ),
                requested = 1,
            )
        )
    }


    /**
     * 连板天梯（离屏样张用）。
     *
     * **样张必须能截到"有数据"的样子**：真源只在交易日盘后才有内容。2026-12-11 读图审计发现
     * 这里没有 override，`Model.kt` 的契约默认体就把「当前数据实现未接入连板天梯」印成了
     * 一整页空白 + 一个永远不会成功的「重试」按钮 —— 样张骗人第七形态复发。
     *
     * 形状照真源：`rows` 是"一只票 × 一天 × 一个梯队"的摊平行，`dates` 新→旧。
     * 只造最近 3 个交易日，这样样张同时能截到「有数据」与「该交易日没有连板数据」两种样子。
     * `note` 写明是样张，页面会印成一行小字 —— 演示数据不许冒充实时。
     */
    override suspend fun limitUpLadder(date: String): Result<com.ceres.data.hithink.LimitUpLadder> {
        val dates = recentTradeDays(10)
        val d0 = dates[0]
        val d1 = dates[1]
        val d2 = dates[2]
        // 代码/名称都取真实存在的中小盘题材股；`LadderRow` 没有价格字段，所以这里不会编出假价格。
        data class L(val secid: String, val code: String, val name: String, val board: String, val num: Int)
        val today = listOf(
            L("0.002681", "002681", "奋达科技", "AI芯片", 6),
            L("1.603189", "603189", "网达软件", "AI芯片", 4),
            L("0.300364", "300364", "中文在线", "AI应用", 4),
            L("0.000810", "000810", "创维数字", "AI眼镜", 3),
            L("0.002174", "002174", "游族网络", "AI应用", 3),
            L("1.600571", "600571", "信雅达", "金融科技", 3),
            L("0.002373", "002373", "千方科技", "智能交通", 2),
            L("1.600698", "600698", "湖南天雁", "低空经济", 2),
            L("0.300229", "300229", "拓尔思", "AI应用", 2),
            L("1.603990", "603990", "麦迪科技", "AI医疗", 2),
            L("0.002137", "002137", "实益达", "消费电子", 1),
            L("1.600639", "600639", "浦东金桥", "地产链", 1),
        )
        val previous = listOf(
            L("0.002681", "002681", "奋达科技", "AI芯片", 5),
            L("1.603189", "603189", "网达软件", "AI芯片", 3),
            L("0.000810", "000810", "创维数字", "AI眼镜", 2),
            L("1.600571", "600571", "信雅达", "金融科技", 2),
            L("0.002373", "002373", "千方科技", "智能交通", 1),
        )
        val rows = buildList {
            today.forEach {
                add(
                    com.ceres.data.hithink.LadderRow(
                        secid = it.secid, code = it.code, name = it.name, date = d0,
                        boardKey = it.board, boardNum = it.num,
                        sealNextDay = if (it.num >= 3) true else null,
                        signLevel = if (it.num >= 5) 2 else null,
                    ),
                )
            }
            previous.forEach {
                add(
                    com.ceres.data.hithink.LadderRow(
                        secid = it.secid, code = it.code, name = it.name, date = d1,
                        boardKey = it.board, boardNum = it.num,
                    ),
                )
            }
        }
        // `caps` 是**30 日窗口的合计**（真源口径，不是当日）；样张里给窗口总数，
        // 与当日家数不同——页面本来就不用它算当日分布，这里只为形状完整。
        val caps = mapOf("1板" to 41, "2板" to 12, "3板" to 6, "4板" to 2, "5板" to 1, "6板" to 1)
        return Result.Ok(
            com.ceres.data.hithink.LimitUpLadder(
                dates = dates,
                caps = caps,
                rows = rows,
                known = true,
                note = "样张数据（演示用，非实时）；第 3 个交易日留空用于截空态",
            ),
        )
    }

    /**
     * 龙虎榜（离屏样张用）。同 [limitUpLadder]：不补 override 就会印成整页「未接入」。
     * 同票多口径（"1 日累计 / 3 日累计"）是真源形状，页面按 secid 合并、每条口径各一行小字。
     */
    override suspend fun dragonTiger(date: String): Result<com.ceres.data.hithink.DragonTigerList> {
        val day = recentTradeDays(1).first()
        val rows = listOf(
            com.ceres.data.hithink.DragonTigerRow(
                secid = "0.002681", code = "002681", name = "奋达科技", pct = 10.02,
                netValue = 2.14e8, netRate = 8.6, buyValue = 3.02e8, sellValue = 8.8e7,
                limitReason = "日涨幅偏离值达 7%", rangeDays = 1, orgNetValue = 1.62e8,
            ),
            com.ceres.data.hithink.DragonTigerRow(
                secid = "0.002681", code = "002681", name = "奋达科技", pct = 10.02,
                netValue = 3.41e8, netRate = 5.2, buyValue = 5.10e8, sellValue = 1.69e8,
                limitReason = "连续三个交易日涨幅偏离值累计达 20%", rangeDays = 3, orgNetValue = 2.88e8,
            ),
            com.ceres.data.hithink.DragonTigerRow(
                secid = "1.603189", code = "603189", name = "网达软件", pct = 9.98,
                netValue = -6.2e7, netRate = -3.1, buyValue = 1.10e8, sellValue = 1.72e8,
                limitReason = "日涨幅偏离值达 7%", rangeDays = 1, orgNetValue = -4.1e7,
            ),
            com.ceres.data.hithink.DragonTigerRow(
                secid = "0.300364", code = "300364", name = "中文在线", pct = 20.01,
                netValue = 1.06e8, netRate = 4.4, buyValue = 2.20e8, sellValue = 1.14e8,
                limitReason = "日涨幅达 15%", rangeDays = 1, orgNetValue = 8.2e7,
            ),
        )
        return Result.Ok(
            com.ceres.data.hithink.DragonTigerList(
                tradeDate = day,
                rows = rows,
                stockCount = 3,
                known = true,
                note = "样张数据（演示用，非实时）",
            ),
        )
    }

    /** 样张用的"最近 N 个交易日"（跳过周末，不含节假日表 —— 只为日期形状真实，不作交易判断）。 */
    private fun recentTradeDays(n: Int): List<String> {
        var d = java.time.LocalDate.now()
        val out = ArrayList<String>(n)
        while (out.size < n) {
            val w = d.dayOfWeek
            if (w != java.time.DayOfWeek.SATURDAY && w != java.time.DayOfWeek.SUNDAY) out.add(d.toString())
            d = d.minusDays(1)
        }
        return out
    }

    override suspend fun detail(secid: String): Result<StockDetail> {
        val q = find(secid) ?: MockData.stocks.first()
        val idx = MockData.isIndex(secid)
        val dv = MockData.dividendOf(secid)
        return Result.Ok(
            StockDetail(
                quote = q,
                trends = MockData.trends(q),
                bars = MockData.bars(secid, 120),
                // 指数没有五档：给 null，详情页整块不渲染（同花顺对指数也不显示盘口）
                book = if (idx) null else MockData.book(q.price, seed = q.secid.hashCode()),
                // 指数详情用市场级资讯，个股用自己那份轮转（同上 news() 的规则）
                news = (news(secid, 4) as? Result.Ok)?.value.orEmpty(),
                // 指数没有分红/公司简介：给默认值（known=false → UI 显示 `—`），别编 0%
                dividendPerShare = if (idx) 0.0 else dv.first,
                dividendYear = if (idx) 0 else dv.second,
                dividendKnown = !idx && dv.third,
                profile = if (idx) null else MockData.profileOf(secid),
            )
        )
    }
}
