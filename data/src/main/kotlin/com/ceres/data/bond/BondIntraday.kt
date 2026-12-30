package com.ceres.data.bond
import com.ceres.data.units.FastDouble

import com.ceres.data.Bar
import com.ceres.data.Json
import com.ceres.data.Result
import com.ceres.data.TrendPoint
import com.ceres.data.tdx.TdxRepository


internal object BondIntraday {

    /**
     * 进程内复用一个连接：TDX 是长连接，每次详情页都重连会被服务器限速。
     *
     * `codeCacheDir` 也一并给上：转债分时虽然只要分时命令，但 `TdxRepository` 首次调用会先建
     * 代码表索引（用来把 113052 这类转债码映射到市场号）；没有目录就每次冷启重拉 33 页。
     */
    private val repo: TdxRepository by lazy {
        TdxRepository(
            codeCacheDir = com.ceres.data.eastmoney.EastmoneyRepository.defaultCacheDir()
                ?.let { java.io.File(it, "tdx-codes") },
        )
    }

    /**
     * 取当日分时。
     * @return 点列表（时间是 "HH:mm"）+ 来源说明（写进详情页小字）
     */
    suspend fun trends(bond: ConvertibleBond): Pair<List<TrendPoint>, String?> {

        val tdx = runCatching { repo.trends(bond.secid) }.getOrNull()
        if (tdx is Result.Ok && tdx.value.size > 10) {
            // TDX 的逐分钟行里没有日期（只有 HHmm），所以必须把"日期不可知"写在口径里：

            return fixAvg(tdx.value) to "分时：通达信 7709 逐分钟（不含 09:15-09:25 竞价段，日期不可知）"
        }
        val tdxErr = (tdx as? Result.Err)?.message

        // 2) 腾讯 minute/query（含 09:30 开盘竞价，实测沪深转债都有 242 点）
        val tx = tencent(bond.secid)
        if (tx.isNotEmpty()) {
            return tx to "分时：腾讯 minute（含 09:30 竞价成交）"
        }

        // 3) 东财 push2his 兜底（手机/家宽通常可用，机房 IP 会被拦）
        val em = push2his(bond.secid)
        if (em.isNotEmpty()) {
            return em to "分时：东财 push2his（含 09:30 竞价成交）"
        }
        val why = if (tdxErr != null) {
            "分时不可用（通达信：$tdxErr；腾讯与东财 push2his 均未返回）"
        } else {
            "分时不可用（通达信/腾讯/东财三个源都没返回数据）"
        }
        return emptyList<TrendPoint>() to why
    }


    private fun tencent(secid: String): List<TrendPoint> {
        val code = tencentCode(secid) ?: return emptyList()
        val url = "https://web.ifzq.gtimg.cn/appstock/app/minute/query?code=$code"
        val body = BondHttp.getWithRetry(url) ?: return emptyList()
        val node = Json.tryParse(body)?.path("data", code, "data") ?: return emptyList()
        val rows = node.path("data")?.asArray() ?: return emptyList()
        val rawDate = node.path("date")?.asStringOrNull() ?: ""

        val day = if (rawDate.length == 8) {
            "${rawDate.substring(0, 4)}-${rawDate.substring(4, 6)}-${rawDate.substring(6, 8)}"
        } else {
            ""
        }
        val out = ArrayList<TrendPoint>(rows.size)
        var cumVol = 0.0
        var cumPv = 0.0
        for (r in rows) {
            // "0930 131.500 143 188045.00" → 时间/价/量(手)/额
            val parts = r.asStringOrNull()?.trim()?.split(' ') ?: continue
            if (parts.size < 3) continue
            val hhmm = parts[0]
            if (hhmm.length != 4) continue
            val price = FastDouble.parse(parts[1]) ?: continue
            val vol = FastDouble.parse(parts[2]) ?: 0.0
            cumVol += vol
            cumPv += vol * price
            val avg = if (cumVol > 0) cumPv / cumVol else price
            out.add(
                TrendPoint(
                    time = "${hhmm.substring(0, 2)}:${hhmm.substring(2, 4)}",
                    price = price,
                    avg = avg,
                    volume = vol,
                    day = if (out.isEmpty()) day else "",
                )
            )
        }
        return out
    }

    /** "1.113052" → "sh113052"、"0.123194" → "sz123194"；其它形如 1.113050 之外的返回 null */
    internal fun tencentCode(secid: String): String? {
        val (market, code) = secid.split('.', limit = 2).let {
            if (it.size == 2) it[0] to it[1] else return null
        }
        if (code.isEmpty() || code.any { !it.isDigit() }) return null
        return when (market) {
            "1" -> "sh$code"
            "0" -> "sz$code"
            else -> null
        }
    }

    /**
     * 日 K 的最后兜底：通达信能取转债 K 线，但成交量单位是**百手**（1371.0 对应东财的 137147 手），
     * 返回前 ×100 换回手，上层就不用管源差异。amount 通达信不单独给，置 0。
     */
    suspend fun bars(bond: ConvertibleBond, limit: Int): List<Bar> {
        val r = runCatching { repo.bars(bond.secid, 101, limit) }.getOrNull()
        if (r !is Result.Ok) return emptyList()
        return r.value.map {
            // 通达信分时的 `volume` 是**百手**，这里 ×100 折成手；单位必须显式声明（B11）
            Bar(
                it.date, it.open, it.close, it.high, it.low, it.volume * 100.0, 0.0,
                volumeUnit = com.ceres.data.VolumeUnit.HANDS,
            )
        }
    }

    /** 按定义重算均价，顺手抹掉通达信 avg 的 ×100 脏值 */
    internal fun fixAvg(points: List<TrendPoint>): List<TrendPoint> {
        var cumVol = 0.0
        var cumPv = 0.0
        val out = ArrayList<TrendPoint>(points.size)
        for (p in points) {
            val v = if (p.volume > 0) p.volume else 0.0
            cumVol += v
            cumPv += v * p.price
            val avg = if (cumVol > 0) cumPv / cumVol else p.price
            out.add(TrendPoint(p.time, p.price, avg, v))
        }
        return out
    }

    private fun push2his(secid: String): List<TrendPoint> {
        val url = "https://push2his.eastmoney.com/api/qt/stock/trends2/get?secid=$secid&ndays=1&iscr=0" +
            "&fields1=f1,f2,f3,f4,f5,f6,f7,f8,f9,f10,f11,f12,f13&fields2=f51,f52,f53,f54,f55,f56,f57,f58"
        val body = BondHttp.getWithRetry(url, "https://quote.eastmoney.com/") ?: return emptyList()
        val rows = Json.tryParse(body)?.path("data", "trends")?.asArray() ?: return emptyList()
        val out = ArrayList<TrendPoint>(rows.size)
        for (r in rows) {
            val parts = r.asStringOrNull()?.split(',') ?: continue
            if (parts.size < 8) continue
            // "2026-11-20 09:30,open,close,high,low,vol手,amount,avg"
            out.add(
                TrendPoint(
                    time = parts[0].substringAfter(' ').take(5),
                    price = FastDouble.parse(parts[2]) ?: continue,
                    avg = FastDouble.parse(parts[7]) ?: 0.0,
                    volume = FastDouble.parse(parts[5]) ?: 0.0,
                )
            )
        }
        return out
    }
}
