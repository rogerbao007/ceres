package com.ceres.data

import com.ceres.data.gate.SourceRegistry
import com.ceres.data.perf.DayPolicy


object LegRegistry {

    enum class Kind {
        /** 绕闸门的自有客户端/二进制协议腿（TDX 排序榜、同花顺板块目录）。 */
        CODE,

        /** 走网络/仓库直调、但不在候选表轮转里的腿（计划外）。 */
        HTTP,


        KEY,

        /** 有 spec 但没有可用接入点（无客户端 / 不可作为稳定源 / 内部直调）。 */
        UNWIRED,
    }

    /** 腿行 `reasonCode` 的机器枚举（`usableReason` 仍给人话，二者并存）。 */
    enum class State {
        OK, COOLDOWN, REFUSED, NO_KEY, UNWIRED, NO_CLIENT
    }

    /**
     * 一条腿的静态元数据。
     *
     * @param markets 空集合 = 所有市场都展示；否则用 `MarketMode.tag`（`cn`/`hk`/`us`/`fut`）。
     * @param unwiredReason 仅 [Kind.UNWIRED] 使用：为什么无腿可发（会作为 `usableReason` 显示）。
     */
    data class LegSpec(
        val dataset: String,
        val source: String,
        val kind: Kind,
        val keyRequired: Boolean = false,
        val note: String = "",
        val label: String? = null,
        val usable: Boolean? = null,
        val usableReason: String? = null,
        val unwiredReason: String = "",
        val markets: Set<String> = emptySet(),
    )

    // ---------------------------------------------------------------- 代码腿（不经闸门/自有客户端）

    private val CODE_LEGS: List<LegSpec> = listOf(
        LegSpec(
            dataset = "RANK", source = "tdx", kind = Kind.CODE,
            label = "通达信",
            note = "服务端排序榜（二进制协议，不经闸门，无统计）；NET_INFLOW 不发这条腿",
        ),
        LegSpec(
            dataset = "BOARDS", source = "hithink", kind = Kind.CODE,
            label = "同花顺",
            note = "板块目录（同花顺自有接口，绕闸门；需要 Key）",
            keyRequired = true,
        ),
        // 卡片空间有限：腿表只回答"这条腿现在能不能用"，"它不支持什么功能"
        // （TDX 板块码取不到成分股）由 charts 在成分股空态里说。
        LegSpec(
            dataset = "BOARDS", source = "tdx", kind = Kind.CODE,
            label = "通达信",
            note = "板块兜底（二进制协议，不经闸门）",
        ),
    )

    // ---------------------------------------------------------------- Key 腿（同花顺 HithinkFund）

    private val KEY_LEGS: List<LegSpec> = listOf(
        LegSpec(
            dataset = "RANK", source = "hithink", kind = Kind.KEY,
            keyRequired = true,
            label = "同花顺 · 连板天梯",
            note = "Key 腿（limitUpLadder → HithinkFund）：无 Key 记 keyMissing 并返回显式 Err；不进 run() 轮转",
        ),
        LegSpec(
            dataset = "RANK", source = "hithink", kind = Kind.KEY,
            keyRequired = true,
            label = "同花顺 · 异动原因",
            note = "Key 腿（anomalies → HithinkFund）：无 Key 记 keyMissing 并返回显式 Err；不进 run() 轮转",
        ),
        LegSpec(
            dataset = "RANK", source = "hithink", kind = Kind.KEY,
            keyRequired = true,
            label = "同花顺 · 龙虎榜",
            note = "Key 腿（dragonTiger → HithinkFund）：无 Key 记 keyMissing 并返回显式 Err；不进 run() 轮转",
        ),
    )

    // ---------------------------------------------------------------- 计划外腿（仓库直调，不进轮转）

    private val OFFPLAN_LEGS: List<LegSpec> = listOf(
        // 2026-11-30 已登记的一批（按仓库里的实际调用点手写核实）
        LegSpec("BARS", "twelvedata", Kind.HTTP, note = "美股日 K 的兜底腿（GlobalRepository 直调，不经矩阵）"),
        LegSpec("NEWS", "cls", Kind.HTTP, note = "全市场快讯（财联社电报，secid 为空时挂的第二条腿）"),
        LegSpec("NEWS", "em-article", Kind.HTTP, note = "资讯正文抓取（点开一条资讯时发请求）"),
        LegSpec("NEWS", "cninfo", Kind.HTTP, note = "公告（巨潮，界面入口待接）"),
        LegSpec("NEWS", "kph", Kind.HTTP, note = "开盘啦快讯（实现存在，暂无界面入口）"),
        // 2026-12-22 2.7.0：见闻/金十两条快讯腿（只在 newsFlash() 合并入口跑，不与东财列表竞速）。
        // 登记在这里才会出现在「设置 → 数据源」的腿表里——否则腿在跑、界面看不见。
        LegSpec("NEWS", "wscn", Kind.HTTP, note = "华尔街见闻即时快讯（发现页消息面简报的合并腿）"),
        LegSpec("NEWS", "jin10", Kind.HTTP, note = "金十快讯（发现页消息面简报的合并腿）"),
        // 转债第二条腿在候选表里（em-dc→sina）；集思录 0.2 QPS / perf 硬拒预取，只在转债页显式触发。
        LegSpec("BOND", "jisilu", Kind.HTTP, note = "转债列表的备选源（集思录游客前 30 条，0.2 QPS，只在转债页显式触发）"),
        // 基金三条腿都走自有客户端（故意不经过闸门，见 fund/FundSource.kt 的 KDoc）。
        LegSpec("FUND", "xiaobeiyangji", Kind.HTTP, note = "净值/估值/持仓（小倍养基公开 REST，自有客户端不走闸门；记 FUND 胜负）"),
        LegSpec("FUND", "fund-eastmoney", Kind.HTTP, note = "基金档案/分红页（fundf10.eastmoney.com 静态页；记 FUND 胜负）"),
        LegSpec("FUND", "pingzhong", Kind.HTTP, note = "历史净值（fund.eastmoney.com/pingzhongdata 大 JS；记 FUND 胜负）"),
        // 2026-12-19 Wave2B：补上此前"不在候选表也不在计划外"的 4 条有客户端源
        LegSpec("QUOTES", "baidu", Kind.HTTP, note = "A 股五档备选（BooksQuote 直调，不进 QUOTES 候选）"),
        LegSpec("GLOBAL", "em-f10", Kind.HTTP, note = "东财港美 F10（公司资料/分红；GlobalRepository 直调，不经矩阵）"),
    )

    // ---------------------------------------------------------------- 未接线 / 不可用源（UNWIRED）

    private val UNWIRED_LEGS: List<LegSpec> = listOf(
        LegSpec(
            "BARS", "yfinance", Kind.UNWIRED,
            unwiredReason = "未接线：无客户端代码（本机实测 429，默认关闭）",
            note = "SourceSpec 已登记，但没有任何数据集使用它（NOT_WIRED）",
        ),
        LegSpec(
            "BARS", "tiingo", Kind.UNWIRED,
            unwiredReason = "未接线：无客户端代码",
            note = "SourceSpec 已登记，但没有任何数据集使用它",
        ),
        LegSpec(
            "BARS", "ftshare", Kind.UNWIRED,
            unwiredReason = "未接线：无客户端代码",
            note = "SourceSpec 已登记，但没有任何数据集使用它",
        ),
        LegSpec(
            "SCREEN", "ths-wencai", Kind.UNWIRED,
            unwiredReason = "不可作为源：同花顺问财需 hexin-v（403），无调用点",
            note = "SourceSpec 已登记，但没有任何数据集使用它",
        ),
        LegSpec(
            "RANK", "ths-rank", Kind.UNWIRED,
            unwiredReason = "不可作为稳定源：q.10jqka 401/会话失效，无调用点",
            note = "SourceSpec 已登记，但没有任何数据集使用它",
        ),
        LegSpec(
            "GLOBAL", "szse", Kind.UNWIRED,
            unwiredReason = "内部直调：深交所交易日历（ExchangeCalendar），不经调度器",
            note = "SourceSpec 已登记，但不在任何数据集候选/直调腿里",
        ),
    )

    /** 全部非候选表腿（代码腿 + Key 腿 + 计划外 + 未接线）。 */
    val OVERFLOW: List<LegSpec> = CODE_LEGS + KEY_LEGS + OFFPLAN_LEGS + UNWIRED_LEGS

    /** 还没接线的源（`SourceAdmin.SourceInfo.notWired` 由它生成；`szse` 是内部直调不算）。 */
    val NOT_WIRED: Set<String> = UNWIRED_LEGS.filter { it.source != "szse" }.map { it.source }.toSet()

    /** 未接线源列表（含原因），给腿表/审计用。 */
    val UNWIRED: List<LegSpec> = UNWIRED_LEGS

    private fun matchesMarket(m: LegSpec, market: MarketMode): Boolean {
        if (m.markets.isEmpty()) return true
        val tag = market.tag.lowercase()
        return m.markets.any { it.equals(tag, ignoreCase = true) || it.equals(market.name, ignoreCase = true) }
    }

    /** 页面 `BundlePart` 的数据集名 → `DayPolicy.Dataset`（INDICES 与 QUOTES 同一批报价腿与桶）。 */
    private fun canonicalDataset(name: String): String = when (name.uppercase()) {
        "INDICES" -> "QUOTES"
        else -> name.uppercase()
    }

    private fun datasetOfName(name: String): DayPolicy.Dataset? =
        DayPolicy.Dataset.entries.firstOrNull { it.name == canonicalDataset(name) }

    /** 该数据集在该市场的候选顺序（唯一来源仍是 `DayPolicy`）。 */
    fun candidatesFor(dataset: String, market: MarketMode): List<String> {
        val ds = datasetOfName(dataset) ?: return emptyList()
        return runCatching { DayPolicy.candidatesFor(ds, market) }.getOrDefault(emptyList())
    }

    /**
     * 不属于候选表轮转、但要在该数据集腿表里展示的腿（按 [OVERFLOW] 声明顺序）。
     * 已进入候选表的源不重复展示。
     */
    fun overflowLegs(dataset: String, market: MarketMode): List<LegSpec> {
        val gate = candidatesFor(dataset, market).toSet()
        val ds = canonicalDataset(dataset)
        return OVERFLOW.filter { it.dataset == ds && matchesMarket(it, market) && it.source !in gate }
    }

    /** 候选表腿的元数据（如果它也在注册表里；没有就返回 null → 按普通闸门腿展示）。 */
    fun metaOf(dataset: String, source: String): LegSpec? =
        OVERFLOW.firstOrNull { it.dataset == dataset && it.source == source }

    /** 某个数据集某市场的代码腿（仅 CODE）。 */
    fun codeLegs(dataset: String, market: MarketMode): List<LegSpec> =
        overflowLegs(dataset, market).filter { it.kind == Kind.CODE }

    /** 某个数据集某市场的 Key 腿。 */
    fun keyLegs(dataset: String, market: MarketMode): List<LegSpec> =
        overflowLegs(dataset, market).filter { it.kind == Kind.KEY }

    /** 某个数据集某市场的计划外 HTTP 腿。 */
    fun offPlanLegs(dataset: String, market: MarketMode): List<LegSpec> =
        overflowLegs(dataset, market).filter { it.kind == Kind.HTTP }

    /**
     * 该市场腿表里出现的全部源 id（候选 + 注册表腿）。
     * 注意：候选按数据集取，因此同一源在不同数据集下都算"出现过"。
     */
    fun legSources(market: MarketMode): Set<String> {
        val out = LinkedHashSet<String>()
        for (ds in DayPolicy.Dataset.entries) {
            out.addAll(candidatesFor(ds.name, market))
            out.addAll(overflowLegs(ds.name, market).map { it.source })
        }
        return out
    }

    /** 该市场应出现在腿表里的全部 `SourceSpec` id（按 spec.markets 过滤；基金三条只用于展示也计入）。 */
    fun expectedSources(market: MarketMode): Set<String> {
        val extraDisplayOnly = listOf("xiaobeiyangji", "pingzhong", "fund-eastmoney")
        val all = (SourceRegistry.ALL.map { it.id } + extraDisplayOnly).distinct()
        return all.filter { id ->
            val spec = SourceRegistry.byId(id) ?: return@filter true
            val mk = spec.markets
            mk.isEmpty() || mk.any { it.equals(market.tag, true) || it.equals(market.name, true) }
        }.toSet()
    }

    /**
     * 覆盖缺口：该市场已登记的 `SourceSpec` 里，没有出现在腿表（既不是腿也没有 UNWIRED 原因）的源。
     * 空列表 = 每个 spec 都有归属。
     */
    fun coverageGaps(market: MarketMode): List<String> {
        val have = legSources(market)
        return expectedSources(market).filter { it !in have }.sorted()
    }

    /** 全市场覆盖缺口（并集）：为空表示所有已登记 spec 至少在某个市场腿表里有归属。 */
    fun coverageGapsAllMarkets(): List<String> {
        val have = LinkedHashSet<String>()
        for (m in MarketMode.entries) have.addAll(legSources(m))
        return (SourceRegistry.ALL.map { it.id } + listOf("xiaobeiyangji", "pingzhong", "fund-eastmoney"))
            .distinct().filter { it !in have }.sorted()
    }
}
