package com.ceres.data


enum class BundlePart {
    QUOTES,
    INDICES,
    BREADTH,
    BOARDS,
    RANK,
    TRENDS,
    BARS,
    NEWS,
    DETAIL,
    CAPITAL,
    ;

    // 枚举名本身就是契约名（`BundlePart.CAPITAL.name == "CAPITAL"`），不再单列一个 name 属性：
    // 两份名字迟早会漂（`enum class BundlePart(val name: String)` 还会和 `Enum.name` 打架）。

    /** 需要具体标的才能取（没有 secids 时直接不抓，免得白打一次网络）。 */
    val needsSecid: Boolean get() = this == QUOTES || this == TRENDS || this == BARS ||
        this == NEWS || this == DETAIL || this == CAPITAL
}

object PagePlan {


    fun invalidatedExtra(caller: Caller): List<String> = when (caller) {
        // 板块页画的就是成分股；热力图画的是一屏成分股。两者点刷新都必须让成分股重新取。
        Caller.BOARD, Caller.HEATMAP -> listOf("constituents:")
        else -> emptyList()
    }


    /**
     * 首屏必须（INTERACTIVE）：一次 `pageBundle` 里**必须尝试**的数据集。
     *
     * 注意"必须尝试"≠"必须成功"：抓不到写进 `problems`，页面照样渲染其余部分。
     * 这里的顺序就是并行发起后的展示顺序，也是日志里的顺序（便于两条日志逐字对比）。
     */
    fun required(caller: Caller): List<BundlePart> = when (caller) {
        Caller.WATCHLIST -> listOf(BundlePart.QUOTES, BundlePart.INDICES, BundlePart.BREADTH)
        Caller.MARKET -> listOf(BundlePart.INDICES, BundlePart.BREADTH, BundlePart.BOARDS, BundlePart.RANK)
        // `TRENDS`/`BARS` **刻意不在这里**（2026-12-04 实测）：
        //   · `DETAIL` 那段（`detail(secid)`）已经把 `StockDetail.trends`/`StockDetail.bars` 一起带回来；
        //   · 整包的 `trends`/`bars` 两个字段全库 **0 处 UI 消费**（`grep "bundle?.bars"` 0 命中，
        //     个股页读的是 `detail.bars`/`detail.trends`）。
        // 于是这一屏**同一个数据拉了两遍**：实测整包 `bars=240 根 / trends=240 点`，part BARS 16ms、
        // TRENDS 12ms，全部白付。拿掉后同一屏从 5 个数据集降到 3 个。
        //

        // 走预取队列（不计命中率、不抢交互），与这里的首屏必须项是两件事。
        Caller.STOCK -> listOf(
            BundlePart.QUOTES, BundlePart.DETAIL, BundlePart.CAPITAL,
        )
        Caller.CHART_FULL -> listOf(BundlePart.BARS)
        Caller.HEATMAP -> listOf(BundlePart.BOARDS, BundlePart.QUOTES)
        Caller.BOARD -> listOf(BundlePart.QUOTES)
        Caller.QUANT -> listOf(BundlePart.RANK)
        Caller.SEARCH -> listOf(BundlePart.QUOTES)
        Caller.NEWS -> listOf(BundlePart.NEWS)
        Caller.ALERTS -> listOf(BundlePart.QUOTES)
        Caller.FUND -> listOf(BundlePart.QUOTES)
        Caller.BOND -> listOf(BundlePart.QUOTES)
        Caller.METRICS -> listOf(BundlePart.DETAIL)
        Caller.ANALYSIS -> listOf(BundlePart.QUOTES, BundlePart.BARS, BundlePart.DETAIL)
        Caller.STARTUP -> listOf(BundlePart.QUOTES, BundlePart.INDICES)
        // 诊断页只读：一个数据集都不抓（`readOnly` 的硬约束，这里返回空表是同一件事的两种表达）
        Caller.SETTINGS, Caller.PROFILE -> emptyList()
    }


    fun prefetch(caller: Caller): List<BundlePart> = when (caller) {
        Caller.WATCHLIST -> listOf(BundlePart.TRENDS, BundlePart.NEWS)
        Caller.MARKET -> listOf(BundlePart.TRENDS)

        Caller.STOCK -> listOf(BundlePart.BARS, BundlePart.NEWS)
        Caller.CHART_FULL -> emptyList()
        Caller.HEATMAP -> listOf(BundlePart.QUOTES)
        Caller.BOARD -> emptyList()
        Caller.QUANT -> listOf(BundlePart.BARS)
        Caller.SEARCH -> emptyList()
        Caller.NEWS -> emptyList()
        Caller.ALERTS -> emptyList()
        Caller.FUND, Caller.BOND, Caller.METRICS, Caller.ANALYSIS -> emptyList()
        Caller.STARTUP -> listOf(BundlePart.TRENDS)
        Caller.SETTINGS, Caller.PROFILE -> emptyList()
    }


    fun feasible(parts: List<BundlePart>, secids: List<String>): Pair<List<BundlePart>, String?> {
        // 板块页传进来的是**板块代码**（`90.BK0475` / `BK0475` / `new_jrhy` / `gn_xxx`），
        // 不是个股 secid：拿它们去问 quotes 就是 5/5 全失败（perf 实测板块页首屏 5 条 problems 全红）。
        // 板块页本来只画板块指数与列表，所以这里把 QUOTES 剔掉，而不是为它新增一个数据集
        // （新增 `CONSTITUENTS` 会牵动 DayPolicy 枚举、sources_check R3/R5、腿表张数）。
        if (secids.isNotEmpty()) {
            if (secids.all { isBoardCode(it) }) {
                val keep = parts.filterNot { it == BundlePart.QUOTES }
                if (keep.size != parts.size) {
                    return keep to "板块页传入的是板块代码（不是个股 secid），已跳过 QUOTES"
                }
            }
            return parts to null
        }
        val keep = parts.filterNot { it.needsSecid }
        val dropped = parts.filter { it.needsSecid }
        if (dropped.isEmpty()) return parts to null
        return keep to ("需要具体标的的数据集已跳过（本次没有传入 secid）：" +
            dropped.joinToString(",") { it.name })
    }

    /**
     * 这是不是一个**板块代码**（而不是个股 secid）。
     *
     * 三种写法都在用：东财 `90.BK0475`、裸 `BK0475`、新浪拼音码 `new_jrhy` / `gn_xxx`。
     * 判定只影响"要不要去问个股行情"，不影响任何一个数据集的取数路径。
     */
    fun isBoardCode(secid: String): Boolean {
        val code = secid.substringAfter('.')
        return secid.startsWith("90.") || code.startsWith("BK") ||
            code.startsWith("new_") || code.startsWith("gn_")
    }
}
