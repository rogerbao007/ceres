package com.ceres.data.hithink

import com.ceres.data.eastmoney.EastmoneyRepository
import com.ceres.data.tdx.TdxCodeStore
import java.io.File


internal object HithinkNames {

    /** `secid → 名称`。null = 还没读过代码表；空 map = 读过但没有（别每次都重读）。 */
    @Volatile
    private var table: Map<String, String>? = null

    /** 读到的时间，用于"代码表一天最多变几次"的判断。 */
    @Volatile
    private var loadedAt: Long = 0L

    /** 代码表超过这个时间就重读一次（新股/更名一天最多几次）。 */
    private const val TTL_MS = 12 * 60 * 60 * 1000L

    /** 测试用：强制下次重读。 */
    fun invalidate() {
        table = null
        loadedAt = 0L
    }

    /** 已建表条数（探针用）。 */
    fun size(): Int = table?.size ?: 0

    /** 是否已建表（探针用；false 表示这台机器从没连过 TDX）。 */
    fun ready(): Boolean = table != null

    /** 按 secid 取名；查不到返回 null（**不许兜底成代码**）。 */
    fun lookup(secid: String): String? {
        ensure()
        val t = table ?: return null
        return t[secid]
    }

    private fun ensure() {
        val t = table
        if (t != null && System.currentTimeMillis() - loadedAt < TTL_MS) return
        synchronized(this) {
            val again = table
            if (again != null && System.currentTimeMillis() - loadedAt < TTL_MS) return
            val dir = EastmoneyRepository.defaultCacheDir()?.let { File(it, "tdx-codes") }
            if (dir == null || !dir.isDirectory) {
                table = emptyMap()
                loadedAt = System.currentTimeMillis()
                return
            }
            val store = TdxCodeStore(dir)
            val acc = HashMap<String, String>(56_000)
            for (market in intArrayOf(0, 1, 2)) {
                val snap = runCatching { store.load(market) }.getOrNull() ?: continue
                for (c in snap.codes) {
                    if (c.name.isEmpty()) continue
                    val secid = when (market) {
                        1 -> "1.${c.code}"
                        0 -> "0.${c.code}"
                        else -> "bj${c.code}"
                    }
                    acc[secid] = c.name
                }
            }
            table = acc
            loadedAt = System.currentTimeMillis()
        }
    }
}
