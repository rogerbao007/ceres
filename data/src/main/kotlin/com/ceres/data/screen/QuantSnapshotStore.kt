package com.ceres.data.screen

import com.ceres.data.CacheCodecs
import com.ceres.data.Quote
import java.io.File


internal class QuantSnapshotStore(private val dir: File) {

    private val file: File get() = File(dir, REL)


    private val legacyFile: File get() = File(dir, LEGACY_REL)

    /** 读回一份落盘快照（不判有效期：调用方拿 `SnapshotBank.isFresh` 判）。 */
    fun read(): Snapshot? = readOf(file) ?: readOf(legacyFile)

    private fun readOf(f: File): Snapshot? {
        if (!f.isFile) return null
        return runCatching {
            val text = f.readText(Charsets.UTF_8)
            val nl = text.indexOf('\n')
            if (nl <= 0) return@runCatching null
            val head = text.substring(0, nl).split('\t')
            if (head.size < 4 || head[0] != MAGIC) return@runCatching null
            if (head[1].toIntOrNull() != VERSION) return@runCatching null
            val at = head[2].toLongOrNull() ?: return@runCatching null
            val sessionKey = head[3]
            // 可选尾巴（Phase 3 新增，老文件没有）：覆盖口径 `n/m` 与已扫页数
            val coverage = head.getOrNull(5)?.takeIf { it.isNotBlank() && it != "-" }
            val pages = head.getOrNull(6)?.toIntOrNull() ?: 0
            val body = text.substring(nl + 1).trimEnd('\n', '\r')
            val rows = CacheCodecs.quotes.decode(body) ?: return@runCatching null
            if (rows.isEmpty()) return@runCatching null
            Snapshot(rows, at, sessionKey, coverage, pages)
        }.getOrNull()
    }

    /**
     * 原子写 quotes（tmp + rename）。
     *
     * @param coverage 财务覆盖口径（`"5587/5587"` 完整；`"5200/5587"` 表示部分覆盖），
     *                 一半以上的界面/探针靠它判断"这份能不能当完整盘用"
     * @param pages 这次实际翻了多少页（水位记录：给 Phase 4 的断点续扫留痕，本轮只写不读）
     */
    fun write(
        rows: List<Quote>,
        at: Long,
        sessionKey: String,
        coverage: String? = null,
        pages: Int = 0,
    ) {
        if (rows.isEmpty()) return
        runCatching {
            // mkdirs 在文件所在目录上（REL 里带 `quant/` 一层；只 mkdirs(dir) 会静默失败——
            // ScanSnapshotStore 2026-12-05 就踩过这个"一直没落盘但什么都不报"）。
            val target = file
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeText(
                "$MAGIC\t$VERSION\t$at\t$sessionKey\t${rows.size}\t" +
                    (coverage ?: "-") + "\t" + pages + "\n" + CacheCodecs.quotes.encode(rows),
                Charsets.UTF_8,
            )
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) tmp.delete()
            }
        }
    }

    fun clear() { runCatching { file.delete() } }

    data class Snapshot(
        val rows: List<Quote>,
        val at: Long,
        val sessionKey: String,
        /** 财务覆盖口径（`n/m`）；null = 老盘没有这个信息（不代表完整，也不代表部分）。 */
        val coverage: String? = null,
        /** 这次扫描翻了多少页（水位记录，0 = 老盘没记）。 */
        val pages: Int = 0,
    )

    companion object {
        /** 拆盘后的高频那份（价格/量/换手/涨跌）。 */
        const val REL = "quant/quotes.tsv"

        /** P2 的单文件（价格+财务混写），只读不写（升级兼容）。 */
        const val LEGACY_REL = "quant/snapshot.tsv"
        internal const val MAGIC = "ceres-qsnap"
        internal const val VERSION = 1
    }
}
