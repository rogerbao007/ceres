package com.ceres.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.OsShapes


internal enum class ProblemKind {

    NETWORK,

    /** 源在限流/冷却/排队：等一会儿自己会好。 */
    THROTTLED,


    DISABLED,

    /** 该源/该市场根本不提供这项数据：等多久都不会有。 */
    CAPABILITY,

    /** 请求成功但结果为空：确实没有数据（停牌、新上市未满周期、空榜单）。 */
    EMPTY,

    /** 归类不出来：原样展示数据层的话。 */
    UNKNOWN,
}

/**
 * 一条可展示的问题。
 *
 * @param title 一句话结论（不出现"数据源暂时不可用"这种把所有情况揉在一起的措辞）
 * @param hint 可做的事，或数据层给出的补充说明
 * @param retrySeconds 数据层话里带的等待秒数（「冷却中 12s」→ 12），null = 没提到
 */
internal data class Problem(
    val kind: ProblemKind,
    val title: String,
    val hint: String?,
    val retrySeconds: Int?,
    val raw: String,
)

/** 从数据层的话里抠「还要等几秒」（冷却中 12s / 等待 12 秒 / retry after 12s）。 */
private val WAIT_RE = Regex("(\\d{1,4})\\s*(?:s\\b|秒|sec)", RegexOption.IGNORE_CASE)

private fun waitSecondsOf(raw: String): Int? =
    WAIT_RE.find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()

/**
 * 把数据层的一句话归类。
 *
 * @param what 取的是什么（"行情"/"K 线"/"成分股"），只用于标题里点名，不影响分类
 */
internal fun classifyProblem(raw: String?, what: String = "数据"): Problem {
    val msg = raw?.trim().orEmpty()
    if (msg.isEmpty()) {
        return Problem(ProblemKind.EMPTY, "没有$what", "这一项数据层确实没有内容（不是失败）", null, msg)
    }
    val wait = waitSecondsOf(msg)
    // 顺序有讲究：先认「被闸门挡住」（这类话里同时含"不可达"，早判会误归类成网络问题）
    val throttleHints = listOf("冷却", "限流", "拒发", "排队", "退避", "429", "too many", "too_many")
    val disabledHints = listOf("已停用", "被停用", "已关闭", "未启用", "已禁用", "disabled")
    // 「数据面」措辞：源确实答了，但给的是**上一场/上一交易日**的东西。
    // 以前这类话落进 netHints（"解析失败"/"connect" 之类），于是 AAPL 收盘后的画面变成

    val dataHints = listOf(
        "上一场", "上一交易日", "上一个交易日", "只给到", "只到", "不作为今天", "非当日",
        "不属于当前这一场", "没有当日", "没有今天", "当日无", "只回了最新价",
    )


    val noReplyHints = listOf("无回包", "没回包", "没响应", "没有响应", "waf", "回包无法解析", "解析出 0 点", "回包为空")
    val netHints = listOf(
        "超时", "不可达", "无法连接", "连接失败", "网络失败", "网络不通", "解析失败",
        "timeout", "timed out", "unknownhost", "unable to resolve", "connect", "network",
        "socket", "ssl", "handshake",
    )
    val capHints = listOf(
        "不支持", "无此接口", "不提供", "未配置", "not support", "unsupported",
        "该市场暂不提供", "没有评价标签", "不认这个",
        // 「未接入」= 契约默认体（`Model.kt` 的 `Result.Err("当前数据实现未接入…")`）。
        // 不认它就会被归到 UNKNOWN，于是**内部术语被原样印上屏**，还会配一个永远不会成功的
        // 「重试」（2026-12-11 读图审计：连板天梯整页就是这句话 + 一个重试按钮）。
        "未接入", "数据实现",
    )
    val emptyHints = listOf(
        "为空", "没有返回", "无数据", "没有数据", "解析后为空", "没有条目", "没有找到",
        "暂无", "empty", "no data",
    )
    val lower = msg.lowercase()
    fun hits(list: List<String>) = list.any { msg.contains(it) || lower.contains(it) }

    return when {
        hits(throttleHints) -> Problem(
            ProblemKind.THROTTLED,
            "数据源在限流，稍等自动恢复",
            buildString {
                append("这条腿正在冷却，页面会按刷新间隔自己重试")
                if (wait != null) append("（约 $wait 秒后）")
            },
            wait,
            msg,
        )
        hits(disabledHints) -> Problem(
            ProblemKind.DISABLED,
            "这个数据源已被停用",
            "到「设置 → 数据源」把它重新打开，或换一个源；停用期间不会自动恢复",
            wait,
            msg,
        )
        hits(dataHints) -> Problem(
            ProblemKind.CAPABILITY,
            "这个源没有当日的$what",
            "源答了，但给的是上一场／上一交易日的数据（见下方原文）。重试结果一样，页面会按刷新间隔自己再取一次",
            wait,
            msg,
        )
        hits(noReplyHints) -> Problem(
            ProblemKind.THROTTLED,
            "数据源这次没有回包",
            "这不是你的网络问题：源没给内容（可能被它的防火墙拦了）。页面会按刷新间隔自己再试；一直这样就换个源",
            wait,
            msg,
        )
        hits(capHints) -> Problem(
            ProblemKind.CAPABILITY,
            // 「暂无」是时间性断言（现在没有、待会有），而正文说的是"等都不会变"——同一张卡自相矛盾。
            // 这条分支覆盖板块/大类、成分股、资金流等所有"未接入"站点，标题必须说"取不到"（r5m-01）。
            "${what}取不到",
            "这一项当前取不到：要么源本来不提供，要么我们还没接上——两种情况等都不会变，不是网络问题（重试没用）",
            wait,
            msg,
        )
        hits(netHints) -> Problem(
            ProblemKind.NETWORK,
            "网络连不上$what",
            "检查 Wi-Fi / 移动网络；代理、VPN、省电模式也可能拦掉行情接口。稍后会自动重试",
            wait,
            msg,
        )
        hits(emptyHints) -> Problem(
            ProblemKind.EMPTY,
            "${what}确实为空",
            "请求成功了但没有内容（停牌、新上市未满一个周期、或该榜单当日为空）",
            wait,
            msg,
        )
        else -> Problem(ProblemKind.UNKNOWN, "取不到$what", msg, wait, msg)
    }
}

/**
 * 问题行：结论 + 可做的事 + 重试。
 *
 * 三种情况给三个不同的结论（[classifyProblem]），`raw` 只在「归类不出来」时作为第二行原文展示 ——
 * 归类成功时原文收进 hint 末尾的括号里（要短），避免刷屏。
 */
/**
 * 「重试」值不值得给：抽成函数是为了**探针能断言 UI 实际用的那条判据**，
 * 而不是我在测试里另写一遍"应该不给重试"。
 *
 * 能力（源本来就不给这一项）与空态（请求成功但确实为空）按了还是同一句话，不给按钮；
 * 限流、网络、停用、归类不出来会变，给。
 */
internal fun retryWorthwhile(kind: ProblemKind): Boolean =
    kind != ProblemKind.CAPABILITY && kind != ProblemKind.EMPTY

@Composable
internal fun ProblemRow(
    problem: Problem,
    onRetry: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val pal = Pal.current
    val meta = MaterialTheme.colorScheme.onSurfaceVariant
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {

        androidx.compose.foundation.layout.Box(
            Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(if (problem.kind == ProblemKind.THROTTLED) pal.accent else meta.copy(alpha = 0.5f)),
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                problem.title,
                style = MaterialTheme.typography.labelMedium,
                color = meta,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val hint = problem.hint
            // hint 与标题/原文同句时不重复印：数据层常常把「一句中文原因」既当 message 又当 detail，
            // 失败态于是同一行字出现两遍（视觉审计 P0-5 的"重复两遍"就是它）。
            val dup = hint != null && (
                hint.trim() == problem.title.trim() ||
                    (problem.kind == ProblemKind.UNKNOWN && hint.trim() == problem.raw.trim())
                )
            if (!hint.isNullOrBlank() && !dup) {
                Text(
                    hint,
                    style = MaterialTheme.typography.labelSmall,
                    color = meta.copy(alpha = 0.75f),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (problem.kind == ProblemKind.UNKNOWN && problem.raw.isNotBlank() && problem.raw.trim() != problem.title.trim()) {
                Text(
                    problem.raw,
                    style = MaterialTheme.typography.labelSmall,
                    color = meta.copy(alpha = 0.6f),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        // 能力/空态不给「重试」：源本来就不给这一项、或请求成功但确实为空，按一次只会得到同一个结果。
        // 「重试」只在真会变的情况出现（限流、网络、归类不出来）。
        if (onRetry != null && retryWorthwhile(problem.kind)) {
            Spacer(Modifier.width(10.dp))
            Text(
                "重试",
                style = MaterialTheme.typography.labelMedium,
                color = pal.accent,
                maxLines = 1,
                modifier = Modifier
                    .clip(OsShapes.pill)
                    // 同 WebContent 的说明：alpha 必须 compositeOver 压成不透明，
                    // 否则 skiko 软件光栅把 14% 强调色画成实心蓝，"重试"看起来像主按钮。
                    .background(pal.accent.copy(alpha = 0.14f).compositeOver(MaterialTheme.colorScheme.surface))
                    .clickable(onClick = onRetry)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }
}

/** 空态（请求成功但没内容）用的一句话标题，供还会画别的东西的空块复用。 */
internal fun emptyTitle(what: String): String = "${what}确实为空"

/** 空态的一句话说明：为什么没有 + 能做什么。 */
internal fun emptyHint(what: String, why: String? = null): String =
    why ?: "请求成功了但没有内容（停牌、新上市未满一个周期，或该榜单当日为空）"



internal fun isTdxBoardCode(code: String?): Boolean {
    val digits = code?.substringAfterLast('.')?.trim().orEmpty()
    if (digits.length != 6 || digits.any { !it.isDigit() }) return false
    return digits.startsWith("88") || digits.startsWith("99")
}

/**
 * 板块 → 成分股取不到时该说哪句话（纯函数，无副作用）。
 *
 * @param boardCode 板块主键（可能是东财 BK、新浪 new_/gn_、通达信 88xxxx）
 * @param rawErr 数据层给的原文（成功但为空时传 null）
 */
internal fun boardConstituentsProblem(
    boardCode: String?,
    rawErr: String?,
    what: String = "成分股",
): Problem {
    if (isTdxBoardCode(boardCode)) {
        return Problem(
            ProblemKind.CAPABILITY,
            "这个源没有$what",
            "通达信板块不含成分股（只有板块自身的涨跌与成交）。换一个东财或新浪的板块进去看，或直接搜股票名",
            null,
            rawErr.orEmpty(),
        )
    }
    // 非通达信板块：有错误按错误归类；成功但为空才是「确实为空」
    if (!rawErr.isNullOrBlank()) return classifyProblem(rawErr, what)
    return Problem(
        ProblemKind.EMPTY,
        "${what}确实为空",
        "请求成功了但这个板块没有返回股票（板块刚建、已摘牌，或该源当日没给清单）",
        null,
        "",
    )
}


const val BOND_MISSING = "—（缺数据）"


private val ADVICE_WORDS = listOf("买入", "卖出", "建议持有", "推荐买入", "可买", "加仓", "减仓", "建仓")

/**
 * 卡片文案里有没有"给操作建议"的词。
 *
 * 关键：**先剔掉否定句再查**。像「不是买入建议」「不代表推荐买入」这种自我否定的句子
 * 本身是合规声明，直接按关键词查会把它自己判成违规（第一次写这块就踩过）。
 */
fun hasAdviceWord(text: String): Boolean {
    val stripped = text
        .replace(Regex("(不是|并非|不代表|不等同于|不构成)[^。；，,;]{0,12}(买入|卖出|建议持有|推荐买入|可买|加仓|减仓|建仓)"), "")
        .replace(Regex("无(买入|卖出)建议"), "")
    return ADVICE_WORDS.any { stripped.contains(it) }
}
