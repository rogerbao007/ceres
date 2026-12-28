package com.ceres.data.status

import com.ceres.data.Quote
import com.ceres.data.clock.MarketClock

/** 仅在确认复牌日调用。不能用客户端当前时间替代缺失的源行情时间。 */
fun isResumedQuote(q: Quote, day: String): Boolean =
    !q.stale && !q.suspended && q.hasPrice && q.price.isFinite() && q.quoteAt > 0L &&
        ((q.volume.isFinite() && q.volume > 0) || (q.amount.isFinite() && q.amount > 0)) &&
        MarketClock.at(q.quoteAt).date == day
