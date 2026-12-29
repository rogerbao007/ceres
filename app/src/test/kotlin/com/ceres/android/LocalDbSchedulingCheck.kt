package com.ceres.android

import com.ceres.data.localdb.MaintenanceOutcome
import java.time.ZoneId
import java.time.ZonedDateTime

/** 无 JUnit/设备依赖：用 app debug 与 test 类目录运行本类 main。只验证调度决策，不模拟系统实际唤醒。 */
object LocalDbSchedulingCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        val cases = listOf(MaintenanceOutcome.DONE, MaintenanceOutcome.MORE, MaintenanceOutcome.RETRY, null)
        for (changed in listOf(false, true)) {
            check(cases.all { sliceAction(it, active = false, targetChanged = changed) == SliceAction.FINISH })
            val actions = cases.map { sliceAction(it, active = true, targetChanged = changed) }
            check(actions == listOf(
                if (changed) SliceAction.APPEND else SliceAction.FINISH,
                SliceAction.APPEND, SliceAction.BACKOFF, SliceAction.BACKOFF,
            )) { "changed=$changed actions=$actions" }
        }

        val close = ZonedDateTime.of(2026, 12, 31, 15, 10, 0, 0, ZoneId.of("Asia/Shanghai"))
        check(nextLocalDbClose(close.minusSeconds(1)) == close)
        check(nextLocalDbClose(close) == close.plusDays(1))
        check(nextLocalDbClose(close.plusHours(6)) == close.plusDays(1))
        check(nextLocalDbClose(close.plusDays(1).minusHours(4)) == close.plusDays(1))

        val online = UnmeteredRecovery(initiallyOffline = false)
        check(!online.update(true)) // 后台唤起进程的初次回报
        check(!online.update(true))
        check(!online.update(false))
        check(!online.update(false))
        check(online.update(true))
        check(!online.update(true))
        val offline = UnmeteredRecovery(initiallyOffline = true)
        check(offline.update(true)) // 离线冷启没有 onLost 事件
        check(!offline.update(true))
        check((0..3).map(::retrySlice) == listOf(true, true, false, false))
        println("LocalDbSchedulingCheck OK: 16 slice decisions, 4 close boundaries, 8 network transitions, 4 retry decisions")
    }
}
