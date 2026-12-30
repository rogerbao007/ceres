package com.ceres.data.status
import com.ceres.data.units.FastDouble

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.axdata.AxHttp
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.eastmoney.Em
import java.net.URLEncoder
import java.nio.charset.Charset
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 只取正面事件，不用报表缺行推导正常交易。调用者先在 IO 线程初始化 Store。 */
object SecurityStatusProvider {
    private const val DC = "https://datacenter-web.eastmoney.com/api/data/v1/get?"
    private const val REFERER = "https://data.eastmoney.com/"
    private const val IPO = "RPTA_APP_IPOAPPLY"
    private const val SUSPEND = "RPT_CUSTOM_SUSPEND_DATA_INTERFACE"
    private const val IPO_COLUMNS = "SECUCODE,SECURITY_CODE,SECURITY_TYPE_CODE,APPLY_DATE,LISTING_DATE,BALLOT_NUM_DATE,CONTINUOUS_1WORD_NUM,REVIEW_DATE"
    private val zone = ZoneId.of("Asia/Shanghai")
    private val lock = Mutex()
    private const val TTL = 600_000L
    private data class Page(val raw: String?, val at: Long, val ttl: Long)
    private val cache = linkedMapOf<String, Page>()
    private var generation = -1L
    private var lastDcNs: Long? = null

    /** 建库：定稿日和北京时间今日各一张停复牌表，共享新股表；风险公告独立限频。返回本轮提交状态数（预算耗尽返回 0，已提交证据保留）。 */
    suspend fun refresh(day: String): Int = update(day, true)

    /** 非建库路径不轮询公告。 */
    suspend fun refreshToday(): Int = update(LocalDate.now(zone).toString(), false)

    private suspend fun update(day: String, withRisk: Boolean): Int = withContext(Dispatchers.IO) {
        val today = LocalDate.now(zone).toString()
        if (date(day) == null || day > today) return@withContext 0
        val root = SecurityStatusStore.generation
        withTimeoutOrNull(if (withRisk) 9_000L else 5_000L) {
            lock.withLock {
                if (root != SecurityStatusStore.generation) return@withLock 0
                if (generation != root) {
                    generation = root
                    cache.clear()
                }
                val days = linkedSetOf(today, day)
                var written = 0
                // 每一腿独立提交：慢公告、报价失败或调用方取消不撤销已验证的停牌。
                for (d in days) {
                    val filter = URLEncoder.encode("(MARKET=\"全部\")(DATETIME='$d')", "UTF-8")
                    val url = DC + "reportName=$SUSPEND&columns=ALL&pageSize=150&pageNumber=1" +
                        "&sortColumns=SUSPEND_START_TIME&sortTypes=-1&source=WEB&client=WEB&filter=$filter"
                    val page = page(url) { Em.httpGet(url, REFERER, timeoutMs = 1500, interactive = false) }
                    val body = page.raw ?: continue
                    val events = parseSuspensions(body, d, page.at)
                    written += publish(root, events)
                    if (d == today) written += confirm(root, body, today)
                }
                val url = DC + "reportName=$IPO&columns=$IPO_COLUMNS&pageSize=100&pageNumber=1" +
                    "&sortColumns=APPLY_DATE&sortTypes=-1&source=WEB&client=WEB"
                val ipo = page("$today:$IPO") { Em.httpGet(url, REFERER, timeoutMs = 1500, interactive = false) }
                ipo.raw?.let { raw -> written += publish(root, days.flatMap { parseIpo(raw, it, ipo.at) }) }
                if (withRisk) loadRisks(root, today)
                written
            }
        } ?: 0
    }

    private suspend fun publish(root: Long, rows: List<SecurityStatus>, risks: List<DelistingRisk> = emptyList()): Int {
        currentCoroutineContext().ensureActive()
        synchronized(SecurityStatusStore) {
            if (root != SecurityStatusStore.generation) return 0
            val changed = rows.filter { SecurityStatusStore.lookup(it.secid, it.throughDay) != it }
            val added = risks.filter { SecurityStatusStore.lookupRisk(it.secid, it.fromDay) != it }
            if (changed.isNotEmpty() || added.isNotEmpty()) SecurityStatusStore.merge(changed, added)
            return changed.size
        }
    }

    // 受 Em/AxHttp 原网关约束；复用原获取时间，不能靠读缓存续命。失败仅短暂退让。
    private suspend fun page(key: String, ttl: Long = TTL, valid: (String) -> Boolean = { rows(it).isNotEmpty() },
                             fetch: () -> String?): Page {
        val now = System.currentTimeMillis()
        cache[key]?.let { if (now - it.at in 0L until it.ttl) return it }
        // em-dc 后台配额不可等待；给同源两次请求预留最小起点间隔。
        if (key.startsWith(DC) || key.endsWith(IPO)) {
            lastDcNs?.let { delay((160L - (System.nanoTime() - it) / 1_000_000L).coerceAtLeast(0L)) }
            lastDcNs = System.nanoTime()
        }
        val raw = try {
            runInterruptible { fetch() }?.takeIf(valid)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RuntimeLog.warn("security-status", e)
            null
        }
        currentCoroutineContext().ensureActive()
        if (cache.size >= 24) cache.remove(cache.keys.first())
        return Page(raw, System.currentTimeMillis(), if (raw == null) 30_000L else ttl).also { cache[key] = it }
    }

    private fun date(text: String): LocalDate? = if (text.length == 10) runCatching { LocalDate.parse(text) }.getOrNull() else null
    private fun dayOf(ms: Long): String = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().toString()
    private fun rows(raw: String): List<JsonValue> = Json.tryParse(raw)?.takeIf {
        it.bool("success") && it.str("code") == "0"
    }?.path("result", "data")?.asArray().orEmpty()

    private fun id(code: String, market: String): String? {
        if (code.length != 6 || code.any { it !in '0'..'9' }) return null
        return when {
            market == "SH" && code[0] == '6' -> "1.$code"
            market == "SZ" && (code.startsWith("00") || code.startsWith("30")) -> "0.$code"
            market == "BJ" && code.take(2) in setOf("92", "43", "83", "87") -> "2.$code"
            else -> null
        }
    }

    private fun JsonValue.stock(): String? {
        val code = str("SECURITY_CODE")
        val full = str("SECUCODE")
        if (str("SECURITY_TYPE_CODE") != "058001001" || full.substringBefore('.') != code) return null
        return id(code, full.substringAfter('.', ""))
    }

    /** 有效上市日优先；无上市日不把缺字段当待上市。北交所部分记录仅能证明申购至中签期间。 */
    fun parseIpo(raw: String, day: String, fetchedAtMs: Long): List<SecurityStatus> {
        val d = date(day) ?: return emptyList()
        if (day > dayOf(fetchedAtMs)) return emptyList()
        return rows(raw).mapNotNull { r ->
            val secid = r.stock() ?: return@mapNotNull null
            val apply = date(r.str("APPLY_DATE").take(10)) ?: return@mapNotNull null
            val listing = date(r.str("LISTING_DATE").take(10))
            val ballot = date(r.str("BALLOT_NUM_DATE").take(10))
            val marker = r.str("CONTINUOUS_1WORD_NUM") == "待上市"
            val reason = when {
                listing != null && listing > apply && d >= apply && d < listing -> "上市日$listing"
                r["LISTING_DATE"] !== JsonValue.Null -> return@mapNotNull null
                marker && d >= apply.minusDays(14) && d <= apply.plusDays(30) &&
                    dayOf(fetchedAtMs) <= apply.plusDays(30).toString() -> "待上市·申购$apply"
                ballot != null && ballot >= apply && ballot <= apply.plusDays(14) && d in apply..ballot -> "申购$apply 至中签$ballot"
                else -> return@mapNotNull null
            }
            SecurityStatus(secid, SecurityKind.PRE_IPO, day, day, "东财新股发行·$reason", fetchedAtMs)
        }
    }

    private data class Halt(val secid: String, val start: String, val end: String?, val expected: String?)

    private fun halts(raw: String): List<Halt> = rows(raw).mapNotNull { r ->
        val secid = r.stock() ?: return@mapNotNull null
        val start = date(r.str("SUSPEND_START_DATE").take(10))?.toString() ?: return@mapNotNull null
        // 临时停牌、盘中复牌不能整日豁免；服务端同时返回未来事件和上次交易日已结束的事件。
        if (r.str("SUSPEND_START_TIME") != "$start 09:30:00") return@mapNotNull null
        val endTime = r.str("SUSPEND_END_TIME")
        val end = date(endTime.take(10))?.toString()
        if (r["SUSPEND_END_TIME"] !== JsonValue.Null && (end == null || endTime != "$end 15:00:00" || end < start)) return@mapNotNull null
        when (r.str("SUSPEND_EXPIRE")) {
            "停牌一天" -> if (end != start) return@mapNotNull null
            "连续停牌" -> Unit
            else -> return@mapNotNull null
        }
        val expected = date(r.str("PREDICT_RESUME_DATE").take(10))?.toString()
        if (expected != null && expected <= (end ?: start)) return@mapNotNull null
        Halt(secid, start, end, expected)
    }

    fun parseSuspensions(raw: String, day: String, fetchedAtMs: Long): List<SecurityStatus> {
        if (date(day) == null || day > dayOf(fetchedAtMs)) return emptyList()
        return halts(raw).filter { it.start <= day && (it.end == null || day <= it.end) &&
            (it.expected == null || day < it.expected) }.map {
            SecurityStatus(it.secid, SecurityKind.SUSPENDED, it.start, day, "东财停复牌·$day", fetchedAtMs)
        }
    }

    private fun candidates(raw: String, day: String): Map<String, String> = halts(raw)
        .filter { it.expected == day && it.end != null && it.end < day }
        .associate { listOf("sz", "sh", "bj")[it.secid.first() - '0'] + it.secid.drop(2) to it.secid }

    private suspend fun confirm(root: Long, raw: String, today: String): Int {
        val codes = candidates(raw, today).keys.sorted().take(30)
        if (codes.isEmpty()) return 0
        val url = "https://qt.gtimg.cn/q=" + codes.joinToString(",")
        val p = page("$today:$url", valid = { parseResumptions(it, raw, today, System.currentTimeMillis()).isNotEmpty() }) {
            Em.httpGet(url, "https://gu.qq.com/", Charset.forName("GBK"), 1500, interactive = false, cost = codes.size)
        }
        return publish(root, parseResumptions(p.raw ?: return 0, raw, today, p.at))
    }

    /** 预计日期单独不成立。必须有停牌结束时间和同市场、同代码、当日真实成交。 */
    fun parseResumptions(raw: String, suspensionRaw: String, day: String, fetchedAtMs: Long): List<SecurityStatus> {
        val session = date(day) ?: return emptyList()
        val ids = candidates(suspensionRaw, day)
        return raw.lineSequence().mapNotNull { row ->
            val line = row.trim()
            if (!line.startsWith("v_") || !line.endsWith("\";")) return@mapNotNull null
            val token = line.substringBefore("=\"").drop(2)
            val secid = ids[token] ?: return@mapNotNull null
            val f = line.substringAfter("=\"").split('~')
            if (f.size <= 40 || f[2] != secid.drop(2) || f[40].isNotBlank()) return@mapNotNull null
            val stamp = f[30]
            if (stamp.length != 14 || stamp.any { it !in '0'..'9' } || !stamp.startsWith(day.replace("-", ""))) return@mapNotNull null
            val time = runCatching { LocalTime.of(stamp.substring(8, 10).toInt(), stamp.substring(10, 12).toInt(), stamp.takeLast(2).toInt()) }
                .getOrNull() ?: return@mapNotNull null
            if (time < LocalTime.of(9, 25) || session.atTime(time).atZone(zone).toInstant().toEpochMilli() > fetchedAtMs) return@mapNotNull null
            if (!listOf(3, 5, 6, 37).all { i -> FastDouble.parse(f[i])?.let { it.isFinite() && it > 0 } == true }) return@mapNotNull null
            SecurityStatus(secid, SecurityKind.RESUMED, day, day, "东财停复牌+腾讯当日成交", fetchedAtMs)
        }.distinct().toList()
    }

    // 巨潮 30 条/页；pageSize=100 实测换页仍重复第一页，totalpages 也不可靠。仅使用命中的正证据。
    private suspend fun loadRisks(root: Long, today: String) {
        val start = LocalDate.parse(today).minusDays(14).toString()
        val seen = hashSetOf<String>()
        for (n in 1..3) {
            val p = page("cninfo:$today:$n", 6 * 3600_000L, valid = { Json.tryParse(it)?.list("announcements")?.isNotEmpty() == true }) {
                val form = linkedMapOf("pageNum" to "$n", "pageSize" to "30", "column" to "szse", "tabName" to "fulltext",
                    "plate" to "", "stock" to "", "searchkey" to "终止上市", "secid" to "", "category" to "", "trade" to "",
                    "seDate" to "$start~$today", "sortName" to "", "sortType" to "", "isHLtitle" to "false")
                AxHttp.postForm("https://www.cninfo.com.cn/new/hisAnnouncement/query", form,
                    referer = "https://www.cninfo.com.cn/", timeoutMs = 1500,
                    extraHeaders = mapOf("Origin" to "https://www.cninfo.com.cn"))?.takeIf { it.code == 200 }?.body
            }
            val raw = p.raw ?: break
            val result = Json.tryParse(raw) ?: break
            if (!seen.add(result.list("announcements").firstOrNull()?.str("announcementId") ?: break)) break
            publish(root, emptyList(), parseRisks(raw, today, p.at))
            if (!result.bool("hasMore")) break
            if (n < 3 && "cninfo:$today:${n + 1}" !in cache) delay(750L)
        }
    }

    /** 风险指近两周内已披露的明确事项，不是终止上市生效日或交易状态。 */
    fun parseRisks(raw: String, day: String, fetchedAtMs: Long): List<DelistingRisk> {
        val since = date(day)?.minusDays(14)?.toString() ?: return emptyList()
        if (day > dayOf(fetchedAtMs)) return emptyList()
        return Json.tryParse(raw)?.list("announcements").orEmpty().mapNotNull { r ->
            val market = when (r.str("pageColumn")) {
                "SZZB", "SZCY" -> "SZ"
                "SHZB", "SHKCB" -> "SH"
                "BJS" -> "BJ"
                else -> return@mapNotNull null
            }
            val secid = id(r.str("secCode"), market) ?: return@mapNotNull null
            val announced = dayOf(r["announcementTime"]?.asLongOr() ?: return@mapNotNull null)
            val aid = r.str("announcementId")
            if (announced !in since..day || aid.isEmpty() || !aid.all { it in '0'..'9' } ||
                r.str("adjunctUrl") != "finalpage/$announced/$aid.PDF") return@mapNotNull null
            val title = r.str("announcementTitle")
            if (listOf("撤销", "撤回", "解除", "不再", "不存在", "不涉及", "未涉及", "取消", "并非", "否认", "子公司", "债券", "更正",
                    "未收到", "不会", "未触及", "不触及", "不予", "澄清", "参股", "股东", "不构成", "排除", "消除").any { it in title }) return@mapNotNull null
            if (!("收到" in title && "终止上市事先告知书" in title || "公司提出主动终止上市申请" in title ||
                    "公司股票主动终止上市申请" in title || "股票" in title && "终止上市" in title && "风险提示" in title)) return@mapNotNull null
            DelistingRisk(secid, announced, day, "巨潮公告·$aid", title, fetchedAtMs, announced)
        }
    }
}
