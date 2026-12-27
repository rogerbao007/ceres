package com.ceres.data.screen

import com.ceres.data.clock.MarketClock
import com.ceres.data.tdx.TdxFinance
import java.io.File

/**
 * 全市场**财务**的落盘（R12 Phase 3，拆盘的第二份）。
 *
 * ## 为什么财务要单独一份
 * 财务（`TdxFinance`：股本/每股收益/净资产/行业…）是**低频**数据：报告期不变时它就不变。
 * 而 P2 的快照刷新是 5 分钟一次（盘中）——每 5 分钟重拉 70 批财务是纯浪费（一轮 ≈ 3~4s，
 * 占整轮刷新的一半以上时间，还挤占 TDX 连接）。
 *
 * 拆开之后：`quotes` 每次刷新都重扫（70 页价格/量/换手），`finance` **只在过期或缺项时才补**。
 * 两份各带自己的 `at` 与场次键，等价于"各自的新鲜度各自管"，但对外仍是一份 `FullQuantSnapshot`。
 *
 * ## 复用口径（与 [isReusable] 一致，探针钉住）
 * 盘上 finance 可复用的条件是**同时**满足：
 *  1. `at` 合法（>0、不晚于现在）；
 *  2. 场次键 == 当前应当显示的场次（同一场），**或** == 前一交易日的场次（跨日盘前/周末）；
 *  3. `at` 距今 < [MAX_AGE_MS]（48h）——长假回来后别拿节前的财务冒充"仍然有效"。
 * 不满足 → 整份重拉。满足 → 只补 `known` 里**没有的** secid（缺项批量仍 ≤ 70 批）。
 *
 * ## 与 `quotes` 的写盘关系
 * 两份**各自原子替换**（tmp + rename），但由同一次刷新一起写：`quotes` 的 `at` 是这次刷新时刻，
 * `finance` 的 `at` 是"这份财务最后一次真正更新"的时刻（复用时保持旧值，不让它假装刚更新）。
 * 这样诊断里能一眼看出"价格是刚拉的、财务是昨天拉的那份"。
 *
 * 编码：手写 TSV（不复用 `CacheCodecs.quotes`——那是 Quote 的行式编码，财务是另一套列）。
 * 列顺序见 [COLS]，与 [encode]/[decode] 严格同序；字段数不符的行整行丢弃（宁可少一只，不写错值）。
 */
internal class QuantFinanceStore(private val dir: File) {

    private val file: File get() = File(dir, REL)

    /** 读回盘上财务（不判有效期：调用方拿 [isReusable] 判）。坏文件/空文件 → null。 */
    fun read(): Snapshot? {
        val f = file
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
            val body = text.substring(nl + 1).trimEnd('\n', '\r')
            val map = HashMap<String, TdxFinance>(body.length / 60 + 8)
            for (line in body.split('\n')) {
                if (line.isBlank()) continue
                val c = line.split('\t')
                if (c.size != COLS.size) continue
                val f2 = decode(c) ?: continue
                map["${f2.market}.${f2.code}"] = f2
            }
            if (map.isEmpty()) return@runCatching null
            Snapshot(map, at, sessionKey)
        }.getOrNull()
    }

    /**
     * 原子写（tmp + rename）。
     *
     * @param map 要落盘的财务（调用方负责把"旧盘里已有但这次没重拉"的并进来，
     *            否则只补缺项的一轮会把完整盘缩成半份 —— 见 `TdxRepository.quantSnapshotNetwork`）
     */
    fun write(map: Map<String, TdxFinance>, at: Long, sessionKey: String) {
        if (map.isEmpty()) return
        runCatching {
            val target = file
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeText(
                buildString {
                    append(MAGIC).append('\t').append(VERSION).append('\t').append(at)
                        .append('\t').append(sessionKey).append('\t').append(map.size).append('\n')
                    for (f in map.values) append(encode(f)).append('\n')
                },
                Charsets.UTF_8,
            )
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) tmp.delete()
            }
        }
    }

    fun clear() { runCatching { file.delete() } }

    data class Snapshot(val bySecid: Map<String, TdxFinance>, val at: Long, val sessionKey: String)

    companion object {
        /** 两份盘放同一目录：`quant/quotes.tsv` + `quant/finance.tsv`（旧版单文件 `snapshot.tsv` 兼容读）。 */
        const val REL = "quant/finance.tsv"

        internal const val MAGIC = "ceres-qfin"
        internal const val VERSION = 1

        /**
         * 财务复用最长时间：**96h**。
         *
         * 为什么不是 24h/48h：周五收盘 → 周一开盘＝65h（周末），48h 会把最常见的跨周场景判成"过期"，
         * 于是每个周一都要重拉 70 批财务（实测 3~4s）。96h 覆盖"周末 + 一天容错"；
         * 更长的假期由**场次键**兜住（holiday 期间"当前场次"仍是最后一个交易日，键相等即复用）。
         * 反向风险：假期里出了新报告也会被复用 —— eps/bps 变动的量级远小于"每 5 分钟重拉 70 批"的浪费，
         * 且 [isReusable] 同时要求场次键匹配，宁可慢一天更新，不做无谓全量。
         */
        const val MAX_AGE_MS = 96L * 3600_000

        private val COLS = listOf(
            "market", "code", "floatShare", "totalShare", "eps", "bps", "netProfit",
            "revenue", "netAssets", "totalAssets", "industry", "province", "updatedDate", "ipoDate",
        )

        internal fun encode(f: TdxFinance): String = buildString {
            append(f.market).append('\t').append(f.code).append('\t')
            append(f.floatShare).append('\t').append(f.totalShare).append('\t')
            append(f.eps).append('\t').append(f.bps).append('\t')
            append(f.netProfit).append('\t').append(f.revenue).append('\t')
            append(f.netAssets).append('\t').append(f.totalAssets).append('\t')
            append(f.industry).append('\t').append(f.province).append('\t')
            append(f.updatedDate).append('\t').append(f.ipoDate)
        }

        internal fun decode(c: List<String>): TdxFinance? = runCatching {
            TdxFinance(
                market = c[0].toInt(),
                code = c[1],
                floatShare = c[2].toLong(),
                totalShare = c[3].toLong(),
                eps = c[4].toDouble(),
                bps = c[5].toDouble(),
                netProfit = c[6].toDouble(),
                revenue = c[7].toDouble(),
                netAssets = c[8].toDouble(),
                totalAssets = c[9].toDouble(),
                industry = c[10].toInt(),
                province = c[11].toInt(),
                updatedDate = c[12].toInt(),
                ipoDate = c[13].toInt(),
            )
        }.getOrNull()

        /**
         * 财务复用判据（纯函数，探针直接断言）。
         *
         * 三条同时成立才算"可复用"：场次同一场或前一交易日场次 + 未超 48h + `at` 合法。
         * 超过 → 调用方整份重拉（不是"用新旧混合"：报告期换了以后混用会得到错 PE/PB）。
         */
        fun isReusable(at: Long, sessionKey: String, nowMs: Long = System.currentTimeMillis()): Boolean {
            if (at <= 0L || at > nowMs) return false
            if (sessionKey.isBlank()) return false
            if (nowMs - at > MAX_AGE_MS) return false
            val cur = SnapshotBank.sessionKeyNow(nowMs)
            if (cur.isBlank()) return false
            if (sessionKey == cur) return true
            val prev = runCatching { MarketClock.prevTradeDay(cur) }.getOrNull() ?: return false
            return sessionKey == prev
        }
    }
}
