package com.ceres.android

import android.content.Context
import com.ceres.ui.data.WatchlistKvStore
import com.ceres.ui.data.WatchlistStorage
import com.ceres.ui.data.WatchlistStore

/**
 * 自选股本地存储（Android 侧注入）。
 *
 * 为什么用 SharedPreferences 而不是 DataStore/Room：自选最多几百条短字符串，
 * 读写都是单键字符串，SharedPreferences 的 `apply()` 异步落盘已经够快，
 * 而且和 [AndroidPrefsStore] 用同一套注入方式，冷启动只需要一次读取、零依赖。
 *
 * 键名 `watchlist.v1` 与 [WatchlistStorage.KEY] 保持一致 —— 将来换存储方式时
 * 迁移脚本只需要认这一个键。
 */
class AndroidWatchlistStore(context: Context) : WatchlistStore, WatchlistKvStore {

    private val prefs = context.applicationContext
        .getSharedPreferences("ceres.watchlist", Context.MODE_PRIVATE)


    override fun load(): List<String> =
        WatchlistStorage.normalize(prefs.getString(KEY, "").orEmpty().split(','))

    override fun save(secids: List<String>) {
        prefs.edit().putString(KEY, secids.joinToString(",")).apply()
    }

    // ---------------------------------------------------------------- WatchlistKvStore
    // 1.5.0 起自选改成"按市场分键 + 二级分类"（`watchlist.cn.v2` 等文本格式），
    // 存储层只当一个通用 KV 用；老键 `watchlist.v1` 仍走上面的 load()/save()，
    // WatchlistStorage 首次读 A 股时会把它迁移成 v2（只迁一次）。

    override fun get(key: String): String? = prefs.getString(key, null)

    override fun put(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    private companion object {
        const val KEY = "watchlist.v1"
    }
}
