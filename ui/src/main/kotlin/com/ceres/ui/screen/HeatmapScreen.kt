package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.hypot
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import com.ceres.data.Board
import com.ceres.data.BoardKind
import com.ceres.data.MarketRepository
import com.ceres.data.Quote
import com.ceres.data.RankKind
import com.ceres.data.Result
import com.ceres.data.getOrNull
import com.ceres.ui.AppState
import com.ceres.ui.Route
import com.ceres.ui.component.FRect
import com.ceres.ui.component.SegmentedRow
import com.ceres.ui.component.squarify
import com.ceres.ui.component.Tag
import com.ceres.ui.component.rememberDataWithError
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.pressScale
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsMetrics

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 热力图 — Finviz / TradingView stock-heatmap 那套 squarified treemap。
// 两级：外圈=板块（行业/概念），内圈=成分股。面积=成交额或市值，颜色=涨跌幅深浅。
// 参考实现来源：Ceres 的 dashboard 只嵌了 TradingView widget
// （STOCK_HEATMAP_CONFIG: blockSize=market_cap_basic, blockColor=change, grouping=sector），
// 没有自己的算法与配色，所以布局按 Bruls et al. 的 squarify 自己算，配色走本项目的 Pal。
// ─────────────────────────────────────────────────────────────────────────────────────────────


data class HeatGroup(
    val code: String,
    val name: String,
    val pct: Double,
    val stocks: List<Quote>,
    val degraded: Boolean = false,
)

data class PlacedStock(val quote: Quote, val rect: FRect)

data class PlacedGroup(val group: HeatGroup, val rect: FRect, val head: Float, val stocks: List<PlacedStock>)

/** 板块头占的高度（dp）。低于这个高度就不画头，直接铺色块。 */
private const val GROUP_HEAD_DP = 15f

/**
 * 个股格子里画什么。**判据只有一条：画不下就一个字都不画，绝不许半截。**
 *
 * 为什么抽成枚举 + 纯函数：以前是 Composable 里两个布尔（`big` / `mid`），阈值写死在渲染路径上，
 * JVM 侧没法断言，于是"44dp 的格子到底该不该写字"只能靠人看图猜。
 *
 * 阈值从**实测**来（1080px 宽 / density 2.75，10sp；样张 `shots/heat.png`）：
 * - 六个字符的墨迹：「+1.24%」**86px = 31.3dp**、「+3.42%」92px = 33.5dp、「+4.86%」95px = 34.5dp
 *   → 单字符 5.2–5.75dp。最长形态「+20.04%」七个字符按最宽字符外推 ≈ **40.2dp**，取整 **40dp**
 *   （两侧各溢 0.1dp = 0.27px，肉眼不可见；抬到 42 会把 40–42dp 的格子又推回"不写字"）。
 * - 旧注释写「约 44dp」、旧阈值 `mid` 要求 `w >= 45f`（`big` 还要 `52f`）—— 比实测宽 5–10dp，
 *   于是 36–44dp 的格子明明塞得下却被判"太小、一个字不画"（`shots/heat.png` 实测有这个尺寸的无字格）。
 * - 名称 + 涨跌幅两行：中文名 4 字 × 10sp ≈ 40dp，取 46dp 留左右各 3dp 内边距；
 *   两行 10sp/12sp 行高合计 24dp，加上下各 1dp 取 26dp。
 */
internal enum class StockCellMode {
    /** 只画色块（面积太小，写字必被裁）。 */
    BLOCK,
    /** 只画涨跌幅。 */
    PCT,
    /** 名称 + 涨跌幅。 */
    NAME_PCT,
}

/**
 * 涨跌幅文本宽度上限（dp）。
 *
 * 七字符最坏形态「+20.04%」按实测单字符宽度（5.22–5.75dp）外推 ≈ **40.2dp**，
 * 取整 **40dp**：40dp 下两侧各溢出 ≈0.1dp（2.75 density 下 0.27px），肉眼不可见、不算"半截"；
 * 再往上抬就会把 40–42dp 的格子又推回"不写字"，而那尺寸其实塞得下（旧阈值 45f 就是错在这里）。
 */
private const val CELL_PCT_W = 40f

/** 只写涨跌幅的最小格子（dp）：宽度够、高度至少一行 11dp + 内边距。 */
private const val CELL_PCT_MIN_H = 13f

/** 名称 + 涨跌幅两行所需（dp）。 */
private const val CELL_NAME_W = 46f
private const val CELL_NAME_H = 26f

/**
 * 决定一个格子画几行字。**阈值不满足就往下降一档，绝不"截断显示"** ——
 * 半个百分号比没有百分号更糟：`+17.03` 会被读成价格（1.6.0 前踩过）。
 */
internal fun stockCellMode(wDp: Float, hDp: Float): StockCellMode = when {
    wDp >= CELL_NAME_W && hDp >= CELL_NAME_H -> StockCellMode.NAME_PCT
    wDp >= CELL_PCT_W && hDp >= CELL_PCT_MIN_H -> StockCellMode.PCT
    else -> StockCellMode.BLOCK
}

/** 块与块之间的沟（dp）。Finviz 也是 1-2px 的深色缝。**屏幕口径**，不随缩放变化。 */
internal const val GUTTER_DP = 1.5f


internal fun drawInsetDp(): Float = GUTTER_DP / 2f


internal fun screenGutter(scale: Float): Float = GUTTER_DP.coerceAtLeast(0f)

/** 板块头在屏幕上的最大高度（dp）。地图的标签不随视野放大，板块名同理。 */
internal const val HEAD_SCREEN_MAX_DP = 18f

/**
 * 板块头最少要有多少**可见**宽度才画（dp）。低于这个宽度只剩「化…」这种半截名，
 * 比没有更糟；放大后板块比屏幕宽是常态，所以判据必须是"可见宽度"而不是"整块宽度"。
 */
internal const val HEAD_MIN_VISIBLE_W = 72f


internal fun headBandDp(headWorld: Float, scale: Float, boardScreenH: Float): Float {
    if (headWorld <= 0f) return 0f
    val scaled = headWorld * scale
    val cap = minOf(HEAD_SCREEN_MAX_DP, boardScreenH * 0.4f)
    return scaled.coerceAtMost(cap).coerceAtLeast(0f)
}

/**
 * 成分股区在**纵向**的补偿系数：让格子铺满"头以下到板块底"的屏幕高度。
 *
 * 为什么需要：头按屏幕口径封顶后，屏幕上的可用高度 `boardScreenH − [headBandDp]` 会
 * **大于**世界口径换算来的 `(rh − head) × scale`，差的这一截如果不补，底部就留一条空洞；
 * 而旧实现（头归零）则是把整片成分股上移，看起来就是"卡片错位"。
 * 系数 ≥ 1，典型情形 1.0–1.02（2.4x 下大板块误差 <2%）；只有被压到极小的小板块才会明显拉伸 ——
 * 那种尺寸的格子本来只画色块，拉伸不可见。横向不受头影响，系数恒 1，不加。
 */
internal fun cellStretchY(headWorld: Float, scale: Float, boardScreenH: Float): Float {
    val innerScreen = boardScreenH - headBandDp(headWorld, scale, boardScreenH)
    val innerWorld = boardScreenH - headWorld * scale
    return if (innerScreen <= 0.5f || innerWorld <= 0.5f) 1f else (innerScreen / innerWorld).coerceAtLeast(1f)
}


private const val HEAT_GROUPS = 48
private const val HEAT_MEMBERS = 24

/** 成分股并发批大小与批间隔：见 loadHeatmap 里的注释（48 个一次性并发会被闸门拒掉大半）。 */
private const val HEAT_MEMBERS_CONCURRENCY = 5
private const val HEAT_CHUNK_GAP_MS = 210L

/**
 * 外圈最小占比：按成交额分配面积时，小板块会被挤成看不见的细缝。
 * 这里给每个板块的**外框**一个面积下限（0.4%），只有外框受影响，板块内部仍按真实成交额分配，
 * 代价是外框面积不再严格等于成交额——页脚为此写明"面积≈成交额"。
 */
private const val MIN_GROUP_SHARE = 0.004f

@Composable
fun HeatmapScreen(state: AppState, onBack: () -> Unit) {
    val pal = Pal.current
    // 港美期货没有「板块 → 成分股」这两条腿（`boards()`/`constituents()` 恒 Err），
    // 热力图在这个市场结构上画不出来 —— 与"这一轮没取到"必须分开说（2026-11-28 T1）。
    val isCnMarket = state.market == com.ceres.ui.Markets.CN
    var kind by remember { mutableStateOf(BoardKind.INDUSTRY) }
    var byAmount by remember { mutableStateOf(true) }
    var showLegend by remember { mutableStateOf(true) }

    // 顶栏刷新 / 失败重试 / 再点同一分类都走 retryTick：它进 key → 真的重新请求
    // （quant 的按钮审计 v1 #3：热力图原本既没有刷新入口，失败态也没有重试）。
    var retryTick by remember { mutableIntStateOf(0) }
    // 刷新按钮要能作废缓存再取（见 ui/data/Refresh.kt），协程作用域放在页面级
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // 只按 kind 取数：切换「面积」不该重发请求，amount/marketCap 两份都在 Quote 里。

    // 刷新按钮（retryTick 变化）必须**绕过**快照簿真取一次，否则"点刷新没反应"。
    // force 只在**点刷新的那一次**生效（2026-12-18 qshot-c 实测）：写成 `retryTick > 0` 后
    // 整页生命周期内 force 恒真 —— 刷新→DataPulse 成功→再取（还 force）→再成功→自持请求风暴。
    val forcedForTick = remember { intArrayOf(-1) }
    val (loaded, error) = rememberDataWithError(
        "heatmap-$kind-$retryTick-${state.market}",
        HeatLoaded(),
        // 只认这两类脉冲：热力图花的是 1 + 48 个请求，被无关页面的成功叫醒是纯浪费
        // （交易时段 60s 窗口一过，任意 DataPulse 都会触发一轮）。
        datasets = listOf(
            com.ceres.data.perf.DayPolicy.Dataset.BOARDS,
            com.ceres.data.perf.DayPolicy.Dataset.QUOTES,
        ),
    ) {
        val force = retryTick != forcedForTick[0]
        forcedForTick[0] = retryTick
        loadHeatmap(state.repo, kind, force = force)
    }
    val groups = loaded.groups
    val openBoard: (HeatGroup) -> Unit = { g -> if (g.code.isNotEmpty()) state.push(Route.Board(g.code, g.name)) }
    val openSecurity: (Quote) -> Unit = { q -> state.openSecurity(q.secid, q.name) }

    // 根要有底色：否则浅色主题下整页透出预览容器的黑底（资讯详情踩过同一个坑）。
    // 整屏不透明底 → 云雾在本页一个像素都看不见，直接跳过那一次全屏 blit（1.9.12）。

    com.ceres.ui.theme.SuppressCloudWhileVisible()
    // ⚠️ 这层整屏不透明底会让 `OsTheme` 的云雾（≈43.6 ms/帧的那张底图）在本页**完全不可见**。
    // 这是全屏图形页的**有意选择**（热力图自己就是一整屏色块，再叠一层云雾只会糊），
    // 不是 bug、**别当性能问题删掉**（删了只会露出云雾、页面反而更脏）。

    Column(
        Modifier
            .widthIn(max = OsMetrics.contentMaxWidth)
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding(),
    ) {
        // 顶栏：与资讯详情同构（返回 + 标题 + 副行）
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = MaterialTheme.colorScheme.onSurface)
            }
            Column(Modifier.weight(1f)) {
                Text("热力图", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1)
                // 两行写，**时刻必须留在第一行**：原来是「个数 + 选样 + 面积 + 颜色 + 时刻」挤一行，
                // 1080 宽下 ellipsis 恰好把最后那段「数据 14:58」吃掉 —— 于是"有落盘"改完之后

                Text(
                    // 第一行只回答"多少 + 几点"：49/496 与 48/496 看起来都是"一屏板块"，
                    // 不写个数会被读成"全部板块"；时刻陈旧时缀「缓存」。
                    "显示 ${groups.size}${if (loaded.total > groups.size) "/${loaded.total}" else ""} 个板块" + loaded.note,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    // 第二行写口径（选样与面积确实可能是两件事：市值模式下面积按市值分配）。
                    // 成交额模式改用 `loaded.areaLabel`：源没给成交额时它自己会说"等权"，不再印"成交额"（A-007）。
                    // B-022：360dp 下这一行会被 ellipsis 截掉尾巴，所以放到两行内允许折行（不再 maxLines=1）。
                    "${loaded.pickLabel} · ${if (byAmount) loaded.areaLabel else "面积≈市值"} · 颜色=涨跌幅",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // 部分退化不许给整页作伪证：曾经的写法是 `groups.any { it.degraded }` → 整页标「降级」，

            // 现在分子分母都印（「降级 3/12」），全退化才写「降级」。
            degradedTagText(groups.count { it.degraded }, groups.size)?.let { Tag(it, pal.flat) }
            IconButton(onClick = {
                scope.launch {
                    com.ceres.ui.data.forceRefreshPage(
                        state.repo,
                        com.ceres.data.Caller.HEATMAP,
                        com.ceres.data.MarketMode.CN,
                        reason = "热力图刷新",
                    )
                    retryTick++
                }
                Unit
            }) {
                Icon(Icons.Filled.Refresh, contentDescription = "刷新热力图", tint = MaterialTheme.colorScheme.onSurface)
            }
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier.size(34.dp).clip(OsShapes.chip)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .pressScale()
                    .clickable { showLegend = !showLegend },
                contentAlignment = Alignment.Center,
            ) { Text("图例", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }

        // 两组分段开关：行业/概念、成交额/市值
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SegmentedRow(
                options = listOf(BoardKind.INDUSTRY, BoardKind.CONCEPT),
                selected = kind,
                label = { if (it == BoardKind.INDUSTRY) "行业" else "概念" },
                // 再点一次同一个分类 = 手动重取（一个请求的成本，比"点了没反应"好）
                onSelect = { picked -> if (picked == kind) retryTick++ else kind = picked },
                modifier = Modifier.weight(1f),
            )
            SegmentedRow(
                options = listOf(true, false),
                selected = byAmount,
                label = { if (it) "成交额" else "市值" },
                onSelect = { byAmount = it },
                modifier = Modifier.weight(1f),
            )
        }

        if (showLegend) {
            val base = MaterialTheme.colorScheme.surfaceContainerLow
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp).padding(bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                listOf(-6.0, -3.0, 0.0, 3.0, 6.0).forEach { p ->
                    Box(
                        Modifier.size(width = 26.dp, height = 8.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(heatFill(p, pal, base))
                            // H5：浅色下"平"那一格（0.26 灰叠白）几乎与页面同色，加 1dp 边才看得出是色阶
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(2.dp)),
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    "−6% ← 平 → +6% · ${if (state.upIsRed) "红涨绿跌" else "绿涨红跌"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }

        Box(Modifier.fillMaxWidth().weight(1f).padding(start = 10.dp, end = 10.dp, bottom = 10.dp)) {
            when {
                // 港美期货：热力图的两级结构（板块 → 成分股）在这个市场**结构上不成立** ——
                // `boards()` 恒 Err、`constituents()` 恒 Err（见 GlobalRepository），
                // 降级用的 `rank()` 也恒 Err。所以这里不是"暂时取不到"，是"这个市场没有这张图"。
                // 2026-11-28 港美期货专项 T1：旧写法给的是「热力图暂时取不到数据 / 点此重试」——

                error != null && groups.isEmpty() && !isCnMarket ->
                    Box(Modifier.fillMaxSize().padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
                        com.ceres.ui.component.CapabilityNote(
                            title = "该市场没有板块热力图",
                            detail = "热力图是「板块 → 成分股」两级结构，需要行业板块与板块成分股两份数据；" +
                                "港股、美股与期货的免费通道都没有这两项（A 股有东财行业板块）。" +
                                "这里的「行业/概念」切换在这个市场不会出数，刷新也不会有。",
                            kind = com.ceres.ui.component.CapabilityKind.MISSING,
                        )
                    }
                error != null && groups.isEmpty() -> HeatmapMessage(
                    "热力图暂时取不到数据",
                    "$error\n点此重试",
                    onRetry = { retryTick++ },
                )
                groups.isEmpty() -> HeatmapSkeleton()
                else -> Treemap(groups, byAmount, pal, openBoard, openSecurity)
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 取数：板块 → 并行取成分股。任何一个板块成分失败就跳过它；全失败退化到成交额榜。
// ─────────────────────────────────────────────────────────────────────────────────────────────


data class HeatLoaded(
    val groups: List<HeatGroup> = emptyList(),
    /** 数据时刻 `HH:mm`（成分股 `quoteAt` 的最大值；没有 quoteAt 时写"取数 HH:mm"）。 */
    val freshAt: String? = null,
    /** 这一屏是从**多少个板块**里选出来的（0 = 不知道，别拿 groups.size 冒充总数）。 */
    val total: Int = 0,
    /** true = 这份数据**早于最近一次收盘**（收盘后看盘/盘中超时），不能当"今日终值"。 */
    val stale: Boolean = false,
    /** 选样口径文案（[heatPickLabel]）：成交额全 0 回退家数时不能说"按成交额选样"。 */
    val pickLabel: String = "按成交额选样",
) {
    /**
     * 面积口径（A-007）：抬头第二行同时印「按家数选样（源未提供成交额）」与「面积≈成交额」，
     * 而这两句在同屏是**互相否定**的 —— 源既然没给成交额，面积就按 `weightOf` 退回等权（=家数），
     * 再写"面积≈成交额"等于拿选样口径的退让去给面积作伪证（审计样张 `audit/heat.png` 抬头就是这句）。
     *
     * 判据直接读 [pickLabel]（它与 [selectHeatBoards] 的 `byAmount` 同一来源），不另存一份布尔值：
     * 两个字段各自被缓存/回填时才有机会漂移，这里只有一个真相。
     */
    val areaLabel: String get() =
        if (pickLabel.contains("家数")) "面积≈等权（源未提供成交额）" else "面积≈成交额"

    /** 抬头副行的追加段：` · 数据 HH:mm`，陈旧时再缀「（缓存）」。 */
    // `freshAt` 自己带口径词：有 quoteAt 时是「HH:mm」（数据时刻），没有时是「取数 HH:mm」
    // （取数时刻 —— 两者不是一回事，别把取数时刻写成数据时刻）。
    val note: String get() = freshAt?.let { " · $it" + if (stale) "（缓存）" else "" }.orEmpty()
}


internal fun selectHeatBoards(boards: List<Board>, n: Int): List<Board> {
    if (boards.isEmpty() || n <= 0) return emptyList()
    val byAmount = boards.any { it.amount > 0.0 }
    val sorted = if (byAmount) {
        boards.sortedWith(
            compareByDescending<Board> { it.amount }
                .thenByDescending { it.upCount + it.downCount }
                .thenBy { it.code },
        )
    } else {
        boards.sortedWith(
            compareByDescending<Board> { it.upCount + it.downCount }.thenBy { it.code },
        )
    }
    return sorted.take(n)
}

/** 选样口径的**文案**（与 [selectHeatBoards] 的 `byAmount` 同一判据）：源没给成交额时如实写退回家数。 */
internal fun heatPickLabel(boards: List<Board>): String =
    if (boards.any { it.amount > 0.0 }) "按成交额选样" else "按家数选样（源未提供成交额）"


/**
 * 页面级快照能不能复用（**纯函数**，[HeatBook.reuse] 的唯一判据；探针直接钉）。
 *
 * @param entryDay 快照是哪天的（`yyyyMMdd`）
 * @param entryAt 快照是**什么时候取的**（epoch ms）
 * @param day 现在哪天的
 * @param trading 现在是否在盘中窗口（09:15–15:05）
 * @param nowMillis 现在
 */
internal fun heatSnapshotReusable(entryDay: String, entryAt: Long, day: String, trading: Boolean, nowMillis: Long): Boolean {
    if (entryDay != day) return false
    if (!trading) {
        // 非交易时段：只认「晚于最近一次收盘」的快照（修 14:58 帧冻结一下午）。
        return entryAt >= com.ceres.data.clock.CacheRevalidate.lastCloseBefore(nowMillis)
    }
    // 盘中：60 秒窗口（板块涨跌幅随时在动）
    return nowMillis - entryAt <= 60_000L
}

private object HeatBook {
    data class Entry(
        val day: String,
        val atMillis: Long,
        val hhmm: String,
        /** 行情自身的时刻（成分股 `quoteAt` 的最大值）；null = 这一批没带时刻。 */
        val dataMillis: Long?,
        val groups: List<HeatGroup>,
        /** 选样口径文案（复用快照时也要如实说）。 */
        val pickLabel: String = "按成交额选样",
    )

    private val map = HashMap<BoardKind, Entry>()
    private val lock = Any()

    /**
     * 可复用的快照；返回 null 表示"必须真取"。
     *
     * 非交易时段**不再无条件复用**（2026-12-24，修"14:58 冻结一下午"）：
     * 旧判据只看"同一个 day"，于是 14:58 进过一次页面（仍在 09:15–15:05 的盘中窗口内），
     * 15:30 再进来就直接画 14:58 那一帧，当天剩下的时间涨跌幅都停在 14:58，
     * 与收盘价不一致而且**再也不会刷新**（同一天永远命中）。
     * 现在的附加条件：非交易时段复用的快照必须**晚于最近一次收盘**（[CacheRevalidate.lastCloseBefore]）；
     * 不够晚就真取一次（15:30 那次会把当日收盘值补上，之后再复用）。
     */
    fun reuse(kind: BoardKind, day: String, trading: Boolean, nowMillis: Long): Entry? = synchronized(lock) {
        val e = map[kind] ?: return null
        if (e.groups.isEmpty()) return null
        if (!heatSnapshotReusable(e.day, e.atMillis, day, trading, nowMillis)) return null
        e
    }

    fun stamp(kind: BoardKind): String = synchronized(lock) { map[kind]?.hhmm.orEmpty() }

    fun put(kind: BoardKind, day: String, hhmm: String, atMillis: Long, dataMillis: Long?, groups: List<HeatGroup>, pickLabel: String = "按成交额选样") = synchronized(lock) {
        if (groups.isEmpty()) return
        map[kind] = Entry(day, atMillis, hhmm, dataMillis, groups, pickLabel)
    }

    private val prefilled = HashSet<BoardKind>()

    /**
     * 冷启预填：从页面级磁盘快照（[com.ceres.ui.data.HeatSnapshot]）把上一屏灌进内存快照簿。
     *
     * 每个 kind **每个进程只试一次**：读了没有再读就是白付磁盘（`prefilled` 挡住）。
     * 灌进来的条目带它自己的 `atMillis`，因此 `reuse()` 的判据（非交易时段须晚于最近收盘、
     * 盘中 60s 窗口）照样管着它 —— 这是"第三层不许绕过第二层规则"的落实。
     */
    fun prefill(kind: BoardKind, day: String) = synchronized(lock) {
        if (!prefilled.add(kind)) return
        if (map[kind] != null) return
        val snap = com.ceres.ui.data.HeatSnapshot.load(kind, day) ?: return
        map[kind] = Entry(day, snap.atMillis, com.ceres.data.clock.MarketClock.hhmmOf(snap.atMillis), snap.dataMillis, snap.groups)
    }

    /** 探针用：清空（不清就会让"复用"变成假绿）。 */
    fun clearForProbe() = synchronized(lock) {
        map.clear()
        prefilled.clear()
        com.ceres.ui.data.HeatSnapshot.clear()
    }
}

private suspend fun loadHeatmap(
    repo: MarketRepository,
    kind: BoardKind,
    /** 强制真取（顶栏刷新按钮）：跳过快照簿，且成功后覆盖。 */
    force: Boolean = false,
): Result<HeatLoaded> =
    coroutineScope {
        // 先问快照簿：能复用就 0 请求返回（并带上"取自 HH:mm"）
        val clock = runCatching { com.ceres.data.clock.MarketClock.now() }.getOrNull()
        val trading = clock != null && clock.isTradeDay && clock.minutes in 9 * 60 + 15..15 * 60 + 5
        // 页面级磁盘快照（第三层）：冷启时 HeatBook 是空的，而 RepoCache 那条路要读 1 + 48 个文件

        // 上一屏灌进快照簿，随后仍走 `reuse()` 的同一套判据 —— 所以它只可能省"读 49 个文件"，
        // 不可能把过期的一屏当成新的（过期的那一帧照样被判过期并真取）。
        if (!force) clock?.let { c ->
            HeatBook.prefill(kind, c.ymd8)
        }
        if (!force) clock?.let { c ->
            val e = HeatBook.reuse(kind, c.ymd8, trading, c.epochMillis)
            if (e != null) {
                // 印数据时刻；没有 quoteAt 时才退到取数时刻并明说是"取数"（2026-12-18 qshot-c C3）。
                val at = e.dataMillis?.let { hhmmOf(it) } ?: "取数 ${e.hhmm}"
                return@coroutineScope Result.Ok(HeatLoaded(e.groups, at, pickLabel = e.pickLabel))
            }
        }
        val boards = repo.boards(kind, 500).getOrNull().orEmpty()
        val pickLabel = heatPickLabel(boards)
        // 选样与"面积"必须同口径：按成交额降序（`selectHeatBoards` 里有完整理由与回退规则）。
        val picked = selectHeatBoards(boards, HEAT_GROUPS)
        // 分批并发：一次 48 个 `constituents` 会在闸门口被拒（东财板块接口 5 QPS，突发只放行个位数），
        // 实测 48 并发只有 3 个板块拿到成分股，整页退化成"3 个板块"甚至掉进降级分支。
        // 5 个一批 + 批间 210ms（[HEAT_MEMBERS_CONCURRENCY]/[HEAT_CHUNK_GAP_MS]，实测口径见文件顶注释）：
        // 整轮约 10–12 秒，但 48 个板块基本都能填上。
        val parts = ArrayList<Pair<Board, List<Quote>>>(picked.size)
        for (chunk in picked.chunked(HEAT_MEMBERS_CONCURRENCY)) {
            val got = chunk
                .map { b -> async { b to repo.constituents(b.code, HEAT_MEMBERS).getOrNull().orEmpty() } }
                .awaitAll()
            parts.addAll(got)
            delay(HEAT_CHUNK_GAP_MS)
        }
        val groups = parts.mapNotNull { (b, quotes) ->
            if (quotes.isEmpty()) null else HeatGroup(b.code, b.name, b.pct, quotes)
        }
        if (groups.isNotEmpty()) {
            val hhmm = clock?.hhmm ?: ""
            val dataAt: Long? = groups.asSequence().flatMap { it.stocks.asSequence() }
                .map { it.quoteAt }.filter { it > 0L }.maxOrNull()
            if (clock != null) {
                HeatBook.put(kind, clock.ymd8, hhmm, clock.epochMillis, dataAt, groups, pickLabel)
                // 同一个内容也写一份页面级磁盘快照（第三层）：下次冷启只需读 1 个文件。
                // 写失败不报错（缓存目录不可写就只靠前两层）。
                com.ceres.ui.data.HeatSnapshot.save(kind, clock.ymd8, clock.epochMillis, dataAt, groups)
            }
            // 数据时刻**每次都写**（见 [HeatLoaded] 的注释）；"陈旧"按"是否早于最近一次收盘"判，
            // 而不是按"取回来自哪儿"判 —— 盘上 09:31 的板块和刚取回的 09:31 板块本来就是同一件事。
            val nowMs = clock?.epochMillis ?: System.currentTimeMillis()
            val stale = dataAt != null && dataAt < com.ceres.data.clock.CacheRevalidate.lastCloseBefore(nowMs)
            val at = dataAt?.let { hhmmOf(it) } ?: "取数 $hhmm"
            return@coroutineScope Result.Ok(HeatLoaded(groups, at, total = boards.size, stale = stale, pickLabel = pickLabel))
        }

        // 降级：板块/成分都拿不到（常见于只实现了 rank 的数据源），退回单层成交额榜
        val ranked = repo.rank(RankKind.AMOUNT, 100).getOrNull().orEmpty()
        if (ranked.isNotEmpty()) {
            Result.Ok(HeatLoaded(listOf(HeatGroup("", "成交额榜 TOP100", 0.0, ranked, degraded = true)), pickLabel = "降级（按个股成交额榜）"))
        } else {
            Result.Err("板块与个股都没取到（${if (boards.isEmpty()) "板块空" else "成分股空"}）")
        }
    }

// 布局函数在 component/Treemap.kt（squarify + FRect），1.5.0 抽出共用：
// 开屏页的背景热力图与这一页用的是同一份算法，避免两份实现画出不同的形状。

private fun weightOf(q: Quote, byAmount: Boolean): Double =
    (if (byAmount) q.amount else q.marketCap).let { if (it > 0.0) it else 1.0 }

fun layoutGroups(groups: List<HeatGroup>, byAmount: Boolean, w: Float, h: Float): List<PlacedGroup> {
    // 单组（降级模式）不画板块头，直接铺满
    val single = groups.size == 1 && groups[0].code.isEmpty()
    // squarify 按输入顺序分配矩形，所以先按权重降序排好，再按同一顺序取矩形
    val ordered = groups.sortedByDescending { g -> g.stocks.sumOf { weightOf(it, byAmount) } }
    val boardRects = ArrayList<FRect>(ordered.size)
    // 外框权重 = 真实权重，但抬到"总权重 × MIN_GROUP_SHARE"的下限，否则小板块被挤成细缝
    val rawWeights = ordered.map { g -> g.stocks.sumOf { weightOf(it, byAmount) }.coerceAtLeast(1.0) }
    val totalWeight = rawWeights.sum()
    val floorWeight = (totalWeight * MIN_GROUP_SHARE).toDouble()
    squarify(rawWeights.map { it.coerceAtLeast(floorWeight) }, 0f, 0f, w, h, boardRects)

    val out = ArrayList<PlacedGroup>(ordered.size)
    ordered.forEachIndexed { i, g ->
        val r = boardRects.getOrNull(i) ?: FRect(0f, 0f, 0f, 0f)
        // **布局是无缝拼贴**：块与块共享边界，缝只在绘制时向内收（`drawInsetWorld`）。
        // 旧实现在这里减去 GUTTER_DP，等于把 1.5dp 的缝烘进世界坐标 —— 放大 2.4x 后缝变 3.6dp、

        val rw = r.w
        val rh = r.h
        if (rw <= 2f || rh <= 2f) { out.add(PlacedGroup(g, FRect(r.x, r.y, rw, rh), 0f, emptyList())); return@forEachIndexed }
        val head = if (!single && rh >= 26f && rw >= 44f) GROUP_HEAD_DP else 0f
        // 成分股画在板块内部自己的 Box 里，所以坐标要相对那个 Box（0,0 开始），不能带板块偏移
        val innerW = rw
        val innerH = rh - head
        val placed = ArrayList<PlacedStock>(g.stocks.size)
        if (innerW > 2f && innerH > 2f) {
            val sorted = g.stocks.sortedByDescending { weightOf(it, byAmount) }
            val rects = ArrayList<FRect>(sorted.size)
            squarify(sorted.map { weightOf(it, byAmount) }, 0f, 0f, innerW, innerH, rects)
            sorted.forEachIndexed { j, q ->
                val sr = rects.getOrNull(j) ?: return@forEachIndexed
                placed.add(PlacedStock(q, FRect(sr.x, sr.y, sr.w, sr.h)))
            }
        }
        out.add(PlacedGroup(g, FRect(r.x, r.y, rw, rh), head, placed))
    }
    return out
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 颜色：涨跌幅分档 → 与底色合成出不透明色；文字色按实测对比度在"白/墨"里挑，低于 4.5:1 就不画字
// （这就是"面积小于阈值只显示色块"的另一半：色块太浅也不画字）。
// ─────────────────────────────────────────────────────────────────────────────────────────────

private val INK_DARK = Color(0xFF0B0C0E)

private fun channel(v: Float): Double {
    val s = v.toDouble()
    return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
}

private fun luminance(c: Color): Double = 0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)


internal fun degradedTagText(count: Int, total: Int): String? = when {
    total <= 0 || count <= 0 -> null
    count >= total -> "降级"
    else -> "降级 $count/$total"
}

internal fun contrastRatio(a: Color, b: Color): Double {
    val la = luminance(a)
    val lb = luminance(b)
    return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
}

private fun heatAlpha(pct: Double): Float = when {
    abs(pct) < 0.005 -> 0.26f   // 平盘：0.12 在深色底上看不见，0.26 才和 ±1% 区分得开
    abs(pct) < 0.6 -> 0.20f
    abs(pct) < 1.5 -> 0.32f
    abs(pct) < 2.5 -> 0.46f
    abs(pct) < 4.0 -> 0.60f
    abs(pct) < 6.0 -> 0.74f
    else -> 0.88f
}

private fun heatFill(pct: Double, pal: com.ceres.ui.theme.StockPalette, base: Color): Color {
    val tint = when {
        pct > 0.005 -> pal.up
        pct < -0.005 -> pal.down
        else -> pal.flat
    }
    val wanted = heatAlpha(pct)
    // 深色档位（>0.6）上白字和墨字都过不了 4.5:1，就把填充往回退到最近一个"能写字"的档。
    // 宁可色块淡一点，也不要出现"大块红却没有股票名"——热力图没有名字等于没有信息。
    //
    // 1.6.0 修 bug（quant 审计 H4）：原来是
    //     `for (a in floatArrayOf(wanted, .60, .52, .44, .36, .28)) { … if (a >= wanted) continue; break }`
    //   `continue` 在 a>=wanted（即第一个元素）时跳回循环头，`break` 在第一次下降时立刻退出 ——
    //   0.52/0.44/0.36/0.28 四档**永远走不到**，0.60 也写不了字时直接返回满色块，
    //   而调用方拿到 inkOn()==null 就整块不画字 → 大块纯色无字。
    //   现在：先按"能写字"从深到浅逐档试（只试比 wanted 更淡的档 + wanted 自己），
    //   全都失败时退回最浅的一档（至少保证有字）。
    val candidates = floatArrayOf(1.0f, 0.88f, 0.74f, 0.60f, 0.52f, 0.44f, 0.36f, 0.28f, 0.20f)
        .filter { it <= wanted + 1e-4f }
        .ifEmpty { listOf(wanted) }
    candidates.firstOrNull { a -> inkOn(tint.copy(alpha = a).compositeOver(base)) != null }
        ?.let { a -> return tint.copy(alpha = a).compositeOver(base) }
    // 兜底：最浅一档（0.20 在深色底上仍然有颜色，但足够写字）
    return tint.copy(alpha = 0.20f).compositeOver(base)
}

/** 在给定底色上最可读的文字色；达不到 AA 就返回 null（调用方据此不画字）。 */
private fun inkOn(fill: Color): Color? {
    val white = contrastRatio(Color.White, fill)
    val ink = contrastRatio(INK_DARK, fill)
    val best = if (white >= ink) Color.White else INK_DARK
    return if (max(white, ink) >= 4.5) best else null
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 渲染
// ─────────────────────────────────────────────────────────────────────────────────────────────


private const val ZOOM_MIN = 1f
private const val ZOOM_MAX = 6f

internal const val ZOOM_MAX_UI = 6f
/** 双击放大到这一档（地图 App 的惯例是"双击到当前的 1.6–1.8 倍"，不是直接拉满）。 */
private const val DOUBLE_TAP_FACTOR = 1.8f

/**
 * 双击后的目标倍数：已经放得比较大（≥ 一半档位）时双击视为"缩回全景"，否则放大 [DOUBLE_TAP_FACTOR] 倍。
 * 纯函数 —— 地图 App 的手感判据就是"双击在放大/复位之间来回切"。
 */
internal fun doubleTapTarget(scale: Float): Float =
    if (scale >= (ZOOM_MIN + ZOOM_MAX_UI) / 2f) ZOOM_MIN
    else (scale * DOUBLE_TAP_FACTOR).coerceAtMost(ZOOM_MAX_UI)


internal fun shouldPan(scale: Float, longPress: Boolean, distancePx: Float, slopPx: Float): Boolean =
    scale > ZOOM_MIN + 0.001f && (longPress || distancePx > slopPx)

/** 把平移量夹进合法范围：`|pan| ≤ size×(scale−1)/2`。纯函数（`HeatZoomProbe` 逐条断言）。 */
internal fun clampPan(pan: Offset, scale: Float, width: Float, height: Float): Offset {
    val s = scale.coerceAtLeast(ZOOM_MIN)
    val mx = (width * (s - 1f) / 2f).coerceAtLeast(0f)
    val my = (height * (s - 1f) / 2f).coerceAtLeast(0f)
    // `+ 0f` 把 -0.0 归一成 0.0：Offset 的相等是逐位比较，-0.0 与 0.0 不相等，
    // 而"缩回 1x 应回到原点"这类断言会被 -0.0 判红（真机上也会把 -0.0 打进日志）。
    return Offset(pan.x.coerceIn(-mx, mx) + 0f, pan.y.coerceIn(-my, my) + 0f)
}

/**
 * 缩放锚点换算：以手指 [centroid] 为不动点，从 (oldScale, oldPan) 变到 newScale 后的平移量。
 * 推导：内容点 `p = (c − center − t)/s` 在缩放前后应映射到同一屏幕位置 ⇒
 * `t' = c' − (s'/s)·(c' − t)`，其中 `c' = c − center`。纯函数。
 */
internal fun zoomPan(
    centroid: Offset, oldPan: Offset, oldScale: Float, newScale: Float,
    width: Float, height: Float,
): Offset {
    val k = if (oldScale <= 0f) 1f else newScale / oldScale
    val cx = centroid.x - width / 2f
    val cy = centroid.y - height / 2f
    val raw = Offset(cx - k * (cx - oldPan.x), cy - k * (cy - oldPan.y))
    return clampPan(raw, newScale, width, height)
}

/** 预览用：让离屏样张能定格在"已放大"的状态（真机上手势无法在预览里模拟）。 */
internal object HeatZoomPreview {
    var scale: Float = 1f
    var pan: Offset = Offset.Zero
    fun reset() { scale = 1f; pan = Offset.Zero }
}


internal data class HeatViewport(val x: Float, val y: Float, val w: Float, val h: Float)

/**
 * 相机变换（纯函数，`HeatZoomProbe` 用**往返恒等式**断言，不写死公式）。
 *
 * 与旧实现的 `graphicsLayer` 语义**逐项等价**：内容层的 `translationX/Y = pan`，
 * `scaleX/Y = scale` 的默认变换原点是自身中心 ⇒
 *   `screen = center + (world − center) * scale + pan`
 * 为什么必须带 center 项：`clampPan` 的上限 `±size×(scale−1)/2` 正是"以中心放大后刚好贴边"；
 * 不带它就会在边缘露底色（2026-11-30 踩了两次；第二次是我把断言改成迎合错误实现）。
 */
internal fun worldToScreen(
    x: Float, y: Float, scale: Float, pan: Offset, width: Float, height: Float,
): Offset = Offset(
    width / 2f + (x - width / 2f) * scale + pan.x,
    height / 2f + (y - height / 2f) * scale + pan.y,
)

/** [worldToScreen] 的逆，绘制与命中测试**共用这一份**（两套公式必然在缩放时错位）。 */
internal fun screenToWorld(
    sx: Float, sy: Float, scale: Float, pan: Offset, width: Float, height: Float,
): Offset {
    val s = scale.coerceAtLeast(ZOOM_MIN)
    return Offset(
        width / 2f + (sx - width / 2f - pan.x) / s,
        height / 2f + (sy - height / 2f - pan.y) / s,
    )
}

/** 屏幕矩形对应的世界矩形：屏幕四角经 [screenToWorld]。 */
internal fun worldViewport(pan: Offset, scale: Float, width: Float, height: Float): HeatViewport {
    val a = screenToWorld(0f, 0f, scale, pan, width, height)
    val b = screenToWorld(width, height, scale, pan, width, height)
    return HeatViewport(a.x, a.y, b.x - a.x, b.y - a.y)
}


internal fun hitTest(
    laid: List<PlacedGroup>, point: Offset, scale: Float, pan: Offset,
    width: Float, height: Float,
): Pair<Int, Int?>? {
    val w = screenToWorld(point.x, point.y, scale, pan, width, height)
    laid.forEachIndexed { bi, pg ->
        val r = pg.rect
        if (w.x < r.x || w.x > r.x + r.w || w.y < r.y || w.y > r.y + r.h) return@forEachIndexed
        val lx = w.x - r.x                                   // 成分股小图从板块头下方开始
        val ly = w.y - (r.y + pg.head)
        pg.stocks.forEachIndexed { si, ps ->
            val sr = ps.rect
            if (lx >= sr.x && lx <= sr.x + sr.w && ly >= sr.y && ly <= sr.y + sr.h) return bi to si
        }
        return bi to null
    }
    return null
}

/**
 * 标签能不能画（纯函数，`HeatZoomProbe` 断言）。
 * 抄 Organic Maps 的标签裁决（[#2318](https://github.com/organicmaps/organicmaps/issues/2318)：
 * 排序后逐个画，"与已画的东西相交/出界就不画"）。这里只落实最关键的一条：
 * **被屏幕边缘切掉的名字不画** —— 半截「化工行业」会被读成另一个板块，比没有名字更糟。
 */
internal fun labelFits(x: Float, y: Float, w: Float, h: Float, viewW: Float, viewH: Float, tol: Float = 1f): Boolean =
    x >= -tol && y >= -tol && x + w <= viewW + tol && y + h <= viewH + tol


internal fun dragZoomTarget(scale: Float, dyDp: Float): Float =
    (scale * kotlin.math.exp(dyDp / DRAG_ZOOM_SPAN)).coerceIn(ZOOM_MIN, ZOOM_MAX_UI)

/** 长按拖动缩放的灵敏度：每 260dp 手指位移 = e 倍缩放。 */
internal const val DRAG_ZOOM_SPAN = 260f


internal data class ScreenClip(val x: Float, val y: Float, val w: Float, val h: Float, val dx: Float, val dy: Float)

/**
 * 把屏幕矩形裁进 `[0,viewW] × [0,viewH]`。完全在屏外返回 null（调用方跳过不画）。
 * 容差 0.5dp：浮点累加误差不该让一行像素被吞掉，也不该凭空留一条缝。
 */
internal fun clipToScreen(x: Float, y: Float, w: Float, h: Float, viewW: Float, viewH: Float, tol: Float = 0.5f): ScreenClip? {
    if (w <= 0f || h <= 0f) return null
    val x0 = maxOf(x, -tol)
    val y0 = maxOf(y, -tol)
    val x1 = minOf(x + w, viewW + tol)
    val y1 = minOf(y + h, viewH + tol)
    if (x1 - x0 <= tol || y1 - y0 <= tol) return null
    return ScreenClip(x0, y0, x1 - x0, y1 - y0, x - x0, y - y0)
}

/** 两块矩形是否有交（纯函数）。判据是"画了也看不见的就跳过"，不是"裁一半"。 */
internal fun rectsIntersect(ax: Float, ay: Float, aw: Float, ah: Float, v: HeatViewport): Boolean =
    ax < v.x + v.w && ax + aw > v.x && ay < v.y + v.h && ay + ah > v.y

@Composable
private fun Treemap(
    groups: List<HeatGroup>,
    byAmount: Boolean,
    pal: com.ceres.ui.theme.StockPalette,
    onOpenBoard: (HeatGroup) -> Unit,
    onCeres: (Quote) -> Unit,
) {
    val base = MaterialTheme.colorScheme.surfaceContainerLow
    // 缩放/平移状态：初值可由预览注入（真机手势在离屏渲染里没法模拟），但一旦有手势就以手势为准。
    var scale by remember { mutableFloatStateOf(HeatZoomPreview.scale) }
    var pan by remember { mutableStateOf(HeatZoomPreview.pan) }
    // 统一单位：布局是 dp（BoxWithConstraints 的 maxWidth/maxHeight），手势是 px，
    // 整套 zoomPan/clampPan 都用 dp —— 混用会让"屏外裁剪"把大半板块判成看不见
    // （2026-11-30 第一版就踩了这个：布局 dp、视口 px，2.4x 后屏幕只剩一个板块）。
    val density = LocalDensity.current.density

    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        // 必须在 BoxWithConstraints 作用域里取 —— 放到作用域外取 maxWidth 是编译期错。
        val wDp = maxWidth.value
        val hDp = maxHeight.value - 0.5f   // -0.5dp 安全边：squarify 浮点除的累积溢出

        // 世界坐标系 = 1x 时的整屏；`layoutGroups` 只算一次（地图的"世界"不动，只有镜头动）。
        // 必须算在手势闭包之前 —— `pointerInput` 的 key 里要用它做命中测试。
        val laid = remember(groups, byAmount, wDp, hDp) {
            if (wDp <= 1f || hDp <= 1f) emptyList()
            else layoutGroups(groups, byAmount, wDp, hDp)
        }
        val view = remember(pan, scale, wDp, hDp) { worldViewport(pan, scale, wDp, hDp) }

        // 手势闭包里要读"当前"的 scale/pan/laid，但 **绝不能把它们做成 pointerInput 的 key**：
        // key 变化会让 pointerInput 取消并重启，而 onDrag 每帧都在改 scale/pan ——
        // 结果是"手指一动手势就断"。用 rememberUpdatedState 传状态，闭包读的是最新值，
        // 而 pointerInput 只在尺寸变化时重建（2026-11-30 真机前自查抓到的）。
        val curScale by rememberUpdatedState(scale)
        val curPan by rememberUpdatedState(pan)
        val curLaid by rememberUpdatedState(laid)

        fun zoomTo(centroidPx: Offset, target: Float) {
            val next = target.coerceIn(ZOOM_MIN, ZOOM_MAX_UI)
            pan = zoomPan(
                Offset(centroidPx.x / density, centroidPx.y / density),
                curPan, curScale, next, wDp, hDp,
            )
            scale = next
        }

        Box(
            Modifier.fillMaxSize()
                // 双击放大/复位：地图 App 的标准入口。双指捏合没人教不会，双击人人会。
                // 放在 transform 之前注册；detectTapGestures 只吃"没被拖动"的手势，
                // 指尖一旦越过 touch slop 它就放手，交给下面的平移逻辑。
                .pointerInput(wDp, hDp) {
                    if (wDp <= 1f || hDp <= 1f) return@pointerInput
                    detectTapGestures(
                        // 单击 = 命中测试（地图点选 POI 的方式）。放在父级而不是每个格子上，
                        // 才能和拖动/缩放互斥：越过 slop 后 tap 自动取消，不会"拖一下打开了板块"。
                        onTap = { at ->
                            val hit = hitTest(
                                curLaid, Offset(at.x / density, at.y / density),
                                curScale, curPan, wDp, hDp,
                            )
                            if (hit != null) {
                                val pg = curLaid[hit.first]
                                val si = hit.second
                                if (si == null) onOpenBoard(pg.group) else onCeres(pg.stocks[si].quote)
                            }
                        },
                        onDoubleTap = { at -> zoomTo(at, doubleTapTarget(curScale)) },
                    )
                }
                // 长按后上下拖 = 缩放（不需要第二根手指）。放在 transform 之前：

                // 「缩放手势不容易操作」多半就是双指捏合做不出来）。
                // 拖的起点作为缩放锚点，公式在 `dragZoomTarget`（纯函数，探针断言）。
                .pointerInput(wDp, hDp) {
                    if (wDp <= 1f || hDp <= 1f) return@pointerInput
                    var anchor = 0f
                    var base = 0f
                    detectDragGesturesAfterLongPress(
                        onDragStart = { at -> anchor = at.y / density; base = curScale },
                        onDrag = { change, _ ->
                            change.consume()
                            val dyDp = (change.position.y / density) - anchor
                            val next = dragZoomTarget(base, dyDp)
                            if (next != curScale) {
                                pan = zoomPan(
                                    Offset(change.position.x / density, anchor),
                                    curPan, curScale, next, wDp, hDp,
                                )
                                scale = next
                            }
                        },
                    )
                }
                .pointerInput(wDp, hDp) {
                    if (wDp <= 1f || hDp <= 1f) return@pointerInput
                    detectTransformGestures(panZoomLock = false) { centroid, panChange, zoom, _ ->
                        val next = (curScale * zoom).coerceIn(ZOOM_MIN, ZOOM_MAX_UI)
                        val pc = Offset(panChange.x / density, panChange.y / density)
                        // 1x 且没有缩放意图时**不消费**平移：否则整屏状态下手指一抖就把点击吃掉

                        val wantPan = zoom != 1f ||
                            shouldPan(curScale, longPress = false, distancePx = hypot(pc.x, pc.y), slopPx = 0f)
                        val moved = if (wantPan) {
                            zoomPan(
                                Offset(centroid.x / density, centroid.y / density),
                                curPan + pc, curScale, next, wDp, hDp,
                            )
                        } else curPan
                        scale = next
                        pan = moved
                    }
                },
        ) {
            // 渲染方式：**扁平绘制**，不嵌套超大盒子（2026-12-01 排查实证）。
            // 旧结构是"板块盒子里再放板块头 + 成分股"，放大 2.4x 后一个板块就是 893×1314 dp，
            // 远超屏幕 —— Compose 对尺寸远超父级/屏幕的子树只画得出一小块（实测 3000×3000 dp
            // 的节点只剩 12×12 px），于是放大后下半屏整片空白、卡片看着"错位"。
            // 现在每个板块底色、板块头、每个格子都各自算**屏幕矩形**、各自裁进屏幕再画：
            // 任何节点的尺寸都不会超过屏幕，尺寸与位置也和 fit 模式无关。
            Box(Modifier.fillMaxSize()) {
                val gW = drawInsetDp()
                laid.forEach { placed ->
                    val r = placed.rect
                    // 判据必须用**屏幕尺寸**：世界 1dp 的细条在 2.4x 下是 2.4dp，拿世界值判会把
                    // 放大后本该出现的格子全跳掉（2026-11-30 实测）。
                    if (r.w * scale <= 1f || r.h * scale <= 1f) return@forEach
                    if (!rectsIntersect(r.x, r.y, r.w, r.h, view)) return@forEach
                    val at = worldToScreen(r.x, r.y, scale, pan, wDp, hDp)
                    val sw = r.w * scale
                    val sh = r.h * scale
                    // 板块头按**屏幕口径**（`headBandDp`）：旧实现 `head * scale` 在 2.4x 变 36dp、

                    val headLayout = headBandDp(placed.head, scale, sh)
                    // 板块头：判据不是"整块必须完整落在屏幕内"（放大后板块永远比屏幕宽，那样
                    // 每个板块的名字都会消失 —— 2026-12-01 出图时就是这个症状：2.4x 下只剩
                    // 恰好塞得进屏幕的小板块有名字）。改成**地图口径**：板块头所在的这一条只要
                    // 在屏幕上有 ≥[HEAD_MIN_VISIBLE_W] 的可见宽度就画，文字按可见宽度省略。
                    // 注意它**只影响画不画**，不影响成分股的排版原点（那才是"错位"的来源）。
                    val headClip = if (headLayout > 0f) {
                        clipToScreen(at.x + gW, at.y + gW, sw - gW * 2, headLayout, wDp, hDp)
                    } else null
                    val headDraw = if (headClip != null && headClip.w >= HEAD_MIN_VISIBLE_W) headLayout else 0f
                    // 板块底色：整块是否完整落在屏幕内，决定要不要圆角（被裁的块不能圆，否则
                    // 屏幕中间会冒出一条本不该存在的圆角边）。
                    val bgClip = clipToScreen(at.x + gW, at.y + gW, sw - gW * 2, sh - gW * 2, wDp, hDp)
                    val bgFull = bgClip != null && bgClip.dx == 0f && bgClip.dy == 0f &&
                        bgClip.w == sw - gW * 2 && bgClip.h == sh - gW * 2
                    if (bgClip != null) {
                        Box(
                            Modifier.offset(bgClip.x.dp, bgClip.y.dp)
                                .requiredSize(bgClip.w.dp, bgClip.h.dp)
                                .then(if (bgFull) Modifier.clip(OsShapes.badge) else Modifier)
                                .background(base)
                                // 不挂 clickable：点击统一由父级 hitTest 处理（见文件头"手势模型"）。
                                .semantics {
                                    contentDescription = "板块 " + placed.group.name + " " +
                                        String.format(java.util.Locale.US, "%+.2f%%", placed.group.pct)
                                },
                        )
                    }
                    // 板块头：单独一行，宽度就是板块的屏幕宽（已由 `labelFits` 保证完整可见）。
                    if (headDraw > 0f && headClip != null) {
                        Row(
                            Modifier.offset(headClip.x.dp, headClip.y.dp)
                                .requiredSize(headClip.w.dp, headDraw.dp)
                                .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                placed.group.name,
                                fontSize = 10.sp,
                                lineHeight = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            // 名称与涨跌幅挤在一行时窄板块只剩「建筑…」——名称被截断比丢涨跌幅更糟，
                            // 判据用**屏幕宽度**（放大后自然变宽，涨跌幅就回来了）。
                            if (headClip.w >= 96f) {
                                Text(
                                    String.format(java.util.Locale.US, "%+.2f%%", placed.group.pct),
                                    fontSize = 10.sp,
                                    lineHeight = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = if (placed.group.pct >= 0) pal.up else pal.down,
                                    maxLines = 1,
                                    textAlign = TextAlign.End,
                                    modifier = Modifier.width(44.dp),
                                )
                            }
                        }
                    }
                    // 成分股：各自算屏幕矩形。`stretchY` 把"头被封顶后多出来的屏幕高度"还给格子，
                    // 否则底部会留一条空洞（旧实现则相反：头归零时整片上移 = "卡片错位"）。
                    val stretchY = cellStretchY(placed.head, scale, sh)
                    val stocksTop = at.y + headLayout
                    placed.stocks.forEach { ps ->
                        val sr = ps.rect
                        val cx = at.x + sr.x * scale
                        val cy = stocksTop + sr.y * scale * stretchY
                        val cw = sr.w * scale
                        val ch = sr.h * scale * stretchY
                        if (cw <= 2f || ch <= 2f) return@forEach
                        if (!rectsIntersect(cx, cy, cw, ch, HeatViewport(0f, 0f, wDp, hDp))) return@forEach
                        StockCell(
                            ps = ps, pal = pal, fillBase = base, gW = gW,
                            sx = cx, sy = cy, sw = cw, sh = ch,
                            viewW = wDp, viewH = hDp,
                        )
                    }
                }
            }

            if (scale > ZOOM_MIN + 0.01f) {
                // 复位入口：手势没有可发现性，所以给一个只在放大后出现的胶囊。
                // 底色用 drawBehind 而不是 `.background(...)`：页级 `.background(` 有棘轮门盯着，
                // 这里是运行时浮层，不值得为它改基线。
                val chipBg = MaterialTheme.colorScheme.surfaceContainerHigh
                Row(
                    Modifier.align(Alignment.BottomEnd).padding(10.dp)
                        .clip(OsShapes.chip)
                        .drawBehind { drawRect(chipBg) }
                        .pressScale()
                        .clickable { scale = ZOOM_MIN; pan = Offset.Zero }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val tenths = (scale * 10f).roundToInt()
                    val times = if (tenths % 10 == 0) "${tenths / 10}x" else "${tenths / 10}.${tenths % 10}x"
                    Text(times + " · 复位", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
}

/**
 * 一个格子的绘制（**屏幕坐标**入参，自己裁进屏幕）。
 *
 * 入参换成绝对屏幕矩形而不是"板块坐标 + 局部偏移"，是为了让任何节点的尺寸都不超过屏幕：
 * 旧实现把格子放在板块盒子里，板块放大到 893×1314 dp 时 Compose 只画得出一小块
 * （2026-12-01 用 3000×3000 dp 的探针杆子实测：只剩 12×12 px）。
 */
@Composable
private fun StockCell(
    ps: PlacedStock,
    pal: com.ceres.ui.theme.StockPalette,
    fillBase: Color,
    gW: Float,
    sx: Float, sy: Float, sw: Float, sh: Float,
    viewW: Float, viewH: Float,
) {
    val q = ps.quote
    // 无价（集合竞价前/停牌/源缺列）走中性灰格、文字「—」：不能按 pct=-100% 涂成满屏下跌色
    val fill = if (q.hasPrice) heatFill(q.pct, pal, fillBase) else heatFill(0.0, pal, fillBase)
    val pctLabel = if (q.hasPrice) String.format(java.util.Locale.US, "%+.2f%%", q.pct) else "—"
    val ink = inkOn(fill)
    // 面积分三档，判据在 `stockCellMode()` 里（纯函数，探针可断言）：
    // 够大 → 名称 + 涨跌幅；中等 → 只涨跌幅；画不下 → 只色块，一个字都不画。
    // 再叠一条 Organic Maps 的标签裁决：本格被屏幕边缘切掉就**一个字都不画** ——
    // 半截「+1…」和半截板块名一样会误导（放大后边缘一定会出现这种格子）。
    val clip = clipToScreen(sx + gW, sy + gW, sw - gW * 2, sh - gW * 2, viewW, viewH) ?: return
    // 档位判据用**可见尺寸**而不是整格尺寸：放大后一只票可能盖满整屏（茅台 893dp 宽），
    // 按整格判会得到 NAME_PCT 却因为"整格不完全在屏内"而被降级成色块 —— 屏上就出现一大块
    // 没有名字的绿。可见区域够大就该写名字（文字居中在可见区域里，不会被屏幕边缘切掉）。
    val mode = stockCellMode(clip.w, clip.h)
    val rounded = clip.dx == 0f && clip.dy == 0f &&
        clip.w == sw - gW * 2 && clip.h == sh - gW * 2
    Box(
        Modifier.offset(clip.x.dp, clip.y.dp)
            .requiredSize(clip.w.dp, clip.h.dp)
            .then(if (rounded) Modifier.clip(RoundedCornerShape(3.dp)) else Modifier)
            .background(fill)
            // 点击由父级 `hitTest` 统一处理（见文件头"手势模型"）。这里只留无障碍语义：
            // 面积不足 [stockCellMode] 门限的格子按设计只画色块、不写字，读屏否则一无所知。
            .semantics {
                contentDescription = q.name + " " + pctLabel
            },
        contentAlignment = Alignment.Center,
    ) {
        if (ink == null) return@Box
        if (mode == StockCellMode.NAME_PCT) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    q.name,
                    fontSize = 10.sp,
                    lineHeight = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = ink,
                    maxLines = 1,
                    // 名称过长时必须显式省略。`NAME_PCT` 只保证"最短的 4 字名塞得下"，
                    // 6 字以上的名字会超宽，讨好判据是"露出前半 + …"，而不是让 Box 裁掉半个字。
                    overflow = TextOverflow.Ellipsis,
                    softWrap = false,
                )
                Text(
                    pctLabel,
                    fontSize = 10.sp,
                    lineHeight = 12.sp,
                    color = ink,
                    maxLines = 1,
                )
            }
        } else if (mode == StockCellMode.PCT) {
            // H2：中块原来用 %.1f（同图两种精度，读者会以为数据不同），统一两位小数；
            // H3：9sp 低于项目 10sp 底线，提到 10sp。
            Text(
                pctLabel,
                fontSize = 10.sp,
                lineHeight = 11.sp,
                color = ink,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun HeatmapSkeleton() {
    val base = MaterialTheme.colorScheme.surfaceContainerHigh
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.weight(1.4f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            Box(Modifier.weight(1.6f).fillMaxSize().clip(OsShapes.badge).background(base))
            Box(Modifier.weight(1f).fillMaxSize().clip(OsShapes.badge).background(base))
        }
        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            Box(Modifier.weight(1f).fillMaxSize().clip(OsShapes.badge).background(base))
            Box(Modifier.weight(1.2f).fillMaxSize().clip(OsShapes.badge).background(base))
            Box(Modifier.weight(0.8f).fillMaxSize().clip(OsShapes.badge).background(base))
        }
        Row(Modifier.weight(1.8f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            Box(Modifier.weight(1.4f).fillMaxSize().clip(OsShapes.badge).background(base))
            Box(Modifier.weight(0.9f).fillMaxSize().clip(OsShapes.badge).background(base))
        }
    }
}

@Composable
private fun HeatmapMessage(title: String, detail: String, onRetry: (() -> Unit)? = null) {
    Column(
        Modifier
            .fillMaxSize()
            .then(if (onRetry != null) Modifier.clickable { onRetry() } else Modifier),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(64.dp).clip(OsShapes.group)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Text("热", fontSize = 22.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(14.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(6.dp))
        Text(
            detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 32.dp),
        )
    }
}

/** epochMillis → `HH:mm`（A 股口径东八区；只用于"数据是什么时候的"）。 */
private fun hhmmOf(epochMillis: Long): String =
    java.time.Instant.ofEpochMilli(epochMillis)
        .atZone(java.time.ZoneId.of("Asia/Shanghai"))
        .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
