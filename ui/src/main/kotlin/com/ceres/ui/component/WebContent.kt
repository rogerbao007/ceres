package com.ceres.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.OsShapes

/**
 * WebView 的**注入点**。
 *
 * ui 模块必须能在 Compose Desktop 上编译（截图/视觉核校全靠它），所以这里不能出现任何
 * `android.*`。做法：ui 侧只声明接口，真正的 WebView 由 app 模块实现，
 * `WebContentRegistry.host` 在 `setContent` 之前被赋值；AWT/Skia 预览里 host 为 null，
 * WebContent 就退回一张占位卡片（截图里也是这张）。
 *
 * 返回类型故意是 `Any`：宿主要交回的是一个 `@Composable () -> Unit`，但那是个
 * 带注解的函数类型，写进接口会让两边都要 import 同样的注解——装箱成 Any，
 * 只有 WebContent 内部做一次 cast，其余代码都干净。
 */
interface WebContentHost {
    /**
     * 返回 `@Composable () -> Unit`（装箱为 Any）。实现方负责 WebView 的创建与 destroy()。
     *
     * @param readingMode 见 [WebContent] 的同名参数。
     * @param reloadToken 变一次就让宿主重载当前页（工具条的「刷新」用），不重建 WebView。
     */
    fun build(url: String, readingMode: Boolean, reloadToken: Int): Any
}

/** 全进程单例。**必须在 setContent 之前赋值**（否则首帧会先渲染占位卡片再切真 WebView）。 */
object WebContentRegistry {
    var host: WebContentHost? = null
}


@Composable
fun WebContent(
    url: String,
    modifier: Modifier = Modifier,
    readingMode: Boolean = true,
    reloadToken: Int = 0,
    onClose: () -> Unit,
) {
    val host = WebContentRegistry.host
    if (host == null || url.isBlank()) {
        WebContentPlaceholder(url = url, modifier = modifier, readingMode = readingMode, onClose = onClose)
        return
    }
    // cast 一次，remember 住：避免每次重组都让宿主重新创建 WebView
    @Suppress("UNCHECKED_CAST")
    val render = remember(url, host, readingMode, reloadToken) {
        host.build(url, readingMode, reloadToken) as (@Composable () -> Unit)
    }
    Box(modifier.fillMaxSize()) { render() }
}


@Composable
private fun WebContentPlaceholder(
    url: String,
    modifier: Modifier = Modifier,
    readingMode: Boolean = true,
    onClose: () -> Unit,
) {
    val pal = Pal.current
    Box(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceContainerLowest),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.padding(horizontal = 32.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {


            // Common.kt 的 Tag()/MarketBadge 已按这个写法修过）。图标块是 12% 强调色，
            // 不修就会变成一块实心蓝方块。
            val iconChip = pal.accent
                .copy(alpha = 0.12f)
                .compositeOver(MaterialTheme.colorScheme.surfaceContainerLowest)
            Box(
                Modifier
                    .size(64.dp)
                    .background(iconChip, OsShapes.group),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.Language,
                    contentDescription = null,
                    tint = pal.accent,
                    modifier = Modifier.size(28.dp),
                )
            }
            Spacer(Modifier.height(18.dp))
            Text(
                when {
                    url.isBlank() -> "这条资讯没有原文链接"
                    // 交互页（登录/授权）在预览里就是渲染不了，直说，别拿占位卡片冒充网页
                    !readingMode -> "预览无法渲染网页"
                    else -> "资讯详情需在 Android 上查看"
                },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                when {
                    url.isBlank() -> "资讯源只提供了摘要，正文请以发布方为准。"
                    !readingMode -> "这个页面需要登录态与 JavaScript（桌面预览没有 WebView）。" +
                        "装到手机上会在内嵌浏览器里打开，登录与「创建 API Key」都在里面完成。"
                    else -> "桌面预览没有 WebView。装到手机上会用内嵌浏览器直接打开原文，不跳外部 App。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                lineHeight = MaterialTheme.typography.bodySmall.fontSize * 1.5f,
            )
            if (url.isNotBlank()) {
                Spacer(Modifier.height(18.dp))
                Surface(
                    shape = OsShapes.chip,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            url,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.width(220.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(22.dp))
            Surface(
                shape = OsShapes.pill,
                color = pal.accent.copy(alpha = 0.12f),
                modifier = Modifier.padding(2.dp),
                onClick = onClose,
            ) {
                Text(
                    "返回",
                    style = MaterialTheme.typography.labelLarge,
                    color = pal.accent,
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 9.dp),
                )
            }
        }
    }
}
