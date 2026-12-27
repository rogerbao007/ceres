package com.ceres.data.keys

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.diag.RuntimeLog
import java.net.HttpURLConnection
import java.net.URL

/**
 * 一个 Key 输入框。
 *
 * 绝大多数源只有一个 `apiKey`；`secret` 只影响"界面上要不要遮罩"，不影响存储——
 * 凭据一律 [KeyStore] 落盘、不进备份、不进日志。
 */
data class KeyField(
    /** 字段名（存进偏好时拼成 `key.<sourceId>.<key>`；`apiKey` 的槽位名就是 `key.<sourceId>`） */
    val key: String,
    val label: String,
    val hint: String = "",
    val secret: Boolean = true,
)


data class KeyedSourceSpec(
    val id: String,
    val name: String,
    val markets: Set<String>,
    val fields: List<KeyField>,
    val signupUrl: String,
    val testEndpoint: String,
    val capabilities: List<String>,
    val maxQps: Double,
    val freeTierNote: String,
    val rateLimitNote: String = "",
    val sample: String? = null,
    /** 测试端点的鉴权方式：`query`（拼在 URL 里）或 `header`（默认 `X-api-key`）。 */
    val auth: Auth = Auth.QUERY,
    /** header 鉴权时的头名。 */
    val authHeader: String = "X-api-key",
    /** 回执里用哪条 JSON 路径取"值"（只在成功回执里显示，取不到就只显示"通了"）。 */
    val valuePath: List<String> = emptyList(),
) {
    val primaryField: String get() = fields.firstOrNull()?.key ?: "apiKey"
    enum class Auth { QUERY, HEADER }
}

/**
 * Key 源登记表 —— **唯一一份**。
 *
 * 判定口径（lead 2026-11-24 定）：`capital-generation` 那 15 个源里真正要 key 的只有 3 个
 * （`fuyao`=同花顺 我们已做、`ftshare`、`wind-mcp` 计费不做），所以"要 key 的源"不是缺口，
 * 缺口是**免费源数量**。这里先登记 5 条骨架，等 perf 的 GitHub 侦察结论再往下加。
 */
object KeyedSources {

    /** 偏好槽位前缀：`apiKey` → `key.<id>`，其他字段 → `key.<id>.<field>`。 */
    const val PREF_PREFIX = "key."

    private fun token(label: String = "API Key", hint: String = "") =
        listOf(KeyField("apiKey", label, hint))

    val HITHINK = KeyedSourceSpec(
        id = "hithink",
        name = "同花顺 fuyao",
        markets = setOf("CN"),
        fields = token("X-api-key", "在 fuyao 控制台生成，形如 32 位十六进制"),
        signupUrl = "https://fuyao.aicubes.cn",
        // 单票快照是最便宜的一枪（实测 79ms）；**不要**用历史 K 线或批量快照做自检。
        testEndpoint = "https://fuyao.aicubes.cn/api/a-share/prices/snapshot?thscodes=600519.SH",
        capabilities = listOf("snapshot", "bars-daily", "valuation", "financials", "catalog", "calendar"),
        maxQps = 0.8,
        freeTierNote = "配额未公开（官方只说 4001 退避 ≤3 次）；我方按 48 次/分 + 1200ms 间隔自压",
        rateLimitNote = "48 次/分（我方预算闸门）",
        sample = "600519.SH",
        auth = KeyedSourceSpec.Auth.HEADER,
        valuePath = listOf("data", "item", "last_price"),
    )

    val FTSHARE = KeyedSourceSpec(
        id = "ftshare",
        name = "FTShare",
        markets = setOf("CN", "HK", "US"),
        fields = token("FTSHARE_API_KEY", "可留空：当前公共额度下免 Key 也能用，填了之后不受公共额度影响"),
        signupUrl = "https://ftshare.cn",
        // 未接：FTShare 还没有客户端代码，自检只报"暂未接入"，不瞎打地址。
        testEndpoint = "",
        capabilities = listOf("snapshot", "bars-daily", "calendar", "breadth"),
        maxQps = 4.0,
        freeTierNote = "免 Key 可用（公共额度），填 Key 后额度独立",
        rateLimitNote = "公共额度共享，具体数值未公开",
        sample = null,
        auth = KeyedSourceSpec.Auth.HEADER,
        authHeader = "FTSHARE_API_KEY",
    )

    val FINNHUB = KeyedSourceSpec(
        id = "finnhub",
        name = "Finnhub",
        markets = setOf("US"),
        fields = token("API Key", "注册后在 Dashboard 复制"),
        signupUrl = "https://finnhub.io/register",
        // `/quote` 是免费额度内最便宜的端点（无 key 实测 401 `{"error":"Please use an API key."}`）
        testEndpoint = "https://finnhub.io/api/v1/quote?symbol=AAPL&token={key}",
        capabilities = listOf("snapshot", "financials", "news", "newsflash"),
        maxQps = 1.0,
        freeTierNote = "免费 60 次/分（需免费账号）；日 K 与多数基本面在付费档",
        rateLimitNote = "60 次/分",
        sample = "AAPL",
        valuePath = listOf("c"),
    )

    val TIINGO = KeyedSourceSpec(
        id = "tiingo",
        name = "Tiingo",
        markets = setOf("US"),
        fields = token("API Token", "注册后在 Account → API Tokens 复制"),
        signupUrl = "https://www.tiingo.com/account/signup",
        // `daily/<ticker>` 不带 startDate 只回元数据，是免费档里最便宜的一枪
        testEndpoint = "https://api.tiingo.com/tiingo/daily/AAPL?token={key}",
        capabilities = listOf("bars-daily", "news"),
        maxQps = 1.0,
        freeTierNote = "免费档：日线有限标的 + 每小时 500 次请求；分钟线与基本面付费",
        rateLimitNote = "50 次/小时·每标的",
        sample = "AAPL",
        valuePath = listOf("ticker"),
    )

    val TWELVEDATA = KeyedSourceSpec(
        id = "twelvedata",
        name = "Twelve Data",
        markets = setOf("US", "HK"),
        fields = token("API Key", "注册后在 Dashboard 复制"),
        signupUrl = "https://twelvedata.com/register",
        testEndpoint = "https://api.twelvedata.com/quote?symbol=AAPL&apikey={key}",
        capabilities = listOf("snapshot", "bars-daily", "bars-min", "financials"),
        maxQps = 0.7,
        freeTierNote = "免费 8 次/分、800 次/天（按端点计费不同）",
        rateLimitNote = "8 次/分",
        sample = "AAPL",
        valuePath = listOf("close"),
    )

    val ALL: List<KeyedSourceSpec> = listOf(HITHINK, FTSHARE, FINNHUB, TIINGO, TWELVEDATA)

    fun of(id: String): KeyedSourceSpec? = ALL.firstOrNull { it.id == id }
    fun ids(): List<String> = ALL.map { it.id }

    /** 偏好槽位名：`apiKey` → `key.<id>`（与旧 `hithinkApiKey` 并存，见 [KeyStore] KDoc）。 */
    fun prefKeyOf(id: String, field: String = "apiKey"): String =
        if (field == "apiKey") PREF_PREFIX + id else PREF_PREFIX + id + "." + field

    /** 全部槽位（`PrefsTableProbe` 用它断言"新增源必须出现在偏好表门里"）。 */
    fun prefKeys(): List<String> = ALL.flatMap { s -> s.fields.map { prefKeyOf(s.id, it.key) } }

    fun requiresKey(id: String): Boolean = of(id) != null
}

/**
 * Key 的唯一读写入口。
 *
 * 为什么不直接读偏好：`data` 不许依赖 `ui`（arch-check 有这条），所以由 UI 侧在启动时
 * `KeyStore.bind(reader, writer)` 注入；没注入时回落到环境变量（`HT_KEY` / `FINNHUB_KEY`…），
 * 这样命令行探针不装 UI 也能跑。
 *
 * 三种"没有 Key"必须区分清楚（否则会误报成"源挂了"）：
 *  - 没填（`missing`）→ 设置页提示"去填"，**不发起请求、不进冷却**；
 *  - 填了但被服务端拒（`rejected`）→ 由各客户端把 401/403 翻成人话；
 *  - 不需要 Key（`notRequired`）→ FTShare 当前就是这种，页面要写清"填了只影响额度"。
 */
object KeyStore {

    @Volatile
    private var reader: ((String) -> String?)? = null

    @Volatile
    private var writer: ((String, String) -> Unit)? = null

    /** UI 启动时注入一次；传 null 可解绑（探针用完要清）。 */
    fun bind(read: ((String) -> String?)?, write: ((String, String) -> Unit)? = null) {
        reader = read
        writer = write
    }

    fun bound(): Boolean = reader != null

    /** 环境变量兜底：`key.<id>` → `<ID大写>_KEY`，同花顺沿用历史名 `HT_KEY`。 */
    private fun envValue(id: String): String? {
        val name = when (id) {
            "hithink" -> "HT_KEY"
            else -> id.uppercase().replace('-', '_') + "_KEY"
        }
        return System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * 文件兜底：`~/.ceres/<id>.key`（同花顺即 `~/.ceres/hithink.key`）。
     *
     * 为什么要有它：探针/命令行跑不了 UI 的偏好注入，而"验一条腿"必须用真 Key。
     * 纪律（写死在实现里，不靠自觉）：
     * - **只读**，我们从不往这个文件写（写 Key 只走 UI 的 [save]）；
     * - 权限必须是 `600`，否则**拒绝读取**并 warn（同目录别人能读的文件不配当密钥）；
     * - **不进备份**（它不是偏好槽位）、**不落日志**（只报"读到了/没读到"）；
     * - 内容按行取第一条非空、去掉首尾空白与可能的 `export HT_KEY=` 前缀。
     */
    /** 文件兜底读失败的时间戳（id → ms），60s 内不再 stat；见 [fileValue] 的负缓存说明。 */
    private val fileMissAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val FILE_MISS_TTL_MS = 60_000L

    private fun fileValue(id: String): String? {
        // 负缓存：读失败（文件不存在/权限不对）后 60s 内不再 stat。
        // 报价轮询是秒级、8 条腿 × 每次都要问一遍 hasKey()，走到这里是纯同步文件 I/O：


        // 所以 `save()/clear()` 会顺手清掉负缓存。
        val now = System.currentTimeMillis()
        val missAt = fileMissAt[id]
        if (missAt != null && now - missAt < FILE_MISS_TTL_MS) return null


        val home = System.getenv("HOME")?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home") ?: return null
        val f = java.io.File(home, ".ceres" + java.io.File.separator + id + ".key")
        if (!f.isFile) {
            fileMissAt[id] = now
            return null
        }
        // 权限必须 600：同目录里别人能读的文件不配当密钥。取不到 POSIX 权限（非 POSIX 文件系统）
        // 时只 warn 不拒绝，否则 Windows/部分挂载点上永远读不到 Key。
        val perms = runCatching {
            java.nio.file.Files.getPosixFilePermissions(f.toPath())
        }.getOrNull()
        if (perms != null) {
            val dangerous = perms.any { it.name.contains("GROUP") || it.name.contains("OTHERS") }
            if (dangerous) {
                RuntimeLog.warn("key", "${f.name} 权限过宽（应 600，实际含 group/others 可读），为安全起见不读取")
                fileMissAt[id] = now
                return null
            }
        }
        val raw = runCatching { f.readText().trim() }.getOrNull().orEmpty()
        val line = raw.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        // 容忍 `export HT_KEY=xxx` 这种从 shell 历史里抄来的写法
        val value = line.removePrefix("export ").substringAfter('=').trim().takeIf { it.isNotEmpty() }
        if (value == null) fileMissAt[id] = now else fileMissAt.remove(id)
        return value
    }

    fun get(id: String, field: String = "apiKey"): String? {
        val slot = KeyedSources.prefKeyOf(id, field)
        val fromUi = runCatching { reader?.invoke(slot) }.getOrNull()?.trim()
        if (!fromUi.isNullOrEmpty()) return fromUi
        // 探针把 processFallback 关掉时，这里必须**严格**只看偏好槽位 —— 否则"清空后读得到"
        // 的真 Key 会让"清 Key 要真空掉"这条红线永远无法变红（见 [processFallback]）。
        if (!processFallback) return null
        return if (field == "apiKey") (envValue(id) ?: fileValue(id)) else null
    }


    @Volatile
    var processFallback: Boolean = true

    /** 必填字段**全部**非空才算"配好了"。 */
    fun has(id: String): Boolean {
        // tushare 的令牌是历史槽位（`tushareToken`，由 TushareLoginScreen 写入），
        // 不在 `KeyedSources.ALL` 里；这里按同一套 KeyStore 读取口径补上，避免它被误判成"未配置"。
        if (id == "tushare") return !get("tushare").isNullOrEmpty()
        val spec = KeyedSources.of(id) ?: return false
        return spec.fields.all { !get(id, it.key).isNullOrEmpty() }
    }

    /** 只显尾 4 位：`****a7f3`；没配返回 null。**永不返回完整 Key**。 */
    fun masked(id: String): String? {
        val v = get(id) ?: return null
        if (v.length <= 4) return "****"
        return "****" + v.takeLast(4)
    }

    fun save(id: String, values: Map<String, String>) {

        fileMissAt.remove(id)
        val w = writer ?: run {
            RuntimeLog.warn("key", "KeyStore 未绑定 writer，无法保存 $id 的 Key（只有探针/命令行会走到这里）")
            return
        }
        val spec = KeyedSources.of(id)
        val fields = spec?.fields?.map { it.key } ?: values.keys.toList()
        for (f in fields) {
            val v = values[f] ?: continue
            // 前缀校验：别把 `key.xxx` 之外的槽位写坏（历史名 `hithinkApiKey` 由 UI 侧同步，这里不管）
            w(KeyedSources.prefKeyOf(id, f), v.trim())
        }
    }

    fun clear(id: String) {
        fileMissAt.remove(id)
        val spec = KeyedSources.of(id) ?: return
        save(id, spec.fields.associate { it.key to "" })
    }

    /**
     * 这条源现在能不能用；可用返回 `null`，否则返回**人话**。
     *
     * 文案与 `SourceAdmin` 的腿表同源（"未配置 API Key（设置 → 数据源 → <名>）"），
     * 这样设置页、腿表、"我的"摘要三处不会各说一句。
     */
    fun usableReason(id: String): String? {
        if (id == "tushare") {
            return if (has("tushare")) null else "未配置 token（设置 → 数据源 → tushare）"
        }
        val spec = KeyedSources.of(id) ?: return null
        if (has(id)) return null
        return "未配置 API Key（设置 → 数据源 → ${spec.name}）"
    }
}

/**
 * 「检查连接」：**只打 [KeyedSourceSpec.testEndpoint]**，一次，不体检、不自动跑。
 *
 * 三条硬要求（lead 定）：进页面/启动都不发请求；成功只回「接口通了：<样例> <值>（<ms>）」，
 * 不许写"N 项能力可用"；没填 Key 时结果区是提示文案而不是红叉（由 UI 按 [KeyedSourceSpec] 决定语气）。
 */
object KeyedCheck {

    private const val TIMEOUT_MS = 12_000

    /** 返回 `Result.Ok("接口通了：AAPL 348.65（412ms）")` 或 `Result.Err(人话)`。 */
    fun check(id: String, values: Map<String, String> = emptyMap()): com.ceres.data.Result<String> {
        val spec = KeyedSources.of(id) ?: return com.ceres.data.Result.Err("未知的 Key 源：$id")
        if (spec.testEndpoint.isBlank()) {
            return com.ceres.data.Result.Err("${spec.name} 暂未接入自检（还没有客户端代码，先填上 Key 即可保存）")
        }
        val key = values[spec.primaryField]?.trim()?.takeIf { it.isNotEmpty() } ?: KeyStore.get(id, spec.primaryField)
        if (key.isNullOrEmpty()) {
            return com.ceres.data.Result.Err("还没填 ${spec.fields.first().label}")
        }
        val urlText = spec.testEndpoint.replace("{key}", key)
        val started = System.currentTimeMillis()
        return try {
            val conn = (URL(urlText).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Ceres-Android)")
                setRequestProperty("Accept", "application/json")
                if (spec.auth == KeyedSourceSpec.Auth.HEADER) {
                    setRequestProperty(spec.authHeader, key)
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            conn.disconnect()
            val ms = System.currentTimeMillis() - started
            if (code !in 200..299) {
                return com.ceres.data.Result.Err(httpMessage(code, body, ms))
            }
            val root = Json.tryParse(body)
            val value = valueAt(root, spec.valuePath)
            val label = spec.sample ?: spec.name
            com.ceres.data.Result.Ok(
                if (value == null) "接口通了（${ms}ms）" else "接口通了：$label $value（${ms}ms）",
            )
        } catch (e: Exception) {
            RuntimeLog.warn("key", "check($id) 失败：${e.javaClass.simpleName} ${e.message}")
            com.ceres.data.Result.Err(
                when (e) {
                    is java.net.SocketTimeoutException -> "连接超时（${TIMEOUT_MS / 1000}s）：网络或代理不通"
                    is java.net.UnknownHostException -> "域名解析失败：检查网络/代理（${e.message}）"
                    else -> "连接失败：${e.javaClass.simpleName}"
                },
            )
        }
    }


    private fun httpMessage(code: Int, body: String, ms: Long): String {
        val hint = when (code) {
            401, 403 -> "Key 无效或没有权限"
            429 -> "触发了频率限制，等一分钟再试"
            in 500..599 -> "对方服务器出错（稍后再试）"
            else -> "HTTP $code"
        }
        val snippet = body.trim().take(80).replace('\n', ' ')
        return if (snippet.isEmpty()) "$hint（${ms}ms）" else "$hint（${ms}ms）：$snippet"
    }

    private fun valueAt(root: JsonValue?, path: List<String>): String? {
        if (root == null || path.isEmpty()) return null
        var cur: JsonValue = root
        for (key in path) {
            cur = cur.get(key) ?: return null
        }
        val text = cur.toString().trim().trim('"')
        return text.takeIf { it.isNotEmpty() && it != "null" }
    }
}
