package com.ceres.data.local
import com.ceres.data.units.FastDouble

import com.ceres.data.baostock.BaostockClient
import com.ceres.data.baostock.BaostockFactors
import com.ceres.data.perf.Pools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap


object FactorSignal {

    private const val SUB = "factors"

    @Volatile
    private var dir: File? = null

    /** 只在有目录可写时才落盘；探针可以 `bindDir(null)` 走纯内存。 */
    fun bindDir(base: File?) {
        dir = base?.let { File(it, SUB) }
        dir?.mkdirs()
    }

    private class Cached(val entries: List<BaostockFactors.Entry>, val at: Long)

    private val mem = ConcurrentHashMap<String, Cached>()

    /** 正在补水的 secid（防止同一只票被并发补水，baostock 并发只能是 1）。 */
    private val inflight = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var lastFetchAt = 0L

    /** 最近一次补水失败的原因（设置页/探针要能说清"为什么没有因子"）。 */
    @Volatile
    private var lastError: String = ""

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val counter = java.util.concurrent.atomic.AtomicInteger()

    /**
     * 判定信号：除权命中返回 `1.0`（必然超过 `BarsGate.REBASE_TOLERANCE`），否则 `null`。
     *
     * **只读内存/磁盘，绝不发请求、绝不阻塞**。缓存过期也算"没有"——过期数据判 rebase
     * 可能漏掉新除权，但至少不会给出**错的确定结论**（漏判会退回重叠比价，仍在检查）。
     */
    fun signalOrNull(secid: String, localLastDay: String?): Double? {
        val entries = cached(secid) ?: return null
        return BaostockFactors.rebaseSignal(entries, localLastDay)
    }

    /** 后台补水（幂等、失败静默）。命中缓存且未过期时直接返回。 */
    fun prefetchAsync(secid: String) {
        if (cached(secid) != null) return
        if (!inflight.add(secid)) return
        scope.launch {
            try {
                // 全局 1 req/s 且串行：baostock 是免费公共服务，不该被我们并发压。
                synchronized(this@FactorSignal) {
                    val wait = 1_000L - (System.currentTimeMillis() - lastFetchAt)
                    if (wait > 0) Thread.sleep(wait)
                    lastFetchAt = System.currentTimeMillis()
                }
                fetch(secid)
            } catch (t: Throwable) {
                // 静默：因子是"锦上添花"，拿不到就走启发式。但**原因要留住**，
                // 否则设置页只会看到"没有因子"，分不清是"没打开过"还是"baostock 连不上"。
                lastError = (t.javaClass.simpleName + ": " + (t.message ?: "")).take(120)
            } finally {
                inflight.remove(secid)
            }
        }
    }

    /** 探针/设置页：当前缓存状况。 */
    fun stats(): String {
        val fresh = mem.values.count { System.currentTimeMillis() - it.at <= BaostockFactors.CACHE_TTL_MS }
        val files = dir?.listFiles()?.size ?: 0
        val err = lastError
        return "因子缓存 $fresh 只（内存）/ $files 个文件 · 请求 ${counter.get()} 次 · 在飞 ${inflight.size}" +
            if (err.isEmpty()) "" else " · 上次失败 $err"
    }

    fun clear(): Long {
        val freed = dir?.listFiles()?.sumOf { it.length() } ?: 0L
        dir?.listFiles()?.forEach { it.delete() }
        mem.clear()
        return freed
    }

    // ---------------------------------------------------------------- 内部

    private fun fileOf(secid: String): File? = dir?.let { File(it, secid.replace('/', '_') + ".fx") }

    private fun cached(secid: String): List<BaostockFactors.Entry>? {
        val now = System.currentTimeMillis()
        mem[secid]?.let { if (now - it.at <= BaostockFactors.CACHE_TTL_MS) return it.entries }
        val f = fileOf(secid)?.takeIf { it.isFile } ?: return null
        val rows = runCatching { f.readLines() }.getOrNull() ?: return null
        val at = rows.firstOrNull()?.toLongOrNull() ?: return null
        if (now - at > BaostockFactors.CACHE_TTL_MS) return null
        val entries = rows.drop(1).mapNotNull { row ->
            val c = row.split('\t')
            if (c.size < 4) return@mapNotNull null
            BaostockFactors.Entry(
                code = c[0], dividOperateDate = c[1],
                foreFactor = FastDouble.parse(c[2]) ?: 0.0,
                backFactor = FastDouble.parse(c[3]) ?: 0.0,
                factor = FastDouble.parse(c.getOrNull(4)) ?: 0.0,
            )
        }
        mem[secid] = Cached(entries, at)
        return entries
    }

    private fun fetch(secid: String) {
        val code = BaostockFactors.toBaostockCode(secid) ?: return
        counter.incrementAndGet()
        BaostockClient(minIntervalMs = 0).use { client ->
            client.login()
            val reply = client.adjustFactor(code)
            val entries = BaostockFactors.parse(reply)
            val at = System.currentTimeMillis()
            mem[secid] = Cached(entries, at)
            val f = fileOf(secid) ?: return
            runCatching {
                f.parentFile?.mkdirs()
                val tmp = File(f.parentFile, f.name + ".tmp")
                tmp.writeText(
                    buildString {
                        append(at).append('\n')
                        entries.forEach { e ->
                            append(e.code).append('\t').append(e.dividOperateDate).append('\t')
                                .append(e.foreFactor).append('\t').append(e.backFactor).append('\t')
                                .append(e.factor).append('\n')
                        }
                    },
                )
                // tmp + rename：进程被杀不会留下半截因子文件
                if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
            }
        }
    }
}
