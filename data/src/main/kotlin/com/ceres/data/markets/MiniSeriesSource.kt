package com.ceres.data.markets

import com.ceres.data.Bar
import com.ceres.data.MiniSeries
import com.ceres.data.Result
import com.ceres.data.TrendPoint
import com.ceres.data.clock.MarketClock
import com.ceres.data.diag.RuntimeLog

/**
 * 列表小走势线（sparkline）的四档降级链 —— **从 UI 搬到数据层**的那部分逻辑。
 *
 * ## 为什么要有这一档"降级"而不是一个接口
 *
 * 同一张卡片要同时服务 A 股、期货、转债、港股、美股指数，它们的"分时"能力完全不同：
 *
 * | 标的 | 分时 | 60 分钟 K | 日 K | 备注 |
 * |---|---|---|---|---|
 * | A 股/ETF/转债 | 有 | 有 | 有 | 正常路径 |
 * | 国内期货 `113.*` | 无 | 有 | 有 | 走 TDX/东财分钟线 |
 * | 美股指数 `105.INX/IXIC/DJI` | 无 | 无 | 新浪日线 | 腾讯只有 1 根 |
 * | 港股/美股个股 | 有 | 部分 | 有 | 腾讯 minute/新浪 |
 *
 * 所以这条链的顺序是"信息量优先"：先要当天的 240 点分时，其次 60 分钟 K（32 点），
 * 最后日 K（32 点）。**不做并行竞速**：四档是"分档降级"不是"同档多源"，同时打出去
 * 只会把同一个源打限流，还让 sparkline 的第一帧抖动。
 *
 * ## 陈旧不等于失败
 *
 * 已退市的转债、停牌股、周末打开 APP，末根 K 线本来就在几十天前。这时数据是**真的**，
 * 只是旧的：返回 `Ok(stale=true, at=末根日期)`，让 UI 自己标「旧」。只有四档全空才 `Err`。
 * （这条与 lead 的"随时都能返回一个正确的值"一致：能画就别给弹窗。）
 */
object MiniSeriesSource {

    /** 超过这么多自然日视为陈旧（与 `BondSecids.isStale` 的默认值对齐，免得两处口径打架）。 */
    const val STALE_DAYS = 30

    /** 档位名，写进 [MiniSeries.source]，排障时一眼看出走的是哪一腿。 */
    private const val SRC_TRENDS = "trends"
    private const val SRC_BARS60 = "bars60"
    private const val SRC_BARS_DAY = "barsDay"
    private const val SRC_INDEX_DAY = "indexDay"

    /**
     * 依次尝试四档，返回第一条非空序列。
     *
     * 参数全部是"取数函数"而不是仓库实例：这样它不依赖 `HybridRepository` 的腿编排
     * （那层归 perf），也能被探针单独测。
     */
    suspend fun pick(
        secid: String,
        trends: suspend (String) -> Result<List<TrendPoint>>,
        bars: suspend (String, Int, Int) -> Result<List<Bar>>,
        indexDay: suspend (String, Int) -> Result<List<Bar>>,
    ): Result<MiniSeries> {
        val notes = ArrayList<String>(4)

        // ① 分时（点数最多，最能反映"今天怎么走的"）
        when (val r = safe { trends(secid) }) {
            null -> notes.add("trends threw")
            is Result.Ok -> {
                val pts = r.value
                if (pts.size >= 2) {
                    val last = pts.last().time
                    return Result.Ok(
                        MiniSeries(
                            points = pts,
                            stale = isStale(last),
                            at = dayOf(last),
                            source = SRC_TRENDS,
                        )
                    )
                }
                notes.add("trends=${pts.size}点")
            }
            is Result.Err -> notes.add("trends: ${r.message.take(60)}")
        }

        // ② 60 分钟 K（32 根，覆盖约 4 个交易日）
        when (val r = safe { bars(secid, 60, 32) }) {
            null -> notes.add("bars60 threw")
            is Result.Ok -> {
                val pts = toPoints(r.value)
                if (pts.size >= 2) return Result.Ok(series(pts, SRC_BARS60, r.value))
                notes.add("bars60=${pts.size}点")
            }
            is Result.Err -> notes.add("bars60: ${r.message.take(60)}")
        }

        // ③ 日 K（32 根，覆盖约一个半月）
        when (val r = safe { bars(secid, 101, 32) }) {
            null -> notes.add("barsDay threw")
            is Result.Ok -> {
                val pts = toPoints(r.value)
                if (pts.size >= 2) return Result.Ok(series(pts, SRC_BARS_DAY, r.value))
                notes.add("barsDay=${pts.size}点")
            }
            is Result.Err -> notes.add("barsDay: ${r.message.take(60)}")
        }

        // ④ 美股指数专线（`105.INX/IXIC/DJI` 与 `100.SPX/NDX/DJIA`；腾讯只回 1 根）
        if (com.ceres.data.sina.UsIndexSource.supports(secid)) {
            when (val r = safe { indexDay(secid, 32) }) {
                null -> notes.add("indexDay threw")
                is Result.Ok -> {
                    val pts = toPoints(r.value)
                    if (pts.size >= 2) return Result.Ok(series(pts, SRC_INDEX_DAY, r.value))
                    notes.add("indexDay=${pts.size}点")
                }
                is Result.Err -> notes.add("indexDay: ${r.message.take(60)}")
            }
        }

        val known = notes.filter { it.contains("threw") }.size == notes.size
        val msg = if (known) {
            "小走势线暂不可用（四档全失败，可能是网络）：" + notes.joinToString("; ")
        } else {
            "小走势线暂不可用（四档都没有足够点数）：" + notes.joinToString("; ")
        }
        if (RuntimeLog.enabled) RuntimeLog.warn("miniSeries", "$secid $msg")
        return Result.Err(msg)
    }

    /** 单档包装：吞掉非取消异常并记一行日志（`CancellationException` 必须原样抛）。 */
    private suspend fun <T> safe(block: suspend () -> Result<T>): Result<T>? = try {
        block()
    } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
    } catch (t: Throwable) {
        if (RuntimeLog.enabled) RuntimeLog.warn("miniSeries", "取数抛出：${t.javaClass.simpleName}")
        null
    }

    private fun series(pts: List<TrendPoint>, source: String, bars: List<Bar>): MiniSeries {
        val last = bars.lastOrNull()?.date.orEmpty()
        return MiniSeries(points = pts, stale = isStale(last), at = last, source = source)
    }

    private fun toPoints(bars: List<Bar>): List<TrendPoint> = bars
        .filter { it.close > 0.0 }
        .map { TrendPoint(time = it.date, price = it.close, avg = 0.0, volume = it.volume) }

    /** `2026-11-20` / `2026-11-20 09:30` / `09:31` → 只留日期部分（当天分时也算"今天的"）。 */
    private fun dayOf(raw: String): String {
        val s = raw.trim()
        if (s.length >= 10 && s[4] == '-') return s.substring(0, 10)
        // "11-20 09:30"（多日分时的省略年份写法）：早先落到"算今天"，
        // 于是休市日拉到的历史段 stale=false、`at` 也写成今天（R4 D-13）。补当前年份。
        // 局限：跨年（12 月的点在 1 月看）会算成"未来" —— 用"比今天晚半年以上就退一年"兜住。
        if (s.length >= 8 && s[2] == '-' && s[5] == ' ') {
            val today = MarketClock.todayKey()
            val guess = today.take(4) + "-" + s.substring(0, 5)
            return runCatching {
                val d = java.time.LocalDate.parse(guess)
                val t = java.time.LocalDate.parse(today)
                if (java.time.temporal.ChronoUnit.DAYS.between(d, t) < -180) {
                    (today.take(4).toInt() - 1).toString() + "-" + s.substring(0, 5)
                } else guess
            }.getOrDefault(guess)
        }
        if (s.length == 8 && s.all { it.isDigit() }) return "${s.substring(0, 4)}-${s.substring(4, 6)}-${s.substring(6, 8)}"
        // `MM-dd HH:mm` / `MM-dd`（新浪分钟线与部分腿的时间列就这么写，没有年份）：
        // 以前一律落到"算今天"，于是**休市日**拉到的上一场分时被当成今天（stale=false、at=今天），
        // 界面把"昨天的图"贴上了今天的日期（R4 D-13）。用当前年的年份补全后再比。
        if (s.length >= 5 && s[2] == '-' && s.substring(0, 2).all { it.isDigit() } &&
            s.substring(3, 5).all { it.isDigit() }
        ) {
            val year = MarketClock.todayKey().take(4)
            // 12-31 在 1 月初会被补成"今年"，那是**未来日期**：跨年时用去年更贴近真实。
            val guess = "$year-${s.substring(0, 5)}"
            return if (guess <= MarketClock.todayKey()) guess else "${(year.toIntOrNull() ?: 0) - 1}-${s.substring(0, 5)}"
        }
        // "09:31" 这种只有时分：只有**确实**是时分才按今天算，别再兜住别的形状
        if (s.length >= 5 && s[2] == ':') return MarketClock.todayKey()
        return MarketClock.todayKey()
    }

    private fun isStale(rawAt: String): Boolean {
        val day = dayOf(rawAt)
        return runCatching {
            val a = java.time.LocalDate.parse(day)
            val b = java.time.LocalDate.parse(MarketClock.todayKey())
            java.time.temporal.ChronoUnit.DAYS.between(a, b) > STALE_DAYS
        }.getOrDefault(false)
    }
}
