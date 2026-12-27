package com.ceres.ui.data

import com.ceres.data.Json
import com.ceres.data.JsonValue
import java.io.File

/**
 * 页面数字 dump 通道（CBG-2）：把**界面真正渲染出来的数字**落成一份 JSON，喂给
 * `tools/contract_debug.py --dump`，让 C02（涨跌幅闭合）/C07（涨跌家数闭合）/C11（跨页同价
 * + shown≤hits≤scanned）从 SKIP/UNCOVERED 变成真判。
 *
 * 位置与开关：
 * - 只有环境变量 `CERES_PAGE_DUMP=<path>` 或系统属性 `-Dpreview.pageDump=<path>` 存在时才生效，
 *   否则**零行为零输出**（不建目录、不写文件、不挂 hook）。
 * - 每次数据变化就把整份文档原子重写一次（tmp + rename）；进程退出另有 shutdown hook 兜底，
 *   所以 `shot.sh` 那种"渲完就退出"的路径也不依赖显式落盘调用。
 * - **多页合并**：同一个 path 被多次 shot 运行共用时，启动即读旧文件，按 secid 去重合并 rows、
 *   按 page 名覆盖 pages、counts/disclosure 后写者胜。这样"watchlist + stock + market + quant"
 *   四张图跑完，文件里是四页的并集，而不是最后一页覆盖前三页。
 *
 * 为什么要合并而不是每次重写：C11 的核心判据是"**同一个 secid 在两个页面上价格一样**"，
 * 必须让两页的行同处一份文件才能对拍；而 preview 一页一个进程，只能靠文件合并。
 *
 * 脚本侧读取（`tools/contract_debug.py`）：
 * ```
 * {"rows":[{"secid","price","prevClose","pct","pctSource","page","stale"}],
 *  "counts":{"up","down","flat"},
 *  "pages":[{"page","scanned","hits","shown"}],
 *  "disclosure": true | "文案"}
 * ```
 * `pctSource` 明确涨跌幅的来源：`ui`=页面**实际印出来的**那个数（不是我们重算的），
 * `formula`=页面不显示涨跌幅、由 (price-prevClose)/prevClose 现算（例如个股抬头）。
 */
object PageDump {

    private const val ENV = "CERES_PAGE_DUMP"
    private const val PROP = "preview.pageDump"

    /** 目标文件路径；null = 通道关闭。 */
    private val target: String? = run {
        val env = System.getenv(ENV)?.trim().orEmpty()
        val prop = System.getProperty(PROP)?.trim().orEmpty()
        when {
            env.isNotEmpty() -> env
            prop.isNotEmpty() -> prop
            else -> null
        }
    }

    /** 通道是否开启（调用点用它做早退，避免无谓的行对象构造）。 */
    val enabled: Boolean get() = target != null

    private data class Row(
        val secid: String,
        val price: Double,
        val prevClose: Double,
        val pct: Double,
        val pctSource: String,
        val page: String,
        val stale: Boolean,
    )

    private data class Page(val page: String, val scanned: Int, val hits: Int, val shown: Int)

    private data class Counts(val up: Int, val down: Int, val flat: Int)

    private val lock = Any()
    private val rows = LinkedHashMap<String, Row>()
    private val pages = LinkedHashMap<String, Page>()
    private var counts: Counts? = null
    private var disclosure: String? = null

    init {
        if (target != null) {
            loadExisting()
            // 兜底：异常退出（抛异常/直接 exit）时也把已收集的行写出去。
            Runtime.getRuntime().addShutdownHook(Thread({ flush() }, "ceres-page-dump"))
        }
    }

    // ---- 采集入口（调用点都在"界面真的要画这个数"的地方）-------------------


    fun row(
        page: String,
        secid: String,
        price: Double,
        prevClose: Double,
        pct: Double? = null,
        stale: Boolean = false,
    ) {
        if (target == null || secid.isBlank()) return
        val shownPct = pct ?: if (prevClose > 0) (price - prevClose) / prevClose * 100.0 else 0.0
        val r = Row(
            secid = secid,
            price = price,
            prevClose = prevClose,
            pct = shownPct,
            pctSource = if (pct != null) "ui" else "formula",
            page = page,
            stale = stale,
        )
        synchronized(lock) {
            // 同一 secid 在同一页重复渲染（重排/重组）只留一条；**跨页**的重复必须保留，
            // 那正是 C11 要看的"同一只在两个页面是不是同一个价"。
            rows["$page|$secid"] = r
            flushLocked()
        }
    }

    /** 涨跌家数：必须是界面上**真正印出来的**三个数，不做任何重算。 */
    fun counts(up: Int, down: Int, flat: Int) {
        if (target == null) return
        synchronized(lock) {
            counts = Counts(up, down, flat)
            flushLocked()
        }
    }

    /** 量化卡片的扫描面：扫过多少、命中多少、显示多少。 */
    fun page(page: String, scanned: Int, hits: Int, shown: Int) {
        if (target == null) return
        synchronized(lock) {
            pages[page] = Page(page, scanned, hits, shown)
            flushLocked()
        }
    }

    /** 覆盖披露文案（页面抬头那句"已扫 N 只（取样，非全市场）"之类）。 */
    fun disclosure(text: String) {
        if (target == null || text.isBlank()) return
        synchronized(lock) {
            disclosure = text
            flushLocked()
        }
    }

    /** 仅供探针/测试：当前内存快照（不含旧文件）。 */
    fun snapshotForTest(): String = synchronized(lock) { encode() }

    // ---- 落盘 ---------------------------------------------------------

    private fun flush() = synchronized(lock) { flushLocked() }

    private fun flushLocked() {
        val path = target ?: return
        val file = File(path)
        file.absoluteFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val tmp = File(file.absoluteFile.parentFile, file.name + ".tmp")
        tmp.writeText(encode(), Charsets.UTF_8)
        // 原子替换：契约调试器可能正读到一半，不能被看到半截 JSON。
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    /** 读旧文件做合并底座；坏文件（半截/被手改）就当空的，不让 dump 通道把渲染搞崩。 */
    private fun loadExisting() {
        val path = target ?: return
        val file = File(path)
        if (!file.isFile) return
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return
        val root = Json.tryParse(text) ?: return
        root["rows"]?.asArray()?.forEach { v ->
            val secid = v["secid"]?.asStringOrNull() ?: return@forEach
            val page = v["page"]?.asStringOrNull() ?: "?"
            rows["$page|$secid"] = Row(
                secid = secid,
                price = v["price"]?.asDoubleOr(0.0) ?: 0.0,
                prevClose = v["prevClose"]?.asDoubleOr(0.0) ?: 0.0,
                pct = v["pct"]?.asDoubleOr(0.0) ?: 0.0,
                pctSource = v["pctSource"]?.asStringOrNull() ?: "formula",
                page = page,
                stale = v["stale"]?.asBoolOr(false) ?: false,
            )
        }
        root["pages"]?.asArray()?.forEach { v ->
            val name = v["page"]?.asStringOrNull() ?: return@forEach
            pages[name] = Page(
                name,
                v["scanned"]?.asDoubleOr(0.0)?.toInt() ?: 0,
                v["hits"]?.asDoubleOr(0.0)?.toInt() ?: 0,
                v["shown"]?.asDoubleOr(0.0)?.toInt() ?: 0,
            )
        }
        root["counts"]?.let { c ->
            counts = Counts(
                c["up"]?.asDoubleOr(0.0)?.toInt() ?: 0,
                c["down"]?.asDoubleOr(0.0)?.toInt() ?: 0,
                c["flat"]?.asDoubleOr(0.0)?.toInt() ?: 0,
            )
        }
        disclosure = root["disclosure"]?.asStringOrNull()
    }

    private fun encode(): String = buildString(512) {
        append("{\"rows\":[")
        rows.values.forEachIndexed { i, r ->
            if (i > 0) append(',')
            append("{\"secid\":").append(quote(r.secid))
            append(",\"price\":").append(num(r.price))
            append(",\"prevClose\":").append(num(r.prevClose))
            append(",\"pct\":").append(num(r.pct))
            append(",\"pctSource\":").append(quote(r.pctSource))
            append(",\"page\":").append(quote(r.page))
            append(",\"stale\":").append(r.stale)
            append('}')
        }
        append("],\"counts\":")
        val c = counts
        if (c == null) append("null") else {
            append("{\"up\":").append(c.up).append(",\"down\":").append(c.down)
                .append(",\"flat\":").append(c.flat).append('}')
        }
        append(",\"pages\":[")
        pages.values.forEachIndexed { i, p ->
            if (i > 0) append(',')
            append("{\"page\":").append(quote(p.page))
            append(",\"scanned\":").append(p.scanned)
            append(",\"hits\":").append(p.hits)
            append(",\"shown\":").append(p.shown).append('}')
        }
        append("],\"disclosure\":")
        val d = disclosure
        if (d == null) append("true") else append(quote(d))
        append('}')
    }

    /**
     * 数字统一用 6 位小数（价格最多 3 位、涨跌幅 2 位；多留几位是让脚本侧能自己判容差）。
     *
     * 这里**故意不用** `String.format`：那是显示层的统一入口（`formatPrice` 等），
     * 而这是一份**机器读的 dump**，要的是定点、无千分位、无本地化、不出现 `1.0E7` 这种科学记数。
     * `BigDecimal.valueOf(...).setScale(6, HALF_UP).toPlainString()` 三点都满足，也不进格式化基线。
     */
    private fun num(v: Double): String =
        if (!v.isFinite()) "0"
        else java.math.BigDecimal.valueOf(v)
            .setScale(6, java.math.RoundingMode.HALF_UP)
            .toPlainString()

    private fun quote(s: String): String = buildString(s.length + 2) {
        append('"')
        s.forEach { ch ->
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch < ' ') append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }
}
