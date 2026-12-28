package com.ceres.data.status

import com.ceres.data.diag.RuntimeLog
import com.ceres.data.tdx.TdxKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate

/** 退市整理仍可有成交；风险警示本身不是交易状态。 */
enum class SecurityKind(val label: String, val blocksTrading: Boolean = false) {
    TRADING("交易中"), PRE_IPO("待上市", true), SUSPENDED("停牌", true), RESUMED("复牌"),
    DELISTING("退市整理"), DELISTED("已退市", true), UNKNOWN("状态待核实"),
}

/** 沪深北完整 secid。生效日闭区间 yyyy-MM-dd；无明确结束日只写至本次已证实的日期。 */
sealed interface SecurityEvidence {
    val secid: String
    val fromDay: String
    val throughDay: String
    val source: String
    val fetchedAtMs: Long
    /** 公告发布日，不以生效日或抓取日代填。 */
    val announcedDay: String?
}

data class SecurityStatus(
    override val secid: String,
    val kind: SecurityKind,
    override val fromDay: String,
    override val throughDay: String,
    override val source: String,
    override val fetchedAtMs: Long = System.currentTimeMillis(),
    override val announcedDay: String? = null,
) : SecurityEvidence {
    val blocksTrading: Boolean get() = kind.blocksTrading
    val label: String get() = kind.label
}

/** 需要独立的明确退市证据，不能从 ST、缺行情或零成交推断。 */
data class DelistingRisk(
    override val secid: String,
    override val fromDay: String,
    override val throughDay: String,
    override val source: String,
    val reason: String,
    override val fetchedAtMs: Long = System.currentTimeMillis(),
    override val announcedDay: String? = null,
) : SecurityEvidence {
    val label: String get() = "退市风险"
}

private fun validDay(day: String): Boolean = day.length == 10 &&
    runCatching { LocalDate.parse(day).year > 0 }.getOrDefault(false)

// 东财的北交所 secid 挂在 0，日线库使用 2；只转换两市不重叠的北交所股票段。
private fun canonical(id: String): String = if (id.length == 8 && id.startsWith("0.") &&
    TdxKind.classify(2, id.substring(2)) == TdxKind.STOCK) "2.${id.substring(2)}" else id

private fun SecurityEvidence.normalized(): SecurityEvidence {
    val id = canonical(secid)
    if (id == secid) return this
    return when (this) {
        is SecurityStatus -> copy(secid = id)
        is DelistingRisk -> copy(secid = id)
    }
}

private fun SecurityEvidence.valid(): Boolean = secid.length == 8 && secid[0] in '0'..'2' &&
    secid[1] == '.' && secid.substring(2).all { it in '0'..'9' } &&
    TdxKind.classify(secid[0] - '0', secid.substring(2)) == TdxKind.STOCK &&
    validDay(fromDay) && validDay(throughDay) && fromDay <= throughDay &&
    announcedDay?.let(::validDay) != false && source.isNotBlank() && source.length <= 2048 &&
    (this !is DelistingRisk || reason.isNotBlank() && reason.length <= 4096)

private fun SecurityEvidence.fresh(now: Long): Boolean =
    fetchedAtMs <= now && fetchedAtMs > now - SecurityStatusStore.TTL_MS

/**
 * 单进程同步写、无锁读。快照不向外暴露可变集合；查价、筛选、重组均不触发 I/O。
 * 证据 TTL 和生效区间须同时满足，过期后回到缺证据，不能把缺证据认作交易正常。
 */
object SecurityStatusStore {
    const val TTL_MS = 24 * 60 * 60 * 1000L
    private val changes = MutableStateFlow(0L)
    val revision: StateFlow<Long> = changes.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var expiry: Job? = null
    private var file: File? = null
    /** 供刷新方在写锁内拒绝来自旧根/清理前的迟到响应。 */
    @Volatile var generation: Long = 0L
        private set
    @Volatile private var snapshot: Map<String, List<SecurityEvidence>> = emptyMap()
    private class Fingerprints(val view: Map<String, List<SecurityEvidence>>, val since: Long, val until: Long) {
        val days = LinkedHashMap<String, String>()
    }
    @Volatile private var fingerprints = Fingerprints(snapshot, 0L, Long.MAX_VALUE)

    /** IO 线程调用。目录为 localdb 根；不同根绝不继承内存证据。 */
    @Synchronized
    fun init(dir: File) {
        val target = File(dir.absoluteFile.normalize(), "security-status/v1.bin")
        if (file == target) return
        val pending = if (file == null) snapshot.values.flatten() else emptyList()
        file = target
        generation++
        val saved = try {
            SecurityStatusFile.read(target)
        } catch (e: Exception) {
            RuntimeLog.warn("security-status", "缓存不可读，等待刷新：${e.message}")
            emptyList()
        }
        publish(saved + pending, persist = pending.isNotEmpty())
    }

    fun merge(rows: Collection<SecurityStatus>) = merge(rows, emptyList())

    /** IO 线程调用；局部成功只补证据，不用缺行撤销其它票或其它日期。 */
    @Synchronized
    fun merge(rows: Collection<SecurityStatus>, risks: Collection<DelistingRisk>) {
        publish(snapshot.values.flatten() + rows + risks, persist = true)
    }

    /** 只清状态缓存，不随日线清库调用。 */
    @Synchronized
    fun clear() {
        generation++
        publish(emptyList(), persist = false)
        file?.let { if (it.exists() && !it.delete()) RuntimeLog.warn("security-status", "状态缓存清理失败") }
    }

    // 写锁内构建。按完整证据去重，抓取时间仅用于保鲜，不以到达顺序裁定跨源冲突。
    private fun publish(rows: List<SecurityEvidence>, persist: Boolean) {
        val now = System.currentTimeMillis()
        val valid = rows.map { it.normalized() }.filter { it.fresh(now) && it.valid() }
        // 持久截断旧区间，而不只是 lookup 时盖住它。否则后到的旧停牌会在复牌证据先过期时复活。
        val reopenings = valid.filterIsInstance<SecurityStatus>()
            .filter { it.kind == SecurityKind.RESUMED || it.kind == SecurityKind.TRADING }
            .groupBy({ it.secid }, { it.fromDay })
        val accepted = valid.map { row ->
            if (row !is SecurityStatus || row.kind != SecurityKind.SUSPENDED && row.kind != SecurityKind.PRE_IPO) {
                return@map row
            }
            val end = reopenings[row.secid]?.filter { it > row.fromDay && it <= row.throughDay }?.minOrNull()
            if (end == null) row else row.copy(throughDay = LocalDate.parse(end).minusDays(1).toString())
        }.sortedByDescending { it.fetchedAtMs }
            .distinctBy {
                when (it) {
                    is SecurityStatus -> it.copy(fetchedAtMs = 0L)
                    is DelistingRisk -> it.copy(fetchedAtMs = 0L)
                }
            }
        val next = accepted.groupBy { it.secid }
        if (snapshot != next) {
            snapshot = next
            fingerprints = Fingerprints(next, now, accepted.lastOrNull()?.let { it.fetchedAtMs + TTL_MS } ?: Long.MAX_VALUE)
            expiry?.cancel()
            expiry = accepted.lastOrNull()?.let { oldest ->
                scope.launch {
                    val expires = oldest.fetchedAtMs + TTL_MS
                    while (System.currentTimeMillis() < expires) {
                        delay((expires - System.currentTimeMillis()).coerceAtLeast(1L))
                    }
                    synchronized(SecurityStatusStore) {
                        if (snapshot === next) publish(next.values.flatten(), persist = false)
                    }
                }
            }
            changes.value++
        }
        if (persist) file?.let { target ->
            try {
                SecurityStatusFile.write(target, accepted)
            } catch (e: Exception) {
                RuntimeLog.warn("security-status", "仅内存可用，落盘失败：${e.message}")
            }
        }
    }

    fun lookup(secid: String, day: String): SecurityStatus? {
        val rows = snapshot[canonical(secid)] ?: return null
        if (!validDay(day)) return null
        return resolve(rows, day, System.currentTimeMillis())
    }

    fun lookupRisk(secid: String, day: String): DelistingRisk? {
        val rows = snapshot[canonical(secid)] ?: return null
        if (!validDay(day)) return null
        val now = System.currentTimeMillis()
        return rows.filterIsInstance<DelistingRisk>()
            .filter { it.fresh(now) && day in it.fromDay..it.throughDay }
            .maxWithOrNull(compareBy({ it.fromDay }, { it.announcedDay }, { it.fetchedAtMs }, { it.source }))
    }

    /** 量化缓存键：跨进程稳定，不让一次扫描跨越两个快照。调用方另带日期。 */
    fun fingerprint(day: String): String {
        val view = snapshot
        val now = System.currentTimeMillis()
        val cache = fingerprints.takeIf { it.view === view && now >= it.since && now < it.until }
        if (cache != null) synchronized(cache) { cache.days[day]?.let { return it } }
        if (!validDay(day)) return "invalid"
        val digest = MessageDigest.getInstance("SHA-256")
        for (id in view.keys.sorted()) {
            val row = resolve(view.getValue(id), day, now) ?: continue
            val start = if (row.kind == SecurityKind.RESUMED) row.fromDay else ""
            digest.update("$id:${row.kind.name}:$start;".toByteArray())
        }
        val result = java.math.BigInteger(1, digest.digest()).toString(16)
        if (cache != null) synchronized(cache) {
            cache.days[day] = result
            if (cache.days.size > 4) cache.days.remove(cache.days.keys.first())
        }
        return result
    }

    private fun resolve(rows: List<SecurityEvidence>, day: String, now: Long): SecurityStatus? {
        val active = rows.filterIsInstance<SecurityStatus>().filter { it.fresh(now) && day in it.fromDay..it.throughDay }
        val candidates = active.filterNot { it.kind == SecurityKind.DELISTING }.ifEmpty { active }
        val start = candidates.maxOfOrNull { it.fromDay } ?: return null
        val sameStart = candidates.filter { it.fromDay == start }
        val latest = if (sameStart.all { it.announcedDay != null }) {
            val announcement = sameStart.maxOf { requireNotNull(it.announcedDay) }
            sameStart.filter { it.announcedDay == announcement }
        } else sameStart
        val best = latest.maxWith(compareBy({ it.kind == SecurityKind.RESUMED }, { it.fetchedAtMs }, { it.source }))
        if (latest.any { it.kind != best.kind } &&
            !latest.all { it.kind == SecurityKind.RESUMED || it.kind == SecurityKind.TRADING }) {
            return SecurityStatus(best.secid, SecurityKind.UNKNOWN, day, day,
                latest.map { it.source }.distinct().sorted().joinToString(" / "), latest.minOf { it.fetchedAtMs })
        }
        return best
    }
}
