package com.ceres.data

import java.util.concurrent.atomic.AtomicLong


data class PageGap(
    val caller: Caller,
    val market: MarketMode,
    /**
     * 缺的是哪一段，**必须与 [PageBundle] 的字段名同名**
     * （`quotes`/`trends`/`bars`/`book`/`detail`/`capital`/`news`/`trades`/`indices`/`breadth`/`rank`）。
     *
     * 为什么强制同名：数据层补取时要用它去 `DataPulse.bumpScopedMany`，而脉冲的 `dataset` 是
     * `SourceMatrix.Api.name`（`QUOTES`/`TRENDS`/…）。两套名字之间由本文件末尾的
     * [datasetOfPart] 做唯一翻译；写成别的名字（`"K线"`/`"kline"`）会让翻译落空、
     * 补取静默不发生 —— 这类错误从前在 `PageRequest` 的 `Caller` 上也发生过。
     */
    val part: String,
    /** 缺的具体是哪几只；空表 = **整段缺**（不是"缺了 0 只"）。 */
    val secids: List<String> = emptyList(),
    /** 界面手上已经拿到了几只（用于区分"整段空"与"缺一部分"）。 */
    val got: Int = 0,
    /** 界面想要几只。 */
    val want: Int = 0,

    val why: String = "",
    val at: Long = System.currentTimeMillis(),
) {
    /** 整段缺 = 一只都没拿到。 */
    val wholeSegment: Boolean get() = secids.isEmpty() && got <= 0

    /** 一句话摘要（日志/诊断用）。 */
    fun summary(): String = buildString {
        append(caller.label).append('/').append(market.tag).append(' ').append(part)
        append(if (wholeSegment) " 整段缺" else " 缺 ${secids.size} 只")
        if (want > 0) append("（$got/$want）")
        if (why.isNotBlank()) append(" · ").append(why)
    }
}

/**
 * 缺口的观察者与投递队列。**它自己不发起任何请求**（见类型 KDoc 第 2 条纪律）。
 *
 * 用法（UI 侧，渲染后调用一次即可，不必在每帧都判断能不能补）：
 * ```
 * PageGapBus.report(PageGap(Caller.STOCK, MarketMode.CN, part = "trends", secids = missing, got = have, want = need))
 * ```
 * 数据层侧：`HybridRepository` 在 `init` 里订阅 [listener]，收到后做定向补取。
 */
object PageGapBus {

    /** 每次缺口上报的累计条数（诊断面板展示"通道被用起来了没有"）。 */
    private val reported = AtomicLong(0)

    /** 因为节流被吞掉的条数。它与 [reported] 的比值说明"界面在反复喊同一件事"。 */
    private val throttled = AtomicLong(0)

    /** 被投递的条数（有订阅者时）。0 表示**根本没接线** —— 这正是 2026-12-02 之前的现状。 */
    private val delivered = AtomicLong(0)

    /** 节流窗口：同一 `(caller, market, part)` 在窗口内只投递一次。探针可以调小到 0。 */
    @Volatile
    var minGapMs: Long = 5_000L

    private val lastByKey = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 最近一次缺口（诊断面板显示"现在这一屏在喊什么"）。 */
    @Volatile
    var last: PageGap? = null
        private set

    /**
     * 订阅者。**只允许一个**（现在是 `HybridRepository`）：多个订阅者会让同一件事被补取多次。
     * 设成 `null` 表示"没人接"，此时 [report] 仍计数但不投递。
     */
    @Volatile
    var listener: ((PageGap) -> Unit)? = null

    /** 上报一个缺口。返回是否真的投递出去了（false = 被节流或没人订阅）。 */
    fun report(gap: PageGap): Boolean {
        reported.incrementAndGet()
        last = gap
        val key = gap.caller.name + '|' + gap.market.tag + '|' + gap.part
        val gapMs = minGapMs
        if (gapMs > 0) {
            // **只在真的投递出去时才更新时间戳**（探针 PageGapProbe B 组抓到过反例：
            // 老写法每报一次都刷新，于是界面每帧都报同一件事时时间戳被一路推迟，
            // 通道**永远不会再投递**——正是"持续上报把通道饿死"）。
            val prev = lastByKey[key]
            if (prev != null && gap.at - prev < gapMs) {
                throttled.incrementAndGet()
                return false
            }
        }
        val l = listener ?: return false
        if (gapMs > 0) lastByKey[key] = gap.at
        delivered.incrementAndGet()
        runCatching { l(gap) }
        return true
    }

    /** 诊断一行（进"导出诊断日志"）。 */
    fun stats(): String =
        "缺口上报 $reported 次 · 投递 $delivered · 节流 $throttled · " +
            (if (listener == null) "无订阅者（通道未接线）" else "已接线")

    fun counters(): Triple<Long, Long, Long> = Triple(reported.get(), delivered.get(), throttled.get())

    /** 探针用：清空计数与节流表（不影响 [listener]）。 */
    fun resetForProbe() {
        reported.set(0)
        delivered.set(0)
        throttled.set(0)
        lastByKey.clear()
    }

    /**
     * 段名（= `PageBundle` 字段名）→ 数据集名（= `SourceMatrix.Api.name`）。
     *
     * 这是**唯一**的翻译表。返回 null 表示"这段不由腿提供"（例如 `detail` 是多段拼出来的、
     * `problems` 根本不是数据段），调用方应当**不补取**而不是猜一个数据集。
     */
    fun datasetOfPart(part: String): String? = when (part) {
        "quotes" -> "QUOTES"
        "trends" -> "TRENDS"
        "bars" -> "BARS"
        "book" -> "BOOK"
        "trades" -> "TRADES"
        "capital" -> "CAPITAL"
        "rank" -> "RANK"
        "boards", "marketBoards" -> "BOARDS"
        "news" -> "NEWS"
        "breadth" -> "BREADTH"
        "indices" -> "INDICES"
        "detail" -> "DETAIL"
        // 连板天梯 / 龙虎榜：在 `PageBundle` 里没有独立字段（它们只在涨停页用），
        // 但**归 RANK 这个数据集**（同一套腿与缓存）。刻意不叫 `"rank"`：
        // 补取要按段走真实方法，`"rank"` 会去补榜单列表 —— 那就补错了东西。
        "ladder", "dragon" -> "RANK"
        else -> null
    }

    /** [datasetOfPart] 的反向：数据集 → 段名（诊断面板展示用）。 */
    fun partsOfDataset(dataset: String): List<String> = when (dataset) {
        "QUOTES" -> listOf("quotes")
        "TRENDS" -> listOf("trends")
        "BARS" -> listOf("bars")
        "BOOK" -> listOf("book")
        "TRADES" -> listOf("trades")
        "CAPITAL" -> listOf("capital")
        "RANK" -> listOf("rank", "ladder", "dragon")
        "BOARDS" -> listOf("boards", "marketBoards")
        "NEWS" -> listOf("news")
        "BREADTH" -> listOf("breadth")
        "INDICES" -> listOf("indices")
        "DETAIL" -> listOf("detail")
        else -> emptyList()
    }
}
