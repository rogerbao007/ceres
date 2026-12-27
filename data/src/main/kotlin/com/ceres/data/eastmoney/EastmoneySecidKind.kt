package com.ceres.data.eastmoney

/**
 * 是不是指数 secid（`1.000001` 上证指数、`0.399001` 深证成指、`1.000300` 沪深300…）。
 *
 * 为什么单独写一个：腾讯 A 股行的 67/68 段对**指数**给的是"指数自己的区间"（实测
 * `sh000001` = 4258.86，不是个股 52 周高），按 lead 口径指数与期货一律留 0 —— 指数要
 * 区间请用 `StockDetail.high252d`（我们按 K 线自己算的那个）。
 *
 * 2026-12-09 从 `EastmoneyEndpoints.kt` 拆出；可见性 private → internal（`Tencent.kt` 里 52 周高低要用它判指数）。
 */
internal fun isIndexSecid(secid: String): Boolean =
    com.ceres.data.Markets.kindOf(secid) == com.ceres.data.SecurityKind.INDEX