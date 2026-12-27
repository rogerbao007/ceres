package com.ceres.data.fund

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.perf.Pools
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL


object FundSource {

    const val BASE = "https://api.xiaobeiyangji.com/yangji-api/api"

    private const val TIMEOUT_MS = 12_000
    private const val UA = "okhttp/4.9.0"


    class FundApiError(message: String) : Exception(message)

    /**
     * `POST path`，返回**整棵 JSON**（已判过业务错误）。
     *
     * 为什么不直接返回 `data`：不同接口的外层形状不一样 —— 详情/净值在 `data` 里，
     * 而 `/get-hot-fund`、`/get-quote` 直接用 `list`（实测：`{"list":[…]}`，没有 `data` 层）。
     * 在这一层强行挑一个字段会让调用方瞎猜，所以只负责"发请求 + 判业务错"，形状交给 [dataOf]。
     */
    suspend fun post(path: String, body: String = "{}"): JsonValue = withContext(Pools.net) {
        val url = BASE + path
        val t0 = System.nanoTime()
        var bytes = 0
        var ok = false
        try {
            val text = postRaw(url, body) { bytes = it }
            val json = runCatching { Json.parse(text) }.getOrElse {
                throw FundApiError("基金接口返回的不是 JSON（${path}）")
            }
            // 业务错误：{"data":{"code":500,"msg":"输入内容为空"},"msg":"请求成功","code":200}
            // 只有**内层** data.code 才算失败；外层 code 恒 200，不代表业务成功。
            //
            // 判据必须是"内层 code 是数字且 ≥400"，不能是"内层有 code 字段"：
            // 详情类接口的 `data.code` 就是**基金代码**（`"161725"` 字符串），把它当业务错误
            // 会让所有正常请求都变成 `未知错误`（本轮探针就是这么被抓出来的，11/13 → 修完 13/13）。
            val bizCode = json.path("data", "code")
            if (bizCode is JsonValue.Num && bizCode.toLongOr(0) >= 400) {
                val msg = json.path("data", "msg")?.asStringOrNull() ?: "未知错误"
                throw FundApiError(msg)
            }
            ok = true
            // 基金走自有客户端（小倍养基），不经闸门 → 闸门不会为它记数，腿表上恒「未使用」。
            // 与同花顺同一套补法：成功记 ok + 分子，失败在下面的 catch 里记 fail。
            // 数据集是固定的 FUND（基金仓库只有这一条数据集，不存在猜错的可能）。
            com.ceres.data.gate.SourceScheduler.noteDatasetStats(
                "xiaobeiyangji", "FUND", true, (System.nanoTime() - t0) / 1_000_000,
            )
            com.ceres.data.gate.SourceScheduler.noteLegWin("xiaobeiyangji", "FUND")
            json
        } finally {
            val spentMs = (System.nanoTime() - t0) / 1_000_000
            if (!ok) {
                com.ceres.data.gate.SourceScheduler.noteDatasetStats("xiaobeiyangji", "FUND", false, spentMs)
            }
            if (RuntimeLog.enabled) {
                RuntimeLog.event(RuntimeLog.Kind.NET, "fund$path", "", spentMs, bytes, ok)
            }
        }
    }

    /**
     * 取 `data`（详情/净值类接口），没有就报错 —— 与 `list` 类接口区分开，
     * 免得把一个"形状不对"的响应当成"没有数据"（那是两种不同的错，修法也不同）。
     */
    fun dataOf(root: JsonValue, path: String): JsonValue =
        root["data"] ?: throw FundApiError("基金接口没有 data 字段（$path）")

    /**
     * 自有客户端腿的统一记账包装（G-07）：`fund-eastmoney`（天天基金静态页）与 `pingzhong`（历史净值大 JS）
     * 走 `Em.httpGet` 直连、不经闸门，闸门不会替它们记数，腿表上就会恒「未使用」。
     *
     * 口径与 [post] 的 `xiaobeiyangji` 一致：成功（返回值非 null）= `noteDatasetStats(ok=true)` + `noteLegWin`，
     * 失败/异常 = 只记 fail；数据集固定 `FUND`。
     */
    fun <T> recordSelfLeg(src: String, dataset: String = "FUND", block: () -> T): T {
        val t0 = System.currentTimeMillis()
        var ok = false
        try {
            val r = block()
            ok = r != null
            return r
        } finally {
            val ms = System.currentTimeMillis() - t0
            com.ceres.data.gate.SourceScheduler.noteDatasetStats(src, dataset, ok, ms)
            if (ok) com.ceres.data.gate.SourceScheduler.noteLegWin(src, dataset)
        }
    }

    private fun postRaw(url: String, body: String, onBytes: (Int) -> Unit): String {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", UA)
            }
            val payload = body.toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(payload.size)
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            // HTTP 恒 200，但真出现非 200（网关/证书问题）也要说清楚，不当成"空数据"
            val stream: InputStream = if (code in 200..299) conn.inputStream else conn.errorStream
                ?: throw FundApiError("基金接口 HTTP $code")
            val text = stream.use { it.readBytes() }
            onBytes(text.size)
            if (code !in 200..299) {
                throw FundApiError("基金接口 HTTP $code（${text.toString(Charsets.UTF_8).take(80)}）")
            }
            text.toString(Charsets.UTF_8)
        } finally {
            conn?.disconnect()
        }
    }
}
