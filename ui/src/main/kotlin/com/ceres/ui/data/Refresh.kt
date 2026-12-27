package com.ceres.ui.data

import com.ceres.data.Caller
import com.ceres.data.MarketMode
import com.ceres.data.MarketRepository
import com.ceres.data.PageRequest
import com.ceres.data.Urgency
import com.ceres.ui.theme.DisplayPrefs


suspend fun forceRefreshPage(
    repo: MarketRepository,
    caller: Caller,
    market: MarketMode = MarketMode.fromKey(DisplayPrefs.marketMode),
    secids: List<String> = emptyList(),
    reason: String = "手动刷新",
): Boolean = runCatching {
    repo.refreshPage(
        PageRequest(
            caller = caller,
            market = market,
            secids = secids,
            urgency = Urgency.INTERACTIVE,
            reason = reason,
        ),
    )
}.fold(
    onSuccess = { it is com.ceres.data.Result.Ok },
    onFailure = { e ->
        // 不许静默：失败原因进诊断日志，设置页「诊断」里能查到这一次刷新为什么没生效。
        com.ceres.data.diag.RuntimeLog.warn(
            "refresh",
            "$reason 失败（${caller.name.lowercase()}）：${e.message ?: e::class.simpleName}",
        )
        false
    },
)
