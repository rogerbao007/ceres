package com.ceres.data.parts

import com.ceres.data.perf.DayPolicy

/**
 * 一个"页内分区"的声明与状态——对标上游的分区渲染。
 *
 * 上游（`app/(root)/stocks/[symbol]/page.tsx`）把页面拆成若干 async 分区，
 * 每个分区自己取数、自己出骨架，**拿不到就 `return null`**（整块消失）；
 * 从不会出现"有这块、但是空的、而且说不清为什么空"。
 *
 * 我们换来换去的形态是同一件事：`detail()` 一次并行取七段，失败的全降级成 `emptyList()`。
 * 于是 UI 只能写「暂无资讯」——**那只对"确实没有"成立**。有了这张表，UI 能写：
 *
 * - [PartState.Ok]     有数据
 * - [PartState.Empty]  取到了，确实没有（"该票今天没有资讯"）
 * - [PartState.Failed] 取不到（原因来自数据层）
 *
 * 规则（R0.4）：**分区不行动画、不挤占位、不许共用空态文案**；要显示就直接显示，要不显示就整块不画。
 */
data class PartSpec(
    /** 稳定 id，`StockDetail.problems` 的键就用它。 */
    val id: String,
    /** 人话名字，用于"<名字>暂时取不到：<原因>"。 */
    val label: String,
    /**
     * `true` = 缺了这页就没意义（如行情），UI 必须显式报错；
     * `false` = 可缺（资讯/逐笔/公司资料），缺了就整块不出现。
     */
    val required: Boolean = false,
    /** 关联的数据集（决定新鲜度档位与轮询）；没有就 `null`。 */
    val dataset: DayPolicy.Dataset? = null,
    /** 确实为空时的文案（不是失败）。 */
    val emptyText: String = "暂无数据",
)

/** 一个分区此刻的状态。 */
sealed interface PartState {
    data object Loading : PartState
    data object Ok : PartState
    data object Empty : PartState
    data class Failed(val reason: String) : PartState

    /** 一句话说明"为什么不显示"，`Ok` 时为 null。 */
    fun note(spec: PartSpec): String? = when (this) {
        is Failed -> "${spec.label}暂时取不到：$reason"
        is Empty -> spec.emptyText
        else -> null
    }
}

/**
 * 常用分区的声明（全站唯一一份，避免每个页面各写一句文案）。
 *
 * 加一个新分区：在这里加一行 → 在数据层的 `problems` 里能填出原因 → 页面用 [stateOf] 取状态。
 */
object Parts {
    val QUOTE = PartSpec("quote", "行情", required = true, dataset = DayPolicy.Dataset.QUOTES)
    val TRENDS = PartSpec("trends", "分时", dataset = DayPolicy.Dataset.TRENDS, emptyText = "该标的今天没有分时")
    val BARS = PartSpec("bars", "K 线", dataset = DayPolicy.Dataset.BARS, emptyText = "该标的暂无 K 线数据")
    val BOOK = PartSpec("book", "五档盘口", emptyText = "该标的没有五档盘口")
    val NEWS = PartSpec("news", "资讯", dataset = DayPolicy.Dataset.NEWS, emptyText = "近期没有相关资讯")
    // 文案纪律（2026-11-25）：空态只能说"没拿到"，不能说"没有"。
    // 「该标的今天没有逐笔成交」是**关于市场的事实断言**，而数据层其实分不清
    // "今天真没成交"与"源的逐笔缓存收了/只给一页且为空"。
    val TRADES = PartSpec("trades", "逐笔", emptyText = "暂无逐笔明细（这次没有取到）")
    val DIVIDEND = PartSpec("dividend", "分红", emptyText = "该标的不分红（或从未现金分红）")

    val all: List<PartSpec> = listOf(QUOTE, TRENDS, BARS, BOOK, NEWS, TRADES, DIVIDEND)
}

/**
 * 从数据层的 `problems` 表推出分区状态。
 *
 * @param hasData 这一块当前有没有内容（由页面传 `list.isNotEmpty()` / `!= null`）
 * @param known 数据层是否"确实查过"（如 `dividendKnown`）；`false` 且没数据时按 [PartState.Failed] 处理，
 *   因为"没查到"和"确实没有"在业务上不是一回事。
 */
fun stateOf(
    spec: PartSpec,
    hasData: Boolean,
    problems: Map<String, String>,
    known: Boolean = true,
): PartState {
    if (hasData) return PartState.Ok
    val why = problems[spec.id]
    if (!why.isNullOrBlank()) return PartState.Failed(why)
    if (!known) return PartState.Failed("数据源没有给出这一项")
    return PartState.Empty
}
