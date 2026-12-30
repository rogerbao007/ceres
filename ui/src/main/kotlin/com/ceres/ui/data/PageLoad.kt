package com.ceres.ui.data

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.ceres.data.MarketMode
import com.ceres.data.MarketRepository
import com.ceres.data.PageBundle
import com.ceres.data.PageRequest
import com.ceres.data.Result
import com.ceres.data.Urgency
import com.ceres.ui.component.rememberData



/** 页面级取数的结果。 */
data class PageFetch(
    /** 整包结果；null 表示"没拿到，请走逐项调用"。 */
    val bundle: PageBundle? = null,
    /** 是不是回落到逐项调用了（页面可以据此在调试行里标注）。 */
    val fellBack: Boolean = true,
    /** 为什么回落（`problems["*"]` 或 Err 原文），成功时为 null。 */
    val reason: String? = null,
) {
    val ok: Boolean get() = bundle != null
}

/**
 * 试一次页面级取数。
 *
 * 判定为"没拿到"的三种情况：
 * - 整体 Err；
 * - `problems["*"]` 存在（数据源明说没实现页面级入口）；
 * - 整包为空（`PageBundle.isEmpty`）—— 空包等于什么都没给，回落比显示空白强。
 */
suspend fun loadPage(repo: MarketRepository, req: PageRequest): PageFetch =
    when (val r = repo.pageBundle(req)) {
        is Result.Ok -> classifyPageBundle(r.value)
        is Result.Err -> PageFetch(bundle = null, fellBack = true, reason = r.message)
    }


fun classifyPageBundle(b: PageBundle): PageFetch {
    val star = b.problems["*"]
    return when {
        star != null -> PageFetch(bundle = null, fellBack = true, reason = star)
        b.isEmpty -> PageFetch(bundle = null, fellBack = true, reason = "页面级取数没有返回内容")
        else -> PageFetch(bundle = b, fellBack = false, reason = null)
    }
}

/**
 * 页面里用：随 [refreshSeconds] 轮询页面级取数。
 *
 * 只用 `rememberData`（它吃 `Result<T>`、自带市场时段与轮询），不依赖任何 screen 包里的私有脚手架，
 * 保证 ui/data 这一层不反向依赖界面代码。
 */
@Composable
fun rememberPageFetch(
    repo: MarketRepository,
    caller: com.ceres.data.Caller,
    market: MarketMode,
    secids: List<String> = emptyList(),
    reason: String,
    refreshSeconds: Int,
    refreshTick: Int = 0,
    retainKey: String? = null,
): PageFetch {
    val key = "page:${caller.name}:${market.name}:${secids.joinToString(",")}:$reason:$refreshTick"
    return rememberData(
        key = key,
        initial = PageFetch(),
        refreshSeconds = refreshSeconds,
        market = market.clockMarketOrDefault(),
        retainKey = retainKey,
    ) {
        Result.Ok(
            loadPage(
                repo,
                PageRequest(
                    caller = caller,
                    market = market,
                    secids = secids,
                    urgency = Urgency.INTERACTIVE,
                    reason = reason,
                ),
            ),
        )
    }
}

private fun MarketMode.clockMarketOrDefault(): com.ceres.data.clock.MarketClock.ClockMarket =
    when (this) {
        MarketMode.HK -> com.ceres.data.clock.MarketClock.ClockMarket.HK
        MarketMode.US -> com.ceres.data.clock.MarketClock.ClockMarket.US
        MarketMode.FUT -> com.ceres.data.clock.MarketClock.ClockMarket.FUT
        else -> com.ceres.data.clock.MarketClock.ClockMarket.CN
    }
