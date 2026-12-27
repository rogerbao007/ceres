package com.ceres.ui.screen

/**
 * 「现在是不是交易时段」的唯一入口（给文案用，别各页自己读时钟）。
 *
 * 为什么需要它（UI 审计 UI-B-113 / B-115）：转债抬头写「N 只在交易」、量化抬头写「实时筛选」，
 * 两处文案都**不跟时钟走** —— 凌晨 01:05 实拍仍在自称"在交易 / 实时"。而它们的判据其实是
 * `price > 0`（有没有报价）与"最后一笔快照"，与"现在有没有成交"是两件事。
 *
 * 纪律：`sessionOpenNow()` 只回答"开没开"，具体词交 [tradeWord]（纯函数，探针直接断言）。
 * 读不到时钟时**一律当非交易时段**：宁可少说"实时"，也不要在闭市后冒充实时。
 */
internal fun sessionOpenNow(): Boolean =
    runCatching { com.ceres.data.clock.MarketClock.sessionState().isOpen }.getOrDefault(false)

/** 交易时段用语（纯函数）。 */
fun tradeWord(isOpen: Boolean): String = if (isOpen) "在交易" else "非交易时段"
