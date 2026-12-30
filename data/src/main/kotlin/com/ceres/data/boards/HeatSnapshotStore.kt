package com.ceres.data.boards
import com.ceres.data.units.FastDouble

import java.io.File


object HeatSnapshotStore {

    /** 一屏里的单只票（只落渲染需要的字段）。 */
    data class HeatSnapStock(
        val secid: String,
        val code: String,
        val name: String,
        val price: Double,
        val prevClose: Double,
        val amount: Double,
        val marketCap: Double,
        val quoteAt: Long,
        val stale: Boolean,
    )

    /** 一屏里的单个板块。 */
    data class HeatSnapGroup(
        val code: String,
        val name: String,
        val pct: Double,
        val degraded: Boolean,
        val stocks: List<HeatSnapStock>,
    )

    /** 读回来的一屏 + 它是什么时候的。 */
    data class HeatSnap(
        val day: String,
        val atMillis: Long,
        val dataMillis: Long?,
        val groups: List<HeatSnapGroup>,
    )

    private const val HEADER = "HEAT1"
    private const val MAX_GROUPS = 64
    private const val MAX_MEMBERS = 64

    /** `java.io.tmpdir/ceres-cache/skel/heat-<kind>.snap`（与骨架同目录）。 */
    private fun fileFor(kind: String): File? {
        val root = com.ceres.data.eastmoney.EastmoneyRepository.defaultCacheDir() ?: return null
        val dir = File(root, "skel")
        if (!dir.isDirectory && !dir.mkdirs()) return null
        return File(dir, "heat-" + kind.replace('/', '_') + ".snap")
    }

    fun clear(kind: String? = null) {
        try {
            if (kind == null) {
                com.ceres.data.eastmoney.EastmoneyRepository.defaultCacheDir()?.let { File(it, "skel") }?.listFiles()
                    ?.filter { it.name.startsWith("heat-") && it.name.endsWith(".snap") }
                    ?.forEach { it.delete() }
            } else {
                fileFor(kind)?.delete()
            }
        } catch (t: Throwable) {
            // 删不掉不影响功能
        }
    }

    fun save(
        kind: String,
        day: String,
        atMillis: Long,
        dataMillis: Long?,
        groups: List<HeatSnapGroup>,
    ) {
        if (groups.isEmpty()) return
        val f = fileFor(kind) ?: return
        val sb = StringBuilder(64 * 1024)
        sb.append(HEADER).append('\n')
        sb.append(day).append('\t').append(atMillis).append('\t').append(dataMillis ?: 0L).append('\n')
        groups.asSequence().take(MAX_GROUPS).forEach { g ->
            sb.append("G\t").append(flat(g.code)).append('\t').append(flat(g.name)).append('\t')
                .append(g.pct).append('\t').append(g.degraded).append('\n')
            g.stocks.asSequence().take(MAX_MEMBERS).forEach { q ->
                sb.append("S\t").append(flat(q.secid)).append('\t').append(flat(q.code)).append('\t')
                    .append(flat(q.name)).append('\t')
                    .append(q.price).append('\t').append(q.prevClose).append('\t')
                    .append(q.amount).append('\t').append(q.marketCap).append('\t')
                    .append(q.quoteAt).append('\t').append(q.stale).append('\n')
            }
        }
        try {
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(sb.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.delete()
                if (!tmp.renameTo(f)) tmp.delete()
            }
        } catch (t: Throwable) {
            // 写不进就只靠前两层（内存快照簿 + RepoCache 磁盘）
        }
    }

    /** 读回**当天**的快照；跨日 / 格式不符 / 解码失败 → null。 */
    fun load(kind: String, day: String): HeatSnap? {
        return try {
            val f = fileFor(kind) ?: return null
            if (!f.isFile) return null
            val lines = f.readLines(Charsets.UTF_8)
            if (lines.size < 2 || lines[0] != HEADER) return null
            val meta = lines[1].split('\t')
            if (meta.size < 3 || meta[0] != day) return null
            val at = meta[1].toLongOrNull() ?: return null
            if (at <= 0L) return null
            val dataMillis = meta[2].toLongOrNull()?.takeIf { it > 0L }
            val groups = ArrayList<HeatSnapGroup>(MAX_GROUPS)
            var head: Array<Any>? = null
            var members = ArrayList<HeatSnapStock>(MAX_MEMBERS)
            fun flush() {
                val h = head ?: return
                if (members.isNotEmpty()) {
                    groups.add(
                        HeatSnapGroup(
                            code = h[0] as String, name = h[1] as String, pct = h[2] as Double,
                            degraded = h[3] as Boolean, stocks = members,
                        ),
                    )
                }
                members = ArrayList(MAX_MEMBERS)
            }
            for (i in 2 until lines.size) {
                val p = lines[i].split('\t')
                when (p.getOrNull(0)) {
                    "G" -> {
                        flush()
                        if (p.size < 5) continue
                        head = arrayOf(p[1], p[2], FastDouble.parse(p[3]) ?: 0.0, p[4] == "true")
                    }
                    "S" -> {
                        if (head == null || p.size < 10) continue
                        members.add(
                            HeatSnapStock(
                                secid = p[1], code = p[2], name = p[3],
                                price = FastDouble.parse(p[4]) ?: 0.0,
                                prevClose = FastDouble.parse(p[5]) ?: 0.0,
                                // 涨跌幅不落盘：由 price/prevClose 现算（落一份等于把当时的算法冻进磁盘）
                                amount = FastDouble.parse(p[6]) ?: 0.0,
                                marketCap = FastDouble.parse(p[7]) ?: 0.0,
                                quoteAt = p[8].toLongOrNull() ?: 0L,
                                stale = p[9] == "true",
                            ),
                        )
                    }
                }
            }
            flush()
            if (groups.isEmpty()) null else HeatSnap(day, at, dataMillis, groups)
        } catch (t: Throwable) {
            null
        }
    }

    /** 制表符/换行会把一行拆成两行（板块名里带空格但绝不该带制表符，防一手）。 */
    private fun flat(s: String): String = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
}
