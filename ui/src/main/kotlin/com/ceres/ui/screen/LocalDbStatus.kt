package com.ceres.ui.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import com.ceres.data.status.SecurityStatusStore
import com.ceres.ui.data.LocalDbHost
import com.ceres.ui.data.LocalDbSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** 仅在页面可见时读本地索引。自动维护由宿主启动，可能在页面打开之后才开始。 */
@Composable
internal fun ObserveLocalDb(host: LocalDbHost, tick: Int = 0) {
    val revision = SecurityStatusStore.revision.collectAsState().value
    LaunchedEffect(host, tick, host.session.busy, revision) {
        while (true) {
            withContext(Dispatchers.IO) { host.refreshStats() }
            delay(if (host.session.busy) 2_000L else 10_000L)
        }
    }
}

internal val LocalDbSession.statusText: String
    get() = when {
        clearing -> "正在清空"
        cancelRequested -> "取消中 · 等待收尾"
        running -> progress?.takeIf { it.total > 0 }?.let { "手动处理 ${it.percent}%" } ?: "正在准备建库"
        stats.maintaining -> "自动维护中"
        !autoEnabled -> "自动维护已暂停"
        startError != null -> "手动建库异常"
        stats.built -> "自动维护已启用"
        else -> "待核对"
    }

/** 目标日覆盖是代码表交集，不拿在库数或处理数充当已达标数。 */
internal fun LocalDbSession.coverageText(inventoryLabel: String = "在库"): String = buildString {
    val s = stats
    val total = s.universe
    val covered = s.current
    if (provenance != "真机数据") append("$provenance · ")
    if (s.built) {
        append("$inventoryLabel ${s.codes} 只 · ${formatBytes(s.bytes)}\n库内最新日线 ${s.lastDay ?: "—"}")
    } else {
        append(s.reason ?: "暂无日线")
    }
    if (s.built && s.reason != null) append("\n${s.reason}")
    append("\n目标日 ${s.targetDay ?: "—"} · ")
    if (total != null && total > 0 && covered != null && covered in 0..total && s.targetDay != null) {
        append("覆盖 $covered/$total 只")
        val exempt = s.exempt?.takeIf { it in 0..(total - covered) }
        append("\n未覆盖 ${total - covered} 只 · 豁免 ${exempt ?: "待核对"}")
        if (exempt != null) append(" · 待补 ${total - covered - exempt}")
        // 回补历史失败的票也可能已有目标日，不把失败数再从缺口扣一遍。
        append("\n检查：失败 ${s.failed ?: "—"} · 状态未知 ${s.unknown ?: "—"}")
    } else {
        append("覆盖及缺口待核对")
    }
    s.maintenanceNote?.takeIf { it.isNotBlank() }?.let { append("\n维护：$it") }
    autoError?.let { append("\n操作未执行：$it") }
}
