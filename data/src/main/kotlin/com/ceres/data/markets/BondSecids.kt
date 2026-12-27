package com.ceres.data.markets


object BondSecids {

    /** 沪市转债前缀：110/111（老券与专项债）/113（主板转债）/118（科创板转债）。 */
    private val SH_BOND_PREFIX = Regex("^(110|111|113|118)\\d{3}$")

    /** 深市转债前缀：123（创业板转债）/127/128（主板转债）。 */
    private val SZ_BOND_PREFIX = Regex("^(123|127|128)\\d{3}$")

    fun isBond(secidOrCode: String): Boolean {
        val code = secidOrCode.substringAfter('.', secidOrCode)
        return SH_BOND_PREFIX.matches(code) || SZ_BOND_PREFIX.matches(code)
    }


    fun normalize(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return s
        if (s.contains('.')) return s
        // 港股：5 位纯数字（00700 / 09988 / 01810）
        if (s.length == 5 && s.all { it.isDigit() }) return "116." + s
        val code = s.lowercase().removePrefix("sh").removePrefix("sz").removePrefix("bj")
        return when {
            SH_BOND_PREFIX.matches(code) || SZ_BOND_PREFIX.matches(code) ->
                if (SH_BOND_PREFIX.matches(code)) "1.$code" else "0.$code"
            // 北交所必须在"9 开头当沪市"之前判：`920002` 是北交所，不是沪市 B 股。
            isBeijing(code) -> "bj$code"
            code.startsWith("6") || code.startsWith("9") -> "1.$code"
            else -> "0.$code"
        }
    }

    /** 北交所：43/83/87/88/92 段（实测 `q=bj920002` → 万达轴承，`sz920002` 查不到）。 */
    fun isBeijing(code: String): Boolean =
        code.length == 6 && (code.startsWith("43") || code.startsWith("83") ||
            code.startsWith("87") || code.startsWith("88") || code.startsWith("92"))

    /** 腾讯符号：沪 `sh113050`、深 `sz123291`（转债与股票同一套前缀）。 */
    fun tencentCode(secidOrCode: String): String {
        val secid = normalize(secidOrCode)
        if (secid.startsWith("116.")) return "hk" + secid.substringAfter('.')
        if (secid.startsWith("105.") || secid.startsWith("106.") || secid.startsWith("107.")) {
            return "us" + secid.substringAfter('.').uppercase()
        }
        val code = secid.substringAfter('.')
        if (secid.startsWith("bj") || isBeijing(code)) return "bj$code"
        return if (secid.startsWith("1.")) "sh$code" else "sz$code"
    }

    /** 新浪符号：与腾讯同构，仅港股指数与美股前缀不同（此处只处理个股/转债）。 */
    fun sinaCode(secidOrCode: String): String = tencentCode(secidOrCode)


    fun isStale(lastDate: String?, maxAgeDays: Int = 120, today: String? = null): Boolean {
        if (lastDate.isNullOrBlank()) return true
        val todayKey = today ?: com.ceres.data.clock.MarketClock.todayKey()
        val days = runCatching {
            val a = lastDate.replace("-", "").take(8).toInt()
            val b = todayKey.replace("-", "").take(8).toInt()
            val da = java.time.LocalDate.of(a / 10000, a / 100 % 100, a % 100)
            val db = java.time.LocalDate.of(b / 10000, b / 100 % 100, b % 100)
            java.time.temporal.ChronoUnit.DAYS.between(da, db).toInt()
        }.getOrElse { Int.MAX_VALUE }
        return days > maxAgeDays
    }
}
