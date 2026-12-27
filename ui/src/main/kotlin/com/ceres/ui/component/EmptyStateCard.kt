package com.ceres.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.Pal


@Composable
internal fun EmptyStateCard(
    title: String,
    modifier: Modifier = Modifier,
    /** 多条原因（一页多块失败时逐块列）；不给就只印标题。 */
    problems: List<Problem> = emptyList(),
    /** 单条补充说明（没有结构化原因时用）。 */
    hint: String? = null,
    /** 主操作：默认渲染成「重试」按钮；传 null 表示这件事重试也没用（能力缺失/确实为空）。 */
    onRetry: (() -> Unit)? = null,
    retryLabel: String = "重试",
    /** 替代出口（换板块、换源、去设置…），横排自动换行由调用方决定。 */
    actions: (@Composable RowScope.() -> Unit)? = null,
    footnote: String? = null,
    /** 紧凑版（嵌在卡片里的小块用）：标题用 labelLarge、少留白。 */
    compact: Boolean = false,
) {
    val pal = Pal.current
    val meta = MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = if (compact) 4.dp else 20.dp, vertical = if (compact) 8.dp else 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
    ) {
        Text(
            title,
            style = if (compact) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        // 原因行：块名 + 原因，verdict 用数据层归类过的话术（不在这里编"暂时不可用"）
        if (problems.isNotEmpty()) {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalAlignment = Alignment.Start,
            ) {
                problems.forEach { p ->
                    Column {
                        Text(
                            "· ${p.title}",
                            style = MaterialTheme.typography.labelMedium,
                            color = meta,
                        )
                        val why = p.hint
                        val dup = why != null && why.trim() == p.title.trim()
                        if (!why.isNullOrBlank() && !dup) {
                            Text(
                                "  $why",
                                style = MaterialTheme.typography.labelSmall,
                                color = meta.copy(alpha = 0.75f),
                            )
                        }
                    }
                }
            }
        } else if (!hint.isNullOrBlank()) {
            Text(
                hint,
                style = MaterialTheme.typography.labelMedium,
                color = meta,
                textAlign = TextAlign.Center,
            )
        }
        if (onRetry != null || actions != null) {
            // ui-size-ok: 2dp 是标题与说明之间的光学间距（与 SectionHeader 同一档），无令牌
            Spacer(Modifier.height(2.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onRetry != null) {
                    Text(
                        retryLabel,
                        style = MaterialTheme.typography.labelLarge,
                        color = pal.accent,
                        maxLines = 1,
                        modifier = Modifier
                            .clip(OsShapes.pill)
                            // 与 ProblemRow 同一坑：alpha 必须 compositeOver 压成不透明，
                            // 否则 skiko 软件光栅把 14% 强调色画成实心蓝，看起来像主按钮。
                            .background(
                                pal.accent.copy(alpha = 0.14f).compositeOver(MaterialTheme.colorScheme.surface),
                            )
                            .clickable(onClick = onRetry)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
                actions?.invoke(this)
            }
        }
        if (!footnote.isNullOrBlank()) {
            // ui-size-ok: 2dp 是标题与说明之间的光学间距（与 SectionHeader 同一档），无令牌
            Spacer(Modifier.height(2.dp))
            Text(
                footnote,
                style = MaterialTheme.typography.labelSmall,
                color = meta.copy(alpha = 0.6f),
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** 单块失败：把 [classifyProblem] 的结果直接摆成一句 + 一个有条件的重试。 */
@Composable
internal fun ProblemCard(
    problem: Problem,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null,
    footnote: String? = null,
) {
    EmptyStateCard(
        title = problem.title,
        modifier = modifier,
        hint = problem.hint,
        onRetry = onRetry?.takeIf { retryWorthwhile(problem.kind) },
        footnote = footnote,
    )
}
