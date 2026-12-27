package com.ceres.data.tushare


object TushareBudget {

    /** 单个接口的额度。 */
    data class ApiBudget(
        val api: String,
        /** 两次调用之间的最小间隔（毫秒）。 */
        val minIntervalMs: Long,
        /** 允许连发几条（`daily` 实测 6 秒内 3 连打都过，给 2 留余量）。 */
        val burst: Int,
        /** 撞限流后按多久记冷却。 */
        val cooldownMs: Long,
        /** 永久不可用（无权限），重试没有意义。 */
        val permanentlyBlocked: Boolean = false,
        /** 人能读的说明，直接拿去写 UI 文案。 */
        val note: String = "",
    )

    private const val HOUR = 3_600_000L
    private const val MINUTE = 60_000L


    val ALL: Map<String, ApiBudget> = listOf(
        // 宽松档：日线是唯一能连续查的接口，也是我们唯一会批量用的接口（建库/回补）
        ApiBudget("daily", minIntervalMs = 5_000L, burst = 2, cooldownMs = MINUTE, note = "额度宽松（实测 3 连打通过），建库/日线回补用它"),
        ApiBudget("index_daily", minIntervalMs = HOUR, burst = 1, cooldownMs = HOUR, note = "1 次/小时"),
        ApiBudget("daily_basic", minIntervalMs = HOUR, burst = 1, cooldownMs = HOUR, note = "1 次/小时（补 PE/股息率/市值，每日一次即可）"),
        ApiBudget("adj_factor", minIntervalMs = HOUR, burst = 1, cooldownMs = HOUR, note = "1 次/小时（复权因子，建库时顺带取）"),
        ApiBudget("hk_daily", minIntervalMs = HOUR, burst = 1, cooldownMs = HOUR, note = "1 次/小时"),
        ApiBudget("us_daily", minIntervalMs = HOUR, burst = 1, cooldownMs = HOUR, note = "1 次/小时"),
        ApiBudget("stock_basic", minIntervalMs = HOUR, burst = 1, cooldownMs = HOUR, note = "1 次/小时（**不要**拿它当 token 探针）"),
        ApiBudget("trade_cal", minIntervalMs = HOUR, burst = 1, cooldownMs = HOUR, note = "1 次/小时；日历优先走深交所月历"),
        ApiBudget("stk_limit", minIntervalMs = Long.MAX_VALUE, burst = 0, cooldownMs = Long.MAX_VALUE, permanentlyBlocked = true, note = "无接口权限（涨跌停价走 TDX/腾讯）"),
    ).associateBy { it.api }

    /** 没登记过的接口：按最保守的 1 次/小时处理，宁可少用也不要打光额度。 */
    private val FALLBACK = ApiBudget("(unknown)", minIntervalMs = HOUR, burst = 1, cooldownMs = HOUR, note = "未登记接口，按 1 次/小时保守处理")

    fun of(api: String): ApiBudget = ALL[api] ?: FALLBACK

    /** 每个接口"下次可用时间"（毫秒时间戳）；0 表示现在就能用。运行时状态，进程内。 */
    private val nextAllowed = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 磁盘状态是否已加载（首次访问时懒加载，别在构造函数里碰文件系统）。 */
    @Volatile
    private var loaded = false


    private fun cooldownFile(): java.io.File? {
        val dir = try {
            com.ceres.data.eastmoney.EastmoneyRepository.defaultCacheDir()
        } catch (t: Throwable) {
            null
        } ?: return null
        val d = java.io.File(dir, "tushare")
        if (!d.isDirectory && !d.mkdirs()) return null
        return java.io.File(d, "cooldowns.json")
    }

    @Synchronized
    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val f = cooldownFile() ?: return
        if (!f.isFile) return
        val root = runCatching { com.ceres.data.Json.parse(f.readText()) }.getOrNull() ?: return
        val now = System.currentTimeMillis()
        val obj = runCatching { root.asObject() }.getOrDefault(emptyMap())
        for ((api, v) in obj) {
            val until = v.asLongOr(0L)
            // 过期或明显是脏数据（超过 1 天）就别恢复，免得一次时钟异常把接口永久封住
            if (until > now && until - now <= 24L * 3_600_000L) nextAllowed[api] = until
        }
    }

    @Synchronized
    private fun persist() {
        val f = cooldownFile() ?: return
        val now = System.currentTimeMillis()
        val live = nextAllowed.entries.filter { it.value > now }
        val sb = StringBuilder(128)
        sb.append('{')
        live.forEachIndexed { i, e ->
            if (i > 0) sb.append(',')
            sb.append('"').append(e.key).append("\":").append(e.value)
        }
        sb.append('}')
        runCatching { f.writeText(sb.toString()) }
    }

    /**
     * 现在能不能调。返回 0 = 可以；返回 >0 = 还要等这么多毫秒。
     *
     * 永久不可用的接口返回 [Long.MAX_VALUE]（调用方据此立刻给"无权限"文案，别当成"网络问题"重试）。
     */
    fun waitMs(api: String): Long {
        ensureLoaded()
        val b = of(api)
        if (b.permanentlyBlocked) return Long.MAX_VALUE
        val at = nextAllowed[api] ?: return 0L
        val left = at - System.currentTimeMillis()
        return if (left > 0) left else 0L
    }

    /** 成功调用后登记"最小间隔"。 */
    fun noteUsed(api: String, nowMs: Long = System.currentTimeMillis()) {
        val b = of(api)
        if (b.permanentlyBlocked) return
        nextAllowed[api] = nowMs + b.minIntervalMs
    }

    /** 撞限流：按接口记冷却，`hourly=true` 用 1 小时，否则用表里的（`daily` 是 1 分钟）。 */
    fun noteRateLimited(api: String, hourly: Boolean, nowMs: Long = System.currentTimeMillis()) {
        ensureLoaded()
        val b = of(api)
        nextAllowed[api] = nowMs + if (hourly) HOUR else maxOf(b.cooldownMs, MINUTE)
        persist()
    }


    fun describeWait(api: String, wait: Long = waitMs(api)): String {
        val b = of(api)
        if (b.permanentlyBlocked) return "$api 无接口权限（不是限流），不会重试"
        if (wait <= 0L) return "$api 现在可用"
        val at = System.currentTimeMillis() + wait
        val hhmm = java.time.Instant.ofEpochMilli(at)
            .atZone(java.time.ZoneId.of("Asia/Shanghai"))
            .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
        val every = if (b.minIntervalMs >= HOUR) "每小时只能查 1 次" else "最小间隔 ${b.minIntervalMs / 1000}s"
        return "$api $every，下次可用 $hhmm"
    }


    fun reset() {
        nextAllowed.clear()
        loaded = true   // 清空后不要再用磁盘把旧数据盖回来
        runCatching { cooldownFile()?.delete() }
    }

    /** 给探针/文档用的表：`api → 说明`。 */
    fun table(): List<ApiBudget> = ALL.values.toList()
}
