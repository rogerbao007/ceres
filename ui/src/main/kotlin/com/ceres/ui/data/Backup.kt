package com.ceres.ui.data

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.MarketMode
import com.ceres.data.units.FastDouble
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.PrefSpecs
import java.io.File
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext



/** 当前备份格式版本。加字段不必升版本，**语义变了才升**（升了旧版本要能读懂新文件里的缺省）。 */
const val BACKUP_FORMAT_VERSION: Int = 2


internal val BACKUP_KV_KEYS: List<String> = emptyList()

/** 备份文件的默认前缀，云端/本地一致，便于人肉辨认。 */
private const val BACKUP_PREFIX = "ceres-backup"


private const val BACKUP_UA = "1.9.13"

/**
 * 一份完整备份。
 *
 * 全部业务数据都存成**字符串**（`prefs` / `watchlists`），不是因为懒：
 * - 设置里 Int/Float/Bool/String 混着放，用字符串统一中转后，导入时逐键按 [DisplayPrefs.prefSpecs]
 *   的类型各自解析，坏一个键就只报那一个键，不会整份失败；
 * - 自选本来就是文本格式（`分类|secid,secid`），原样带走，将来格式升级也不用改备份层。
 */
data class BackupPayload(
    val version: Int = BACKUP_FORMAT_VERSION,
    val createdAt: Long = System.currentTimeMillis(),
    val appVersion: String = "",
    val prefs: Map<String, String> = emptyMap(),
    /** 键是市场代号 CN/HK/US/FUT，值是 `watchlist.<mode>.v2` 的原文。 */
    val watchlists: Map<String, String> = emptyMap(),
    /** 每个市场的分类名顺序（人肉可读 + 将来做选择性恢复用）。 */
    val categories: Map<String, String>? = null,
    /** 提醒规则原文。目前只有 A 股一份，留成字符串避免和告警模块的序列化绑死。 */
    val alerts: String? = null,

    val kv: Map<String, String>? = null,
) {
    /** 简要描述：设置了多少键、几个市场、文件多大。UI 与日志共用。 */
    fun summary(): String {
        val markets = watchlists.keys.sorted()
        val kvText = if (kv.isNullOrEmpty()) "" else " · ${kv.size} 份量化/分析数据"
        val alertText = if (alerts.isNullOrBlank()) "" else " · 预警 ${alerts.lineSequence().count { it.isNotBlank() }} 条"
        return "${prefs.size} 项设置 · ${markets.size} 个市场自选（${markets.joinToString("/")}）$kvText$alertText"
    }
}


class BackupFormatException(message: String) : Exception(message)

/**
 * 编解码。
 *
 * 解析复用 `data` 模块的 [Json]（模块内共用、跨平台、零依赖）；编码没有现成的 encoder，
 * 所以这里手写一份——只有一层对象 + 一层字符串 map，20 行就够，引一个序列化库反而要处理
 * ProGuard/R8 的反射规则。
 */
object BackupCodec {

    /** 一份备份 JSON 的中文顿号分隔缩进版本：人肉可读，也能直接 diff。 */
    fun encode(payload: BackupPayload): String {
        val sb = StringBuilder(4096)
        sb.append("{\n")
        sb.append("  \"format\": \"ceres-backup\",\n")
        sb.append("  \"version\": ").append(payload.version).append(",\n")
        sb.append("  \"createdAt\": ").append(payload.createdAt).append(",\n")
        sb.append("  \"createdAtText\": \"").append(esc(formatStamp(payload.createdAt, "yyyy-MM-dd HH:mm:ss"))).append("\",\n")
        sb.append("  \"appVersion\": \"").append(esc(payload.appVersion)).append("\",\n")
        // 段的顺序固定：prefs → watchlists → categories → alerts → kv。
        // `last` 参数以前是手算的（每加一段就要改前面所有段），漏改会输出非法 JSON；
        // 现在先算"后面还有没有段"，加段只改这一处。
        val kv = payload.kv.orEmpty()
        val afterPrefs = payload.watchlists.isNotEmpty() || payload.categories != null || payload.alerts != null || kv.isNotEmpty()
        val afterWatch = payload.categories != null || payload.alerts != null || kv.isNotEmpty()
        val afterCats = payload.alerts != null || kv.isNotEmpty()
        val afterAlerts = kv.isNotEmpty()
        appendMap(sb, "prefs", payload.prefs, last = !afterPrefs)
        if (payload.watchlists.isNotEmpty()) {
            sb.append(",\n")
            appendMap(sb, "watchlists", payload.watchlists, last = !afterWatch)
        }
        payload.categories?.let { cats ->
            sb.append(",\n")
            appendMap(sb, "categories", cats, last = !afterCats)
        }
        payload.alerts?.let { a ->
            sb.append(",\n  \"alerts\": \"").append(esc(a)).append("\"")
        }
        if (kv.isNotEmpty()) {
            sb.append(",\n")
            appendMap(sb, "kv", kv, last = true)
        }
        sb.append("\n}\n")
        return sb.toString()
    }


    fun decode(text: String): BackupPayload {
        if (text.isBlank()) throw BackupFormatException("文件是空的")
        val root = try {
            Json.parse(text)
        } catch (e: Exception) {
            throw BackupFormatException("不是合法的 JSON：${e.message ?: "解析失败"}")
        }
        val version = root["version"]?.asIntOr(0) ?: 0
        if (version <= 0) throw BackupFormatException("缺少 version 字段，不像是本应用的备份")
        if (version > BACKUP_FORMAT_VERSION) {
            throw BackupFormatException("备份格式版本 $version 高于本机支持的 $BACKUP_FORMAT_VERSION，请先升级 App")
        }
        return BackupPayload(
            version = version,
            createdAt = root["createdAt"]?.asLongOr(0L) ?: 0L,
            appVersion = root["appVersion"]?.asStringOrNull() ?: "",
            prefs = stringMap(root["prefs"]),
            watchlists = stringMap(root["watchlists"]),
            categories = root["categories"]?.let { stringMap(it) }?.ifEmpty { null },
            alerts = root["alerts"]?.asStringOrNull(),
            kv = root["kv"]?.let { stringMap(it) }?.filterKeys { it in BACKUP_KV_KEYS }?.ifEmpty { null },
        )
    }

    /** 安全版：不抛异常，返回 null + 原因（UI 里"预览文件信息"用这个）。 */
    fun decodeOrError(text: String): Pair<BackupPayload?, String?> =
        try {
            decode(text) to null
        } catch (e: BackupFormatException) {
            null to (e.message ?: "无法解析")
        }

    private fun stringMap(v: JsonValue?): Map<String, String> {
        if (v == null) return emptyMap()
        val fields = v.asObject()
        if (fields.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>(fields.size)
        fields.forEach { (k, value) -> out[k] = value.asStringOrNull() ?: value.toString() }
        return out
    }

    private fun appendMap(sb: StringBuilder, name: String, map: Map<String, String>, last: Boolean) {
        sb.append("  \"").append(name).append("\": {")
        if (map.isEmpty()) {
            sb.append("}")
            return
        }
        sb.append('\n')
        var i = 0
        map.forEach { (k, v) ->
            sb.append("    \"").append(esc(k)).append("\": \"").append(esc(v)).append('"')
            if (++i < map.size) sb.append(',')
            sb.append('\n')
        }
        sb.append("  }")
    }

    /** JSON 字符串转义：控制字符全部走 \\u，中文原样保留（UTF-8 落盘，人肉可读）。 */
    private fun esc(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') {
                    sb.append(String.format(Locale.US, "\\u%04x", c.code))
                } else {
                    sb.append(c)
                }
            }
        }
        return sb.toString()
    }
}


fun backupFileName(at: Long = System.currentTimeMillis()): String =
    "$BACKUP_PREFIX-${formatStamp(at, "yyyyMMdd-HHmm")}.json"

private fun formatStamp(at: Long, pattern: String): String =

    // 不设时区会按设备时区生成；GMT 真机上"今天 00:30 的备份"会叫成前一天。
    SimpleDateFormat(pattern, Locale.US).apply {
        timeZone = com.ceres.data.clock.MarketClock.ZONE
    }.format(Date(at))

/**
 * 把 WebDAV 的 `getlastmodified`（RFC 1123 文本）解析成毫秒时间戳，解析不了返回 null。
 *
 * 为什么必须解析：该字段以**星期名**开头（`Mon, 22 Dec 2026 09:00:00 GMT`），
 * 字典序 ≠ 时间序（W>T>S>M>F）。云端"取最新一份"曾经就是按字典序取的（r3d-07）。
 * 两种写法都认：标准 RFC 1123（`GMT`）与带数字时区（`+0800`）。
 */
fun remoteModifiedEpoch(text: String): Long? {
    val raw = text.trim()
    if (raw.isEmpty()) return null
    for (pattern in listOf("EEE, dd MMM yyyy HH:mm:ss zzz", "EEE, dd MMM yyyy HH:mm:ss Z", "yyyy-MM-dd'T'HH:mm:ss'Z'")) {
        val parsed = runCatching {
            // lenient = true：个别服务器给 "Mon, 22 Dec 2026 09:00:00"（缺时区）也当 UTC 读
            val fmt = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }
            fmt.parse(raw)?.time
        }.getOrNull()
        if (parsed != null) return parsed
    }
    return null
}


internal fun sortRemoteNewestFirst(files: List<RemoteBackup>): List<RemoteBackup> =
    files.sortedWith(
        compareByDescending<RemoteBackup> { remoteModifiedEpoch(it.lastModified) ?: Long.MIN_VALUE }
            .thenByDescending { it.name }
    )

/** 一份远程备份条目的元信息（PROPFIND 结果）。 */
data class RemoteBackup(
    val name: String,
    val sizeBytes: Long,
    val lastModified: String,
)


data class BackupOutcome(
    val ok: Boolean,
    val message: String,
    val data: String? = null,
)

/**
 * 采集与落地。
 *
 * `prefs` 走 [DisplayPrefs.snapshot]，自选走 `WatchlistStorage.kv` 的原始文本
 * （`watchlist.<mode>.v2`）——原件带走，避免"还原时用 decode 逻辑再解一遍、结果丢分类顺序"。
 */
object BackupCollector {

    /** 四个市场 → 存储键。用 [MarketMode] 而不是手写字符串，市场增减时这里编译期就会报。 */
    val markets: List<MarketMode> = listOf(MarketMode.CN, MarketMode.HK, MarketMode.US, MarketMode.FUT)



    val excludedKeys: Set<String> = setOf(
        "webdavUrl", "webdavUser", "webdavPassword", "webdavPath",
        "analysisLlmEndpoint", // 端点常带内网地址/自建网关，跨设备导入通常是错的
        "analysisLlmApiKey",   // 密钥绝不跟着 JSON 到处跑
    )


    fun collect(appVersion: String, alerts: String? = null): BackupPayload {
        val watch = LinkedHashMap<String, String>()
        val cats = LinkedHashMap<String, String>()
        markets.forEach { mode ->
            val key = WatchlistStorage.keyOf(mode)
            val raw = WatchlistStorage.kv?.get(key)
            if (!raw.isNullOrBlank()) {
                watch[mode.key] = raw
                cats[mode.key] = categoryNames(raw)
            }
        }
        return BackupPayload(
            version = BACKUP_FORMAT_VERSION,
            createdAt = System.currentTimeMillis(),
            appVersion = appVersion,
            // 第二道闸：即便某个键将来被标成 inBackup=true，只要它在 `PrefSpecs.secretKeys` 里也不出门
            //（凭据永远不进备份，连密文都不进 —— 密文换机也解不开，只会让人以为"恢复了其实没有"）。
            prefs = DisplayPrefs.snapshot()
                .filterKeys { it !in excludedKeys && !PrefSpecs.isSecret(it) },
            watchlists = watch,
            categories = cats.ifEmpty { null },
            alerts = alerts ?: com.ceres.ui.AlertStorage.encodedOrNull(com.ceres.ui.AlertStorage.load()),
            kv = BACKUP_KV_KEYS.mapNotNull { k -> WatchlistStorage.kv?.get(k)?.takeIf { it.isNotBlank() }?.let { k to it } }
                .toMap()
                .ifEmpty { null },
        )
    }

    /**
     * 应用一份备份。
     *
     * 顺序是刻意的：**全部校验通过才动手**，动手过程中任何一步抛异常就把设置与自选都还原回
     * 导入前的样子（[BackupOutcome.message] 里会写"已回滚"）。
     */
    fun apply(payload: BackupPayload): BackupOutcome {
        if (payload.version > BACKUP_FORMAT_VERSION) {
            return BackupOutcome(false, "备份来自更新的版本（格式 ${payload.version}），本机只支持 $BACKUP_FORMAT_VERSION")
        }
        // ── 1. 校验：设置键的类型与范围（不落地，纯解析检查）
        val badPrefs = payload.prefs.keys.filter { key ->
            val spec = DisplayPrefs.prefSpecs.firstOrNull { it.key == key } ?: return@filter false // 未知键：忽略但不报错
            !looksValid(spec.type, payload.prefs.getValue(key))
        }
        if (badPrefs.isNotEmpty()) {
            return BackupOutcome(false, "设置项格式不对：${badPrefs.take(4).joinToString("、")}${if (badPrefs.size > 4) " 等" else ""}")
        }
        // ── 1.5 校验：**凭据/不进备份的键**一律不许从文件导入。
        // 早先只查"类型与范围"，于是一份手改过的备份可以把 `webdavPassword` / `analysisLlmApiKey`

        // "以为导入了"却什么都没变。键一律只报"有几项"，不把键名（更不回显值）印到界面上。
        val forbidden = payload.prefs.keys.filter { key ->
            // 判据取 `PrefSpecs.all`（带 `inBackup` 的那张表）；`DisplayPrefs.prefSpecs` 只是运行期视图，
            // 不带"是否进备份"这一列。
            val meta = com.ceres.ui.theme.PrefSpecs.all.firstOrNull { it.key == key }
            meta != null && (!meta.inBackup || com.ceres.ui.theme.PrefSpecs.isSecret(key))
        }
        if (forbidden.isNotEmpty()) {
            return BackupOutcome(
                false,
                "备份里有 ${forbidden.size} 项属于凭据/不进备份的设置（不会导入，也不会落盘）；" +
                    "请用设置页重新填写（备份文件可能被手改过）",
            )
        }
        // ── 2. 校验：自选文本（每行 `分类|id,id`，分类名非空）
        val badWatch = payload.watchlists.filterValues { raw ->
            parseWatchlist(raw) == null
        }.keys
        if (badWatch.isNotEmpty()) {
            return BackupOutcome(false, "自选数据格式不对：${badWatch.joinToString("、")}")
        }
        // ── 2.5 校验：预警文本（非空却一条都解析不出来 = 文件坏了，不能等写完设置再发现）
        if (!payload.alerts.isNullOrBlank() && parseAlertsOrNull(payload.alerts) == null) {
            return BackupOutcome(false, "预警数据格式不对：读不出任何一条（文件可能被改坏）")
        }

        // ── 3. 备份当前状态，用于回滚
        // 被 applySnapshot 拒掉的键（值不合规、保持原值）：声明在 try 外面，回执要用。
        var rejectedPrefs: List<String> = emptyList()
        // 预警"盘上真的读回了几条"：声明在 try 外面，回执必须用这个数而不是入参解析结果。
        var restoredAlerts: Int? = null
        val oldPrefs = DisplayPrefs.snapshot()
        val kv = WatchlistStorage.kv
        val oldWatch = markets.associate { mode ->
            val key = WatchlistStorage.keyOf(mode)
            key to kv?.get(key)
        }
        val incomingKv = payload.kv.orEmpty().filterKeys { it in BACKUP_KV_KEYS }
        val oldKv = incomingKv.keys.associateWith { kv?.get(it) }
        // 预警：备份里**有这一段**才动盘（null = 老备份没这个字段 = 保持现状），

        val alertsTouched = payload.alerts != null
        val oldAlerts = if (alertsTouched) com.ceres.ui.AlertStorage.encode(com.ceres.ui.AlertStorage.load()) else null

        // ── 4. 自选先写临时键校验，再覆盖正式键（避免写一半）
        val writtenMarkets = ArrayList<String>()
        try {
            if (kv != null) {
                for ((code, raw) in payload.watchlists) {
                    val mode = markets.firstOrNull { it.key == code } ?: continue
                    val key = WatchlistStorage.keyOf(mode)
                    val staging = "$key.importing"
                    kv.put(staging, raw)
                    if (kv.get(staging) != raw) {
                        kv.put(staging, "")
                        throw IllegalStateException("$code 自选写入校验失败")
                    }
                    kv.put(key, raw)
                    // 正式键也必须读回：暂存键能写不等于正式键写进去了（键名不同，存储层实现
                    // 也可能对某些键静默丢弃）。读不回就抛进回滚，而不是回执「自选已恢复」。
                    if (kv.get(key) != raw) throw IllegalStateException("$code 自选写入后读不回")
                    kv.put(staging, "")
                    writtenMarkets.add(code)
                }
            }
            // ── 5. 设置：校验已过，直接应用并落盘
            // `applySnapshot` 的**返回值必须收下**：类型不对/白名单外的键会被拒（例如 fontWeight
            // 写了个不存在的档位、seedColor 用了涨跌红绿、localDbYears 给了 3），
            // 拒掉的键保持原值。以前这行返回值被丢掉，界面照样说"已恢复 N 项设置" ——

            rejectedPrefs = DisplayPrefs.applySnapshot(payload.prefs)
            DisplayPrefs.save()

            if (kv != null) {
                incomingKv.forEach { (key, raw) -> kv.put(key, raw) }
            }

            if (alertsTouched) {
                com.ceres.ui.AlertStorage.replaceFromBackup(payload.alerts)
                // 校验**存储层读回的那一份**：以前这里把同一份入参 `parseAlertsOrNull(payload.alerts)`
                // 再解析一遍，而 2.5 步已用同一个函数拒掉坏文件 —— 判据恒真、throw 不可达，
                // 于是写盘失败也照样回执「预警 N 条已恢复」（接线审查四.2）。
                // 读回**直接读 kv**，不走 `AlertStorage.load()`：后者在 kv 抛异常时会回落 memory，
                // 就会拿"刚写进内存的那一份"来证明自己写成了（又回到自证）。
                // 边界（lead 复核）：Android `SharedPreferences.apply()` 的同步 `get` 只证明**KV 层可见**，
                // 不证明已经 fsync 到盘。读回拦得住的是"静默丢弃 / 半截覆盖 / 内容写坏"，
                // 拦不住"进程此后被系统杀掉、apply 还没落盘"（这一层由 SharedPreferences 自己保证）。
                if (kv != null) {
                    // 比对**内容**而不只是条数：存储层"条数一样、内容写坏/被覆盖成别的同数量预警"
                    // 同样会让回执假绿（lead 复核点名）。两边都过一遍 encode，就是同一套序列化口径
                    // （入参可能带多余空行/字段顺序不同，raw 字符串等值会误报）。
                    val want = parseAlertsOrNull(payload.alerts).orEmpty()
                    val got = com.ceres.ui.AlertStorage.decode(kv.get(com.ceres.ui.AlertStorage.KEY))
                    val wantText = com.ceres.ui.AlertStorage.encode(want)
                    val gotText = com.ceres.ui.AlertStorage.encode(got)
                    if (wantText != gotText) {
                        throw IllegalStateException(
                            if (want.size != got.size) {
                                "预警数据写入后读不回（期望 ${want.size} 条，盘上 ${got.size} 条）"
                            } else {
                                "预警数据写入后内容不一致（条数同为 ${want.size}，盘上内容不同）"
                            },
                        )
                    }
                    restoredAlerts = got.size
                }
            }
        } catch (e: Exception) {
            // ── 回滚：设置回快照、自选回原文、预警回原文
            // **每一步各自兜住**：回滚本身也会写同一个 kv，"持续写盘失败"时第一步二次抛出就会
            // 跳过后面两步、还把"已回滚"的文案一起吞掉（counter 复核）。所以逐项 runCatching，
            // 失败的项记下来，回执如实点名"哪一项没回滚"，绝不笼统宣称"都保持导入前的样子"。
            val rollbackIssues = ArrayList<String>()
            runCatching { DisplayPrefs.applySnapshot(oldPrefs) }
                .onFailure { rollbackIssues.add("设置（内存）") }
            if (kv != null) {
                runCatching { DisplayPrefs.save() }.onFailure { rollbackIssues.add("设置（写盘）") }
            }
            if (kv != null) {
                val watchFail = ArrayList<String>()
                oldWatch.forEach { (key, raw) ->
                    runCatching { kv.put(key, raw ?: "") }.onFailure { watchFail.add(key) }
                }
                oldKv.forEach { (key, raw) ->
                    runCatching { kv.put(key, raw ?: "") }.onFailure { watchFail.add(key) }
                }

                if (watchFail.isNotEmpty()) rollbackIssues.add("自选/用户数据 ${watchFail.size} 个键")
            }
            // 预警回滚：恢复导入前那份原文（导入前是空列表就写回空串）
            if (alertsTouched) {
                runCatching { com.ceres.ui.AlertStorage.replaceFromBackup(oldAlerts.orEmpty()) }
                    .onFailure { rollbackIssues.add("预警") }
            }
            val what = e.message ?: e::class.simpleName
            return if (rollbackIssues.isEmpty()) {
                BackupOutcome(false, "导入失败已回滚：$what；设置与自选都保持导入前的样子")
            } else {
                BackupOutcome(
                    false,
                    "导入失败：$what；回滚未完成（${rollbackIssues.joinToString("、")} 没写回），" +
                        "这几项在盘上可能仍是备份里的内容，请重进设置核对后再导入",
                )
            }
        }

        val skipped = payload.prefs.keys.count { k -> DisplayPrefs.prefSpecs.none { it.key == k } }
        val tail = when {
            kv == null -> "（本环境无本地存储，设置只在内存生效）"
            writtenMarkets.isEmpty() -> "，备份里没有自选数据"
            else -> "，自选已恢复 ${writtenMarkets.joinToString("/")}"
        }
        val kvTail = if (incomingKv.isEmpty()) "" else "，量化池/分析简报 ${incomingKv.size} 份已恢复"
        // 回执只报**存储层读得到**的条数：没有本地存储（kv == null）时不算"已恢复"，
        // 那种情况下面 `tail` 已经写明"只在内存生效"，不能两句话互相打脸。
        val alertTail = restoredAlerts?.let { "，预警 $it 条已恢复" }.orEmpty()

        // 否则下次他还是会以为这项设置坏了。
        val rejectTail = if (rejectedPrefs.isEmpty()) "" else
            "；${rejectedPrefs.size} 项值不合规已保留原值（" +
                rejectedPrefs.take(3).joinToString("、") +
                (if (rejectedPrefs.size > 3) " 等" else "") + "）"
        // 存储已经改了，但界面用的是 `AppState.book` / `AppState.alerts` 这两个内存快照 ——
        // 必须通知它们重读，否则「恢复成功」之后自选页/预警页还是旧的（要杀进程才看到，

        // 备份恢复直接改 kv，而界面用的是内存快照 → 三个量化侧缓存也必须重读，
        // 否则「已恢复量化池 / 分析简报 / 跑批记录 N 份」的回执与页面内容互相打脸（UI 审计 UI-B-120）。
        com.ceres.ui.quant.PoolStore.notifyExternalWrite()
        com.ceres.ui.quant.QuantRuns.notifyExternalWrite()
        com.ceres.ui.quant.QuantMemo.notifyExternalWrite()
        WatchlistStorage.notifyExternalWrite()
        if (alertsTouched) com.ceres.ui.AlertStorage.notifyExternalWrite()
        return BackupOutcome(
            true,
            "已恢复 ${payload.prefs.size - rejectedPrefs.size} 项设置$rejectTail$tail$kvTail$alertTail" +
                if (skipped > 0) "；$skipped 个未识别的键已忽略" else "",
        )
    }

    /**
     * 把预警原文解析成条数（恢复回执用）。空串/null → 空列表；解析不出任何一条且原文非空 → null（说明格式坏了）。
     *
     * 用 `AlertStorage.decode` 而不是自己切 `\t`：格式只有一处定义，重复解析必然漂移。
     */
    private fun parseAlertsOrNull(raw: String?): List<com.ceres.ui.PriceAlert>? {
        if (raw.isNullOrBlank()) return emptyList()
        val list = com.ceres.ui.AlertStorage.decode(raw)
        return if (list.isEmpty()) null else list
    }

    /** 类型自检：和 [DisplayPrefs.applySnapshot] 的接受条件保持一致（那边写不进就会返回值）。 */
    private fun looksValid(type: DisplayPrefs.PrefType, raw: String): Boolean = when (type) {
        DisplayPrefs.PrefType.INT -> raw.trim().toIntOrNull() != null
        DisplayPrefs.PrefType.FLOAT -> FastDouble.parseFloat(raw.trim()) != null
        DisplayPrefs.PrefType.BOOL -> raw.trim().lowercase() in setOf("true", "false", "1", "0")
        DisplayPrefs.PrefType.STR -> true
    }

    /** 自选文本 → `分类名` 列表；格式坏掉返回 null（导入前校验用）。 */
    fun parseWatchlist(raw: String): List<String>? {
        val out = ArrayList<String>()
        raw.lineSequence().forEach { line ->
            if (line.isBlank()) return@forEach
            val idx = line.indexOf('|')
            if (idx <= 0) return null
            val name = line.substring(0, idx).trim()
            if (name.isEmpty()) return null
            out.add(name)
        }
        return out
    }

    /** 只取分类名，给 JSON 里的 `categories` 用（人肉一眼能看出带了哪些分组）。 */
    private fun categoryNames(raw: String): String =
        parseWatchlist(raw)?.joinToString(",") ?: "格式异常"
}

/** 本地文件落地接口。Android 侧用 SAF（`CreateDocument`/`OpenDocument`）实现，预览侧退化成写工程根。 */
interface BackupHost {

    suspend fun exportLocal(fileName: String, json: String): BackupOutcome


    suspend fun importLocal(): BackupOutcome
}

/** app 侧注入点。为 null 时用 [LocalFileHost]（桌面预览/单元测试）。 */
object BackupHostRegistry {
    @Volatile
    var host: BackupHost? = null

    fun effective(): BackupHost = host ?: LocalFileHost
}

/**
 * 桌面/JVM 退化实现：写到当前工作目录（`shot.sh` 从工程根跑，所以文件落在工程根）。
 *
 * 为什么不是"No-op + 提示"：离屏渲染的截图要能证明"导出成功会显示什么"，不然这一行永远是空壳。
 * 导入挑"工作目录下最新的 `ceres-backup-*.json`"——正好对应"刚导出的那份"，免去文件选择器。
 */
object LocalFileHost : BackupHost {

    override suspend fun exportLocal(fileName: String, json: String): BackupOutcome = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(fileName)
            file.writeText(json, Charsets.UTF_8)
            val size = file.length()
            BackupOutcome(true, "已写入 ${file.absolutePath}（${size} 字节）", file.absolutePath)
        }.getOrElse { e ->
            BackupOutcome(false, "写入失败：${e.message ?: e::class.simpleName}")
        }
    }

    override suspend fun importLocal(): BackupOutcome = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(".").absoluteFile
            val candidates = dir.listFiles { f -> f.isFile && f.name.startsWith(BACKUP_PREFIX) && f.name.endsWith(".json") }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
            val file = candidates.firstOrNull()
                ?: return@withContext BackupOutcome(false, "当前目录没有 $BACKUP_PREFIX-*.json（Android 上这里会弹文件选择器）")
            BackupOutcome(true, "读取 ${file.name}", file.readText(Charsets.UTF_8))
        }.getOrElse { e ->
            BackupOutcome(false, "读取失败：${e.message ?: e::class.simpleName}")
        }
    }
}

/**
 * 极简 WebDAV 客户端（Basic Auth + `HttpURLConnection`）。
 *
 * 不引 OkHttp：只会用到 PUT/GET/PROPFIND/MKCOL 四个方法、一个 Basic 头，引一个 HTTP 库
 * （含 Okio）就为了让备份功能跑起来不划算，而且这个类要能在桌面预览里跑。
 *
 * 遵循的服务器怪癖：
 * - **302/301 必须手动跟**（有些网盘先 302 到 CDN）；
 * - PROPFIND 的 XML 前缀不固定（`d:` / `D:` / 无前缀都要认），所以解析用正则扫 `<response>`；
 * - 目录不存在时 PUT 会 409（父目录缺失）→ 先 MKCOL。
 */
class WebDavClient(
    private val baseUrl: String,
    private val username: String = "",
    private val password: String = "",
    private val remoteDir: String = "",
    private val timeoutMs: Int = 10_000,
) {
    private fun dirPath(): String {
        val d = remoteDir.trim().trim('/')
        return if (d.isEmpty()) "" else "$d/"
    }

    private fun urlOf(fileName: String): String {
        val base = baseUrl.trim().trimEnd('/')
        if (base.isEmpty()) throw IllegalArgumentException("WebDAV 地址为空")
        val name = fileName.trimStart('/')
        return "$base/${dirPath()}$name"
    }

    private fun urlOfDir(): String = urlOf("")

    /** 上传一份备份。目录不存在自动 MKCOL 后重试一次。 */
    suspend fun put(fileName: String, body: String): BackupOutcome = withContext(Dispatchers.IO) {
        runCatching {
            var (code, text) = request("PUT", urlOf(fileName), body, "application/json; charset=utf-8")
            if (code == 409 || code == 404) {
                mkcolBlocking()
                val retry = request("PUT", urlOf(fileName), body, "application/json; charset=utf-8")
                code = retry.first
                text = retry.second
            }
            if (code in 200..299) {
                BackupOutcome(true, "已上传 ${dirPath()}$fileName（${body.toByteArray(Charsets.UTF_8).size} 字节，HTTP $code）")
            } else {
                BackupOutcome(false, "上传失败 HTTP $code：${hint(code)}${brief(text)}")
            }
        }.getOrElse { e ->
            BackupOutcome(false, "上传失败（网络层）：${netMessage(e)}")
        }
    }

    /** 下载并返回文本。 */
    suspend fun get(fileName: String): BackupOutcome = withContext(Dispatchers.IO) {
        runCatching {
            val (code, text) = request("GET", urlOf(fileName), null, null)
            if (code in 200..299) BackupOutcome(true, "已下载 $fileName", text)
            else BackupOutcome(false, "下载失败 HTTP $code：${hint(code)}")
        }.getOrElse { e ->
            BackupOutcome(false, "下载失败（网络层）：${netMessage(e)}")
        }
    }

    /** 列目录里的备份文件，按修改时间倒序取前 [limit] 份。 */
    suspend fun list(limit: Int = 5): BackupOutcome = withContext(Dispatchers.IO) {
        runCatching {
            val depth1 = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<d:propfind xmlns:d=\"DAV:\"><d:prop>" +
                "<d:displayname/><d:getcontentlength/><d:getlastmodified/><d:resourcetype/>" +
                "</d:prop></d:propfind>"
            val (code, text) = request("PROPFIND", urlOfDir(), depth1, "application/xml; charset=utf-8", depth = "1")
            when {
                code == 404 -> BackupOutcome(true, "远端目录还不存在，首次备份会自动创建")
                code !in 200..299 -> BackupOutcome(false, "列目录失败 HTTP $code：${hint(code)}")
                else -> {
                    val files = parsePropfind(text)
                    val body = if (files.isEmpty()) "远端目录里还没有备份" else files.joinToString(" · ") { it.name }
                    BackupOutcome(true, body, files.take(limit).joinToString("\n") { "${it.name}\t${it.sizeBytes}\t${it.lastModified}" })
                }
            }
        }.getOrElse { e ->
            BackupOutcome(false, "列目录失败（网络层）：${netMessage(e)}")
        }
    }

    /** 建目录（备份前的准备动作，也可以给"测试连接"用）。 */
    suspend fun mkcol(): BackupOutcome = withContext(Dispatchers.IO) {
        runCatching {
            val code = mkcolBlocking()
            if (code in 200..299 || code == 405) BackupOutcome(true, "远端目录就绪（HTTP $code）")
            else BackupOutcome(false, "创建目录失败 HTTP $code：${hint(code)}")
        }.getOrElse { e ->
            BackupOutcome(false, "创建目录失败（网络层）：${netMessage(e)}")
        }
    }

    /** 连通性测试：PROPFIND 根目录，验证地址/账号/密码三件套。 */
    suspend fun test(): BackupOutcome = withContext(Dispatchers.IO) {
        runCatching {
            val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<d:propfind xmlns:d=\"DAV:\"><d:prop><d:displayname/></d:prop></d:propfind>"
            val (code, _) = request("PROPFIND", urlOfDir(), body, "application/xml; charset=utf-8", depth = "0")
            when (code) {
                in 200..299 -> BackupOutcome(true, "连接正常（HTTP $code）")
                401 -> BackupOutcome(false, "认证失败（HTTP 401）：用户名或密码不对")
                404 -> BackupOutcome(true, "服务器可达，但目录不存在（首次备份会自动创建）")
                else -> BackupOutcome(false, "服务器返回 HTTP $code：${hint(code)}")
            }
        }.getOrElse { e ->
            BackupOutcome(false, "连接失败：${netMessage(e)}")
        }
    }

    // ── 底层 ───────────────────────────────────────────────────────────────

    private fun mkcolBlocking(): Int {
        val dir = dirPath().trimEnd('/')
        if (dir.isEmpty()) return 200
        // 逐级建：有些服务器不支持递归 MKCOL
        var acc = ""
        dir.split('/').filter { it.isNotBlank() }.forEach { seg ->
            acc = if (acc.isEmpty()) seg else "$acc/$seg"
            val code = request("MKCOL", "${baseUrl.trim().trimEnd('/')}/$acc/", null, null).first
            if (code !in 200..299 && code != 405) return code
        }
        return 201
    }


    private fun request(
        method: String,
        url: String,
        body: String?,
        contentType: String?,
        depth: String? = null,
        redirects: Int = 2,
    ): Pair<Int, String> {
        var current = url
        var hops = 0
        while (true) {
            val resp = rawRequest(method, current, body, contentType, depth)
            if (resp.code in 300..399 && hops < redirects) {
                val loc = resp.headers["location"]
                if (!loc.isNullOrBlank()) {
                    current = if (loc.startsWith("http", ignoreCase = true)) loc
                    else URL(URL(current), loc).toString()
                    hops++
                    continue
                }
            }
            return resp.code to resp.body
        }
    }

    private data class DavResponse(val code: Int, val headers: Map<String, String>, val body: String)

    /** 手写 HTTP/1.1 单次请求（`Connection: close`，不连接池——WebDAV 场景 QPS 极低）。 */
    private fun rawRequest(
        method: String,
        url: String,
        body: String?,
        contentType: String?,
        depth: String?,
    ): DavResponse {
        val u = URL(url)
        val https = u.protocol.equals("https", ignoreCase = true)
        val host = u.host
        val port = if (u.port > 0) u.port else if (https) 443 else 80
        val path = buildString {
            append(u.path.ifEmpty { "/" })
            if (u.query != null) append('?').append(u.query)
        }
        val payload = body?.toByteArray(Charsets.UTF_8)
        val socket = if (https) {
            val raw = java.net.Socket()
            raw.connect(java.net.InetSocketAddress(host, port), timeoutMs)
            raw.soTimeout = timeoutMs
            val factory = javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory
            factory.createSocket(raw, host, port, true).also {
                (it as javax.net.ssl.SSLSocket).startHandshake()
            }
        } else {
            java.net.Socket().also {
                it.connect(java.net.InetSocketAddress(host, port), timeoutMs)
                it.soTimeout = timeoutMs
            }
        }
        socket.use { s ->
            val out = java.io.BufferedOutputStream(s.getOutputStream())
            val head = StringBuilder()
            head.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
            head.append("Host: ").append(if (u.port > 0) "$host:$port" else host).append("\r\n")
            head.append("User-Agent: Ceres/").append(BACKUP_UA).append("\r\n")
            head.append("Accept: */*\r\n")
            head.append("Connection: close\r\n")
            if (username.isNotEmpty() || password.isNotEmpty()) {
                val token = java.util.Base64.getEncoder()
                    .encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
                head.append("Authorization: Basic ").append(token).append("\r\n")
            }
            contentType?.let { head.append("Content-Type: ").append(it).append("\r\n") }
            depth?.let { head.append("Depth: ").append(it).append("\r\n") }
            // 有 body 的方法必须给长度（不给会被服务器当成 0 长度，PUT 会静默写空文件）
            if (payload != null || method == "PUT" || method == "PROPFIND") {
                head.append("Content-Length: ").append(payload?.size ?: 0).append("\r\n")
            }
            head.append("\r\n")
            out.write(head.toString().toByteArray(Charsets.UTF_8))
            if (payload != null) out.write(payload)
            out.flush()

            val input = java.io.BufferedInputStream(s.getInputStream())
            fun readLine(): String {
                val sb = StringBuilder()
                while (true) {
                    val c = input.read()
                    if (c < 0) break
                    if (c == '\n'.code) break
                    if (c != '\r'.code) sb.append(c.toChar())
                }
                return sb.toString()
            }
            val statusLine = readLine()
            if (statusLine.isBlank()) throw java.io.IOException("服务器没有返回状态行（$url）")
            val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                ?: throw java.io.IOException("状态行无法解析：$statusLine")
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine()
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
            }
            val text = when {
                method == "HEAD" -> ""
                headers["transfer-encoding"]?.contains("chunked", true) == true -> readChunked(input)
                else -> {
                    val len = headers["content-length"]?.toLongOrNull()
                    if (len != null) {
                        val buf = ByteArray(len.toInt().coerceAtLeast(0))
                        var off = 0
                        while (off < buf.size) {
                            val n = input.read(buf, off, buf.size - off)
                            if (n < 0) break
                            off += n
                        }
                        String(buf, 0, off, Charsets.UTF_8)
                    } else {
                        input.readBytes().toString(Charsets.UTF_8)
                    }
                }
            }
            return DavResponse(code, headers, text)
        }
    }

    private fun readChunked(input: java.io.InputStream): String {
        val sb = java.io.ByteArrayOutputStream()
        fun line(): String {
            val b = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0 || c == '\n'.code) break
                if (c != '\r'.code) b.append(c.toChar())
            }
            return b.toString()
        }
        while (true) {
            val sizeLine = line().substringBefore(';').trim()
            val n = sizeLine.toIntOrNull(16) ?: break
            if (n == 0) {
                // 吃掉 trailer
                while (line().isNotEmpty()) Unit
                break
            }
            val buf = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = input.read(buf, off, n - off)
                if (r < 0) break
                off += r
            }
            sb.write(buf, 0, off)
            line() // 每个 chunk 后面的 CRLF
        }
        return sb.toByteArray().toString(Charsets.UTF_8)
    }


    private fun hint(code: Int): String = when (code) {
        401 -> "用户名或密码不对"
        403 -> "没有权限写入该目录"
        404 -> "路径不存在"
        405 -> "服务器不支持该操作"
        409 -> "父目录不存在"
        423 -> "文件被锁定"
        507 -> "云端空间不足"
        in 500..599 -> "服务器内部错误"
        else -> "请检查地址与远端目录"
    }

    private fun netMessage(e: Throwable): String = when (e) {
        is java.net.SocketTimeoutException -> "连接超时（${timeoutMs / 1000} 秒）"
        is java.net.UnknownHostException -> "域名解析失败：${e.message ?: "检查地址"}（Windows 7 镜像里没有根证书时也会这样）"
        is java.net.ConnectException -> "拒绝连接：${e.message ?: ""}"
        is javax.net.ssl.SSLException -> "TLS 握手失败：${e.message ?: ""}"
        else -> "${e::class.simpleName}: ${e.message ?: "未知错误"}"
    }

    private fun brief(text: String, max: Int = 120): String {
        val t = text.replace(Regex("\\s+"), " ").trim()
        if (t.isEmpty()) return ""
        return "（${if (t.length > max) t.take(max) + "…" else t}）"
    }

    companion object {
        /** 从 PROPFIND 响应里抠出文件条目。前缀不可靠（`d:`/`D:`/无），所以按标签名扫。 */
        fun parsePropfind(xml: String): List<RemoteBackup> {
            val out = ArrayList<RemoteBackup>()
            val responseRe = Regex("<(?:[A-Za-z0-9]+:)?response\\b[^>]*>(.*?)</(?:[A-Za-z0-9]+:)?response>", RegexOption.DOT_MATCHES_ALL)
            val hrefRe = Regex("<(?:[A-Za-z0-9]+:)?href\\b[^>]*>(.*?)</(?:[A-Za-z0-9]+:)?href>", RegexOption.DOT_MATCHES_ALL)
            val lenRe = Regex("<(?:[A-Za-z0-9]+:)?getcontentlength\\b[^>]*>(.*?)</", RegexOption.DOT_MATCHES_ALL)
            val modRe = Regex("<(?:[A-Za-z0-9]+:)?getlastmodified\\b[^>]*>(.*?)</", RegexOption.DOT_MATCHES_ALL)
            val collectionRe = Regex("<(?:[A-Za-z0-9]+:)?collection")
            responseRe.findAll(xml).forEach { m ->
                val block = m.groupValues[1]
                if (collectionRe.containsMatchIn(block) && lenRe.find(block) == null) return@forEach
                val href = hrefRe.find(block)?.groupValues?.get(1)?.trim().orEmpty()
                if (href.isEmpty()) return@forEach
                val name = href.trimEnd('/').substringAfterLast('/')
                if (!name.endsWith(".json")) return@forEach
                out.add(
                    RemoteBackup(
                        name = name,
                        sizeBytes = lenRe.find(block)?.groupValues?.get(1)?.trim()?.toLongOrNull() ?: 0L,
                        lastModified = modRe.find(block)?.groupValues?.get(1)?.trim().orEmpty(),
                    )
                )
            }
            // r3d-07：`getlastmodified` 是 **RFC 1123 文本**（"Mon, 22 Dec 2026 09:00:00 GMT"），
            // 以星期名开头 —— 按字符串排是 W>T>S>M>F 的字典序，不是时间序。以前这里
            // `sortedByDescending { it.lastModified }`，于是「远端最新一份」可能是**最旧**那份：

            // 现在先解析成时间戳再排；解析不了的（非标准服务器）落到已知时间之后，并保持稳定次序。
            return sortRemoteNewestFirst(out)
        }
    }
}
