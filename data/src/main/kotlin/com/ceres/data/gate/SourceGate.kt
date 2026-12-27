package com.ceres.data.gate


object SourceGate {


    private const val CACHE_MS = 2_000L

    @Volatile
    private var reader: (() -> Set<String>)? = null

    /** 没有 UI 注入时（探针/纯数据测试）用它，语义与设置页一致。 */
    @Volatile
    private var injected: Set<String> = emptySet()

    @Volatile
    private var cache: Set<String> = emptySet()

    @Volatile
    private var cacheAt: Long = 0L

    /**
     * UI 侧注入读取函数（例：`SourceGate.bind { DisplayPrefs.disabledSources.parseCsv() }`）。
     * 传 null 取消注入，退回 [setDisabled] 注入的集合。
     */

    private val tempUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun tempDisable(id: String, ms: Long) {
        if (ms <= 0L) return
        tempUntil[id] = System.currentTimeMillis() + ms
    }

    fun clearTemp() {
        tempUntil.clear()
    }

    /** 临时停用剩余毫秒（0 = 不在临时停用）。腿表用它算出「临时停用 Ns 后恢复」。 */
    fun tempDisableRemainingMs(id: String): Long {
        val until = tempUntil[id] ?: return 0L
        val left = until - System.currentTimeMillis()
        if (left <= 0L) {
            tempUntil.remove(id, until)
            return 0L
        }
        return left
    }


    private val probeTokens = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 最近一次发令牌的时间：错误文案用它区分「已按你的刷新试一次」与「源失败等待冷却」。 */
    private val probeIssuedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()


    private const val PROBE_TTL_MS = 15_000L

    /** 允许某条腿**下一次**请求绕过临时停用（一次性令牌）。返回是否成功发放。 */
    fun allowProbe(specId: String): Boolean {
        if (specId.isBlank()) return false
        val now = System.currentTimeMillis()
        probeTokens[specId] = now + PROBE_TTL_MS
        probeIssuedAt[specId] = now
        return true
    }

    /** 没有令牌时为 false；有则**消耗掉**并返回 true（一次只能放一个请求）。 */
    fun consumeProbe(specId: String): Boolean {
        val exp = probeTokens[specId] ?: return false
        val now = System.currentTimeMillis()
        if (now > exp) {
            probeTokens.remove(specId, exp)
            return false
        }
        return probeTokens.remove(specId, exp)
    }

    fun hasPendingProbe(specId: String): Boolean {
        val exp = probeTokens[specId] ?: return false
        if (System.currentTimeMillis() > exp) {
            probeTokens.remove(specId, exp)
            return false
        }
        return true
    }


    fun probeIssuedRecently(specId: String, withinMs: Long = 30_000L): Boolean {
        val at = probeIssuedAt[specId] ?: return false
        val age = System.currentTimeMillis() - at
        return age in 0..withinMs
    }

    /** 清掉探测令牌与发放记录（探针复位用；不清 tempDisable —— 那是另一件事）。 */
    fun clearProbes() {
        probeTokens.clear()
        probeIssuedAt.clear()
    }


    fun disabledNow(): Set<String> {
        val now = System.currentTimeMillis()
        val temp = tempUntil.entries.filter { it.value > now }.map { it.key }.toSet()
        return if (temp.isEmpty()) disabled() else disabled() + temp
    }

    fun bind(read: (() -> Set<String>)?) {
        reader = read
        invalidate()
    }

    /** 立即把一批 id 标为停用（设置页保存时顺手调一次，不必等 2 秒缓存过期）。 */
    fun setDisabled(ids: Set<String>) {
        injected = ids.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        invalidate()
    }


    fun disabled(): Set<String> {
        val now = System.currentTimeMillis()
        val cached = cache
        if (now - cacheAt < CACHE_MS) return cached
        val fromUi = runCatching { reader?.invoke() }.getOrNull() ?: injected
        val set = fromUi.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        cache = set
        cacheAt = now
        return set
    }


    fun isDisabled(id: String): Boolean = disabled().contains(id) || tempDisableRemainingMs(id) > 0L

    /** CSV → 集合（`"yfinance, tushare"` → `{yfinance, tushare}`），空串/null 给空集合。 */
    fun parseCsv(csv: String?): Set<String> =
        csv?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()

    fun invalidate() {
        cacheAt = 0L
    }

    /** 探针用：把注入与缓存都清空（等于"什么都没停用"）。 */
    fun reset() {
        reader = null
        injected = emptySet()
        clearProbes()
        invalidate()
    }
}
