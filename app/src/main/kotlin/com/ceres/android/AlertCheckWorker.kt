package com.ceres.android

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.ceres.data.MarketMode
import com.ceres.data.SwitchableRepository
import com.ceres.data.clock.MarketClock
import com.ceres.data.getOrNull
import com.ceres.ui.AlertStorage
import com.ceres.ui.data.AlertCheck
import com.ceres.ui.data.AlertNotify
import com.ceres.ui.theme.DisplayPrefs
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 后台预警检查（每 15 分钟一次，系统下限）。
 *
 * 诚实边界（写进 UI 文案，不许吹成"实时后台监控"）：
 * - **周期下限 15 分钟**是 WorkManager / 系统 Doze 的硬限制，盘中敏捷的到价提醒只能在前台
 *   （前台是每次行情轮询都判，秒级）。
 * - 不加 `SCHEDULE_EXACT_ALARM`、不申请唤醒锁、不做前台服务：这些都是重权限，
 *   而且"每 15 分钟精确跳一次"本身就不是本功能需要的能力。
 * - 只在**联网**时跑（`NetworkType.CONNECTED`），失败交给 WorkManager 默认指数退避。
 *
 * 判定与前台共用 [AlertCheck.runOnce]（内部就是 `AlertEngine`），所以两条路径的规则不会分叉；
 * 去重靠写回 `alerts.v2` 的 `firedAtMs`，一条预警一生只响一次。
 *
 * 时段闸门按**每条预警自己所属市场**判（[AlertCheck.runOnceByMarket]）：美股在北京 21:30–04:00
 * 交易，期货夜盘 21:00–02:30，用一套 A 股时段表会让这些时段的预警永远不判 ——
 * 而那正是"关掉 App 也想收到提醒"最需要覆盖的时间。港美日历我们确实没有（`WEEKDAY_FALLBACK`），
 * 这属于已知边界，由界面文案如实说明，不在代码里假装知道。
 */
class AlertCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val alerts = AlertStorage.load()
        if (alerts.isEmpty()) return Result.success()

        val nowMs = System.currentTimeMillis()
        val secids = AlertCheck.secidsToWatch(alerts, nowMs)
        if (secids.isEmpty()) return Result.success()

        val app = applicationContext as? CeresApp
        val refresh = if (app != null && secids.any { MarketMode.of(it) == MarketMode.CN }) {
            withContext(Dispatchers.IO) { app.restoreSecurityStatus() }
            app.requestSecurityStatus()
        } else null
        val repo = SwitchableRepository(modeProvider = { MarketMode.fromKey(DisplayPrefs.marketMode) })
        val quotes = repo.quotes(secids).getOrNull() ?: return Result.retry()
        if (refresh != null) withTimeoutOrNull(3_000L) { refresh.join() }

        // 刷新期间可能跨日、规则被编辑或前台已触发；只对最新规则及本次取到的行情判定。
        val outcome = AlertCheck.runOnceByMarket(AlertStorage.load(), quotes, System.currentTimeMillis(), ::clockMarketOf)
        if (outcome.changed) {
            AlertStorage.save(outcome.alerts)
            outcome.firings.forEach { f -> AlertNotify.notifyHit(f.alert, f) }
        }
        return Result.success()
    }

    companion object {
        const val NAME = "alert-check-periodic"

        /** 系统允许的最短周期（15 分钟）。改小无效，别写别的数字骗自己。 */
        private const val PERIOD_MINUTES = 15L


        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<AlertCheckWorker>(PERIOD_MINUTES, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
            }
        }
    }
}

/** 在 `CeresApp.onCreate` 里调：后台预警检查的排期入口。 */
fun installAlertWorker(context: Context) {
    AlertCheckWorker.schedule(context)
}

/**
 * secid → 该用哪个市场的时段表。
 *
 * **直接委托 `MarketMode.of`（数据层唯一的路由表），不另写一份 `when`。**
 * 要锁的不变式是「判时段用的市场 == 取行情用的腿」：`SwitchableRepository.quotes` 就是按
 * `MarketMode.of(secid)` 分组取数的，所以时段表跟着它走，永远不会出现"用美股的腿取价、
 * 用 A 股的时段判"这种自相矛盾。
 *
 * 已知与界面小标的一处差异（不是 bug，是没人用的市场号）：`ui/.../component/Common.kt` 的
 * `marketTag` 把 `28.*` 标成「期」，而 `MarketMode.of` 只认 `113`/`8`，`28` 落到 CN。
 * 全仓没有任何 `28.*` 的 secid（2026-11-28 grep 0 处），所以这里跟随取数腿（CN）才是对的。
 */
internal fun clockMarketOf(secid: String): MarketClock.ClockMarket =
    when (MarketMode.of(secid)) {
        MarketMode.HK -> MarketClock.ClockMarket.HK
        MarketMode.US -> MarketClock.ClockMarket.US
        MarketMode.FUT -> MarketClock.ClockMarket.FUT
        MarketMode.CN -> MarketClock.ClockMarket.CN
    }
