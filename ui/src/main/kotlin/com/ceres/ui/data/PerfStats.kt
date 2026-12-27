package com.ceres.ui.data

import com.ceres.data.MarketRepository


object PerfStats {

    /** 给设置页的一行：`命中 42（内存 38 · 陈旧 3 · 磁盘 1）· 未命中 7 · 合并 9 · 网络 12 · 命中率 85.7%` */
    fun summary(repo: MarketRepository): String =
        repo.cacheSummaryLine() ?: "缓存计数不可用（当前为演示数据源）"

    /** 详细串：缓存占用 + 命中率 + 网络次数，设置页"缓存"卡片用。 */
    fun detailed(repo: MarketRepository): String =
        repo.cacheDetailLine() ?: "缓存计数不可用（当前为演示数据源）"
}
