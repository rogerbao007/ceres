package com.ceres.data.tdx
import com.ceres.data.units.FastDouble

import com.ceres.data.diag.RuntimeLog
import java.io.File


internal class ScanSnapshotStore(private val dir: File) {

    private val file: File get() = File(dir, REL)

    /** 读回一份快照；[acceptAt] 决定"这份早不早得过头"，由调用方按场次算。 */
    fun read(acceptAt: (Long) -> Boolean): Snapshot? {
        val f = file
        if (!f.isFile) return null
        return runCatching {
            val lines = f.readLines()
            if (lines.size < 2) return@runCatching null
            val head = lines[0].split('\t')
            if (head.size < 5 || head[0] != MAGIC) return@runCatching null
            val version = head[1].toIntOrNull() ?: return@runCatching null
            if (version != VERSION) return@runCatching null
            val at = head[2].toLongOrNull() ?: return@runCatching null
            val sessionKey = head[3]
            val rows = ArrayList<TdxCatRow>(lines.size)
            for (i in 1 until lines.size) {
                val c = lines[i].split('\t')
                if (c.size < 11) continue
                rows.add(
                    TdxCatRow(
                        market = c[0].toIntOrNull() ?: continue,
                        code = c[1],
                        price = FastDouble.parse(c[2]) ?: continue,
                        prevClose = FastDouble.parse(c[3]) ?: continue,
                        open = FastDouble.parse(c[4]) ?: continue,
                        high = FastDouble.parse(c[5]) ?: continue,
                        low = FastDouble.parse(c[6]) ?: continue,
                        timeRaw = c[7].toIntOrNull() ?: 0,
                        volumeLots = c[8].toLongOrNull() ?: 0L,
                        currentLots = c[9].toLongOrNull() ?: 0L,
                        amount = FastDouble.parse(c[10]) ?: 0.0,
                    )
                )
            }
            if (rows.isEmpty()) return@runCatching null
            if (!acceptAt(at)) return@runCatching null
            Snapshot(rows, at, sessionKey)
        }.getOrNull()
    }

    fun write(rows: List<TdxCatRow>, at: Long, sessionKey: String) {
        if (rows.isEmpty()) return
        runCatching {
            // mkdirs 必须在**文件所在目录**上：REL 里带一层 `scan/`，只 mkdirs(dir) 会让
            // 下面 open 失败（父目录不存在），而 runCatching 把它吞成一条日志，表现为
            // "一直没落盘但什么都不报"（2026-12-05 第一次就是这么静默失败的）。
            val target = file
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.bufferedWriter().use { w ->
                w.write("$MAGIC\t$VERSION\t$at\t$sessionKey\t${rows.size}\n")
                for (r in rows) {
                    w.write(
                        buildString(96) {
                            append(r.market).append('\t')
                            append(r.code).append('\t')
                            append(r.price).append('\t')
                            append(r.prevClose).append('\t')
                            append(r.open).append('\t')
                            append(r.high).append('\t')
                            append(r.low).append('\t')
                            append(r.timeRaw).append('\t')
                            append(r.volumeLots).append('\t')
                            append(r.currentLots).append('\t')
                            append(r.amount)
                            append('\n')
                        }
                    )
                }
            }
            // 先写临时文件再改名：写到一半被杀进程时，下次读到的仍是完整的上一个版本
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) tmp.delete()
            }
        }.onFailure { RuntimeLog.warn("TDX", "全市场快照落盘失败：${it.message}") }
    }

    fun clear() {
        runCatching { file.delete() }
    }

    data class Snapshot(val rows: List<TdxCatRow>, val at: Long, val sessionKey: String)

    private companion object {
        const val REL = "scan/full-a.tsv"
        const val MAGIC = "ceres-scan"
        const val VERSION = 1
    }
}
