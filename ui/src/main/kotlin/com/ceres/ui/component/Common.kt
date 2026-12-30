package com.ceres.ui.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.clock.MarketClock
import com.ceres.data.perf.DayPolicy
import com.ceres.data.DataTier
import com.ceres.data.LimitState
import com.ceres.data.Quote
import com.ceres.ui.data.displayName
import com.ceres.data.VolumeUnit
import com.ceres.ui.chart.Sparkline
import com.ceres.ui.perf.probeLayout
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.OsFonts
import com.ceres.ui.theme.GlassKind
import com.ceres.ui.theme.glassSurface
import com.ceres.ui.theme.MaterialLevel
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsSpacing
import com.ceres.ui.theme.OsMetrics
import com.ceres.ui.theme.LocalOsDarkTheme
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.StockPalette
import com.ceres.ui.theme.pressScale
import kotlin.math.abs
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalDensity


fun sessionStamp(day: String): String =
    if (day.isBlank()) "上一场（日期不可知）" else "上一场（$day）"

/** Tabular-ish numeric text: constant width digits keep price columns from jittering. */
@Composable
fun NumText(
    text: String,
    color: Color = Color.Unspecified,
    size: TextUnit = 15.sp,
    weight: FontWeight = FontWeight.Medium,
    modifier: Modifier = Modifier,
    align: TextAlign = TextAlign.End,
    maxLines: Int = 1,
    /**
     * 价格变动闪烁的"值键"（1.9.6 预留位）。
     *
     * 语义给 [com.ceres.ui.component.PriceFlash] 用：同一处 `flashKey` 的**值**发生变化时
     * 闪一下涨/跌色，`null` 表示不闪（默认）。放在这里而不是让每个调用点自己带状态，
     * 是因为闪烁状态必须"按位置"存在（同一行换股票不能沿用上一只的闪烁）。
     * 现在只是把参数位占住：默认 null 时行为与之前逐像素一致。
     */
    flashKey: Any? = null,

    columnWidth: androidx.compose.ui.unit.Dp? = null,
    /**
     * wrap-content 数字槽的宽度上界（与 [columnWidth] 二选一；columnWidth 优先）。
     * 只约束「最长能画多宽」，不改变自身宽度（intrinsic），所以不会撑宽外层的底闪 pill；
     * 不给上界（且无 columnWidth）时回落 `Text`。
     */
    wrapMaxWidth: androidx.compose.ui.unit.Dp? = null,
) {
    // 1.10.0 文字排版：样式对象**只建一次**。
    // 为什么在意：Compose 的 TextPainter 用 (text, style, constraints, …) 当 LRU key，
    // 每次重组都 `TextStyle(...)` 新建一个实例，即使内容相等也要比一遍整份样式（并让上游
    // `==` 短路失效）；把它 remember 住，价格的行内测量才有机会命中缓存。
    val font = OsFonts.current
    val tabular = DisplayPrefs.tabularDigits
    val numStyle = remember(font, size, weight, tabular) {
        TextStyle(
            // 数字列统一 MiSans + 等宽数字：价格/涨跌幅上下对齐靠的就是 tnum，
            // 字体没装载（预览器首次组合前会装）时 OsFonts.current 回落系统字体，行为不变。
            fontFamily = font,
            fontSize = size,
            fontWeight = weight,
            letterSpacing = (-0.2).sp,
            fontFeatureSettings = if (tabular) "tnum" else null,
        )
    }
    if (maxLines == 1 && (columnWidth != null || wrapMaxWidth != null)) {
        // 测量结果进进程级 LRU，绘制只做一次 §drawText。
        // 高度自己给 —— Canvas 本质是 Spacer + drawBehind，没有内容尺寸。
        val density = androidx.compose.ui.platform.LocalDensity.current
        val styleId = "num|${size.value}|${weight.weight}|${font.hashCode()}|$tabular"
        val alignEnd = align == TextAlign.End
        val layout: androidx.compose.ui.text.TextLayoutResult
        val w: androidx.compose.ui.unit.Dp
        if (columnWidth != null) {
            val widthPx = with(density) { columnWidth.roundToPx() }.coerceAtLeast(1)
            layout = com.ceres.ui.perf.rememberNumLayout(
                text = text,
                style = numStyle,
                styleId = styleId,
                widthPx = widthPx,
                alignEnd = alignEnd,
            )
            w = columnWidth
        } else {
            // intrinsic 模式：布局宽度 = 墨迹宽度（≤ 上界 px），超长按上界截断。
            val maxWidthPx = with(density) { wrapMaxWidth!!.roundToPx() }.coerceAtLeast(1)
            layout = com.ceres.ui.perf.rememberNumLayout(
                text = text,
                style = numStyle,
                styleId = styleId,
                widthPx = null,
                alignEnd = alignEnd,
                maxWidthPx = maxWidthPx,
            )
            w = with(density) { layout.size.width.toDp() }
        }
        val h = with(density) { layout.size.height.toDp() }
        // modifier 必须放在 size 之前：调用方传进来的 `.alpha(0.7f)` 是 graphicsLayer，
        // 写在 size 之后会把 layer 套在 Canvas 外面（顺序不同合成路径就不同，实测自选页
        // 出现 1.3% 差异）。这与 `Text(modifier = modifier)` 的顺序保持一致。
        // 语义必须自己补：`Text` 会自动挂一个 text 语义节点（读屏据此念出价格），
        // `Canvas` 什么都不挂 —— 漏了这行等于把整列数字从无障碍树里删掉。
        // `Text` 挂的也是 contentDescription 语义（读屏念的就是它），用同一个属性最接近原行为。
        val sem: Modifier = Modifier.semantics { this.contentDescription = text }
        // 语义放最前：`semantics{}` 会把节点包成一层，若放在 alpha 之后，
        // 语义层就在 graphicsLayer 里面 → 合成顺序变化，整列抗锯齿差 1~4 个色阶
        // （实测同一份代码两次渲染 4.3% 像素差 3~4，看着像"像素抖动"其实是层序不同）。
        androidx.compose.foundation.Canvas(sem.then(modifier).then(Modifier.width(w).height(h))) {
            drawText(layout, color = color, topLeft = androidx.compose.ui.geometry.Offset(0f, 0f))
        }
        return
    }
    Text(
        text = text,
        color = color,
        style = numStyle,
        textAlign = align,
        // softWrap = false：数字是"一格一个数"，永不该参与断行 —— 单行 fast path 直接跳过换行计算
        maxLines = maxLines,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

/**
 * 无价/无昨收时 [PctText] 要画的破折号（集合竞价前 price=0、停牌、源缺列）。
 * 有值返回 null。与 `Quote.pctText` 同一判据（`hasPrice && prevClose > 0`）。
 */
fun quotePctRawText(q: Quote): String? = if (!q.hasPrice || q.prevClose <= 0) "—" else null

/**
 * 行情涨跌文字色：无价/无昨收一律中性灰 [StockPalette.flat]。
 *
 * 不许再写成 `if (q.isUp) up else if (q.isFlat) flat else down` —— `price=0` 时 `isUp/isFlat`
 * 都是 false，会掉进 down 分支把"没数据"画成"跌"（2026-12-22 集合竞价报障）。
 */
fun quoteTone(q: Quote, pal: StockPalette): Color = when {
    !q.hasPrice || q.prevClose <= 0 -> pal.flat
    q.isUp -> pal.up
    q.isFlat -> pal.flat
    else -> pal.down
}

@Composable
fun PctText(
    pct: Double,
    size: TextUnit = 14.sp,
    weight: FontWeight = FontWeight.SemiBold,
    /** 定宽列宽度：非 null 时走 [NumText] 的段落缓存路径。 */
    columnWidth: androidx.compose.ui.unit.Dp? = null,
    /** wrap-content 上界：非 null 且 columnWidth==null 时走 [NumText] 的 intrinsic 缓存路径。 */
    wrapMaxWidth: androidx.compose.ui.unit.Dp? = null,
    // 骨架行（Quote.stale）要把涨跌压到 70% 不透明度，需要一个能被外层塞进来的 modifier
    modifier: Modifier = Modifier,
    /** 同 [NumText] 的 `flashKey`：涨跌幅闪烁的值键，null = 不闪。 */
    flashKey: Any? = null,
    /**
     * 覆盖显示文案。**只在"没有参照"时用**：`prevClose <= 0` 的标的（退市转债、部分港美股）
     * 传 `"—"`，让 `PctText` 用中性色画一个破折号，而不是画 `0.00%`——
     * 后者会读成"今天平盘"（实拍：南银转债 「144.97 · 0.00%」看着像停牌）。
     */
    rawText: String? = null,
) {
    val pal = Pal.current
    val color = when {
        rawText != null -> pal.flat
        pct > 0.001 -> pal.up
        pct < -0.001 -> pal.down
        else -> pal.flat
    }
    // 字符串按值 remember：`formatPct` 内部是 String.format，每秒一刷新帧会白造一次新串。
    // A-10：键里带上「涨跌幅小数位」偏好（formatPct 读 DisplayPrefs.pctDigits）——否则改设置后
    // 同一 pct 值命中旧串，行内位数不跟着变。
    val pctDigits = DisplayPrefs.pctDigits
    val formatted = remember(pct, pctDigits) { formatPct(pct) }
    val text = rawText ?: formatted
    Box(modifier) { NumText(text, color, size, weight, columnWidth = columnWidth, wrapMaxWidth = wrapMaxWidth) }
}

@Composable
fun PriceText(
    quote: Quote,
    size: TextUnit = 16.sp,
    limitColor: Color? = null,
    modifier: Modifier = Modifier,
    /** 定宽列宽度：非 null 时走 [NumText] 的段落缓存路径（见那里的注释）。 */
    columnWidth: androidx.compose.ui.unit.Dp? = null,
    /** wrap-content 上界：非 null 且 columnWidth==null 时走 [NumText] 的 intrinsic 缓存路径。 */
    wrapMaxWidth: androidx.compose.ui.unit.Dp? = null,
) {
    val pal = Pal.current
    val color = limitColor ?: quoteTone(quote, pal)
    // 无价（集合竞价前/停牌/源缺列）显示「—」而不是 0.00 —— 0.00 会被读成"价格归零"
    // A-10：键带上价格小数位偏好（`formatPrice` 读 DisplayPrefs.priceDigits）。
    val priceDigits = DisplayPrefs.priceDigits
    val text = remember(quote.price, priceDigits) { if (quote.hasPrice) formatPrice(quote.price) else "—" }
    Box(modifier) { NumText(text, color, size, FontWeight.SemiBold, columnWidth = columnWidth, wrapMaxWidth = wrapMaxWidth) }
}

/**
 * 1 = 涨停封板、-1 = 跌停封板、0 = 普通。
 *
 * **唯一的判据在 data 层** `Quote.limitState`（优先用行情源给的涨跌停价，缺了就按代码段
 * 推比例再算，ST 5%/创业科创 20%/北交 30%/港美期转债指数不判）。这里只做 int 投影，
 * 不要再写第二份「pct >= 9.8 算涨停」——审计里那种写法会把 ST 和低价股判错。
 */
internal fun limitKind(quote: Quote): Int = when (quote.limitState) {
    LimitState.UP -> 1
    LimitState.DOWN -> -1
    else -> 0
}

/** Always two decimals: an index printed as "10312" instead of "10312.45" is a data-fidelity bug. */

/**
 * 市场小标：同花顺在股票名旁边用一个 1 个字的方块告诉你"这是沪市还是深市"，
 * 我们这里做同样的事 —— 秒级辨识，不占宽度。
 *
 * 判定只用 secid 的市场号 + 代码前缀，不查网络：
 *  - 市场 1 + 60xxxx/68xxxx/900xxx → 沪
 *  - 市场 0 + 00xxxx/30xxxx        → 深
 *  - 市场 0 + 920xxx               → 北（北交所新代码段）
 *  - 市场 0 + 4xxxxx/8xxxxx        → 三板（老三板 400xxx 与新三板 43/83/87 段）
 *  - 市场 116 → 港，市场 105/106/107 → 美，市场 113 → 期
 *  - 指数字段在调用方已按 `MarketMode.indices` 过滤，这里遇到 000xxx/399xxx 也返回"指"
 */
fun marketTag(secid: String): String? {
    val head = secid.substringBefore('.', "")
    val code = secid.substringAfter('.', "")
    if (code.isEmpty()) return null
    return when (head) {
        "1" -> when {
            code.startsWith("000") || code.startsWith("880") -> "指"
            // 沪市转债 110/111/113/118xxx，口径取自 data 层 Bond.kt:102（`11*` → 1.xxxxxx）
            code.startsWith("11") -> "债"
            // 沪市 ETF/LOF：51x/52x/56x/58x（510300 沪深300ETF、588000 科创50ETF）。
            // 2026-11-23 加入默认自选后暴露：ETF 原来没有小标，和个股混在一起看不出是基金。
            code.startsWith("51") || code.startsWith("52") ||
                code.startsWith("56") || code.startsWith("58") -> "基"
            code.startsWith("60") || code.startsWith("68") || code.startsWith("90") -> "沪"
            else -> null
        }
        // 深市：000/001/002/003 主板与中小板、30x 创业板、399 指数、920 北交所、4/8 新三板。
        // 注意顺序：399 必须先判指数，否则 0.399001 会被 30x/00x 规则吞掉；
        // 而 0.000001 是平安银行（个股），不能当指数 ——「1.000001」才是上证指数。
        "0" -> when {
            code.startsWith("399") -> "指"
            // 深市转债 123/127/128xxx，口径取自 data 层 Bond.kt:103（`12*` → 0.xxxxxx）
            code.startsWith("12") -> "债"
            code.startsWith("920") -> "北"
            // 深市 ETF/LOF：15x/16x（159915 创业板ETF、161725 白酒LOF）
            code.startsWith("15") || code.startsWith("16") -> "基"
            code.startsWith("30") -> "深"
            code.startsWith("000") || code.startsWith("001") ||
                code.startsWith("002") || code.startsWith("003") -> "深"
            code.startsWith("4") || code.startsWith("8") -> "三板"
            else -> null
        }
        "2" -> if (com.ceres.data.tdx.TdxKind.classify(2, code) == com.ceres.data.tdx.TdxKind.STOCK) "北" else null
        "116" -> "港"
        "105", "106", "107" -> "美"
        "113", "8", "28" -> "期"
        else -> null
    }
}

fun displayCode(raw: String): String {
    val dot = raw.indexOf('.')
    if (dot <= 0 || dot == raw.lastIndex) return raw
    val head = raw.substring(0, dot)
    return if (head.all { it.isLetter() }) head else raw
}

/**
 * 价格：小数位跟随设置里的「价格小数位」（2 位=常规，3 位=债券/基金净值）。
 * 设置项 `priceDigits` 原来零消费者，这里是它唯一的落点 —— 全站价格都走这个函数。
 */
fun formatPrice(v: Double): String =

    // `DisplayPrefs.priceDigits` 只影响常规 A 股（`SecurityKind.STOCK`），不覆盖 ETF(3)/转债(4) ——

    com.ceres.data.units.Units.fmtPrice(
        v,
        com.ceres.data.units.SecurityKind.STOCK,
        DisplayPrefs.priceDigits,
    )

/**
 * 涨跌幅：小数位跟随「涨跌幅小数位」（1/2），带正负号。
 *
 * 三条兜底在 `Units.fmtPct` 里（平盘不带符号、NaN/∞ 给 `—`、`Locale.ROOT`）。
 */
fun formatPct(v: Double): String =
    com.ceres.data.units.Units.fmtPct(v, withSign = true, digits = DisplayPrefs.pctDigits.coerceIn(1, 2))

/** 涨跌幅但不带百分号（用于「换手 x.xx%」这类拼接）。 */
internal fun formatPctBare(v: Double): String =
    com.ceres.data.units.Units.fmtPctBare(v, digits = DisplayPrefs.pctDigits.coerceIn(1, 2))

/** 成交额：单位/进位/舍入全在 `Units.fmtAmount`（HALF_UP + `BigDecimal.valueOf` + 负零特例）。 */
fun formatAmount(v: Double): String =
    com.ceres.data.units.Units.fmtAmount(v, full = DisplayPrefs.numberUnit == "FULL")

/** NeriPlayer-ish card: soft raised surface, 20dp radius, hairline border, no hard elevation. */
@Composable
fun OsCard(
    modifier: Modifier = Modifier,
    padding: Dp = if (DisplayPrefs.compact) 11.dp else 14.dp,
    radius: Dp = 20.dp,
    color: Color? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScopeAlias.() -> Unit,
) {
    val bg = color ?: MaterialTheme.colorScheme.surfaceContainerLow
    val level = effectiveMaterialLevel()
    val shape = RoundedCornerShape(radius)
    // 带底色覆盖（涨跌底色卡）时不做材质：玻璃底会把调用方给的颜色压掉，
    // 而这类卡片的语义就是"这块是红的"，质感不该抢语义。
    val glass = level != MaterialLevel.OFF && color == null
    // 浅色下 outlineVariant(#D5DAE1) 压 35% 后比页面底(#ECEEF1)还浅 —— 等于没画描边
    // （settings 实测：描边 #F0F2F5 vs 页面 #ECEEF1）。浅色改用压暗一档的定值。
    val borderColor = if (LocalOsDarkTheme.current) {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    } else {
        Color(0xFFD8DCE2)
    }
    val base = Modifier
        .then(if (glass) Modifier.glassSurface(GlassKind.Card, shape, level) else Modifier)
        .then(if (glass) Modifier else Modifier.clip(shape).background(bg))
        .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
        .padding(padding)
    Surface(
        modifier = modifier,
        shape = shape,
        color = Color.Transparent,
        // glassSurface 自己带 1dp 发丝线；再叠 Surface 的边框会变成 2dp
        border = if (glass) null else BorderStroke(1.dp, borderColor),
    ) {
        Column(base) { ColumnScopeAlias.content() }
    }
}

/**
 * 材质档位的**唯一生效口径**：`reduceTransparency` 是覆盖式的无障碍逃生口，
 * 开着时无论 [DisplayPrefs.materialLevel] 选了什么一律退化 [MaterialLevel.OFF]
 * （= 与 1.8.0 逐像素一致）。设置页的只读诊断行也走这里，避免两处口径漂移。
 */
internal fun effectiveMaterialLevel(): MaterialLevel {
    if (DisplayPrefs.reduceTransparency) return MaterialLevel.OFF
    return when (DisplayPrefs.materialLevel) {
        "OFF" -> MaterialLevel.OFF
        "STRONG" -> MaterialLevel.STRONG
        else -> MaterialLevel.SUBTLE
    }
}

/** Tiny alias so OsCard's lambda reads like a ColumnScope lambda without importing it everywhere. */
object ColumnScopeAlias

/** 同 [ColumnScopeAlias]，给 [ScreenBackdrop] 的 Box lambda 用。 */
object BoxScopeAlias

@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: @Composable (() -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = OsSpacing.xs, vertical = OsSpacing.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f))
        trailing?.invoke()
    }
}

/** 指数条: one compact index tile with a 7-day sparkline — Ceres's "index pulse" in miniature. */
@Composable
fun IndexTile(
    quote: Quote,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    /**
     * 真实分时价序列（每 4 点取 1，约 60 个）。传 null 表示"没有数据"：
     * 这时画虚线占位，**绝不退回 MockData 假曲线** —— 真实价格配一条随机正弦
     * 是审计里点名的"一眼假"（P1-3）。
     */
    spark: List<Double>? = null,
    /** 分时来源的曲线位置（0..1 整天）；见 `Sparkline(positions=)` 的注释。 */
    sparkXs: List<Float>? = null,
) {
    val pal = Pal.current
    val values = spark.orEmpty()
    val lineColor = quoteTone(quote, pal)
    // 材质三档必须走 glassSurface：这里原先自己 `clip + background(surfaceContainerLow)`，
    // 结果 OFF/SUBTLE/STRONG 三档下瓦片逐像素完全相同（实测 y≈207–460 区间 0 差异），

    // 与 `OsCard` 同一分流口径：OFF 走裸底，其余走 glassSurface(Card)。
    val level = effectiveMaterialLevel()
    val tileShape = OsShapes.panel  // 18dp 瓦片面板（与设置分组卡同一档）
    // TODO(P2): 瓦片 112dp 与文档 §1.3 曾写的 108dp 不一致。`OsMetrics.indexTileWidth` 已于
    //  2026-11-26 作为死常量删除（全仓无人引用），所以现在唯一的真相就是这里的 112dp；
    //  改它会动到三张瓦片的横向占位，留给视觉负责人一起改，不在修材质的补丁里顺手改。
    Column(
        modifier
            .width(112.dp)
            .then(
                if (level != MaterialLevel.OFF) {
                    Modifier.glassSurface(GlassKind.Card, tileShape, level)
                } else {
                    Modifier.clip(tileShape).background(MaterialTheme.colorScheme.surfaceContainerLow)
                },
            )
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            quote.displayName,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(3.dp))
        val priceText = if (quote.hasPrice) formatPrice(quote.price) else "—"
        // A-030（360dp×125%）：原来只按字符数二选一（>7 字给 14.5sp），112dp 瓦片里
        // 「9,808.63」仍然吃掉省略号（点位变成「9,80…」）。改按本瓦片实际宽度量一次定字号。
        NumCell(
            text = priceText,
            modifier = Modifier.fillMaxWidth(),
            color = lineColor,
            weight = FontWeight.Bold,
            maxSp = 17f,
            minSp = 11f,
            align = TextAlign.Start,
            ellipsize = false,
        )
        Spacer(Modifier.height(1.dp))
        // 昨收未知（停牌恢复 / 部分港美股 / 退市转债）时 `pct` 恒为 0.0，画出来就是「0.00%」——
        // 那是在说"今天平盘"，而真相是"没有参照算不出来"。与 `QuoteRow` 同一口径：显「—」。
        val pctUnknown = !quote.hasPrice || quote.prevClose <= 0
        NumText(
            if (pctUnknown) "—" else formatPct(quote.pct),
            if (pctUnknown) MaterialTheme.colorScheme.onSurfaceVariant else lineColor,
            12.sp,
            FontWeight.Medium,
            align = TextAlign.Start,
            maxLines = 1,
        )
        Spacer(Modifier.height(6.dp))
        Sparkline(
            values = values,
            lineColor = lineColor,
            fillColor = lineColor.copy(alpha = 0.22f),
            modifier = Modifier.fillMaxWidth().height(20.dp)
                // A-026：指数 sparkline 真机上常是"半条"（源在盘中才被首次拉到，曲线如实从
                // 后半段开始）—— 画面上没有一句说明，读起来像前半个交易日一条直线。
                // 瓦片只有 112dp、20dp 高的图区放不下文字，所以先把这件事写进无障碍描述：

                .then(
                    if (com.ceres.ui.screen.sparkStartsLate(sparkXs)) {
                        Modifier.semantics {
                            contentDescription = "当日走势：曲线从盘中才开始，前面这段没有取到数据"
                        }
                    } else {
                        Modifier.semantics { contentDescription = "当日走势" }
                    },
                ),
            strokeWidth = 1.5f,
            positions = sparkXs,
        )
    }
}


@Composable
fun QuoteRow(
    quote: Quote,
    modifier: Modifier = Modifier,
    showSpark: Boolean = true,

    spark: List<Double>? = null,
    /** 分时来源的曲线位置（0..1 整天）；K 线来源传 null 按交易日等分。 */
    sparkXs: List<Float>? = null,
    /** null = 这一行不可点（不要在可点区域里静默吞掉点击，审计里踩过 `onClick = {}` 的坑）。 */
    onClick: (() -> Unit)? = null,

    showAmount: Boolean = DisplayPrefs.showAmountCol,

    netInflowFallback: Boolean = false,
    /** 自选页面记忆的量额不能充当复牌成交证据。 */
    originalQuote: Quote = quote,
) {
    val pal = Pal.current
    val compact = DisplayPrefs.compact
    val meta = MaterialTheme.colorScheme.onSurfaceVariant
    // 涨跌停高亮（设置 → 行情 → 涨跌停高亮，键 limitHighlight）：关掉时完全不画额外强调
    val security = observeSecurity(quote.secid, originalQuote)
    val referenceOnly = security?.referenceOnly(originalQuote) == true
    val lim = if (!referenceOnly && DisplayPrefs.limitHighlight) limitKind(quote) else 0
    val limColor = when (lim) {
        1 -> pal.limitUp
        -1 -> pal.limitDown
        else -> null
    }
    // A-10：行内展示派生按「它真正读到的字段」remember —— 父级无关状态重组 / 同一份 quote 再次
    // 进组合时零重建；格式化类结果把影响输出的 DisplayPrefs（小数位/单位）一起放进键。
    val tag = remember(quote.secid) { marketTag(quote.secid) }
    val codeText = remember(quote.code) { displayCode(quote.code) }
    val rowCurrency = remember(quote.secid) { currencyCode(quote.secid) }
    val netInflowText = remember(quote.netInflow, rowCurrency) {
        "净流入 " + (if (quote.netInflow != 0.0) signedYuan(quote.netInflow) else "—") +
            (rowCurrency?.let { " $it" } ?: "")
    }
    val pctDigits = DisplayPrefs.pctDigits
    val turnoverText = remember(quote.turnover, pctDigits) { "换手 " + formatPctBare(quote.turnover) + "%" }
    val summaryText = remember(security, originalQuote) {
        security?.summary(originalQuote)?.takeIf { it.isNotEmpty() }
    }
    // 行高：紧凑档（设置里的「列表行高」+ 全局紧凑）叠加，TIGHT 比 NORMAL 少 3dp，LOOSE 多 3dp
    val vPad = when {
        compact -> 6.dp
        DisplayPrefs.rowDensity == "TIGHT" -> 6.dp
        DisplayPrefs.rowDensity == "LOOSE" -> 12.dp
        else -> 9.dp
    }
    Row(
        // 排版压力埋点（1.9.12）：默认关闭时不产生任何节点，见 perf/LayoutProbe.kt
        modifier
            .probeLayout()
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(PaddingValues(horizontal = if (compact) 14.dp else OsSpacing.rowHorizontal, vertical = vPad)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    // 名字走统一出口（R11）：归档里更全的名字（昨天见过的「贵州茅台」）优先，
                    // 拿不到就原样显示源名（「XD贵州茅」），不杜撰。自选/榜单/行情/搜索四张
                    // 列表共用这一个 QuoteRow，所以改这一处就全链路一致。
                    quote.displayName,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = limColor ?: Color.Unspecified,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (tag != null) {
                    // 间距折进 padding 而不是 Spacer：Spacer 是独立 layout 节点，

                    MarketBadge(tag, Modifier.padding(start = 5.dp))
                }
            }
            // 代码 · 换手 · 振幅：三组数挤在副标题行，替掉原来的纯代码
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 1.dp),
            ) {
                // 涨停/跌停 pill 放副标题行（代码后面），不抢名字行的宽度：榜单行里
                // 名字列只剩几十 dp，名字旁再塞一个 46dp 的 pill 会把名字挤成 0 宽（实测榜单一二三名
                // 直接看不见名字）。放这里既保住名字，也保住 pill 的完整两个字。
                if (lim != 0) {
                    Tag(if (lim > 0) "涨停" else "跌停", limColor!!, Modifier.padding(end = 5.dp))
                }
                Text(codeText, style = MaterialTheme.typography.labelSmall, color = meta)
                // 主力净流入：有值就跟着代码显示（榜单「净流入」分类与自选页共用这一行），
                // 数据源不给时只有榜单的净流入分类才写明「—」，别的分类干脆不占位。
                if (!referenceOnly && (quote.netInflow != 0.0 || netInflowFallback)) {
                    Text(" · ", style = MaterialTheme.typography.labelSmall, color = meta.copy(alpha = 0.4f))
                    Text(
                        netInflowText,
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            quote.netInflow > 0 -> pal.up
                            quote.netInflow < 0 -> pal.down
                            else -> meta.copy(alpha = 0.7f)
                        },
                        maxLines = 1,
                    )
                }
                if (!referenceOnly && quote.turnover > 0 && DisplayPrefs.showTurnover) {
                    Text(" · ", style = MaterialTheme.typography.labelSmall, color = meta.copy(alpha = 0.4f))
                    Text(
                        turnoverText,
                        style = MaterialTheme.typography.labelSmall,
                        color = meta.copy(alpha = 0.85f),
                        maxLines = 1,
                    )
                }
            }
            summaryText?.let { label ->
                Text(label, style = MaterialTheme.typography.labelSmall, color = meta)
            }
        }
        // 中间数据列：成交额 / 成交量（左对齐，固定宽度避免名字长短影响对齐）。
        //

        // 数据侧（QuoteMemory + saneHands），但真正会"整列消失"的只有两处**显示**条件：

        //      而且他从"正常版式"切过去时看到的就是"消失"。现在紧凑档只把列宽压到 58dp，不删。

        // 另外值本身也不再允许出现 `--`：成交额与成交量互为兜底（量×100×价 ↔ 额），
        // 两个源都缺才显示「—」，而且那是真的没有数据，不是我们丢了。
        if (!referenceOnly && showAmount && DisplayPrefs.showAmountCol) {
            // 港美的量是股、金额是原币种（HKD/USD），换算系数与后缀都跟市场走，
            // 否则同一只票在列表写「万手」、在详情写「万股」，或者 278 亿被读成人民币亿。
            // 单位由数据层声明（`volumeUnit`），不再按 secid 猜市场口径。
            val shareUnit = quote.volumeUnit == VolumeUnit.SHARES
            val perUnit = if (shareUnit) 1.0 else 100.0
            val amountYuan = when {
                quote.amount > 0 -> quote.amount
                quote.volume > 0 && quote.price > 0 -> quote.volume * perUnit * quote.price
                else -> 0.0
            }
            val lots = when {
                quote.volume > 0 -> saneHands(quote)
                amountYuan > 0 && quote.price > 0 -> amountYuan / (quote.price * perUnit)
                else -> 0.0
            }
            // 70dp：`formatAmount` 最长的形态是「1234.5亿」「1.42万亿」6–8 个字符，
            // 64dp 会把 9 位以上的数字硬切掉尾巴（审计 P2-②）；紧凑档 58dp 仍能装下「1.42万亿」。
            // 起点 6dp：名字列是 weight(1f)，在 uiScale/长名字下会正好贴到额列边，
            // 截图里读起来像"名字和数字粘在一起"（big- 变体上最明显）。
            // 港美多挂一个币种小字，70dp 装不下「278.61亿 USD」（会被后面的 sparkline 切掉尾巴），
            // 这一档单独放到 82dp；紧凑档没地方再让，币种就不挂（详情页有完整写法）。
            val ccCode = if (compact) null else rowCurrency
            val numberUnit = DisplayPrefs.numberUnit
            val amountText = remember(amountYuan, numberUnit) {
                if (amountYuan > 0) formatAmount(amountYuan) else "—"
            }
            val volumeText = remember(lots, quote.volumeUnit) {
                if (lots > 0) formatVolume(lots, quote.volumeUnit) else "—"
            }
            Column(Modifier.width(if (compact) 58.dp else if (ccCode != null) 82.dp else 70.dp).padding(start = 6.dp)) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        amountText,
                        style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
                        color = meta.copy(alpha = 0.9f),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Clip,
                    )
                    // 币种跟随数值同一行尾；样式统一走 UnitSuffix()（唯一实现）
                    ccCode?.let { cc -> UnitSuffix(" " + cc, meta) }
                }
                Text(
                    // 第二行放量；振幅放不下就在窄屏省略，详情页还有完整的一栏
                    volumeText,
                    style = MaterialTheme.typography.labelSmall,
                    color = meta.copy(alpha = 0.55f),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Clip,
                )
            }
        }
        if (showSpark && DisplayPrefs.showSparkline) {
            val c = if (referenceOnly) pal.flat else quoteTone(quote, pal)
            Sparkline(
                values = spark.orEmpty(),
                lineColor = c,
                fillColor = Color.Transparent,
                modifier = Modifier
                    .width(if (compact) 44.dp else 58.dp)
                    .height(if (compact) 22.dp else 28.dp)
                    .padding(end = 8.dp),
                positions = sparkXs,
            )
        }
        // 价格 + 涨跌幅：两行共用一个"底闪 pill"（只闪底、不动字色，见 PriceFlash.kt）。
        // flashKey 必须带上 secid —— 同一位置换股票时价格可能恰好相同，只比价格会误判成"没变"。
        // 平盘（direction=0）/ 未知（null）/ 无前值 一律不闪；缩放动效档（REDUCED）也关掉。
        Column(horizontalAlignment = Alignment.End, modifier = Modifier.width(OsMetrics.priceColumn)) {
            if (referenceOnly) {
                val reference = security?.referencePrice(quote.secid, quote)
                Text(reference?.let { formatPrice(it) } ?: "—", color = meta, style = MaterialTheme.typography.titleMedium)
                Text(if (reference != null) "参考·非实时" else "暂无报价", color = meta, style = MaterialTheme.typography.labelSmall)
                return@Column
            }
            // 骨架行（数据层先用磁盘快照顶住首帧）要看得出来：价格与涨跌压到 70% 不透明度，
            // 刷新到实时（stale=false）自动恢复。不用红绿区分——那会和涨跌色撞车。
            val staleAlpha = if (quote.stale) 0.7f else 1f
            val flashDir = flashDirection(quote)
            Column(
                horizontalAlignment = Alignment.End,
                modifier = Modifier.priceFlashBox(
                    value = quote.secid to quote.price,
                    direction = flashDir,
                    color = if (flashDir < 0) pal.down else pal.up,
                    enabled = DisplayPrefs.motionLevel != "REDUCED",
                ).alpha(staleAlpha),
            ) {
                // A-03：wrap-content 槽给上界（价格列宽 88dp），intrinsic 缓存布局 → 不撑宽底闪 pill。
                PriceText(quote, 16.sp, limitColor = limColor, wrapMaxWidth = OsMetrics.priceColumn)
                PctText(
                    quote.pct,
                    12.sp,
                    rawText = quotePctRawText(quote),
                    wrapMaxWidth = OsMetrics.priceColumn,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
        }

        // 每行再挂一句「更新于 12:01 · 每小时」既挤又重复（一次刷新整屏同一时刻）。
        // "陈旧"靠整行压 70%（`staleAlpha`）表达；"这份数据多新"只在页面级出现一次。
    }
}

/** 行情时间戳（毫秒）→ `HH:mm`；没有时间戳返回「—」，绝不编一个钟点。 */
/** 陈旧行统一压到 70% 不透明度（价格/涨跌幅/板块涨幅都用它，别每处一套数值）。 */
internal fun staleDim(stale: Boolean): Float = if (stale) 0.7f else 1f

/**
 * 底闪方向：`1` 涨 / `-1` 跌 / `0` 平 / 未知一律算平。
 *
 * 判据用 [Quote.pct] 而不是和上一帧价格比 —— 上一帧在重组之间随时可能被刷新覆盖，
 * 拿它当基准会让"闪不闪"取决于刷新节奏。平盘（|pct| < 0.001）不闪：跳一屏平盘行一起闪底
 * 是非常吵的刺激，而平盘本来也没有信息增量。
 */
internal fun flashDirection(q: Quote): Int = when {
    !q.hasPrice || q.prevClose <= 0.0 -> 0
    q.pct > 0.001 -> 1
    q.pct < -0.001 -> -1
    else -> 0
}

internal fun clockOf(quoteAt: Long): String {
    if (quoteAt <= 0L) return "—"
    // R9-TZ：行情时刻是交易所墙上时间，走市场时钟唯一出口（原为 `Calendar.getInstance()`）。
    return com.ceres.data.clock.MarketClock.hhmmOf(quoteAt)
}

/** 带符号的金额（元）：+9.72亿 / -1.14亿 / +5826.1万 / 0 */
internal fun signedYuan(v: Double): String {
    val sign = if (v > 0) "+" else if (v < 0) "-" else ""
    val a = kotlin.math.abs(v)
    return sign + when {
        a >= 1e12 -> String.format(java.util.Locale.US, "%.2f万亿", a / 1e12)
        a >= 1e8 -> String.format(java.util.Locale.US, "%.2f亿", a / 1e8)
        a >= 1e4 -> String.format(java.util.Locale.US, "%.1f万", a / 1e4)
        else -> String.format(java.util.Locale.US, "%.0f", a)
    }
}



internal fun isShareUnit(secid: String): Boolean = when (marketTag(secid)) {
    "港", "美" -> true
    else -> false
}

/** 港美的金额是**原币种**（HKD/USD）：数字后面必须标币种，否则 278 亿会被读成人民币。 */
internal fun currencyCode(secid: String): String? = when (marketTag(secid)) {
    "港" -> "HKD"
    "美" -> "USD"
    else -> null
}

/** 股 → 万股 / 亿股。 */
internal /**
 * 毫秒数的显示口径（2026-12-13，GPU 计数器用）。
 *
 * 为什么单独一个函数而不是就地 `String.format`：`tools/format_check.py` 是棘轮，
 * 显示层新建格式串一律判红——这里就是它的唯一合法定义处。
 * 口径：<10ms 给两位小数（GPU 一次 kernel 就在这个量级，粗到一位看不出差别），
 * 否则给整数（面板宽度有限，且这个量级再精确也没意义）。
 */
fun formatMs(ms: Float): String =
    if (ms < 10f) String.format(java.util.Locale.US, "%.2fms", ms)
    else String.format(java.util.Locale.US, "%dms", ms.toInt())

fun formatShares(shares: Double): String = when {
    shares >= 1e8 -> String.format(java.util.Locale.US, "%.2f亿股", shares / 1e8)
    shares >= 1e4 -> String.format(java.util.Locale.US, "%.2f万股", shares / 1e4)
    // 不足一万股时**带千分位**：美股分时的量轴常出现「8881股」这种裸数，

    // 手不改：A 股「1775手」是行内惯例，加逗号反而不像行情软件。
    else -> String.format(java.util.Locale.US, "%,.0f股", shares)
}

/**
 * 按**数据层声明的单位**格式化成交量（`Quote.volumeUnit` / `Bar.volumeUnit`）。
 *
 * 2026-11-26 口径（lead 裁决）：`volume` 数值保持各腿原样，`volumeUnit` 只表达"这个数是手还是股"，
 * **不代表换算关系**。以前这里对港美 `×100`（把守换算成股），一旦数据层把港美改成真股数
 * （`SHARES`），就会显示成 2000 万股。所以换算随单位走，不再看 secid。
 */
internal fun formatVolume(value: Double, unit: VolumeUnit): String {
    if (!value.isFinite()) return ""
    // 设置页 ›「大数字单位」= FULL 时不再缩成万/亿（B6）。**列表与图上必须同一口径**：
    // 原来图表另有 `formatVol`（自己读 DisplayPrefs），列表走这里——两套实现迟早分叉
    // （C-4，2026-11-27：同一屏可能出现「1,234,567手」与「123.5万手」两种写法）。
    if (DisplayPrefs.numberUnit == "FULL") {
        if (value <= 0.0) return ""
        val digits = String.format(java.util.Locale.US, "%,d", kotlin.math.round(value).toLong())
        return digits + unit.zh
    }
    // 非正数一律不印，两档必须一致：FULL 档早就写了 `value <= 0.0 -> ""`，
    // 但 CN 档漏了，于是同一份脏数据（负量）在 FULL 下是空槽、在 CN 下印「-1股」。
    // 量没有负数，出现就是脏数据；印成 Graph 上的一个负数标签比留空更容易被当真。
    if (value <= 0.0) return ""
    return if (unit == VolumeUnit.SHARES) formatShares(value) else formatHands(value)
}

/**
 * 成交量（手）的单位纠偏 —— 只对「本来就是手」的市场保留容错。
 *
 * 同一只票不同源的单位不一样：通达信给「手」，腾讯对科创板/部分标的给「股」（差 100 倍）。
 * 用成交额反推应有手数 `amount / (price * 100)` 做交叉校验，只在高概率判为「股当成手」时
 * 才替换，避免把真实的小成交量也改掉。
 *
 * **港美不参与换算**：它们的源口径本来就是股（见 `isShareUnit` 的实测），
 * 再按 ÷100 的启发式处理会把股静默换成手，列表写「万手」、详情写「万股」，两边打架。
 */
internal fun saneHands(q: com.ceres.data.Quote): Double {
    val v = q.volume
    if (v <= 0 || q.amount <= 0 || q.price <= 0) return v
    if (isShareUnit(q.secid)) return v
    val derived = q.amount / (q.price * 100.0)
    if (derived <= 0) return v
    val ratio = v / derived
    return if (ratio in 20.0..200.0) derived else v
}


internal fun formatHands(hands: Double): String = com.ceres.data.units.Units.fmtHands(hands)

/**
 * 单位/币种后缀的**唯一实现**（`Units.fmtParts()` 的 `suffix` 也走这里）。
 *
 * 为什么单独一个组件：后缀曾经手写了 3 处（8sp/9sp/10sp 各不相同），8sp 实测对比度只有
 * 2.57–3.66:1（AA 不达），而且 8sp 在 1080p/2.75x 下只有 22px 字高，笔画糊成一团。
 * 现在统一 10sp/12sp、颜色取 `onSurfaceVariant` 原值（**不再叠 alpha**，叠 0.6 就是 2.57:1 的来源），
 * 任何新数字要挂后缀，只许调这个函数，不许再写 `fontSize = 8.sp` / `9.sp`。
 *
 * 排版约定：调用方自己负责前面的那个空格（`" " + cc`），本组件不猜间距。
 */
@Composable
fun UnitSuffix(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(
        text,
        fontSize = 10.sp,
        lineHeight = 12.sp,
        color = color,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Clip,
    )
}

/** Compact numeric stat used in the detail hero. */
@Composable
fun StatCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = Color.Unspecified,
    // 港美的市值/净流入是原币种：13sp 的「4.98万亿 USD」在 4 列栅格里会被切，所以币种用 8sp 小字
    suffix: String? = null,
) {
    // 「—」= 这一格现在没有值：不许跟着涨跌色走（红/绿破折号会被读成"跌/涨"），
    // 也不许后面挂币种/单位（「— USD」读起来像单位丢了）。收在这里改，全站 StatCell 一次生效

    val isDash = value == "—"
    Column(modifier) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(2.dp))
        // A-020/A-021（360dp×125%）：这一格原来写死 13sp。四列栅格在 360dp 上每格只剩 ~73dp，
        // 再乘 1.25 字体 → 「1,526.75」被切掉尾巴，指标页几乎每格都变「1.9…」。
        // 现在按**本格实际宽度**量一次再定字号（NumCell 的 rememberFitFontSize），
        // 仍然走 NumText（保留等宽数字，跨行对齐不破）。
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val fontScale = LocalDensity.current.fontScale
            val tier = numTier(maxWidth.value, fontScale)
            val size = rememberFitFontSize(
                text = value,
                tier = tier,
                maxWidth = maxWidth,
                weight = FontWeight.Medium,
                maxSp = 13f,
                minSp = 10f,
            )
            Row(verticalAlignment = Alignment.Bottom) {
                NumText(
                    value,
                    if (isDash) MaterialTheme.colorScheme.onSurfaceVariant else valueColor,
                    size, FontWeight.Medium, align = TextAlign.Start,
                    maxLines = 1,
                )
                if (suffix != null && !isDash) UnitSuffix(" " + suffix)
            }
        }
    }
}


@Composable
fun SemanticDot(color: Color, modifier: Modifier = Modifier, size: Dp = 3.dp) {
    Box(
        modifier
            .size(size)
            .clip(OsShapes.pill)
            .background(color),
    )
}

/** Pill tag, e.g. 沪A / 涨停 / 20cm. */
@Composable
fun Tag(text: String, color: Color, modifier: Modifier = Modifier) {
    Box(
        modifier
            .clip(OsShapes.badge)
            .background(color.copy(alpha = 0.14f).compositeOver(MaterialTheme.colorScheme.surface))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1)
    }
}

/** Horizontal segmented chips (NeriPlayer uses pill filters a lot). */
@Composable
fun <T> SegmentedRow(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    /**
     * 设置页的刷新档位有 6 个选项（关闭/1/2/3/5/10 秒），常规药丸会溢出到屏外被切一半；
     * compact 用 9dp 内边距 + labelMedium，6 个刚好一屏放下。
     */
    compact: Boolean = false,
) {
    Row(
        modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        options.forEach { opt ->
            val active = opt == selected
            Surface(
                shape = OsShapes.pill,
                color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                border = if (active) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                // **selectable 而不是 clickable**：M3 要求"一组互斥选项"对读屏报出选中态，

                // （全仓 selectable 此前 0 处）。视觉完全不变：selectable 只挂语义与点击。
                modifier = Modifier.selectable(selected = active, onClick = { onSelect(opt) }),
            ) {
                Text(
                    label(opt),
                    // tight enough that the five 榜单 filters fit one screen without scrolling
                    modifier = Modifier.padding(
                        horizontal = if (compact) 9.dp else 11.dp,
                        vertical = if (compact) 6.dp else 7.dp,
                    ),
                    style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
                    color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

/** Slim progress/emptiness placeholder that doesn't jump the layout. */
@Composable
fun SkeletonBlock(width: Dp? = null, height: Dp = 12.dp) {
    Box(
        Modifier
            .then(if (width != null) Modifier.width(width) else Modifier.fillMaxWidth())
            .height(height)
            .clip(OsShapes.badge)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
    )
}

/**
 * NeriPlayer-style pill search entry: a tappable fake field that opens the real search screen.
 * Using a fake field (not a TextField) keeps the list header scrollable and avoids focus stealing.
 */
@Composable
fun PillSearchBar(
    placeholder: String = "搜索股票、代码或拼音",
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier
            .fillMaxWidth()
            // 高度走令牌（OsMetrics.searchFieldHeight = 46dp）：原来由 padding(10dp)+14sp 行高推出 ~40dp，
            // 与设计文档写的 46dp 差 6dp，且改字号就跟着漂。固定高度后内部只做水平内边距。
            .height(OsMetrics.searchFieldHeight)
            .clip(OsShapes.pill)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable { onClick() }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("⌕", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 15.sp)
        Spacer(Modifier.width(8.dp))
        Text(
            placeholder,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 股票名旁的市场小标。刻意做得很轻：14dp 高、单字、低饱描边，
 * 因为它要出现在每一行上，抢眼就把行情数字压下去了。
 * 颜色按语义分：沪=蓝、深=青、北=紫、港=洋红、美=绿、期=琥珀、三板=灰。
 */
@Composable
fun MarketBadge(tag: String, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val c = when (tag) {
        "沪" -> Color(0xFF4C8DFF)
        "深" -> Color(0xFF21B6B0)
        "北" -> Color(0xFF9B7BF0)
        "港" -> Color(0xFFE0629B)
        "美" -> Color(0xFF39A46B)
        "期" -> Color(0xFFD79A2B)
        "指" -> Color(0xFF7C8794)
        else -> cs.onSurfaceVariant
    }
    // 对比度：浅色下这七种色直接当文字色只有 2.0–3.1:1（在 #ECEEF1 的浅底上等于看不清）。
    // 所以浅色把文字色往墨色压 51%（同时把底色抬到 22%，底和字的距离拉开），深色保持原色。
    // 字号也从 9.5sp 提到 10sp —— 9sp 是本项目的字下限。
    //
    // 为什么是 **0.51 而不是 0.45**：这七种色是**文字色**（判据 4.5:1，不是图形的 3:1）。
    // 压 45% 时「深」#21B6B0 实渲 4.09、「期」#D79A2B 实渲 4.11 —— 两个不达 AA。
    // 压 51% 后七色最小 4.62，色相一个不改（逐色改法也有：深→#186260、期→#71541F，同样 4.6 左右）。

    // （这里原先写的是「沪 2.55 / 深 2.04 / 指 2.89」，那三个数与源码色值对不上 —— 实测 on #ECEEF1
    //   是 2.75 / 2.16 / 3.14，偏差 +0.2~+0.25。注释里的死数字是下一轮审计误报的源头。）
    val dark = LocalOsDarkTheme.current
    val fg = if (dark) c else androidx.compose.ui.graphics.lerp(c, Color(0xFF0F1114), 0.51f)
    val bgAlpha = if (dark) 0.16f else 0.22f
    Box(
        modifier
            .height(15.dp)
            .defaultMinSize(minWidth = 15.dp)
            .clip(OsShapes.dot)
            .background(fg.copy(alpha = bgAlpha).compositeOver(cs.surface))
            .padding(horizontal = 3.5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            tag,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 11.sp),
            color = fg,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}


// ─────────────────────────────────────────────────────────────────────────────────────────────

// 固定高度 + Row(Center) + 单行，三者缺一就会出现「文字偏上 1–2dp」的观感。
// 任何新按钮/胶囊都必须用这里的三件套，禁止在页面里手搓 Box + Text。
// ─────────────────────────────────────────────────────────────────────────────────────────────
enum class OsButtonStyle { Filled, Tonal, Text }

@Composable
fun OsButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    style: OsButtonStyle = OsButtonStyle.Tonal,
    enabled: Boolean = true,
) {
    val cs = MaterialTheme.colorScheme
    val (bg, fg) = when (style) {
        OsButtonStyle.Filled -> cs.primary to cs.onPrimary
        OsButtonStyle.Tonal -> cs.secondaryContainer to cs.onSecondaryContainer
        OsButtonStyle.Text -> Color.Transparent to cs.primary
    }
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .height(40.dp)
            .clip(OsShapes.control)
            .background(if (enabled) bg else bg.copy(alpha = 0.38f))
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            .pressScale(interaction)
            .padding(horizontal = if (icon != null) 14.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        val ink = if (enabled) fg else fg.copy(alpha = 0.55f)
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = ink, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = ink,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun OsChip(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    leading: ImageVector? = null,
    // onClick 必须是最后一个参数：全站都用尾随 lambda `OsChip("九转", on) { … }` 调用，
    // 参数顺序一变，尾随 lambda 就落到 leading(ImageVector?) 上，报一堆类型不匹配。
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    // 半透明底必须先 compositeOver，否则 Skia 软件光栅会把它画成实色
    val bg = if (selected) cs.primary.copy(alpha = 0.12f).compositeOver(cs.surfaceContainerLow)
    else cs.surfaceContainerHigh
    val fg = if (selected) cs.primary else cs.onSurfaceVariant
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .height(28.dp)
            .clip(OsShapes.small)
            .background(bg)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .pressScale(interaction, pressedScale = 0.94f)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (leading != null) {
            Icon(leading, null, tint = fg, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = fg,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}


// ─────────────────────────────────────────────────────────────────────────────
// 底色骨架（`tools/background_check.py` 要求：页面不许自己 `.background(`，底色交给这里）
// ─────────────────────────────────────────────────────────────────────────────
//
// 这三个组件把"页面底色 / 横向边缘渐隐 / 涨跌渐变卡底"三种被 screen/** 反复手写的东西
// 收成唯一入口。它们出现的理由不是美观，而是**同一件事只能有一处实现**：
// 页面自己刷底色时，暗色/浅色、材质档位、渐变端点各写一套，必然出现"某一屏漏改"
// （background_check.py 模块头记的 136 处历史违规就是这么来的）。

/**
 * 页面根底色。
 *
 * - `solid`：整屏铺页面底色，用于**有滚动容器、要盖住底下的页面**（涨停天梯这类整屏列表）。
 * - `gradient`：涨跌方向渐变卡底（榜单首卡那种"这块是红的"语义），`OFF` 时退回 `solid`。
 *
 * 为什么不做成"自动判断"：底色是**语义**（这一屏是什么），不是样式。调用方自己说清楚，
 * 门才能查得出"这个页面到底铺了什么"。
 */
@Composable
fun ScreenBackdrop(
    modifier: Modifier = Modifier,
    tint: BackupTint = BackupTint.Solid,
    // 圆角必须由这里裁：`background(brush)` 只铺色、不裁形，迁移前调用方自己 `clip()` 过，
    // 迁移时漏掉就变成直角方块（discover 的 hero 卡实测 7.178% 像素回退）。
    shape: Shape? = null,
    content: @Composable BoxScopeAlias.() -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val base = when (tint) {
        BackupTint.Solid -> Modifier.background(cs.background)
        is BackupTint.UpDown -> {
            val c = when {
                tint.pct > 0 -> Pal.current.up
                tint.pct < -0.001 -> Pal.current.down
                else -> Pal.current.flat
            }
            Modifier.background(
                Brush.verticalGradient(listOf(c.copy(alpha = 0.20f), c.copy(alpha = 0.05f))),
            )
        }
    }
    val shaped = if (shape != null) modifier.clip(shape) else modifier
    Box(shaped.then(base)) { BoxScopeAlias.content() }
}

/** 页面根底色的几种形态。`UpDown` 的 `pct` 是**百分数**（同 `Quote.pct`），不是比例。 */
sealed interface BackupTint {
    data object Solid : BackupTint
    data class UpDown(val pct: Double) : BackupTint
}

/**
 * 横向滚动容器的边缘渐隐（左/右 28dp）。
 *
 * 为什么必须是组件而不是页面自己 `Brush.horizontalGradient`：渐隐的两个端点必须与
 * **页面底色**逐字相同（`colorScheme.background`），页面换肤/换底色档位时跟着一起变；
 * 写死在页面里就会出现"渐隐条比底色浅一档"这种只有对比像素才看得出的接缝。
 *
 * `side` 决定方向：`Start` = 底色 → 透明（左边滚过去后盖住被硬切的半个 chip），
 * `End` = 透明 → 底色。
 *
 * ## 它是**叠层**，不参与父级测量（2026-12-27 修）
 * 原来这里是 `Box(modifier.width(width).fillMaxHeight().background(brush))`：`fillMaxHeight()`
 * 取的是**父级最大高度**，于是同一个组件在两种父级里表现完全不同 ——
 *  - 父级有界（`Box(height(92.dp))`）：遮罩铺 92dp，对；
 *  - 父级**无界**（放在 `LazyColumn` 的 `item` 里，`maxHeight = Infinity`，发现页热榜 /
 *    转债快捷筛选 / [ScrollChipRow] 都是这个形态）：`fillMaxHeight()` 拿不到有界值，遮罩退化成
 *    **0 高**，那 28dp 渐隐一个像素都没画；一旦父级又被别的东西撑到整屏，它还会把同级
 *    `weight(1f)` 的兄弟挤成 0（资讯页正文就是这么没的，`NewsScreen` 已单独改成父级定高）。
 * 现在改用 `matchParentSize()`：节点尺寸在**父级量完之后**才由父级尺寸定，自己不参与父级测量，
 * 所以"行有多高，渐隐就多高"，既不会 0 高，也不会把父级/兄弟撑变形。
 * 渐变只在 28dp 带里铺（`drawBehind` 里按带的两端算 `startX/endX`），带外不盖任何东西。
 *
 * 注意 `matchParentSize()` 在 modifier 链里的**位置**：它必须排在调用方 `modifier` 之前。
 * `align(…)` 与它都是"父数据修饰符"，而这个版本的实现是 `modifyParentData` 直接返回自己、
 * 不合并上游，链上只留一个；调用方都传 `Modifier.align(CenterEnd)`，排在后面就把
 * matchParentSize 顶掉、遮罩又变成 0 高（第一版实测四臂全 0px）。
 *
 * 因此本组件必须在 `Box` 里用（是 `BoxScope` 扩展）；调用方**不需要**再给高度，
 * 也不该为了"让它画出来"去写死 chip 的高度。
 */
@Composable
fun BoxScope.EdgeFade(
    side: EdgeSide,
    modifier: Modifier = Modifier,
    width: Dp = 28.dp,
) {
    val bg = MaterialTheme.colorScheme.background
    val colors = when (side) {
        EdgeSide.Start -> listOf(bg, Color.Transparent)
        EdgeSide.End -> listOf(Color.Transparent, bg)
    }
    Box(
        // 顺序陷阱（2026-12-27 第二版）：`matchParentSize()` **必须排在调用方 modifier 之前**。
        // Compose 1.6.11 的 `BoxChildDataNode.modifyParentData` 直接 `return this`、不合并父数据，
        // 父数据只认链上被命中的那一个节点；调用方普遍传 `Modifier.align(...)`（同样是父数据节点），
        // 一旦它排在 matchParentSize 之后就会把它顶掉，遮罩退回"按子约束自量"——无界父级下仍是
        // 0 高（第一版就这么红的：四臂全 0px，连原本能铺 264px 的 A4 也退化成 0）。
        // 实测证据：`preview/build/edge-fade-paint.txt` 19:53:30 那次 pass=0 fail=4。
        Modifier
            .matchParentSize()
            .then(modifier)
            .drawBehind {
                // `width` 是渐隐带宽（Dp），`size` 是父级尺寸：DrawScope 本身是 Density，直接 toPx。
                val band = width.toPx()
                val startX = if (side == EdgeSide.Start) 0f else (size.width - band).coerceAtLeast(0f)
                val endX = (startX + band).coerceAtMost(size.width)
                if (endX <= startX) return@drawBehind
                drawRect(
                    brush = Brush.horizontalGradient(colors, startX = startX, endX = endX),
                    topLeft = Offset(startX, 0f),
                    size = Size(endX - startX, size.height),
                )
            },
    )
}

/** [EdgeFade] 的方向。 */
enum class EdgeSide { Start, End }
