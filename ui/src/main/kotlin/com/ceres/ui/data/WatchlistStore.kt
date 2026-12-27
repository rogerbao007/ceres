package com.ceres.ui.data

import com.ceres.data.MarketMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch


interface WatchlistStore {
    fun load(): List<String>
    fun save(secids: List<String>)
}

/**
 * 键值存储（app 侧用 SharedPreferences 实现，预览器可不注入）。
 *
 * 为什么用"键 → 一段文本"而不是让 ui 层依赖 Android 的 SharedPreferences：
 * ui 模块是纯 Kotlin（预览渲染也在 JVM 上跑），注入一层窄接口可以让同一份 UI 代码
 * 在 Android / 桌面预览 / 单元测试里行为一致。
 */
interface WatchlistKvStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
}

/**
 * 一个市场下的全部自选：`分类名 → secid 列表`，**外层顺序即页签顺序**。
 *
 * @param warnings 规范化过程中被丢弃/合并的内容（UI 可以 toast，别静默吃数据）
 */
data class WatchlistBook(
    val categories: LinkedHashMap<String, List<String>>,
    val warnings: List<String> = emptyList(),
) {
    /** 全部 secid（去重、保持"分类顺序 + 分类内顺序"），给 quotes/warmup 用。 */
    val flat: List<String>
        get() {
            val seen = LinkedHashSet<String>()
            categories.values.forEach { seen.addAll(it) }
            return seen.toList()
        }

    val total: Int get() = flat.size

    fun of(name: String): List<String> = categories[name] ?: emptyList()

    companion object {
        fun single(secids: List<String>): WatchlistBook =
            linkedMapOf(WatchlistStorage.DEFAULT_CATEGORY to secids).let { WatchlistBook(it) }
    }
}


object WatchlistStorage {

    /** 老键（A 股单分类，1.4.x）：只读一次做迁移，之后不再写。 */
    const val KEY = "watchlist.v1"

    const val KEY_CN = "watchlist.cn.v2"
    const val KEY_HK = "watchlist.hk.v2"
    const val KEY_US = "watchlist.us.v2"
    const val KEY_FUT = "watchlist.fut.v2"

    /** 没有任何本地数据时的初始自选（首次安装的首屏不能是空列表）。 */
    val DEFAULTS: List<String> = listOf(
        "1.600519", "0.300750", "1.601318", "0.002594", "1.688981",
        "0.300059", "1.600036", "0.000858", "1.601899", "0.002415",
    )


    const val MAX_CATEGORIES = 12

    /** 默认分类名（迁移目标 + 新市场初始分类）。 */
    const val DEFAULT_CATEGORY = "默认分组"

    /** 分类名长度上限（页签显示不下就没意义了）。 */
    const val MAX_NAME_LEN = 8

    /** 单分类 secid 上限：500 只是防御性上限，实际自选很少超过 100。 */
    const val MAX_ITEMS = 500

    /** 平台实现；为 null 时退化为"内置默认 + 不落盘"。 */
    @Volatile
    var store: WatchlistStore? = null

    /** 新实现（按 key 存取）。app 侧注入 `WatchlistKvStore` 实现后，[load] 走这条。 */
    @Volatile
    var kv: WatchlistKvStore? = null

    /**
     * 外部写入（备份恢复、WebDAV 拉回）之后的通知钩子。
     *
     * 为什么需要：`Backup.apply()` 只写存储，而界面用的是 `AppState.book` 这个内存快照
     * （`App.kt` 里 `private set`）。没有这个钩子，「从云端恢复」成功后自选页还是旧的，
     * 必须杀进程重开才看到（settings 深度自审 2026-11-25 的 P0-2）。
     */
    @Volatile
    var onExternalWrite: (() -> Unit)? = null

    /** 由写存储的外部入口（[com.ceres.ui.data.Backup]）调用，让界面重读。 */
    fun notifyExternalWrite() {
        onExternalWrite?.invoke()
    }

    /** 市场 → 键。 */
    fun keyOf(mode: MarketMode): String = when (mode) {
        MarketMode.CN -> KEY_CN
        MarketMode.HK -> KEY_HK
        MarketMode.US -> KEY_US
        MarketMode.FUT -> KEY_FUT
    }

    /** 该市场的出厂自选（来自 `MarketMode.defaultWatchlist`，四市场隔离的口径也在这里）。 */
    fun defaults(mode: MarketMode): WatchlistBook {
        val secids = mode.defaultWatchlist.map { it.secid }
        return WatchlistBook.single(if (secids.isEmpty()) DEFAULTS else secids)
    }


    fun load(mode: MarketMode): WatchlistBook {
        val raw = readRaw(mode)
        val book = decode(raw)
        if (book.categories.isEmpty()) return defaults(mode)
        return book
    }

    /** 写一个市场：规范化 → 落盘。写失败静默（自选写不进去不该打断交互）。 */
    fun save(mode: MarketMode, book: WatchlistBook) {
        val clean = normalizeBook(book, mode)
        writeRaw(mode, encode(clean.categories))
        if (mode == MarketMode.CN) lastCn = clean
    }

    fun save(mode: MarketMode, categories: Map<String, List<String>>) =
        save(mode, WatchlistBook(LinkedHashMap(categories)))

    // --------------------------------------------------------------- 分类级操作（UI 直接用）

    /**
     * 新增分类。返回新书 + warnings；重名/超限/空名都不会破坏已有数据：
     * - 空名 → 忽略；
     * - 重名 → 直接返回原书（UI 应提示"已有同名分类"，而不是悄悄建成两个同名页签）；
     * - 超过 [MAX_CATEGORIES] → 拒绝并给出提示。
     */
    fun addCategory(mode: MarketMode, name: String): WatchlistBook {
        val book = load(mode)
        val clean = cleanName(name)
        if (clean.isEmpty()) return book
        if (book.categories.containsKey(clean)) return book
        if (book.categories.size >= MAX_CATEGORIES) return book
        val next = LinkedHashMap(book.categories)
        next[clean] = emptyList()
        val out = WatchlistBook(next)
        save(mode, out)
        return out
    }

    /** 删除分类（连带里面的自选）。**至少保留一个分类**——删空了 UI 就没有页签可挂。 */
    fun removeCategory(mode: MarketMode, name: String): WatchlistBook {
        val book = load(mode)
        if (!book.categories.containsKey(name)) return book
        if (book.categories.size <= 1) return book
        val next = LinkedHashMap(book.categories)
        next.remove(name)
        val out = WatchlistBook(next)
        save(mode, out)
        return out
    }


    fun renameCategory(mode: MarketMode, from: String, to: String): WatchlistBook {
        val book = load(mode)
        val clean = cleanName(to)
        if (clean.isEmpty() || clean == from) return book
        if (book.categories.containsKey(clean)) return book
        val next = LinkedHashMap<String, List<String>>(book.categories.size)
        for ((k, v) in book.categories) next[if (k == from) clean else k] = v
        val out = WatchlistBook(next)
        save(mode, out)
        return out
    }

    /**
     * 把一只票从某分类挪到另一分类（跨分类拖拽）。目标分类不存在时先建（受 [MAX_CATEGORIES] 约束）。
     *
     * **容量先判、再动数据**：目标分类满 [MAX_ITEMS] 时整次移动**原样返回**（no-op），
     * 不做"先从 from 删掉再看能不能加进 to"——那样会在满员时把这只票从两个分类里一起抹掉
     * （上游 `watchlist-lists.actions.ts` 把"容量 + 去重 + 归属"塞进同一个原子过滤，同一个道理）。
     * 不变量：`sum(categories.map { it.size })` 只会 +1（新建目标分类并加入）、不变（已在目标里）、
     * 或原样返回；**永不减少**。
     */
    fun moveSecid(mode: MarketMode, secid: String, from: String, to: String): WatchlistBook {
        val book = load(mode)
        val id = secid.trim()
        if (id.isEmpty() || from == to) return book
        if (!book.categories.containsKey(from)) return book
        val targetNow = book.categories[to]
        if (targetNow == null) {
            if (book.categories.size >= MAX_CATEGORIES) return book
        } else if (targetNow.size >= MAX_ITEMS && id !in targetNow) {
            return book
        }
        val next = LinkedHashMap<String, List<String>>(book.categories.size + 1)
        for ((k, v) in book.categories) {
            next[k] = if (k == from) v.filter { it != id } else v
        }
        val target = next[to] ?: emptyList()
        if (id !in target) next[to] = target + id
        val out = WatchlistBook(next)
        save(mode, out)
        return out
    }

    /**
     * 纯函数：这次移动会不会因为目标分类满员而被拒。UI 先问一句就能给回执，不用等写盘。
     * 与 [moveSecid] 的判据必须一致（探针断言两者在"满员/未满"两种输入下结论相同）。
     */
    fun moveRejectedByCapacity(book: WatchlistBook, secid: String, from: String, to: String): Boolean {
        val id = secid.trim()
        if (id.isEmpty() || from == to) return false
        if (!book.categories.containsKey(from)) return false
        val target = book.categories[to]
        if (target == null) return book.categories.size >= MAX_CATEGORIES
        return target.size >= MAX_ITEMS && id !in target
    }

    /** 分类内排序（拖拽后调用）：只保留给定的 id，缺的补在后面，多的丢（防止 UI 传错丢数据）。 */
    fun reorder(mode: MarketMode, category: String, ordered: List<String>): WatchlistBook {
        val book = load(mode)
        if (!book.categories.containsKey(category)) return book
        val known = book.categories.getValue(category)
        val wanted = ordered.filter { it in known }
        val rest = known.filter { it !in wanted.toSet() }
        val next = LinkedHashMap(book.categories)
        next[category] = wanted + rest
        val out = WatchlistBook(next)
        save(mode, out)
        return out
    }

    /**
     * 把一个 id 挪到 [beforeSecid] 之前（`null` = 挪到末尾）后的新顺序。
     *
     * 纯函数、不碰磁盘/Compose，专给拖动排序用，也是 `MoveWatchProbe` 的被测对象。
     * 为什么不用下标：屏幕上的行来自「当前这一轮取到的行情」，某只票没行情就没行，
     * 行下标与真实自选下标会错位；按 id 定位与行序解耦。
     * 目标不存在 / 自身 / 不在列表里 → 原顺序返回（不改数据）。
     */
    fun moved(current: List<String>, secid: String, beforeSecid: String?): List<String> {
        if (secid == beforeSecid) return current
        if (secid !in current) return current
        val rest = current.filterNot { it == secid }.toMutableList()
        val at = if (beforeSecid == null) rest.size
        else rest.indexOf(beforeSecid).let { if (it < 0) rest.size else it }
        rest.add(at, secid)
        return rest
    }

    // ----------------------------------------------------------------- 老 API（A 股单列表，兼容）

    /** 读 A 股自选的全部 secid（老 API，等价于 `load(CN).flat`）。 */
    fun load(): List<String> {
        // 老格式先读出来，再升级成 v2（一次性迁移）。
        // 注意两条路径：老 app 只注入 store；新 app 注入 kv，则老键要从 kv 里捞
        // （1.5.0 的 app 侧仍是 AndroidWatchlistStore 写 watchlist.v1，不捞就等于丢自选）。
        val legacy = readLegacy()
        if (legacy != null && legacy.isNotEmpty() && decode(readRaw(MarketMode.CN)).categories.isEmpty()) {
            val clean = normalize(legacy)
            if (clean.isNotEmpty()) {
                save(MarketMode.CN, WatchlistBook.single(clean))
                return clean
            }
        }
        val book = load(MarketMode.CN)
        return if (book.flat.isEmpty()) DEFAULTS else book.flat
    }

    /** 写 A 股自选（老 API）：整个列表写进「默认分组」，已有其它分类时只替换默认分组的内容。 */
    fun save(secids: List<String>) {
        val clean = normalize(secids)
        val book = load(MarketMode.CN)
        val next = LinkedHashMap(book.categories)
        next[DEFAULT_CATEGORY] = clean
        save(MarketMode.CN, WatchlistBook(next))
        try {
            store?.save(clean)
        } catch (ignored: Throwable) {
        }
    }

    // ----------------------------------------------------------------- 编解码

    /**
     * 编码：`分类名|id,id` 一行一个。名字里的 `|`/换行会被 [cleanName] 换成全角，
     * 所以解析时只按第一个 `|` 切，不会歧义。
     */
    fun encode(categories: Map<String, List<String>>): String =
        categories.entries.joinToString("\n") { (k, v) -> "$k|${v.joinToString(",")}" }

    /** 解码；任何一行坏掉只丢那一行，不让整个自选消失。 */
    fun decode(raw: String?): WatchlistBook {
        if (raw.isNullOrBlank()) return WatchlistBook(LinkedHashMap(), emptyList())
        val warnings = ArrayList<String>()
        val out = LinkedHashMap<String, List<String>>()
        for (line in raw.split('\n')) {
            val s = line.trim()
            if (s.isEmpty()) continue
            val bar = s.indexOf('|')
            if (bar <= 0) {
                warnings.add("坏行已忽略：${s.take(20)}")
                continue
            }
            val name = cleanName(s.substring(0, bar))
            if (name.isEmpty()) continue
            val ids = normalize(s.substring(bar + 1).split(','))
            if (ids.isEmpty() && out.containsKey(name)) continue
            // 同名累加（旧文件里可能出现重复页签），不要丢数据
            val merged = LinkedHashSet(out[name] ?: emptyList())
            merged.addAll(ids)
            out[name] = merged.toList()
        }
        val limited = LinkedHashMap<String, List<String>>()
        for ((k, v) in out) {
            if (limited.size >= MAX_CATEGORIES) {
                warnings.add("分类超过 $MAX_CATEGORIES 个，已忽略「$k」")
                continue
            }
            limited[k] = v.take(MAX_ITEMS)
            if (v.size > MAX_ITEMS) warnings.add("「$k」超过 $MAX_ITEMS 只，已截断")
        }
        return WatchlistBook(limited, warnings)
    }

    /** 规范化整本书：去空分类名、合并重名、限 12 个分类、每个分类限 500 只、secid 去重保序。 */
    fun normalizeBook(book: WatchlistBook, mode: MarketMode? = null): WatchlistBook {
        val warnings = ArrayList<String>(book.warnings)
        val out = LinkedHashMap<String, List<String>>()
        for ((rawName, ids) in book.categories) {
            val name = cleanName(rawName)
            if (name.isEmpty()) {
                warnings.add("空分类名已忽略")
                continue
            }
            if (out.size >= MAX_CATEGORIES && !out.containsKey(name)) {
                warnings.add("分类超过 $MAX_CATEGORIES 个，已忽略「$name」")
                continue
            }
            val merged = LinkedHashSet(out[name] ?: emptyList())
            val parsed = normalize(ids)

            // 数据是分键存的（watchlist.<tag>.v2），但 normalize 只校验形状，
            // 一旦 UI 里发生"把港股加进 A 股列表"，键虽不同、内容却脏了 —— 这里按市场号丢掉并告警。
            val keep = if (mode == null) parsed else parsed.filter { id ->
                val same = MarketMode.of(id) == mode
                if (!same) warnings.add("「$id」不属于${mode.label}，已忽略")
                same
            }
            merged.addAll(keep)
            out[name] = merged.take(MAX_ITEMS).toList()
        }
        return WatchlistBook(out, warnings)
    }

    /**
     * 规范化：去空白、丢掉不像 secid 的串、按首次出现去重（保序）。
     * secid 形如 `1.600519` / `0.300750` / `116.00700` / `113.rbm`，所以只校验
     * "数字.字母数字"，不写死市场号（四市场都用同一套格式）。
     */
    fun normalize(raw: List<String>): List<String> {
        if (raw.isEmpty()) return emptyList()
        val seen = LinkedHashSet<String>(raw.size * 2)
        for (item in raw) {
            val s = item.trim()
            if (s.isEmpty() || s.length > 16) continue
            val dot = s.indexOf('.')
            if (dot <= 0 || dot == s.length - 1) continue
            val market = s.substring(0, dot)
            val code = s.substring(dot + 1)
            if (!market.all { it.isDigit() }) continue
            if (!code.all { it.isLetterOrDigit() || it == '_' }) continue
            seen.add(s)
        }
        return seen.toList()
    }

    /** 分类名清洗：去空白、砍到 [MAX_NAME_LEN]、把分隔符换成全角（否则编码会歧义）。 */
    fun cleanName(raw: String): String = raw.trim()
        .replace('|', '｜')
        .replace('\n', ' ')
        .take(MAX_NAME_LEN)

    // ----------------------------------------------------------------- 底层读写

    /** 读老格式（`watchlist.v1`，逗号分隔的 secid 列表）：store 与 kv 两条路都试。 */
    private fun readLegacy(): List<String>? {
        val fromStore = try {
            store?.load()
        } catch (t: Throwable) {
            null
        }
        if (!fromStore.isNullOrEmpty()) return fromStore
        val raw = kv?.let { runCatching { it.get(KEY) }.getOrNull() }
        if (!raw.isNullOrBlank()) return raw.split(',').filter { it.isNotBlank() }
        return fromStore
    }

    /** A 股读过的最后一次结果（避免 AppState 每帧都解析文本）。 */
    @Volatile
    private var lastCn: WatchlistBook? = null

    private fun readRaw(mode: MarketMode): String? {
        val key = keyOf(mode)
        val k = kv
        if (k != null) {
            return try {
                k.get(key)
            } catch (t: Throwable) {
                null
            }
        }
        // 没注入 kv（预览器/老 app）：A 股退回老 store，其它市场没有数据 → 用默认
        return if (mode == MarketMode.CN) store?.let { runCatching { it.load().joinToString(",") }.getOrNull() } else null
    }

    private fun writeRaw(mode: MarketMode, value: String) {
        val k = kv
        if (k != null) {
            try {
                k.put(keyOf(mode), value)
            } catch (ignored: Throwable) {
            }
            return
        }
        if (mode == MarketMode.CN) {
            try {
                store?.save(normalize(value.substringAfter('|').split(',')))
            } catch (ignored: Throwable) {
            }
        }
    }
}

/**
 * 写盘防抖：拖动排序时每帧都会触发 save，直接落盘会把 SharedPreferences 打成筛子
 * （Android 上 commit/apply 频繁调用还会触发磁盘抖动），所以攒 300ms 只写最后一次。
 *
 * 用协程而不是 Timer：ui 侧已经有 kotlinx-coroutines，取消语义干净（新的写入取消上一个 Job），
 * 不需要额外线程存活/清理。
 */
class DebouncedWatchlistWriter(
    private val scope: CoroutineScope,
    private val delayMs: Long = DEBOUNCE_MS,
) {
    private var pending: Job? = null
    private var pendingMode: MarketMode = MarketMode.CN
    private var pendingBook: WatchlistBook? = null

    /** 300ms 后落盘；期间再次调用只保留最新的列表（A 股单分类老 API）。 */
    fun schedule(secids: List<String>) {
        schedule(MarketMode.CN, WatchlistBook.single(secids).let { it })
    }

    /** 300ms 后落盘整本书（按市场）。 */
    fun schedule(mode: MarketMode, book: WatchlistBook) {
        pending?.cancel()
        pendingMode = mode
        pendingBook = book
        pending = scope.launch {
            delay(delayMs)
            WatchlistStorage.save(pendingMode, pendingBook ?: return@launch)
        }
    }

    fun schedule(mode: MarketMode, categories: Map<String, List<String>>) =
        schedule(mode, WatchlistBook(LinkedHashMap(categories)))

    /** 立刻落盘（onStop/切页/退出时用，避免最后一次改动丢掉）。 */
    fun flush(secids: List<String>) = flush(MarketMode.CN, WatchlistBook.single(secids))

    fun flush(mode: MarketMode, book: WatchlistBook) {
        pending?.cancel()
        pending = null
        pendingMode = mode
        pendingBook = book
        WatchlistStorage.save(mode, book)
    }

    companion object {

        const val DEBOUNCE_MS = 300L
    }
}
