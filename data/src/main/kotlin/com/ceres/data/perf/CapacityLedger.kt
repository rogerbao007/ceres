package com.ceres.data.perf

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap


object CapacityLedger {

    /** 谁能被淘汰。 */
    enum class Policy { CACHE, USER }

    data class Layer(
        val name: String,
        val policy: Policy,
        val bytes: Long,
        val quotaBytes: Long,
    ) {
        val percent: Double get() = if (quotaBytes <= 0) 0.0 else 100.0 * bytes / quotaBytes
    }

    data class Snapshot(
        val totalBytes: Long,
        val totalQuotaBytes: Long,
        val cacheBytes: Long,
        val userBytes: Long,
        val layers: List<Layer>,
    )

    private class Entry(
        val policy: Policy,
        val quotaBytes: Long,
        val usage: () -> Long,
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val pushed = ConcurrentHashMap<String, Long>()

    /**
     * 注册一层。可重复调用（同名覆盖），所以 `RepoCache` 每次 new 一个实例都会刷新同一个名字，
     * 不会因为开关设置页造了几个仓库就多出几条重复账目。
     */
    fun register(layer: String, policy: Policy, quotaBytes: Long = 0L, usage: () -> Long) {
        entries[layer] = Entry(policy, quotaBytes, usage)
        pushed.remove(layer)
    }

    /** 直接推数字：只覆盖占用量，策略与配额沿用注册时的值（未注册则按 USER 建一条）。 */
    fun report(layer: String, bytes: Long) {
        val e = entries[layer]
        if (e == null) {
            entries[layer] = Entry(Policy.USER, 0L) { pushed[layer] ?: 0L }
        }
        pushed[layer] = bytes.coerceAtLeast(0L)
    }

    fun clear() {
        entries.clear()
        pushed.clear()
    }

    fun total(): Snapshot {
        val layers = ArrayList<Layer>(entries.size)
        var cache = 0L
        var user = 0L
        var quota = 0L
        for ((name, e) in entries) {
            val bytes = pushed[name] ?: runCatching { e.usage() }.getOrDefault(0L)
            layers.add(Layer(name, e.policy, bytes, e.quotaBytes))
            if (e.policy == Policy.CACHE) cache += bytes else user += bytes
            quota += e.quotaBytes
        }
        layers.sortBy { it.name }
        return Snapshot(cache + user, quota, cache, user, layers)
    }

    /**
     * 需要腾出 [bytesNeeded] 时，建议从哪些 CACHE 层淘汰。
     *
     * 只返回层名（不真删）——具体怎么删是各层自己的事（`RepoCache` 按 mtime、
     * `MinuteVault` 按天层/月层），账本只负责"该找谁要"。
     * 排序：**能腾出的比例**从大到小，先动"占用/配额比最高"的那层，避免把刚写满的层清零。
     */
    fun suggestEvict(bytesNeeded: Long): List<String> {
        val candidates = total().layers
            .filter { it.policy == Policy.CACHE && it.bytes > 0 }
            .sortedByDescending { it.percent }
        if (bytesNeeded <= 0) return candidates.map { it.name }
        val out = ArrayList<String>()
        var acc = 0L
        for (layer in candidates) {
            out.add(layer.name)
            acc += layer.bytes
            if (acc >= bytesNeeded) break
        }
        return out
    }

    private fun fmt(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", bytes / 1024.0 / 1024 / 1024)
        bytes >= 1024L * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024)
        bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    /** 设置页「存储」那一行的短句。 */
    fun summary(): String {
        val s = total()
        return "存储 已用 ${fmt(s.totalBytes)} / 上限 ${fmt(s.totalQuotaBytes)}" +
            "（缓存 ${fmt(s.cacheBytes)} · 用户数据 ${fmt(s.userBytes)} · ${s.layers.size} 层）"
    }

    /** 明细表（设置页展开用；每层一行）。 */
    fun table(): String {
        val s = total()
        val sb = StringBuilder()
        sb.append("层名            类型   已用 / 上限          占比").append('\n')
        for (l in s.layers) {
            sb.append(pad(l.name, 16)).append(pad(if (l.policy == Policy.CACHE) "缓存" else "用户", 6))
                .append(pad(fmt(l.bytes) + " / " + fmt(l.quotaBytes), 20))
                .append(if (l.quotaBytes > 0) String.format(Locale.US, "%.0f%%", l.percent) else "—")
                .append('\n')
        }
        sb.append("合计            ").append("      ").append(fmt(s.totalBytes)).append(" / ").append(fmt(s.totalQuotaBytes))
        return sb.toString()
    }

    private fun pad(text: String, width: Int): String {
        val w = visualWidth(text)
        return if (w >= width) text + " " else text + " ".repeat(width - w)
    }

    /** 中文按 2 个字符宽算，保证设置页里表格列对得齐。 */
    private fun visualWidth(text: String): Int {
        var w = 0
        for (c in text) w += if (c.code > 0x2E80) 2 else 1
        return w
    }
}
