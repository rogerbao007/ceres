package com.ceres.ui.data

import java.util.concurrent.ConcurrentHashMap


object NameArchive {

    /** 交易所贴在名字前面的**临时**前缀：除权除息日才有，第二天就消失。 */
    private val TEMP_PREFIXES = listOf("XD", "DR", "XR")

    private const val KEY_PREFIX = "name."

    /** 进程内缓存（不注入 kv 时它就是全部）。 */
    private val mem = ConcurrentHashMap<String, String>()

    private var loaded = false

    private fun prefixOf(name: String): String? =
        TEMP_PREFIXES.firstOrNull { name.startsWith(it) && name.length > it.length }

    /** 去掉临时前缀（没有前缀则原样）。 */
    fun core(name: String): String = prefixOf(name)?.let { name.substring(it.length) } ?: name

    /** 该名字是否带除权类临时前缀（UI/探针都靠它判"这名字是不是当天的临时名"）。 */
    fun isTemporary(name: String?): Boolean = name != null && prefixOf(name.trim()) != null

    private fun stored(secid: String): String? {
        mem[secid]?.let { return it }
        ensureLoaded()
        return mem[secid]
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val kv = WatchlistStorage.kv ?: return
        // kv 没有"列键"能力，所以**按需读**：第一次访问某 secid 时读一次，读到就进内存。
        // （不去全表扫描：SharedPreferences 全表读在上千自选时会把主线程拖住。）
        _kv = kv
    }

    @Volatile
    private var _kv: WatchlistKvStore? = null

    private fun kvGet(secid: String): String? {
        ensureLoaded()
        val kv = _kv ?: return null
        return runCatching { kv.get(KEY_PREFIX + secid)?.takeIf { it.isNotBlank() } }.getOrNull()
    }

    private fun kvPut(secid: String, name: String) {
        ensureLoaded()
        runCatching { _kv?.put(KEY_PREFIX + secid, name) }
    }

    /**
     * 记一次观测到的名字。
     *
     * 带临时前缀的名字**不入档**：它正是被截断的那个，存进去会把好名字挤掉，
     * 而且"贵州茅"这种半截名会让下一次的判断（"归档更长才替换"）永远不成立。
     */
    fun observe(secid: String, name: String?) {
        val n = name?.trim().orEmpty()
        if (secid.isBlank() || n.isEmpty()) return
        if (prefixOf(n) != null) return
        val old = stored(secid) ?: kvGet(secid)?.also { mem[secid] = it }
        // 只留"更全"的那个：等长的不同名字不覆盖（改名要等下一轮真拿到新名再说）。
        if (old != null && old.length >= n.length) return
        mem[secid] = n
        kvPut(secid, n)
    }

    /**
     * 给定 secid 与源名，返回**该显示**的名字。
     *
     * @return null = 既没有源名也没有归档（调用方自己走后面的回退链，别在这里编）。
     */
    fun resolve(secid: String, sourceName: String?): String? {
        val src = sourceName?.trim().orEmpty()
        if (secid.isBlank()) return src.ifEmpty { null }
        if (src.isEmpty()) {
            return stored(secid) ?: kvGet(secid)
        }
        val temp = prefixOf(src)
        if (temp == null) {
            observe(secid, src)
            return src
        }
        // 带临时前缀：归档更全就用归档（"贵州茅台"(4) > "贵州茅"(3)），否则**原样显示**。
        val arch = stored(secid) ?: kvGet(secid)?.also { mem[secid] = it }
        val srcCore = src.substring(temp.length)
        return if (arch != null && arch.length > srcCore.length) arch else src
    }

    /**
     * 统一显示规则（路由名 + 源名 + 归档三者合一），**列表与标题都走它**。
     *
     * 优先级：路由已知名（非临时）> 归档/源名（由 [resolve] 定）> null。
     * 路由名本身带 `XD` 时不算"已知好名"，让 [resolve] 去比（这正是 r7s-07 那条规则）。
     */
    fun display(secid: String, sourceName: String?, routeName: String? = null): String? {
        val route = routeName?.trim().orEmpty()
        val src = resolve(secid, sourceName)
        if (route.isEmpty()) return src
        // 路由名带临时前缀 → 当作"当天的坏名"，优先用归档/源名里更全的那个。
        if (isTemporary(route)) {
            val best = src
            return if (best != null && best.length > core(route).length) best else route
        }
        // 路由名通常来自搜索命中（也可能是 5 字截断）；只有当它比源名**更全**时才用它。
        return if (src == null || route.length >= core(src).length) route else src
    }

    init {
        // 预览/探针用的**注入口**（`-Dpreview.nameSeed="1.600519=贵州茅台,0.000001=平安银行"`）：
        // 真机上归档来自"以前见过的干净名字"，而预览器每次冷启、当天所有源又都带临时前缀，
        // 于是样张永远看不出修好的样子。这个种子只写内存，不落盘，线上无该属性 → 完全无副作用。
        // 环境变量优先：`JAVA_TOOL_OPTIONS` 里的 -D 在 Gradle daemon 复用的 JVM 上**不一定**能塞给
        // JavaExec 起来的那一个进程（R11 实测：同一台机器上 `-Dpreview.nameSeed` 没生效，
        // 而 R5 的 `CERES_PAGE_DUMP` 环境变量是生效的）。所以两条路都读，env 优先。
        val seed = (System.getenv("CERES_NAME_SEED")?.takeIf { it.isNotBlank() }
            ?: System.getProperty("preview.nameSeed"))
        seed?.split(',')?.forEach { seg ->
            val i = seg.indexOf('=')
            if (i > 0) {
                val id = seg.substring(0, i).trim()
                val n = seg.substring(i + 1).trim()
                if (id.isNotEmpty() && n.isNotEmpty()) mem[id] = n
            }
        }
    }

    /** 仅供探针：清空进程内缓存（不动持久化）。 */
    internal fun resetForTest() {
        mem.clear()
        loaded = false
        _kv = null
    }
}

/** 行内显示名：`Quote.displayName`，全 UI 走这一个取值口（R11）。 */
val com.ceres.data.Quote.displayName: String
    get() = NameArchive.resolve(secid, name) ?: name
