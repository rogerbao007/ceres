package com.ceres.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Functions
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.ui.theme.AppTheme
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsSpacing
import com.ceres.ui.theme.pressScale
import com.ceres.ui.theme.Pal



enum class CapabilityKind { MISSING, PARTIAL, PROXY, DERIVED }

@Composable
fun CapabilityNote(
    title: String,
    detail: String,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    kind: CapabilityKind = CapabilityKind.MISSING,
) {
    val cs = MaterialTheme.colorScheme
    val accent = Pal.current.accent
    // accent 12% 直接当底会被 skiko 画成实色（老坑），先 compositeOver 成不透明色
    val iconWell = accent.copy(alpha = 0.12f).compositeOver(cs.surfaceContainerLow)
    val hairline = cs.outlineVariant

    Row(
        modifier
            .fillMaxWidth()
            .clip(OsShapes.card)
            .background(cs.surfaceContainerLow)
            .then(
                when {
                    compact -> Modifier
                    // 代理/推算：边框更淡（区分"这不是源给的数"，但不用颜色——颜色会被读成涨跌）
                    kind == CapabilityKind.PROXY || kind == CapabilityKind.DERIVED ->
                        Modifier.border(1.dp, hairline.copy(alpha = 0.5f).compositeOver(cs.surfaceContainerLow), OsShapes.card)
                    else -> Modifier.border(1.dp, hairline, OsShapes.card)
                }
            )
            .padding(
                horizontal = if (compact) OsSpacing.s else OsSpacing.m,
                vertical = if (compact) OsSpacing.s else OsSpacing.m,
            ),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier.size(28.dp).clip(CircleShape).background(iconWell),
            contentAlignment = Alignment.Center,
        ) {
            // MISSING 用 Info（"这一项没有"），其余三态用 Functions（"这是换算/代理出来的"）。
            val icon = if (kind == CapabilityKind.MISSING) Icons.Outlined.Info else Icons.Outlined.Functions
            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(16.dp))
        }
        Spacer(Modifier.width(OsSpacing.s))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.Medium,
                color = cs.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                detail,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = cs.onSurfaceVariant,
            )
            if (actionLabel != null && onAction != null) {
                Spacer(Modifier.height(OsSpacing.xs))
                // 动作是"文字按钮"而不是 InlineTextButton：高度 32dp、左右 -8dp 补偿，

                Box(
                    Modifier
                        .height(32.dp)
                        .clip(OsShapes.chip)
                        .pressScale()
                        .clickable(onClick = onAction)
                        .padding(horizontal = OsSpacing.xxs),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        actionLabel,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = accent,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}


/**
 * 预览样张（`./tools/shot.sh capnote` / `light-capnote`）：三类真实文案各一条，
 * 外加一条"看起来像错误但其实是能力缺失"的对照，证明两者不混。
 */
@Composable
fun CapabilityNoteDemo(dark: Boolean) {
    // 预览里外层永远是 CeresTheme(默认深色)，浅色样张必须自己再套一层，否则两张图逐字节相同
    AppTheme(darkTheme = dark) { CapabilityNoteDemoBody() }
}

@Composable
private fun CapabilityNoteDemoBody() {
    val cs = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxWidth()
            .background(cs.background)
            .padding(OsSpacing.pageHorizontal, OsSpacing.l),
        verticalArrangement = Arrangement.spacedBy(OsSpacing.s),
    ) {
        Text(
            "能力说明卡 CapabilityNote",
            fontSize = 20.sp,
            fontWeight = FontWeight.SemiBold,
            color = cs.onSurface,
        )
        Text(
            "用于「免费通道确实没有这一项」；与失败态（红/琥珀 + 重试）分开。",
            fontSize = 12.sp,
            color = cs.onSurfaceVariant,
        )
        Spacer(Modifier.height(OsSpacing.s))

        CapabilityNote(
            title = "该市场不提供板块与资金流",
            detail = "港股/美股免费通道只给报价与 K 线，板块划分和主力资金需要付费接口。页面其余部分正常。",
        )
        CapabilityNote(
            title = "该市场不提供五档盘口",
            detail = "A 股盘口来自交易所快照；港美与期货没有等价数据，逐笔成交同样只有 A 股有。",
        )
        CapabilityNote(
            title = "基金只提供净值与持仓，没有实时涨跌",
            detail = "场外基金每日更新一次净值，持仓来自最新季报，可能滞后一个季度；想要盘中估值请在设置里打开「基金估值」。",
            actionLabel = "去设置",
            onAction = {},
        )

        Spacer(Modifier.height(OsSpacing.m))
        Text("对照：失败态（不属于本组件）", fontSize = 12.sp, color = cs.onSurfaceVariant)
        Box(
            Modifier
                .fillMaxWidth()
                .clip(OsShapes.card)
                .background(Color(0xFF8A5A00).copy(alpha = 0.12f).compositeOver(cs.surfaceContainerLow))
                .padding(OsSpacing.m),
        ) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(
                    Icons.Outlined.Info,
                    contentDescription = null,
                    tint = Color(0xFF8A5A00),
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(OsSpacing.s))
                Column {
                    Text("技术失败：行情服务没有响应", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = cs.onSurface)
                    Text(
                        "可以重试；重试仍失败请检查网络。",
                        fontSize = 12.sp,
                        color = cs.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
