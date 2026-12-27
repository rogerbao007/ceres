package com.ceres.data.tdx


internal fun dayKey(raw: String, fallbackYear: Int): String {
    val s = raw.trim()
    if (s.isEmpty()) return ""
    // "yyyy-MM-dd[ HH:mm]"：年在前，最可靠的一种
    if (s.length >= 10 && s[4] == '-' && s[7] == '-') {
        val y = s.substring(0, 4)
        val m = s.substring(5, 7)
        val d = s.substring(8, 10)
        return if (y.all { it.isDigit() } && m.all { it.isDigit() } && d.all { it.isDigit() }) "$y-$m-$d" else ""
    }
    // "MM-dd[ HH:mm]"：只有月日，补 fallbackYear
    if (s.length >= 5 && s[2] == '-' && s[0].isDigit() && s[1].isDigit() && s[3].isDigit() && s[4].isDigit()) {
        return "%04d-%s".format(fallbackYear, s.substring(0, 5))
    }
    // "yyyyMMdd"
    if (s.length >= 8 && s.take(8).all { it.isDigit() }) {
        return "${s.substring(0, 4)}-${s.substring(4, 6)}-${s.substring(6, 8)}"
    }
    return ""
}

/**
 * 历史分时段的日期标签（B-05，2026-12-23）。
 *
 * [mmDash] 是 `ymdDash(date)` = `"MM-dd"`（没有年），[ymd] 是 `previousTradingDate()` 给的
 * `yyyyMMdd`。年份**必须**从 [ymd] 取（`ymd / 10000`）——以前把 `"MM-dd"` 前 4 个字符当年来解析
 * （`"12-1".toIntOrNull()` = null → fallbackYear=0），得到 `"0000-12-17"`：
 * 既让与今段的 `day == todayDay` 去重永不命中（休市日同一交易日拼两遍），又给
 * `TrendPoint.day` 写了假日期。抽成函数是为了让探针能直接断言。
 */
internal fun historyDayKey(mmDash: String, ymd: Int): String = dayKey(mmDash, ymd / 10000)
