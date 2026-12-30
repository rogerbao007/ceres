package com.ceres.ui.perf

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics


object NumText {
    /** 命中/未命中计数，给探针读（生产里只多两次 AtomicLong 自增）。 */
    private val hits = java.util.concurrent.atomic.AtomicLong()
    private val misses = java.util.concurrent.atomic.AtomicLong()

    fun hits(): Long = hits.get()
    fun misses(): Long = misses.get()
    fun reset() {
        hits.set(0)
        misses.set(0)
    }

    /**
     * 缓存键。`widthPx` = 定宽槽（minWidth=maxWidth）；`maxWidthPx` = wrap-content 的上界（intrinsic 模式，
     * minWidth=0、maxWidth=maxWidthPx，布局宽度 = 墨迹宽度，超长按 maxWidthPx 截断）；两者都 null = 无界墨迹宽。
     * 三种模式必须分开键，否则定宽/上界两套布局会互相串。
     */
    fun key(
        text: String,
        style: TextStyle,
        widthPx: Int?,
        maxWidthPx: Int?,
        styleId: String,
        alignEnd: Boolean,
    ): String = "$styleId|${widthPx ?: -1}|${maxWidthPx ?: -1}|${if (alignEnd) "e" else "s"}|$text"

    internal fun onHit() = hits.incrementAndGet()
    internal fun onMiss() = misses.incrementAndGet()

    /**
     * 512 条 LRU。为什么是 512：一屏 15 行 × 4 个数字列 = 60 条，加上滚动预取的邻近行（约 3 屏）
     * 也才 180 条；512 留三倍余量，同时内存可控（长文本只缓存布局结果，不缓存位图）。
     */
    const val CACHE_SIZE = 512
}

/** 进程级缓存：key → 布局结果。用简单的 accessOrder LRU，命中路径零分配（key 复用见 [rememberKey]）。 */
private val layoutCache = object : LinkedHashMap<String, TextLayoutResult>(256, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TextLayoutResult>?): Boolean =
        size > NumText.CACHE_SIZE
}

/**
 * 清空进程级段落缓存（A-03）：`MainActivity.onTrimMemory(>= TRIM_MEMORY_RUNNING_LOW)` 与数据层水位
 * 下调时调用。缓存本身有 512 条上限（实测上界见 `preview/build/numtext-wrap/`），这里是兜底释放。
 */
fun clearLayoutCache() {
    synchronized(layoutCache) { layoutCache.clear() }
}

/** 当前缓存条数（探针/水位观测用）。 */
fun layoutCacheSize(): Int = synchronized(layoutCache) { layoutCache.size }

/**
 * 清空并返回被清掉的条数（B13 `CalcBudget.clear()` 用；[clearLayoutCache] 保持既有 Unit 签名）。
 */
fun clearLayoutCacheCount(): Int = synchronized(layoutCache) {
    val n = layoutCache.size
    layoutCache.clear()
    n
}

/**
 * 从最久未用的一端裁到不超过 [maxEntries] 条，返回被裁掉的条数（B13 `CalcBudget.trimTo()` 用）。
 *
 * accessOrder = true 的 `LinkedHashMap` 迭代顺序即「最久未用 → 最近用过」，所以从头删就是 LRU 淘汰。
 */
fun trimLayoutCacheTo(maxEntries: Int): Int = synchronized(layoutCache) {
    val target = maxEntries.coerceAtLeast(0)
    var removed = 0
    val it = layoutCache.entries.iterator()
    while (layoutCache.size > target && it.hasNext()) {
        it.next()
        it.remove()
        removed++
    }
    removed
}

/**
 * 只做「测量 + 缓存」，不画。给 [com.ceres.ui.component.NumText] 的定宽列用：
 *
 * 与 [CachedNumText] 同一份缓存、同一套对齐规则，区别只是把绘制留给调用方
 * （`NumText` 已经持有 `Text` 的 modifier/semantics，不想在这里再造一份）。
 */
@Composable
fun rememberNumLayout(
    text: String,
    style: TextStyle,
    styleId: String,
    /** null = 按墨迹宽度测量（wrap-content 槽用，模拟 `Text` 不给宽时的固有尺寸）。 */
    widthPx: Int?,
    alignEnd: Boolean,
    /**
     * 仅在 `widthPx == null` 时生效：wrap-content 的**上界**（px）。给值时走 intrinsic 模式
     * `Constraints(minWidth = 0, maxWidth = maxWidthPx)` —— 布局宽度 = 墨迹宽（≤ maxWidthPx），
     * 超长按 maxWidthPx 省略；**绝不能用 `minWidth = maxWidth`**（那会把 wrap 槽撑成整列宽，
     * 底闪 pill 变宽，实测自选/板块页 5.6% / 6.1% 像素差）。null = 无界墨迹宽。
     */
    maxWidthPx: Int? = null,
): TextLayoutResult {
    val measurer: TextMeasurer = rememberTextMeasurer(cacheSize = 64)
    return remember(text, styleId, widthPx, maxWidthPx, alignEnd) {
        val k = NumText.key(text, style, widthPx, maxWidthPx, styleId, alignEnd)
        val cached = synchronized(layoutCache) { layoutCache[k] }
        if (cached != null) {
            NumText.onHit()
            cached
        } else {
            NumText.onMiss()
            val effStyle = if (alignEnd) style.copy(textAlign = TextAlign.End) else style
            measurer.measure(
                text = text,
                style = effStyle,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                softWrap = false,
                maxLines = 1,
                constraints = when {
                    widthPx != null -> Constraints(minWidth = widthPx, maxWidth = widthPx)
                    maxWidthPx != null -> Constraints(minWidth = 0, maxWidth = maxWidthPx)
                    else -> Constraints(maxWidth = Constraints.Infinity)
                },
            ).also { r -> synchronized(layoutCache) { layoutCache[k] = r } }
        }
    }
}

/**
 * 画一段「数字文本」，布局结果按 `(text, styleId, 宽度)` 缓存。
 *
 * @param styleId 样式标识（同一套 typography 用固定字符串，例如 `"labelSmall"`），
 *                避免把 `TextStyle` 的 hash 当成 key 的一部分（每次 compose 新建的 TextStyle
 *                内容相同但对象不同，用 hash 会白算；用 id 更稳也更快）。
 */
@Composable
fun CachedNumText(
    text: String,
    style: TextStyle,
    styleId: String,
    color: Color,
    width: Dp,
    modifier: Modifier = Modifier,
    alignEnd: Boolean = true,
    contentDescription: String? = null,
) {
    val measurer: TextMeasurer = rememberTextMeasurer(cacheSize = 64)
    val density = androidx.compose.ui.platform.LocalDensity.current
    val widthPx = with(density) { width.roundToPx() }.coerceAtLeast(1)
    val layout = remember(text, styleId, widthPx, alignEnd) {
        val k = NumText.key(text, style, widthPx, null, styleId, alignEnd)
        val cached = synchronized(layoutCache) { layoutCache[k] }
        if (cached != null) {
            NumText.onHit()
            cached
        } else {
            NumText.onMiss()
            // **对齐写在 style 里 + 定宽约束**，这两条缺一不可：
            // `Text` 是「Modifier.width 给死宽 → paragraph 宽 = 列宽 → textAlign 在列宽内摆墨迹」；
            // 我们原来只给 maxWidth（paragraph 宽 = 墨迹宽 281px ≠ 列宽 209px），
            // 再拿 `size.width - layout.width` 当偏移去模拟右对齐，结果整列左移 1px，
            // 全局差异率 5.3%（1080×1200 对照图）。
            val effStyle = if (alignEnd) style.copy(textAlign = TextAlign.End) else style
            measurer.measure(
                text = text,
                style = effStyle,
                overflow = androidx.compose.ui.text.style.TextOverflow.Clip,
                softWrap = false,
                constraints = Constraints(minWidth = widthPx, maxWidth = widthPx),
            ).also { r -> synchronized(layoutCache) { layoutCache[k] = r } }
        }
    }
    // 用 contentDescription 而不是 text：函数入参就叫 `text`，`semantics { text = … }`
    // 会被解析成给入参赋值（'val' cannot be reassigned），这类报错很隐蔽。
    val desc = contentDescription
    val sem = if (desc != null) {
        // `this.` 必须写：不写时 `contentDescription` 会解析成上面那个同名入参（val），
        // 于是报 'val' cannot be reassigned —— 这个错我踩了两次。
        Modifier.semantics { this.contentDescription = desc }
    } else {
        Modifier
    }
    // 高度必须自己给：`Canvas` 本质是 `Spacer` + `drawBehind`，没有内容尺寸，
    // 只给 width 会得到 0 高度、什么都画不出来（这个坑我在探针里差点当成"省了 10%"）。
    val h = with(density) { layout.size.height.toDp() }
    Canvas(modifier.then(Modifier.width(width).height(h)).then(sem)) {
        // **偏移必须量化到整数像素**：`Text` 内部把 baseline 落在整像素上，而这里如果
        // 直接用小数（`size.width - layout.size.width` 常是 .5 结尾，例如 209 − 280.5 = −71.5），
        // skia 会按亚像素位置重采样字形 —— 实测整列数字相对 `NumText` 平移 1px，
        // 全局差异率 5.3%（`preview/shots/numtext-a` vs `numtext-c`，1080×1200）。

        // 对齐已在 measure 阶段写进 paragraph（见上），这里只需垂直居中；
        // y 量化到整像素的理由同 x 那条历史注释：亚像素位置会让 skia 重采样字形。
        val y = kotlin.math.round(((size.height - layout.size.height) / 2f).coerceAtLeast(0f))
        drawText(layout, color = color, topLeft = Offset(0f, y))
    }
}
