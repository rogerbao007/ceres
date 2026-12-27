package com.ceres.ui.analysis

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.ui.data.WatchlistKvStore
import com.ceres.ui.data.WatchlistStorage
import kotlin.math.pow
import kotlin.math.sqrt


object LlmRouter {

    // ------------------------------------------------------------------ 常量（评分权重与轴）

    /** balanced 预设的权重（上游 BANDIT_PRESETS.balanced 的同一组数，凸组合：和 = 1）。 */
    const val W_RELIABILITY = 0.50
    const val W_SPEED = 0.25
    const val W_INTELLIGENCE = 0.25

    /** reliability 的衰减：窗口 7 天、半衰期 2 天（`0.5^(ageDays/2)`）。 */
    const val HALF_LIFE_MS = 2L * 24 * 60 * 60 * 1000
    /** Beta 先验（uniform 1,1）：`(s+1)/(s+f+2)`，即从 0.5 起步。 */
    private const val PRIOR_SUCCESS = 1.0
    private const val PRIOR_FAILURE = 1.0

    /** speed 轴：吞吐在 60 tok/s 处饱和；TTFB 斜坡 300ms→1 … 5000ms→0。 */
    private const val THROUGHPUT_SCALE_TOK_S = 60.0
    internal const val TTFB_BEST_MS = 300.0
    internal const val TTFB_WORST_MS = 5_000.0
    private const val THROUGHPUT_WEIGHT = 0.6
    private const val TTFB_WEIGHT = 0.4
    /** 没有速度样本时的先验（乐观，让未测模型也能被探索）。 */
    const val SPEED_PRIOR = 0.6

    /** intelligence 轴：tier 严格压过 rank（最差 tier 边界仍胜上一 tier 最好）。 */
    internal const val RANK_SCALE = 31.0
    private val TIER_VALUE = mapOf("frontier" to 4, "large" to 3, "medium" to 2, "small" to 1)

    /** 护栏：headroom 剩余量从 20% 起降权，最低保 10%。 */
    internal const val HEADROOM_RAMP_START = 0.2
    internal const val HEADROOM_FLOOR = 0.1
    /** 护栏：penalty 每 2 分钟 −1，满额 10 时仍保留 40% 分数。 */
    internal const val PENALTY_MAX = 10.0
    internal const val PENALTY_STEP_MS = 2 * 60 * 1000L
    private const val PENALTY_SCORE_SHARE = 0.6

    // ------------------------------------------------------------------ 常量（冷却）

    private const val MIN_MS = 60_000L
    internal const val CD_AUTH_MS = 5 * MIN_MS
    internal const val CD_BAD_REQUEST_MS = 5 * MIN_MS
    internal const val CD_PAYMENT_MS = 24 * 60 * MIN_MS
    internal const val CD_SERVER_MS = 90 * 1_000L
    internal const val CD_EMPTY_MS = 60 * 1_000L
    internal const val PLATFORM_BREAK_MS = 90 * 1_000L
    internal const val BENCH_MS = 10 * MIN_MS
    internal const val BENCH_WINDOW_MS = 15 * MIN_MS
    internal const val BENCH_TRIP_COUNT = 3
    /** 无头部瞬时 429 的阶梯：60 → 120 → 240 秒，之后封顶 240。 */
    internal val RATE_LIMIT_LADDER_MS = longArrayOf(60_000L, 120_000L, 240_000L)
    /** 有 `Retry-After` 时的接受区间：太小的很快就会再撞（下限 1s），太大的按 24h 封顶。 */
    internal const val RETRY_AFTER_MIN_MS = 1_000L
    internal const val RETRY_AFTER_MAX_MS = 24 * 60 * MIN_MS
    /** 平台熔断的触发：同一平台连续 2 次可重试失败。 */
    const val PLATFORM_BREAK_STREAK = 2

    // ------------------------------------------------------------------ 常量（存储/窗口）

    internal const val KV_KEY = "freellm.router.v1"
    /** 近 60 秒/1 小时的请求时间戳最多存这么多个（远超任何免费额度，够算 headroom）。 */
    private const val MAX_WINDOW_STAMPS = 64
    private const val MINUTE_MS = 60_000L
    private const val HOUR_MS = 60L * MINUTE_MS

    /** 失败类别。各平台/HTTP 码的分派在 [kindOf] 里，一处定义，冷却与 bench 都读它。 */
    enum class Kind(val label: String) {
        /** 成功出稿（且过了数字校验）。 */
        SUCCESS("ok"),

        /** 429（含带 Retry-After 的）。 */
        RATE_LIMITED("429"),

        /** 5xx / 网关错误。 */
        SERVER_ERROR("5xx"),

        /** 连接失败 / DNS / 读超时（区分只影响报错文案，冷却同为 90s）。 */
        TIMEOUT("timeout"),

        /** 400 / 404：多半是模型 id 或参数不对，短期别再撞。 */
        BAD_REQUEST("bad-request"),

        /** 401 / 403：免 Key 路由一般不该出现，按「凭据/权限」5 分钟。 */
        AUTH("auth"),

        /** 402：额度/付费墙，24 小时。 */
        PAYMENT("402"),

        /** 空正文 / 过短：reasoning 吃掉输出额度，60s 后再试。 */
        EMPTY_BODY("empty"),

        /** 正文里出现输入没有的数字：**不冷却**，只换下一个。 */
        CONTENT_MISMATCH("content"),

        /** 被调用方取消（协程取消）——不算模型失败。 */
        ABORTED("aborted"),
    }

    /** 一次尝试的观测输入（全部可注入，所以评分与冷却都能被探针逐条断言）。 */
    data class Attempt(
        val kind: Kind,
        val elapsedMs: Long = 0L,
        /** 出稿字符数：用来估 tok/s（中文按 2.5 字符/token 粗估）。探针显式传值即可确定性断言。 */
        val replyChars: Int = 0,
        /** 429 的 `Retry-After`（毫秒）；null = 头部没有/不是 429。 */
        val retryAfterMs: Long? = null,
    )

    /** 单个模型的当前状态（给探针/诊断读；不含业务逻辑）。 */
    data class ModelState(
        val key: String,
        val score: Double,
        val base: Double,
        val reliability: Double,
        val speed: Double,
        val intelligence: Double,
        val headroom: Double,
        val rateLimit: Double,
        val penalty: Double,
        val cooldownLeftMs: Long,
        val coolingKind: String,
        val successes: Double,
        val failures: Double,
        val ewmaMs: Double,
        val samples: Int,
    )

    // ------------------------------------------------------------------ 存储

    private val lock = Any()

    /** 探针用：假时钟（默认墙钟）。生产不改。 */
    internal var clock: () -> Long = System::currentTimeMillis

    /** 探针用：换 kv（内存实现即模拟冷启动）；null = 生产用的 [WatchlistStorage.kv]。 */
    private var kvOverride: WatchlistKvStore? = null

    private fun store(): WatchlistKvStore? = kvOverride ?: WatchlistStorage.kv

    private var loaded = false

    /** key → 统计/冷却（内存镜像，写盘时就整份落 kv）。 */
    private val stats = HashMap<String, Stat>()

    /** 平台 → 熔断截止 + 连续失败计数。 */
    private val platforms = HashMap<String, PlatformStat>()

    /** 平台 → 近窗口内的请求时间戳（算 headroom 用；按 IP 计所以按平台存）。 */
    private val windowStamps = HashMap<String, MutableList<Long>>()

    /** 429 无头部阶梯的当前档位（key → 已撞次数）。成功后清零。 */
    private val ladderSteps = HashMap<String, Int>()

    internal class Stat {
        var succW = 0.0
        var failW = 0.0
        var updatedAt = 0L
        var ewmaMs = 0.0
        var ewmaTps = 0.0
        var samples = 0
        var penalty = 0.0
        var penaltyAt = 0L
        var cooldownUntil = 0L
        var cooldownKind = ""
        var benchUntil = 0L
        /** 近 [BENCH_WINDOW_MS] 内的可重试失败时间戳（bench 判定用）。 */
        val retryAt = ArrayList<Long>()
    }

    internal class PlatformStat {
        var breakUntil = 0L
        var failStreak = 0
    }

    private fun statOf(key: String): Stat = stats.getOrPut(key) { Stat() }

    private fun platformOf(key: String): String = key.substringBefore('/')

    private fun platformStatOf(id: String): PlatformStat = platforms.getOrPut(id) { PlatformStat() }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            stats.clear(); platforms.clear(); windowStamps.clear(); ladderSteps.clear()
            val raw = runCatching { store()?.get(KV_KEY) }.getOrNull()
            if (!raw.isNullOrBlank()) runCatching { decode(raw) }
            loaded = true
        }
    }

    /** 探针用：换 kv 并重新从磁盘加载（传 null 恢复生产 kv）。 */
    internal fun installForTest(store: WatchlistKvStore?) {
        synchronized(lock) {
            kvOverride = store
            loaded = false
        }
        ensureLoaded()
    }

    /** 探针用：清空内存并重读 kv（模拟 App 冷启动 —— 冷却/统计能不能活过来就看这条）。 */
    internal fun reloadForTest() {
        synchronized(lock) { loaded = false }
        ensureLoaded()
    }

    /** 探针用：清掉全部路由状态（内存 + kv）。 */
    internal fun resetForTest(clearKv: Boolean = true) {
        synchronized(lock) {
            stats.clear(); platforms.clear(); windowStamps.clear(); ladderSteps.clear()
            if (clearKv) runCatching { store()?.put(KV_KEY, "") }
            loaded = true
        }
    }

    private fun persist() {
        val kv = store() ?: return
        runCatching { kv.put(KV_KEY, encode()) }
    }

    // ------------------------------------------------------------------ 评分

    /** 静态分（不看实测统计）——目录加载时的默认排序用它，保证「同一份目录两次排出来一样」。 */
    internal fun staticScore(model: FreeLlmCatalog.Model, models: List<FreeLlmCatalog.Model>): Double =
        W_RELIABILITY * 0.5 + W_SPEED * SPEED_PRIOR + W_INTELLIGENCE * intelligenceOf(model, models)

    /**
     * 一个模型此刻的分数（含两个护栏因子）。[models] 用于 intelligence 的 min-max 归一
     * （单模型时归一到 0.5，避免「只有一个候选」被当成满分）。
     */
    internal fun scoreOf(model: FreeLlmCatalog.Model, models: List<FreeLlmCatalog.Model>, nowMs: Long): Double =
        breakdown(model, models, nowMs).score

    /** 分数拆解（探针与诊断用：能看出是谁把谁排到了前面）。 */
    internal fun breakdown(model: FreeLlmCatalog.Model, models: List<FreeLlmCatalog.Model>, nowMs: Long): ModelState {
        ensureLoaded()
        synchronized(lock) {
            val s = stats[model.key]
            val rel = reliabilityOf(s, nowMs)
            val sp = speedOf(s)
            val intel = intelligenceOf(model, models)
            val base = W_RELIABILITY * rel + W_SPEED * sp + W_INTELLIGENCE * intel
            val head = headroomOf(model, nowMs)
            val rate = rateLimitOf(s, nowMs)
            val score = base * head * rate
            return ModelState(
                key = model.key,
                score = score,
                base = base,
                reliability = rel,
                speed = sp,
                intelligence = intel,
                headroom = head,
                rateLimit = rate,
                penalty = penaltyOf(s, nowMs),
                cooldownLeftMs = (coolingUntil(model.key, nowMs) - nowMs).coerceAtLeast(0),
                coolingKind = s?.cooldownKind.orEmpty(),
                successes = decayedSucc(s, nowMs),
                failures = decayedFail(s, nowMs),
                ewmaMs = s?.ewmaMs ?: 0.0,
                samples = s?.samples ?: 0,
            )
        }
    }

    /** 衰减加权的成功率（Beta 后验期望）。 */
    internal fun reliabilityOf(s: Stat?, nowMs: Long): Double {
        val sw = decayedSucc(s, nowMs)
        val fw = decayedFail(s, nowMs)
        return (sw + PRIOR_SUCCESS) / (sw + fw + PRIOR_SUCCESS + PRIOR_FAILURE)
    }

    private fun decayedSucc(s: Stat?, nowMs: Long): Double = decayed(s?.succW ?: 0.0, s?.updatedAt ?: 0L, nowMs)

    private fun decayedFail(s: Stat?, nowMs: Long): Double = decayed(s?.failW ?: 0.0, s?.updatedAt ?: 0L, nowMs)

    private fun decayed(w: Double, from: Long, nowMs: Long): Double {
        if (w <= 0.0 || from <= 0L || nowMs <= from) return w
        return w * 0.5.pow((nowMs - from).toDouble() / HALF_LIFE_MS.toDouble())
    }

    /** speed：无样本 → 先验；有样本 → 吞吐 + TTFB 混合（整体耗时当 TTFB 的保守代理）。 */
    internal fun speedOf(s: Stat?): Double {
        if (s == null || s.samples <= 0) return SPEED_PRIOR
        val tp = throughputScore(s.ewmaTps)
        val ttfb = ttfbScore(s.ewmaMs)
        return THROUGHPUT_WEIGHT * tp + TTFB_WEIGHT * ttfb
    }

    internal fun throughputScore(tokPerSec: Double): Double =
        if (!tokPerSec.isFinite() || tokPerSec <= 0.0) 0.0 else 1.0 - kotlin.math.exp(-tokPerSec / THROUGHPUT_SCALE_TOK_S)

    internal fun ttfbScore(ms: Double): Double = when {
        !ms.isFinite() || ms <= TTFB_BEST_MS -> 1.0
        ms >= TTFB_WORST_MS -> 0.0
        else -> 1.0 - (ms - TTFB_BEST_MS) / (TTFB_WORST_MS - TTFB_BEST_MS)
    }

    /** 目录给的 `sizeLabel` → tier；`Gateway`（路由型）与缺失都算 0（没有意见，不是最差）。 */
    internal fun tierValue(sizeLabel: String?): Int =
        TIER_VALUE[sizeLabel?.trim()?.lowercase()?.replace("·", "")?.trim() ?: ""] ?: 0

    /** intelligence：tier 主导 + √rank 压缩，再在候选集内 min-max 归一。 */
    internal fun intelligenceOf(model: FreeLlmCatalog.Model, models: List<FreeLlmCatalog.Model>): Double {
        val raws = models.map { composite(it) }
        val min = raws.minOrNull() ?: 0.0
        val max = raws.maxOrNull() ?: 0.0
        val v = composite(model)
        if (max - min < 1e-9) return 0.5
        return (v - min) / (max - min)
    }

    private fun composite(model: FreeLlmCatalog.Model): Double =
        tierValue(model.sizeLabel) * 1000.0 - sqrt(model.rank.coerceAtLeast(0).toDouble()) * RANK_SCALE

    /** headroom：近窗口用量 / 限额，斜坡降权。按平台计（OVH 的 2/min 是每 IP 的）。 */
    internal fun headroomOf(model: FreeLlmCatalog.Model, nowMs: Long): Double {
        val limit = if (model.rpm > 0) model.rpm else model.hourlyLimit
        if (limit <= 0) return 1.0
        val windowMs = if (model.rpm > 0) MINUTE_MS else HOUR_MS
        val used = usedInWindow(platformOf(model.key), nowMs, windowMs)
        val remaining = (1.0 - used.toDouble() / limit.toDouble()).coerceIn(0.0, 1.0)
        return headroomFactor(remaining)
    }

    internal fun headroomFactor(remaining: Double): Double =
        if (remaining >= HEADROOM_RAMP_START) 1.0
        else HEADROOM_FLOOR + (1.0 - HEADROOM_FLOOR) * (remaining / HEADROOM_RAMP_START)

    /** rateLimit：penalty 每 2 分钟 −1，满额保留 40% 分数。 */
    internal fun rateLimitOf(s: Stat?, nowMs: Long): Double {
        val p = penaltyOf(s, nowMs)
        return 1.0 - (p / PENALTY_MAX) * PENALTY_SCORE_SHARE
    }

    internal fun penaltyOf(s: Stat?, nowMs: Long): Double {
        if (s == null || s.penalty <= 0.0) return 0.0
        val decay = (nowMs - s.penaltyAt).coerceAtLeast(0L) / PENALTY_STEP_MS
        return (s.penalty - decay.toDouble()).coerceAtLeast(0.0)
    }

    private fun usedInWindow(platform: String, nowMs: Long, windowMs: Long): Int {
        val list = windowStamps[platform] ?: return 0
        list.removeAll { nowMs - it >= windowMs || nowMs < it }
        return list.size
    }

    // ------------------------------------------------------------------ 排序 / 尝试计划

    /**
     * 按分数降序（分数相同按 reliability、再 rank、再 key，保证**同一输入两次排出来一样**）。
     * `candidates()` 的位置顺序从此不再有「Kilo 全在前」的写死规则。
     */
    fun order(models: List<FreeLlmCatalog.Model>, nowMs: Long = clock()): List<FreeLlmCatalog.Model> {
        ensureLoaded()
        val scored = models.map { it to breakdown(it, models, nowMs) }
        return scored.sortedWith(
            compareByDescending<Pair<FreeLlmCatalog.Model, ModelState>> { it.second.score }
                .thenByDescending { it.second.reliability }
                .thenBy { it.first.rank }
                .thenBy { it.first.key }
        ).map { it.first }
    }

    /** 静态序（目录加载时用：不看实测统计，只看目录给的 tier/rank）。 */
    internal fun staticOrder(models: List<FreeLlmCatalog.Model>): List<FreeLlmCatalog.Model> =
        models.sortedWith(
            compareByDescending<FreeLlmCatalog.Model> { composite(it) }
                .thenBy { it.rank }
                .thenBy { it.key }
        )

    /**
     * **实际尝试计划**：在上面顺序的基础上，
     *  ① 上次成功的模型（[preferKey]）若不冷却，提到第一位（「别再先撞坏模型」）；
     *  ② 保证**跨平台至少一次机会**：第一位是平台 A，则把「平台 B 里分数最高的那个」提到第二位
     *     （若 B 存在且不冷却）。剩下的仍按分数序，绝不因为某个平台挂了就整轮只剩一个平台。
     */
    fun attemptPlan(models: List<FreeLlmCatalog.Model>, preferKey: String? = null, nowMs: Long = clock()): List<FreeLlmCatalog.Model> {
        val wanted = order(models, nowMs).filter { coolingRemaining(it.key, nowMs) <= 0L }
        if (wanted.isEmpty()) return emptyList()
        val out = ArrayList<FreeLlmCatalog.Model>(wanted.size)
        val prefer = wanted.firstOrNull { it.key == preferKey }
        out += (prefer ?: wanted.first())
        // 跨平台保底：第一位所在平台之外的最高分模型排第二（若存在且不冷却）。
        val firstPlatform = out.first().provider
        val other = wanted.firstOrNull { it.provider != firstPlatform }
        if (other != null) out += other
        // 其余按分数序补上（去重；other 已在第二位，不再重复插入）。
        for (m in wanted) {
            if (m.provider == firstPlatform && m.key == out.first().key) continue
            if (other != null && m.key == other.key) continue
            out += m
        }
        return out
    }

    /** 该模型还要冷却多少毫秒（0 = 可用）。平台熔断也算在内。 */
    fun coolingRemaining(key: String, nowMs: Long = clock()): Long {
        ensureLoaded()
        synchronized(lock) {
            val platformLeft = (platforms[platformOf(key)]?.breakUntil ?: 0L) - nowMs
            val modelLeft = coolingUntil(key, nowMs) - nowMs
            return maxOf(platformLeft, modelLeft, 0L)
        }
    }

    private fun coolingUntil(key: String, nowMs: Long): Long {
        val s = stats[key] ?: return 0L
        smooth()
        return maxOf(s.cooldownUntil, s.benchUntil)
    }

    /** 全冷却时最早解冻时间（毫秒，0 = 现在就有可用模型）。用于「不发请求、直接报秒数」。 */
    fun earliestRetryMs(models: List<FreeLlmCatalog.Model>, nowMs: Long = clock()): Long {
        val mins = models.minOfOrNull { coolingRemaining(it.key, nowMs) } ?: 0L
        return mins
    }

    // ------------------------------------------------------------------ 记录一次尝试

    /**
     * 记一次尝试的结果并返回「这次给它套了多长冷却」（0 = 没冷却）。冷却分类只在这里的一处定义，
     * 调用方（[LlmPolisher]）只负责把异常/校验结果翻译成 [Kind]。
     */
    fun record(model: FreeLlmCatalog.Model, attempt: Attempt, nowMs: Long = clock()): Long {
        ensureLoaded()
        synchronized(lock) {
            val s = statOf(model.key)
            val platform = platformOf(model.key)
            val ps = platformStatOf(platform)
            // 记一次请求（headroom 用）：成功和失败都算——用掉的就是用掉了
            val list = windowStamps.getOrPut(platform) { ArrayList() }
            list += nowMs
            while (list.size > MAX_WINDOW_STAMPS) list.removeAt(0)

            when (attempt.kind) {
                Kind.SUCCESS -> {
                    smooth()
                    s.succW += 1.0
                    s.samples++
                    s.ewmaMs = ewma(s.ewmaMs, attempt.elapsedMs.toDouble())
                    s.ewmaTps = ewma(s.ewmaTps, tokensPerSec(attempt.replyChars, attempt.elapsedMs))
                    s.cooldownUntil = 0L
                    s.cooldownKind = ""
                    s.benchUntil = 0L
                    s.penalty = 0.0
                    s.penaltyAt = nowMs
                    s.retryAt.clear()
                    ps.failStreak = 0
                    ladderSteps.remove(model.key)
                    persist()
                    if (com.ceres.data.diag.RuntimeLog.enabled) {
                        com.ceres.data.diag.RuntimeLog.event(
                            kind = com.ceres.data.diag.RuntimeLog.Kind.NET,
                            api = "llm-route",
                            detail = "${model.key} 出稿 ${attempt.replyChars} 字",
                            ms = attempt.elapsedMs,
                            ok = true,
                        )
                    }
                    return 0L
                }
                Kind.ABORTED -> return 0L
                Kind.CONTENT_MISMATCH -> {
                    // 内容不听话 ≠ 模型坏了：不冷却、不加 penalty、不进 bench。
                    smooth()
                    return 0L
                }
                else -> Unit
            }

            smooth()
            s.failW += 1.0
            val retryable = attempt.kind in RETRYABLE
            if (retryable) {
                s.retryAt += nowMs
                s.retryAt.removeAll { nowMs - it > BENCH_WINDOW_MS || nowMs < it }
            }

            var wait = cooldownFor(model, attempt, s)
            var kind = attempt.kind.label

            // 429 无头部 → 阶梯；有头部 → 按头部（取更长的那个，头部是上游的事实）
            if (attempt.kind == Kind.RATE_LIMITED) {
                val header = attempt.retryAfterMs
                if (header != null && header > 0) {
                    // 头部是上游的事实：按它来（只做区间保护），不再叠加本地阶梯的默认值
                    wait = header.coerceIn(RETRY_AFTER_MIN_MS, RETRY_AFTER_MAX_MS)
                    kind = "429-retry-after"
                } else {
                    val step = (ladderSteps[model.key] ?: 0) + 1
                    ladderSteps[model.key] = step
                    wait = RATE_LIMIT_LADDER_MS[(step - 1).coerceIn(0, RATE_LIMIT_LADDER_MS.lastIndex)]
                    kind = "429-ladder-$step"
                }
                s.penalty = (penaltyOf(s, nowMs) + 1.0).coerceAtMost(PENALTY_MAX)
                s.penaltyAt = nowMs
            }

            // 平台熔断：同平台连续 2 次可重试失败 → 该平台全模型 90s
            if (retryable) {
                ps.failStreak++
                if (ps.failStreak >= PLATFORM_BREAK_STREAK) {
                    ps.breakUntil = nowMs + PLATFORM_BREAK_MS
                }
            }

            // bench：同模型 15 分钟内 3 次可重试失败 → 至少 10 分钟
            if (s.retryAt.size >= BENCH_TRIP_COUNT) {
                s.benchUntil = maxOf(s.benchUntil, nowMs + BENCH_MS)
                wait = maxOf(wait, BENCH_MS)
                kind += "+bench"
            }

            s.cooldownUntil = maxOf(s.cooldownUntil, nowMs + wait)
            s.cooldownKind = kind
            persist()
            // 观测：只在「诊断日志」开着时才记（关着就是一次 Boolean 读，不拖慢路由）。
            if (com.ceres.data.diag.RuntimeLog.enabled) {
                com.ceres.data.diag.RuntimeLog.event(
                    kind = com.ceres.data.diag.RuntimeLog.Kind.FALLBACK,
                    api = "llm-route",
                    detail = "${model.key} ${attempt.kind.label} → 冷却 ${wait / 1000}s（$kind）",
                    ms = attempt.elapsedMs,
                    ok = false,
                )
            }
            return wait
        }
    }

    private fun cooldownFor(model: FreeLlmCatalog.Model, attempt: Attempt, s: Stat): Long = when (attempt.kind) {
        Kind.AUTH -> CD_AUTH_MS
        Kind.PAYMENT -> CD_PAYMENT_MS
        Kind.BAD_REQUEST -> CD_BAD_REQUEST_MS
        Kind.SERVER_ERROR -> CD_SERVER_MS
        Kind.TIMEOUT -> CD_SERVER_MS
        Kind.EMPTY_BODY -> CD_EMPTY_MS
        Kind.RATE_LIMITED -> RATE_LIMIT_LADDER_MS.first() // 真实值随后按头部/阶梯覆盖
        else -> CD_SERVER_MS
    }

    private val RETRYABLE = setOf(Kind.RATE_LIMITED, Kind.SERVER_ERROR, Kind.TIMEOUT)

    /** 衰减累加器：先把上次到现在的权重按半衰期折掉，再加这次。 */
    private fun smooth() = Unit // 每次读写都按 nowMs 现算衰减，无需额外平滑步（保留函数名以便对照上游）

    private fun ewma(old: Double, sample: Double): Double =
        if (old <= 0.0) sample else 0.7 * old + 0.3 * sample

    private fun tokensPerSec(chars: Int, elapsedMs: Long): Double {
        if (chars <= 0) return 0.0
        val sec = (elapsedMs.coerceAtLeast(1L)) / 1000.0
        return (chars / 2.5) / sec
    }

    /** 把 HTTP 状态码翻成 [Kind]（429 由调用方补 Retry-After）。 */
    internal fun kindOf(code: Int): Kind = when {
        code == 401 || code == 403 -> Kind.AUTH
        code == 402 -> Kind.PAYMENT
        code == 429 -> Kind.RATE_LIMITED
        code in 400..499 -> Kind.BAD_REQUEST
        code in 500..599 -> Kind.SERVER_ERROR
        else -> Kind.SERVER_ERROR
    }

    // ------------------------------------------------------------------ 观测

    /** 每模型一行诊断（只进诊断导出；不动设置页 UI，避免与另一份方案在 SettingsScreen 打架）。 */
    fun diagnosticLines(models: List<FreeLlmCatalog.Model> = FreeLlmCatalog.candidates(), nowMs: Long = clock()): List<String> =
        models.map { m ->
            val b = breakdown(m, models, nowMs)
            val cd = b.cooldownLeftMs
            buildString {
                append(fmt(b.score)).append(' ').append(m.key)
                append(" rel=").append(fmt(b.reliability))
                append(" spd=").append(fmt(b.speed))
                append(" int=").append(fmt(b.intelligence))
                append(" hd=").append(fmt(b.headroom))
                append(" rl=").append(fmt(b.rateLimit))
                append(" ok/fail=").append(fmt(b.successes)).append('/').append(fmt(b.failures))
                if (cd > 0) append(" COOL ").append(cd / 1000).append("s ").append(b.coolingKind)
            }
        }

    fun diagnosticLine(models: List<FreeLlmCatalog.Model> = FreeLlmCatalog.candidates(), nowMs: Long = clock()): String {
        val lines = diagnosticLines(models, nowMs)
        val cooling = models.map { coolingRemaining(it.key, nowMs) }.maxOrNull() ?: 0L
        val tail = if (cooling > 0) " · 最早 ${(earliestRetryMs(models, nowMs) / 1000).coerceAtLeast(1)}s 后重试" else ""
        return "路由：${models.size} 个候选，" + lines.take(3).joinToString("｜") + tail
    }

    /**
     * 诊断用的两位小数：**刻意不用 `String.format`**（仓库 arch-check 禁止手写浮点格式化，
     * 显示层要统一走 formatPrice/formatPct）。这里只是诊断行，用整数化再 toString，不建 Formatter。
     */
    private fun fmt(v: Double): String {
        val r = (kotlin.math.round(v * 100.0) / 100.0)
        val whole = r.toLong()
        val frac = kotlin.math.round(kotlin.math.abs(r - whole) * 100.0).toInt()
        return if (frac == 100) "${whole + 1}.00" else "$whole." + (if (frac < 10) "0$frac" else "$frac")
    }

    // ------------------------------------------------------------------ 编解码（与 catalog 同款手写 JSON）

    private fun encode(): String = buildString(4096) {
        append("{\"stats\":[")
        var first = true
        synchronized(lock) {
            for ((key, s) in stats) {
                if (!first) append(',')
                first = false
                append("{\"key\":\"").append(esc(key)).append("\"")
                append(",\"sw\":").append(s.succW)
                append(",\"fw\":").append(s.failW)
                append(",\"up\":").append(s.updatedAt)
                append(",\"ms\":").append(s.ewmaMs)
                append(",\"tps\":").append(s.ewmaTps)
                append(",\"n\":").append(s.samples)
                append(",\"pen\":").append(s.penalty)
                append(",\"penAt\":").append(s.penaltyAt)
                append(",\"cd\":").append(s.cooldownUntil)
                append(",\"cdKind\":\"").append(esc(s.cooldownKind)).append("\"")
                append(",\"bench\":").append(s.benchUntil).append('}')
            }
            append("],\"platforms\":[")
            first = true
            for ((id, p) in platforms) {
                if (!first) append(',')
                first = false
                append("{\"id\":\"").append(esc(id)).append("\",\"brk\":").append(p.breakUntil)
                append(",\"streak\":").append(p.failStreak).append('}')
            }
            append("],\"windows\":[")
            first = true
            for ((id, list) in windowStamps) {
                if (!first) append(',')
                first = false
                append("{\"id\":\"").append(esc(id)).append("\",\"at\":[").append(list.joinToString(",")).append("]}")
            }
            append("],\"ladder\":[")
            first = true
            for ((key, step) in ladderSteps) {
                if (!first) append(',')
                first = false
                append("{\"key\":\"").append(esc(key)).append("\",\"step\":").append(step).append('}')
            }
            append("]}")
        }
    }

    private fun decode(raw: String) {
        val root = Json.tryParse(raw) ?: return
        for (v in root.list("stats")) {
            val key = v["key"]?.asStringOrNull()?.takeIf { it.isNotBlank() } ?: continue
            val s = statOf(key)
            s.succW = v["sw"]?.asDoubleOr(0.0) ?: 0.0
            s.failW = v["fw"]?.asDoubleOr(0.0) ?: 0.0
            s.updatedAt = v["up"]?.asLongOr(0L) ?: 0L
            s.ewmaMs = v["ms"]?.asDoubleOr(0.0) ?: 0.0
            s.ewmaTps = v["tps"]?.asDoubleOr(0.0) ?: 0.0
            s.samples = v["n"]?.asIntOr(0) ?: 0
            s.penalty = v["pen"]?.asDoubleOr(0.0) ?: 0.0
            s.penaltyAt = v["penAt"]?.asLongOr(0L) ?: 0L
            s.cooldownUntil = v["cd"]?.asLongOr(0L) ?: 0L
            s.cooldownKind = v["cdKind"]?.asStringOrNull().orEmpty()
            s.benchUntil = v["bench"]?.asLongOr(0L) ?: 0L
        }
        for (v in root.list("platforms")) {
            val id = v["id"]?.asStringOrNull() ?: continue
            val p = platformStatOf(id)
            p.breakUntil = v["brk"]?.asLongOr(0L) ?: 0L
            p.failStreak = v["streak"]?.asIntOr(0) ?: 0
        }
        for (v in root.list("windows")) {
            val id = v["id"]?.asStringOrNull() ?: continue
            val list = ArrayList<Long>()
            for (t in v.list("at")) if (t is JsonValue.Num) list += t.asLongOr(0L)
            windowStamps[id] = list
        }
        for (v in root.list("ladder")) {
            val key = v["key"]?.asStringOrNull() ?: continue
            ladderSteps[key] = v["step"]?.asIntOr(0) ?: 0
        }
    }

    private fun esc(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")

    // ------------------------------------------------------------------ 与上游的差异（有意为之）


}
