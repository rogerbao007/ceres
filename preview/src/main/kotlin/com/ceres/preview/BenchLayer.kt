package com.ceres.preview

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.sin


internal object LayerBenchState {
    var tick by mutableIntStateOf(0)
    var variant = "A"
}

private const val ROWS = 8
private val UpColor = Color(0xFFB01F1F)
private val CardColor = Color(0xFF16181C)
private val InkColor = Color(0xFFEDEFF2)
private val SubColor = Color(0xFFA6ACB5)

@Composable
internal fun BenchScenePublic(mode: String) {
    val tick = LayerBenchState.tick
    Column(Modifier.fillMaxSize().background(Color(0xFF0B0C0E))) {
        repeat(ROWS) { i ->
            val drift = ((tick * (i + 3)) % 97) / 100.0
            BenchRow(i, "%.2f".format(12.34 + drift), "%+.2f%%".format(0.5 + drift), mode)
        }
    }
}

@Composable
private fun BenchRow(index: Int, price: String, pct: String, mode: String) {
    when (mode) {
        "A" -> RowShell(index) { RowTexts(price, pct) }
        "B" -> {
            val layer = rememberGraphicsLayer()
            Box(
                Modifier.fillMaxWidth().height(64.dp).drawWithContent {
                    layer.record(IntSize(size.width.toInt(), size.height.toInt())) { this@drawWithContent.drawContent() }
                    drawLayer(layer)
                }
            ) { RowShell(index) { RowTexts(price, pct) } }
        }
        "C" -> {
            val layer = rememberGraphicsLayer()
            var recorded by remember { mutableStateOf(false) }
            Box(
                Modifier.fillMaxWidth().height(64.dp).drawWithContent {
                    if (!recorded) {
                        layer.record(IntSize(size.width.toInt(), size.height.toInt())) { this@drawWithContent.drawContent() }
                        recorded = true
                    }
                    drawLayer(layer)
                }
            ) { RowShell(index) { RowTexts(price, pct) } }
        }
        "C2" -> {
            // 同上，但烘成位图后每帧只 drawImage
            val layer = rememberGraphicsLayer()
            var recorded by remember { mutableStateOf(false) }
            var bmp by remember { mutableStateOf<ImageBitmap?>(null) }
            LaunchedEffect(Unit) {
                withFrameNanos { }
                withFrameNanos { }
                if (recorded) bmp = runCatching { layer.toImageBitmap() }.getOrNull()
            }
            Box(
                Modifier.fillMaxWidth().height(64.dp).drawWithContent {
                    val b = bmp
                    if (b != null) {
                        drawImage(b)
                    } else {
                        if (!recorded) {
                            layer.record(IntSize(size.width.toInt(), size.height.toInt())) { this@drawWithContent.drawContent() }
                            recorded = true
                        }
                        drawLayer(layer)
                    }
                }
            ) { RowShell(index) { RowTexts(price, pct) } }
        }
        else -> {
            // D 半缓存：静态区（卡片底 + 折线 + 缩略块）录一次，文字实时
            val layer = rememberGraphicsLayer()
            var recorded by remember { mutableStateOf(false) }
            Box(Modifier.fillMaxWidth().height(64.dp)) {
                Box(
                    Modifier.matchParentSize().drawWithContent {
                        if (!recorded) {
                            layer.record(IntSize(size.width.toInt(), size.height.toInt())) { this@drawWithContent.drawContent() }
                            recorded = true
                        }
                        drawLayer(layer)
                    }
                ) { RowStatic() }
                RowShell(index, drawStatic = false) { RowTexts(price, pct) }
            }
        }
    }
}

/** 卡片底 + 缩略块 + 折线（真实行的"静态区"）。 */
@Composable
private fun RowStatic() {
    Box(
        Modifier.fillMaxSize().padding(horizontal = 16.dp).height(64.dp)
            .clip(RoundedCornerShape(16.dp)).background(CardColor)
    ) {
        Canvas(Modifier.fillMaxSize()) {
            // 缩略块
            drawRoundRect(
                color = Color(0xFF1E2126),
                topLeft = Offset(12.dp.toPx(), (64.dp.toPx() - 32.dp.toPx()) / 2),
                size = Size(32.dp.toPx(), 32.dp.toPx()),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(8.dp.toPx())
            )
            // 折线（与 Charts.Sparkline 同构：24 点 + 面积渐变块）
            val x0 = 12.dp.toPx() + 32.dp.toPx() + 12.dp.toPx() + 110.dp.toPx() + 8.dp.toPx()
            val w = 56.dp.toPx()
            val h = 24.dp.toPx()
            val y0 = (64.dp.toPx() - h) / 2
            val path = Path()
            val n = 24
            for (i in 0 until n) {
                val x = x0 + w * i / (n - 1f)
                val y = y0 + h * (0.5f + 0.35f * sin(i * 0.9f))
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, color = UpColor, style = Stroke(width = 1.6f))
            drawRect(color = UpColor.copy(alpha = 0.12f), topLeft = Offset(x0, y0 + h * 0.7f), size = Size(w, h * 0.3f))
        }
    }
}

@Composable
private fun RowShell(index: Int, drawStatic: Boolean = true, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth().height(64.dp)) {
        if (drawStatic) RowStatic()
        Row(
            Modifier.fillMaxSize().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                Text("${index + 1}", color = SubColor, fontSize = 11.sp)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.width(110.dp)) {
                Text("股票名称$index", color = InkColor, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Text("60${1000 + index}", color = SubColor, fontSize = 12.sp)
            }
            Spacer(Modifier.width(8.dp))
            Spacer(Modifier.width(56.dp))
            Spacer(Modifier.weight(1f))
            content()
        }
    }
}

@Composable
private fun RowTexts(price: String, pct: String) {
    Column(horizontalAlignment = Alignment.End) {
        Text(price, color = UpColor, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Text(pct, color = UpColor, fontSize = 12.sp)
    }
    Spacer(Modifier.width(76.dp))
}


@Composable
internal fun CloudBenchScene(mode: String) {
    val src = rememberCloudBenchBitmap()
    Box(Modifier.fillMaxSize().background(Color(0xFF0B0C0E))) {
        if (mode != "A" && src != null) {
            Canvas(Modifier.fillMaxSize()) {
                if (mode == "B") {
                    drawImage(
                        image = src,
                        srcOffset = androidx.compose.ui.unit.IntOffset(0, 120),
                        srcSize = IntSize(src.width, src.height - 240),
                        dstOffset = androidx.compose.ui.unit.IntOffset(0, 0),
                        dstSize = IntSize(size.width.toInt(), size.height.toInt())
                    )
                } else {
                    drawImage(src)
                }
            }
        }
    }
}

@Composable
private fun rememberCloudBenchBitmap(): ImageBitmap? = remember {
    runCatching {
        val f = java.io.File("app/src/main/res/drawable-nodpi/cloud_dark.png")
        if (!f.exists()) return@runCatching null
        org.jetbrains.skia.Image.makeFromEncoded(f.readBytes()).toComposeImageBitmap()
    }.getOrNull()
}
