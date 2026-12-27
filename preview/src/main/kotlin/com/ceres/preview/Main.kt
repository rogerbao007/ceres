package com.ceres.preview

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import com.ceres.ui.theme.cloudBackdrop
import androidx.compose.ui.unit.Density
import com.ceres.ui.CeresTheme
import com.ceres.ui.ScreenContent
import com.ceres.ui.screen.BondPreview
import com.ceres.ui.screen.NewsScreenDemo
import java.io.File
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import org.jetbrains.skia.EncodedImageFormat
import androidx.compose.ui.graphics.toAwtImage

/**
 * Headless Compose renderer: Compose -> Skia raster surface -> PNG.
 * No emulator, no device, no X11 (Skia software raster).
 *
 * args: [screenName] [outPath] [width] [height]
 */
private const val FRAME_NANOS = 16_666_667L

/** Frames pumped before capture so async (LaunchedEffect/Dispatchers.IO) data can arrive. */
private val SETTLE_FRAMES: Int = Integer.getInteger("preview.settleFrames", 20)
private const val SETTLE_MS = 30L

/**
 * "live-*" screens hit the real network, so a fixed 20-frame settle is not enough: keep pumping
 * until the screen stops changing (or the budget runs out).
 */
private const val LIVE_BUDGET_MS = 20_000L

/**
 * live 出图的时间预算。默认 20s；可用 `-Dpreview.liveBudgetMs=45000` 拉长。
 *
 * 为什么要能拉长：2.4.7 起量化卡片改成"粗筛行全部精判完才算命中数"，长线档
 * （1600 行 → 4 批 400）比原来多花 1–3 秒，20s 预算内只能截到「— 只 / 扫描面 —」，
 * 那不是缺陷而是"还没算完"；核校时用更长的预算才看得到最终文案。
 */
private fun liveBudgetMs(): Long =
    System.getProperty("preview.liveBudgetMs")?.toLongOrNull() ?: LIVE_BUDGET_MS

@OptIn(ExperimentalComposeUiApi::class)
/**
 * 作者头像：assets 里那份 256×256 的 JPG，桌面预览直接从仓库路径读。
 * 解码交给 skiko（`Image.makeFromEncoded`），不引第三方图像库。
 */
private fun loadAuthorAvatar(): org.jetbrains.skia.Image? = runCatching {
    val f = File("app/src/main/assets/author.jpg").takeIf { it.exists() }
        ?: File("../app/src/main/assets/author.jpg")
    org.jetbrains.skia.Image.makeFromEncoded(f.readBytes())
}.getOrNull()

/**
 * 批量出图入口：一个 JVM 渲多张，按 CPU 核数并行。
 *
 * 为什么要它：`tools/shot.sh` 单张一张就要起一次 Gradle + 一次 JVM（实测每张多花 2–4s 的
 * 启动与配置开销，超过渲染本身）。批量模式一次 `:preview:renderCp` 拿到 classpath，
 * 之后 `java -cp` 一把渲完，N 张图的启动成本只付一次。
 *
 * 并行口径（老实说）：`ImageComposeScene.render()` 内部是 `Surface.makeRasterN32Premul`，
 * 也就是 **CPU 光栅**，GL/GPU 用不上（指定 `-PrenderApi=OPENGL` 实测更慢 10.8s vs 9.0s，
 * 见 tools/env.sh 注释）。所以"并行效率高"靠的是**多线程 + 每场景独立**，
 * 不是 GPU：每个 `ImageComposeScene` 自己持有位图与状态，互不共享，天然可并行。
 */
fun main(args: Array<String>) {
    if (args.firstOrNull() == "--batch") {
        // --batch <w> <h> <screen=out.png> [<screen=out.png> …]
        val w = args.getOrNull(1)?.toInt() ?: 1080
        val h = args.getOrNull(2)?.toInt() ?: 2400
        val jobs = args.drop(3).mapNotNull { spec ->
            val i = spec.indexOf('=')
            if (i <= 0) null else spec.substring(0, i) to File(spec.substring(i + 1))
        }
        installMiSansForPreview()
        installCloudForPreview()
    installDockPlatesForPreview()
        val cores = Runtime.getRuntime().availableProcessors()


        val threads = minOf(4, maxOf(1, cores / 2), jobs.size)
        println("batch: ${jobs.size} screens, $threads threads, ${w}x$h")
        val t0 = System.currentTimeMillis()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(threads)
        val results = jobs.map { (screen, out) ->
            pool.submit(java.util.concurrent.Callable {
                val s = System.currentTimeMillis()
                renderOne(screen, out, w, h)
                println("  %-28s %6d ms".format(screen, System.currentTimeMillis() - s))
            })
        }
        try {
            results.forEach { it.get() }
        } finally {
            pool.shutdown()
        }
        println("batch done in ${System.currentTimeMillis() - t0} ms")
        return
    }
    val screen = args.getOrNull(0) ?: "Home"
    if (screen == "bench-glass") {
        benchGlass(args.getOrNull(2)?.toInt() ?: 1080, args.getOrNull(3)?.toInt() ?: 2400)
        return
    }
    if (screen.startsWith("od-page-")) {
        benchOdPage(
            screen.removePrefix("od-page-").removePrefix("light-"),
            light = screen.startsWith("light-") || screen.contains("-light"),
            width = args.getOrNull(2)?.toInt() ?: 1080,
            height = args.getOrNull(3)?.toInt() ?: 2400,
        )
        return
    }
    if (screen == "od-shadow-bake") {
        benchOdShadowBake(args.getOrNull(2)?.toInt() ?: 1080, args.getOrNull(3)?.toInt() ?: 2400)
        return
    }
    if (screen == "od-cloud") {
        benchOdCloud(args.getOrNull(2)?.toInt() ?: 1080, args.getOrNull(3)?.toInt() ?: 2400)
        return
    }
    if (screen == "shadow-ab-light") {
        benchShadowAbLight(args.getOrNull(2)?.toInt() ?: 1080, args.getOrNull(3)?.toInt() ?: 2400)
        return
    }
    if (screen == "shadow-ab") {
        benchShadowAb(args.getOrNull(2)?.toInt() ?: 1080, args.getOrNull(3)?.toInt() ?: 2400)
        return
    }
    if (screen == "bench-overdraw-pages") {
        benchOverdrawPages(args.getOrNull(2)?.toInt() ?: 1080, args.getOrNull(3)?.toInt() ?: 2400)
        return
    }
    if (screen == "bench-overdraw") {
        benchOverdraw(args.getOrNull(2)?.toInt() ?: 1080, args.getOrNull(3)?.toInt() ?: 2400)
        return
    }
    if (screen == "bench-pages") {
        benchPages(args.getOrNull(2)?.toInt() ?: 1080, args.getOrNull(3)?.toInt() ?: 2400)
        return
    }
    if (screen == "bench-cloud") {
        benchCloud(args.getOrNull(2)?.toInt() ?: 1080, args.getOrNull(3)?.toInt() ?: 2400)
        return
    }
    if (screen == "bench-layer") {
        benchLayer(args.getOrNull(2)?.toInt() ?: 1080, args.getOrNull(3)?.toInt() ?: 2400)
        return
    }
    if (screen == "bench-numlayout") {
        benchNumLayout()
        return
    }
    if (screen == "bench-numtext") {
        benchNumText(
            args.getOrNull(2)?.toInt() ?: 1080,
            args.getOrNull(3)?.toInt() ?: 2400,
            args.getOrNull(4)?.toInt() ?: 12,
            args.getOrNull(5)?.toInt() ?: 4,
        )
        return
    }
    val out = File(args.getOrNull(1) ?: "shots/$screen.png")
    val width = args.getOrNull(2)?.toInt() ?: 1080
    val height = args.getOrNull(3)?.toInt() ?: 2400
    installMiSansForPreview()
    installCloudForPreview()
    installDockPlatesForPreview()
    // `noplate-` 前缀：关掉预烤底版（退回实时 glassSurface），用于改前/改后逐像素比对。
    if (screen.startsWith("noplate")) {
        com.ceres.ui.component.DockPlateAssets.loader = null
        com.ceres.ui.component.DockPlateAssets.invalidate()
    }
    renderOne(screen.replace("noplate-", ""), out, width, height)
}

/**
 * dock 玻璃层成本基准（`bench-glass`）：A 现状 / B 去投影 / C 投影换 9-patch 位图。
 *
 * 口径：skia **软件**光栅，`scene.render()` 的墙钟时间 = 记录 + 光栅化，不含 GPU。
 * 每档先泵 40 帧热身（让 remember/纹理稳定），再量 200 帧，报 p50 / p95。
 */
@OptIn(ExperimentalComposeUiApi::class)
private fun benchGlass(width: Int, height: Int) {
    val variants = listOf(
        "A 现状（5 层投影+fill+高光+边框+clip）" to com.ceres.ui.theme.VARIANT_A,
        "B 去投影（fill+高光+边框+clip）" to com.ceres.ui.theme.VARIANT_B,
        "C 投影换 9-patch 位图" to com.ceres.ui.theme.VARIANT_C,
    )
    val results = LinkedHashMap<String, List<Double>>()
    for ((label, variant) in variants) {
        val scene = ImageComposeScene(width, height, density = Density(2.75f)) {
            CeresTheme {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFF0B0C0E)))
                    Box(Modifier.align(androidx.compose.ui.Alignment.BottomCenter).padding(start = 12.dp, end = 12.dp, bottom = 12.dp)) {
                        com.ceres.ui.theme.GlassCostProbe(variant)
                    }
                }
            }
        }
        var nanos = 0L
        repeat(40) { nanos += FRAME_NANOS; scene.render(nanos).close() }
        val samples = ArrayList<Double>(200)
        repeat(200) {
            nanos += FRAME_NANOS
            val t0 = System.nanoTime()
            scene.render(nanos).close()
            samples.add((System.nanoTime() - t0) / 1_000_000.0)
        }
        scene.close()
        results[label] = samples.sorted()
    }
    fun p(list: List<Double>, q: Double) = list[((list.size - 1) * q).toInt()]
    results.forEach { (label, l) ->
        println("GLASS-COST: %-40s p50=%.4f ms  p95=%.4f ms".format(label, p(l, 0.5), p(l, 0.95)))
    }
    val a = p(results.values.first(), 0.5)
    results.entries.drop(1).forEach { (label, l) ->
        println("GLASS-COST-DELTA: A - %s = %.4f ms".format(label.take(1), a - p(l, 0.5)))
    }
}

/** 本进程累计 CPU 时间（毫秒）。读不到就 0——只用于阶段归因，不参与决策。 */
private fun cpuMillis(): Long = try {
    val f = java.io.File("/proc/self/stat")
    if (!f.exists()) 0L else {
        // 第 2 个字段是带空格的进程名（在括号里），所以要取最后一个 ')' 之后再按空格切
        val raw = f.readText()
        val rest = raw.substring(raw.lastIndexOf(')') + 2).split(' ')
        (rest[11].toLong() + rest[12].toLong()) * 1000L / 100L  // utime+stime，单位是 1/100 秒
    }
} catch (t: Throwable) {
    0L
}

private fun renderOne(screen: String, out: File, width: Int, height: Int) {

    val scene = ImageComposeScene(
        width = width,
        height = height,
        density = Density(2.75f) // 1080px / 2.75 = ~393dp, a normal phone width
    ) {
        CeresTheme {
            // 资讯详情是 WebView 页，不进 App 路由表也能单独出图（news / light-news）
            // 转债池同理：App.kt 的 Route 由 lead 维护，这里直接进 BondPreview（bond / live-bond /
            // live-bond-detail），数据仍走真实的 BondRepository
            when {
                // 能力说明卡样张（capnote / light-capnote）：港美/期货"免费通道没有这一项"的统一外观
                screen.contains("capnote", ignoreCase = true) ->
                    com.ceres.ui.component.CapabilityNoteDemo(dark = !screen.startsWith("light"))
                // 数字列缓存样张（numtext-a = 现状 Text / numtext-c = 缓存），逐像素比对用
                screen.startsWith("numtext-a") -> com.ceres.preview.BenchNumTextStill("A")
                screen.startsWith("numtext-c") -> com.ceres.preview.BenchNumTextStill("C")
                screen.startsWith("numfixed-a") -> com.ceres.preview.BenchNumTextFixed(true)
                screen.startsWith("numfixed-c") -> com.ceres.preview.BenchNumTextFixed(false)
        screen.endsWith("news") -> NewsScreenDemo(screen)
                // 交易时段药丸七态样张（moments / light-moments / sessionpill）
                screen.contains("moments", ignoreCase = true) ||
                    screen.contains("sessionpill", ignoreCase = true) ->
                    com.ceres.ui.component.MomentsDemo(screen)
                // 行情页时段药丸定格（closed-market / auction-market / light-closed-market）
                screen.contains("closed-market", ignoreCase = true) ||
                    screen.contains("auction-market", ignoreCase = true) ||
                    screen.contains("market-pill", ignoreCase = true) -> {
                    com.ceres.ui.component.SessionClockOverride.state = when {
                        screen.contains("closed", true) ->
                            com.ceres.ui.component.frozenSession("2026-11-20", 15 * 60 + 2, tradeDay = true)
                        screen.contains("auction", true) ->
                            com.ceres.ui.component.frozenSession("2026-11-20", 9 * 60 + 26, tradeDay = true)
                        else -> null   // market-pill 用真实时钟
                    }
                    ScreenContent(if (screen.startsWith("light")) "light-market" else "market")
                }
                // 涨跌底闪静态样张（priceflash / light-priceflash），并把决策轨迹打到 stdout
                screen.contains("priceflash", ignoreCase = true) -> {
                    com.ceres.ui.component.flashTraceCheck().forEach { println("FLASH-TRACE: $it") }
                    com.ceres.ui.component.PriceFlashDemo(screen)
                }
                // 材质样张（glass / light-glass）：三档 × 四类位，自检结果打到 stdout
                screen.contains("cloudpage", ignoreCase = true) -> {
                    // 云雾底证据图：绕过 App 的根容器（`App.kt:625` 自己画了一层不透明底，
                    // 会盖住 OsTheme 里的云），直接把真实屏放进"底色+云"的容器里。
                    val dark = !screen.startsWith("light")
                    val page = screen.removePrefix("light-").removePrefix("cloudpage-").removePrefix("cloudpage")
                    val st = com.ceres.ui.previewState(page)
                    com.ceres.ui.theme.AppTheme(darkTheme = dark) {
                        Box(Modifier.fillMaxSize().cloudBackdrop()) {
                            if (page.contains("settings")) {
                                com.ceres.ui.screen.SettingsScreen(st)
                            } else {
                                com.ceres.ui.screen.WatchlistScreen(st)
                            }
                        }
                    }
                }
                // 云雾底 A/B：`nocloud-` 前缀关掉云雾，用来出"有/无"对照。
                screen.contains("nocloud", ignoreCase = true) -> {
                    com.ceres.ui.theme.CloudState.enabled = false
                    ScreenContent(screen.replace("nocloud-", ""))
                }
                // 云雾底"只有背景"的证据图：进程内直接画底色 + 云，不放任何真实内容，
                // 这样前后两版的截图可以做**纯粹的云层 diff**（不含时间戳/行情文字）。
                screen.contains("cloudonly", ignoreCase = true) ->
                    com.ceres.ui.theme.AppTheme(darkTheme = !screen.startsWith("light")) {
                        Box(Modifier.fillMaxSize().cloudBackdrop())
                    }
                // 临时探针：验证 skiko 软件光栅下"带 alpha 的圆角矩形"是否真的混合。
                // 上排 = Modifier.background(color.copy(alpha)), 下排 = drawBehind { drawRoundRect(alpha) }
                screen.contains("alphaprobe", ignoreCase = true) -> androidx.compose.foundation.layout.Column(
                    Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.White),
                ) {
                    val alphas = listOf(0.20f, 0.50f, 0.80f)
                    androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().height(120.dp)) {
                        alphas.forEach { a ->
                            Box(
                                Modifier.weight(1f).fillMaxHeight()
                                    .background(androidx.compose.ui.graphics.Color(0xFF1D5FBF).copy(alpha = a), androidx.compose.foundation.shape.RoundedCornerShape(18.dp)),
                            )
                        }
                    }
                    androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().height(120.dp)) {
                        alphas.forEach { a ->
                            Box(
                                Modifier.weight(1f).fillMaxHeight().drawBehind {
                                    drawRoundRect(
                                        color = androidx.compose.ui.graphics.Color(0xFF1D5FBF).copy(alpha = a),
                                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(18.dp.toPx()),
                                    )
                                },
                            )
                        }
                    }
                }
                screen.contains("blur", ignoreCase = true) -> com.ceres.ui.theme.GlassProbe()
                // 悬浮 dock 证据图（dock-dark / dock-light / dock-off / dock-scrolled）：
                // 走真实的 App shell（含 Scaffold + bottomBar），否则量不出"一屏可见行数"。
                screen.contains("dock-", ignoreCase = true) -> {
                    if (screen.contains("off", ignoreCase = true)) {
                        // OFF 档 = 不透明（尊重「减少透明」），走 DisplayPrefs 让 effectiveMaterialLevel() 生效
                        com.ceres.ui.theme.DisplayPrefs.materialLevel = "OFF"
                    } else if (screen.contains("strong", ignoreCase = true)) {
                        com.ceres.ui.theme.DisplayPrefs.materialLevel = "STRONG"
                    }
                    // `dock-alpha65-*`：把「材质透明度」滑块拉到最左，量"最透时有多花"。
                    if (screen.contains("alpha65", ignoreCase = true)) {
                        com.ceres.ui.theme.DisplayPrefs.glassAlpha = 65
                    }
                    val light = screen.contains("light", ignoreCase = true)
                    // `dock-scroll-*`：把 ScrollFreeze 真的置为"滚动中"，让压暗层走滚动档
                    // （不是摆一个变量：`dockPlate` 读的就是 `ScrollFreeze.frozen || forceFrozen`）。
                    if (screen.contains("scroll", ignoreCase = true)) {
                        com.ceres.ui.perf.ScrollFreeze.forceFrozen = true
                    }
                    // `dock-under-*`：用**行情页**（榜单长、首屏就填满）做"内容从 dock 底下穿过"的证据。
                    // 自选只有十几行，首屏底部可能本来就空着，看不出穿透。
                    val page = if (screen.contains("under", true) || screen.contains("scroll", true) || screen.contains("capsule", true)) "market" else "watchlist"
                    ScreenContent(if (light) "light-$page" else page)
                }
                screen.contains("glass", ignoreCase = true) -> com.ceres.ui.theme.GlassShowcase(
                    dark = !screen.startsWith("light") && !screen.startsWith("light-"),
                    // `strong-glass` / `subtle-glass` / `off-glass` 只画那一档，用于三张对照样张
                    only = when {
                        screen.contains("strong") -> com.ceres.ui.theme.MaterialLevel.STRONG
                        screen.contains("subtle") -> com.ceres.ui.theme.MaterialLevel.SUBTLE
                        screen.contains("off") -> com.ceres.ui.theme.MaterialLevel.OFF
                        else -> null
                    },
                )
                // 热力图统一走 App 路由（`heat` / `light-heat`）：H7 审计 —— 预览器里原来还有一条
                // 走 `HeatmapDemo` 假数据的分支（`HeatmapScreen.kt` 里的 `HeatmapDemoRepo` + `HeatmapDemo`），
                // 同一张图两条渲染路径，图例/密度改动容易只改一边。那两个符号已于 2026-11-28 整段删除，
                // 现在真的只有一条路径。
                // 开屏页视觉（splash / splash-half）：时间轴在 app 侧，这里直接给 progress
                screen.contains("splash", ignoreCase = true) -> com.ceres.ui.component.SplashStage(
                    progress = when {
                        screen.contains("zero") -> 0f      // 纯黑 + 图标未入场（证明"从黑开始"）
                        screen.contains("half") -> 0.45f
                        screen.contains("dark0") -> 0.20f  // 刚起亮
                        else -> 1f
                    },
                    // 预览世界就是 MockRepository，所以用它的涨跌幅给热力图上色 —— 真机上这层由
                    // MainActivity 从本地库 `cachedQuotes` 取上次快照（SplashHost(heatPcts = …)）。
                    // 不给 pcts 时 SplashStage 会画不表达涨跌的装饰块，那才是"看不出是热力图"的旧样子。
                    pcts = com.ceres.ui.data.MockData.stocks.map { it.pct },
                )
                screen.contains("themecheck", ignoreCase = true) -> com.ceres.ui.theme.ThemeCheckBoard(
            dark = !screen.startsWith("light"),
        )
        // MiSans 字体样张（misans / light-misans）
                screen.contains("misans", ignoreCase = true) ->
                    com.ceres.ui.theme.MiSansSample(dark = !screen.startsWith("light"))
                screen.contains("bond", ignoreCase = true) -> BondPreview(screen)
                else -> ScreenContent(screen, loadAuthorAvatar()?.let { it.toComposeImageBitmap() })
            }
        }
    }

    try {
        // Data loads go through LaunchedEffect + Dispatchers.IO, i.e. they land *after* the first
        // frame. Pump frames (advancing the scene clock) until the tree settles, then capture.
        var nanos = 0L
        // 转债池/资讯详情虽然名字不带 live-，但内部也走真实网络（转债冷取 3.4s），
        // 20 帧 × 30ms 的常规等待会截到骨架屏
        val live = screen.startsWith("live") || screen.contains("bond", true)
        val started = System.currentTimeMillis()
        var frames = 0
        var settleNs = 0L
        var firstNs = -1L
        while (true) {
            nanos += FRAME_NANOS
            val tF0 = System.nanoTime()
            scene.render(nanos).close()
            val dF = System.nanoTime() - tF0
            if (firstNs < 0) firstNs = dF else settleNs += dF
            frames++
            val elapsed = System.currentTimeMillis() - started
            if (live) {
                // real HTTP: give the repository time, and never more than the budget
                Thread.sleep(60L)
                val budget = liveBudgetMs()
                if (elapsed >= budget) break
                // watchlist = 4 + N requests, 详情 = trends+bars+book+news with WAF retries,
                // so wait out most of the budget rather than capturing a skeleton
                if (elapsed >= budget - 2_000L) break
            } else {
                Thread.sleep(SETTLE_MS)
                if (frames >= SETTLE_FRAMES) break
            }
        }
        val tCap0 = System.nanoTime()
        val image = scene.render(nanos + FRAME_NANOS)
        val capNs = System.nanoTime() - tCap0
        // dock-scrolled：用滚轮事件把自选列表真的滚上去，证明内容从 dock 下面穿过（不是画出来的假图）。
        // 必须在 settle 之后、capture 之前做：太早会被后续 LaunchedEffect 的数据刷新盖掉。
        if (screen.contains("dock-scrolled", ignoreCase = true)) {
            // 真手势：touch press → 上移 → release。滚轮事件对 LazyColumn 不生效（实测无效），
            // 拖拽才走真正的滚动路径，这样"内容从 dock 下面穿过"才不是画出来的假图。
            val x = width / 2f
            val from = height * 0.72f
            val to = height * 0.28f
            scene.sendPointerEvent(
                eventType = PointerEventType.Press,
                position = Offset(x, from),
                type = PointerType.Touch,
                timeMillis = 1_000L,
            )
            val steps = 16
            for (i in 1..steps) {
                scene.sendPointerEvent(
                    eventType = PointerEventType.Move,
                    position = Offset(x, from + (to - from) * i / steps),
                    type = PointerType.Touch,
                    timeMillis = 1_000L + i * 16L,
                )
                nanos += FRAME_NANOS
                scene.render(nanos).close()
            }
            scene.sendPointerEvent(
                eventType = PointerEventType.Release,
                position = Offset(x, to),
                type = PointerType.Touch,
                timeMillis = 1_000L + (steps + 1) * 16L,
            )
            // 松手后惯性还在跑：多泵几帧再抓图，否则截到的是"刚开始滑"的中间态
            repeat(6) {
                nanos += FRAME_NANOS
                scene.render(nanos).close()
            }
            Thread.sleep(120L)
        }

        // 用 CPU 时间（/proc/self/stat 的 utime+stime）而不是墙钟：settle 循环里大半是
        // Thread.sleep，墙钟会把"等待"算成"计算"，那正是之前把 sleep 误当渲染成本的来源。
        val cpuAfterRender = cpuMillis()
        val tEnc0 = System.nanoTime()
        val data = image.encodeToData(EncodedImageFormat.PNG)
            ?: error("PNG encoding failed")
        val encNs = System.nanoTime() - tEnc0
        out.absoluteFile.parentFile?.mkdirs()
        val tWr0 = System.nanoTime()
        out.writeBytes(data.bytes)
        val wrNs = System.nanoTime() - tWr0
        val cpuAfterAll = cpuMillis()
        val pctEnc = if (encNs + wrNs > 0) encNs * 100.0 / (encNs + wrNs) else 0.0
        println(
            "PHASE: " + screen + " frames=" + frames +
                " render.cpu=" + cpuAfterRender + "ms" +
                " encode=" + (encNs / 1_000_000) + "ms(" + String.format("%.0f", pctEnc) + "%)" +
                " first.frame=" + ((if (firstNs < 0) 0 else firstNs) / 1_000_000) + "ms" +
                " settle[" + (frames - 1) + "]=" + (settleNs / 1_000_000) + "ms" +
                " capture=" + (capNs / 1_000_000) + "ms" +
                " write=" + (wrNs / 1_000_000) + "ms bytes=" + data.bytes.size +
                " cpu.total=" + cpuAfterAll + "ms",
        )
        println("rendered '$screen' -> ${out.absolutePath} (${width}x$height)")
    } finally {
        scene.close()
    }
}

/**
 * 图形引擎候选 ①：行级缓存成本基准（见 Benchmark.kt 的注释）。
 *
 * 每档先泵 40 帧（让 remember/layer 录制稳定），再量 200 帧；
 * 每帧都把 LayerBenchState.tick 推一格 —— 模拟"行情每 3 秒刷新"在这一帧里的那一脚，
 * 这样 A 档每帧要重建 Path、B 档只有在 key 变时才重录、C 档只 drawImage。
 */
private fun benchLayer(width: Int, height: Int) {
    val modes = listOf(
        "A" to "现状：每帧重建 Path + 文字",
        "B" to "GraphicsLayer：整行录一次、每帧 drawLayer",
        "C" to "整行 layer·只录一次（内容冻结）",
        "C2" to "整行位图·录一次后 toImageBitmap",
        "D" to "半缓存：底+折线录一次，文字实时",
    )
    // 三轮交错重复：编译机负载波动很大（loadavg 常在 6~9），单轮的数字不可信。
    val reps = ArrayList<Map<String, Double>>()
    repeat(3) { rep ->
        val row = LinkedHashMap<String, Double>()
        for ((mode, label) in modes) {
            com.ceres.preview.LayerBenchState.variant = mode
            com.ceres.preview.LayerBenchState.tick = 0
            val scene = ImageComposeScene(width, height, density = Density(2.75f)) {
                CeresTheme { com.ceres.preview.BenchScenePublic(mode) }
            }
            var nanos = 0L
            repeat(40) {
                com.ceres.preview.LayerBenchState.tick++
                nanos += FRAME_NANOS
                scene.render(nanos).close()
            }
            val samples = ArrayList<Double>(300)
            repeat(300) {
                com.ceres.preview.LayerBenchState.tick++
                nanos += FRAME_NANOS
                val t0 = System.nanoTime()
                scene.render(nanos).close()
                samples.add((System.nanoTime() - t0) / 1_000_000.0)
            }
            scene.close()
            samples.sort()
            val p50 = samples[150]
            row[mode] = p50
            println("LAYER-COST: rep%d %s %-44s p50=%.4f ms  p95=%.4f ms".format(rep + 1, mode, label, p50, samples[285]))
        }
        reps.add(row)
    }
    val med = modes.associate { (m, _) -> m to reps.map { it[m]!! }.sorted()[1] }
    println("LAYER-MEDIAN: " + med.entries.joinToString("  ") { (m, v) -> "%s=%.4f".format(m, v) })
    val am = med["A"]!!
    med.forEach { (m, v) -> if (m != "A") println("LAYER-COST-DELTA: A-%s=%+.4f ms (%+.1f%%)".format(m, am - v, (am - v) / am * 100)) }
}

/**
 * 候选 ①b：数字列 paragraph 缓存（见 BenchNumText.kt 的注释）。
 *
 * 口径与 benchLayer 完全一致（软件光栅 / 40 帧热身 / 300 帧计时 / 三轮交错取中位），
 * 这样两组数字才能放在同一张表里比较。B/D 两档把 tick 冻住，模拟"滚动中数值不变"——
 * 这是 `ScrollFreeze` 的真实前提，也是唯一能看出缓存命中率的场景。
 */
/**
 * 「排版」本身的成本（不含光栅）：`TextMeasurer.measure()` 建 MultiParagraph + 断行 + 布局。
 *
 * 为什么必须单独量这条：`bench-numtext` 的数字是在软件光栅场景里拿到的（省 35%），
 * 但光栅后端换到 GPU 后那段就没有了，而**排版是纯 CPU、与后端无关** ——
 * 只有这条数字能外推到真机："一次行情刷新（96 个数字格）在主线程要花多少 ms"。
 * 口径：48 个互不相同的串（模拟一屏 24 行 × 2 列全部换值）为一轮，跑 200 轮取中位。
 */
private fun benchNumLayout() {
    val density = Density(2.75f)
    val measurer = androidx.compose.ui.text.TextMeasurer(
        defaultFontFamilyResolver = androidx.compose.ui.text.font.createFontFamilyResolver(),
        defaultDensity = density,
        defaultLayoutDirection = androidx.compose.ui.unit.LayoutDirection.Ltr,
        cacheSize = 0,
    )
    val style = androidx.compose.ui.text.TextStyle(
        fontSize = 16.sp,
        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
        letterSpacing = (-0.2).sp,
    )
    val widthPx = 242
    val texts = (0 until 48).map { String.format(java.util.Locale.US, "%.2f", 10.0 + it * 1.37) }
    repeat(20) { measurer.measure(texts[0], style, constraints = androidx.compose.ui.unit.Constraints(minWidth = widthPx, maxWidth = widthPx)) }
    val samples = ArrayList<Double>(200)
    repeat(200) { round ->
        // 每轮把值整体挪一格 → 全部是新串（真实刷新时 96 格全变）
        val t0 = System.nanoTime()
        for (i in 0 until 48) {
            val v = String.format(java.util.Locale.US, "%.2f", 10.0 + ((i + round) % 48) * 1.37)
            measurer.measure(v, style, constraints = androidx.compose.ui.unit.Constraints(minWidth = widthPx, maxWidth = widthPx))
        }
        samples.add((System.nanoTime() - t0) / 1_000_000.0)
    }
    samples.sort()
    val p50 = samples[100]
    println("NUMTEXT-LAYOUT: 48 个数字格 measure p50=%.3f ms  p95=%.3f ms  => 每格 %.4f ms".format(p50, samples[190], p50 / 48))
    // 缓存命中路径的成本（HashMap 查表，没有排版）
    val cache = HashMap<String, Int>()
    val hit = ArrayList<Double>(200)
    repeat(200) { round ->
        val t0 = System.nanoTime()
        for (i in 0 until 48) {
            val v = String.format(java.util.Locale.US, "%.2f", 10.0 + ((i + round) % 48) * 1.37)
            cache.getOrPut(v) { i }
        }
        hit.add((System.nanoTime() - t0) / 1_000_000.0)
    }
    hit.sort()
    println("NUMTEXT-LAYOUT: 48 次缓存查表 p50=%.4f ms".format(hit[100]))
}

private fun benchNumText(width: Int, height: Int, rows: Int = 12, cols: Int = 4) {
    com.ceres.preview.NROWS = rows
    com.ceres.preview.NCOLS = cols
    val modes = listOf(
        "A" to "现状 Text · 每帧变值",
        "B" to "现状 Text · 值冻结",
        "C" to "缓存 NumText · 每帧变值",
        "D" to "缓存 NumText · 值冻结",
        "E" to "缓存 NumText · 值永不重复(全miss)",
        "F" to "现状 Text · 值永不重复(对照组)",
    )
    com.ceres.ui.perf.NumText.reset()
    val reps = ArrayList<Map<String, Double>>()
    repeat(3) { rep ->
        val row = LinkedHashMap<String, Double>()
        for ((mode, label) in modes) {
            com.ceres.preview.NumTextBenchState.tick = 0
            com.ceres.preview.NumTextBenchState.frozen = if (mode == "B" || mode == "D") 1 else 0
            val scene = ImageComposeScene(width, height, density = Density(2.75f)) {
                CeresTheme { com.ceres.preview.BenchNumTextScene(mode) }
            }
            var nanos = 0L
            repeat(40) {
                com.ceres.preview.NumTextBenchState.tick++
                nanos += FRAME_NANOS
                scene.render(nanos).close()
            }
            val samples = ArrayList<Double>(300)
            if (mode == "E" || mode == "F") com.ceres.ui.perf.NumText.reset()
            repeat(300) {
                com.ceres.preview.NumTextBenchState.tick++
                nanos += FRAME_NANOS
                val t0 = System.nanoTime()
                scene.render(nanos).close()
                samples.add((System.nanoTime() - t0) / 1_000_000.0)
            }
            scene.close()
            samples.sort()
            val p50 = samples[150]
            row[mode] = p50
            if (mode == "E" || mode == "F") {
                val h = com.ceres.ui.perf.NumText.hits()
                val m2 = com.ceres.ui.perf.NumText.misses()
                println("NUMTEXT-CACHE-%s: hits=%d misses=%d".format(mode, h, m2))
            }
            println("NUMTEXT-COST: rep%d %s %-30s p50=%.4f ms  p95=%.4f ms".format(rep + 1, mode, label, p50, samples[285]))
        }
        reps.add(row)
    }
    val med = modes.associate { (m, _) -> m to reps.map { it[m]!! }.sorted()[1] }
    println("NUMTEXT-MEDIAN: " + med.entries.joinToString("  ") { (m, v) -> "%s=%.4f".format(m, v) })
    val a = med["A"]!!
    med.forEach { (m, v) -> if (m != "A") println("NUMTEXT-DELTA: A-%s=%+.4f ms (%+.1f%%)".format(m, a - v, (a - v) / a * 100)) }
    println("NUMTEXT-CACHE: hits=${com.ceres.ui.perf.NumText.hits()} misses=${com.ceres.ui.perf.NumText.misses()}")
}

/** 云雾底每帧成本（见 Benchmark.kt 的 CloudBenchScene 注释）。 */
private fun benchCloud(width: Int, height: Int) {
    val modes = listOf("A" to "纯底色", "B" to "1080×1920 源缩放铺满（现状）", "C" to "目标尺寸位图直接 blit")
    val med = LinkedHashMap<String, Double>()
    for ((m, label) in modes) {
        val scene = ImageComposeScene(width, height, density = Density(2.75f)) {
            CeresTheme { com.ceres.preview.CloudBenchScene(m) }
        }
        var nanos = 0L
        repeat(30) { nanos += FRAME_NANOS; scene.render(nanos).close() }
        val s = ArrayList<Double>(150)
        repeat(150) {
            nanos += FRAME_NANOS
            val t0 = System.nanoTime()
            scene.render(nanos).close()
            s.add((System.nanoTime() - t0) / 1_000_000.0)
        }
        scene.close(); s.sort(); med[m] = s[75]
        println("CLOUD-COST: %s %-34s p50=%.4f ms  p95=%.4f ms".format(m, label, s[75], s[142]))
    }
    val a = med["A"] ?: return
    med.forEach { (m, v) -> if (m != "A") println("CLOUD-COST-DELTA: %s - A = %.4f ms".format(m, v - a)) }
}

/**
 * 逐页绘制成本（T4）：同一套数据、同一个密度，只换页面，量单帧 render 的墙钟时间。
 *
 * 口径：软件光栅、静态内容（不推数据）、30 帧热身 + 90 帧计时取 p50。
 * 它回答"这一页画一次要多少钱"，用于**页与页之间的横向比较**；
 * 真机上这些像素填充在 GPU，所以绝对值不能当帧时间用。
 */
private fun benchPages(width: Int, height: Int) {
    installDockPlatesForPreview()
    val pages = listOf(
        "blank" to "空页(仅云雾+底色)", "nocloud" to "空页(无云雾)", "about-noprefetch" to "关于(关预取)", "scaffold" to "Scaffold空壳", "about-cloudwrap" to "关于(外层云Box)", "about-2theme" to "关于(双层AppTheme)", "about-only" to "AboutScreen(无App壳)", "about-fixed" to "关于(同帧时间戳)", "about-only-fixed" to "AboutScreen(同帧)", "about" to "关于(纯文本页)", "search" to "搜索页", "cards5" to "5张OsCard(合成)", "plate" to "只画dock底版", "texts90" to "90行文本(合成)", "texts0" to "同布局·无文本", "watchlist-frozen" to "自选(冻结折线)", "watchlist" to "自选", "market" to "行情", "stock" to "个股", "board" to "板块",
        "heat" to "热力图", "quant" to "量化", "metrics" to "指标", "news" to "资讯",
        "bond" to "基金", "profile" to "我的", "settings" to "设置",
    )
    for ((name, label) in pages) {
        val scene = runCatching {
            ImageComposeScene(width, height, density = Density(2.75f)) {
                when (name) {
                    "blank" -> CeresTheme { androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) }
                    "nocloud" -> {
                        com.ceres.ui.theme.CloudState.enabled = false
                        CeresTheme { androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) }
                    }
                    "scaffold" -> CeresTheme {
                        androidx.compose.material3.Scaffold(
                            containerColor = androidx.compose.ui.graphics.Color.Transparent
                        ) { _ ->
                            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize())
                        }
                    }
                    "about-cloudwrap" -> CeresTheme {
                        androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                            com.ceres.ui.theme.CloudBackdrop(androidx.compose.ui.Modifier.fillMaxSize())
                            com.ceres.ui.screen.AboutScreen(com.ceres.ui.previewState("about"))
                        }
                    }
                    "about-2theme" -> CeresTheme {
                        com.ceres.ui.theme.AppTheme(darkTheme = true, upIsRed = true) {
                            com.ceres.ui.screen.AboutScreen(com.ceres.ui.previewState("about"))
                        }
                    }
                    "about-noprefetch" -> {
                        com.ceres.ui.theme.DisplayPrefs.prefetchOnStart = false
                        CeresTheme { com.ceres.ui.App(androidx.compose.runtime.remember { com.ceres.ui.previewState("about") }) }
                    }
                    "about", "about-fixed" -> CeresTheme { com.ceres.ui.App(androidx.compose.runtime.remember { com.ceres.ui.previewState("about") }) }
                    "about-only", "about-only-fixed" -> CeresTheme {
                        com.ceres.ui.screen.AboutScreen(com.ceres.ui.previewState("about"), null)
                    }
                    "cards5" -> CeresTheme {
                        androidx.compose.foundation.layout.Column(
                            androidx.compose.ui.Modifier.fillMaxSize().padding(16.dp)
                        ) {
                            repeat(5) {
                                com.ceres.ui.component.OsCard {
                                    androidx.compose.material3.Text("卡片标题 $it", fontSize = 16.sp)
                                    androidx.compose.material3.Text("副标题 · 12.34 +1.23%", fontSize = 12.sp)
                                    androidx.compose.material3.Text("第三行说明文字", fontSize = 12.sp)
                                }
                                androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.height(12.dp))
                            }
                        }
                    }
                    "plate" -> CeresTheme {
                        androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                            androidx.compose.foundation.Canvas(androidx.compose.ui.Modifier.fillMaxSize()) {
                                val bmp = com.ceres.ui.component.DockPlateAssets.loader?.load(true, com.ceres.ui.theme.MaterialLevel.SUBTLE)
                                if (bmp != null) {
                                    drawImage(bmp, dstOffset = androidx.compose.ui.unit.IntOffset(0, (size.height - bmp.height * 1.2f).toInt()), dstSize = androidx.compose.ui.unit.IntSize(size.width.toInt(), (bmp.height * 1.2f).toInt()))
                                }
                            }
                        }
                    }
                    "texts90", "texts0" -> CeresTheme {
                        androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.fillMaxSize()) {
                            repeat(90) { i ->
                                if (name == "texts90") {
                                    androidx.compose.material3.Text(
                                        "股票名称$i  12.34  +1.23%",
                                        fontSize = 16.sp,
                                        color = androidx.compose.ui.graphics.Color(0xFFEDEFF2)
                                    )
                                } else {
                                    androidx.compose.foundation.layout.Spacer(
                                        androidx.compose.ui.Modifier.height(24.dp)
                                    )
                                }
                            }
                        }
                    }
                    "watchlist-frozen" -> {
                        com.ceres.ui.perf.ScrollFreeze.forceFrozen = true
                        CeresTheme { ScreenContent("watchlist") }.also { com.ceres.ui.perf.ScrollFreeze.forceFrozen = false }
                    }
                    else -> CeresTheme { ScreenContent(name) }
                }
            }
        }.getOrNull().also { if (name == "nocloud") com.ceres.ui.theme.CloudState.enabled = true }
        if (scene == null) { println("PAGE-COST: %-10s %s  SCENE-FAIL".format(name, label)); continue }
        // "-fixed" 后缀：每帧用**同一个时间戳**渲染 —— 用来区分"静态树成本"与"每帧都有动画在跑"。
        val fixed = name.endsWith("-fixed")
        var nanos = 0L
        repeat(30) { if (!fixed) nanos += FRAME_NANOS; scene.render(nanos).close() }
        val s = ArrayList<Double>(90)
        repeat(90) {
            if (!fixed) nanos += FRAME_NANOS
            val t0 = System.nanoTime()
            scene.render(nanos).close()
            s.add((System.nanoTime() - t0) / 1_000_000.0)
        }
        scene.close(); s.sort()
        println("PAGE-COST: %-10s %-6s p50=%.3f ms  p90=%.3f ms".format(name, label, s[45], s[81]))
    }
}

/**
 * 过度绘制基准（`bench-overdraw`）：把"同一像素被画几次"折成毫秒。
 *
 * 口径：skia **软件**光栅（CPU 逐像素合成），`scene.render()` 墙钟时间。只比较**相对差**，
 * 真机 GPU 填充率/功耗需 Perfetto 复核。30 帧热身 + 90 帧，报 p50/p90。
 * 场景同构于真实页面：不透明底 → 云雾 → 卡片 → 文字。
 */
@OptIn(ExperimentalComposeUiApi::class)
private fun benchOverdraw(width: Int, height: Int) {
    installCloudForPreview()
    val bgc = androidx.compose.ui.graphics.Color(0xFF0B0C0E)
    val layer = androidx.compose.ui.graphics.Color(0xFF11141A)
    val semi = layer.copy(alpha = 0.35f)
    val cloudSrc = com.ceres.ui.theme.CloudAssets.loader?.load(true)
    // 预缩放一份到目标尺寸（只做一次，不进计时）= "预生三档尺寸"方案。
    val cloudPre: androidx.compose.ui.graphics.ImageBitmap? = cloudSrc?.let { src ->
        val bmp = androidx.compose.ui.graphics.ImageBitmap(width, height)
        val canvas = androidx.compose.ui.graphics.Canvas(bmp)
        androidx.compose.ui.graphics.drawscope.CanvasDrawScope().draw(
            Density(2.75f),
            androidx.compose.ui.unit.LayoutDirection.Ltr,
            canvas,
            androidx.compose.ui.geometry.Size(width.toFloat(), height.toFloat())
        ) {
            drawImage(
                src,
                srcOffset = androidx.compose.ui.unit.IntOffset.Zero,
                srcSize = androidx.compose.ui.unit.IntSize(src.width, src.height),
                dstOffset = androidx.compose.ui.unit.IntOffset.Zero,
                dstSize = androidx.compose.ui.unit.IntSize(width, height),
                filterQuality = androidx.compose.ui.graphics.FilterQuality.Low
            )
        }
        bmp
    }

    fun stackOf(n: Int, color: androidx.compose.ui.graphics.Color): @androidx.compose.runtime.Composable () -> Unit = {
        Box(androidx.compose.ui.Modifier.fillMaxSize().background(bgc)) {
            repeat(n) { Box(androidx.compose.ui.Modifier.fillMaxSize().background(color)) }
        }
    }
    val cloudScaled: @androidx.compose.runtime.Composable () -> Unit = {
        Box(androidx.compose.ui.Modifier.fillMaxSize().background(bgc)) {
            androidx.compose.foundation.Canvas(androidx.compose.ui.Modifier.fillMaxSize()) {
                cloudSrc?.let { src ->
                    drawImage(
                        src,
                        srcOffset = androidx.compose.ui.unit.IntOffset.Zero,
                        srcSize = androidx.compose.ui.unit.IntSize(src.width, src.height),
                        dstOffset = androidx.compose.ui.unit.IntOffset.Zero,
                        dstSize = androidx.compose.ui.unit.IntSize(size.width.toInt(), size.height.toInt()),
                        filterQuality = androidx.compose.ui.graphics.FilterQuality.Low
                    )
                }
            }
        }
    }
    val cloudPrescaled: @androidx.compose.runtime.Composable () -> Unit = {
        Box(androidx.compose.ui.Modifier.fillMaxSize().background(bgc)) {
            androidx.compose.foundation.Canvas(androidx.compose.ui.Modifier.fillMaxSize()) {
                cloudPre?.let { drawImage(it) }
            }
        }
    }
    // 整屏不透明底把云雾整层盖掉（= 页面自己再画一遍 background 的典型浪费）。
    val cloudCovered: @androidx.compose.runtime.Composable () -> Unit = {
        Box(androidx.compose.ui.Modifier.fillMaxSize()) {
            cloudScaled()
            Box(androidx.compose.ui.Modifier.fillMaxSize().background(bgc))
        }
    }
    fun rowsOf(withShadow: Boolean): @androidx.compose.runtime.Composable () -> Unit = {
        Column(androidx.compose.ui.Modifier.fillMaxSize().background(bgc)) {
            repeat(10) {
                Box(
                    androidx.compose.ui.Modifier.fillMaxWidth().height(64.dp)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .drawBehind {
                            val r = androidx.compose.ui.geometry.CornerRadius(12.dp.toPx())
                            val dy = 2.dp.toPx()
                            if (withShadow) {
                                repeat(5) { k ->
                                    val t = k / 5f
                                    drawRoundRect(
                                        color = androidx.compose.ui.graphics.Color.Black
                                            .copy(alpha = 0.22f * (1f - t) + 0.02f),
                                        topLeft = androidx.compose.ui.geometry.Offset(0f, dy * t),
                                        size = androidx.compose.ui.geometry.Size(size.width, size.height),
                                        cornerRadius = r
                                    )
                                }
                            }
                            drawRoundRect(
                                color = androidx.compose.ui.graphics.Color(0xFF131519),
                                topLeft = androidx.compose.ui.geometry.Offset(0f, dy),
                                size = androidx.compose.ui.geometry.Size(size.width, size.height - dy),
                                cornerRadius = r
                            )
                            drawRoundRect(
                                color = androidx.compose.ui.graphics.Color(0xFF2A2E36),
                                topLeft = androidx.compose.ui.geometry.Offset(0f, dy),
                                size = androidx.compose.ui.geometry.Size(size.width, size.height - dy),
                                cornerRadius = r,
                                style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx())
                            )
                        }
                )
            }
        }
    }

    val scenes: List<Pair<String, @androidx.compose.runtime.Composable () -> Unit>> = listOf(
        "bg 1层" to stackOf(0, layer),
        "opaque 2层" to stackOf(1, layer),
        "opaque 3层" to stackOf(2, layer),
        "opaque 4层" to stackOf(3, layer),
        "opaque 5层" to stackOf(4, layer),
        "alpha.35 2层" to stackOf(1, semi),
        "alpha.35 4层" to stackOf(3, semi),
        "cloud-scaled" to cloudScaled,
        "cloud-prescaled" to cloudPrescaled,
        "cloud+整屏底" to cloudCovered,
        "rows10 描边" to rowsOf(false),
        "rows10 投影" to rowsOf(true),
    )
    for ((label, content) in scenes) {
        val scene = ImageComposeScene(width, height, density = Density(2.75f)) { content() }
        var nanos = 0L
        repeat(30) { nanos += FRAME_NANOS; scene.render(nanos).close() }
        val s = ArrayList<Double>(90)
        repeat(90) {
            nanos += FRAME_NANOS
            val t0 = System.nanoTime()
            scene.render(nanos).close()
            s.add((System.nanoTime() - t0) / 1_000_000.0)
        }
        scene.close(); s.sort()
        println("OD-COST: %-16s p50=%.3f ms  p90=%.3f ms".format(label, s[45], s[81]))
    }
}

/**
 * 逐页过度绘制分解（`bench-overdraw-pages`）：每页三个变体
 *   ① base（当前 SUBTLE，含云雾、卡片 fill、dock 底版）
 *   ② nocloud（CloudState.enabled=false）→ 差值 = 云雾那一层的成本
 *   ③ strong（GlassState.level=STRONG）→ 差值 = 每张卡 5 层投影的过度绘制成本
 */
@OptIn(ExperimentalComposeUiApi::class)
private fun benchOverdrawPages(width: Int, height: Int) {
    installCloudForPreview()
    installDockPlatesForPreview()
    val pages = listOf(
        "watchlist" to "自选", "market" to "行情", "stock" to "个股", "board" to "板块",
        "heat" to "热力图", "quant" to "量化", "metrics" to "指标", "news" to "资讯",
        "bond" to "基金", "profile" to "我的", "settings" to "设置",
    )
    val variants = listOf("base", "nocloud", "strong")
    for ((name, label) in pages) {
        val out = LinkedHashMap<String, Double>()
        for (v in variants) {
            com.ceres.ui.theme.DisplayPrefs.materialLevel =
                if (v == "strong") "STRONG" else "SUBTLE"
            com.ceres.ui.theme.GlassState.level = com.ceres.ui.theme.MaterialLevel.valueOf(
                com.ceres.ui.theme.DisplayPrefs.materialLevel
            )
            com.ceres.ui.theme.CloudState.enabled = v != "nocloud"
            // 资产也要真的摘掉：`CloudAssets` 会把 null 也缓存住，只翻开关时云可能根本没进绘制路径。
            if (v == "nocloud") {
                com.ceres.ui.theme.CloudAssets.loader = null   // setter 会清 cache
            } else if (com.ceres.ui.theme.CloudAssets.loader == null) {
                installCloudForPreview()
            }
            val scene = runCatching {
                ImageComposeScene(width, height, density = Density(2.75f)) { ScreenContent(name) }
            }.getOrNull()
            if (scene == null) { println("OD-PAGE: $name $v SCENE-FAIL"); continue }
            var nanos = 0L
            repeat(30) { nanos += FRAME_NANOS; scene.render(nanos).close() }
            val s = ArrayList<Double>(90)
            repeat(90) {
                nanos += FRAME_NANOS
                val t0 = System.nanoTime()
                scene.render(nanos).close()
                s.add((System.nanoTime() - t0) / 1_000_000.0)
            }
            scene.close(); s.sort(); out[v] = s[45]
        }
        com.ceres.ui.theme.CloudState.enabled = true
        installCloudForPreview()
        com.ceres.ui.theme.DisplayPrefs.materialLevel = "SUBTLE"
        com.ceres.ui.theme.GlassState.level = com.ceres.ui.theme.MaterialLevel.SUBTLE
        val base = out["base"] ?: continue
        println("OD-PAGE-ASSET: cloudAsset=${com.ceres.ui.theme.CloudAssets.loader?.load(true)?.width}")
        println(
            "OD-PAGE: %-10s %-6s base=%.2f  cloud=%.2f  strong=%.2f  |  云雾层=%.2f  投影追加=%.2f"
                .format(name, label, base, out["nocloud"] ?: 0.0, out["strong"] ?: 0.0,
                    base - (out["nocloud"] ?: base), (out["strong"] ?: base) - base)
        )
    }
}

/**
 * 投影"只画外圈"的 A/B（`shadow-ab`）：STRONG 档下每页 ring=off / ring=on 各量一次，
 * 并把 metrics 页两张图落盘（改前/改后）供逐像素比对。
 */
@OptIn(ExperimentalComposeUiApi::class)
private fun benchShadowAb(width: Int, height: Int) {
    installCloudForPreview()
    installDockPlatesForPreview()
    com.ceres.ui.theme.DisplayPrefs.materialLevel = "STRONG"
    com.ceres.ui.theme.GlassState.level = com.ceres.ui.theme.MaterialLevel.STRONG
    val pages = listOf("metrics", "market", "settings", "stock", "quant", "bond", "watchlist")
    for (name in pages) {
        for (ring in listOf(false, true)) {
            com.ceres.ui.theme.StickerShadowRingClip = ring
            val scene = runCatching {
                ImageComposeScene(width, height, density = Density(2.75f)) { ScreenContent(name) }
            }.getOrNull()
            if (scene == null) { println("SHADOW-AB: $name ring=$ring SCENE-FAIL"); continue }
            var nanos = 0L
            repeat(30) { nanos += FRAME_NANOS; scene.render(nanos).close() }
            val s = ArrayList<Double>(90)
            var shot: org.jetbrains.skia.Image? = null
            repeat(90) {
                nanos += FRAME_NANOS
                val t0 = System.nanoTime()
                val frame = scene.render(nanos)
                s.add((System.nanoTime() - t0) / 1_000_000.0)
                if (it == 89) shot = frame else frame.close()
            }
            scene.close(); s.sort()
            println(
                "SHADOW-AB: %-10s ring=%-5s p50=%.3f p90=%.3f".format(name, ring, s[45], s[81])
            )
            if (name == "metrics") {
                val out = File(if (ring) "/tmp/shadow-after.png" else "/tmp/shadow-before.png")
                shot?.let { img ->
                    javax.imageio.ImageIO.write(img.toComposeImageBitmap().toAwtImage(), "png", out)
                    println("SHADOW-AB-SHOT: ${out.path}")
                }
            }
        }
    }
    // 副作用复核：SUBTLE 档 ring=off/on 必须**逐像素 0 差**（Card 无投影、FloatingBar 半透明不进环形分支）。
    com.ceres.ui.theme.DisplayPrefs.materialLevel = "SUBTLE"
    com.ceres.ui.theme.GlassState.level = com.ceres.ui.theme.MaterialLevel.SUBTLE
    for (ring in listOf(false, true)) {
        com.ceres.ui.theme.StickerShadowRingClip = ring
        val scene = ImageComposeScene(width, height, density = Density(2.75f)) { ScreenContent("metrics") }
        var nanos = 0L
        repeat(30) { nanos += FRAME_NANOS; scene.render(nanos).close() }
        var shot: org.jetbrains.skia.Image? = null
        repeat(60) {
            nanos += FRAME_NANOS
            val frame = scene.render(nanos)
            if (it == 59) shot = frame else frame.close()
        }
        scene.close()
        shot?.let { img ->
            val out = File(if (ring) "/tmp/subtle-after.png" else "/tmp/subtle-before.png")
            javax.imageio.ImageIO.write(img.toComposeImageBitmap().toAwtImage(), "png", out)
            println("SHADOW-AB-SHOT: ${out.path}")
        }
    }
    com.ceres.ui.theme.StickerShadowRingClip = true
}

/** 浅色档的投影外圈 A/B（`shadow-ab-light`）：浅色下投影真的可见，必须单独给像素证据。 */
@OptIn(ExperimentalComposeUiApi::class)
private fun benchShadowAbLight(width: Int, height: Int) {
    installCloudForPreview()
    installDockPlatesForPreview()
    com.ceres.ui.theme.DisplayPrefs.materialLevel = "STRONG"
    com.ceres.ui.theme.GlassState.level = com.ceres.ui.theme.MaterialLevel.STRONG
    for (ring in listOf(false, true)) {
        com.ceres.ui.theme.StickerShadowRingClip = ring
        // `App` 内部自己套 `AppTheme`（读 state.darkTheme），外层再包 AppTheme 会被覆盖 →
        // 走 previewState 的 `light-` 前缀把 state.darkTheme 置 false 才是真的浅色。
        val scene = ImageComposeScene(width, height, density = Density(2.75f)) { ScreenContent("light-metrics") }
        var nanos = 0L
        repeat(30) { nanos += FRAME_NANOS; scene.render(nanos).close() }
        val s = ArrayList<Double>(90)
        var shot: org.jetbrains.skia.Image? = null
        repeat(90) {
            nanos += FRAME_NANOS
            val t0 = System.nanoTime()
            val frame = scene.render(nanos)
            s.add((System.nanoTime() - t0) / 1_000_000.0)
            if (it == 89) shot = frame else frame.close()
        }
        scene.close(); s.sort()
        println("SHADOW-AB-LIGHT: metrics ring=%-5s p50=%.3f p90=%.3f".format(ring, s[45], s[81]))
        shot?.let { img ->
            val out = File(if (ring) "/tmp/shadow-light-after.png" else "/tmp/shadow-light-before.png")
            javax.imageio.ImageIO.write(img.toComposeImageBitmap().toAwtImage(), "png", out)
            println("SHADOW-AB-LIGHT-SHOT: ${out.path}")
        }
    }
    com.ceres.ui.theme.StickerShadowRingClip = true
    com.ceres.ui.theme.DisplayPrefs.materialLevel = "SUBTLE"
    com.ceres.ui.theme.GlassState.level = com.ceres.ui.theme.MaterialLevel.SUBTLE
}

/**
 * 云雾"整屏不透明底 → 跳过"的 A/B（`od-cloud`）。
 * before = `SuppressCloudActive=false`（照旧画一次全屏 blit，随后被不透明底盖住）
 * after  = 页面自己声明 suppressed（跳过 blit）。两者像素应当**完全相同**。
 */
@OptIn(ExperimentalComposeUiApi::class)
private fun benchOdCloud(width: Int, height: Int) {
    installCloudForPreview()
    installDockPlatesForPreview()
    for (page in listOf("heat", "chartfull-stock")) {
        for (active in listOf(false, true)) {
            com.ceres.ui.theme.SuppressCloudActive = active
            val scene = runCatching {
                ImageComposeScene(width, height, density = Density(2.75f)) { ScreenContent(page) }
            }.getOrNull()
            if (scene == null) { println("OD-CLOUD: $page active=$active SCENE-FAIL"); continue }
            var nanos = 0L
            repeat(30) { nanos += FRAME_NANOS; scene.render(nanos).close() }
            val s = ArrayList<Double>(90)
            var shot: org.jetbrains.skia.Image? = null
            repeat(90) {
                nanos += FRAME_NANOS
                val t0 = System.nanoTime()
                val frame = scene.render(nanos)
                s.add((System.nanoTime() - t0) / 1_000_000.0)
                if (it == 89) shot = frame else frame.close()
            }
            scene.close(); s.sort()
            println("OD-CLOUD: %-16s suppress=%-5s p50=%.3f p90=%.3f".format(page, active, s[45], s[81]))
            shot?.let { img ->
                val out = File("/tmp/od-$page-${if (active) "after" else "before"}.png")
                javax.imageio.ImageIO.write(img.toComposeImageBitmap().toAwtImage(), "png", out)
                println("OD-CLOUD-SHOT: ${out.path}")
            }
        }
    }
    com.ceres.ui.theme.SuppressCloudActive = true
}

/**
 * 投影"5 层直画 vs 烘一张位图"的 A/B（`od-shadow-bake`）。
 * 深色/浅色 × 指标/行情 四组，各跑 bake=false / true，并各存一张 PNG 供逐像素比对。
 */
@OptIn(ExperimentalComposeUiApi::class)
private fun benchOdShadowBake(width: Int, height: Int) {
    installCloudForPreview()
    installDockPlatesForPreview()
    com.ceres.ui.theme.DisplayPrefs.materialLevel = "STRONG"
    com.ceres.ui.theme.GlassState.level = com.ceres.ui.theme.MaterialLevel.STRONG
    com.ceres.ui.theme.StickerShadowRingClip = true
    val cases = listOf("metrics" to "dark", "light-metrics" to "light", "market" to "dark", "light-market" to "light")
    for ((page, tone) in cases) {
        for (bake in listOf(false, true)) {
            com.ceres.ui.theme.StickerShadowBake = bake
            val scene = ImageComposeScene(width, height, density = Density(2.75f)) { ScreenContent(page) }
            var nanos = 0L
            repeat(30) { nanos += FRAME_NANOS; scene.render(nanos).close() }
            val s = ArrayList<Double>(90)
            var shot: org.jetbrains.skia.Image? = null
            repeat(90) {
                nanos += FRAME_NANOS
                val t0 = System.nanoTime()
                val frame = scene.render(nanos)
                s.add((System.nanoTime() - t0) / 1_000_000.0)
                if (it == 89) shot = frame else frame.close()
            }
            scene.close(); s.sort()
            println("OD-SB: %-12s %-5s bake=%-5s p50=%.3f p90=%.3f".format(page, tone, bake, s[45], s[81]))
            shot?.let { img ->
                val out = File("/tmp/od-sb-$tone-${page.removePrefix("light-")}-${if (bake) "after" else "before"}.png")
                javax.imageio.ImageIO.write(img.toComposeImageBitmap().toAwtImage(), "png", out)
                println("OD-SB-SHOT: ${out.path}")
            }
        }
    }
    com.ceres.ui.theme.StickerShadowBake = true
    com.ceres.ui.theme.DisplayPrefs.materialLevel = "SUBTLE"
    com.ceres.ui.theme.GlassState.level = com.ceres.ui.theme.MaterialLevel.SUBTLE
}


@OptIn(ExperimentalComposeUiApi::class)
private fun benchOdPage(page: String, light: Boolean, width: Int, height: Int) {
    installCloudForPreview()
    installDockPlatesForPreview()
    val key = if (light) "light-$page" else page
    fun run(tag: String): Pair<Double, Double> {
        val scene = ImageComposeScene(width, height, density = Density(2.75f)) { ScreenContent(key) }
        var nanos = 0L
        repeat(24) { nanos += FRAME_NANOS; scene.render(nanos).close() }
        val s = ArrayList<Double>(60)
        repeat(60) {
            nanos += FRAME_NANOS
            val t0 = System.nanoTime()
            scene.render(nanos).close()
            s.add((System.nanoTime() - t0) / 1_000_000.0)
        }
        scene.close(); s.sort()
        val p50 = s[30]; val p90 = s[54]
        println("OD-PAGE-ROW: %-14s %-22s p50=%7.3f p90=%7.3f".format(key, tag, p50, p90))
        return p50 to p90
    }
    // 基线：当前发行配置
    com.ceres.ui.theme.SuppressCloudActive = true
    com.ceres.ui.theme.StickerShadowRingClip = true
    com.ceres.ui.theme.StickerShadowBake = false
    run("base")
    // A) 云雾整层（页面自己不透明底时才有意义；这里的 delta 就是"云雾这一层"的量级）
    com.ceres.ui.theme.CloudState.enabled = false
    run("云 off")
    com.ceres.ui.theme.CloudState.enabled = true
    // B) 卡片投影（STRONG 才有；SUBTLE 的 delta = 0 说明默认档没有投影开销）
    com.ceres.ui.theme.DisplayPrefs.materialLevel = "STRONG"
    com.ceres.ui.theme.GlassState.level = com.ceres.ui.theme.MaterialLevel.STRONG
    run("STRONG 材质")
    com.ceres.ui.theme.StickerShadowRingClip = false
    run("STRONG·投影环裁剪 off")
    com.ceres.ui.theme.StickerShadowRingClip = true
    com.ceres.ui.theme.StickerShadowBake = true
    run("STRONG·投影烘位图")
    com.ceres.ui.theme.StickerShadowBake = false
    com.ceres.ui.theme.DisplayPrefs.materialLevel = "SUBTLE"
    com.ceres.ui.theme.GlassState.level = com.ceres.ui.theme.MaterialLevel.SUBTLE
    run("SUBTLE 材质")
    println("OD-PAGE-DONE: $key")
}

/** 每层成本参照常量（`bench-overdraw` 在 1080×2400 上实测，软光栅）。 */
private object OdCost {
    const val OPAQUE_LAYER_MS = 0.66
    const val BLEND_LAYER_MS = 1.72
}
