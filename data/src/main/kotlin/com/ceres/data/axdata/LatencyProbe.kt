package com.ceres.data.axdata

import com.ceres.data.LatencySample
import com.ceres.data.tdx.TdxBodies
import com.ceres.data.tdx.TdxClient
import com.ceres.data.tdx.TdxCommand
import com.ceres.data.tdx.TdxParsers
import com.ceres.data.tdx.TdxMarket
import com.ceres.data.eastmoney.EmCircuit
import com.ceres.data.tdx.TdxServers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale


object LatencyProbe {

    private const val CACHE_MS = 30_000L

    /** 固定顺序：设置页的行序不能每次探测乱跳。 */
    val ORDER = listOf("tdx", "eastmoney", "tencent", "sina", "ths", "cls")

    private val NAMES = mapOf(
        "tdx" to "通达信",
        "eastmoney" to "东方财富",
        "tencent" to "腾讯财经",
        "sina" to "新浪财经",
        "ths" to "同花顺",
        "cls" to "财联社",
    )

    /** 每个源最近 LATENCY_WINDOW 次的耗时，0 表示这次失败。 */
    private val windows = HashMap<String, ArrayDeque<Int>>()

    /** 最近一次成功的绝对时间（epoch ms）。 */
    private val lastOkAt = HashMap<String, Long>()

    private val cacheLock = Any()
    private var cacheAt = 0L
    private var cacheValue: Map<String, LatencySample> = LinkedHashMap()

    /**
     * 探测全部源。命中 30 秒缓存直接返回（<1ms）；[force] 忽略缓存。
     *
     * 并发策略：六个源并行探，但每个都在 [NetGate] 的许可内，且各自有硬超时，
     * 所以最坏耗时 ≈ 单源超时（3s）而不是六源相加。
     */
    suspend fun probe(force: Boolean = false): Map<String, LatencySample> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!force) {
            synchronized(cacheLock) {
                if (cacheValue.isNotEmpty() && now - cacheAt < CACHE_MS) return@withContext cacheValue
            }
        }
        val results = coroutineScope {
            ORDER.map { id ->
                async(Dispatchers.IO) { id to measure(id) }
            }.map { it.await() }.toMap()
        }
        val samples = LinkedHashMap<String, LatencySample>(ORDER.size)
        for (id in ORDER) {
            val ms = results[id] ?: 0
            samples[id] = record(id, ms)
        }
        synchronized(cacheLock) {
            cacheValue = samples
            cacheAt = System.currentTimeMillis()
        }
        samples
    }

    /** 只探指定源（bench/排障用）。 */
    suspend fun probeOne(id: String): LatencySample = withContext(Dispatchers.IO) {
        val ms = measure(id) ?: 0
        record(id, ms)
    }

    /** 把一次结果写进窗口并生成样本。ms<=0 表示失败。 */
    private fun record(id: String, ms: Int): LatencySample = synchronized(windows) {
        val w = windows.getOrPut(id) { ArrayDeque(LatencySample.LATENCY_WINDOW) }
        if (w.size >= LatencySample.LATENCY_WINDOW) w.removeFirst()
        w.addLast(if (ms > 0) ms else 0)
        if (ms > 0) lastOkAt[id] = System.currentTimeMillis()
        val okSamples = w.filter { it > 0 }.sorted()
        val avg = if (okSamples.isEmpty()) 0 else okSamples.sum() / okSamples.size
        val p50 = if (okSamples.isEmpty()) 0 else okSamples[okSamples.size / 2]
        LatencySample(
            id = id,
            name = NAMES[id] ?: id,
            lastMs = if (ms > 0) ms else 0,
            avgMs = avg,
            p50Ms = p50,
            failRate = if (w.isEmpty()) 0.0 else (w.count { it <= 0 }.toDouble() / w.size),
            lastSuccessAt = lastOkAt[id] ?: 0L,
            ok = ms > 0,
            samples = w.size,


            note = if (ms > 0) "" else failureNote(id),
        )
    }


    private fun failureNote(id: String): String = when (id) {
        "tdx" -> "通达信服务器全部不可达（TCP 7709 连接失败或被防火墙拦截）"
        "eastmoney" -> if (runCatching { EmCircuit.isOpen() }.getOrDefault(false)) {
            "本机 IP 被 push2 的 WAF 拦（行情接口全线 RST），已熔断 30 秒后自动重试"
        } else {
            "本机 IP 被 push2 的 WAF 拦（行情接口全线 RST）；可用腾讯/新浪兜底"
        }
        "tencent" -> "qt.gtimg.cn 不可达（GBK 行情接口）"
        "sina" -> "hq.sinajs.cn 不可达（需带 Referer，被拒时会 403）"
        "ths" -> "d.10jqka.com.cn 不可达（被限流时返回空串）"
        "cls" -> "api3.cls.cn 不可达（App 动态签名接口，签名错会 errno=10012）"
        else -> ""
    }

    /** 真正打一次网络，返回耗时毫秒；失败返回 null。 */
    private suspend fun measure(id: String): Int? {
        val started = System.nanoTime()
        val ok = try {
            when (id) {
                "tdx" -> probeTdx()
                "eastmoney" -> probeEastmoney()
                "tencent" -> probeTencent()
                "sina" -> probeSina()
                "ths" -> probeThs()
                "cls" -> probeCls()
                else -> false
            }
        } catch (e: Exception) {
            NetGate.noteHttpError("probe:$id", e)
            false
        }
        if (!ok) return null
        return ((System.nanoTime() - started) / 1_000_000).toInt()
    }

    /**
     * 通达信：新建一个客户端（不复用仓库里的长连接，否则测的是内存往返而不是网络），
     * 走 连接 → 握手(0x000D) → security_count(0x044E) 三步，成功即视为可达。
     */
    private suspend fun probeTdx(): Boolean = withContext(Dispatchers.IO) {
        val client = TdxClient(TdxServers.DEFAULT, timeoutMs = 2_500)
        try {
            val count = client.request(TdxCommand.SECURITY_COUNT, TdxBodies.securityCount(TdxMarket.SH)) { p ->
                TdxParsers.parseSecurityCount(p)
            }
            count > 0
        } catch (e: Exception) {
            NetGate.noteHttpError("probe:tdx", e)
            false
        } finally {
            client.close()
        }
    }

    /** 东财 push2：只要一行上证指数，字段越少越好 —— 测的是链路不是服务器算力。 */
    private fun probeEastmoney(): Boolean {
        val url = "https://push2.eastmoney.com/api/qt/ulist.np/get?fltt=2&fields=f12,f14,f2&secids=1.000001"
        val r = AxHttp.get(url, referer = "https://quote.eastmoney.com/", timeoutMs = 2_500)
        return r != null && r.code == 200 && r.body.contains("000001")
    }

    /** 腾讯：GBK 文本行情，返回 v_sh600519="1~贵州茅台~600519~... 认 v_sh600519 即可。 */
    private fun probeTencent(): Boolean {
        val r = AxHttp.get("http://qt.gtimg.cn/q=sh600519", referer = "http://gu.qq.com/", charset = "GBK", timeoutMs = 2_500)
        return r != null && r.body.contains("v_sh600519")
    }

    /** 新浪：必须带 Referer，否则 403。 */
    private fun probeSina(): Boolean {
        val r = AxHttp.get(
            "https://hq.sinajs.cn/list=sh600519",
            referer = "https://finance.sina.com.cn/",
            charset = "GBK",
            timeoutMs = 2_500,
        )
        return r != null && r.body.contains("sh600519")
    }

    /** 同花顺：日线 today.js，纯 JS 赋值，比它们的 JSON 接口轻。 */
    private fun probeThs(): Boolean {
        val r = AxHttp.get(
            "https://d.10jqka.com.cn/v6/line/hs_600519/01/today.js",
            referer = "https://stockpage.10jqka.com.cn/600519/",
            charset = "GBK",
            timeoutMs = 2_500,
        )
        return r != null && r.body.contains("600519")
    }

    /** 财联社：电报列表 rn=1，用 App 动态签名（见 ClsSource.signedAppUrl）。 */
    private fun probeCls(): Boolean {
        val url = ClsSource.rollUrl(limit = 1)
        val r = AxHttp.get(url, referer = "https://www.cls.cn/", ua = AxHttp.UA_OKHTTP, timeoutMs = 2_500)
        return r != null && r.body.contains("\"roll_data\"")
    }

    /** 供 bench 打印：把窗口清空，避免上一轮的慢样本污染对照实验。 */
    fun reset() = synchronized(windows) {
        windows.clear()
        lastOkAt.clear()
        synchronized(cacheLock) {
            cacheAt = 0L
            cacheValue = LinkedHashMap()
        }
    }

    fun format(s: LatencySample): String {
        val t = if (s.lastSuccessAt <= 0L) "—" else
            SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date(s.lastSuccessAt))
        return "${s.name}(${s.id}) last=${s.lastMs}ms avg=${s.avgMs}ms p50=${s.p50Ms}ms " +
            "fail=${"%.0f".format(s.failRate * 100)}% n=${s.samples} ok=${s.ok} at=$t"
    }
}
