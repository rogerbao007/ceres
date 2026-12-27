package com.ceres.ui.quant

import com.ceres.data.MarketRepository
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.ScreenFilter
import com.ceres.data.localdb.DerivedMatrix

/**
 * 双池交集的数据路径：**一次筛（超短池）+ 一次矩阵批量读（趋势侧）+ 纯函数判定**。
 *
 * ## 为什么不复用 `loadQuant`
 * `loadQuant` 产出的是 `ScreenHit`（评分/理由/缺项），**不带 `Derived`**；而双池要判的
 * "MA20 上翘 / 距 60 日高 / 站上均线"全在 `Derived` 里。硬把 Derived 塞进 `ScreenHit`
 * 会污染十几处调用点，所以这里单开一条窄路径：候选怎么来、派生量怎么取，都在这个文件里说清。
 *
 * ## 候选从哪来（三步，每一步都能被探针复现）
 * 1. `repo.screenEx(ULTRA_FILTER)` —— 先用**能用条件表达的那部分**超短池条件筛一遍
 *    （价格/流通盘/换手/成交额/涨幅/5 日/量比）。这一步只走「全市场落盘快照 + 本地判据」，
 *    不截断候选（不新增网络路径）。
 * 2. `repo.derivedScan { id, _ -> id in 候选集 }` —— 从本地派生矩阵**批量读**这几只的
 *    日线派生量（零网络），逐只 `row.toDerived()`。矩阵里没有的票 → 派生量全 null，
 *    趋势侧那几条如实进 `missing`（不补 0、不猜）。
 * 3. `DualPool.strictUltra/strictTrend/intersect` —— 纯函数判定，逐条给 `Item`。
 *
 * ## 三条诚实边界
 * - 超短池里"距当日高 ≤3%"用 `Quote.high/price` 现算（`screenEx` 表达不了，但它零成本）；
 * - 趋势侧的"MA20 上翘"要矩阵 v4；老矩阵（v3）会缺这一列 → 该条进 `missing`，
 *   整只票**不会**被判成命中（也不会被说成"不达标"）；
 * - **板块共振（`resonance.strong_candidates_min = 2`）本轮没有参与判定**：我们只有
 *   "成员最少板块的上涨家数"这一近似（`ShortEnrich.sectorLinksOf`），与上游
 *   "同板块 ≥2 只涨幅 ≥2.2% 且成交额 ≥3 亿"不是同一个量。这里如实标注未参与，
 *   而不是拿近似值当原口径（[DualPoolOutcome.resonanceNote] 会带出去）。
 */
data class DualPoolOutcome(
    /** 超短池候选（`screenEx` 返回并过了超短池全部条件）。 */
    val ultraCount: Int,

    val ultraOnlyMissing: Int = 0,
    /** 候选里**至少有一条真判不过**的只数。 */
    val ultraFailed: Int = 0,
    /** 这些"只缺依据"的票缺的是哪几轴（取出现最多的几项，给抬头用）。 */
    val ultraMissingAxes: List<String> = emptyList(),
    /** 双池都成立。 */
    val intersection: List<DualRow>,
    /** 超短池成立、趋势侧**恰好差 1 项**（上游叫「准交集」）。 */
    val preDiffOne: List<DualRow>,
    /** 超短池成立、但趋势侧缺依据 → 无法断言差几项（单列，不许并进 `preDiffOne`）。 */
    val preUnknown: List<DualRow>,
    /** 抬头必须说清的口径（扫描面 / 未参与项 / 失败原因）；没有就 null。 */
    val note: String?,
) {
    /**
     * 超短池那一行的**唯一文案实现**（r8p-02）。
     *
     * 旧写法在 `QuantScreens.kt` 里直接拼「超短池通过 ${'$'}{ultraCount} 只」，于是矩阵缺失时
     * 出现「通过 0 只」与「候选 74 只」并排 —— 那是把"没判过"印成了"判不过"。
     * 现在按三分支说清，且**只要存在"只缺依据"的票，就绝不写"通过 0 只"这种结论句**：
     *   · 全过 > 0：`74 候选：12 全过、0 缺依据`
     *   · 全过 = 0 且缺依据 > 0：`74 候选：0 全过、74 缺依据（量比 · 5日涨幅）` ← 矩阵缺失形态
     *   · 全过 = 0 且缺依据 = 0：`74 候选：0 全过、74 判不过`
     */
    fun ultraLine(): String {
        val cand = ultraCount + ultraOnlyMissing + ultraFailed
        val axes = if (ultraMissingAxes.isEmpty()) "" else "（${ultraMissingAxes.joinToString(" · ")}）"
        return when {
            // 每个数都标清是**哪一侧**（UI 审计 UI-B-035）：抬头里"0 缺依据"与"另有 1 只趋势侧缺依据"
            // 并排时，读者只会读成"自相矛盾"——其实一个是超短池侧、一个是趋势侧。
            ultraCount > 0 -> "$cand 候选（超短池侧）：$ultraCount 全过、$ultraOnlyMissing 缺依据$axes"
            ultraOnlyMissing > 0 -> "$cand 候选（超短池侧）：0 全过、$ultraOnlyMissing 缺依据$axes" +
                "（缺依据不是判不过：这些票的轴缺数据，本轮没判）"
            else -> "$cand 候选（超短池侧）：0 全过、$ultraFailed 判不过"
        }
    }


    val resonanceNote: String =
        "板块共振（同板块 ≥2 只强势股）本轮未参与判定：现有数据只有「板块上涨家数」这一近似，" +
            "与上游口径不是同一个量，所以不拿它顶替。"

    companion object {
        /** 预览用空态（`rememberData` 首帧还没取数时也是它）。 */
        val EMPTY_OUTCOME: DualPoolOutcome = DualPoolOutcome(
            ultraCount = 0, intersection = emptyList(), preDiffOne = emptyList(),
            preUnknown = emptyList(), note = null,
        )
    }
}

/** 一只票的双池判定（连逐条清单一起带着走，界面按清单渲染"为什么"）。 */
data class DualRow(
    val quote: Quote,
    val ultra: DualPool.PoolCheck,
    val trend: DualPool.PoolCheck,
    val quality: List<DualPool.Item>,
    val kind: DualPool.IntersectKind,
    /** 派生量（趋势侧的依据）；界面展开时用它显示原始数字。 */
    val derived: Derived,
) {
    /** 趋势侧唯一没过的那一项（准交集才非空）。 */
    val missingQuality: DualPool.Item? get() = quality.firstOrNull { it.state == DualPool.TriState.FAIL }
}

/**
 * 超短池"能用 ScreenFilter 表达的那部分"条件。
 *
 * 严格大于/小于在 `NumCond` 里靠 `open` 表达；换手/成交额这两条上游是 `_exclusive`，
 * 这里用 `open = true` 而不是"挪 0.001"——挪数字只是把它变成可能被浮点擦掉的近似。
 *
 * 不在这个 filter 里的三条（`距当日高 ≤3%`、`量比 >1.2` 的精确边界、`5 日涨幅 ≤18%`
 * 的矩阵来源）由 `DualPool.strictUltra` 二次判定；这里宁可**多放进来几只**，
 * 也不在这里做"看起来一样"的近似——放进来后被纯函数判掉，理由还能说清。
 */
internal val ULTRA_FILTER: ScreenFilter = ScreenFilter(
    minPct = DualPool.ULTRA_CHANGE_MIN,
    maxPct = DualPool.ULTRA_CHANGE_MAX,
    price = com.ceres.data.NumCond.between(DualPool.ULTRA_PRICE_MIN, DualPool.ULTRA_PRICE_MAX),
    minTurnover = DualPool.ULTRA_TURNOVER_MIN,
    minAmount = DualPool.ULTRA_AMOUNT_MIN,
    limit = 200,
)


/**
 * 出图用的定格样张（`tools/shot.sh quant-dual`）。
 *
 * 为什么必须定格：`MockRepository` 的 `derivedScan` 默认返回 `Err`（"没有本地库的仓库本来就
 * 给不出这张矩阵"），所以真跑一遍会得到"趋势侧全部缺依据"的空态 —— 出图只能看见空壳，
 * 而空壳恰恰是我们最难判断的形态（每一行是不是对齐、徽章是不是撞车，只有有数据时才看得见）。
 */
internal object DualPoolPreview {
    var sample: DualPoolOutcome? = null

    private fun q(
        code: String, name: String, price: Double, pct: Double,
        turnover: Double, amount: Double, floatCap: Double,
    ) =
        Quote(
            secid = if (code.startsWith("6")) "1.$code" else "0.$code",
            code = code, name = name, price = price, prevClose = price / (1 + pct / 100), open = price,
            high = price * 1.008, low = price * 0.99, volume = amount / price / 100, amount = amount,
            turnover = turnover, pe = 25.0, pb = 3.0, floatCap = floatCap,
        )

    private fun d(pct5d: Double, dist60: Double, ma5: Double, ma10: Double, ma20: Double, slope: Double) =
        Derived(volumeRatio = 1.6, pct5d = pct5d, distTo60dHigh = dist60, distToMa5 = ma5,
            distToMa10 = ma10, distToMa20 = ma20, ma20Slope = slope, vwapDev = 0.5)

    fun build(): DualPoolOutcome {
        val rows = mutableListOf<DualRow>()
        fun row(code: String, name: String, price: Double, pct: Double, dd: Derived, turnover: Double = 4.5) {
            val quote = q(code, name, price, pct, turnover, 6.8e8, 120e8)
            val ultra = DualPool.strictUltra(quote, dd)
            val trend = DualPool.strictTrend(quote, dd)
            val quality = DualPool.trendQualityItems(quote, dd)
            rows += DualRow(quote, ultra, trend, quality, DualPool.intersect(ultra, trend, quality), dd)
        }
        // 价格必须落在**超短池窗口 5–30 元**、且趋势池要求 8 元以上 —— 两池的窗口不重合是
        // 上游口径本身的特点，样张的取值必须同时满足才能出「交集」。第一版样张塞了茅台(1688)/
        // 宁德(268)，被超短池静默判掉，渲出来是空壳。样张的取值本身也是测试用例。
        // 两条交集：趋势侧全过（价格 8–30、换手 2–8、量能 ≤2 倍、MA20 上翘）。
        row("600030", "中信证券", 28.60, 3.4, d(6.0, -4.0, 1.2, 2.4, 3.6, 0.4))
        row("002027", "分众传媒", 8.60, 4.2, d(8.5, -6.0, 0.9, 1.8, 2.7, 0.3))
        // 两条准交集：趋势侧各差一项（量能 2.3 > 2 / 换手 1.5 < 2），界面要能看出「差的是哪一项」。
        row("600000", "浦发银行", 10.20, 3.2, d(5.0, -8.0, 0.6, 1.4, 2.1, 0.2).copy(volumeRatio = 2.4))
        // 第二只准交集：差的是「距 60 日高」（−11% 差一点点就进 10% 以内）。
        row("601607", "上海医药", 21.40, 3.1, d(4.2, -11.0, 0.4, 1.1, 1.9, 0.15))
        // 一条判不了：MA20 斜率缺失（老矩阵 v3 的形态），必须单列而不是混进准交集。
        row("000001", "平安银行", 12.60, 3.0, Derived(volumeRatio = 1.5, pct5d = 5.0, distTo60dHigh = -7.0,
            distToMa5 = 0.8, distToMa10 = 1.6, distToMa20 = 2.4, ma20Slope = null, vwapDev = 0.4))
        val inter = rows.filter { it.kind == DualPool.IntersectKind.INTERSECTION }
        val pre = rows.filter { it.kind == DualPool.IntersectKind.PRE_DIFF_ONE }
        val unknown = rows.filter { it.kind == DualPool.IntersectKind.PRE_UNKNOWN }
        return DualPoolOutcome(
            ultraCount = rows.count { it.ultra.hit },
            intersection = inter, preDiffOne = pre, preUnknown = unknown,
            note = "样张（出图用）：5 只候选，2 只交集、${pre.size} 只准交集、${unknown.size} 只趋势侧缺依据",
        )
    }
}

suspend fun loadDualPool(repo: MarketRepository): Result<DualPoolOutcome> {
    DualPoolPreview.sample?.let { return Result.Ok(it) }
    // ① 超短池候选：走数据层唯一入口——全市场落盘快照 + 本地判据（`HybridRepository.screenEx`，
    // 2026-12-19 起无 TDX/HTTP 兜底）。**不再截断到 DUAL_MAX_ROWS=60 只**：以前取的是按涨幅排的前 60 只，

    val screened = repo.screenEx(ULTRA_FILTER)
    val candidates: List<Quote> = when (screened) {
        is Result.Ok -> screened.value.quotes.filter { it.isTradableStock() }
        // 不要在这里拼「筛选接口不可用：」前缀：界面会过一遍 `humanReason`，
        // 前缀叠上去就成「筛选接口不可用：当前数据源不支持条件筛选」——"筛选"重复两次。
        // 原样交给上游翻译，数据层只负责给事实。
        is Result.Err -> return Result.Err(screened.message ?: "筛选接口不可用")
    }
    if (candidates.isEmpty()) {
        return Result.Ok(
            DualPoolOutcome(
                ultraCount = 0, intersection = emptyList(), preDiffOne = emptyList(),
                preUnknown = emptyList(), note = "这一轮没有票通过超短池的前置条件（不是「没有好票」，是条件没命中）",
            )
        )
    }
    val ids = candidates.map { it.secid }.toSet()
    // ② 一次矩阵批量读：谓词只做"是不是候选"，取值靠 `kept`（`ScanResult.Hit` 不带数值）。
    val kept = HashMap<String, DerivedMatrix.Row>(ids.size * 2)
    val scan = repo.derivedScan { id, row -> if (id in ids) { kept[id] = row; true } else false }
    val matrixNote: String? = when (scan) {
        is Result.Ok -> if (kept.isEmpty()) "派生矩阵里没有这些票（矩阵还没建或水位落后），趋势侧全部缺依据" else null
        is Result.Err -> "派生矩阵不可用（${scan.message}），趋势侧全部缺依据"
    }
    // ③ 纯函数判定。
    val rows = ArrayList<DualRow>(candidates.size)
    for (q in candidates) {
        val base = with(Screening) { Derived.of(q, null, null) }
        val d = kept[q.secid]?.let { row -> with(Screening) { row.toDerived(base) } } ?: base
        val ultra = DualPool.strictUltra(q, d)
        val trend = DualPool.strictTrend(q, d)
        val quality = DualPool.trendQualityItems(q, d)
        rows += DualRow(q, ultra, trend, quality, DualPool.intersect(ultra, trend, quality), d)
    }
    val inter = rows.filter { it.kind == DualPool.IntersectKind.INTERSECTION }.sortedByDescending { it.quote.pct }
    val pre = rows.filter { it.kind == DualPool.IntersectKind.PRE_DIFF_ONE }.sortedByDescending { it.quote.pct }
    val preUnknown = rows.filter { it.kind == DualPool.IntersectKind.PRE_UNKNOWN }.sortedByDescending { it.quote.pct }
    val onlyMissingRows = rows.filter { r -> !r.ultra.hit && r.ultra.failures.isEmpty() && r.ultra.missing.isNotEmpty() }
    val failedRows = rows.filter { r -> r.ultra.failures.isNotEmpty() }
    val missAxes = onlyMissingRows.flatMap { it.ultra.missing }
        .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(3).map { it.key }
    val note = buildString {
        append("超短池候选 ${candidates.size} 只（已按超短池条件先筛一轮）")
        if (inter.isEmpty() && pre.isEmpty()) append("；本轮无交集、也无准交集")
        matrixNote?.let { append("；$it") }
    }
    return Result.Ok(
        DualPoolOutcome(
            ultraCount = rows.count { it.ultra.hit },
            // r8p-02：把"全过"与"只缺依据"拆开。矩阵未建/覆盖不足时，
            // 命中为 0 但**一只都没判过**，必须与"判不过"分开计数（否则「通过 0 只」＝假结论）。
            ultraOnlyMissing = onlyMissingRows.size,
            ultraFailed = failedRows.size,
            ultraMissingAxes = missAxes,
            intersection = inter,
            preDiffOne = pre,
            preUnknown = preUnknown,
            note = note,
        )
    )
}
