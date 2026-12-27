package com.ceres.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.Pal

/**
 * 等宽预览块（日志片段、备份 JSON 前几行、诊断文本）。
 *
 * ## 为什么必须是一个组件而不是页面里就写 `.background(`
 * `tools/arch-check.sh` 有一条"页面出现裸 `.background(`"的门（底色交给骨架组件）。
 * 2026-12-09 它抓到两处新增：`SettingsBackup.kt:172`（备份格式预览）与
 * `SettingsStorage.kt:194`（配额胶囊）。前者是真的"同一类东西又写了一遍"，本组件就是为它抽的；
 * 后者是胶囊（已有 `OsChip`），改用 `OsChip` 而不是包一层新组件 —— 见下面 [QuotaChip] 的说明。
 *
 * 抽这一个而不是抄三份，理由是这四件事必须一起对：等宽字体、`labelSmall`、半透明底
 * （**必须 `compositeOver`**，Skia 软件光栅会把裸半透明画成实色）、圆角与内边距。
 * 分开写就会出现"设置页 8dp、诊断页 6dp"这种没人会逐页比对的漂移。
 *
 * @param text 要显示的原文；多行直接用 `\n`，本组件不折行也不截断（截断由调用方决定，
 *             因为"截到第几行"是**语义**不是样式）。
 */
@Composable
fun MonoBlock(
    text: String,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
) {
    val cs = MaterialTheme.colorScheme
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        fontFamily = FontFamily.Monospace,
        color = cs.onSurfaceVariant,
        maxLines = maxLines,
        modifier = modifier
            .fillMaxWidth()
            .clip(OsShapes.thumb)
            .background(cs.surfaceContainerHigh.copy(alpha = 0.5f).compositeOver(cs.surfaceContainerLow))
            .padding(8.dp),
    )
}

/**
 * 配额胶囊（`自动` / `512M` / `1G` 这种）。
 *
 * 为什么不复用 [OsChip]：`OsChip` 固定 `height(28.dp)` + `OsShapes.small` + 选中色 `alpha 0.12`，
 * 而配额胶囊是 `pill` 形状、`14/7dp` 内边距、选中 `alpha 0.18`，且**必须有一条
 * "自动档生效时固定档位一个都不高亮"的三态语义**（`active: Boolean` 由调用方算好）。
 * 参数语义不同、几何也不同，硬套 `OsChip` 会改掉视觉；
 * 所以这里只承担"底色由组件给、页面不写 `.background(`"这一条。
 *
 * @param active 是否高亮。调用方负责算："自动"档看 `cacheQuotaAuto`；固定档看
 *               `autoQuota != true && 当前配额 == 本档`（两个都亮就是界面在说谎）。
 */
@Composable
internal fun QuotaChip(
    text: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val pal = Pal.current
    val bg = if (active) pal.accent.copy(alpha = 0.18f).compositeOver(cs.surfaceContainerLow)
    else cs.surfaceContainerHigh
    Box(
        modifier
            .clip(OsShapes.pill)
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge,
            color = if (active) pal.accent else cs.onSurfaceVariant,
            maxLines = 1,
        )
    }
}
