package com.ceres.ui.analysis

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.ui.data.WatchlistKvStore
import com.ceres.ui.data.WatchlistStorage
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.InvalidKeyException
import java.security.KeyFactory
import java.security.NoSuchAlgorithmException
import java.security.NoSuchProviderException
import java.security.Signature
import java.security.SignatureException
import java.security.spec.InvalidKeySpecException
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale


object FreeLlmCatalog {

    const val CATALOG_URL = "https://api.freellmapi.co/v1/latest"
    const val SEED_VERSION = "2026.12.20"
    const val MIN_CATALOG_VERSION = "2026.06.07"
    const val SYNC_INTERVAL_MS = 12 * 60 * 60 * 1000L
    /** 失败重试间隔：15 / 30 / 60 / 120 / 240 分钟（之后固定 4 小时）。 */
    val FAILED_RETRY_MS: LongArray = longArrayOf(15, 30, 60, 120, 240).map { it * 60_000L }.toLongArray()
    const val FETCH_TIMEOUT_MS = 20_000
    const val PINNED_PUBKEY_B64 = "MCowBQYDK2VwAyEAq9yv4+3EeyMHKsfVYBhkcz1lYgIXSUeHNnN6tNgYX3k="
    private const val MAX_BODY_BYTES = 4 * 1024 * 1024
    private const val KV_MODELS = "freellm.catalog.v1"
    private const val KV_STATE = "freellm.catalog.state.v1"
    /** "free · 200/hr per IP" -> 200（免费路由唯一的窗口型额度，headroom 用）。 */
    private val HOURLY_RE = Regex("""\s*(\d+)\s*/\s*hr""", RegexOption.IGNORE_CASE)
    /** 目录版本：`2026.12.20`，2026-12-21 起云端带构建后缀（`2026.12.21.8c08c6`）——后缀可有可无。 */
    private val VERSION_RE = Regex("""\d{4}\.\d{2}\.\d{2}(?:\.[0-9A-Za-z]+)*""")

    /** 我们支持免 Key 直连的平台。baseUrl 是固定的（含 /v1），不来自目录。 */
    data class Provider(val id: String, val name: String, val baseUrl: String)

    val PROVIDERS: List<Provider> = listOf(
        Provider("kilo", "Kilo", "https://api.kilo.ai/api/gateway/v1"),
        Provider("ovh", "OVH", "https://oai.endpoints.kepler.ai.cloud.ovh.net/v1"),
    )
    private val providerOrder: Map<String, Int> = PROVIDERS.mapIndexed { i, p -> p.id to i }.toMap()

    data class Model(
        val provider: String,
        val modelId: String,
        val displayName: String,
        val rank: Int,
        val contextWindow: Int,
        val quirks: Set<String>,
        /** 目录的 `speedRank`（1 = 最快；缺失/旧缓存给 0 = 未知）。路由的 speed 轴看实测，这里只作诊断。 */
        val speedRank: Int = 0,
        /** 目录的 `sizeLabel`（Frontier/Large/Medium/Small/Gateway 或 "120B MoE" 这类描述）。intelligence 轴用。 */
        val sizeLabel: String = "",
        /** 目录 `limits.rpm`（每分钟请求上限）。OVH 的 2 是**每个 IP** 的，所以路由按平台计数。 */
        val rpm: Int = 0,
        /** 目录 `limits.rpd`（免费路由多为 null，保留字段便于将来）。 */
        val rpd: Int = 0,
        /** 从 `monthlyTokenBudget` 的 "free · 200/hr per IP" 解析出的每小时上限（0 = 无）。 */
        val hourlyLimit: Int = 0,
        /** 目录 `supportsTools`；我们只发纯文本，留着便于诊断显示。 */
        val supportsTools: Boolean = true,
    ) {
        val key: String get() = "$provider/$modelId"
        val providerName: String get() = PROVIDERS.firstOrNull { it.id == provider }?.name ?: provider
        val chatUrl: String
            get() = PROVIDERS.firstOrNull { it.id == provider }?.baseUrl?.trimEnd('/')?.let { "$it/chat/completions" }.orEmpty()
        val label: String get() = displayName.ifBlank { modelId }
    }

    private data class Parsed(val version: String, val models: List<Model>)

    private data class Catalog(
        val version: String,
        val models: List<Model>,
        val savedAt: Long,
        val origin: String, // "seed" / "remote"
    )

    /** 目录同步状态（持久化在 kv 里；给探针/设置页读）。 */
    internal data class SyncState(
        val lastAttemptMs: Long = 0L,
        val lastSuccessMs: Long = 0L,
        val failCount: Int = 0,
        val lastError: String = "",
        val signature: String = "seed", // seed / verified / unsupported
    )

    /** 设置页要显示的快照。 */
    data class Status(
        val version: String,
        val modelCount: Int,
        val origin: String,
        val modelsSavedAt: Long,
        val lastAttemptMs: Long,
        val lastSuccessMs: Long,
        val failCount: Int,
        val lastError: String,
        val signature: String,
        val syncing: Boolean,
    )


    data class SyncResult(val ok: Boolean, val changed: Boolean, val message: String)

    // ---------------------------------------------------------------- 内置种子

    private val SEED_MODELS: List<Model> = listOf(
        Model("kilo", "nvidia/nemotron-3.5-super-vl:free", "Nemotron 3.5 Super VL (Free)", 50, 1000000, setOf("nvidia-trial-oct15-evening"), speedRank = 10, sizeLabel = "120B MoE", rpm = 0, hourlyLimit = 0, supportsTools = false),
        Model("kilo", "stealth/glyph-cluster", "Glyph Cluster", 50, 256000, setOf("kilo-oct27-stealth-glyph-cluster"), speedRank = 10, sizeLabel = "Gateway", rpm = 0, hourlyLimit = 0, supportsTools = false),
        Model("kilo", "nvidia/nemotron-3-ultra-550b-a55b:free", "Nemotron 3 Ultra 550B (Kilo)", 61, 1000000, setOf("keyless-anonymous"), speedRank = 9, sizeLabel = "Large", rpm = 0, hourlyLimit = 200, supportsTools = true),
        Model("kilo", "kilo-auto/free", "Kilo Auto Free", 79, 256000, setOf("keyless-anonymous", "kilo-auto-token-room"), speedRank = 10, sizeLabel = "Medium", rpm = 0, hourlyLimit = 200, supportsTools = true),
        Model("kilo", "nvidia/nemotron-3.5-lightning:free", "Nemotron 3.5 Lightning (Kilo)", 81, 1048576, setOf("keyless-anonymous"), speedRank = 2, sizeLabel = "Medium", rpm = 0, hourlyLimit = 200, supportsTools = true),
        Model("kilo", "openrouter/free", "Free Router (Kilo)", 81, 200000, setOf("keyless-anonymous"), speedRank = 10, sizeLabel = "Medium", rpm = 0, hourlyLimit = 200, supportsTools = true),
        Model("kilo", "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free", "Nemotron 3 Nano Omni Reasoning (Kilo)", 89, 256000, setOf("keyless-anonymous"), speedRank = 9, sizeLabel = "Medium", rpm = 0, hourlyLimit = 200, supportsTools = false),
        Model("ovh", "Qwen3.8-27B", "Qwen3.8 27B (OVH)", 39, 262144, setOf("ovh-anon-trickle", "keyless-anonymous", "ovh-qwen-think-trace", "reasoning-token-room"), speedRank = 9, sizeLabel = "Frontier", rpm = 2, hourlyLimit = 0, supportsTools = true),
        Model("ovh", "Qwen3.6-27B", "Qwen3.6 27B (OVH)", 65, 131072, setOf("ovh-anon-trickle", "keyless-anonymous", "ovh-qwen-think-trace", "reasoning-token-room"), speedRank = 9, sizeLabel = "Large", rpm = 2, hourlyLimit = 0, supportsTools = true),
        Model("ovh", "Qwen3.5-397B-A17B", "Qwen3.5 397B (OVH)", 71, 262144, setOf("ovh-anon-trickle", "keyless-anonymous"), speedRank = 9, sizeLabel = "Large", rpm = 2, hourlyLimit = 0, supportsTools = true),
        Model("ovh", "Qwen3.5-9B", "Qwen3.5 9B (OVH)", 79, 262144, setOf("ovh-anon-trickle", "keyless-anonymous"), speedRank = 9, sizeLabel = "Medium", rpm = 2, hourlyLimit = 0, supportsTools = true),
        Model("ovh", "gpt-oss-120b", "GPT-OSS 120B (OVH)", 83, 131072, setOf("ovh-anon-trickle", "keyless-anonymous"), speedRank = 9, sizeLabel = "Medium", rpm = 2, hourlyLimit = 0, supportsTools = true),
        Model("ovh", "gpt-oss-20b", "GPT-OSS 20B (OVH)", 89, 131072, setOf("ovh-anon-trickle", "keyless-anonymous", "reasoning-token-room"), speedRank = 10, sizeLabel = "Medium", rpm = 2, hourlyLimit = 0, supportsTools = true),
        Model("ovh", "Meta-Llama-3_3-70B-Instruct", "Llama 3.3 70B (OVH)", 91, 131072, setOf("ovh-anon-trickle", "keyless-anonymous"), speedRank = 9, sizeLabel = "Medium", rpm = 2, hourlyLimit = 0, supportsTools = true),
        Model("ovh", "Mistral-Small-3.2-24B-Instruct-2506", "Mistral Small 3.2 24B (OVH)", 91, 131072, setOf("ovh-anon-trickle", "keyless-anonymous"), speedRank = 9, sizeLabel = "Medium", rpm = 2, hourlyLimit = 0, supportsTools = true),
        Model("ovh", "Qwen2.5-VL-72B-Instruct", "Qwen2.5 VL 72B (OVH)", 92, 32768, setOf("ovh-anon-trickle", "keyless-anonymous"), speedRank = 9, sizeLabel = "Small", rpm = 2, hourlyLimit = 0, supportsTools = false),
        Model("ovh", "DeepSeek-V4.1-Flash-1017", "DeepSeek-V4.1-Flash-1017 (OVH AI Endpoints)", 220, 1048576, emptySet(), speedRank = 20, sizeLabel = "Gateway", rpm = 2, hourlyLimit = 0, supportsTools = false),
        Model("ovh", "gemma-4-26b-a4b", "gemma-4-26b-a4b (OVH AI Endpoints)", 220, 262144, emptySet(), speedRank = 20, sizeLabel = "Gateway", rpm = 2, hourlyLimit = 0, supportsTools = false),
        Model("ovh", "laguna-xs-2.1", "laguna-xs-2.1 (OVH AI Endpoints)", 220, 131072, emptySet(), speedRank = 20, sizeLabel = "Gateway", rpm = 2, hourlyLimit = 0, supportsTools = false),
        Model("ovh", "nemotron3-nano-30b", "nemotron3-nano-30b (OVH AI Endpoints)", 220, 262144, emptySet(), speedRank = 20, sizeLabel = "Gateway", rpm = 2, hourlyLimit = 0, supportsTools = false),
        Model("ovh", "nemotron3-omni-30b", "nemotron3-omni-30b (OVH AI Endpoints)", 220, 131072, emptySet(), speedRank = 20, sizeLabel = "Gateway", rpm = 2, hourlyLimit = 0, supportsTools = false),
        Model("ovh", "qwen3-vl-30b-a3b", "qwen3-vl-30b-a3b (OVH AI Endpoints)", 220, 32768, emptySet(), speedRank = 20, sizeLabel = "Gateway", rpm = 2, hourlyLimit = 0, supportsTools = false),
        Model("ovh", "qwen3.6-35b-a3b", "qwen3.6-35b-a3b (OVH AI Endpoints)", 220, 262144, emptySet(), speedRank = 20, sizeLabel = "Gateway", rpm = 2, hourlyLimit = 0, supportsTools = false),
    )

    private val SEED_CATALOG = Catalog(SEED_VERSION, routingOrder(SEED_MODELS), 0L, "seed")

    // ---------------------------------------------------------------- 状态/测试钩子

    private val lock = Any()
    @Volatile private var loaded = false
    @Volatile private var syncing = false
    @Volatile private var catalog: Catalog = SEED_CATALOG
    @Volatile private var state: SyncState = SyncState()
    private var kvOverride: WatchlistKvStore? = null

    /** 探针用：把目录地址换成本地假服务（生产永远 null = [CATALOG_URL]）。 */
    internal var catalogUrlOverride: String? = null
    /** 探针用：换验签公钥（生产永远 null = [PINNED_PUBKEY_B64]）。 */
    internal var pubKeyOverrideB64: String? = null

    /** 探针用：换 kv 并重新从磁盘加载。传 null 恢复默认（WatchlistStorage.kv）。 */
    internal fun installForTest(store: WatchlistKvStore?) {
        synchronized(lock) {
            kvOverride = store
            loaded = false
        }
        ensureLoaded()
    }

    /** 清空内存缓存并重新从 kv 读取（模拟 App 冷启动）。 */
    internal fun reloadForTest() {
        synchronized(lock) { loaded = false }
        ensureLoaded()
    }

    private fun store(): WatchlistKvStore? = kvOverride ?: WatchlistStorage.kv

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val kv = store()
            var stored: Catalog? = null
            var st: SyncState? = null
            if (kv != null) {
                stored = runCatching { decodeCatalog(kv.get(KV_MODELS)) }.getOrNull()
                st = runCatching { decodeState(kv.get(KV_STATE)) }.getOrNull()
            }
            catalog = when {
                stored == null -> SEED_CATALOG
                compareVersion(stored.version, SEED_VERSION) > 0 -> stored
                else -> SEED_CATALOG
            }
            state = st ?: SyncState()
            loaded = true
        }
    }

    // ---------------------------------------------------------------- 对外读取

    /** 当前可用的免费模型（已按路由顺序排好：kilo 优先，再按 rank 升序）。 */
    fun candidates(): List<Model> {
        ensureLoaded()
        return catalog.models
    }

    fun status(): Status {
        ensureLoaded()
        val c = catalog
        val s = state
        return Status(
            version = c.version,
            modelCount = c.models.size,
            origin = c.origin,
            modelsSavedAt = c.savedAt,
            lastAttemptMs = s.lastAttemptMs,
            lastSuccessMs = s.lastSuccessMs,
            failCount = s.failCount,
            lastError = s.lastError,
            signature = s.signature,
            syncing = syncing,
        )
    }

    /** App 启动时调一次：若已到 12h 检查窗口就在后台线程拉一次，不阻塞任何东西。 */
    fun warmUp() {
        runCatching {
            Thread({ runCatching { refreshIfDue() } }, "free-llm-catalog").apply { isDaemon = true }.start()
        }
    }

    // ---------------------------------------------------------------- 同步规则（纯函数，探针可断言）

    internal fun retryDelayMsAfterFailure(failCount: Int): Long =
        FAILED_RETRY_MS[(failCount - 1).coerceIn(0, FAILED_RETRY_MS.lastIndex)]

    /** 是否到了该检查目录的时间（纯函数，参数化的 now 让探针可复现）。 */
    internal fun isSyncDue(s: SyncState, nowMs: Long): Boolean {
        if (s.lastSuccessMs > 0 && nowMs - s.lastSuccessMs < SYNC_INTERVAL_MS) return false
        if (s.failCount > 0 && s.lastAttemptMs > 0 && nowMs - s.lastAttemptMs < retryDelayMsAfterFailure(s.failCount)) return false
        return true
    }

    // ---------------------------------------------------------------- 版本/解析

    internal fun compareVersion(a: String, b: String): Int {
        val pa = a.trim().split('.')
        val pb = b.trim().split('.')
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val xs = pa.getOrNull(i).orEmpty()
            val ys = pb.getOrNull(i).orEmpty()
            val x = xs.toIntOrNull()
            val y = ys.toIntOrNull()
            // 数字段按数值比；带构建后缀的段（如 8c08c6）按字典序比，缺段 = 空串（小于任何后缀）。
            val c = if (x != null && y != null) x.compareTo(y) else xs.compareTo(ys)
            if (c != 0) return c
        }
        return 0
    }


    internal fun routingOrder(list: List<Model>): List<Model> = LlmRouter.staticOrder(list)

    /** 解析目录 JSON（远程响应与本地存盘共用）。格式不对返回 null。 */
    internal fun parseCatalog(body: String): Pair<String, List<Model>>? = parseCatalogDetailed(body).first


    internal fun parseCatalogDetailed(body: String): Pair<Pair<String, List<Model>>?, String> {
        val root = Json.tryParse(body) ?: return null to "不是合法 JSON"
        val version = root["version"]?.asStringOrNull()?.trim().orEmpty()
        if (version.isEmpty()) return null to "缺 version 字段"
        if (!VERSION_RE.matches(version)) return null to "version 格式无法识别（$version）"
        val models = parseModels(root)
        if (models.isEmpty()) return null to "models 为空（或没有 kilo / ovh 的可用模型）"
        return (version to models) to ""
    }

    private fun parseModels(root: JsonValue): List<Model> {
        val out = ArrayList<Model>()
        val seen = HashSet<String>()
        for (v in root.list("models")) {
            val platform = v["platform"]?.asStringOrNull()?.trim()?.lowercase(Locale.ROOT) ?: continue
            if (platform !in providerOrder) continue
            if (v["enabled"]?.asBoolOr(true) == false) continue
            val id = v["modelId"]?.asStringOrNull()?.trim() ?: continue
            if (id.isEmpty() || id.length > 200) continue
            if (id.any { it.isWhitespace() || it.code < 0x20 }) continue
            // contextWindow 为 null 的是 TTS/非聊天模型（如 OVH nvr-tts）；没有聊天窗口的不收
            val ctxRaw = v["contextWindow"] ?: continue
            if (ctxRaw is JsonValue.Null) continue
            val ctx = ctxRaw.asLongOr(0L).toInt()
            if (ctx <= 0) continue
            val quirks = v.list("quirks").mapNotNull { q ->
                when (q) {
                    is JsonValue.Str -> q.value
                    else -> q["slug"]?.asStringOrNull()
                }
            }.filter { it.isNotBlank() }.toSet()
            // 安全审核模型只回审核标签，不做聊天/润色
            if ("safety-classifier-output" in quirks) continue
            val key = "$platform/$id"
            if (!seen.add(key)) continue
            val name = v["displayName"]?.asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: id
            val rank = v["intelligenceRank"]?.takeIf { it !is JsonValue.Null }?.asIntOr(999) ?: 999
            val speedRank = v["speedRank"]?.takeIf { it !is JsonValue.Null }?.asIntOr(0) ?: 0
            val sizeLabel = v["sizeLabel"]?.takeIf { it !is JsonValue.Null }?.asStringOrNull()?.trim()?.take(40) ?: ""
            val limits = v["limits"]
            val rpm = limits?.get("rpm")?.takeIf { it !is JsonValue.Null }?.asIntOr(0) ?: 0
            val rpd = limits?.get("rpd")?.takeIf { it !is JsonValue.Null }?.asIntOr(0) ?: 0
            val budgetText = v["monthlyTokenBudget"]?.asStringOrNull().orEmpty()
            val hourly = HOURLY_RE.find(budgetText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val tools = v["supportsTools"]?.asBoolOr(true) ?: true
            out += Model(
                platform, id, name, rank.coerceAtLeast(0), ctx, quirks,
                speedRank = speedRank.coerceAtLeast(0),
                sizeLabel = sizeLabel,
                rpm = rpm.coerceAtLeast(0),
                rpd = rpd.coerceAtLeast(0),
                hourlyLimit = hourly.coerceAtMost(100_000),
                supportsTools = tools,
            )
        }
        return routingOrder(out)
    }

    // ---------------------------------------------------------------- 同步动作

    /**
     * 到了窗口才检查（App 启动 / 打开设置页时调）。未到时间直接返回 ok=true/changed=false。
     */
    fun refreshIfDue(nowMs: Long = System.currentTimeMillis()): SyncResult {
        ensureLoaded()
        if (!isSyncDue(state, nowMs)) return SyncResult(ok = true, changed = false, message = "未到检查时间")
        return doSync(nowMs, useSince = true)
    }

    /** 手动检查：忽略 12h 窗口，但同时间内已有请求在飞时不并发。 */
    fun syncNow(nowMs: Long = System.currentTimeMillis()): SyncResult {
        ensureLoaded()
        return doSync(nowMs, useSince = false)
    }

    private fun doSync(nowMs: Long, useSince: Boolean): SyncResult {
        synchronized(lock) {
            if (syncing) return SyncResult(false, false, "正在检查更新…")
            syncing = true
        }
        try {
            val current = catalog.version
            val base = catalogUrlOverride ?: CATALOG_URL
            val url = if (useSince) "$base${if (base.contains('?')) '&' else '?'}since=$current" else base
            val fetched = try {
                httpGet(url)
            } catch (e: Exception) {
                val msg = "目录拉取失败：${e.message?.take(80) ?: e.javaClass.simpleName}"
                recordFailure(nowMs, msg)
                return SyncResult(false, false, msg)
            }
            if (fetched.code == 304) {
                recordSuccess(nowMs, unchangedSignature = null)
                return SyncResult(true, false, "已是最新（$current）")
            }
            if (fetched.code !in 200..299) {
                val msg = "目录拉取失败：HTTP ${fetched.code}"
                recordFailure(nowMs, msg)
                return SyncResult(false, false, msg)
            }
            val sig = verifySignature(fetched.body, fetched.signatureB64)
            if (sig == SigCheck.INVALID) {
                val msg = "目录签名校验不通过，已丢弃"
                recordFailure(nowMs, msg)
                return SyncResult(false, false, msg)
            }
            val bodyText = String(fetched.body, Charsets.UTF_8)
            val (parsed, parseWhy) = parseCatalogDetailed(bodyText)
            if (parsed == null) {
                val msg = "目录格式不符合预期：$parseWhy"
                recordFailure(nowMs, msg)
                return SyncResult(false, false, msg)
            }
            val (version, models) = parsed
            if (compareVersion(version, MIN_CATALOG_VERSION) < 0) {
                recordSuccess(nowMs, unchangedSignature = sig.stateName())
                return SyncResult(true, false, "云端目录 $version 低于内置基线，已忽略")
            }
            if (compareVersion(version, current) <= 0) {
                recordSuccess(nowMs, unchangedSignature = sig.stateName())
                return SyncResult(true, false, "已是最新（$current）")
            }
            val newCatalog = Catalog(version, models, nowMs, "remote")
            val newState = state.copy(
                lastAttemptMs = nowMs,
                lastSuccessMs = nowMs,
                failCount = 0,
                lastError = "",
                signature = sig.stateName(),
            )
            synchronized(lock) {
                catalog = newCatalog
                state = newState
                val kv = store()
                runCatching { kv?.put(KV_MODELS, encodeCatalog(newCatalog)) }
                runCatching { kv?.put(KV_STATE, encodeState(newState)) }
            }
            return SyncResult(true, true, "已更新到 $version（${models.size} 个可用模型）")
        } finally {
            synchronized(lock) { syncing = false }
        }
    }

    private fun SigCheck.stateName(): String = when (this) {
        SigCheck.OK -> "verified"
        SigCheck.UNSUPPORTED -> "unsupported"
        SigCheck.INVALID -> "invalid"
    }

    private fun recordFailure(nowMs: Long, msg: String) {
        synchronized(lock) {
            val ns = state.copy(
                lastAttemptMs = nowMs,
                failCount = state.failCount + 1,
                lastError = msg.take(160),
            )
            state = ns
            runCatching { store()?.put(KV_STATE, encodeState(ns)) }
        }
    }

    private fun recordSuccess(nowMs: Long, unchangedSignature: String?) {
        synchronized(lock) {
            val ns = state.copy(
                lastAttemptMs = nowMs,
                lastSuccessMs = nowMs,
                failCount = 0,
                lastError = "",
                signature = unchangedSignature ?: state.signature,
            )
            state = ns
            runCatching { store()?.put(KV_STATE, encodeState(ns)) }
        }
    }

    // ---------------------------------------------------------------- 验签 / 拉取

    internal enum class SigCheck { OK, INVALID, UNSUPPORTED }


    internal fun verifySignature(
        bytes: ByteArray,
        signatureB64: String?,
        pubKeyB64: String? = null,
    ): SigCheck {
        if (signatureB64.isNullOrBlank()) return SigCheck.INVALID
        return try {
            val keyDer = Base64.getDecoder().decode(pubKeyB64 ?: pubKeyOverrideB64 ?: PINNED_PUBKEY_B64)
            val sigBytes = Base64.getDecoder().decode(signatureB64.trim())
            val pub = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(keyDer))
            val verifier = Signature.getInstance("Ed25519")
            verifier.initVerify(pub)
            verifier.update(bytes)
            if (verifier.verify(sigBytes)) SigCheck.OK else SigCheck.INVALID
        } catch (e: NoSuchAlgorithmException) {
            SigCheck.UNSUPPORTED
        } catch (e: NoSuchProviderException) {
            SigCheck.UNSUPPORTED
        } catch (e: InvalidKeySpecException) {
            SigCheck.UNSUPPORTED
        } catch (e: InvalidKeyException) {
            SigCheck.INVALID
        } catch (e: SignatureException) {
            SigCheck.INVALID
        } catch (e: IllegalArgumentException) {
            SigCheck.INVALID
        }
    }

    private class Fetched(val code: Int, val body: ByteArray, val signatureB64: String?)

    private fun httpGet(url: String): Fetched {
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 5_000
            conn.readTimeout = FETCH_TIMEOUT_MS
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "ceres-android/FreeLlmCatalog")
            val code = conn.responseCode
            val sig = conn.getHeaderField("x-catalog-signature")
            if (code == 304) return Fetched(code, ByteArray(0), sig)
            if (code !in 200..299) {
                val detail = runCatching {
                    conn.errorStream?.readBytes()?.toString(Charsets.UTF_8)
                }.getOrNull().orEmpty().replace(Regex("\\s+"), " ").take(80)
                throw IllegalStateException("HTTP $code${if (detail.isBlank()) "" else " · $detail"}")
            }
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            conn.inputStream.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_BODY_BYTES) throw IllegalStateException("响应过大")
                    out.write(buf, 0, n)
                }
            }
            return Fetched(code, out.toByteArray(), sig)
        } finally {
            conn.disconnect()
        }
    }

    // ---------------------------------------------------------------- 存盘编码（与远程目录同 schema 子集）

    private fun escape(s: String): String = buildString(s.length + 4) {
        for (c in s) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n', '\r', '\t' -> append(' ')
                else -> if (c < ' ') append(' ') else append(c)
            }
        }
    }

    private fun encodeCatalog(c: Catalog): String = buildString(4096) {
        append("{\"version\":\"").append(escape(c.version)).append("\",\"savedAt\":").append(c.savedAt).append(",\"models\":[")
        c.models.forEachIndexed { i, m ->
            if (i > 0) append(',')
            append("{\"platform\":\"").append(escape(m.provider)).append("\"")
            append(",\"modelId\":\"").append(escape(m.modelId)).append("\"")
            append(",\"displayName\":\"").append(escape(m.displayName)).append("\"")
            append(",\"intelligenceRank\":").append(m.rank)
            append(",\"contextWindow\":").append(m.contextWindow)
            append(",\"speedRank\":").append(m.speedRank)
            append(",\"sizeLabel\":\"").append(escape(m.sizeLabel)).append("\"")
            append(",\"limits\":{\"rpm\":").append(if (m.rpm > 0) m.rpm else "null")
            append(",\"rpd\":").append(if (m.rpd > 0) m.rpd else "null").append('}')
            append(",\"monthlyTokenBudget\":\"").append(escape(if (m.hourlyLimit > 0) "free · ${m.hourlyLimit}/hr per IP" else "")).append("\"")
            append(",\"supportsTools\":").append(m.supportsTools)
            append(",\"enabled\":true,\"quirks\":[")
            m.quirks.forEachIndexed { j, q ->
                if (j > 0) append(',')
                append('"').append(escape(q)).append('"')
            }
            append("]}")
        }
        append("]}")
    }

    private fun decodeCatalog(text: String?): Catalog? {
        if (text.isNullOrBlank()) return null
        val root = Json.tryParse(text) ?: return null
        val version = root["version"]?.asStringOrNull()?.trim() ?: return null
        if (!VERSION_RE.matches(version)) return null
        val models = parseModels(root)
        if (models.isEmpty()) return null
        val savedAt = root["savedAt"]?.asLongOr(0L) ?: 0L
        return Catalog(version, models, savedAt, "remote")
    }

    private fun encodeState(s: SyncState): String = buildString(256) {
        append("{\"lastAttempt\":").append(s.lastAttemptMs)
        append(",\"lastSuccess\":").append(s.lastSuccessMs)
        append(",\"failCount\":").append(s.failCount)
        append(",\"lastError\":\"").append(escape(s.lastError)).append("\"")
        append(",\"signature\":\"").append(escape(s.signature)).append("\"}")
    }

    private fun decodeState(text: String?): SyncState? {
        if (text.isNullOrBlank()) return null
        val root = Json.tryParse(text) ?: return null
        return SyncState(
            lastAttemptMs = root["lastAttempt"]?.asLongOr(0L) ?: 0L,
            lastSuccessMs = root["lastSuccess"]?.asLongOr(0L) ?: 0L,
            failCount = root["failCount"]?.asIntOr(0) ?: 0,
            lastError = root["lastError"]?.asStringOrNull().orEmpty(),
            signature = root["signature"]?.asStringOrNull() ?: "seed",
        )
    }
}
