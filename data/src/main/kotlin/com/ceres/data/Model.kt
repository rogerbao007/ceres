package com.ceres.data

import com.ceres.data.bond.ConvertibleBond
import com.ceres.data.news.NewsArticle
import com.ceres.data.news.NewsArticleFetcher

/**
 * Shared domain model. Plain Kotlin, no dependencies — compiled for Android and for the
 * desktop preview renderer alike.
 */

/** A quote row: index, stock, ETF or board. `secid` is the canonical eastmoney id, e.g. "1.600519". */
/**
 * 成交量单位（lead 2026-11-26 裁决 B1）。
 *
 * 为什么要一个枚举，而不是"约定港美乘 100"：
 *  - 港美源给的是**股**、A 股源给的是**手**，同一个 `Quote.volume` 字段两种量纲；
 *  - UI 只有拿到单位才能渲染成「4.67万手」或「4797.4万股」；
 *  - 如果让 UI 按市场 `if (market == HK) …` 判断，那么"数据层说股、UI 又说手"这类错位
 *    永远只能靠人记得，而记不住的时候就是"8069.25万手"（实际 8069 万股）那种事故。
 *
 * 所以：**单位由数据层声明**，UI 只按单位格式化，缺省回落 [HANDS]（A 股/ETF/转债都是手）。
 */
enum class VolumeUnit(val label: String, val zh: String) {
    /** 手（1 手 = 100 股）。A 股、ETF、可转债。 */
    HANDS("手", "手"),
    /** 股。港股、美股（源给的就是股，不做 ÷100，避免二次换算）。 */
    SHARES("股", "股"),
    ;

    companion object {
        /** 缺省单位：历史数据与 A 股一致，按手。 */
        fun default(): VolumeUnit = HANDS
    }
}

data class Quote(
    val secid: String,
    val code: String,
    val name: String,
    val price: Double,
    val prevClose: Double,
    val open: Double = price,
    val high: Double = price,
    val low: Double = price,
    val volume: Double = 0.0,     // 量，单位见 volumeUnit（A 股/ETF/转债=手，港美=股）
    /** 成交量单位。数据层声明，UI 只按它格式化 —— 见 [VolumeUnit] 的 KDoc。 */
    val volumeUnit: VolumeUnit = VolumeUnit.HANDS,
    val amount: Double = 0.0,     // 元
    /**
     * 主力净流入（元）。0 表示"该源不给这一列"，不是"净流入为 0"——
     * 排行榜 `rank(NET_INFLOW)` 靠它排序与显示，东财 clist 的 f62 与新浪
     * `MoneyFlow.ssl_bkzj_ssggzj` 的 netamount 都落在这里。
     */
    val netInflow: Double = 0.0,
    val turnover: Double = 0.0,   // %
    val pe: Double = 0.0,
    val pb: Double = 0.0,
    val marketCap: Double = 0.0,  // 总市值 元
    val floatCap: Double = 0.0,   // 流通市值 元
    val amplitude: Double = 0.0,  // 振幅 %
    val limitUp: Double = 0.0,
    val limitDown: Double = 0.0,
    val suspended: Boolean = false,
    // ---- 以下四项只有通达信 7709 快照给得出来（HTTP 源不提供），0 表示"该源没有这个字段" ----
    /** 涨速：最近几分钟每分钟涨幅（%），同花顺列表里那一列。 */
    val riseSpeed: Double = 0.0,
    /** 委比 %（(买量-卖量)/(买量+卖量)）。 */
    val entrustRatio: Double = 0.0,
    /** 内盘（主动卖）手数。 */
    val insideVolume: Double = 0.0,
    /** 外盘（主动买）手数。 */
    val outsideVolume: Double = 0.0,
    /**
     * 持仓量（期货，手）。0 = 该源没给（新浪 `nf_*` 第 14 段才有，股票恒 0）。
     * 与 [volume] 的区别：volume 是**今天成交了多少手**，openInterest 是**收盘后还留着多少手**。
     */
    val openInterest: Double = 0.0,
    /**
     * 当日结算价（期货）。0 = 该源没给。
     * 期货的涨跌幅基准是**昨结算价**（[prevClose] 在期货里存的就是它），不是昨收盘——
     * 这也是为什么期货的 pct 与股票口径不能直接比。
     */
    val settle: Double = 0.0,

    val weekHigh52: Double = 0.0,
    val weekLow52: Double = 0.0,

    val stale: Boolean = false,
    /**
     * 这份行情的数据时间（epoch ms）。骨架一定 > 0。
     *
     * **0 有两种来历，UI 必须区分**（判定在 `SourceAdmin.TDX_NO_TIMESTAMP_NOTE`）：
     * - TDX（报价首腿）**协议里没有时间戳字段**，所以它回的 `quoteAt` 恒为 0 —— 这是
     *   "这个源不提供这类字段"，不是"取不到"。UI 按延迟量级展示（「实时 · 几秒」），
     *   **不要**显示"更新于 00:00"或拿当前时间补齐。
     * - 其它源真的没给（极少）：同样按"无时间"处理，别编。
     */
    val quoteAt: Long = 0L,
    /**
     * 这一行里**哪些字段不可信/没存**（字段名用本类 companion 的常量）。
     *
     * 两类来源都记这里（2026-12-23 B-FMT-02）：
     * 1. **骨架首帧**：骨架文件是列式 TSV，某列缺失或为空时解码侧不能悄悄回填 0 ——
     *    0 在资金字段上会被读成"内外盘/委比确实为 0"，那是把"没存"说成"市场事实"。
     * 2. **腿本身不提供的字段**：港美/期货行情源只有价、量、额（腾讯 f37/f39/f44…、新浪
     *    `parseSinaQuotes`），`marketCap/pb/floatCap/limitUp/limitDown/pe/turnover/amplitude` 等
     *    根本没有这一列（[com.ceres.data.global.GlobalEndpoints] 的 `quoteOf` 填 0）——
     *    0 占位不代表"确实为 0"，字段名必须写进这里，UI 与统计据此显示 `—` 而不是 0。
     *
     * 缺失列保留 0 占位的同时把字段名记进这里，UI（如 `AnalystsCapital`、估值格）必须据此
     * 跳过判断或显示 `—`，不能当真实数据。
     */
    val partialFields: Set<String> = emptySet(),
) {

    val hasPrice: Boolean get() = price > 0.0
    /**
     * 涨跌额。**昨收未知（`prevClose <= 0`）或没有最新价（`price <= 0`）时必须是 0**。
     *
     * 2026-11-23 复盘：这一行原来是无条件 `price - prevClose`，于是任何"没给昨收"的标的
     * （停牌恢复、部分港美股、退市转债）都会把**现价当涨跌额**显示出来（茅台 1485.75 会显示
     * "+1485.75"）。上游 OpenStock 在 `Quote.change` 上也有同类语义，这里按"没有参照就是没有涨跌"处理。
     */
    val change: Double get() = if (hasPrice && prevClose > 0) price - prevClose else 0.0
    val pct: Double get() = if (hasPrice && prevClose > 0) (price - prevClose) / prevClose * 100.0 else 0.0
    /** 方向同理：没有昨收/没有现价就没有"涨"，否则 `price > 0 > prevClose=0` 会把它们全标成红色向上。 */
    val isUp: Boolean get() = hasPrice && prevClose > 0 && price > prevClose
    val isFlat: Boolean get() = hasPrice && prevClose > 0 && price == prevClose

    val pctText: String
        get() = when {
            !hasPrice || prevClose <= 0 -> "—"
            pct == 0.0 -> String.format(java.util.Locale.US, "%.2f%%", 0.0)
            else -> String.format(java.util.Locale.US, "%+.2f%%", pct)
        }
    val changeText: String
        get() = when {
            !hasPrice || prevClose <= 0 -> "—"
            change == 0.0 -> String.format(java.util.Locale.US, "%.2f", 0.0)
            else -> String.format(java.util.Locale.US, "%+.2f", change)
        }

    /**
     * 涨跌停状态（A 股口径）：只有**封板**才返回 [LimitState.UP] / [LimitState.DOWN]。
     *
     * 为什么放在 data 层：设置项「涨跌停高亮」要在自选行与个股页 hero 用同一个判据，
     * 两处各写一份「pct >= 9.8 算涨停」一定会漂移（ST 是 5%、创业板/科创是 20%、
     * 北交所 30%、转债不设限）。而且**不能自己按百分比猜** —— 涨跌停价是按昨收
     * 四舍五入到分的整齐数字，低价股差一分钱就不到板。
     *
     * 优先用行情源给的 `limitUp/limitDown`（通达信有），没有就按代码段推比例再算：
     * 主板 10%、ST 5%、创业板/科创板 20%、北交所/新三板 30%、港美期/转债/指数不判。
     */
    val limitState: LimitState
        get() {
            if (price <= 0 || prevClose <= 0) return LimitState.NONE
            var up = limitUp
            var down = limitDown
            if (up <= 0 || down <= 0) {
                val ratio = limitRatio()
                if (ratio <= 0) return LimitState.NONE
                up = roundToCents(prevClose * (1 + ratio))
                down = roundToCents(prevClose * (1 - ratio))
            }
            // 半分钱容差：涨跌停价总是两位小数，浮点比较不能用 ==
            return when {
                price >= up - 0.005 -> LimitState.UP
                price <= down + 0.005 -> LimitState.DOWN
                else -> LimitState.NONE
            }
        }

    /**
     * 涨跌停幅度；0 = 这个标的没有涨跌停。
     *
     * 规则表来自 tdx 用真实快照对账过的版本（`LimitStateCheck`：17 条离线规则 + 12 只真实标的，
     * 两套推导差值全 0.00）。**顺序即优先级**，改任何一条都要重跑那个探针：
     *  1. 只有沪深(1/0)与北交所(2)市场参与判定；港 116 / 美 105-107 / 期 113 一律不判。
     *  2. 指数不判：沪 000/880/881/999、深 399、北证 899。
     *  3. 转债不判：沪 110/111/113/118、深 123/127/128（都在 11x/12x/13x 里）、北交所私转 810/821。
     *  4. 北交所 A 股 30%：92x（新段）与 43/83/87（存量主力都在 83/87）。
     *  5. 注册制板块 20%：300/301/688/689 —— **其 ST 仍是 20%**，不受第 6 条影响。
     *  6. 主板 ST 5%，其余主板 10%（含 ETF/LOF：510300、158000 实测 10%）。
     *
     * 已知不覆盖（诚实标注，别当成 bug）：两网退市/老三板 400xxx（无权威口径，先不判）、
     * 新股上市首日（主板 44%、注册制首日无限制，字段里判断不出来）。
     */
    fun limitRatio(): Double {
        val head = secid.substringBefore('.', "")
        if (head != "1" && head != "0" && head != "2") return 0.0
        val c = code
        // 指数：上证/板块 000、880、881、999；深证 399；北证 899
        if (head == "1" && (c.startsWith("000") || c.startsWith("880") ||
                c.startsWith("881") || c.startsWith("999"))) return 0.0
        if (head == "0" && c.startsWith("399")) return 0.0
        if (head == "2" && c.startsWith("899")) return 0.0
        // 转债：11x/12x/13x（沪 110/111/113/118、深 123/127/128）+ 北交所私募债 810/821
        if (c.startsWith("11") || c.startsWith("12") || c.startsWith("13")) return 0.0
        if (head == "2" && (c.startsWith("810") || c.startsWith("821"))) return 0.0
        // 300/301/688/689 先判，注册制板块的 ST 也是 20%
        if (c.startsWith("300") || c.startsWith("301") || c.startsWith("302") ||
            c.startsWith("688") || c.startsWith("689")) return 0.20
        // 北交所 A 股 30%。
        // **head 必须是 0/1/2 三选一**：东财把北交所挂在市场 0（`0.920002`），
        // 只判 `head == "2"` 会让这条分支永不命中，920xxx 一路掉到主板规则算成 10%

        // （昨收 45.37 的 ±30%），我们当时给的是 49.91/40.83（±10%）。
        if ((head == "0" || head == "1" || head == "2") &&
            (c.startsWith("92") || c.startsWith("43") || c.startsWith("83") || c.startsWith("87"))
        ) return 0.30
        // 老三板/两网退市 400xxx：口径不明确，宁可不判也不要给错价
        if (head == "0" || head == "1") {
            if (c.startsWith("4")) return 0.0
        }
        val st = name.contains("ST", ignoreCase = true)
        return if (st) 0.05 else 0.10
    }

    companion object {
        const val FIELD_RISE_SPEED = "riseSpeed"
        const val FIELD_ENTRUST_RATIO = "entrustRatio"
        const val FIELD_INSIDE_VOLUME = "insideVolume"
        const val FIELD_OUTSIDE_VOLUME = "outsideVolume"
        const val FIELD_SUSPENDED = "suspended"
        const val FIELD_OPEN_INTEREST = "openInterest"
        const val FIELD_SETTLE = "settle"
        // B-FMT-02：下列常量用于「源没给这一列」→ partialFields（港美/期货腿恒缺的那些列）。
        const val FIELD_VOLUME = "volume"
        const val FIELD_AMOUNT = "amount"
        const val FIELD_PE = "pe"
        const val FIELD_PB = "pb"
        const val FIELD_MARKET_CAP = "marketCap"
        const val FIELD_FLOAT_CAP = "floatCap"
        const val FIELD_TURNOVER = "turnover"
        const val FIELD_AMPLITUDE = "amplitude"
        const val FIELD_LIMIT_UP = "limitUp"
        const val FIELD_LIMIT_DOWN = "limitDown"
        const val FIELD_WEEK_HIGH_52 = "weekHigh52"
        const val FIELD_WEEK_LOW_52 = "weekLow52"
    }
}

/** 涨跌停封板状态。 */
enum class LimitState { NONE, UP, DOWN }

/** 四舍五入到分（涨跌停价的口径：交易所按分取整，不是截断）。 */
private fun roundToCents(v: Double): Double = kotlin.math.round(v * 100.0) / 100.0

/** One intraday point. */
data class TrendPoint(
    /**
     * 时间标签（口径统一说明，2026-12-23 B-05）：
     * - 单日分时：`HH:mm`（如 `"09:31"`）；
     * - 多日分时（`trends(days>1)`）：`MM-dd HH:mm` 或 `yyyy-MM-dd HH:mm`（历史段/今段），
     *   界面用 [day]（每个交易日首点 `yyyy-MM-dd`）判换天，不要只按字符串猜格式。
     */
    val time: String,
    val price: Double,
    val avg: Double,
    val volume: Double,
    /**
     * 昨收（基准价），**只有源在分时响应里明确给了才有值**，其余一律 `null`。
     *
     * 为什么要放在这里：港股分时的纵轴要有基准（昨收画一条虚线、算涨跌幅），而这个值
     * 腾讯 `minute/query` **不给**、新浪港股分时**只在当天首点给一次**。以前数据层不传，
     * UI 只能画绝对价。
     *
     * 规矩：**不许**拿快照腿的昨收来"补"（那会变成两个时间点的数拼在一条曲线上，
     * 且快照在盘前盘中口径不同）；不许给每个点都填一遍（会让"首点带基准"这个事实消失）。
     */
    val prevClose: Double? = null,

    val day: String = "",
)

/**
 * 自选/列表里那张小走势线要的一条序列。
 *
 * 为什么不是裸 `List<TrendPoint>`：UI 需要知道"这条线是不是旧的"。数据层常有
 * "分时没有、退到 60 分钟 K、再退到日 K"的降级，这时候数据是真的（能画），但**时间不是今天的**。
 * 所以返回值必须自带 [stale] 与 [at]（末根的时间/日期），UI 才敢标"旧数据"而不是假装实时。
 *
 * @param source 实际命中的档位（`trends` / `bars60` / `barsDay` / `indexDay`），排障时能一眼看出走的是哪条腿
 */
data class MiniSeries(
    val points: List<TrendPoint>,
    val stale: Boolean = false,
    val at: String = "",
    val source: String = "",
)

/** OHLCV bar. */
data class Bar(
    val date: String,
    val open: Double,
    val close: Double,
    val high: Double,
    val low: Double,
    val volume: Double,
    val amount: Double,
    /**
     * K 线量的单位（B11，lead 2026-11-26 裁决）。
     *
     * 与 [Quote.volumeUnit] 同一个枚举、同一条原则：**单位由数据层声明**。
     * A 股/ETF/可转债的源给的就是手（腾讯 `qfqday` 第 5 列、同花顺、tushare 全是手）；
     * 港美源给的是股（腾讯 `hkfqkline` 第 5 列、新浪美 K `v`），所以港美标 [VolumeUnit.SHARES]
     * 且**不做 ÷100**——把股折成手再让 UI 写"手"，等于把 2681 万股说成 26.8 万手。
     */
    val volumeUnit: VolumeUnit = VolumeUnit.HANDS,
    /**
     * 这根 K 线所在的**这一份序列**是不是"还没补到今天"（2026-11-26 自查 P1，Lead 裁定）。
     *
     * 为什么不是每根一个标记：陈旧是**整份**的属性——缓存键 `bars:secid:klt` 不带日期，
     * 昨晚落的 240 根今早原样返回，末根停在昨天。判据是"末根日期 != 该市场的
     * `MarketClock.dataSourceDay()`"，命中就把整份标 `stale=true`，同时**后台补**
     * （不改成本次调用去重拉全量历史：19 只 × 5 年 ≈ 每天几十 MB）。
     *
     * 语义边界：`stale=true` 只影响显示（图表可以标"截至上一交易日"），**不影响返回 240 根**——
     * 空图比旧图更坏。A 股那条腿由 `local/BarsGate.kt` 判"要不要补尾巴"，这里的 stale
     * 只反映"补没补上"，不参与"要不要补"的决策。
     */
    val stale: Boolean = false,
)

/** Order book: 5 levels each side, price + 手. */
data class BookLevel(val price: Double, val volume: Double)

data class OrderBook(
    val bids: List<BookLevel>,
    val asks: List<BookLevel>,
)

enum class BoardKind { INDUSTRY, CONCEPT, REGION }

/**
 * 板块的一个大类（行业 9 / 概念 8 / 地区 1 里的一个）。
 *
 * [count] 是这一类的板块数（不是成分股数）；[avgPct] 是这类板块涨幅的算术平均（不是加权，
 * 因为没有板块权重）；[topCode]/[topName] 是这类里涨幅最高的那个板块，界面拿它做副标题。
 */
data class BoardGroup(
    val name: String,
    val kind: BoardKind,
    val count: Int,
    val avgPct: Double = 0.0,
    val topCode: String = "",
    val topName: String = "",
)


data class BoardQuote(
    /** 展示名：「科技」「黑色」「科技/互联网」。 */
    val label: String,
    /** 内部代码：美股 = ETF 的 secid（`105.XLK`），港股 = `hk.basket.tech`，期货 = `fut.ferrous`。 */
    val code: String,
    /** 该板块今日涨跌幅（%）。多成员时是**等权平均**（不加权，因为拿不到权重）。 */
    val pct: Double,
    /** 板块内今天最强的那个成员（名字）。空 = 没取到。 */
    val leaderName: String = "",
    val leaderPct: Double = 0.0,
    /**
     * 这个数是怎么来的：
     * - `etf`：SPDR 行业 ETF 本身的涨跌（美股）
     * - `basket`：代表股等权平均（港股）
     * - `category`：同类合约等权平均（期货）
     * - `index`：真实行业指数（只有 A 股）
     */
    val proxy: String = "index",
    /** 参与计算的成员数（1 = ETF；0 = 没算成）。 */
    val members: Int = 0,
)

/**
 * 一个市场的"板块代理"结果。
 *
 * [note] 必须是**人话**，且必须说清"这是代理、不是官方行业指数"——UI 会原样显示在标题下。
 * [known] = false 表示"这个市场连代理都拼不出来"（例如港股行情腿全挂），此时 [rows] 为空，
 * 页面应显示 [note] 而不是空表格。
 */
data class MarketBoards(
    val rows: List<BoardQuote> = emptyList(),
    val note: String = "",
    val known: Boolean = true,
) {
    val isEmpty: Boolean get() = rows.isEmpty()

    /** 领涨的那一个（页面标题"今日领涨：能源 +2.05%"用）。 */
    val top: BoardQuote? get() = rows.maxByOrNull { it.pct }

    companion object {

        fun proxyOf(mode: com.ceres.data.MarketMode): String = when (mode) {
            com.ceres.data.MarketMode.CN -> "index"
            com.ceres.data.MarketMode.HK -> "basket"
            com.ceres.data.MarketMode.US -> "etf"
            com.ceres.data.MarketMode.FUT -> "category"
        }

        /** 给人看的代理说明（页面副标题直接用）。 */
        fun proxyLabel(mode: com.ceres.data.MarketMode): String = when (proxyOf(mode)) {
            "etf" -> "SPDR 行业 ETF 代理"
            // 括号里的原因归 `MarketBoards.note`（数据层的那句人话），标题只写"是什么"，
            // 否则卡片标题与正文会把同一句说两遍（2026-11-26 轮值样张）。
            "basket" -> "行业代表股等权组合"
            "category" -> "同品种合约等权"
            else -> "东财行业板块"
        }
    }
}

/**
 * 板块 [Board.code] 的代码体系。
 *
 * 东财用 `BK0475`、通达信用 `881376`（板块行 `0x054B`）、新浪用 `new_blhy`/`gn_hwqc`、
 * 同花顺用 `886042.TI`。**只有东财 BK 码能被 `constituents()`（clist `fs=b:<code>`）解析**，
 * 其余三套拿去做成分股查询必然空 —— 所以在 [Board.code] 里显式声明是哪套，不许靠猜。
 */
enum class BoardCodeKind { BK, THS, TDX, SINA }

data class Board(
    val code: String,
    val name: String,
    val pct: Double,
    val upCount: Int = 0,
    val downCount: Int = 0,
    val leaderName: String = "",
    val leaderPct: Double = 0.0,
    val netInflow: Double = 0.0,
    /**
     * 同一板块在**其他数据源**里的代码（目前是同花顺的 `886042.TI` 这类）。
     *
     * 为什么不直接把 `code` 换成同花顺代码：`code` 被 `Route.Board`、自选板块、热力图三处当主键用，
     * 改语义等于改路由契约。所以主键始终是东财 BK 码，别名只是"东财这条腿挂了时，还能按别名反查"。
     */
    val aliases: List<String> = emptyList(),
    /**
     * [code] 属于哪套代码体系。缺省 [BoardCodeKind.BK]（东财板块码，与历史契约一致）。
     *
     * 2026-12-23 审计（B-04）：同花顺/通达信兜底时曾经把 `886042.TI` / `881376` 直接塞进 `code`，
     * 却仍按 BK 码语义交给 `constituents()` → `b:881376` 查不到任何东西。现在兜底必须标体系，
     * 消费方据此决定能不能拿去查成分股（非 BK 直接拒，不再盲试）。
     */
    val codeKind: BoardCodeKind = BoardCodeKind.BK,
    /** 骨架（磁盘旧数据）：UI 必须标「上次 HH:mm」，不能当实时板块涨幅。 */
    val stale: Boolean = false,
    /** 这份数据的落盘时间（epoch ms），0 = 实时源。 */
    val at: Long = 0L,
    /**
     * 板块成交额（元）。行情页的「热度」排序用它：**成交额越大 = 资金越活跃 = 热度越高**。
     * 东财来自 clist `f6`、通达信来自板块行 `amount`、新浪来自板块行第 8 列；0 = 该源没给。
     */
    val amount: Double = 0.0,
    /** 仅源明确给出的板块分类；旧缓存和分类不明的来源不猜。 */
    val boardKind: BoardKind? = null,
)

enum class RankKind { GAINERS, LOSERS, TURNOVER, AMOUNT, NET_INFLOW }

data class SearchHit(
    val secid: String,
    val code: String,
    val name: String,
    val market: String,   // 沪A / 深A / 港股 / 美股 / 指数 / 板块
    val pinyin: String = "",
)

/** 逐笔成交（通达信 0x0FC5 给的当日明细）。 */
data class Trade(
    val time: String,
    val price: Double,
    val volume: Double,   // 手
    val amount: Double,   // 元
    /** 1 = 主动买（外盘），-1 = 主动卖（内盘），0 = 不明 */
    val side: Int,
)

data class NewsItem(
    val id: String,
    val title: String,
    val summary: String,
    val source: String,
    val time: String,     // "11-21 09:31"
    val url: String = "",
)


data class Breadth(
    val limitDown: Int,
    val down: Int,
    val flat: Int,
    val up: Int,
    val limitUp: Int,
    val totalAmount: Double = 0.0,
    /** 骨架（磁盘旧数据）：UI 必须标「上次 HH:mm」。 */
    val stale: Boolean = false,
    /** 落盘时间（epoch ms），0 = 实时源。 */
    val at: Long = 0L,
) {
    /** 涨跌停家数是否可信（-1 = 没拿到池子，UI 必须写「—」而不是 0）。 */
    val limitUpKnown: Boolean get() = limitUp >= 0
    val limitDownKnown: Boolean get() = limitDown >= 0

    /**
     * 总家数 = 跌 + 平 + 涨。
     *
     * **不要写成五段相加**：所有源（东财 / 新浪 / 通达信）口径一致，[up] 已含涨停、[down] 已含跌停，
     * 再加上 [limitUp]/[limitDown] 就是把同一批股票数两遍。
     */
    val total: Int get() = up.coerceAtLeast(0) + down.coerceAtLeast(0) + flat.coerceAtLeast(0)

    /**
     * 比例条用的互斥五段：[up] 减掉涨停、[down] 减掉跌停。
     *
     * 为什么不在数据层"存"互斥值：各家源的原始口径就是包含式（跨源可比），互斥只是画图需要，
     * 谁画谁减，避免数据层存两份互相打架的数。
     */
    val upExclusive: Int get() = (up - limitUp.coerceAtLeast(0)).coerceAtLeast(0)
    val downExclusive: Int get() = (down - limitDown.coerceAtLeast(0)).coerceAtLeast(0)
}

/** Aggregated payload for the stock detail page. */
data class StockDetail(
    val quote: Quote,
    val trends: List<TrendPoint> = emptyList(),
    val bars: List<Bar> = emptyList(),
    val book: OrderBook? = null,
    val news: List<NewsItem> = emptyList(),
    /** 当日逐笔（通达信源才有，HTTP 源留空）。 */
    val trades: List<Trade> = emptyList(),
    /**
     * 最近一个**已实施**年度的每股现金分红（元/股，税前）。
     *
     * 为什么是"每股"而不是股息率：股息率要用**现价**算，而现价每秒在变——放在数据层算，
     * 缓存里的股息率就会和屏幕上的价格对不上。UI 拿 [dividendPerShare] / quote.price 自己算，
     * 并用 [dividendYear] 标注"按 2025 年度分红"。
     *
     * [dividendKnown]=false 时这个 0.0 **不代表不分红**，只代表"没查到"（港股/美股/报表不可达）。
     */
    val dividendPerShare: Double = 0.0,
    /** 上面那个分红对应的会计年度（如 2025）。0 = 未知。 */
    val dividendYear: Int = 0,
    /**
     * 是否查询成功。true + `dividendPerShare == 0.0` 才是"披露过但没现金分红"；
     * false 一律当"取不到"，UI 应显示 `—` 而不是 `0.00%`。
     */
    val dividendKnown: Boolean = false,

    val dividendPctTtm: Double = 0.0,
    /** false = 没取到（无 token / 非 A 股 / 该票不分红以外的原因）。true + 0.0 才是"确实没有股息率"。 */
    val dividendPctKnown: Boolean = false,
    /** 公司简介；取不到就是 null，UI 整块不渲染（不要给空壳卡片）。 */
    val profile: StockProfile? = null,

    val problems: Map<String, String> = emptyMap(),
    /**
     * 近 **252 个交易日**（我们自己从日 K 算，[high252d]/[low252d]）的最高价/最低价。0 = 算不出来
     * （K 线不足 60 根：新股/停牌太久），**不是"没有高低点"**。
     *
     * 为什么名字里带 `252d`：源里另有一个"它自己声称的 52 周"（`srcHigh52w`），
     * 两个窗口不一样长（252 个交易日 ≈ 自然年，源可能按 365 天算），**不许混用一个字段**，
     * 否则同一屏上"距 52 周高点 -12%"和"52 周最高 360.83"会互相矛盾。
     */
    val high252d: Double = 0.0,
    val low252d: Double = 0.0,
    /**
     * 现价距 [high252d] 的百分比（**负数 = 低于高点**，0 = 正好在高点）。
     *
     * 分母固定用 [high252d]。**UI 不许自己再算一遍**：分母该用区间最高价还是当日收盘价是两个口径，
     * 各算一遍必然出现两个数。
     */
    val offHighPct: Double = 0.0,
    /**
     * **源自己声称的** 52 周最高/最低（目前只有 Finnhub `metric.52WeekHigh/52WeekLow`，美股 + 配了 Key）。
     * 0 = 没有。与 [high252d] 是两个口径：那个是我们按 252 根日 K 算的，这个是源给的。
     */
    val srcHigh52w: Double = 0.0,
    val srcLow52w: Double = 0.0,
    /**
     * 这一帧是不是磁盘骨架首帧；普通网络取数时为 null。
     *
     * [SkeletonFrame.pending] 里的段只是"骨架没存、正在补取"，**绝不是失败**：
     * 它们不会写进 [problems]（`problems` 只放真实错误），UI 也要显示"正在补取…"而不是
     * "暂无/取不到"，并据此触发一次绕过骨架闸门的网络刷新。
     */
    val skeleton: SkeletonFrame? = null,
)

/** 骨架首帧的元数据：数据时间 + 这一帧实际含有的段 + 仍缺、等待补取的段。 */
data class SkeletonFrame(
    /** 骨架数据自己的时间（epoch ms），与 `Quote.quoteAt` 同源。 */
    val at: Long,
    /** 本帧里已有内容的段（至少含 [QUOTE]；有五档时含 [BOOK]；补位命中的资讯/资料也会列入）。 */
    val present: Set<String> = emptySet(),
    /** 骨架没有、正在按网络刷新补取的段（[TRENDS]/[BARS]/[TRADES]/[NEWS]/[PROFILE]…）。 */
    val pending: Set<String> = emptySet(),
) {
    companion object {
        const val QUOTE = "QUOTE"
        const val BOOK = "BOOK"
        const val TRENDS = "TRENDS"
        const val BARS = "BARS"
        const val TRADES = "TRADES"
        const val NEWS = "NEWS"
        const val PROFILE = "PROFILE"
        const val DIVIDEND = "DIVIDEND"
    }
}

/** 公司简介（东财 F10）。字段都可能为空串——源里就是这么缺的，别补假值。 */
data class StockProfile(
    /** 公司全称，如"贵州茅台酒股份有限公司"。 */
    val fullName: String = "",
    /** 东财行业（EM2016 的最后一段，如"白酒"）。 */
    val industry: String = "",
    /** 主营业务一句话，如"茅台酒及系列酒的生产与销售"。 */
    val business: String = "",
    /** 上市日期 `yyyy-MM-dd`。 */
    val listDate: String = "",
    /** 地域板块，如"贵州省"。 */
    val region: String = "",
)

/**
 * 一条分红记录（港美 F10 的 `RPT_HKF10/USF10_INFO_DIVIDEND`）。
 *
 * [period] 是**源原文**（`2025末期` / `2026季度分配`）——年度只能从这里取，
 * 不许用公告日期推年份：腾讯 2025 末期股息是 2026-05-13 公告的，按公告年推会差整年。
 *
 * [cashPerShare]/[currency] 只有在 [planText] 的自然语言能**无歧义解析**时才有值
 * （整句恰好一个数字）；多数字（如"派0.5港元及特别股息0.2港元"）一律 null，UI 显示「未标注」。
 */
data class DividendRecord(
    /** 期间原文，如 `2025末期`；源没给就空串。 */
    val period: String = "",
    /** 除权日 `yyyy-MM-dd`；源没给就空串。 */
    val exDate: String = "",
    /** 派息日 `yyyy-MM-dd`；源没给就空串。 */
    val payDate: String = "",
    /** 方案原文，如 `每股派港币5.3元`。使用方**优先展示这句**，结构化值只是辅助。 */
    val planText: String = "",
    /** 实施状态：港股 `实施分配`、美股 `Cash`。 */
    val status: String = "",
    /** 每股股息；解析不出或无歧义失败时为 null（**不是 0**）。 */
    val cashPerShare: Double? = null,
    /** 币种 `HKD`/`USD`/`CNY`/`SGD`；说不清时为 null。 */
    val currency: String? = null,
)


data class DividendList(
    val rows: List<DividendRecord> = emptyList(),
    /** false = 这份结果不能当作"有分红的清单"用（指数/无记录/源没给），原因见 [note]。 */
    val known: Boolean = true,
    /** 人话原因；`known=true` 时为空。 */
    val note: String = "",
) {
    val isEmpty: Boolean get() = rows.isEmpty()
}

/** Result wrapper so screens can render a real error state instead of an empty list. */
sealed class Result<out T> {
    data class Ok<T>(val value: T) : Result<T>()
    data class Err(val message: String) : Result<Nothing>()
}

/**
 * Everything a screen can ask for. Implementations: [com.ceres.data.eastmoney.EastmoneyRepository]
 * (live) and `MockRepository` (preview / offline).
 */

/** 资金流（单位：元，正=净流入）。主力 = 超大单+大单。 */
data class Capital(
    val secid: String,
    val mainNet: Double,
    val superNet: Double,
    val largeNet: Double,
    val mediumNet: Double,
    val smallNet: Double,
    /**
     * 给人看的口径名（UI 直接展示，如「东方财富·主力净流入」）。
     *
     * 与 [origin] 的分工：这条是**文案**（可以改措辞），[origin] 是**机器判定**（不许改语义）。
     */
    val source: String = "东方财富",

    val origin: String = "",
)

/**
 * 盘中资金快照（短线档用）。全部字段都是"当下这一刻"的量，不含历史。
 *
 * 与 [Capital] 的区别：Capital 是"当日累计分档净额"（低频、5 分钟级缓存够了）；
 * 这个带 `mainPct`（净额占成交额的比例）与 `flow5m`（近 5 分钟净额），短线档要的是**强度与瞬时方向**。
 *
 * 口径：金额单位元；比率是百分数（0~100，不是 0~1）；`buyRatio` 可能为 `Infinity`（主卖为 0），
 * UI 必须 `isFinite()` 判过再显示。拿不到逐笔时调用方要返 `Err`，**不许补 0** ——
 * 补 0 会让短线档把"没数据"当成"没有主力动作"。
 */
data class FlowSnapshot(
    val secid: String,
    /** 主力（超大+大单）净额占当日成交额的比例，百分数，可负。 */
    val mainPct: Double,
    /** 超大单净额（元）。 */
    val superNet: Double,
    /** 主力净额（元）。 */
    val mainNet: Double,
    /** 近 5 分钟主力净额（元）；锚点取"最后一笔有方向的成交"。 */
    val flow5m: Double,
    /** 主买/主卖金额比；主卖为 0 时是 `Infinity`。 */
    val buyRatio: Double,
    /** 超大单占主力净额的比例，百分数。 */
    val superRatio: Double,
    /** 主买/主卖**手数**比（高价股不会被单价放大）。 */
    val buyRatioByLots: Double = 0.0,
    /** 参与统计的成交笔数。 */
    val trades: Int = 0,
    /**
     * 当日正常时段的最后一笔成交时刻（HHmm，含集合竞价的中性单、**不含**盘后固定价格交易），
     * 给 UI 标注"数据到几点"。`flow5m` 的锚点另算（取最后一笔**有方向**的成交）。
     */
    val lastMinute: String = "",
    /** 逐笔合计成交额（元），用来验证"是否翻到了全天"。 */
    val tradedAmount: Double = 0.0,
    /**
     * **这份快照属于哪个交易日**（交易所侧日期，`yyyy-MM-dd`，上海时区）；空串 = 不知道。
     *
     * 为什么 `lastMinute`（HHmm）不够：隔日 09:20 从通达信拿到的还是**昨天收盘**那份逐笔，
     * `lastMinute="1500"` 和"今天 15:00"在字符串上完全一致，谁也没法区分。
     * 一致性问题出在**日期**这一维，就必须由日期来回答。
     *
     * 口径（lead 2026-11-26 裁决）：
     * - `origin=tdx` 填 `MarketClock.dataSourceDay(now)` —— 盘前（<09:00）它会退到上一个交易日，
     *   正是通达信此刻在给的这份逐笔所属的日子；它**永远不会是未来日期**。
     * - 拿不到就留**空串**，**不许用"今天"兜底**：那会把昨天的快照说成今天的，
     *   消费方（quant `Pools.kt`）按"空或 ≠ 今天 = 无时间戳"判，兜底等于绕过这道闸。
     */
    val tradeDate: String = "",
    /** 口径来源，UI 要标（TDX 逐笔分档 vs 东财委托单分档，数字不同是正常的）。 */
    val source: String = "通达信逐笔",
)

/** 量化筛选条件。null = 不限。 */

enum class Missing {
    /** 该轴缺数据时**不参与**判定（既不算命中也不算否决），由上层把轴名写进 `missing` 让人看见。 */
    SKIP,

    /** 该轴缺数据时**否决**（宁可少选，不许混进来）。 */
    REQUIRE,
}

/**
 * 一个数值条件：区间 / 单边 / 开区间 + 缺失策略。
 *
 * `min`/`max` 为 null 表示该侧不限；`minOpen`/`maxOpen` 为 true 时是严格不等号
 * （`> min` / `< max`），否则含等号。写开区间是因为上游 `rule_config.py` 里
 * 「涨幅 > 3%」与「涨幅 ≥ 3%」确实混用，用同一个字段表达能避免搬阈值时漏掉边界。
 */
data class NumCond(
    val min: Double? = null,
    val max: Double? = null,
    val minOpen: Boolean = false,
    val maxOpen: Boolean = false,
    val missing: Missing = Missing.SKIP,
) {
    /** true=命中，false=没命中，null=缺数据且 [missing] 为 [Missing.SKIP]（不参与判定）。 */
    fun matches(v: Double?): Boolean? {
        if (v == null || !v.isFinite()) return if (missing == Missing.REQUIRE) false else null
        if (min != null) {
            val ok = if (minOpen) v > min else v >= min
            if (!ok) return false
        }
        if (max != null) {
            val ok = if (maxOpen) v < max else v <= max
            if (!ok) return false
        }
        return true
    }

    val isEmpty: Boolean get() = min == null && max == null

    companion object {
        fun atLeast(v: Double, open: Boolean = false, missing: Missing = Missing.SKIP) =
            NumCond(min = v, minOpen = open, missing = missing)

        fun atMost(v: Double, open: Boolean = false, missing: Missing = Missing.SKIP) =
            NumCond(max = v, maxOpen = open, missing = missing)

        fun between(lo: Double, hi: Double, missing: Missing = Missing.SKIP) =
            NumCond(min = lo, max = hi, missing = missing)
    }
}

/** 三态离散轴：不限 / 要求为否 / 要求为是。 */
enum class Tri { ANY, NO, YES }

/** 公告风险档（上游 `rule_config.risk` 的四态）。 */
enum class RiskLevel(val label: String) {
    CLEAN("正常"),
    WATCH("关注"),
    AVOID("回避"),
    UNKNOWN("未评估"),
}

data class ScreenFilter(
    val minPct: Double? = null,
    val maxPct: Double? = null,
    val minTurnover: Double? = null,
    val maxTurnover: Double? = null,
    val minPe: Double? = null,
    val maxPe: Double? = null,
    val minMarketCap: Double? = null,   // 元
    val maxMarketCap: Double? = null,   // 元
    val minAmount: Double? = null,      // 成交额 元
    val boards: List<String> = emptyList(), // 板块名过滤（可选，客户端过滤）
    val limit: Int = 40,
    /**
     * 缓存区分用的**一次性标记**（不参与筛选逻辑）。
     *
     * UI 的「重新筛选」按钮把它设成当前毫秒，于是 `filter` 不再是同一个值 → 绕过数据层的
     * 结果记忆（`HybridRepository.screenEx` 的 60s memo）。普通读取保持 0，来回切档位不用等。
     */
    val nonce: Long = 0L,

    // ---------------------------------------------------------------- 富条件（1.9.48 起）
    //
    // 缺失策略**故意两种**：旧轴（涨幅/换手/PE/市值/成交额上面的六个字段）保守，缺数据就否决；

    // 新增轴一律 SKIP；旧轴的 REQUIRE 由 `ScreenFilter.legacyMissing` 表达，
    // 判定实现见 `ui/.../quant/Screening.kt`（数据层只负责传输条件，不负责判定）。
    /** 量比 = 当日成交量 / 近 5 日均量。 */
    val volumeRatio: NumCond? = null,
    /** 5 日涨幅 %。 */
    val pct5d: NumCond? = null,
    /** 距 60 日最高价 %（负数=现价高于该高点）。 */
    val distTo60dHigh: NumCond? = null,
    /** 现价相对 MA5 的偏离 %。 */
    val distToMa5: NumCond? = null,
    val distToMa10: NumCond? = null,
    val distToMa20: NumCond? = null,
    /** 现价相对当日 VWAP（成交额/成交量）的偏离 %。 */
    val vwapDev: NumCond? = null,
    /** 振幅 %。 */
    val amplitude: NumCond? = null,
    /** 主力净流入占成交额 %（**只用于候选二次确认**，不进第一轮扫描）。 */
    val mainInflowPct: NumCond? = null,
    /** 5 分钟净流入（元，**只用于候选二次确认**）。 */
    val inflow5m: NumCond? = null,
    /** 连板数。 */
    val limitUpDays: NumCond? = null,
    /** 现价（元）。 */
    val price: NumCond? = null,
    /** 开盘缺口 %（= 今开/昨收−1，负值是低开）。 */
    val openGap: NumCond? = null,
    /** 流通市值（元）：上游 `strict_ultra`/`strict_trend` 卡的是流通盘而不是总市值。 */
    val floatCap: NumCond? = null,
    /**
     * MA20 斜率的绝对值门槛（%）：`(今日 MA20 / 昨日 MA20 − 1) × 100`，**不带符号**。
     *
     * 为什么不能直接用 `distToMa20` 表达：上游趋势池的条件是"MA20 本身在往上走"
     * （`ma20 > prev_ma20`），这与"价格离 MA20 多远"是两件事——价格可以贴在 MA20 上，
     * 而 MA20 正在往下走（那就是下跌趋势中的反弹）。
     *
     * 用 `NumCond.{min,max}` 表达：
     * - `NumCond(min = 0.0, minOpen = true)` = 要求向上（`> 0`，与上游 `ma20 > prev_ma20` 等价）；
     * - `NumCond(max = 0.0, maxOpen = true)` = 要求向下。
     * 数据来源 `DerivedMatrix.Col.MA20_SLOPE`（v4 加的列）；矩阵还没有这份数据时该轴进 `missing`。
     */
    val ma20Slope: NumCond? = null,
    /** 是否 ST（`name` 前缀 `ST`/`*ST`）。 */
    val st: Tri = Tri.ANY,
    /** 是否停牌。 */
    val suspended: Tri = Tri.ANY,
    /** 公告风险档集合；空=不限。 */
    val risk: Set<RiskLevel> = emptySet(),
    /** 市场键集合（`cn`/`hk`/`us`/`fut`）；空=当前市场。 */
    val markets: Set<String> = emptySet(),
    /** 多组条件：目前只做 AND（组内 AND、组间 AND），OR 留字段不实现。 */
    val groups: List<ScreenGroup> = emptyList(),
    /** 旧轴（`minPct` 等六个）的缺失策略，默认 [Missing.REQUIRE]。 */
    val legacyMissing: Missing = Missing.REQUIRE,
    /**
     * 财务轴（长线档用的三条：盈利质量）。一律 `SKIP` 语义 —— **没拿到不等于不满足**。
     *
     * - [roe]：最新报告期 ROE（%），来源 `FinancialReport.rows.first().roe`
     * - [dividendYield]：股息率（%），优先 `Quote.dividendPctTtm`（已知时），否则
     *   `dividendPerShare / price × 100`（`dividendKnown` 才能用）
     * - [ocfToProfit]：经营现金流 ÷ 净利润（倍），只在净利 > 0 时有意义
     */
    val roe: NumCond? = null,
    val dividendYield: NumCond? = null,
    val ocfToProfit: NumCond? = null,
    /**
     * 最新报告期归母净利润（元）的条件（2026-12-24 量化「精选」档接入）。
     * 来源 `FinancialSnapshot` 的 `PARENT_NETPROFIT`（`FundamentalBrief.netProfit`）；
     * 快照缺这只票 → 缺依据（SKIP，进 missing），不拿 ROE 顶替。
     */
    val netProfit: NumCond? = null,


    //

    // "算法太简单"就是这件事。以下 10 个轴全部来自 **250 根日线**的时序计算，
    // 数据源是 `DerivedMatrix.Col` 的 v5 列（同一份矩阵，不需要新请求）。
    //

    // 这些轴要 250 根历史，新股/长期停牌股天然没有，REQUIRE 会把它们整批剔掉。
    //
    /** 20 个交易日收益率 %（动量）。 */
    val ret20: NumCond? = null,
    /** 60 个交易日收益率 %（动量）。 */
    val ret60: NumCond? = null,
    /** 120 日动量但**跳过最近 20 日** %：长线要中期趋势，避开近端反转。 */
    val mom120_20: NumCond? = null,
    /** 60 日相对强度 %：自己的 RET60 减去全样本中位数（基准是中位数，界面要说明）。 */
    val relStrength60: NumCond? = null,
    /** 60 日收益率标准差 %（日频，未年化）。长线要低波。 */
    val vol60: NumCond? = null,
    /** 60 日最大回撤 %（正数表示回撤幅度）。越小越好。 */
    val mdd60: NumCond? = null,
    /** 距 250 日最高价 %（负值=低于高点）。 */
    val distHigh250: NumCond? = null,
    /** 250 日区间位置 %（0=区间最低，100=最高）。 */
    val pos250: NumCond? = null,
    /** ATR14 占价 %。中短线剔"抖得没法做"的票。 */
    val atrPct: NumCond? = null,
    /** 50 日上涨天数占比 %。趋势持续性（不是幅度）。 */
    val upDays50: NumCond? = null,
    /** 量能趋势 = 5 日均量 / 20 日均量。>1 说明量在放大。 */
    val volTrend: NumCond? = null,
)

/** 一组条件：组内 AND。`orWith` 预留给后续 OR 支持（当前实现忽略）。 */
data class ScreenGroup(
    val label: String = "",
    val volumeRatio: NumCond? = null,
    val pct5d: NumCond? = null,
    val distTo60dHigh: NumCond? = null,
    val distToMa5: NumCond? = null,
    val distToMa20: NumCond? = null,
    val vwapDev: NumCond? = null,
    val orWith: List<ScreenGroup> = emptyList(),
)

/**
 * 一个数据源的延迟探测样本。
 *
 * 为什么单独建模而不是 Map<String, Any>：设置页要按行渲染、要显示红绿灯，字段类型必须稳定；
 * 而且 probeLatency() 挂在 MarketRepository 上，UI 层不应依赖任何一个具体源实现（TDX/东财/腾讯…）。
 *
 * 窗口口径：每个源保留最近 [LATENCY_WINDOW] 次探测，`avgMs`/`p50Ms` 只统计**成功**样本
 * （失败要用 failRate 看，混进平均值会让"服务器没响应=0ms"变成漂亮的假数字）。
 */
data class LatencySample(
    /** 稳定英文 id："tdx"/"eastmoney"/"tencent"/"sina"/"ths"/"cls"，缓存与日志用它。 */
    val id: String,
    /** 中文展示名："通达信"/"东方财富"/…。UI 直接显示这个。 */
    val name: String,
    /** 最近一次「成功」探测的往返毫秒（TDX 是 连接+握手+一次查询）。从未成功 = 0。 */
    val lastMs: Int,
    /**
     * 窗口内**成功样本**平均，四舍五入到毫秒。
     * **0 表示窗口里一次都没成功过**（不是"0 毫秒"）——UI 必须渲染成「—」，
     * 否则 100% 失败的源会显示成"0ms，最快"，语义正好反了。（settings 踩过这个坑）
     */
    val avgMs: Int,
    /** 窗口内**成功样本**中位数。0 同 [avgMs]：从没成功过，显示「—」。 */
    val p50Ms: Int,
    /** 0.0~1.0；UI 显示成百分比。 */
    val failRate: Double,
    /** 最近一次成功探测的时间（epoch millis），0 = 从未成功。 */
    val lastSuccessAt: Long,
    /** 最近一次探测是否成功（红绿灯）。 */
    val ok: Boolean,
    /** 窗口内样本数（含失败）。0 只出现在"还没探测过"。 */
    val samples: Int,

    val note: String = "",
) {
    /** 已格式化的 HH:mm:ss，从未成功时 "—"。UI 直接用，别在 Composable 里再格式化。 */
    val lastSuccessText: String
        get() = if (lastSuccessAt <= 0L) "—" else {
            // R9-TZ：`ZoneId.systemDefault()` 是设备时区，GMT 真机上"源最后一次成功 03:25"是假的。

            val f = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")
            java.time.Instant.ofEpochMilli(lastSuccessAt)
                .atZone(com.ceres.data.clock.MarketClock.ZONE.toZoneId()).format(f)
        }

    companion object {
        /** 每个源保留的探测窗口长度。8 次足够给出可信的 p50，又不会让"网络刚变差"迟迟不反映。 */
        const val LATENCY_WINDOW = 8
    }
}

/**
 * 单期财务数据（一季报/中报/三季报/年报一期一行）。
 *
 * 所有字段可空：不同市场、不同数据源的披露口径不一致，**缺就是缺**。
 * 一律不要用 0.0 冒充"未披露" —— 0 是有效值（例如亏损公司净利润为负、无债务公司负债率为 0），
 * UI 拿到 null 显示"未提供"，拿到 0 就老老实实显示 0。
 *
 * @param period 报告期，形如 "2025-09-30"（东财口径），港美股可能是 "2025Q3"
 * @param revenue 营业总收入（元）
 * @param netProfit 归母净利润（元）
 * @param grossMargin 毛利率（%）
 * @param roe 净资产收益率（%）
 * @param debtRatio 资产负债率（%）
 * @param eps 每股收益（元）
 * @param ocf 经营活动现金流净额（元）
 */
data class FinancialRow(
    val period: String,
    val revenue: Double? = null,
    val netProfit: Double? = null,
    val grossMargin: Double? = null,
    val roe: Double? = null,
    val debtRatio: Double? = null,
    val eps: Double? = null,
    val ocf: Double? = null,
)

/** 多期财报，按报告期**降序**（最新在最前），最多 8 期。 */
/**
 * 财报摘要（量化估值族的两项）。`ocfToProfit` 单位是**倍**，且只在净利 > 0 时才有值。
 */
data class FundamentalBrief(
    val reportDate: String,
    val roe: Double?,
    val ocfToProfit: Double?,
    /** 最新报告期归母净利润（元）；`PARENT_NETPROFIT`，缺就是 null（不是 0）。 */
    val netProfit: Double? = null,
) {
    val isEmpty: Boolean get() = roe == null && ocfToProfit == null && netProfit == null
}

data class FinancialReport(
    val rows: List<FinancialRow>,
    val source: String,
) {
    val isEmpty: Boolean get() = rows.isEmpty()
    /** 最新一期。 */
    val latest: FinancialRow? get() = rows.firstOrNull()
}

/**
 * 缓存管理能力（可选能力接口，见 [MarketRepository.cacheAdmin]）。
 *
 * 只放"设置页要做的三件事"：读配额、改配额、清空并报出释放了多少字节。
 * 把它做成独立接口而不是往 [MarketRepository] 加方法，是为了让 `GlobalRepository`、
 * `MockRepository`、`SwitchableRepository` 这些**没有磁盘缓存**的实现什么都不用写。
 */
interface CacheAdmin {
    /** 清空内存 + 磁盘缓存，返回释放的字节数（拿不到就返回 0，UI 显示"已清空"而不是"释放了 0 B"）。 */
    fun clearCache(): Long

    /** 当前磁盘配额（字节）。 */
    fun quotaBytes(): Long

    /** 运行期调整磁盘配额（字节）。 */
    fun setQuotaBytes(bytes: Long)


    fun quotaIsAuto(): Boolean? = null

    /** 打开/关闭自动配额（打开后立刻复算一次）。 */
    fun setQuotaAuto(on: Boolean) {}

    /**
     * 设置页「性能与内存」那一行：内存 RSS / 800MB 目标、缓存占用、预取队列深度与状态。
     *
     * 默认 null = 这个实现没有这些计数（Mock 等），UI 不显示该行，**不要拿空串冒充 0**。
     */
    fun memoryLine(): String? = null

    /** 设置页「存储」那一行：已用 / 上限（可用空间，自动）。默认 null 同上。 */
    fun storageLine(): String? = null

    /**
     * 设置页「性能与内存」的整组报告（堆 / 线程池 / 常驻镜像 / 巡检），一次给全。
     *
     * 为什么放在 [CacheAdmin] 而不是让 UI 去 `as? HybridRepository`：那条 `as?` 是 arch R6
     * 明令禁止的（UI 不许认识具体仓库），而且港美腿/预览 Mock 根本没有 perf 统计。
     * 默认 null = 这个实现没有 perf 计数，UI 只留进程级的线程池卡。
     */
    fun perfReports(): String? = null
}

interface MarketRepository {
    suspend fun indices(): Result<List<Quote>>
    suspend fun quotes(secids: List<String>): Result<List<Quote>>


    suspend fun quotesWithValuation(secids: List<String>): Result<List<Quote>> = quotes(secids)



    suspend fun refreshPage(req: PageRequest): Result<PageBundle> = pageBundle(req)
    suspend fun manualRefresh(secids: List<String>) = Unit

    /** 手动刷新 K 线（图表页的刷新按钮 / 下拉）。默认空实现，理由同上。 */
    suspend fun manualRefreshBars(secid: String, klt: Int = 101, limit: Int = 240) = Unit

    suspend fun search(keyword: String, scope: SearchScope = SearchScope.ALL): Result<List<SearchHit>>
    suspend fun hotSearch(): Result<List<SearchHit>>
    suspend fun trends(secid: String, days: Int = 1): Result<List<TrendPoint>>

    /**
     * 分时的"实时取数"版本：只给正在盯盘的分时图用（不吃 60s 本地优先、不吃 stale 旧缓存）。
     * 默认退回 [trends]（Mock / 不缓存的市场不用区分）。
     */
    suspend fun trendsLive(secid: String, days: Int = 1): Result<List<TrendPoint>> = trends(secid, days)


    suspend fun refreshTrends(secid: String, days: Int = 1): Result<List<TrendPoint>> = trends(secid, days)
    /**
     * K 线。**返回的 `Bar.price` 恒为「前复权（qfq）」**，与走哪条腿无关。
     *
     * 这条契约 2026-11-27 由 Lead 明确（quant 提出隐患后裁定），原因是复权口径按腿不同：
     *  - 东财腿 `fqt=1` 直接给前复权；
     *  - 通达信腿盘上存**原始价 + 逐事件仿射因子**（`localdb/factors/adj-<market>.bin`），
     *    读到 `readBarsEx().raw == true` 时由数据层**折算后再返回**。
     *
     * 为什么不让调用方自己折：调用方（池子形态维、因子实验室、图表指标）一律只需要"能跨除权日比较的序列"；
     * 若某天 `bars()` 从东财切到 TDX 而口径变成 raw，历史序列会整体平移，均线/20 日低点/量比跟着跳，
     * **而探针全绿**（没有断言跨腿口径一致）——这是最危险的一类静默错。想看原始价用 `localdb` 的 `readBarsEx()`，
     * 不经这条公开契约。
     */
    suspend fun bars(secid: String, klt: Int = 101, limit: Int = 120): Result<List<Bar>>

    /**
     * 全市场快讯（**多源合并**，与 [news] 的"竞速取第一条可用腿"不同：这里要的是覆盖面）。
     *
     * 为什么要另开一个契约：[news] 用 `run()` 竞速，谁先回就用谁 —— 对"读一条就好"的资讯列表是对的，
     * 但对 AI 消息面分析（要几十条、要政策/宏观层面的料）会系统性丢源：东财永远先回，见闻/金十永远看不到。
     *
     * **默认实现返回空列表**（不是 Err）：别的仓库（港美/期货/Mock）没有这层能力，也不该因为
     * 没实现它而让编译或调用方炸；空列表的语义 = "这个市场没有额外快讯腿"，
     * 与"取数失败"（Err）分开 —— 发现页据此决定要不要给"缺料"提示。
     */
    suspend fun flashNews(limit: Int = 30): Result<List<NewsItem>> = Result.Ok(emptyList())
    suspend fun book(secid: String): Result<OrderBook>
    suspend fun boards(kind: BoardKind, limit: Int = 12): Result<List<Board>>

    /**
     * 当前市场的"板块"——**A 股是真实行业板块，港美期货是代理**（见 [MarketBoards]）。
     *
     * 为什么不复用 [boards]：`Board` 带成分股、主力净流入、`Route.Board` 主键，港美期货一个都没有；
     * 硬塞进去会让 UI 以为能点进去看成分股。所以另开一个轻量契约，并强制带 `proxy` 说明来历。
     *
     * 默认实现回 Err（"实现未接入"），而不是空列表 —— 空列表会被读成"这个市场今天没有板块"。
     */
    suspend fun marketBoards(): Result<MarketBoards> = Result.Err("当前数据实现未接入板块代理")

    /**
     * **连板天梯**（近 N 个交易日的连板梯队矩阵，同花顺扶摇 `special-data/limit-up-ladder`）。
     *
     * 契约语义：
     * - `rows` 是"一只票 × 一天 × 一个梯队"的摊平行，UI 按 `boardKey`/`boardNum` 分组；
     * - `dates`/`caps` 由源给（窗口长度与各梯队家数），**我们不算**——换源时口径不同，算出来的家数会打架；
     * - 源不可用/未接 → `Err`；源可用但当日无连板 → `Ok(rows=emptyList(), known=true, note="当日没有连板")`。
     *   这两件事必须分开：空列表会被读成"今天没连板"，而 `Err` 才是"我们没拿到"。
     */
    suspend fun limitUpLadder(date: String = ""): Result<com.ceres.data.hithink.LimitUpLadder> =
        Result.Err("当前数据实现未接入连板天梯")


    suspend fun anomalies(secids: List<String>): Result<com.ceres.data.hithink.AnomalyList> =
        Result.Err("当前数据实现未接入个股异动原因")



    /**
     * **龙虎榜**（按交易日，同花顺扶摇 `special-data/dragon-tiger-list`）。
     *
     * `date` 留空 = 由源给最近可用交易日；显式传非交易日源会报参数错（`1002`），源侧**不自动回退** ——
     * 所以模式固定为"留空让源决定，或传我们已知的交易日（`MarketClock` 给）"。
     */
    suspend fun dragonTiger(date: String = ""): Result<com.ceres.data.hithink.DragonTigerList> =
        Result.Err("当前数据实现未接入龙虎榜")

    /**
     * 板块的**大类**分组（行业 9 / 概念 8 / 地区 1），带每类的数量、平均涨幅与涨幅第一的板块。
     *
     * 为什么不让 UI 自己分：分类表（`boards/BoardGroups.kt`）是唯一来源，换个源（BK 码 /
     * new_ 拼音码 / 同花顺 886xxx）板块名一样会被归到同一类；UI 再写一份必然漂。
     * 顺序就是界面上的顺序（强特征在前，「其他」永远最后）。
     */
    suspend fun boardGroups(kind: BoardKind): Result<List<BoardGroup>> =
        Result.Err("boardGroups() not supported")


    suspend fun boardPage(
        kind: BoardKind,
        group: String? = null,
        offset: Int = 0,
        limit: Int = 20,
    ): Result<List<Board>> = Result.Err("boardPage() not supported")

    /**
     * 板块搜索：走**全量**板块（不受当前大类限制），按名称包含匹配，[kind] 为 null 时三类都搜。
     *
     * 为什么不复用 [search]：`search` 走的是行情搜索接口（个股/指数/基金），板块要的是
     * 板块列表本身，两者的源、分页、缓存 TTL 都不一样。混在一起会出现"搜板块结果里夹着个股"。
     */
    suspend fun boardSearch(keyword: String, kind: BoardKind? = null): Result<List<Board>> =
        Result.Err("boardSearch() not supported")
    suspend fun rank(kind: RankKind, limit: Int = 20): Result<List<Quote>>

    /**
     * 外盘期货（CME 系：COMEX/NYMEX/CBOT/CME + ICE）的实时报价。
     *
     * 为什么不在 [quotes] 里混着给：外盘合约的价格没有统一量纲（GC 美元/盎司、C 美分/蒲式耳、
     * ES 指数点），而且没有成交量/持仓量。硬塞进 [Quote] 会让 UI 被迫自己维护一份合约表
     * 才能显示单位 —— 所以单独一个入口，单位/乘数一律从
     * [com.ceres.data.markets.GlobalFuturesSource.contract] 取（唯一来源）。
     *
     * 默认实现返回空列表：只有真实数据源（[HybridRepository]）能联网拿，Mock 不装假行情。
     */
    suspend fun globalFutures(symbols: List<String> = emptyList()):
        Result<List<com.ceres.data.markets.FuturesQuote>> = Result.Ok(emptyList())
    suspend fun constituents(boardCode: String, limit: Int = 20): Result<List<Quote>>

    /**
     * 成分股 + 总数（板块分析抬头要写「共 86 只 · 取前 12 只」）。
     *
     * `total` 的三种取值，**不许编**：
     *  - `> 0`：源明确给了总数（东财 clist 的 `data.total`）；
     *  - `rows.size`：这条腿**本来就是把全部成分股取完**（同花顺单指数全量、新浪 ≤100 只且拿满）；
     *  - `-1`：不知道（源没给 total 且这条腿只回了前 N 只）——UI 此时**不写总数**。
     *
     * 默认实现只走 [constituents]，`total` 用 `rows.size`（诚实但不一定完整）。
     */
    suspend fun constituentsEx(boardCode: String, limit: Int = 60): Result<Constituents> =
        when (val r = constituents(boardCode, limit)) {
            is Result.Ok -> Result.Ok(Constituents(r.value, r.value.size))
            is Result.Err -> r
        }


    suspend fun constituentsFull(
        boardCode: String,
        sortBy: ConstituentSort = ConstituentSort.CAP,
    ): Result<Constituents> = Result.Err("当前数据实现未接入全量成分股（翻页）")

    /**
     * 个股 → 所属板块（反查）。
     *
     * 与 [boards]（板块 → 成分股）**方向相反**，两者不可互相替代：
     * 反查是"这只票属于哪些板块"，东财 `qt/slist?spt=3` 原生支持（实测 `1.600519` total=32、
     * `105.AAPL` total=22、20/20 命中、单只 0.119–0.168s）；而 `boards()` 是"现在涨幅前 N 的板块"，
     * 拿它去凑"茅台属于哪个行业"命中率只有 5%（20 只实测 1/20）—— 这两个数字不是同一个东西。
     *
     * 默认实现回 Err 而不是空列表：空列表会被 UI 读成"这只票不属于任何板块"，
     * 而那个结论几乎永远是错的。
     */
    suspend fun boardsOf(secid: String): Result<List<Board>> = Result.Err("当前数据实现未接入板块反查")

    /**
     * 基金拟合：找出与这次分析结论（一个板块或一只个股）最贴近的基金。
     *
     * 排在 [constituentsEx] 之后不是巧合：拟合的主证据是**持仓重合**，
     * 没有成分股就没有"这个板块该由谁持有"的定义，只能退回相关性 —— 那是弱证据。
     * 实现见 `data/.../fund/FundMatch.kt`（三腿：HOLDINGS > NAV_CORR > THEME）。
     */
    suspend fun fundMatch(
        target: com.ceres.data.fund.FundTarget,
        limit: Int = 3,
    ): Result<List<com.ceres.data.fund.FundMatch>> =
        Result.Err("当前数据实现未接入基金拟合")

    suspend fun news(secid: String? = null, limit: Int = 20): Result<List<NewsItem>>

    /**
     * 个股公告风险档（短线档一票否决的唯一数据入口）。
     *
     * 为什么单独一个方法而不是让 UI 自己调公告源：三条消费点（`ShortPool` 否决、
     * `ScreenFilter.risk` 硬条件、公告雷达页）必须拿到**同一个**等级——各算一遍的下场
     * 是同一只票在三个页面三个结论。词典与匹配规则只有 `risk/AnnounceRisk.kt` 这一份。
     *
     * 契约：`Ok` 的 `level` 可能是 UNKNOWN（"读不懂/没查到"），**绝不会**因为取数失败
     * 就把 level 折叠成 CLEAN。取数全失败时仍返回 `Ok(UNKNOWN + note)`，让调用方
     * 用同一套判据处理"没查到"与"有风险"，而不是各自 catch 异常。
     *
     * @param days 回溯多少个自然日（默认 7：覆盖上个周末）
     */
    suspend fun announceRisk(secid: String, days: Int = 7): Result<com.ceres.data.risk.AnnounceRisk> =
        Result.Err("公告风险未接入")


    suspend fun newsPage(page: Int = 1, limit: Int = 20, secid: String? = null): Result<List<NewsItem>> =
        if (page <= 1) news(secid, limit) else Result.Err("该数据源不支持资讯翻页")
    suspend fun breadth(): Result<Breadth>
    suspend fun detail(secid: String): Result<StockDetail>
    /** 当日逐笔成交。默认不支持，实现方覆盖。 */
    suspend fun trades(secid: String, count: Int = 60): Result<List<Trade>> = Result.Err("trades() not supported")

    /** 多期财报（营收/净利/毛利率/ROE/负债率/EPS/经营现金流）。默认不支持，实现方覆盖。 */
    suspend fun financials(secid: String): Result<FinancialReport> = Result.Err("financials() not supported")

    /**
     * **批量财报摘要**（估值族用）：一次给一批 secid 的 ROE 与经营现金流/净利。
     *
     * 与 [financials] 的区别是**代价**：逐票三表是 3 请求/票，整批快照是 26 请求/全市场（03 报告期翻页）。
     * 量化要 300 只，用前者必然撞限流（实盘 4 并发 → 进失败冷却，可取率 6/20）。
     * 返回里**没有**的 secid 就是"这只票拿不到"（缺席，不是 0）。
     */
    suspend fun fundamentals(secids: List<String>): Result<Map<String, FundamentalBrief>> =
        Result.Err("fundamentals() not supported")


    suspend fun dividends(secid: String): Result<List<DividendRecord>> = Result.Err("分红记录未接入")

    /**
     * 分红记录（带"空缺原因"）。默认实现包一层 [dividends]，`known` 按"有没有行"推断。
     *
     * 实现方**应该**覆盖它：A 股与港美的"空"语义不同（指数 / ETF / 真没分过红），
     * 只有实现方知道是哪一种。UI 只认 [DividendList.known] 与 [DividendList.note]。
     */
    suspend fun dividendsEx(secid: String, limit: Int = 40): Result<DividendList> =
        when (val r = dividends(secid)) {
            is Result.Ok -> Result.Ok(
                DividendList(
                    rows = r.value.take(limit),
                    known = r.value.isNotEmpty(),
                    note = if (r.value.isEmpty()) "没有已实施的分红记录" else "",
                )
            )
            is Result.Err -> r
        }

    /** 资金流（主力/超大/大/中/小单净额）。默认不支持，实现方覆盖。 */
    suspend fun capital(secid: String): Result<Capital> = Result.Err("capital() not supported")

    /**
     * 盘中资金快照（短线档）。默认不支持，实现方覆盖。
     *
     * 拿不到逐笔时必须返 `Err`，不要返一个全 0 的 `FlowSnapshot`（那等于告诉短线档"没有主力动作"）。
     */
    suspend fun flowSnapshot(secid: String): Result<FlowSnapshot> = Result.Err("flowSnapshot() not supported")

    /**
     * 列表/自选里那条小走势线（四档降级：分时 → 60 分钟 K → 日 K → 美股指数日线）。
     *
     * 放在数据层的理由：UI 不该知道"哪个源有分时、美股指数只有日线"这些事——之前
     * `WatchlistScreen` 自己写了一遍四档兜底，等于把源知识复制进 UI，改一次源要改两处。
     * 默认实现返回 Err；HybridRepository / GlobalRepository 各自覆盖本方法做四档降级。
     * （`markets/MiniSeriesSource` 是早先抽出的同源逻辑，目前生产未接入，不要把它当实现入口。）
     */
    /**
     * 迷你走势：**UI 只许调这个，不许自己挑源**（分时/60分钟/日K/指数四档由数据层决定）。
     * 之所以定这条：界面自己写兜底会绕开数据层的一致性口径、时点标记与限流。
     */
    suspend fun miniSeries(secid: String): Result<MiniSeries> = Result.Err("miniSeries() not supported")

    /**
     * 资讯正文（结构化段落 + 图片）。
     *
     * 默认实现直接走 [NewsArticleFetcher]（HTTP 抓取 + 内存 30 分钟 / 磁盘 7 天缓存），
     * 所以任何仓库都能用，不需要每个实现各自接一遍；拿不到正文返回 `Result.Err(原因)`，
     * UI 据此显示骨架或"查看原文"，**绝不返回空正文**冒充成功。
     */
    suspend fun article(url: String): Result<NewsArticle> = NewsArticleFetcher.fetch(url)


    suspend fun quotesBatch(secids: List<String>): Result<QuoteBatch> =
        when (val r = quotes(secids)) {
            is Result.Ok -> Result.Ok(QuoteBatch(r.value, emptyList()))
            is Result.Err -> r
        }


    fun quoteDiagnostics(): QuoteDiagnostics = QuoteDiagnostics()

    /**
     * 实例自述（诊断用）：设置页显示"统计到底从哪个实例读的"。
     * 为什么放进契约：UI 原先写 `(repo as? SwitchableRepository)?...` 反推包装层，
     * 换一层包装就失效；实例自己最清楚自己是谁。
     */
    open fun instanceLabel(): String = javaClass.simpleName.ifEmpty { javaClass.name }

    /** 缓存统计（设置页展示）。默认"无缓存"，实现方覆盖。 */
    fun cacheStats(): String = "无缓存"

    /** 清空缓存（设置页按钮）。 */
    fun cacheClear() {}

    /**
     * 缓存管理能力（可选）。**UI 只许通过它操作缓存，不许 `as?` 认识具体实现类。**
     *
     * 为什么单独抽一个接口：设置页原先写 `(repo as? EastmoneyRepository)?.cacheClearBytes()`，
     * 换仓库/多市场包装（`SwitchableRepository`）后这行会静默变成 null —— 按钮点了看着没反应，
     * 而 `cacheClear()` 又是 Unit 拿不到字节数。契约化之后：拿不到能力就**明说**拿不到，
     * 不再出现"操作成功但什么都没发生"这种假生效。
     */
    val cacheAdmin: CacheAdmin? get() = null


    @Suppress("UNUSED_PARAMETER")
    suspend fun pageBundle(req: PageRequest): Result<PageBundle> =
        Result.Ok(PageBundle.unimplemented(req.caller))


    @Suppress("UNUSED_PARAMETER")
    fun warmFor(req: PageRequest) = Unit


    fun cacheCounters(): CacheCounters? = null


    fun cacheSummaryLine(): String? = null
    fun cacheDetailLine(): String? = null

    /*
     * 本地库同步读（1.5.0）。为什么是普通函数而不是 suspend：
     * 界面首帧要立刻有内容，不能被协程调度排队——`remember { repo.cachedQuotes(...) }` 直接出数据，
     * 网络回来后 `LaunchedEffect` 再替换。这一组**只读本地**、绝不发请求、绝不阻塞等待 IO。
     */

    /** 上次落盘的行情快照（命中几只返回几只，不用空值占位）。 */
    fun cachedQuotes(secids: List<String>): List<Quote> = emptyList()

    /** 上次落盘的个股详情（可能是"行情+分时+K线"拼出来的，资讯/盘口为空）。 */
    fun cachedDetail(secid: String): StockDetail? = null

    fun cachedTrends(secid: String, days: Int = 1): List<TrendPoint> = emptyList()

    /** A-13a：仅查分时内存缓存，不读盘、不解码；未命中返回空表（组合期/主线程可同步调）。 */
    fun cachedTrendsMemory(secid: String, days: Int = 1): List<TrendPoint> = emptyList()

    fun cachedBars(secid: String, klt: Int = 101): List<Bar> = emptyList()

    /** 上次落盘的转债全表。 */
    fun cachedBonds(): List<ConvertibleBond> = emptyList()

    /**
     * 常驻镜像里的当前值（需求 B）：自选/指数/当前个股进内存后永不淘汰，
     * 刷新只换字段。返回 null 表示"镜像里没有这只票"，调用方再退回 [cachedQuotes]。
     */
    fun residentQuote(secid: String): Quote? = null

    /** 常驻镜像的复用统计（设置页/自检用）。 */
    fun residentReport(): String = ""

    /** 内存预算与占用（需求 A，设置页显示）。 */
    fun memoryReport(): String = ""

    /** 线程池分工（需求 C）。 */
    fun threadReport(): String = ""

    /**
     * 当前网络是否计费（移动数据）。app 层注入，数据层只消费 —— 数据层不能引 android API，
     * 而"仅 Wi-Fi 跑重活"这条设置必须在**取数前**就能判断，所以在接口上开一个可写属性。
     */
    var networkIsMetered: Boolean
        get() = false
        set(_) {}

    /** 超预算回收内存（返回中文说明，没超就空串）。[keep] 里的 secid 不被优先淘汰。 */
    fun enforceMemory(keep: List<String> = emptyList()): String = ""

    /** 全市场条件筛选（量化页用）。默认不支持，实现方覆盖。 */
    suspend fun screen(filter: ScreenFilter): Result<List<Quote>> = Result.Err("screen() not supported")

    /**
     * 同 [screen]，但带一句口径说明（见 [ScreenResult]）。
     *
     * 默认实现用 [screen] 包一层、[ScreenResult.note] 为 null：
     * 这样"不知道该说什么"的仓库（预览桩、只读 mock）不用改一行也不会有假提示，
     * 界面只要判 `note.isNullOrEmpty()` 就能决定显示不显示。
     */
    suspend fun screenEx(filter: ScreenFilter): Result<ScreenResult> =
        when (val r = screen(filter)) {
            is Result.Ok -> Result.Ok(ScreenResult(r.value))
            is Result.Err -> r
        }

    /** 预取：实现方可以在这里并行预热常用数据（指数/自选/板块/榜单）。默认空实现。 */
    suspend fun warmup(watchlist: List<String> = emptyList()) {}

    /**
     * 个股页图表预取（进页面前把该票的分时/K 线先塞进缓存）。
     *
     * UI 只需在"点击进入个股"这一处调用（`App.openSecurity` 已经接好），不用 await、不会抛异常。
     * 默认空实现：不具备预取能力的仓库（预览桩、只读 mock）什么都不做。
     */
    fun prefetchCharts(secid: String, klt: Int = 101, neighbours: List<String> = emptyList()) {}

    /**
     * 各数据源实时延迟探测（设置页"数据源延迟"面板）。
     *
     * 契约层给默认空实现是刻意的：不是每个仓库都知道自己能探哪些源（TDX 一个 socket、
     * 东财/腾讯/新浪是 HTTP），拿不到就返回空 map，UI 显示"未启用"而不是报错。
     * 实现方要求：**不得在主线程做网络**、结果内部缓存 30 秒、异常一律吞成"该源失败"而不是抛出。
     */
    suspend fun probeLatency(): Map<String, LatencySample> = emptyMap()

    /**
     * 在全市场派生矩阵上过一遍谓词（量化粗筛用）。
     *
     * **纯内存算术**：矩阵（每只票 8 列派生量）由本地库算出后常驻，这里零 IO 零网络，
     * 一次扫描覆盖全库，不受服务端 `screen()` 的取样轴/截断限制。
     *
     * 默认实现返回 `Err`：没有本地库的仓库（港美/期货/mock）本来就给不出这张矩阵，
     * **不许返回空 `Ok`** —— 空 `Ok` 会被调方读成"筛过了，全市场都不满足"，那是编出来的结论。
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun derivedScan(
        predicate: (secid: String, row: com.ceres.data.localdb.DerivedMatrix.Row) -> Boolean,
    ): Result<com.ceres.data.localdb.DerivedMatrix.ScanResult> =
        Result.Err("derivedScan() not supported")

    /**
     * B7：按 secid 批量读取派生矩阵行（只返回这一批码，缺失的码不出现）。
     *
     * 与 [derivedScan] 的区别：不扫全表、不跑谓词，走常驻矩阵行表的 O(请求码数) 查找；
     * 量化面板与打分都改走这里，同页只读一次并复用。默认 `Err`（没有本地库的仓库不能伪造空 `Ok`）。
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun derivedRows(
        secids: List<String>,
    ): Result<com.ceres.data.localdb.DerivedMatrix.RowsResult> =
        Result.Err("derivedRows() not supported")

    /**
     * 派生矩阵的**就绪度**（量化页要能说清"为什么这一档不可判"）。
     *
     * 与 [derivedScan] 的区别：scan 回答"这条件有没有命中"，本方法回答"这张矩阵现在能不能用、
     * 覆盖多少只、缺哪一列、在不在算"。界面拿它做一行说明 + "补这一批"的入口。
     */
    suspend fun derivedStatus(): Result<com.ceres.data.localdb.DerivedMatrix.Ready> =
        Result.Err("derivedStatus() not supported")

    /**
     * 手动触发一次派生矩阵重建（"补这一批"按钮）。
     *
     * 实现方要求：**后台跑、不阻塞 UI、同一时刻只许一次**；返回一句给人看的状态
     * （"已开始/已经在算/本地库未就绪"），不要返回 `Ok(Unit)` 让界面无从解释。
     */
    suspend fun derivedRebuild(): Result<String> = Result.Err("derivedRebuild() not supported")
}


data class ScreenResult(
    val quotes: List<Quote>,
    val note: String? = null,
    /** 带打分的命中（与 [quotes] 同序、同长度）；空表示该数据源还没实现富筛选。 */
    val hits: List<ScreenHit> = emptyList(),
    /** 扫描面（从数据源 diag 来）：实际扫过多少只。null=数据源不报。（`unscanned` 2026-12-19 删：取样路径已拆，无读者） */
    val scanned: Int? = null,
    /** 扫描轴的说明，例如「成交额降序，命中达上限提前停」。 */
    val scanNote: String? = null,
    /**
     * **这次真的扫了全市场**（正面陈述，不是"没写 note 就是"）。
     *
     * 为什么要单独一个字段（2026-11-28，Lead 裁决走"加正面字段"而不是"note=null 即未知"）：
     * 以前下游（`ui/.../quant/QuantData.kt`）靠 `note == null` 反推"扫全了"，于是
     * ①**一个默认值**（null）同时承担"扫全"和"我不知道"两种含义，任何新数据源忘了写 note
     * 就会被界面吹成全市场；②真正扫全了但 0 命中的分支一旦漏传 `scannedFull`，一次真扫描
     * 就被降格成「取样（非全市场）」——两边都是同一个"没有正面字段"的病。
     *
     * 语义边界：`true` 只表示**数据层确知自己没有截断**，不表示"命中完整"（条件里缺数据的
     * 轴另见 `ScreenHit.missing`）。默认 `false` = 不敢说，界面按取样处理（宁可说小，不许说大）。
     */
    val scannedFull: Boolean = false,
)


data class ScreenHit(
    val quote: Quote,
    val score: Int = 0,

    val judgedAxes: Int = 0,
    /**
     * 参与打分但**没拿到数据**的轴数（即 `missing.size` 对应的权重量级）。
     * UI 用它判断"这条评分是不是只建立在很少几条条件上"。
     */
    val missingAxes: Int = 0,
    /** 一行一条，例如「量比 1.34 > 1.2」「距 60 日高 -4.2%（要求 ≤10%）」。 */
    val reasons: List<String> = emptyList(),
    /** 缺数据的轴名，例如「量比」「MA5 距离」。 */
    val missing: List<String> = emptyList(),
    /**
     * **判定过但没通过**的轴（不产出命中，所以正常路径上不会走到这里）。
     *
     * 只有"部分条件按组判定"时才会出现；`evaluate` 里单轴失败是直接 `return null`
     * （那只票根本不会出现在结果里）。留着这个字段是为了让 UI 的三分法
     * 「命中 / 未命中 / 缺数据」有统一出处，而不是页面自己拿总数减。
     */
    val missed: List<String> = emptyList(),
)

/** Nullable view of [Result] so screens can write `repo.x().getOrNull()` without smart-cast gymnastics. */
fun <T> Result<T>.getOrNull(): T? = when (this) {
    is Result.Ok -> value
    is Result.Err -> null
}

fun <T> Result<T>.errorOrNull(): String? = when (this) {
    is Result.Err -> message
    else -> null
}

/**
 * 一轮行情取数的缺失/错位诊断（见 [MarketRepository.quoteDiagnostics]）。
 *
 * @property missing 源零行的 secid（按请求顺序）
 * @property mismatched 身份错位被丢弃的行数（源回了别人的记录，不是"没有"）
 */
data class QuoteDiagnostics(
    val missing: List<String> = emptyList(),
    val mismatched: Int = 0,
) {
    val isEmpty: Boolean get() = missing.isEmpty() && mismatched == 0
    fun line(): String = "缺失 ${missing.size} 只、身份错位丢弃 $mismatched 行"
}


/**
 * 成分股 + 总数（见 [MarketRepository.constituentsEx]）。
 *
 * @property rows 成分股（最多 `limit` 只）
 * @property total 真实总数；`-1` = 不知道（**不要**用 `rows.size` 猜，那会把"只取前 N 只"说成"一共 N 只"）
 */
data class Constituents(
    val rows: List<Quote>,
    val total: Int = -1,
    /**
     * 这一批怎么来的（人话）。空串 = 没什么要补充的。
     *
     * 唯一的必需场景是**止损**：翻页有硬上限（`constituentsFull` 的 12 页 = 1200 只），
     * 超过时要写「只取到 100×12 / 共 1320」——否则调用方只看 `complete=false` 不知道是
     * "源只给了一页"还是"我们主动停了"。
     */
    val note: String = "",
) {
    val totalKnown: Boolean get() = total > 0

    /**
     * 这一批是否**真的就是全部成分股**（总数已知且取回条数 ≥ 总数）。
     *
     * 为什么要这个字段：中位数/均值/分位这类统计**只有在全量上才对**。实测 `BK0438 食品饮料`
     * （132 只）按涨幅序取前 100 的 PE 中位数 28.49，全量 132 只是 22.97 —— 偏 +24.0%，
     * 而且 24 只亏损股被挤出前 100（有效样本 80 vs 106）。`BK1216 医药生物`（512 只）更糟：
     * 市值序取前 300 仍偏 +11.5%，**换排序救不了，只有翻页到全量才行**。
     */
    val complete: Boolean get() = totalKnown && rows.size >= total

    /** 统计用的成分全集：不能用重复、截断或无身份的行凑足总数。 */
    val exactMembership: Boolean get() = complete && rows.size == total && note.isBlank() &&
        rows.all { it.code.isNotBlank() && it.secid.substringAfter('.', "") == it.code } &&
        rows.map { it.secid }.toSet().size == total

    /** 抬头文案：「共 86 只 · 取前 12 只」/「取前 12 只」（总数未知时不说总数）。 */
    fun headline(count: Int = rows.size): String =
        if (totalKnown) "共 $total 只 · 取前 $count 只" else "取前 $count 只"


    fun headlineEffective(effective: Int): String = when {
        effective < 0 -> headline()
        totalKnown -> "有效 $effective 只 / 共 $total 只"
        // 总数不知道时只给有效样本，绝不拿它冒充总数
        else -> "有效 $effective 只"
    }
}

/**
 * 成分股的排序轴（**中位数/均值/分位统计必须用 [CAP] 且翻页到全量**）。
 *
 * 为什么做成显式参数而不是留一个默认值了事：东财 clist 的 `fid` 决定"先给谁"，而"按涨幅降序
 * 取前 N"是一个**有偏抽样** —— 它天然把"今天涨得多的"选进来、把亏损/停牌的挤出去。实测：
 *  - `BK0438`（132 只）涨幅序前 100 的 PE 中位 28.49 / 市值序前 100 是 21.41 / 全量 132 是 22.97；
 *  - `BK1205`（632 只）涨幅序前 300 偏 +30.5%、市值序前 300 偏 0.0%；
 *  - `BK1216`（512 只）涨幅序 +39.1%、**市值序前 300 仍偏 +11.5%**。
 *
 * 所以分工是：榜单/排行用涨幅序（它的语义本来就是"涨得最多的"），统计用 [CAP] 并且必须翻页到全量。
 */
enum class ConstituentSort(
    /** 东财 clist 的 `fid` 值。 */
    val fid: String,
    val label: String,
) {
    /** 总市值降序（`fid=f20`）：与涨跌无关，偏差最小。 */
    CAP("f20", "市值"),
    /** 涨幅降序（`fid=f3`）：只用于榜单语义，**不可**用于统计。 */
    PCT("f3", "涨幅"),
}


data class MissingQuote(
    val secid: String,
    val reason: String,
    val name: String? = null,
    val code: String? = null,
) {
    /** 行标题：真名 → 去前缀代码 → 「—」（**永不返回 secid**）。 */
    val title: String
        get() = name?.takeIf { it.isNotBlank() }
            ?: code?.takeIf { it.isNotBlank() }
            ?: "—"
}


data class QuoteBatch(
    val rows: List<Quote>,
    val missing: List<MissingQuote>,
) {
    val isEmpty: Boolean get() = rows.isEmpty() && missing.isEmpty()
    fun quoteOf(secid: String): Quote? = rows.firstOrNull { it.secid == secid }
    fun missingOf(secid: String): MissingQuote? = missing.firstOrNull { it.secid == secid }
}
