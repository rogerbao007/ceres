package com.ceres.data.fund
import com.ceres.data.units.FastDouble

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.eastmoney.Em


object PingzhongData {

    /** 排名点：`date` = yyyy-MM-dd，`rank` = 名次（1 最好），`total` = 同类只数。 */
    data class RankPoint(val date: String, val rank: Int, val total: Int)

    /** 规模点：`date` = 季报截止日，`scaleYi` = 净资产（亿元），`momPct` = 环比 %（首期为 null）。 */
    data class ScalePoint(val date: String, val scaleYi: Double, val momPct: Double? = null)

    /** 排名最多留多少个点（一天一个，一年 ~245；画全历史没意义，UI 只要"最近一年怎么排的"）。 */
    const val MAX_RANK_POINTS = 250

    /** 规模最多留几期（季报，8 期 = 两年）。 */
    const val MAX_SCALE_POINTS = 8

    fun urlOf(code: String): String = "https://fund.eastmoney.com/pingzhongdata/$code.js"

    /** 拉整份 js（315KB 量级）；失败返回 null —— 档案数据是"锦上添花"，不该让详情页失败。 */
    fun fetch(code: String): String? = FundSource.recordSelfLeg("pingzhong") {
        runCatching {
            Em.httpGet(urlOf(code), timeoutMs = 15_000, referer = "https://fund.eastmoney.com/")
        }.getOrNull()
    }

    /**
     * 从整份 js 里抠出 `名称 = <json>` 的那段。
     *
     * 不能直接 `Json.parse` 整份：js 里是 `var Data_netWorthTrend = [...];` 这样的赋值语句，
     * 还有函数与注释。这里按"`名称` 后面第一个 `[` / `{` 到与之配平的括号"截取 —— 字符串里的
     * 括号要跳过（规模里 `mom` 是 `"4.21%"`，没有括号，但净值里可能有别的 JS 片段）。
     */
    fun block(js: String, name: String): JsonValue? {
        val at = js.indexOf(name)
        if (at < 0) return null
        val start = js.indexOfFirst(js, at + name.length) { it == '[' || it == '{' }
        if (start < 0) return null
        val open = js[start]
        val close = if (open == '[') ']' else '}'
        var depth = 0
        var inStr = false
        var esc = false
        var i = start
        while (i < js.length) {
            val c = js[i]
            when {
                esc -> esc = false
                inStr && c == '\\' -> esc = true
                c == '"' -> inStr = !inStr
                inStr -> Unit
                c == open -> depth++
                c == close -> {
                    depth--
                    if (depth == 0) return Json.tryParse(js.substring(start, i + 1))
                }
            }
            i++
        }
        return null
    }

    private fun String.indexOfFirst(s: String, from: Int, pred: (Char) -> Boolean): Int {
        var i = from
        while (i < s.length) { if (pred(s[i])) return i; i++ }
        return -1
    }

    /** 排名序列（旧 → 新），截到 [MAX_RANK_POINTS]。 */
    fun parseRank(js: String): List<RankPoint> {
        val arr = block(js, "Data_rateInSimilarType")?.asArray() ?: return emptyList()
        val out = ArrayList<RankPoint>(arr.size)
        for (v in arr) {
            val o = v as? JsonValue.Obj ?: continue
            val ts = o.num("x").toLong()
            val rank = o.num("y").toInt()
            val total = o.num("sc").toInt()
            // 名次 <= 0 或分母 <= 0 是脏行（源偶尔给 0），丢掉比画成"第 0 名"好
            if (ts <= 0L || rank <= 0 || total <= 0) continue
            out.add(RankPoint(dateOf(ts), rank, total))
        }
        return if (out.size <= MAX_RANK_POINTS) out else out.subList(out.size - MAX_RANK_POINTS, out.size)
    }

    /** 规模序列（旧 → 新），截到 [MAX_SCALE_POINTS]。 */
    fun parseScale(js: String): List<ScalePoint> {
        val root = block(js, "Data_fluctuationScale") as? JsonValue.Obj ?: return emptyList()
        val cats = root.get("categories")?.asArray() ?: return emptyList()
        val series = root.get("series")?.asArray() ?: return emptyList()
        val out = ArrayList<ScalePoint>(cats.size)
        for (i in cats.indices) {
            val date = cats[i].asStringOrNull()?.take(10) ?: continue
            val s = series.getOrNull(i) as? JsonValue.Obj ?: continue
            val yi = s.num("y")
            if (yi <= 0.0) continue
            val mom = FastDouble.parse(s.str("mom").removeSuffix("%"))
            out.add(ScalePoint(date, yi, mom))
        }
        return if (out.size <= MAX_SCALE_POINTS) out else out.subList(out.size - MAX_SCALE_POINTS, out.size)
    }

    /** 毫秒时间戳 → `yyyy-MM-dd`（Asia/Shanghai；别用 UTC，日界会差一天）。 */
    private fun dateOf(ms: Long): String {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
        return fmt.format(java.util.Date(ms))
    }

    // ---------------------------------------------------------------- 资产配置 / 经理 / 累计收益 / 评价

    /** 季报资产配置：占比是**占净值百分数**，`netAssetsYi` 是**亿元**（可能为 null）。 */
    data class AssetPoint(
        val date: String,
        val stockPct: Double?,
        val bondPct: Double?,
        val cashPct: Double?,
        val netAssetsYi: Double? = null,
    )

    /** 基金经理。`tenureReturnPct` 是源给的**任期收益**（%），`powerAvr` 与 `powerScores` 是五维评分。 */
    data class Manager(
        val id: String,
        val name: String,
        /** 源给的星级 0–5（0 = 没评）。 */
        val star: Int = 0,
        /** 原文 `14年又60天`（不解析成天数：源的口径是"任职年限"，不是"任职天数"）。 */
        val workTime: String = "",
        /** 原文 `293.07亿(3只基金)`（管理规模，含其它基金，**不是本基金规模**）。 */
        val fundSize: String = "",
        val tenureReturnPct: Double? = null,
        /** `power.avr` 原文是字符串（`暂无数据` 也会出现），非数字时给 null。 */
        val powerAvr: Double? = null,
        val powerScores: List<Pair<String, Double>> = emptyList(),
    )

    /** 累计收益曲线的一点（%）；`peerPct` 是同类平均。 */
    data class CumPoint(val date: String, val fundPct: Double, val peerPct: Double?)

    /** 五维评价；`data` 里的 null 已被剔掉（没评分就是没评分，不画 0 分）。 */
    data class Evaluation(val avr: Double?, val items: List<Pair<String, Double>>)

    const val MAX_CUM_POINTS = 250
    const val MAX_ASSET_POINTS = 12

    /** 资产配置（旧 → 新，最多 12 期 = 三年季报）。 */
    fun parseAssetAllocation(js: String): List<AssetPoint> {
        val root = block(js, "Data_assetAllocation") as? JsonValue.Obj ?: return emptyList()
        val cats = root.get("categories")?.asArray() ?: return emptyList()
        val series = root.get("series")?.asArray() ?: return emptyList()
        // 按 name 建索引：源少给某一列时下标会整体错位，按下标取会把"债券占比"写成"现金占比"
        val byName = HashMap<String, List<JsonValue>>()
        for (s in series) {
            val o = s as? JsonValue.Obj ?: continue
            val n = o.str("name")
            if (n.isNotEmpty()) byName[n] = o.get("data")?.asArray() ?: emptyList()
        }
        fun at(name: String, i: Int): Double? {
            val v = byName[name]?.getOrNull(i) ?: return null
            val d = v.asDoubleOr(Double.NaN)
            return if (d.isNaN()) null else d
        }
        val out = ArrayList<AssetPoint>(cats.size)
        for (i in cats.indices) {
            val date = cats[i].asStringOrNull()?.take(10) ?: continue
            out.add(
                AssetPoint(
                    date = date,
                    stockPct = at("股票占净比", i),
                    bondPct = at("债券占净比", i),
                    cashPct = at("现金占净比", i),
                    netAssetsYi = at("净资产", i),
                )
            )
        }
        return if (out.size <= MAX_ASSET_POINTS) out else out.subList(out.size - MAX_ASSET_POINTS, out.size)
    }

    /** 现任（第一个）+ 历任经理。空数组 = 源没给（不是"没有经理"）。 */
    fun parseManagers(js: String): List<Manager> {
        val arr = block(js, "Data_currentFundManager")?.asArray() ?: return emptyList()
        val out = ArrayList<Manager>(arr.size)
        for (v in arr) {
            val o = v as? JsonValue.Obj ?: continue
            val id = o.str("id")
            val name = o.str("name")
            if (id.isEmpty() || name.isEmpty()) continue
            val power = o.get("power") as? JsonValue.Obj
            val cats = power?.get("categories")?.asArray() ?: emptyList()
            val vals = power?.get("data")?.asArray() ?: emptyList()
            val scores = ArrayList<Pair<String, Double>>(cats.size)
            for (i in cats.indices) {
                val d = vals.getOrNull(i)?.asDoubleOr(Double.NaN) ?: continue
                if (d.isNaN()) continue
                scores.add((cats[i].asStringOrNull() ?: "维度${i + 1}") to d)
            }
            // 任期收益：profit.series[0].data[0].y（三列依次是 任期收益 / 同类平均 / 沪深300）
            val profit = o.get("profit") as? JsonValue.Obj
            val firstSeries = profit?.get("series")?.asArray()?.firstOrNull() as? JsonValue.Obj
            val tenure = firstSeries?.get("data")?.asArray()?.firstOrNull()?.get("y")?.asDoubleOr(Double.NaN)
            out.add(
                Manager(
                    id = id,
                    name = name,
                    star = o.num("star").toInt(),
                    workTime = o.str("workTime"),
                    fundSize = o.str("fundSize"),
                    tenureReturnPct = tenure?.takeIf { !it.isNaN() },
                    powerAvr = FastDouble.parse(power?.str("avr")),
                    powerScores = scores,
                )
            )
        }
        return out
    }

    /** 累计收益（本基金 + 同类平均），旧 → 新，最多 250 点。 */
    fun parseCumulative(js: String): List<CumPoint> {
        val arr = block(js, "Data_grandTotal")?.asArray() ?: return emptyList()
        var fund: Map<Long, Double> = emptyMap()
        var peer: Map<Long, Double> = emptyMap()
        for (v in arr) {
            val o = v as? JsonValue.Obj ?: continue
            val name = o.str("name")
            val rows = o.get("data")?.asArray() ?: continue
            val m = HashMap<Long, Double>(rows.size)
            for (r in rows) {
                val pair = r.asArray() ?: continue
                val ts = pair.getOrNull(0)?.asDoubleOr(0.0)?.toLong() ?: continue
                val pct = pair.getOrNull(1)?.asDoubleOr(Double.NaN) ?: continue
                if (ts <= 0L || pct.isNaN()) continue
                m[ts] = pct
            }
            when (name) {
                "同类平均" -> peer = m
                else -> if (fund.isEmpty() && name.isNotEmpty()) fund = m   // 第一条是真名（基金名）
            }
        }
        if (fund.isEmpty()) return emptyList()
        val keys = fund.keys.sorted()
        val out = ArrayList<CumPoint>(keys.size)
        for (k in keys) out.add(CumPoint(dateOf(k), fund[k] ?: continue, peer[k]))
        return if (out.size <= MAX_CUM_POINTS) out else out.subList(out.size - MAX_CUM_POINTS, out.size)
    }

    /** 五维评价。 */
    fun parseEvaluation(js: String): Evaluation? {
        val o = block(js, "Data_performanceEvaluation") as? JsonValue.Obj ?: return null
        val cats = o.get("categories")?.asArray() ?: return null
        val vals = o.get("data")?.asArray() ?: return null
        val items = ArrayList<Pair<String, Double>>(cats.size)
        for (i in cats.indices) {
            val d = vals.getOrNull(i)?.asDoubleOr(Double.NaN) ?: continue
            if (d.isNaN()) continue
            items.add((cats[i].asStringOrNull() ?: "维度${i + 1}") to d)
        }
        if (items.isEmpty()) return null
        return Evaluation(avr = FastDouble.parse(o.str("avr")), items = items)
    }

    /** 一次性把两块都解析出来（探针与仓库共用，避免两处各写一遍）。 */
    fun parse(js: String): Pair<List<RankPoint>, List<ScalePoint>> {
        val r = runCatching { parseRank(js) }.getOrElse {
            RuntimeLog.warn("fund", "同类排名解析失败：${it.javaClass.simpleName}")
            emptyList()
        }
        val s = runCatching { parseScale(js) }.getOrElse {
            RuntimeLog.warn("fund", "规模变动解析失败：${it.javaClass.simpleName}")
            emptyList()
        }
        return r to s
    }
}
