package com.ceres.ui.data

import com.ceres.data.Caller
import com.ceres.data.MarketMode
import com.ceres.data.PageGap
import com.ceres.data.PageGapBus


object GapReport {

    /**
     * 上报一次"可数缺口"。返回 true 表示后端真的收到了（`false` = 被节流/没人订阅/数量齐全）。
     *
     * @param part 段名，**必须与 `PageBundle` 字段同名**（`quotes`/`trends`/`bars`/`book`/`capital`/…）
     * @param want 这一屏实际要几只（不是"最多能显示几只"）
     * @param have 手上真有数据的几只
     * @param missing 没拿到的那几只（可与 `have` 只数不等 —— 停牌/退市也算"没拿到"）
     */
    fun counts(
        caller: Caller,
        market: MarketMode,
        part: String,
        want: Int,
        have: Int,
        missing: List<String> = emptyList(),
        why: String = "",
    ): Boolean {
        // 齐全就别喊；`want == 0` 是"这一屏本来就不要这段"，更不该喊。
        if (want <= 0 || have >= want) return false
        val gap = PageGap(
            caller = caller,
            market = market,
            part = part,
            secids = missing,
            got = have,
            want = want,
            why = why,
        )
        return PageGapBus.report(gap)
    }

    /**
     * 上报"整段没拿到"（表头/面板级数据：指数、家数、板块、榜单、资讯首页）。
     *
     * 与 [counts] 的区别：这类数据没有"只数"，只有"有/没有"。`have = 0` 时才是缺口；
     * 拿到了（哪怕只有一条）就说明源通了，不报 —— 补取也补不出更多，只会白打网络。
     */
    fun segment(
        caller: Caller,
        market: MarketMode,
        part: String,
        have: Int,
        why: String = "",
    ): Boolean {
        if (have > 0) return false
        return PageGapBus.report(
            PageGap(caller = caller, market = market, part = part, secids = emptyList(), got = 0, want = 1, why = why),
        )
    }

    /** 诊断一行（设置页"反向通道"卡直接显示）。 */
    fun stats(): String = PageGapBus.stats()
}
