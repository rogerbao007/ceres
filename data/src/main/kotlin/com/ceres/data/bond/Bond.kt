package com.ceres.data.bond

import com.ceres.data.Bar
import com.ceres.data.OrderBook
import com.ceres.data.Result
import com.ceres.data.TrendPoint
import java.util.Calendar
import java.util.TimeZone

/**
 * 可转债（转债池）的数据模型与仓储。
 *
 * 为什么单独一个包、不复用 eastmoney/ 那一套：
 *  1) 转债的行情字段和股票不是一套（转股价 f235、转股价值 f236、溢价率 f237、回售/赎回触发价
 *     f239/f240，且成交量单位是「手＝10 张＝1000 元面值」，和股票的 100 股完全不同）；
 *  2) eastmoney/ 目录由 perf 同学在改，我不动它，两边互不影响。
 *
 * 单位约定（全项目统一，UI 不再二次换算）：
 *  - price 元/张（转债面值 100 元，报价 3 位小数，如 127.898）
 *  - pct / convPremium / purePremium / turnover 百分数（32.54 表示 32.54%）
 *  - amount 元；remainSize / issueSize 亿元面值；remainYears 年
 *  - convValue 转股价值（元/张），pureValue 纯债价值（元/张）
 *
 * 拿不到就留 null/0，绝不编造：纯债溢价率只有详情源（东财 RPTA_WEB_KZZ_LS）才有，
 * 列表里是 null，UI 显示「—」。
 */
data class ConvertibleBond(
    val code: String,
    val name: String,
    /** 现价（元/张）；未上市/停牌为 0 */
    val price: Double,
    /** 涨跌幅 % */
    val pct: Double,
    /** 成交额 元 */
    val amount: Double,
    /** 换手率 % （成交量 / 剩余份额） */
    val turnover: Double,
    val stockCode: String,
    val stockName: String,
    /** 正股涨跌幅 % */
    val stockPct: Double,
    /** 正股价 元（东财 f229），拿不到为 0 */
    val stockPrice: Double = 0.0,
    /** 转股价 元 */
    val convPrice: Double,
    /** 转股价值 元/张 = 100 / 转股价 * 正股价 */
    val convValue: Double,
    /** 转股溢价率 % = 现价 / 转股价值 - 1 */
    val convPremium: Double,
    /** 纯债溢价率 % —— 仅详情接口给，列表为 null */
    val purePremium: Double? = null,
    /** 剩余规模（亿元面值）。由 成交额/换手率 反推（见 BondRepository.remainSize），误差 <1% */
    val remainSize: Double,

    val remainEstimated: Boolean = false,
    /** 剩余年限（到期日 - 今天，按 365.25 天/年） */
    val remainYears: Double,
    /** 信用评级，如 AA / AA- / AAA；无评级为 "" */
    val rating: String,
    /** 上市日期 yyyy-MM-dd；未上市为 "" */
    val listed: String,

    val expireDate: String = "",
    /** 发行规模（亿元面值），给详情页做「已转股比例」参考 */
    val issueSize: Double = 0.0,
    /** 回售触发价 元（正股价低于它触发回售） */
    val resaleTrigger: Double = 0.0,
    /** 强赎触发价 元（正股价高于它触发强赎） */
    val redeemTrigger: Double = 0.0,
    /** 是否含赎回条款 / 回售条款（东财 IS_REDEEM / IS_SELLBACK 的「是」） */
    val hasRedeemClause: Boolean = false,
    val hasResaleClause: Boolean = false,
    /**
     * `IS_REDEEM` / `IS_SELLBACK` 这两列**是否出现在响应里**。
     *
     * 东财对一部分老债不给这两列（整行缺失），此时 `hasRedeemClause=false` 是"没说"而不是"没有条款"。
     * 两者在转债规则里后果完全不同（"没有强赎条款"意味着永远不强赎），所以必须分开。
     */
    val isRedeemColumnPresent: Boolean = false,
    val isSellbackColumnPresent: Boolean = false,
    /** 支撑这份数据的源，UI 的失败提示里会用到 */
    val source: String = "",

    // ── 2026-11-27 筛选底座（lead「转债筛选的数据底座」）────────────────────────────
    // 下面这一组全是**筛选口径**要用的字段，不是展示字段。取不到就 null/0 + 对应的 known，
    // 绝不按行业惯例编（见 `BondTerms` 的 KDoc）。

    /**
     * 转股溢价率**源返回值**（东财 `f237`），只用于对拍。
     *
     * 我们对外展示与筛选用的 [convPremium] 是**自己算的**：
     * `(债价 / 转股价值 - 1) × 100`，其中 `转股价值 = 100 / 转股价 × 正股价`。
     * 为什么以自己算的为准：源字段可能滞后于正股当刻价（尤其盘中正股跳动快时），
     * 而筛选是"拿此刻的两个价做比较"，用滞后的溢价率会选出已经不符合条件的债。
     */
    val convPremiumSource: Double = 0.0,
    /** 每一年票面利率（%），从 `INTEREST_RATE_EXPLAIN` 抽；空 = 源没给或抽不出 */
    val couponRates: List<Double> = emptyList(),
    /** 到期赎回价（占面值 %，107 表示 107 元），从 `REDEEM_CLAUSE` 抽；0 = 抽不到 */
    val maturityRedeemPct: Double = 0.0,
    /** 强赎计数规则（连续 N 日中 M 日 ≥ 转股价的 X%），抽不到为 null —— **不写死 15/30** */
    val redeemRule: RedeemRule? = null,
    /** 税前到期收益率 %；没有票息数据为 null */
    val ytmPreTax: Double? = null,
    /** 税后到期收益率 %（利息按 20% 计税）；没有票息数据为 null */
    val ytmAfterTax: Double? = null,
    /** 强赎状态（触发/公告/执行），见 [RedeemStatus] */
    val redeemStatus: RedeemStatus = RedeemStatus.UNKNOWN,
    /** 已满足强赎条件的天数（按条款窗口从正股日 K 数出来）；null = 没数（缺正股 K 线或规则抽不到） */
    val redeemDaysMet: Int? = null,
    /** 强赎公告日 `yyyy-MM-dd`（东财 `NOTICE_DATE_SH`/`NOTICE_DATE_HS`）；无 = "" */
    val redeemNoticeDate: String = "",
    /** 强赎执行价（元/张，东财 `EXECUTE_PRICE_SH`/`EXECUTE_PRICE_HS`）；无 = 0 */
    val redeemExecPrice: Double = 0.0,
    /** 正股所属行业（证监会门类，如 `C15酒、饮料和精制茶制造业`）；无 = "" */
    val stockIndustry: String = "",
) {
    val isUp: Boolean get() = price > 0 && pct > 0.0001
    val isDown: Boolean get() = price > 0 && pct < -0.0001
    val traded: Boolean get() = price > 0

    /** 双低 = 价格 + 转股溢价率，转债圈最常用的排序指标 */
    val doubleLow: Double get() = if (price <= 0) Double.MAX_VALUE else price + convPremium

    /** 东财 secid：沪市 11xxxx/113xxx 走 1.，深市 12xxxx 走 0. */
    val secid: String get() = bondSecid(code)

    /** 正股的 secid，用于点击跳转个股页 */
    val stockSecid: String get() = stockSecidOf(stockCode)

    /** 价格 3 位小数，转债报价就是 3 位，用 2 位会看不出 0.001 的跳动 */
    val priceText: String get() = if (price > 0) String.format(java.util.Locale.US, "%.3f", price) else "—"
    val pctText: String get() = if (traded) String.format(java.util.Locale.US, "%+.2f%%", pct) else "—"
    val premiumText: String get() = if (convValue > 0) String.format(java.util.Locale.US, "%.2f%%", convPremium) else "—"
    val convValueText: String get() = if (convValue > 0) String.format(java.util.Locale.US, "%.2f", convValue) else "—"
    val remainText: String get() = if (remainSize > 0) String.format(java.util.Locale.US, "%.1f亿", remainSize) else "—"

    // ── 空值语义（2026-11-24 明确）────────────────────────────────────────────
    //
    // 这个类里数值字段用 `0.0` 表示"源没给"，`rating`/`listed`/`expireDate` 用 `""`。
    // 问题在于"转股价 0.0"与"转股价未知"在契约里长得一样，而 UI/规则层（`BondRules`）
    // 必须能分辨——**没数据时它要少判一档，而不是把 0 元当成一个真的转股价**去算溢价。
    // 所以这里给每个"可能缺"的字段配一个 `…OrNull`：存储只有一份（还是 0.0），
    // 但语义在出口处被显式化，调用方不必各自写 `if (x > 0)`（写漏一处就是一次错判）。
    val convPriceOrNull: Double? get() = convPrice.takeIf { it > 0 }
    val convValueOrNull: Double? get() = convValue.takeIf { it > 0 }
    val convPremiumOrNull: Double? get() = if (convValue > 0) convPremium else null
    val redeemTriggerOrNull: Double? get() = redeemTrigger.takeIf { it > 0 }
    val resaleTriggerOrNull: Double? get() = resaleTrigger.takeIf { it > 0 }
    /** 发行规模（亿元）：东财 `ACTUAL_ISSUE_SCALE`，缺为 null（不是 0 亿）。 */
    val issueSizeOrNull: Double? get() = issueSize.takeIf { it > 0 }
    /** 剩余规模（亿元）：推算值，缺为 null。 */
    val remainSizeOrNull: Double? get() = remainSize.takeIf { it > 0 }
    /** 信用评级；无评级为 null（`""` 在 UI 上要和"未评级"区分开）。 */
    val ratingOrNull: String? get() = rating.takeIf { it.isNotBlank() }
    /** 到期日；缺为 null。 */
    val expireDateOrNull: String? get() = expireDate.takeIf { it.length >= 10 }
    /** 是否含强赎条款：源没给这一列时为 null（三态，bool 装不下）。 */
    val redeemClauseOrNull: Boolean? get() = if (isRedeemColumnPresent) hasRedeemClause else null
    /** 双低筛选用：价格与溢价率都有效才算得出 */
    val doubleLowOrNull: Double? get() = if (price > 0 && convValue > 0) price + convPremium else null
    /** 已满足强赎天数 / 条款要求天数，UI 显示「12/15 日」；规则抽不到为 null */
    val redeemProgressText: String?
        get() {
            val rule = redeemRule ?: return null
            val met = redeemDaysMet ?: return null
            return "$met/${rule.needDays}"
        }
    val resaleClauseOrNull: Boolean? get() = if (isSellbackColumnPresent) hasResaleClause else null

}

/**
 * 强赎状态。**"触发"与"公告"是两件事**：满足条款只是"够条件"，是否行使是发行人决定，
 * 公告了才是真的要赎（这两者在筛选里的含义完全不同：触发还能赌不下修，公告了就只能准备转股或卖出）。
 *
 * [UNKNOWN] 用在"连条款都没给"的标的上——不要把"没数据"塞进 [NOT_TRIGGERED]，
 * 那会让"永不强赎"的老债看起来和"今天没满足条件"一样。
 */
enum class RedeemStatus(val zh: String) {
    /** 满足条款天数（redeemDaysMet ≥ rule.needDays） */
    TRIGGERED("已触发"),
    /** 只有部分天数（0 < met < need） */
    COUNTING("计数中"),
    /** 未满足 */
    NOT_TRIGGERED("未触发"),
    /** 已公告强赎/已进入赎回程序 */
    ANNOUNCED("公告中"),
    /** 已执行（退市/停止交易） */
    EXECUTED("已执行"),
    /** 条款或数据缺失，状态不可判 */
    UNKNOWN("—"),
    ;
}

/** 转债代码 → 东财 secid。11x/113x 在沪市，12x 在深市，40x 是老三板退债（不交易）。 */
fun bondSecid(code: String): String = when {
    code.startsWith("11") -> "1.$code"
    code.startsWith("12") -> "0.$code"
    else -> "0.$code"
}

/** 正股代码 → secid：6/9 开头沪市，其余深市（含北交所）。 */
fun stockSecidOf(code: String): String = when {
    code.isEmpty() -> ""
    code.startsWith("6") || code.startsWith("9") -> "1.$code"
    else -> "0.$code"
}

/** 详情页要的一组数据：行情 + 分时 + 日K + 五档 + 条款。 */
data class BondDetail(
    val bond: ConvertibleBond,
    /** 纯债价值 元/张（东财 RPTA_WEB_KZZ_LS），拿不到为 null */
    val pureValue: Double?,
    val bars: List<Bar>,
    val trends: List<TrendPoint>,
    val book: OrderBook?,
    /** 赎回条款 / 回售条款原文（东财条款字段，可能很长，UI 折叠显示） */
    val redeemClause: String,
    val resaleClause: String,
    /** 数据来源与降级说明，详情页底部小字展示，便于排查 */
    val notes: List<String>,
)

/** 一个可替换的转债数据源。东财为主，新浪列表兜底。 */
interface BondSource {
    val name: String
    suspend fun list(): Result<List<ConvertibleBond>>
    suspend fun detail(code: String): Result<BondDetail>
}

/**
 * 转债池仓储：主源东财 datacenter（一次请求拿全表），失败退新浪列表；
 * 10 秒内存缓存 + 手动刷新（下拉/按钮传 force=true）。
 *
 * 不做 Dispatchers 切换：调用方（Compose 的 rememberData / 协程）负责放到 IO 线程，
 * 这样 preview 端不需要 Android 的 Dispatchers.Main。
 */
object BondRepository {

    /** 行情类数据 10 秒内复用：转债盘口跳动比股票慢，10 秒足够，省得每次进页面都打网络 */
    const val CACHE_TTL_MS = 10_000L

    private class Entry(val at: Long, val value: Result<*>)

    private val cache = HashMap<String, Entry>()
    private val lock = Any()
    private var hits = 0
    private var misses = 0

    private val sources: List<BondSource> = listOf(EastmoneyBondSource, SinaBondSource)

    /**
     * 转债两条腿在 `DayPolicy.CANDIDATES[BOND]` / `SourceAdmin` 腿表里的源 id（G-07）。
     * 东财主源的名字是 `"eastmoney"` 但闸门 spec id 是 `em-dc`（datacenter-web），
     * 这里显式对齐，避免腿表上出现一个"em-dc 空白 + eastmoney 不在表里"的错位。
     */
    val LEG_IDS: List<String> = listOf("em-dc", "sina")

    /** 源名 → 腿表源 id（与 [LEG_IDS] 同序对应）。 */
    private fun legIdOf(src: BondSource): String = when (src.name) {
        "eastmoney" -> "em-dc"
        else -> src.name
    }


    @Volatile
    var lastSanity: BondSanity.Report = BondSanity.Report()
        private set

    /**
     * 全市场在市转债（只含能报价的，未上市/退市不进来，否则排序会被 0 价格污染）。
     *
     * v1.9：内部自己切到 IO 线程。探针实测发现"调用方忘了包 Dispatchers.IO"时，
     * 转债池的 3 个 datacenter 请求（332/106/192ms）会整段跑在 `main` 上——
     * 这是唯一一类会在主线程阻塞十几毫秒以上的操作（联想网络更糟），所以在这里兜住。
     */
    suspend fun list(force: Boolean = false): Result<List<ConvertibleBond>> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { listInner(force) }

    private suspend fun listInner(force: Boolean): Result<List<ConvertibleBond>> =
        cached("list", force) {
            var lastError = ""
            for (src in sources) {
                val r = com.ceres.data.gate.SourceScheduler.inDataset(
                    "BOND", "可转债", market = com.ceres.data.MarketMode.CN.tag,
                ) { src.list() }
                when (r) {
                    is Result.Ok -> {
                        if (r.value.isNotEmpty()) {
                            com.ceres.data.gate.SourceScheduler.noteLegWin(legIdOf(src), "BOND")
                            // 统一在这里做一次算术自检/清洗：换源（新浪兜底）时同样生效
                            val (fixed, report) = BondSanity.repair(r.value)
                            lastSanity = report.copy(purePremiumFilled = fixed.count { it.purePremium != null })
                            if (fixed.isNotEmpty()) return@cached Result.Ok(fixed)
                        }
                        lastError += "${src.name}: 返回空列表; "
                    }
                    is Result.Err -> lastError += "${src.name}: ${r.message}; "
                }
            }
            Result.Err("转债列表获取失败 —— $lastError")
        }

    suspend fun detail(code: String, force: Boolean = false): Result<BondDetail> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { detailInner(code, force) }

    private suspend fun detailInner(code: String, force: Boolean): Result<BondDetail> =
        cached("detail:$code", force) {
            var lastError = ""
            for (src in sources) {
                val r = com.ceres.data.gate.SourceScheduler.inDataset(
                    "BOND", "可转债", market = com.ceres.data.MarketMode.CN.tag,
                ) { src.detail(code) }
                when (r) {
                    is Result.Ok -> {
                        com.ceres.data.gate.SourceScheduler.noteLegWin(legIdOf(src), "BOND")
                        return@cached r
                    }
                    is Result.Err -> lastError += "${src.name}: ${r.message}; "
                }
            }
            Result.Err("转债详情获取失败 —— $lastError")
        }

    fun cacheClear() = synchronized(lock) { cache.clear() }

    fun cacheStats(): String = synchronized(lock) { "bond cache entries=${cache.size} hit=$hits miss=$misses" }

    private suspend fun <T> cached(key: String, force: Boolean, block: suspend () -> Result<T>): Result<T> {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val e = cache[key]
            if (!force && e != null && now - e.at < CACHE_TTL_MS) {
                hits++
                if (com.ceres.data.diag.RuntimeLog.enabled) {
                    com.ceres.data.diag.RuntimeLog.event(
                        com.ceres.data.diag.RuntimeLog.Kind.CACHE,
                        "bond:" + key.substringBefore(':'),
                        "hit age=${now - e.at}ms ttl=${CACHE_TTL_MS}ms",
                        0, 0, true,
                    )
                }
                @Suppress("UNCHECKED_CAST")
                return e.value as Result<T>
            }
        }
        if (com.ceres.data.diag.RuntimeLog.enabled) {
            com.ceres.data.diag.RuntimeLog.event(
                com.ceres.data.diag.RuntimeLog.Kind.CACHE,
                "bond:" + key.substringBefore(':'),
                "miss force=$force", 0, 0, false,
            )
        }
        val fresh = block()
        synchronized(lock) {
            misses++
            cache[key] = Entry(now, fresh)
        }
        return fresh
    }

    // ── 剩余规模：东财报表里没有这一列，用「成交量 / 换手率」反推 ─────────────────
    //
    // 东财转债换手率 = 成交量(手) / 剩余份额(手)。1 手 = 10 张 = 1000 元面值，所以
    //   剩余面值(元) = vol(手) * 1000 / (turnover% / 100) = vol * 1e5 / turnover
    // 验证（2026-11-20 收盘）：佐力转债 vol=137147 手 TO=10.00% → 13.715 亿元 ≈ 发行 13.709 亿；
    // 广核转债 vol=582160 手 TO=16.2% → 35.94 亿元，与东财历史表 SYFE 的 35.93 亿元一致。
    // 换手率只有 2 位小数，反推误差 <1%，并且用发行规模做上限截断（未转股不会超过发行额）。
    internal fun remainSize(volumeHands: Double, turnoverPct: Double, issueSize: Double): Double {
        if (volumeHands <= 0 || turnoverPct <= 0) return 0.0
        val derived = volumeHands * 1e5 / turnoverPct / 1e8
        return if (issueSize > 0 && derived > issueSize) issueSize else derived
    }

    /** 剩余年限：到期日到今天的年数，交易日不交易时也要算得对，所以用日历日。 */
    internal fun yearsUntil(expire: String, now: Long = System.currentTimeMillis()): Double {
        val ms = parseDate(expire) ?: return 0.0
        val days = (ms - now).toDouble() / 86_400_000.0
        return if (days > 0) days / 365.25 else 0.0
    }

    /**
     * 今天（`yyyy-MM-dd`，东八区）。用于"退市日是否已过"这类判断，不用于行情时间戳。
     *
     * **固定 `Locale.ROOT`**：这个键会被当成日期字符串逐字比较（`EastmoneyBondSource`
     * 的 `delisted <= BondRepository.todayKey()`），de/fr 的逗号小数与 ar 的阿拉伯-印度数字
     * 会让比较静默走反（2026-12-27 lint DefaultLocale）。
     */
    internal fun todayKey(now: Long = System.currentTimeMillis()): String {
        val c = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai")).apply { timeInMillis = now }
        return String.format(
            java.util.Locale.ROOT,
            "%04d-%02d-%02d",
            c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH),
        )
    }

    internal fun parseDate(s: String): Long? {
        val t = s.trim()
        if (t.length < 10) return null
        val y = t.substring(0, 4).toIntOrNull() ?: return null
        val m = t.substring(5, 7).toIntOrNull() ?: return null
        val d = t.substring(8, 10).toIntOrNull() ?: return null
        // 用 UTC 日历算，避免设备时区把到期日算成前一天
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        c.clear()
        c.set(y, m - 1, d, 0, 0, 0)
        return c.timeInMillis
    }
}
