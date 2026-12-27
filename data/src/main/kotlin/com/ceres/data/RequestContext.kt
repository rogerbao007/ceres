package com.ceres.data

import com.ceres.data.gate.LegTier


enum class Caller(val label: String) {
    WATCHLIST("自选"),
    MARKET("行情"),
    STOCK("个股"),
    CHART_FULL("全屏图表"),
    HEATMAP("热力图"),
    BOARD("板块"),
    QUANT("量化"),
    SEARCH("搜索"),
    NEWS("资讯"),
    ALERTS("预警"),
    FUND("基金"),
    BOND("转债"),
    METRICS("指标"),
    ANALYSIS("AI 分析"),
    SETTINGS("设置"),
    PROFILE("我的"),
    STARTUP("启动"),
    ;

    /** 诊断类页面：只许读缓存与统计，**不许发起网络请求**（进设置页不该烧配额）。 */
    val readOnly: Boolean get() = this == SETTINGS || this == PROFILE
}

enum class Urgency {

    INTERACTIVE,


    PREFETCH,

    /** 后台补数据（建库、回补）：最低优先级，只补不读。 */
    BACKGROUND,
    ;

    val logTag: String get() = name.lowercase()
}

/**
 * @param reason 人话，原样进 `RuntimeLog`（`[REQ] caller=stock market=CN urgency=interactive reason=点开 600519`）。
 *               空字符串意味着"调用点没说为什么"——排查时这类请求优先怀疑。
 */
data class PageRequest(
    val caller: Caller,
    val market: MarketMode,
    val secids: List<String> = emptyList(),
    val urgency: Urgency = Urgency.INTERACTIVE,
    val reason: String = "",
)

/**
 * 页面级的一次性结果：能拿到的都在，拿不到的进 [problems]（键=数据集名，值=人话原因）。
 *
 * **部分失败不整体失败**：个股页财报挂了，价格与 K 线照样要给；UI 按 [problems] 把对应块
 * 显示成「—」+ 原因（`ProblemCopy` 的六类文案）。任何字段为 null 都表示"这次没拿到"，
 * 而不是"值是空/0"。
 */
data class PageBundle(
    val caller: Caller,
    val quotes: List<Quote>? = null,

    val missing: List<MissingQuote> = emptyList(),
    val indices: List<Quote>? = null,
    val trends: Map<String, List<TrendPoint>> = emptyMap(),
    val bars: Map<String, List<Bar>> = emptyMap(),
    /**
     * 这批 [bars] 是**哪个周期**取的（`klt`：101=日、102=周、103=月、60/30/15/5=分钟）。
     * `null` = 整包里没有 K 线（与 [bars] 为空同义）。
     *
     * 为什么整包必须自报参数：`fetchPart` 只能按一个固定周期取（现在是 101/240），而 UI 的 K 线
     * 页签会切周K/月K/分钟。以前 UI 无条件优先用整包，切到周K仍显示日K —— 数字没错，**周期在撒谎**。
     * 与 [rankKind]/[boardKind] 同一个做法：自报参数 + UI 只在参数对得上时采用，否则回落逐项调用。
     */
    val barsKlt: Int? = null,
    /** 这批 [bars] 最多取了**多少根**（`limit`）。UI 要得更多时必须回落，不能把短表当全量。 */
    val barsLimit: Int = 0,
    val breadth: Breadth? = null,
    val boards: List<Board>? = null,

    val boardKind: BoardKind? = null,
    /**
     * 港美/期货的**板块代理**（A 股用 [boards]）。两者互斥：
     * [boards] 带成分股与主力净流入，能点进去；代理只有涨跌与来历，点不进去。
     */
    val marketBoards: MarketBoards? = null,
    val rank: List<Quote>? = null,

    val rankKind: RankKind? = null,
    val news: List<NewsItem>? = null,
    val detail: StockDetail? = null,
    val capital: Capital? = null,
    val problems: Map<String, String> = emptyMap(),

    val parts: Map<String, PartMeta> = emptyMap(),
    /**
     * 这一包是否**已经齐全**。
     *
     * 2026-12-23 B-FMT-01 修正：以前 [MarketRepository.pageBundle] 写死 `true`（缺段也报齐全）。
     * 现在 `pageBundle` 按 [problems] 计算：`problems.isEmpty()` 才是 `true`；缺段/未支持/超时
     * 放弃的段都会留在 [problems] 里，因此整包不齐时为 `false`。流式
     * [MarketRepository.pageStream] 的中间帧仍按原有语义发 `false`。
     */
    val complete: Boolean = true,
) {
    val isEmpty: Boolean
        get() = quotes == null && indices == null && trends.isEmpty() && bars.isEmpty() &&
            breadth == null && boards == null && marketBoards == null && rank == null && news == null &&
            detail == null && capital == null

    /**
     * 整包 K 线的**唯一取用入口**：周期与条数都对得上才返回值，否则返回 `null`。
     *
     * 判据写在这里而不是散在每个页面里（与「只在 `rankKind` 对得上时采用 rank」同一条纪律）：
     * - `barsKlt != klt` → 周K 页签拿到日K、分钟页签拿到日K，**一律不许**采用；
     * - `barsLimit < limit` → 整包只取了 240 根，页面要 480 根时拿短表当全量会让"往前翻"凭空到头；
     * - `bars[secid]` 缺失或为空 → `null`（"这只票这次没取到"不是"0 根 K 线"）。
     * 返回 `null` 的调用点必须回落 `repo.bars(secid, klt, limit)`，并保持原有的缓存键。
     */
    fun barsFor(secid: String, klt: Int, limit: Int): List<Bar>? {
        if (barsKlt != klt || barsLimit < limit) return null
        return bars[secid]?.takeIf { it.isNotEmpty() }
    }

    companion object {
        /** 仓库没实现页面级入口时的兜底：明确说"没实现"，UI 好回落到逐项调用。 */
        fun unimplemented(caller: Caller): PageBundle =
            PageBundle(caller, problems = mapOf("*" to "该数据源未实现页面级取数（请逐项调用）"))
    }
}

/**
 * 一个数据集的溯源：[PageBundle.parts] 的值。
 *
 * ## 四条口径（都不是"看起来差不多就行"）
 *
 * 1. [leg] 必须是**真正给你这批数据的那条腿**的 id（`tdx`/`tencent`/`em-push2`…）。
 *    拿不到就空串，**不许**写 `"multi"`/`"unknown"`/数据集名 —— 那等于把"不知道"伪装成"知道"。
 * 2. [fromCache] 为真时 [leg] 是"这条缓存**当初**来自谁"。历史缓存（1.9.48 之前落盘的
 *    `.oc` 文件、老骨架）没有这个字段，此时 [leg] 为空串 —— 我们确实不知道，不猜。
 * 3. [fetchedAt] 是**数据时刻**，不是请求时刻：行情取 `Quote.quoteAt` 的最大值（TDX 协议没有
 *    时间戳，恒 0 —— 0 就是"不知道"，别拿 [servedAt] 回填）；K 线取末根日期对应的收盘时刻；
 *    分时取末点 `HH:mm` + **该市场当日交易日**（取不到当日交易日就 0，绝不用"今天"兜底：
 *    盘前/跨日会把昨天的末点算成今天）。
 * 4. [ms] 是**这一个 part 自己**的墙钟（发起 → 就绪），不是整包耗时摊派。
 *
 * 为什么 `tier` 可空而不是给默认 [LegTier.PRIMARY]：代码腿（tdx 排序榜、hithink 目录）与
 * 历史缓存都没有层信息，给一个默认值等于撒谎；`null` 在 UI 上显示为"未知层"。
 */
data class PartMeta(
    val part: String,
    val leg: String,
    val tier: LegTier?,
    val fromCache: Boolean,
    val fetchedAt: Long,
    val servedAt: Long,
    val ms: Long,
    /**
     * 这一帧是不是**骨架**顶的（磁盘上"上次打开时那一屏"）。
     *
     * 与 [fromCache] 分开的原因：缓存命中意味着"TTL 内同一份数据"，骨架意味着"上一屏的旧值、
     * 后台正在补"；骨架还可能在**条数上不够**（港美日 K 只存了上次要的那几条），
     * UI 拿到 `skeleton=true` 就知道"这一帧别当最终结果用，等下一帧"。
     */
    val skeleton: Boolean = false,
)
