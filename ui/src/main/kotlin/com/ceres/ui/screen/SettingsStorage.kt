package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.HybridRepository
import com.ceres.data.MarketRepository
import com.ceres.data.SwitchableRepository
import com.ceres.ui.AppState
import com.ceres.ui.component.NumText
import com.ceres.ui.component.QuotaChip
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.OsShapes
import androidx.compose.material3.HorizontalDivider

// 由 SettingsScreen.kt 拆出（同 package internal 可见，行为不变）。

@Composable
internal fun StorageSection(state: AppState, expanded: Boolean, onToggle: () -> Unit) {
    val pal = Pal.current
    // 命中统计每次进来重新读；清空/手动刷新时 +1 触发重读。
    var statsTick by remember { mutableIntStateOf(0) }
    var cleared by remember { mutableStateOf(false) }
    var resetted by remember { mutableStateOf(false) }
    var freed by remember { mutableLongStateOf(0L) }
    val stats = remember(statsTick) { readCacheStats(state.repo) }
    // 实际磁盘配额与可用空间（perf 的 `RepoCache.storageLine()`：已用 / 上限（可用，自动））。

    // 运行时真值优先；实现不支持自动配额（null）时退回偏好，免得预览里"自动"永远不高亮
    // **区分"实现不支持"与"实现说不是自动"**（UI 审计 UI-B-029）：
    // 旧写法 `runCatching{…}.getOrNull() ?: DisplayPrefs.cacheQuotaAuto` 把 `null`（不支持）兜成偏好值，

    // 现在：null = 这一版数据层没有自动配额，界面就不画"自动"档（与注释承诺一致）。
    val autoQuota = remember(statsTick) {
        runCatching { state.repo.cacheAdmin?.quotaIsAuto() }.getOrNull()
    }
    val quotaAutoSupported = autoQuota != null
    val storageLine = remember(statsTick) {
        runCatching { state.repo.cacheAdmin?.storageLine() }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    CollapsibleSection(
        title = "存储",
        expanded = expanded,
        onToggle = onToggle,
        summary = stats.summaryText,
        trailing = {
            Text(
                "重读存储统计",
                style = MaterialTheme.typography.labelMedium,
                color = pal.accent,
                modifier = Modifier.clip(OsShapes.pill).clickable { statsTick++ }.padding(horizontal = 8.dp, vertical = 2.dp),
            )
        },
    ) {
        GroupCard {
        // 缓存统计：标题行只放「内存占用 / 条目 / 命中率」三个会变的数，

        // 「是真的空」还是「读错实例/读不到」。
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconWell(
                Icons.Filled.Storage,
                if (stats.available) Color(0xFF9CA3AF) else Color(0xFFEF4444),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("行情缓存", style = MaterialTheme.typography.bodyMedium)
                Text(
                    stats.summaryText,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (stats.available) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                )
            }
            if (stats.hitRate != null) {
                NumText(stats.hitRate, MaterialTheme.colorScheme.onSurface, 13.sp, FontWeight.SemiBold)
            }
        }
        MonoBlock(stats.detailLines)
        if (storageLine != null) {
            Hairline()
            PerfBlockHead(Icons.Filled.Storage, "磁盘配额", "容量跟磁盘走：max(512MB, 可用×15%)，上限 8GB", Color(0xFF3B82F6))
            MonoBlock(storageLine)
        }
        Hairline()
        // 「预取范围」那行已删（只读、无动作，与刷新页的保温巡检重复）：
        // 事实挪到「刷新与网络」的保温巡检副标题里 ——「前台定时焐热三大指数 + 自选前 20 只（日K/分时/五档）与当前个股」。

        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconWell(Icons.Filled.Storage, Color(0xFF8B5CF6))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("缓存上限", style = MaterialTheme.typography.bodyMedium)
                Text(
                    // 与 `CacheKind` 表逐条对齐（以前写「K 线留 7 天、分时留 18 小时」，两个数都不对）：
                    // BARS 30 天、BARS_MIN 24 小时、TRENDS 4 天（跨周末也能回看 3 个交易日）。
                    "超限按最久未用淘汰；日/周/月 K 留 30 天、分钟 K 24 小时、分时 4 天",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        // 没有缓存层时整组只留一句说明（UI 审计 UI-B-056）：原来「统计不可用（当前数据源没有缓存层）」

        if (!stats.available) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
                Text(
                    "当前数据源没有缓存层：下面的上限档位与「清空缓存」对它都不生效，所以这里不画。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@GroupCard
        }
        // 讲清"哪一档在生效"：点了胶囊就 `setQuotaBytes()` → 自动配额当场关掉（`quotaAuto=false`），
        // 上限变成写死值；不点时跟着磁盘可用空间复算（每 10 分钟一次）。
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp).padding(bottom = 8.dp),
        ) {
            Text(
                // 自动配额的真值：`Cache.autoQuotaBytes()` = 可用空间 ×15%，夹在 512MB–8GB，每 10 分钟复算。

                "点档位 = 固定上限（自动复算关闭）；不点则跟磁盘走（可用空间 15%，512MB–8GB）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
            )
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp)
                .padding(bottom = 12.dp)
                // 窄屏/大字号下宁可横向滚，也不许把胶囊压成三行
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // 「自动」必须排在前面并且只在实现支持时出现：`setQuotaBytes()` 一被调用就关掉自动配额，

            if (quotaAutoSupported) {
                QuotaChip(text = "自动", active = autoQuota) {
                    // 三件事一起做：写偏好（重启后还认得"自动"）、改运行时、立刻重读。

                    DisplayPrefs.cacheQuotaAuto = true
                    DisplayPrefs.save()
                    runCatching { state.repo.cacheAdmin?.setQuotaAuto(true) }
                    statsTick++
                }
            }
            listOf(256, 512, 1024, 2048).forEach { mb ->
                // 自动档生效时，固定档位一个都不高亮 —— 否则界面会同时亮两个"当前"
                // 不支持自动配额时，"自动"档不参与判定，固定档位按偏好高亮
                val on = (autoQuota != true) && (DisplayPrefs.cacheQuotaBytes shr 20) == mb.toLong()
                QuotaChip(
                    // 紧凑单位：360dp 上 5 个胶囊要能一屏放下，"512 MB"这种写法会挤爆
                    text = if (mb >= 1024) "${mb / 1024}G" else "${mb}M",
                    active = on,
                ) {
                    DisplayPrefs.cacheQuotaBytes = mb.toLong() shl 20
                    // 点固定档位 = 关掉自动：偏好与运行时两边同时落，别让重启后的行为与屏幕上不一致
                    DisplayPrefs.cacheQuotaAuto = false
                    DisplayPrefs.save()
                    applyCacheQuota(state.repo, mb.toLong() shl 20)
                    statsTick++
                }
            }
        }
        }
    }
}

/**
 * 配额档位胶囊已移到 `component/QuotaChip`（见 `component/MonoBlock.kt`）：
 * 底色不能留在页面里（arch-check 的"裸 `.background(`"门），而它的几何与三态语义
 * 又和 `OsChip` 不同（pill 形、14/7dp、选中 0.18），所以单列成组件而不是硬套 `OsChip`。
 * 跨包，所以本文件要 import（`com.ceres.ui.component.QuotaChip`）。
 */

/**
 * 解析 `Cache.stats()` 的中文格式，兼容被上层加过前缀的变体：
 *  · `MarketRouter` 前缀 `模式=A股 · `，其他市场按行追加 `港股：…`
 *  · `GlobalRepository` 前缀 `港股：`
 *  · `HybridRepository` 在末尾追加 ` · 通达信 … · 源健康：…`
 * 取第一行做数字口径，多行时在 detail 里只保留来源说明（其余市场要看就去行情页）。
 */
internal fun readCacheStats(repo: com.ceres.data.MarketRepository): CacheSnapshot {
    val source = repoLabel(repo)
    val raw = runCatching { repo.cacheStats() }.getOrNull()
    if (raw == null) return CacheSnapshot(source, "读取统计时抛异常")
    val text = raw.trim()
    if (text.isEmpty()) return CacheSnapshot(source, "数据层返回空串")
    // 接口默认实现就是这四个字（MockRepository 等），它代表「这个数据源没有缓存层」，不是「缓存是空的」。
    if (text == "无缓存" || text == "无缓存统计") {
        return CacheSnapshot(source, "当前数据源没有缓存层", raw = text)
    }

    val firstLine = text.lineSequence().firstOrNull()?.trim().orEmpty()
    // 中文格式：`内存 22.8 KB / 128.0 MB（7 条） · 磁盘 … · 命中 12 · 未命中 0（… 命中率 100.0%）`
    val mem = Regex("""内存\s+([^/]+?)\s*/\s*([^（(]+?)\s*[（(](\d+)\s*条""").find(firstLine)
    val disk = Regex("""磁盘\s+([^/]+?)\s*/\s*([^（(]+?)\s*[（(](\d+)\s*个文件""").find(firstLine)
    // `命中 (\d+)` 不会误吃「命中率 100.0%」（率后面不是数字）；也不会吃 `未命中 0`（前面必须是空格/·/括号）。
    val hits = Regex("""(?:^|[\s·（(])命中\s+(\d+)""").find(firstLine)?.groupValues?.get(1)?.toIntOrNull()
    val misses = Regex("""未命中\s+(\d+)""").find(firstLine)?.groupValues?.get(1)?.toIntOrNull()
    val rate = Regex("""命中率\s+([\d.]+%)""").find(firstLine)?.groupValues?.get(1)
    // 括号里那两个计数：`（陈旧 3 · 磁盘 20 · 合并 4 · 后台刷新 6 失败 0 · 命中率 88.0%）`
    // 必须和前面的 `磁盘 699.8 KB` 区分开，所以只认「磁盘 + 纯数字」这种形态。
    val stale = Regex("""陈旧\s+(\d+)""").find(firstLine)?.groupValues?.get(1)?.toIntOrNull()
    val diskHits = Regex("""磁盘\s+(\d+)(?=\s*·)""").find(firstLine)?.groupValues?.get(1)?.toIntOrNull()

    if (mem == null && hits == null) {
        // 没认出格式：把原始串（截断）回显，比说「暂无缓存」有用得多。
        val hint = text.take(60).replace('\n', ' ')
        return CacheSnapshot(source, "格式未识别：$hint", raw = text)
    }
    return CacheSnapshot(
        source = source,
        reason = null,
        memUsed = mem?.groupValues?.get(1)?.trim(),
        memCap = mem?.groupValues?.get(2)?.trim(),
        entries = mem?.groupValues?.get(3)?.trim()?.toIntOrNull(),
        diskUsed = disk?.groupValues?.get(1)?.trim(),
        diskCap = disk?.groupValues?.get(2)?.trim(),
        diskFiles = disk?.groupValues?.get(3)?.trim()?.toIntOrNull(),
        hits = hits,
        misses = misses,
        staleHits = stale,
        diskHits = diskHits,
        hitRate = rate,
        raw = text,
    )
}


internal fun repoLabel(repo: com.ceres.data.MarketRepository): String {
    // 实例自己报名字（`MarketRepository.instanceLabel`）。原先这里 `as? SwitchableRepository` 反推包装层，
    // 多包一层（例如探针包一层计数仓库）就退回裸类名，排查时反而误导。
    val label = runCatching { repo.instanceLabel() }.getOrNull()

    // 认不出人话名就写「—」，把"读不到"如实说成读不到，比抛一个内部类名有用。
    return label?.takeIf { it.isNotBlank() } ?: "—"
}

/**
 * 清空缓存并返回释放的字节数。
 *
 * 走契约 [com.ceres.data.CacheAdmin]（`MarketRepository.cacheAdmin`），**不再 `as?` 具体实现**：
 * 之前那版在多市场包装（`SwitchableRepository`）下 cast 恒为 null，于是按钮"点了没反应"却没人发现。
 */
internal data class ClearCacheResult(
    val ok: Boolean,
    /** 释放的字节数（数据层回执；失败时恒 0）。 */
    val freedBytes: Long,
    /** 失败原文（ok=true 时为 null）。 */
    val failure: String? = null,
)


internal fun clearCache(repo: com.ceres.data.MarketRepository): ClearCacheResult {
    val admin = repo.cacheAdmin
        ?: return ClearCacheResult(ok = false, freedBytes = 0L, failure = "这个数据源没有缓存层（cacheAdmin 为空）")
    return runCatching { admin.clearCache() }
        .fold(
            onSuccess = { bytes ->
                // 缓存清空了，页面保活的速记（A 方案）也一起清：否则清完回来首帧还是旧值
                com.ceres.ui.component.PageRetain.clear()
                ClearCacheResult(ok = true, freedBytes = bytes)
            },
            onFailure = { e ->
                ClearCacheResult(ok = false, freedBytes = 0L, failure = "清空失败：" + (e.message ?: e.javaClass.simpleName))
            },
        )
}

internal fun applyCacheQuota(repo: com.ceres.data.MarketRepository, bytes: Long) {
    repo.cacheAdmin?.let { admin -> runCatching { admin.setQuotaBytes(bytes) } }
}

/**
 * 字节数 → 容量串。口径在 `Units.fmtBytes`（唯一格式化处，`tools/format_check.py` 的 R1
 * 不许显示层自己拼 `String.format`）。这里保留同名薄壳是为了不动 8 个调用点。
 */
internal fun formatBytes(b: Long): String = com.ceres.data.units.Units.fmtBytes(b)

/** 0.6dp 分隔线。本文件自留一份 private：同 package 内 KeyedSourcesScreen 也有同名 private，
 *  写成 internal 会与其冲突（Conflicting overloads）。 */
@Composable
private fun Hairline() {
    HorizontalDivider(
        thickness = 0.6.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f),
    )
}
