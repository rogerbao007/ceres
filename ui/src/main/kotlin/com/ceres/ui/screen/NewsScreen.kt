package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.rememberLazyListState
import com.ceres.ui.component.EdgeFade
import com.ceres.ui.component.EdgeSide
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.NewsItem
import com.ceres.data.news.NewsArticle
import com.ceres.ui.component.SectionHeader
import com.ceres.ui.component.WebContent
import com.ceres.ui.theme.AppTheme
import com.ceres.ui.theme.Motion
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.fadeSlideIn
import com.ceres.ui.theme.pressScale
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsMetrics


@Composable
fun NewsScreen(
    url: String,
    title: String,
    source: String,
    timeText: String,
    stockName: String? = null,
    related: List<NewsItem> = emptyList(),
    /** 已拿到的结构化正文（预取命中时 0ms 命中，直接贴上来，不出现任何加载态）。 */
    article: NewsArticle? = null,
    /** 取正文的入口。为 null（桌面预览 / 没接线）时退回 [WebContent] 或空态。 */
    // 用项目自己的 Result（com.ceres.data.Result）而不是 kotlin.Result —— 全仓唯一的结果类型，
    // 数据层 article() 返回的就是它；混用两套 Result 会在调用点触发类型不匹配（踩过）。
    loadArticle: (suspend (String) -> com.ceres.data.Result<NewsArticle>)? = null,
    onBack: () -> Unit = {},

    onOpenExternal: ((String) -> Unit)? = null,
    onOpenRelated: (NewsItem) -> Unit = {},
) {
    val pal = Pal.current
    // 明文链接升级（1.9.3）：资讯源给的一堆是 http://，Android 9+ 会拦成
    // net::ERR_CLEARTEXT_NOT_PERMITTED —— 抓正文与 WebView 都会撞墙。
    // 全 App 只有这一处做归一，其它地方引用的 url 都是已升级的。
    val safeUrl = remember(url) { com.ceres.data.news.NewsUrls.preferHttps(url) }
    var loaded by remember(safeUrl) { mutableStateOf<NewsArticle?>(null) }
    val loadedTitle = loaded
    // 顶栏标题以「正文页 <title>」为准（列表给的是简称，可能完全不同），取不到才回落列表标题。
    val headTitle = (article ?: loadedTitle)?.title?.takeIf { it.isNotBlank() } ?: title
    // 顶栏的媒体名/时刻必须与正文同一份元数据（2026-12-18 qshot-c C5）：原来顶栏用路由参数
    // （列表卡片的 source/time），正文用 article.source/time，同一篇会印出两个媒体名、两个时刻。
    val headSource = (article ?: loadedTitle)?.source?.takeIf { it.isNotBlank() } ?: source
    val headTime = newsTimeLabel((article ?: loadedTitle)?.time?.takeIf { it.isNotBlank() } ?: timeText)
    // 正文取数。暖命中是纯内存返回（实测 0ms），所以「先骨架后替换」这种闪一帧的写法不要；
    // 只有冷 miss（196ms）才走骨架，且骨架延迟 120ms 出现，避免快速返回时闪一下。
    var error by remember(safeUrl) { mutableStateOf<String?>(null) }
    var loading by remember(safeUrl) { mutableStateOf(false) }
    var showRaw by remember(url) { mutableStateOf(false) }
    var retry by remember(safeUrl) { mutableIntStateOf(0) }
    LaunchedEffect(safeUrl, retry, loadArticle) {
        if (article != null || loadArticle == null || safeUrl.isBlank()) return@LaunchedEffect
        loading = true
        error = null
        val r = runCatching { loadArticle(safeUrl) }.getOrNull()
        loading = false
        when (r) {
            is com.ceres.data.Result.Ok -> loaded = r.value
            is com.ceres.data.Result.Err -> error = r.message.ifBlank { "正文取不到" }
            null -> error = "正文取不到"
        }
    }
    Column(
        Modifier
            .widthIn(max = OsMetrics.contentMaxWidth)
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding(),
    ) {
        // ── 顶栏：MD3 玻璃条（1.5.0）──────────────────────────────────────────
        // 用「半透明 surfaceContainerHigh + 1dp hairline」，不用 blur：
        // 我们全程无 blur（Skia 软件光栅下 blur 会掉帧，而且玻璃条在滚动时如果真模糊，
        // 每帧都要重采样整个可视区）。0.92 的好处是正文从下面滑过时仍有一点点透感，
        // 但文字对比度稳在 AA 以上 —— 先 compositeOver 背景色再画，避免半透明叠色发灰。
        val barBg = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f)
            .compositeOver(MaterialTheme.colorScheme.background)
        val hairline = MaterialTheme.colorScheme.outlineVariant   // drawBehind 不是 @Composable，颜色必须闭包外取
        Column(
            Modifier
                .fillMaxWidth()
                .background(barBg)
                .drawBehind {
                    // 只画一条底边：整圈描边在玻璃条上会显得"厚"
                    val y = size.height - 0.5.dp.toPx()
                    drawLine(
                        color = hairline,
                        start = Offset(0f, y),
                        end = Offset(size.width, y),
                        strokeWidth = 1.dp.toPx(),
                    )
                },
        ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回",
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    headTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        headSource,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                    Text(
                        " · $headTime",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                    if (!stockName.isNullOrBlank()) {
                        Spacer(Modifier.width(8.dp))
                        // 不用 component/Tag：它的 `.clip().background(color)` 在 Skia 软件光栅下
                        // 把 14% alpha 画成了实色（截图验证），这里显式给 shape 并由调用方定 alpha。
                        // 显式合成成不透明色：`.background(color.copy(alpha))` 在 skiko 软件光栅
                        // 下会把 14% 画成实色（截图实测 170,198,255），compositeOver 两边一致。
                        val pillBg = pal.accent.copy(alpha = 0.14f)
                            .compositeOver(MaterialTheme.colorScheme.surface)
                        Box(
                            Modifier
                                .background(pillBg, OsShapes.badge)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                stockName.orEmpty(),
                                style = MaterialTheme.typography.labelSmall,
                                color = pal.accent,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            // 兜底出口：WebView 偶发被拦（登录墙/CSP）时还有路可走。
            // onOpenExternal 为 null（宿主没接线）时整枚按钮不出现 —— 不给假按钮。
            if (onOpenExternal != null && safeUrl.isNotBlank()) {
                IconButton(onClick = { onOpenExternal(safeUrl) }) {
                    Icon(
                        Icons.Outlined.OpenInNew,
                        contentDescription = "在浏览器打开",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        }

        // ── 正文：优先 Compose 原生重绘 ──────────────────────────────────────────

        // 正文已经是结构化段落（data/news/NewsArticle），所以这里自己排版：
        //   · 16sp / 行高 28sp（1.75 倍，和阅读模式同一套比例）、两端对齐、段距 14dp；
        //   · 图片不自己下载（无图片库，且防盗链要 Referer），给一条「原文含 N 张图」的入口；

        val body = article ?: loaded
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                showRaw -> WebContent(url = safeUrl, modifier = Modifier.fillMaxSize(), onClose = onBack)
                body != null -> ArticleBody(
                    article = body,
                    fallbackTitle = title,
                    fallbackSource = source,
                    fallbackTime = timeText,
                    url = safeUrl,
                    onOpenRaw = { showRaw = true },
                    onOpenExternal = onOpenExternal,
                    originName = stockName?.takeIf { it.isNotBlank() },
                    onBackToOrigin = onBack,
                )
                else -> ArticleFallback(
                    loading = loading,
                    error = error,
                    hasUrl = safeUrl.isNotBlank(),
                    url = safeUrl,
                    onRetry = { retry++ },
                    onOpenRaw = { showRaw = true },
                    onOpenExternal = onOpenExternal,
                )
            }
        }

        // ── 相关资讯 ────────────────────────────────────────────────────────────
        if (related.isNotEmpty()) {
            HorizontalDivider(thickness = 0.6.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .navigationBarsPadding(),
            ) {
                Row(Modifier.padding(horizontal = 12.dp)) {
                    SectionHeader("相关资讯", Modifier.weight(1f))
                }
                // A-011：右缘半张卡本来是"还能往右滑"的信号，但没有渐隐时读作"被裁坏的残卡"。
                // 这里叠一层右端渐隐，**只在确实还有卡在外面**时出现（`canScrollForward`）。
                val rState = rememberLazyListState()
                // 定高 92dp（1.2 修）：`EdgeFade` 内部是 `Box(...fillMaxHeight())`，塞进一个**没有高度**的
                // Box 时，`fillMaxHeight()` 取到的是外层 Column 的剩余整屏高度 —— 这一栏就被撑成近整屏，

                // 「相关资讯栏没有滑完，正文就不显示」）。给父 Box 一个确定高度，遮罩就只能铺这 92dp。
                // 回归：`NewsLayoutProbe`（tools/smoke，四臂 A0/A1/A2/A3）。
                Box(Modifier.fillMaxWidth().height(92.dp)) {
                    LazyRow(
                        // 高度由父 Box 定（92dp）：LazyRow 的自然高度在 Column 里会让正文占用发胖，
                        // 出现"相关资讯被屏幕底边切断"。定高后正文 weight 才能吃准剩余空间。
                        modifier = Modifier.fillMaxSize(),
                        state = rState,
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        itemsIndexed(related, key = { _, n -> n.id }) { i, n ->
                            RelatedNewsCard(
                                item = n,
                                // 入场 stagger：只看得到前 3 张（屏幕宽），后面的 index 延迟被封顶
                                modifier = Modifier.fadeSlideIn(i),
                                onClick = { onOpenRelated(n) },
                            )
                        }
                    }
                    if (rState.canScrollForward) {
                        EdgeFade(EdgeSide.End, Modifier.align(Alignment.CenterEnd))
                    }
                }
            }
        }
    }
}

/**
 * 正文（完全重绘版）。排版数字全部来自设计系统：16sp / 28sp 行高（1.75 倍，与阅读模式同一比例）、
 * 两端对齐、段距 14dp、标题 22sp/30sp Bold、元信息 12sp。
 *
 * 没有图片加载器（项目零图片依赖，且东财图防盗链要 Referer），所以图片不进正文流，
 * 只在末尾给一条「原文含 N 张图」的可点行 —— 比塞一堆空框诚实。
 */
@Composable
private fun ArticleBody(
    article: NewsArticle,
    fallbackTitle: String,
    fallbackSource: String,
    fallbackTime: String,
    url: String,
    onOpenRaw: () -> Unit,
    onOpenExternal: ((String) -> Unit)? = null,
    /** 从个股页进来时带上股票名：正文尾部给一个明确的「返回 xxx」，不用猜返回键回哪。 */
    originName: String? = null,
    onBackToOrigin: (() -> Unit)? = null,
) {
    val title = article.title.ifBlank { fallbackTitle }
    val source = article.source.ifBlank { fallbackSource }
    // A-011：正文时刻与列表同一格式（原来正文印 `2026年11月21日 10:42`、相关卡印 `11-21 15:02`）
    val time = newsTimeLabel(article.time.ifBlank { fallbackTime })
    val bodyStyle = MaterialTheme.typography.bodyLarge.copy(
        fontSize = 16.sp,
        lineHeight = 28.sp,
        letterSpacing = 0.1.sp,
    )
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 24.dp),
    ) {
        item {
            Text(
                title,
                style = MaterialTheme.typography.headlineSmall.copy(lineHeight = 30.sp),
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    buildString {
                        if (source.isNotBlank()) append(source)
                        if (source.isNotBlank() && time.isNotBlank()) append(" · ")
                        if (time.isNotBlank()) append(time)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    "${article.length} 字",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(12.dp))
            HorizontalDivider(
                thickness = 0.6.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
            )
            Spacer(Modifier.height(14.dp))
        }
        itemsIndexed(article.paragraphs) { _, para ->
            Text(
                para,
                style = bodyStyle,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Justify,
                modifier = Modifier.padding(bottom = 14.dp),
            )
        }
        if (article.images.isNotEmpty()) {
            item {
                val n = article.images.size
                val caps = article.images.mapNotNull { it.caption.takeIf { c -> c.isNotBlank() } }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.6f),
                            OsShapes.small,
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Text(
                        "原文含 $n 张图片",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                    )
                    if (caps.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            caps.take(2).joinToString("；"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        item {
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "内容为发布方原文，本页为客户端重排版",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(8.dp))
            // 入口类型决定末排按钮：从个股页进来的第一动作是"回股票看看"，
            // 而不是"再打开一次原文"。单独一行——三个按钮挤一行在 360dp 窄屏会溢出
            // （实测「返回 贵州茅台」+「查看原文（含图）」+「在浏览器打开」≈364dp）。
            if (originName != null && onBackToOrigin != null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ArticleAction("← 返回 $originName", onClick = onBackToOrigin)
                }
                Spacer(Modifier.height(8.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ArticleAction("查看原文（含图）", onClick = onOpenRaw)
                // 只有宿主接了线才给这个入口（见 NewsScreen 里 onOpenExternal 的注释）
                onOpenExternal?.let { open ->
                    ArticleAction("在浏览器打开", onClick = { open(url) })
                }
            }
        }
    }
}


@Composable
private fun ArticleAction(text: String, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    Box(
        Modifier
            .height(40.dp)
            .pressScale(src)
            .clickable(interactionSource = src, indication = null) { onClick() }
            .background(
                MaterialTheme.colorScheme.surfaceContainerHigh,
                OsShapes.control,
            )
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * 拿不到结构化正文时的兜底：加载态（限速 120ms 后才出现，避免闪）、
 * 失败态（给明确原因 + 重试 + 查看原文），以及"没有链接"的空态。
 */
@Composable
private fun ArticleFallback(
    loading: Boolean,
    error: String?,
    hasUrl: Boolean,
    url: String,
    onRetry: () -> Unit,
    onOpenRaw: () -> Unit,
    onOpenExternal: ((String) -> Unit)? = null,
) {
    var showSkeleton by remember { mutableStateOf(false) }
    LaunchedEffect(loading) {
        if (loading) {
            kotlinx.coroutines.delay(120)
            showSkeleton = true
        } else {
            showSkeleton = false
        }
    }
    Column(
        Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        when {
            loading && showSkeleton -> ArticleSkeleton()
            loading -> Unit
            !hasUrl -> {
                Text(
                    "这条资讯没有原文链接",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "资讯源只提供了摘要，正文请以发布方为准。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            else -> {
                Text(
                    "正文没有取到",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    error ?: "可能是发布方的页面需要登录或由脚本渲染。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ArticleAction("重试", onClick = onRetry)
                    ArticleAction("查看原文", onClick = onOpenRaw)
                    // 之前这里传的是空串 —— 即使接了线也打不开任何东西。用真实链接。
                    onOpenExternal?.let { open ->
                        ArticleAction("在浏览器打开", onClick = { open(url) })
                    }
                }
            }
        }
    }
}

/** 正文骨架：整段灰条，无 shimmer（软件光栅下 shimmer 是纯亏）。 */
@Composable
private fun ArticleSkeleton() {
    val c = MaterialTheme.colorScheme.surfaceContainerHigh
    Column(Modifier.fillMaxWidth()) {
        ArticleSkBar(c, 0.9f, 30.dp)
        ArticleSkBar(c, 0.55f, 14.dp)
        Spacer(Modifier.height(16.dp))
        listOf(1f, 0.96f, 0.88f, 1f, 0.62f).forEach { f ->
            ArticleSkBar(c, f, 16.dp)
            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun ArticleSkBar(color: androidx.compose.ui.graphics.Color, fraction: Float, h: androidx.compose.ui.unit.Dp) {
    Box(
        Modifier
            .fillMaxWidth(fraction)
            .height(h)
            .background(color, OsShapes.badge),
    )
}

/**
 * A-011：资讯时刻的**唯一显示格式**（`11-21 15:02`）。
 *
 * 同一屏原来有两种：列表/相关卡是 `11-21 15:02`，正文却把源网页原样写进正文——
 * 东财给的是 `2026年11月21日 10:42`，于是"同一篇文章两个时刻、两种格式"。
 * 源写法千奇百怪（`2026-11-21 10:42`、`2026年11月21日 10:42`、只有 `10:42`），
 * 这里只归一能识别的三种；认不出来的原样返回（宁可保留原文，不猜）。
 */
internal fun newsTimeLabel(raw: String): String {
    fun p2(n: Int): String = if (n < 10) "0$n" else "$n"
    val t = raw.trim()
    if (t.isEmpty()) return ""
    Regex("""(\d{4})\s*年\s*(\d{1,2})\s*月\s*(\d{1,2})\s*日\s*(\d{1,2}):(\d{2})""")
        .find(t)?.let { m ->
            val (_, mo, d, h, mi) = m.destructured
            return p2(mo.toInt()) + "-" + p2(d.toInt()) + " " + p2(h.toInt()) + ":" + mi
        }
    Regex("""(\d{4})-(\d{2})-(\d{2})\s+(\d{1,2}):(\d{2})""")
        .find(t)?.let { m ->
            val (_, mo, d, h, mi) = m.destructured
            return mo + "-" + d + " " + p2(h.toInt()) + ":" + mi
        }
    return t
}


/**
 * 相关资讯小卡。220dp 宽刚好露出第三张的一角（横向列表的"还有更多"暗示），
 * 按压走 [pressScale]：缩放发生在 graphicsLayer，60 张卡也不会触发一次重组。
 */
@Composable
private fun RelatedNewsCard(item: NewsItem, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    Column(
        modifier
            .width(220.dp)
            .fillMaxHeight()
            .pressScale(src)
            .clickable(interactionSource = src, indication = null) { onClick() }
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, OsShapes.small)
            // 浅色下 surfaceContainerHigh(#E9EBEF) 和 surfaceContainerLow(#FFFFFF) 只差 8/255，
            // 加一条 hairline 才看得出卡片边界（深色可省，但两端一致更好维护）
            .border(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                OsShapes.small,
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            item.title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            lineHeight = MaterialTheme.typography.titleSmall.fontSize * 1.35f,
        )
        Spacer(Modifier.weight(1f, fill = false))
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 来源留空时不印（东财个股资讯不回媒体名，见 `EastmoneyEndpoints.stockNews`）：
            // 以前印「东方财富」等于给 20 行贴同一个假来源，还会多带一个「· 」前缀。
            if (item.source.isNotBlank()) {
                Text(
                    item.source,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            // A-011：与正文同一格式（`newsTimeLabel`）
            Text(
                if (item.source.isBlank()) newsTimeLabel(item.time) else " · " + newsTimeLabel(item.time),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 截图入口（只给 preview 用；真实路由由 App.kt 的 Route 决定，见汇报里的接线说明）
// ─────────────────────────────────────────────────────────────────────────────────────────────

/**
 * 桌面预览分发：`shot.sh news` / `light-news` / `nourl-news`（无原文链接的空态）。
 * 示例数据写在这里而不是 data 层，避免测试数据混进真实仓库。
 */
@Composable
fun NewsScreenDemo(name: String) {
    val light = name.startsWith("light")
    // 空态：链接缺失 / 相关资讯为空，验证两种兜底文案与"没有相关资讯"时不塌陷
    val bare = name.startsWith("nourl")
    // `short-news`：正文只留一段，让尾排动作（返回 xxx / 查看原文 / 在浏览器打开）
    // 落在首屏里 —— 否则尾排永远在折叠线以下，出图核校不到。
    val short = name.contains("short")
    val url = if (bare) "" else "https://finance.eastmoney.com/a/202511213000000000.html"
    val related = listOf(
        NewsItem(
            id = "demo-1",
            title = "北向资金今日净买入 38.7 亿元，食品饮料板块获加仓",
            summary = "",
            source = "东方财富",
            time = "11-21 15:02",
            url = url,
        ),
        NewsItem(
            id = "demo-2",
            title = "两市成交额连续第三日突破 1.4 万亿",
            summary = "",
            source = "证券时报",
            time = "11-21 14:47",
            url = url,
        ),
        NewsItem(
            id = "demo-3",
            title = "机构：半导体设备招标回暖，Q4 订单能见度提升",
            summary = "",
            source = "财联社",
            time = "11-21 13:20",
            url = url,
        ),
    )

    // 只是为了在无网络、无 repo 的桌面预览里验证"完全重绘"的排版，不进 data 层。
    val demoArticle = if (bare) null else NewsArticle(
        title = "人民日报：唱空中国经济者终会落空",
        source = "人民日报",
        time = "2026年11月21日 10:42",
        paragraphs = listOf(
        "嘴上唱空中国经济的美西方人士，心里究竟打的什么算盘？",
        "今年以来，一些境外媒体和机构围绕中国经济频频发难。一会儿渲染所谓“通缩陷阱”，断言中国经济增长难以为继；一会儿炒作“中国冲击2.0”，声称中国制造威胁全球产业。说辞换了一茬又一茬，唯有悲观的结论像是提前写好了一般。",
        "这些论调背后，算的是他们自己的利益账和政治账：借“中国崩溃”动摇信心，拿“中国威胁”设限围堵。",
        "可惜，中国经济的发展，从来不由这些唱空者说了算。",
        "2001年，有美西方人士提出“中国崩溃论”，预言加入世贸组织等因素将导致中国在2011年“崩溃”。结果到了2011年，预言不出意料地落空了。",
        "2016年，境外一些人士判断中国经济硬着陆“几乎不可避免”；2023年，《华尔街日报》宣称“中国40年的繁荣结束了”。到了今年，所谓“通缩陷阱”“中国冲击2.0”“中国经济危机外溢”等说法，你方唱罢我登场。",
        "几十年来，境外唱空中国经济的杂音不断，却一次次被现实打脸。",
        "今年以来的所谓唱空论调，大体有以下几类。",
        "一种是以偏概全，把阶段性困难推演为整体性危机。今年10月，美国《华盛顿邮报》抓住短期 房地产 价格波动、消费信心不足等部分指标，片面宣称中国经济前景黯淡。这一论调忽略了经济运行作为一个整体的复杂性，结论经不起推敲。",
        ).let { ps -> if (short) ps.take(2) else ps },
        images = listOf(com.ceres.data.news.ArticleImage("https://np-newspic.dfcfw.com/demo.jpg")),
        canonicalUrl = url,
    )
    AppTheme(darkTheme = !light, upIsRed = true) {
        NewsScreen(
            url = url,
            title = "央行开展 4500 亿元 MLF 操作，中标利率维持 2.00% 不变",
            source = "财联社",
            timeText = "11-21 09:31",
            stockName = "贵州茅台",
            related = if (bare) emptyList() else related,
            article = demoArticle,
        )
    }
}
