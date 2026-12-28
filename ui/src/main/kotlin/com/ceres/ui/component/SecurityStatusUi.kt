package com.ceres.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import com.ceres.data.Quote
import com.ceres.data.clock.MarketClock
import com.ceres.data.status.DelistingRisk
import com.ceres.data.status.SecurityKind
import com.ceres.data.status.SecurityStatus
import com.ceres.data.status.SecurityStatusStore
import com.ceres.data.status.isResumedQuote
import com.ceres.data.tdx.TdxKind
import com.ceres.ui.data.QuoteBook
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** 只投影到屏幕。参考价不写回 Quote，也不产生涨跌、成交、预警或排序输入。 */
internal data class SecurityDisplay(
    val day: String,
    val status: SecurityStatus?,
    val risk: DelistingRisk?,
) {
    fun referenceOnly(q: Quote?): Boolean = status?.blocksTrading == true || q == null ||
        !q.hasPrice || !q.price.isFinite() || q.suspended || q.stale ||
        (status?.kind == SecurityKind.RESUMED && !isResumedQuote(q, day))

    fun summary(q: Quote?): String = listOfNotNull(
        when (status?.kind) {
            null -> if (referenceOnly(q)) "交易状态未知" else null
            SecurityKind.UNKNOWN -> "交易状态未知"
            else -> status.label
        },
        risk?.label,
    ).joinToString(" · ")

    fun referencePrice(secid: String, q: Quote?): Double? {
        if (status?.kind == SecurityKind.PRE_IPO) return null
        return q?.price?.takeIf { it.isFinite() && it > 0 }
            ?: q?.prevClose?.takeIf { it.isFinite() && it > 0 }
            ?: QuoteBook.lastPrice(secid)
    }

    fun evidence(): String = buildString {
        fun line(id: String, label: String, from: String, through: String, announced: String?, source: String, at: Long) {
            if (isNotEmpty()) append('\n')
            append("$id · $label · 生效 $from")
            if (through != from) append(" 至 $through")
            if (announced != null) append(" · 公告 $announced")
            append("\n$source · 获取 ${MarketClock.dashOf(at)} ${MarketClock.hhmmssOf(at)}")
        }
        status?.let { line(it.secid, it.label, it.fromDay, it.throughDay, it.announcedDay, it.source, it.fetchedAtMs) }
        risk?.let { line(it.secid, it.label, it.fromDay, it.throughDay, it.announcedDay, it.source, it.fetchedAtMs); append(" · ${it.reason}") }
    }
}

internal fun securityDisplay(secid: String, day: String): SecurityDisplay = SecurityDisplay(
    day, SecurityStatusStore.lookup(secid, day), SecurityStatusStore.lookupRisk(secid, day),
)

/** 只读内存。证据到达、过期、北京时间跨日均重查，不等报价变化，也不在组合中请求网络。 */
@Composable
internal fun observeSecurity(secid: String, quote: Quote?): SecurityDisplay? {
    if (secid.length != 8 || secid[1] != '.' || secid[0] !in '0'..'2') return null
    val code = secid.substring(2)
    val market = if (secid[0] == '0' && TdxKind.classify(2, code) == TdxKind.STOCK) 2 else secid[0] - '0'
    if (TdxKind.classify(market, code) != TdxKind.STOCK) return null
    val display = key(secid) {
        val initial = remember { securityDisplay(secid, MarketClock.todayKey()) }
        produceState(initial) {
            SecurityStatusStore.revision.collectLatest {
                while (true) {
                    val now = System.currentTimeMillis()
                    val snapshot = securityDisplay(secid, MarketClock.dashOf(now))
                    value = snapshot
                    val midnightIn = 86_400_000L - (now + 8 * 3_600_000L) % 86_400_000L
                    // Store 在 TTL 到期时也会推进 revision；这里只负责日期变化。
                    delay(midnightIn)
                }
            }
        }.value
    }
    if (quote != null && quote.secid == secid && !display.referenceOnly(quote)) {
        SideEffect { QuoteBook.notePrice(quote) }
    }
    return display
}
