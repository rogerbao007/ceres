package com.ceres.data.localdb

import com.ceres.data.Bar
import com.ceres.data.VolumeUnit
import com.ceres.data.clock.MarketClock
import com.ceres.data.status.SecurityKind
import com.ceres.data.status.SecurityStatus
import com.ceres.data.status.SecurityStatusStore
import com.ceres.data.tdx.TdxKind
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex

/** Android 只提供目录、种子导入事务和调度，不自行组装行情客户端。 */
object LocalDbMaintenance {
    suspend fun installSeed(root: File, block: () -> Unit) = sharedLocalDbService(root).installSeed(block)
    suspend fun maintain(root: File, years: Int, enabled: () -> Boolean = { true }): Boolean =
        sharedLocalDbService(root).maintainIf(years, enabled)
    suspend fun maintainSlice(root: File, years: Int, enabled: () -> Boolean = { true }): MaintenanceOutcome =
        sharedLocalDbService(root).maintainSlice(years, enabled)
}

enum class MaintenanceOutcome { DONE, MORE, RETRY }

fun sharedLocalDbService(root: File): LocalDbService = LocalDbService.fromContextFilesDir(root)

/** 长事务之间互斥；读单条只在 pack/index 提交时等待，不等待网络。 */
internal class DbAccess {
    val writer = Mutex()
    val matrix = Mutex()
    var generation = 0L
}

private val locks = ConcurrentHashMap<File, DbAccess>()
internal fun dbAccess(root: File?): DbAccess = if (root == null) DbAccess() else
    locks.getOrPut(root.absoluteFile.normalize()) { DbAccess() }

internal fun Bar.rawShape(target: String): Boolean = date.length == 10 && date <= target &&
    LocalDbFormat.dayOf(date) > 0 && low > 0 && high.isFinite() && open in low..high && close in low..high &&
    volumeUnit == VolumeUnit.HANDS && volume in 0.0..Int.MAX_VALUE.toDouble() &&
    amount.isFinite() && amount >= 0.0

internal fun Bar.validRawDay(target: String) = volume >= 1.0 && rawShape(target)

/** 只解释已成功取页后的尾缺口；无历史时只有待上市能解释整个空库。 */
internal fun gapEvidence(id: String, target: String, lastDay: Int?): SecurityStatus? {
    val end = LocalDbFormat.dayOf(target)
    if (end <= 0 || !MarketClock.isTradeDay(target)) return null
    val status = SecurityStatusStore.lookup(id, target)?.takeIf { it.blocksTrading } ?: return null
    if (lastDay == null) return status.takeIf { it.kind == SecurityKind.PRE_IPO }
    if (lastDay !in 1 until end || status.kind == SecurityKind.PRE_IPO ||
        !MarketClock.isTradeDay(LocalDbFormat.dateOf(lastDay))) return null
    for (day in (end - 1) downTo (lastDay + 1)) {
        val date = LocalDbFormat.dateOf(day)
        if (!MarketClock.isTradeDay(date)) continue
        val row = SecurityStatusStore.lookup(id, date) ?: return null
        if (!row.blocksTrading || row.kind == SecurityKind.PRE_IPO) return null
    }
    return status
}

/** 只记响应性质和当时的索引指纹，不固化可能过期或被复牌公告修正的豁免。 */
internal class GapChecks(private val target: String, private val records: MutableMap<String, String>) {
    fun record(id: String, entry: LocalDbIndex.Entry?, failed: Boolean) {
        records[id] = if (failed) "failed" else entry?.crc?.toString() ?: "empty"
    }
    fun forget(id: String) = records.remove(id)
    fun failed(id: String) = records[id] == "failed"
    fun observed(id: String, entry: LocalDbIndex.Entry?) = records[id] == (entry?.crc?.toString() ?: "empty")
    fun exempt(id: String, entry: LocalDbIndex.Entry?) = observed(id, entry) && gapEvidence(id, target, entry?.lastDay) != null
    fun encode() = target + records.entries.joinToString("") { "\n${it.key} ${it.value}" }
}

fun settledDate(): String = LocalDbFormat.dateOf(BarsFreshness.expectedSettledDay(MarketClock.now()).day)

/** 只把日线 raw 包中可用的 A 股计入覆盖；代码表缺失不虚构全市场分母。 */
internal fun LocalDb.dailyEntries(): Map<String, LocalDbIndex.Entry> = buildMap {
    for (market in 0..2) {
        val dataset = "bars-day-$market-raw"
        val usable = hashMapOf<Int, Boolean>()
        for (code in codesIn(dataset)) {
            if (TdxKind.classify(market, code) != TdxKind.STOCK) continue
            val e = entryOf(dataset, code) ?: continue
            if (e.barCount > 0 && e.firstDay in 1..e.lastDay &&
                usable.getOrPut(e.packNo) { rawHeader(dataset, e.packNo) != null }) put("$market.$code", e)
        }
    }
}

/** 索引本身就是断点。短历史检查与成功取页的缺口分存，后者每次用有效证据复核。 */
internal class MaintenanceState(db: LocalDb) {
    private val dir = File(requireNotNull(db.dir), "maintenance")
    private fun load(name: String): List<String> = runCatching { File(dir, name).readLines() }.getOrDefault(emptyList())
    private fun save(name: String, text: String) = LocalDbIndex.atomicWrite(File(dir, name), text.toByteArray())
    fun universe() = load("universe").toSet().takeIf { it.isNotEmpty() }
    fun universe(codes: Collection<String>) = save("universe", codes.joinToString("\n"))
    fun note() = load("note").firstOrNull()
    fun note(value: String) = save("note", value)
    fun gaps(target: String): GapChecks {
        val lines = load("gaps")
        val rows = mutableMapOf<String, String>()
        if (lines.firstOrNull() == target) for (line in lines.drop(1)) {
            rows[line.substringBefore(' ')] = line.substringAfter(' ')
        }
        return GapChecks(target, rows)
    }
    fun gaps(checks: GapChecks) = save("gaps", checks.encode())
    fun resume(target: String, years: Int): String = load("resume").firstOrNull()
        ?.takeIf { it.startsWith("$target $years ") }?.substringAfterLast(' ').orEmpty()
    fun resume(target: String, years: Int, id: String?) {
        if (id != null || File(dir, "resume").isFile && resume(target, years).isNotEmpty()) {
            save("resume", if (id == null) "" else "$target $years $id")
        }
    }
    fun checked(target: String, years: Int): MutableSet<String> {
        val lines = load("checked")
        return if (lines.firstOrNull() == "$target $years") lines.drop(1).toMutableSet() else linkedSetOf()
    }
    fun checkpoint(target: String, years: Int, checked: Set<String>) =
        save("checked", "$target $years\n" + checked.joinToString("\n"))
}
