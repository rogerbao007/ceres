package com.ceres.ui.quant

import com.ceres.data.Quote
import com.ceres.data.ScreenHit
import com.ceres.data.screen.SnapshotBank
import com.ceres.data.units.FastDouble


object QuantSaved {
    init {
        // B6 CalcBudget 持有者：QuantSaved 的明细口径与 QuantMemo 同属一份 CALC 预算；
        // QuantSaved 本身只做磁盘持久化，常驻堆内存为 0（见 residentBytesForHolder 注释）。
        runCatching { com.ceres.ui.perf.UiMemoryHolders.addCalcHolder(QuantCalcBudget) }
    }
    private const val MAGIC = "ceres-qres"
    private const val VERSION = 2
    private const val FS = "\u001f"
    private const val RS = "\u001e"

    data class Saved(
        val key: String,
        val at: Long,
        val sessionKey: String,
        val rows: List<OneRow>,
        val scan: ScanSummary,
        val note: String?,
        val confirmNote: String?,
        val weightsLabel: String,
        val financeMissing: Boolean,
        val financeBlocked: Boolean,
        val tags: Map<String, List<String>>,
        val snapshotAt: Long?,
        /** B6b：完整因子明细（families/points/coverage/effectiveWeights/reasons），v2 起随盘保存。 */
        val scoreDetails: Map<String, ItemScore> = emptyMap(),
    ) {
        /** 盘上成品是否还新鲜（与全市场快照同一套判据：交易时段 5 分钟 / 非交易时段到下一个收盘场次）。 */
        fun fresh(nowMs: Long = System.currentTimeMillis()): Boolean =
            runCatching { SnapshotBank.isFresh(at, sessionKey, nowMs) }.getOrDefault(false)

        /** 还原成 [QuantResult]（走既有 `OneEvent.Done` 通道，不另开一条渲染路径）。 */
        fun toResult(): QuantResult {
            val quotes = ArrayList<Quote>(rows.size)
            val hits = ArrayList<ScreenHit>(rows.size)
            val scores = HashMap<String, ItemScore>(rows.size)
            for (r in rows) {
                val prev = if (r.pct > -100.0) r.price / (1.0 + r.pct / 100.0) else r.price
                val q = Quote(secid = r.secid, code = r.code, name = r.name, price = r.price, prevClose = prev)
                quotes.add(q)
                hits.add(ScreenHit(quote = q, missing = r.missing))
                val detail = scoreDetails[r.secid]
                if (detail != null) scores[r.secid] = detail
                else if (r.score != null) {
                    scores[r.secid] = ItemScore(
                        secid = r.secid, total = r.score.toDouble(), families = emptyMap(),
                        points = emptyList(), coverage = 1.0, factorCoverage = 0.0, reasons = emptyList(),
                    )
                }
            }
            return QuantResult(
                quotes = quotes,
                source = QuantSource.SCREEN,
                note = note,
                scan = scan.copy(hits = hits.size, shown = quotes.size),
                loading = false,
                hits = hits,
                confirmNote = confirmNote,
                scores = scores,
                weightsLabel = weightsLabel,
                financeMissing = financeMissing,
                financeBlocked = financeBlocked,
            )
        }
    }



    // 2.7.15 落盘的「全 14 预设并集」成品（长线 800+ 只）必须失效，否则升级后照旧恢复出来。
    // 4：旧成品未经交易状态过滤，连同命中计数、评分和标签一起失效。
    // 5（B6b）：盘格式 v2 保留 scoreDetails；成品键与 QuantMemo 同步升版，旧成品不再复用。
    const val LOGIC_REV = 5


    fun slotOf(mode: QuantMode): String = "result-" + mode.name.lowercase() + ".tsv"

    fun keyOf(mode: QuantMode, presetSel: Set<String>, draft: FilterDraft): String =
        com.ceres.ui.theme.DisplayPrefs.marketMode + "|" + mode.name + "|" +
            presetSel.sorted().joinToString(",") + "|" + draft.toString() + "|rev" + LOGIC_REV +
            "|" + com.ceres.data.screen.LocalScreen.statusKey()

    private fun enc(s: String?): String = (s ?: "").replace("\\", "\\\\").replace("\t", "\\t")
        .replace("\n", "\\n").replace("\r", "\\r")

    private fun dec(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    't' -> { sb.append('\t'); i += 2; continue }
                    'n' -> { sb.append('\n'); i += 2; continue }
                    'r' -> { sb.append('\r'); i += 2; continue }
                    '\\' -> { sb.append('\\'); i += 2; continue }
                }
            }
            sb.append(c); i++
        }
        return sb.toString()
    }

    /** v2 明细字段：空串 = null；其余 Base64 URL 无填充（前缀 ~ 方便区分空串）。 */
    private fun b64(s: String?): String =
        if (s == null) "" else "~" + java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(s.toByteArray(Charsets.UTF_8))

    private fun unb64(s: String): String = when {
        s.isEmpty() -> ""
        s.startsWith("~") -> runCatching {
            String(java.util.Base64.getUrlDecoder().decode(s.substring(1)), Charsets.UTF_8)
        }.getOrDefault("")
        else -> s
    }

    fun write(
        key: String,
        result: QuantResult,
        rows: List<OneRow>,
        tags: Map<String, List<String>>,
        snapshotAt: Long?,
        at: Long = System.currentTimeMillis(),
        slot: String = com.ceres.data.screen.QuantResultFile.DEFAULT,
    ) {
        val sessionKey = runCatching { SnapshotBank.sessionKeyFor(at) }.getOrDefault("")
        val sc = result.scan
        val head = listOf(
            MAGIC, VERSION.toString(), enc(key), at.toString(), enc(sessionKey),
            snapshotAt?.toString() ?: "", enc(result.weightsLabel), enc(result.note), enc(result.confirmNote),
            if (result.financeMissing) "1" else "0", if (result.financeBlocked) "1" else "0",
            sc.scanned.toString(), sc.coarse.toString(), sc.hits.toString(), sc.shown.toString(),
            if (sc.fullScan) "1" else "0", if (sc.derived) "1" else "0", sc.confirmScope?.toString() ?: "",
            sc.missingAxes.joinToString(",") { enc(it) }, sc.refined.toString(),
            sc.derivedCovered.toString(), sc.derivedNeeded.toString(), sc.peCovered.toString(),
        ).joinToString("\t")
        val sb = StringBuilder()
        sb.append(head).append('\n')
        for (r in rows) {
            sb.append("ROW\t").append(enc(r.secid)).append('\t').append(enc(r.code)).append('\t')
                .append(enc(r.name)).append('\t').append(r.price).append('\t').append(r.pct).append('\t')
                .append(r.score?.toString() ?: "").append('\t')
                .append(r.tags.joinToString("|") { enc(it) }).append('\t')
                .append(r.missing.joinToString("|") { enc(it) }).append('\n')
        }
        for ((id, l) in tags) {
            if (l.isEmpty()) continue
            sb.append("TAG\t").append(enc(id)).append('\t').append(l.joinToString("|") { enc(it) }).append('\n')
        }
        // B6b v2：逐只保留 ItemScore 明细；用 Unit Separator / Record Separator 分组，
        // 字符串字段走 Base64（前缀 ~），避免 label/reason 中的分隔符破坏 TSV 行。
        for ((secid, s) in result.scores) {
            sb.append("SCORE\t").append(enc(secid)).append('\t')
                .append(s.total?.toString() ?: "").append('\t')
                .append(s.coverage.toString()).append('\t')
                .append(s.factorCoverage.toString()).append('\t')
                .append(s.families.entries.joinToString(FS) { e ->
                    e.key.name + "=" + (e.value?.toString() ?: "")
                }).append('\t')
                .append(s.points.joinToString(RS) { p ->
                    listOf(
                        b64(p.id), b64(p.label), p.family.name,
                        p.raw?.toString() ?: "", p.pct?.toString() ?: "",
                        p.points?.toString() ?: "", if (p.clamped) "1" else "0",
                    ).joinToString(FS)
                }).append('\t')
                .append(s.effectiveWeights.entries.joinToString(FS) { e ->
                    e.key.name + "=" + e.value.toString()
                }).append('\t')
                .append(s.reasons.joinToString(FS) { b64(it) }).append('\n')
        }
        com.ceres.data.screen.QuantResultFile.write(sb.toString(), slot)
    }

    fun read(key: String, slot: String = com.ceres.data.screen.QuantResultFile.DEFAULT): Saved? {
        val text = com.ceres.data.screen.QuantResultFile.read(slot) ?: return null
        return runCatching {
            val lines = text.lines()
            if (lines.isEmpty()) return null
            val h = lines[0].split("\t")
            if (h.size < 23 || h[0] != MAGIC || h[1] != VERSION.toString()) return null
            if (dec(h[2]) != key) return null
            val rows = ArrayList<OneRow>()
            val tags = LinkedHashMap<String, List<String>>()
            val scoreDetails = HashMap<String, ItemScore>()
            for (i in 1 until lines.size) {
                val p = lines[i].split("\t")
                if (p[0] == "ROW" && p.size >= 9) {
                    rows.add(
                        OneRow(
                            secid = dec(p[1]), code = dec(p[2]), name = dec(p[3]),
                            price = FastDouble.parse(p[4]) ?: 0.0, pct = FastDouble.parse(p[5]) ?: 0.0,
                            score = p[6].toIntOrNull(),
                            tags = p[7].split("|").filter { it.isNotEmpty() }.map { dec(it) },
                            missing = p[8].split("|").filter { it.isNotEmpty() }.map { dec(it) },
                        ),
                    )
                } else if (p[0] == "TAG" && p.size >= 3) {
                    tags[dec(p[1])] = p[2].split("|").filter { it.isNotEmpty() }.map { dec(it) }
                } else if (p[0] == "SCORE" && p.size >= 9) {
                    val secid = dec(p[1])
                    val families = LinkedHashMap<FactorFamily, Double?>()
                    if (p[5].isNotEmpty()) for (entry in p[5].split(FS)) {
                        val k = entry.substringBefore('=', "")
                        val v = entry.substringAfter('=', "")
                        val fam = FactorFamily.entries.firstOrNull { it.name == k } ?: continue
                        families[fam] = if (v.isEmpty()) null else v.toDoubleOrNull()
                    }
                    val points = ArrayList<FactorPoint>()
                    if (p[6].isNotEmpty()) for (row in p[6].split(RS)) {
                        val f = row.split(FS)
                        if (f.size < 7) continue
                        val fam = FactorFamily.entries.firstOrNull { it.name == f[2] } ?: continue
                        points.add(
                            FactorPoint(
                                id = unb64(f[0]), label = unb64(f[1]), family = fam,
                                raw = f[3].toDoubleOrNull(), pct = f[4].toDoubleOrNull(),
                                points = f[5].toDoubleOrNull(), clamped = f[6] == "1",
                            ),
                        )
                    }
                    val effective = LinkedHashMap<FactorFamily, Double>()
                    if (p[7].isNotEmpty()) for (entry in p[7].split(FS)) {
                        val k = entry.substringBefore('=', "")
                        val v = entry.substringAfter('=', "").toDoubleOrNull() ?: continue
                        val fam = FactorFamily.entries.firstOrNull { it.name == k } ?: continue
                        effective[fam] = v
                    }
                    val reasons = if (p[8].isEmpty()) emptyList()
                    else p[8].split(FS).map { unb64(it) }
                    scoreDetails[secid] = ItemScore(
                        secid = secid, total = p[2].toDoubleOrNull(), families = families,
                        points = points, coverage = p[3].toDoubleOrNull() ?: 0.0,
                        factorCoverage = p[4].toDoubleOrNull() ?: 0.0,
                        effectiveWeights = effective, reasons = reasons,
                    )
                }
            }
            val scan = ScanSummary(
                scanned = h[11].toIntOrNull() ?: 0,
                coarse = h[12].toIntOrNull() ?: 0,
                hits = h[13].toIntOrNull() ?: 0,
                shown = h[14].toIntOrNull() ?: 0,
                fullScan = h[15] == "1",
                derived = h[16] == "1",
                confirmScope = h[17].toIntOrNull(),
                missingAxes = h[18].split(",").filter { it.isNotEmpty() }.map { dec(it) },
                refined = h[19].toIntOrNull() ?: 0,
                derivedCovered = h[20].toIntOrNull() ?: 0,
                derivedNeeded = h[21].toIntOrNull() ?: 0,
                peCovered = h[22].toIntOrNull() ?: 0,
            )
            Saved(
                key = key, at = h[3].toLongOrNull() ?: 0L, sessionKey = dec(h[4]),
                rows = rows, scan = scan, note = dec(h[7]).ifEmpty { null }, confirmNote = dec(h[8]).ifEmpty { null },
                weightsLabel = dec(h[6]), financeMissing = h[9] == "1", financeBlocked = h[10] == "1",
                tags = tags, snapshotAt = h[5].toLongOrNull(), scoreDetails = scoreDetails,
            )
        }.getOrNull()
    }

    fun clear(slot: String = com.ceres.data.screen.QuantResultFile.DEFAULT) {
        com.ceres.data.screen.QuantResultFile.clear(slot)
    }

    // ---- B6 CalcBudget 接入（CALC 账本口径，见 QuantCalcBudget） ----

    /**
     * QuantSaved 只把明细写到 `<cache>/quant/result-*.tsv`，不持有常驻内存缓存；
     * 读盘返回的 [Saved] 由页面 rememberData/状态持有，随页面释放，因此这里恒为 0。
     */
    internal fun residentBytesForHolder(): Long = 0L

    /** 当前无内存态可裁；保留接口供未来若增加解析缓存时按字节裁剪。 */
    internal fun trimToForHolder(bytes: Long): Int = 0


    internal fun clearForHolder(): Int = 0
}
