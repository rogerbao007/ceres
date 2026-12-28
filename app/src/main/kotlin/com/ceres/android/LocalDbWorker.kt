package com.ceres.android

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.localdb.LocalDbMaintenance
import com.ceres.data.localdb.MaintenanceOutcome
import com.ceres.data.localdb.settledDate
import com.ceres.data.perf.HeavyJobGate
import com.ceres.ui.theme.DisplayPrefs
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class SliceAction { FINISH, APPEND, BACKOFF }

// 同一片首次执行后最多再试两次。空页持续存在时释放唯一任务，避免长期占住收盘检查。
internal fun retrySlice(attempt: Int) = attempt < 2

internal fun sliceAction(outcome: MaintenanceOutcome?, active: Boolean, targetChanged: Boolean): SliceAction = when {
    !active -> SliceAction.FINISH
    outcome == null || outcome == MaintenanceOutcome.RETRY -> SliceAction.BACKOFF
    outcome == MaintenanceOutcome.MORE || targetChanged -> SliceAction.APPEND
    else -> SliceAction.FINISH
}

internal fun nextLocalDbClose(now: ZonedDateTime): ZonedDateTime {
    val close = now.toLocalDate().atTime(15, 10).atZone(now.zone)
    return if (now.isBefore(close)) close else close.plusDays(1)
}

/** 定时器只负责投递，不直接跑维护。等待排队成功再返回，避免进程退出时丢掉投递。 */
class LocalDbTriggerWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            LocalDbWorker.scheduleClose(applicationContext)?.result?.get()
            LocalDbWorker.enqueue(applicationContext)?.result?.get()
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RuntimeLog.warn("localdb", "后台检查投递失败：${e.message}")
            Result.retry()
        }
    }
}

/** 冷启、定期检查和收盘检查共用同一持久任务；断网/切到计费网络由系统挂起，恢复再续。 */
class LocalDbWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private fun retryOrDefer(): Result {
        if (retrySlice(runAttemptCount)) return Result.retry()
        RuntimeLog.warn("localdb", "本片重试已达上限，保留断点，等待下一次维护触发")
        return Result.failure()
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext
        // 升级前的请求没有代次，按首次停用之前的第 0 代处理。
        val epoch = inputData.getLong(EPOCH, 0L)
        fun active() = !isStopped && LocalDbAndroid.active(app, epoch)
        if (!active()) return@withContext Result.success()
        try {
            // APPEND 提交与父节点 success 不是同一事务。若在两者之间被杀，重跑父节点只交棒，
            // 否则每次重启都会在已有后继之后再排一片。RUN 只允许单链、单个未释放后继。
            val chain = WorkManager.getInstance(app).getWorkInfosForUniqueWork(RUN).get()
            if (chain.any { it.state == WorkInfo.State.BLOCKED }) return@withContext Result.success()
            LocalDbAndroid.prepare(app, epoch)
            if (!active()) return@withContext Result.success()
            val target = settledDate()
            val held = HeavyJobGate.acquire("localdb", maxWaitMs = 0L)
            val outcome = try {
                // 留足收尾时间；只将自己的超时转为重试，系统撤销任务时仍传播取消。
                withTimeoutOrNull(TimeUnit.MINUTES.toMillis(8)) {
                    LocalDbMaintenance.maintainSlice(LocalDbAndroid.root(app), DisplayPrefs.localDbYears) {

                        active()
                    }
                }
            } finally {
                if (held) HeavyJobGate.release("localdb")
            }
            currentCoroutineContext().ensureActive()
            // 15:10 的 KEEP 可能撞上旧目标的在途任务；跨定稿日后由本片补一次交接。
            when (sliceAction(outcome, active(), target != settledDate())) {
                SliceAction.FINISH -> Result.success()
                SliceAction.BACKOFF -> retryOrDefer()
                SliceAction.APPEND -> {
                    append(app, epoch)?.result?.get()
                    currentCoroutineContext().ensureActive()
                    Result.success()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (!active()) return@withContext Result.success()
            RuntimeLog.warn("localdb", "后台维护失败，稍后重试：${e.message}")
            retryOrDefer()
        }
    }

    companion object {
        private const val RUN = "localdb-maintain"
        private const val EPOCH = "localdb-epoch"
        private const val CHECK = "localdb-check"
        private const val CLOSE = "localdb-after-close"
        private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()

        private fun submit(app: Context, epoch: Long, policy: ExistingWorkPolicy) =
            WorkManager.getInstance(app).enqueueUniqueWork(
                RUN, policy,
                OneTimeWorkRequestBuilder<LocalDbWorker>()
                    .setInputData(workDataOf(EPOCH to epoch))
                    .setConstraints(network)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
                    .build(),
            )

        @Synchronized
        internal fun enqueue(app: Context) = if (LocalDbAndroid.enabled(app)) {
            submit(app, LocalDbAndroid.epoch(app), ExistingWorkPolicy.KEEP)
        } else null

        // 只有当前执行者可以追加；外部触发一律 KEEP，不能绕过失败退避或覆盖未完成工作。
        @Synchronized
        private fun append(app: Context, epoch: Long) = if (LocalDbAndroid.active(app, epoch)) {
            submit(app, epoch, ExistingWorkPolicy.APPEND)
        } else null

        internal fun request(app: Context) {
            runCatching { enqueue(app) }.onFailure { RuntimeLog.warn("localdb", "维护投递失败：${it.message}") }
        }

        /** 每次按北京时间重算下一次收盘，避免 24 小时周期把 Doze 延误逐日累加。 */
        @Synchronized
        internal fun scheduleClose(app: Context): androidx.work.Operation? {
            if (!LocalDbAndroid.enabled(app)) return null
            val now = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"))
            val next = nextLocalDbClose(now)
            // 只投递本地持久请求，不需要网络；真正联网的 RUN 在非计费网络恢复后执行。
            return WorkManager.getInstance(app).enqueueUniqueWork(
                "$CLOSE-${next.toLocalDate()}", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<LocalDbTriggerWorker>()
                    .addTag(CLOSE)
                    .setInitialDelay(Duration.between(now, next).toMillis(), TimeUnit.MILLISECONDS)
                    .build(),
            )
        }

        /** KEEP 不重置已有退避和初始延时；系统节电策略可能延后任务。 */
        @Synchronized
        internal fun schedule(app: Context) {
            runCatching {
                val wm = WorkManager.getInstance(app)
                if (!LocalDbAndroid.enabled(app)) {
                    wm.cancelUniqueWork(CHECK)
                    wm.cancelAllWorkByTag(CLOSE)
                    wm.cancelUniqueWork(RUN)
                    return
                }
                wm.enqueueUniquePeriodicWork(
                    CHECK, ExistingPeriodicWorkPolicy.KEEP,
                    PeriodicWorkRequestBuilder<LocalDbTriggerWorker>(6, TimeUnit.HOURS)
                        .setInitialDelay(6, TimeUnit.HOURS)
                        .setConstraints(network)
                        .build(),
                )
                scheduleClose(app)
            }.onFailure { RuntimeLog.warn("localdb", "后台排期失败：${it.message}") }
        }
    }
}
