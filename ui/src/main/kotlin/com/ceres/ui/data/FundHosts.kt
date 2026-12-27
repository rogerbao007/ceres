package com.ceres.ui.data

import com.ceres.data.fund.FundRepository

/**
 * 基金仓库的宿主挂钩（与 `LocalDbHosts` / `ExternalLinks` 同一套路数）。
 *
 * 为什么不在 `AppState` 里 new：`data` 层要一个"磁盘目录"，而 `ui` 拿不到 `Context.filesDir`
 * （`:preview` 在桌面上跑，没有 Android Context）。所以由 app 侧在 `MainActivity.onCreate`
 * 里注入一次；预览器不注入，[current] 会退回**无缓存**实例（只打内存/网络），
 * 这样截图不会因为"上次跑留下的缓存"而显示旧数据。
 */
object FundHosts {

    @Volatile
    private var repo: FundRepository? = null

    fun install(r: FundRepository) {
        repo = r
    }

    fun current(): FundRepository = repo ?: FundRepository(null).also { repo = it }

    /** 仅供探针/预览判断是否已接真缓存。 */
    val hasDiskCache: Boolean get() = repo != null
}
