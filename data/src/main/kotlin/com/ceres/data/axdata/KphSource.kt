package com.ceres.data.axdata

import com.ceres.data.units.Units

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.Result
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 开盘红（kph）数据源，移植自 AxData `adapters/kph/request.py`。
 *
 * 为什么值得移植：它是目前唯一能补**历史**涨停/跌停/连板天梯的免费源 —— 财联社只给当天。
 * 复盘（"昨天 28 家涨停，今天 30 家，情绪在扩散"）必须有历史，东财的涨停池也只有当天。
 *
 * 协议特点（跟别家都不一样，所以单独成文件）：
 * - 全部 **POST 表单** 到一个 `w1/api/index.php`，用 `a=`（动作）+ `c=`（控制器）两个参数选择接口；
 * - 必带一串固定 App 参数（PhoneOSNew/DeviceID/VerSion/Token/UserID/Red/apiv），少一个就返回 errcode 非 0；
 * - 今天的数据打 apphwshhq 域，历史数据打 apphis 域 —— 打错域会返回"无数据"而不是报错，很容易误判。
 * - 数据是**异构数组的数组**（每行长度不一、位置含义靠约定），没有字段名。下面每个下标都标了出处
 *   （AxData 的 `_parse_*_row` 用的同一套下标），改动时务必两处一起改。
 */
object KphSource {

    private const val REALTIME_URL = "https://apphwshhq.kaipanhong.com/w1/api/index.php"
    private const val HISTORY_URL = "https://apphis.kaipanhong.com/w1/api/index.php"

    /** App 端固定参数。DeviceID 是伪装的机型指纹，AxData 里写死同一个。 */
    private val BASE = linkedMapOf(
        "PhoneOSNew" to "1",
        "DeviceID" to "1a609dd6-b2b8-3bf9-ac40-a77581551454",
        "VerSion" to "6.0.6",
        "Token" to "0",
        "UserID" to "0",
        "Red" to "1",
        "apiv" to "w45",
    )

    private val CN_TZ: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

    // ---------------------------------------------------------------- 业务接口

    /**
     * 市场情绪（涨跌家数 / 涨停跌停 / 情绪描述 / 两市成交额）。
     *
     * [tradeDate] 传 null 表示"今天"（打实时域），传 yyyy-MM-dd 表示历史某日（打历史域）。
     * **口径**：这里 up/down 是全市场（SZJS/XDJS，实测 313/5236 与财联社 rise_num/fall_num 一致），
     * 与财联社那一路可以互相对照。
     */
    suspend fun emotion(tradeDate: String? = null): Result<MarketEmotion> = withContext(Dispatchers.IO) {
        val today = todayDash()
        val date = tradeDate ?: today
        val isToday = date == today
        val form = LinkedHashMap(BASE)
        form["a"] = if (isToday) "ZhangFuDetail" else "HisZhangFuDetail"
        form["c"] = if (isToday) "HomeDingPan" else "HisHomeDingPan"
        if (!isToday) form["Day"] = date
        val payload = post(if (isToday) REALTIME_URL else HISTORY_URL, form, "市场情绪")
            ?: return@withContext Result.Err("开盘红市场情绪：网络失败/errcode 非 0")
        val info = payload.child("info")
            ?: return@withContext Result.Err("开盘红市场情绪：payload 里没有 info")
        val limitUp = info.intOf("ZT")
        val realUp = info.intOf("SJZT")
        Result.Ok(
            MarketEmotion(
                source = "开盘红",
                date = date,
                limitUp = limitUp,
                limitDown = info.intOf("DT"),
                up = info.intOf("SZJS"),
                down = info.intOf("XDJS"),
                flat = info.intOf("0"),
                // 炸板 = 涨停家数 - 实封家数（收盘仍未打开）
                brokenBoard = (limitUp - realUp).coerceAtLeast(0),
                sentiment = info.str("sign"),

                totalAmount = Units.wanYuanToYuan(info.num("qscln")),
            ),
        )
    }

    /**
     * 历史涨停/跌停/风向标名单。
     *
     * @param kind "up"=涨停、"down"=跌停、"wind_vane"=风向标
     * @param tradeDate yyyy-MM-dd，**必须是历史日**（当天的用财联社涨停池，字段更全）
     *
     * 下标出处（AxData `_parse_limit_history_row`）：0 代码 1 名称 6 首封时间(epoch s)
     * 8 封单额 9 板数描述("首板"/"2连板") 10 连板数 11 题材 12 净流入 13 成交额
     * 14 涨幅或换手(源里口径不稳，这里不用) 15 总市值 16 行业 23 封单资金 26 板块 id。
     */
    suspend fun limitHistory(tradeDate: String, kind: String = "up", limit: Int = 50): Result<List<LimitUpStock>> =
        withContext(Dispatchers.IO) {
            val form = LinkedHashMap(BASE)
            form["a"] = "HisDaBanList"
            form["c"] = "HisHomeDingPan"
            form["Order"] = "1"
            form["st"] = limit.coerceIn(1, 100).toString()
            form["Index"] = "0"
            form["Is_st"] = "1"
            form["PidType"] = when (kind) {
                "down" -> "3"
                "wind_vane" -> "6"
                else -> "4"
            }
            form["Type"] = "6"
            form["FilterMotherboard"] = "0"
            form["Filter"] = "0"
            form["FilterTIB"] = "0"
            form["FilterGem"] = "0"
            form["Day"] = tradeDate
            val payload = post(HISTORY_URL, form, "涨停历史")
                ?: return@withContext Result.Err("开盘红涨停历史：网络失败/errcode 非 0")
            val rows = payload.child("list")?.asArray() ?: emptyList()
            if (rows.isEmpty()) return@withContext Result.Err("开盘红涨停历史：$tradeDate 没有数据")
            val out = ArrayList<LimitUpStock>(rows.size)
            for (row in rows) {
                val code = row.str(0)
                if (code.length != 6) continue
                out.add(
                    LimitUpStock(
                        code = code,
                        name = row.str(1),
                        reason = listOf(row.str(16), row.str(11)).filter { it.isNotEmpty() }.joinToString("|"),
                        time = formatTime(row.long(6) * 1000L, "HH:mm:ss"),
                        streak = row.int(10),

                        // 下标 23 是封单资金（同一只 1.4758e8，只有成交额的 85%，会随封单强度漂移）。
                        amount = row.num(13),
                        sealAmount = row.num(23),
                        industry = row.str(16),
                        source = "开盘红",
                    ),
                )
            }
            if (out.isEmpty()) Result.Err("开盘红涨停历史：解析后为空") else Result.Ok(out)
        }

    /**
     * 板块排行（金额/涨幅/振幅/净流入/换手/市值/成分数）。
     *
     * @param sectorType "selected"=精选板块、"industry"=行业、"region"=地域
     * @param tradeDate 必须给全（源不接受"最新"，实测传空返回空列表）
     */
    suspend fun sectorRank(
        tradeDate: String,
        sectorType: String = "industry",
        limit: Int = 50,
    ): Result<List<PlateHeat>> = withContext(Dispatchers.IO) {
        val zsType = when (sectorType) {
            "selected" -> "7"
            "region" -> "6"
            else -> "4"
        }
        val today = todayDash()
        val host = if (tradeDate == today) REALTIME_URL else HISTORY_URL
        val form = LinkedHashMap(BASE)
        form["a"] = "RealRankingInfo"
        form["c"] = "ZhiShuRanking"
        form["Order"] = "1"
        form["st"] = limit.coerceIn(1, 50).toString()
        form["Index"] = "0"
        form["Date"] = tradeDate
        // 精选板块(Type=7)走参数 1，行业/地域走 2 —— 抄自 AxData，实测传错返回空
        form["Type"] = if (zsType == "7") "1" else "2"
        form["ZSType"] = zsType
        val payload = post(host, form, "板块排行")
            ?: return@withContext Result.Err("开盘红板块排行：网络失败/errcode 非 0")
        val rows = payload.child("list")?.asArray() ?: emptyList()
        if (rows.isEmpty()) return@withContext Result.Err("开盘红板块排行：$tradeDate 没有数据")
        val out = rows.map { row ->
            PlateHeat(
                code = row.str(0),
                name = row.str(1),
                pct = row.num(3),
                // 下标 5 = 板块成交额（元）：2026-11-20 实测 保险 9.72e9、银行 4.51e10、元件 6.55e10。
                // 下标 2 是**成分股只数**（38/21/202），不是金额，所以绝不能塞进 amount。
                amount = row.num(5),
                heat = row.num(5),   // 与 amount 同列：开盘红没有独立热度值，保留仅为字段位置一致
                source = "开盘红",
            )
        }
        Result.Ok(out)
    }

    // ---------------------------------------------------------------- 内部

    private fun post(url: String, form: Map<String, String>, what: String): JsonValue? {
        val resp = AxHttp.postForm(
            url, form,
            referer = null,
            ua = "Dalvik/2.1.0 AxData/0.1",
            timeoutMs = 4_000,
        ) ?: return null
        if (resp.code !in 200..299) return null
        val json = Json.tryParse(resp.body) ?: return null
        val errcode = json.get("errcode")?.asStringOrNull() ?: json.get("errcode")?.toString()
        if (errcode != null && errcode != "0" && errcode != "") return null
        return json
    }

    private fun todayDash(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).apply { timeZone = CN_TZ }.format(Date())

    private fun formatTime(ms: Long, pattern: String): String {
        if (ms <= 0L) return ""
        return SimpleDateFormat(pattern, Locale.CHINA).apply { timeZone = CN_TZ }.format(Date(ms))
    }

    // 异构数组的安全取值：越界返回默认值，避免源那边少一列就崩
    private fun JsonValue.str(i: Int): String = asArray().getOrNull(i)?.asStringOrNull()?.trim() ?: ""
    private fun JsonValue.num(i: Int): Double = asArray().getOrNull(i)?.asDoubleOr(0.0) ?: 0.0
    private fun JsonValue.int(i: Int): Int = asArray().getOrNull(i)?.asIntOr(0) ?: 0
    private fun JsonValue.long(i: Int): Long = asArray().getOrNull(i)?.asLongOr(0L) ?: 0L
    private fun JsonValue.intOf(key: String): Int = get(key)?.asIntOr(0) ?: 0
    private fun JsonValue.num(key: String): Double = get(key)?.asDoubleOr(0.0) ?: 0.0
}
