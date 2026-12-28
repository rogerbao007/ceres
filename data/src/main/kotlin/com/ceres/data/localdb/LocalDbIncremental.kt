package com.ceres.data.localdb

import com.ceres.data.Bar
import com.ceres.data.MarketRepository
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.clock.MarketClock
import com.ceres.data.getOrNull
import kotlinx.coroutines.sync.withLock

/** 只读诊断。报价没有可靠交易日，MarketRepository.bars 是前复权；两者绝不写 raw。 */
object LocalDbIncremental {
    data class Plan(
        val today: String,
        val libLastDay: String,
        val datasets: List<String>,
        val stale: Boolean,
        /** 最落后的一只与目标相差的交易日数（空库/缺票记 99）。 */
        val gapDays: Int = 0,
    ) {
        fun line(): String = "target=$today lib=$libLastDay stale=$stale gap=$gapDays datasets=${datasets.joinToString(",")}"
    }

    data class Stats(
        val requested: Int,
        val built: Int,
        val skipped: Int,
        val packsRewritten: Int,
        val barsAdded: Int,
        val elapsedMs: Long,
    ) {
        fun line(): String = "请求 $requested · 合成 $built · 跳过 $skipped · 重写 $packsRewritten 包 · 新增 $barsAdded 根 · ${elapsedMs}ms"
    }

    fun plan(db: LocalDb): Plan {
        val target = settledDate()
        val day = LocalDbFormat.dayOf(target)
        val entries = db.dailyEntries()
        val state = if (db.dir == null) null else MaintenanceState(db)
        val all = state?.universe()
        val checks = state?.gaps(target)
        val ids = all ?: entries.keys
        val oldest = ids.minOfOrNull { id ->
            val e = entries[id]
            when {
                checks?.failed(id) == true -> -1
                checks?.exempt(id, e) == true -> day
                else -> e?.lastDay?.takeIf { it <= day } ?: -1
            }
        } ?: -1
        // 豁免只影响是否需补抓，不能推进价格水位。
        val last = ids.mapNotNull { entries[it]?.lastDay?.takeIf { d -> d <= day } }
            .maxOrNull()?.let(LocalDbFormat::dateOf).orEmpty()
        val datasets = db.datasetIds().filter { it.matches(Regex("bars-day-[012]-raw")) }
        var gap = if (oldest < 0) 99 else 0
        for (d in day downTo (oldest + 1)) {
            if (gap >= 99) break
            if (MarketClock.isTradeDay(LocalDbFormat.dateOf(d))) gap++
        }
        return Plan(target, last, datasets, all == null || oldest < day, if (all == null && gap == 0) 99 else gap)
    }

    /** 仅保留试算能力供行情源探针；真实写入请使用 LocalDbService.maintain。 */
    suspend fun appendLatestBar(
        db: LocalDb, repo: MarketRepository, today: String = MarketClock.todayKey(), write: Boolean = true,
    ): Result<Stats> {
        if (write) return Result.Err("报价不能确认交易日，请使用原始日线维护")
        val start = System.currentTimeMillis()
        val day = LocalDbFormat.dayOf(today)
        if (day <= 0) return Result.Err("日期不合法")
        val ids = db.dailyEntries().filterValues { it.lastDay < day }.keys
        var built = 0
        for (chunk in ids.chunked(400)) {
            val quotes = repo.quotes(chunk).getOrNull().orEmpty().associateBy { it.secid }
            built += chunk.count { barOf(quotes[it], today) != null }
        }
        return Result.Ok(Stats(ids.size, built, ids.size - built, 0, 0, System.currentTimeMillis() - start))
    }

    fun barOf(q: Quote?, day: String): Bar? {
        val clock = MarketClock.now()
        if (q == null || clock.date != day || !clock.isTradeDay || clock.minutes < 570 || q.amount <= 0) return null
        return Bar(day, q.open, q.price, q.high, q.low, q.volume, q.amount, volumeUnit = q.volumeUnit)
            .takeIf { it.validRawDay(day) }
    }

    /** 同一天有新入库的票时，不能只按矩阵全局水位判断；重算整张横截面。 */
    @Suppress("UNUSED_PARAMETER")
    suspend fun refreshMatrix(db: LocalDb, today: String, codes: Collection<String>? = null): Int =
        db.access.matrix.withLock {
            val actual = readLocalDbStats(db).lastDay ?: return@withLock 0
            DerivedMatrix.buildMatrix(db, actual).getOrNull()?.covered ?: 0
        }
}
