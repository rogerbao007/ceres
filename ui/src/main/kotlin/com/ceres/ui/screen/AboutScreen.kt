package com.ceres.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.Image
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.ui.AppState
import com.ceres.ui.component.AppMark
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.SectionHeader
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsMetrics


@Composable
fun AboutScreen(state: AppState, avatar: ImageBitmap? = null) {
    val pal = Pal.current
    Column(Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.stack.size > 1) {
                IconButton(onClick = { state.back() }) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "返回",
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
            } else {
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f)) {
                Text("关于", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(
                    "谷神星 Ceres · $APP_VERSION",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            item {
                OsCard(Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // 与「我的」页身份卡、桌面图标、开屏页同一套标记（热力图 + 白折线 + 金点），
                        // 不再用「谷」字方块——四处必须认出是同一个 App。
                        Box(
                            Modifier
                                .size(52.dp)
                                .clip(OsShapes.card)
                                .background(Color(0xFF0B0C0E)),
                            contentAlignment = Alignment.Center,
                        ) {
                            AppMark(Modifier.size(44.dp))
                        }
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text("谷神星", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "代号 Ceres · 版本 $APP_VERSION",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Text(
                        // 「全部免费、无需 token」与下方数据来源表里的同花顺自相矛盾（R1-D d-5）：
                        // 同花顺是 `LegTier.KEY`、`needsKey = true`（`gate/SourceSpec.kt` 的 HITHINK），
                        // 没配 Key 时这条腿不可用。财联社等其余腿确实免 Key，所以要分开说。
                        // 腿表逐条对齐代码（UI 审计 UI-B-005）：原来把资讯写成"东财/腾讯/新浪/财联社"四家，
                        // 实际资讯只有两条腿——**个股资讯仅东方财富**（`HybridRepository.kt:3127`），
                        // **全市场快讯是东财 newsapi → 财联社 telegraph**（`:3128`）；腾讯是备用快照/分时的腿，

                        "面向 A 股 / 港股 / 美股 / 期货的行情与量化研究客户端：实时报价走通达信二进制行情" +
                            "（毫秒级增量刷新）；榜单、板块与资金流走东方财富 / 新浪；腾讯做备用快照与分时；" +
                            "资讯里个股只有东方财富一条腿，全市场快讯是东方财富 + 财联社两条腿。" +
                            "以上都不需要 token；同花顺的 K 线/分时兜底需要自备 API Key（不配也能用，只是少一条腿）。" +
                            "行情与财报落到本地库，冷启动先显示上次数据再刷新。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 19.sp,
                    )
                }
            }

            item {
                Column {
                    SectionHeader("作者")
                    OsCard(Modifier.fillMaxWidth()) {
                        // 作者头像：由平台层解码后注入（Android 读 assets，桌面预览读本地文件），
                        // 共享 UI 里不做平台判断。没有头像时退回原来的字面行，不留空框。
                        if (avatar != null) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Image(
                                    bitmap = avatar,
                                    contentDescription = "作者头像",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(52.dp)
                                        .clip(OsShapes.card)
                                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                                        // 浅色主题下头像是白底图，白底压白卡会糊成一片 → 补一圈 hairline
                                        .border(
                                            1.dp,
                                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
                                            OsShapes.card,
                                        ),
                                )
                                Spacer(Modifier.width(12.dp))
                                Column {
                                    Text(
                                        "Ceres Contributors",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        "设计与开发",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Spacer(Modifier.height(14.dp))
                        }
                        val uri = androidx.compose.ui.platform.LocalUriHandler.current
                        val failed = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                        val projectUrl = "https://github.com/rogerbao007/ceres"
                        InfoLine("项目", "谷神星 Ceres · GitHub ↗", pal.accent,
                            Modifier.fillMaxWidth().clickable(onClickLabel = "打开 GitHub 仓库") {
                                failed.value = runCatching { uri.openUri(projectUrl) }.isFailure
                            }.padding(vertical = 6.dp))
                        if (failed.value) androidx.compose.foundation.text.selection.SelectionContainer {
                            Text(projectUrl, style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(Modifier.height(10.dp))
                        if (avatar == null) {
                            InfoLine("作者", "Ceres Contributors", MaterialTheme.colorScheme.onSurface)
                            Spacer(Modifier.height(10.dp))
                        }
                        InfoLine("开源", "本项目以 AGPL-3.0 协议开源", MaterialTheme.colorScheme.onSurface)
                        Spacer(Modifier.height(10.dp))
                        // 字体一行只说用了什么字：字重档位、内嵌了几款字形都是实现细节，

                        InfoLine("字体", "MiSans", MaterialTheme.colorScheme.onSurface)
                    }
                }
            }





            item {
                Column {
                    SectionHeader("数据来源")
                    OsCard(Modifier.fillMaxWidth()) {
                        listOf(
                            "通达信" to "实时报价 / 五档 / 分时 / K 线 / 逐笔 / 资金流",
                            "东方财富" to "板块、榜单、资讯、资金流、可转债列表",
                            "腾讯行情" to "备用快照与分时（GBK 编码）",
                            "新浪财经" to "行业板块、成分股、大盘统计",
                            // 财联社腿此前**漏列**（UI 审计 UI-B-005）：它是全市场快讯的第二条腿，
                            // 有 spec、在跑，只是没有分页能力（翻页仍只有东财支持）。
                            "财联社" to "全市场快讯（资讯第二腿，不分页）",
                            "同花顺" to "第三级兜底 K 线与分时（需 API Key，未配则此腿不可用）",
                        ).forEachIndexed { i, (n, d) ->
                            if (i > 0) Spacer(Modifier.height(9.dp))
                            Row {
                                Text(
                                    n,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.width(72.dp),
                                )
                                Text(
                                    d,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }

            item {
                Text(
                    "行情数据仅供研究参考，不构成投资建议。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String, valueColor: androidx.compose.ui.graphics.Color, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(72.dp),
        )
        Text(
            value,
            style = MaterialTheme.typography.labelMedium,
            color = valueColor,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f),
        )
    }
}

// `APP_VERSION` / `APP_VERSION_CODE` 由 Gradle 从仓库根 `version.properties` 生成
// （见 app/build.gradle.kts 与 preview/build.gradle.kts 的 generateAppVersionSource）。
//
// 2026-12-04 修：这两行以前是写死的 `internal const val APP_VERSION = "2.1.2 Beta"`，
// 于是 2.1.3 到 2.1.7 连出五个包，「我的」页始终显示 2.1.2 —— 不是编译错、不会红，
// 属于"看着对但一直在说假话"。现在只有一个来源，改版本号只需动 version.properties。
