package com.ceres.data.local

import com.ceres.data.clock.MarketClock


internal object TrendsKey {
    fun of(secid: String, days: Int, date: String = MarketClock.todayKey()): String =
        "trends:$secid:$days:$date"

    /** 旧格式键（无日期）——只用于"认出并淘汰"，不要拿来读。 */
    fun legacy(secid: String, days: Int): String = "trends:$secid:$days"

    /** 只认三段以上、且末段像日期的键。 */
    fun isDated(key: String): Boolean {
        val body = key.substringAfterLast('/')
        if (!body.startsWith("trends:")) return false
        val p = body.removePrefix("trends:").split(':')
        return p.size >= 3 && p[2].length == 10 && p[2][4] == '-'
    }
}
