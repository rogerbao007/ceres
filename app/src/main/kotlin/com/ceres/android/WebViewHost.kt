package com.ceres.android

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.ceres.data.news.NewsUrls
import com.ceres.ui.component.WebContentHost
import com.ceres.ui.component.WebContentRegistry
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import kotlin.math.roundToInt

/**
 * Android 侧的 WebView 实现，通过 [WebContentRegistry] 注入给 ui 模块。
 *
 * 为什么是反射式注入而不是直接 dependency：`ui` 模块的源码同时被 `:preview`（Compose
 * Desktop / Skia）编译，用来离屏出截图做视觉核校。只要 ui 里出现一个 `android.*`，
 * 预览和整条截图链路就断了。所以 ui 只声明 `WebContentHost` 这个接口，实现在 app 模块。
 *
 * 接线（在 MainActivity.onCreate 里，`setContent` **之前**）：
 * ```
 * installWebContentHost()
 * ```
 * 越早越好——晚于首帧的话，资讯页会先画一帧占位卡片再换成 WebView。
 */
object AndroidWebContentHost : WebContentHost {
    override fun build(url: String, readingMode: Boolean, reloadToken: Int): Any {
        // 返回一个 @Composable lambda（装箱成 Any）。调用它需要 Composition 上下文，
        // 这里只是构造，不调用。
        val render: @Composable () -> Unit = { AndroidWebContent(url, readingMode, reloadToken) }
        return render
    }
}

/** 幂等；重复调用无害。 */
fun installWebContentHost() {
    WebContentRegistry.host = AndroidWebContentHost
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 阅读模式（1.5.0）
//
// 问题：资讯站是给「PC 宽屏 + 满屏广告」设计的，直接塞进 392dp 宽的 WebView 里必然
// 出现：正文只有半屏、两侧大留白、字号 14px 在手机上偏小、图片撑破容器、顶部漂浮
// 分享条盖住第一段、底部一堆「相关推荐」。
//
// 做法（参考 legado-with-MD3 的阅读模式思路，不抄代码）：
//   1. 首页 DOM 一加载完，先在 HTML 层面**删掉**噪音节点（script/nav/footer/aside/广告/推荐/
//      分享/评论/浮动条），再挑出正文容器；
//   2. 正文容器挑法：站点专用选择器优先（东财 #ContentBody、新浪 #artibody、通用
//      #article_content/.article-content/article），全部落空时退化为**启发式打分**
//      （段落数 × 60 + 文本长度 + 图片数 × 30，取最高分的 div）；
//   3. 把正文重排成一篇干净的文档：h1 + 来源/时间 + 正文 + 页脚，注入一套按 App 主题
//      生成的 CSS（底色、正文色、强调色、字号、行高、段距、图片圆角全部来自我们的令牌）；
//   4. 字体用**内嵌 MiSans**（不联网、不需要系统装字体），通过 [FONT_HOST] 拦截请求从
//      assets 读，避免 base64 内联 1.6MB 字符串；
//   5. 图片 `max-width:100%`、`loading=lazy`、`decoding=async`；表格 `display:block` +
//      横向滚动；正文 `text-align:justify` + `word-break:break-word`（中英混排必须）。
//
// 为什么**不用** `filter: invert(1)` 这类反色 hack 做暗色：反色会把图片、品牌色、

// ─────────────────────────────────────────────────────────────────────────────────────────────

/** 虚拟源：@font-face 从这里取字体，被 [shouldInterceptRequest] 拦下换成 assets 里的字节。 */
private const val FONT_HOST = "https://app.ceres.local"

private const val TAG = "CeresWeb"

/** 正文字号档（CSS px，≈dp）。乘 DisplayPrefs.fontScale 之后再用 textZoom 放大。 */
private const val ARTICLE_BASE_PX = 16

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun AndroidWebContent(rawUrl: String, readingMode: Boolean, reloadToken: Int) {
    // 明文链接先升级到 https：资讯列表里大批 `http://finance.eastmoney.com/...` 的老链接，
    // 直接丢给 WebView 会被 NetworkSecurityConfig 拦成 net::ERR_CLEARTEXT_NOT_PERMITTED。
    val url = remember(rawUrl) { NewsUrls.preferHttps(rawUrl) }
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val scheme = MaterialTheme.colorScheme
    val pal = Pal.current
    val dark = scheme.background.luminance() < 0.5f
    val fontScale = DisplayPrefs.fontScale
    var webView by remember { mutableStateOf<WebView?>(null) }
    var canGoBack by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    // 首屏：onPageCommitVisible 之前显示骨架，之后淡入
    var committed by remember { mutableStateOf(false) }

    var loadError by remember { mutableStateOf<String?>(null) }
    // 「刷新」用：记上一次消费的 token，避免每次重组都 reload
    var lastReloadToken by remember { mutableStateOf(reloadToken) }

    val bg = scheme.background
    val css = remember(bg, scheme, pal.accent, fontScale) {
        readingCss(
            bg = bg,
            fg = scheme.onSurface,
            fgVar = scheme.onSurfaceVariant,
            accent = pal.accent,
            hair = scheme.outlineVariant,
            tint = scheme.surfaceContainerHigh,
        )
    }
    val script = remember(css, dark) { readingScript(css) }

    // 网页栈优先：只有网页已经退无可退时，返回键才交给 App
    BackHandler(enabled = canGoBack) {
        webView?.let { wv ->
            if (wv.canGoBack()) wv.goBack()
            canGoBack = false
        }
    }

    val contentAlpha by animateFloatAsState(
        targetValue = if (committed) 1f else 0f,
        animationSpec = tween(if (committed) 180 else 0),
        label = "webFadeIn",
    )

    Box(Modifier.fillMaxSize().background(bg)) {
        AndroidView(
            modifier = Modifier.fillMaxSize().graphicsLayer { alpha = contentAlpha },
            factory = { ctx ->
                WebView(ctx).apply {
                    setBackgroundColor(bg.toArgb())
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        // 图片要留，但让浏览器自己懒加载；blockNetworkImage 一定是 false
                        loadsImagesAutomatically = true
                        blockNetworkImage = false
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        setSupportZoom(true)
                        builtInZoomControls = true
                        displayZoomControls = false    // 缩放按钮太丑，双指就够了
                        // 字号跟随设置页的「字号」档：我们已经在 CSS 里给了基准 16px，

                        textZoom = (100 * DisplayPrefs.fontScale).roundToInt()
                        cacheMode = WebSettings.LOAD_DEFAULT
                        // 交互页（登录/授权）：登录态靠 cookie + localStorage，弹窗也要能开。
                        // 阅读模式这边保持原样，不额外开 database，省得给资讯站多留本地存储。
                        if (!readingMode) {
                            databaseEnabled = true
                            // 不设这个，`onCreateWindow` 根本不会被调用（登录常走 target=_blank）
                            setSupportMultipleWindows(true)
                            javaScriptCanOpenWindowsAutomatically = true
                        }
                        // NEVER_ALLOW 会把 https 页面里的 http 图片全掐掉，而「查看原文（含图）」
                        // 的意义就是看图；COMPATIBILITY_MODE 只放行图片这类"可阻塞"资源，
                        // 脚本/XHR 仍按 NEVER_ALLOW 拦。
                        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    }
                    if (!readingMode) {
                        // 同花顺的登录跳转要经过自己的账号域，第三方 cookie 关着会表现为
                        // "登录成功了但回到 API Key 页还是未登录"
                        runCatching {
                            val cm = android.webkit.CookieManager.getInstance()
                            cm.setAcceptCookie(true)
                            cm.setAcceptThirdPartyCookies(this, true)
                        }
                    }
                    webViewClient = object : WebViewClient() {
                        /**
                         * 把 @font-face 的虚拟 URL 换成 assets 里的 ttf。
                         *
                         * 为什么不直接写 `file:///android_asset/...`：http(s) 页面**禁止**
                         * 加载 file:// 子资源（"Not allowed to load local resource"），
                         * 打开 allowFileAccessFromFileURLs 之类的开关才是真的安全风险。
                         * 拦截一个 https 请求是合规做法，而且顺带给 CORS 头，
                         * 否则跨源字体照样被拒绝。
                         */
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): WebResourceResponse? {
                            val u = request?.url?.toString() ?: return null
                            if (!u.startsWith("$FONT_HOST/fonts/")) return null
                            val name = u.substringAfterLast('/').substringBefore('?')
                            // 白名单：只放行这四个文件名，别让人拿虚拟源读任意 asset
                            if (name !in setOf(
                                    "misans_regular.ttf",
                                    "misans_medium.ttf",
                                    "misans_semibold.ttf",
                                    "misans_bold.ttf",
                                )
                            ) {
                                return null
                            }
                            return runCatching {
                                WebResourceResponse(
                                    "font/ttf",
                                    null,
                                    200,
                                    "OK",
                                    mapOf(
                                        "Access-Control-Allow-Origin" to "*",
                                        "Cache-Control" to "max-age=31536000",
                                    ),
                                    context.assets.open("fonts/$name"),
                                )
                            }.getOrNull()
                        }

                        override fun onPageStarted(
                            view: WebView?,
                            u: String?,
                            favicon: android.graphics.Bitmap?,
                        ) {
                            progress = 0
                            committed = false
                            loadError = null
                        }

                        /** 首个像素已经可以画了：此时撤掉骨架，切到「白底可见 + 阅读模式重排中」。 */
                        override fun onPageCommitVisible(view: WebView?, u: String?) {
                            committed = true
                        }

                        override fun onPageFinished(view: WebView?, u: String?) {
                            webView = view
                            canGoBack = view?.canGoBack() == true
                            progress = 100
                            committed = true
                            if (!readingMode) return   // 交互页原样渲染：抽正文会把 SPA 抽成一行标题
                            // 阅读模式：DOM 就绪后立刻重排
                            view?.evaluateJavascript(script) { r ->
                                Log.d(TAG, "reading mode -> $r")

                                if (r != null && r.contains("\"ok\":0")) {
                                    view.postDelayed({
                                        view.evaluateJavascript(script, null)
                                    }, 700)
                                }
                            }
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?,
                        ) {
                            if (request?.isForMainFrame != true) return   // 图片/字体失败不打扰
                            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) error?.errorCode else null
                            val desc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                error?.description?.toString().orEmpty()
                            } else {
                                ""
                            }
                            loadError = webErrorText(code, desc)
                            committed = true      // 撤掉骨架，让说明浮出来
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                            val target = request?.url ?: return false
                            val isMain = request?.isForMainFrame ?: true
                            // 判定全在 data 层的 WebNavPolicy（纯函数、可被离线探针钉住）。
                            // 以前的写法是「http/https 放行、其余全扔给系统」——`intent://`

                            // https 放行、http 拦、tel/mailto/sms 交系统、其余一律拦。
                            val decision = com.ceres.data.web.WebNavPolicy
                                .decide(target.toString(), isMain)
                            return when (decision) {
                                com.ceres.data.web.WebNavPolicy.IN_APP -> false
                                "system" -> {
                                    runCatching {
                                        view?.context?.startActivity(Intent(Intent.ACTION_VIEW, target))
                                    }
                                    true
                                }
                                else -> true   // BLOCK：页面停在原地，不跳
                            }
                        }
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                            progress = newProgress
                            if (newProgress >= 100) canGoBack = view?.canGoBack() == true
                        }


                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: android.os.Message?,
                        ): Boolean {
                            val parent = view ?: return false
                            val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                            val popup = WebView(parent.context)
                            popup.webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    v: WebView?,
                                    request: WebResourceRequest?,
                                ): Boolean {
                                    val target = request?.url?.toString()
                                    // 弹窗走的是**同一个**白名单：否则 `window.open("intent://…")`

                                    val ok = target != null &&
                                        com.ceres.data.web.WebNavPolicy
                                            .decide(target, isMainFrame = true) ==
                                        com.ceres.data.web.WebNavPolicy.IN_APP
                                    if (ok) parent.loadUrl(target!!)
                                    v?.destroy()
                                    return true
                                }
                            }
                            transport.webView = popup
                            resultMsg.sendToTarget()
                            return true
                        }
                    }
                    webView = this
                    loadUrl(url)
                }
            },
            update = { wv ->
                // 工具条「刷新」：token 变了就重载当前页，不重建 WebView（登录态要留着）
                if (lastReloadToken != reloadToken) {
                    lastReloadToken = reloadToken
                    wv.reload()
                }
                // 字号滑杆动了：立刻生效，不重载页面
                val zoom = (100 * DisplayPrefs.fontScale).roundToInt()
                if (wv.settings.textZoom != zoom) wv.settings.textZoom = zoom
                // url 变了就重新加载；用 equals 避免每次重组都重载
                val current = wv.url
                if (current != url && url.isNotBlank()) wv.loadUrl(url)
            },
        )

        // 骨架：与资讯页同构（标题两行 + 正文若干行），比转圈诚实
        if (!committed) WebSkeleton(Modifier.fillMaxSize())

        // 加载失败说明：中文原因 + 两个出口（重试 / 浏览器）
        loadError?.let { msg ->
            WebErrorPanel(
                message = msg,
                onRetry = {
                    loadError = null
                    committed = false
                    webView?.loadUrl(url)
                },
                onExternal = { openInBrowser(appContext, url) },
            )
        }


        if (progress in 1..99) {
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth(progress / 100f)
                    .height(2.dp)
                    .background(pal.accent),
            )
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            // 必须显式销毁：Compose 只解绑视图，WebView 自己持有 Activity Context
            webView?.apply {
                stopLoading()
                loadUrl("about:blank")
                destroy()
            }
            webView = null
        }
    }
}

/** 加载骨架：只画灰块，不做任何动画（开屏已经承诺过"快"，这里再来一个 shimmer 反而显慢）。 */
@Composable
private fun WebSkeleton(modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val block = scheme.surfaceContainerHigh
    Column(
        modifier
            .padding(horizontal = 16.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.fillMaxWidth(0.92f).height(26.dp).skel(block, 6.dp))
        Box(Modifier.fillMaxWidth(0.62f).height(26.dp).skel(block, 6.dp))
        Box(Modifier.fillMaxWidth(0.34f).height(12.dp).skel(block, 6.dp))
        Box(Modifier.padding(top = 10.dp).fillMaxWidth().height(180.dp).skel(block, 10.dp))
        repeat(5) { i ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.fillMaxWidth(if (i == 4) 0.55f else 1f).height(13.dp).skel(block, 6.dp))
            }
        }
    }
}

/** 骨架块：纯色圆角矩形。名字不叫 clip，免得和 foundation 的 `Modifier.clip` 混。 */
private fun Modifier.skel(color: Color, radius: androidx.compose.ui.unit.Dp): Modifier =
    this.background(color, RoundedCornerShape(radius))

/** Compose 颜色 → CSS #rrggbb。 */
private fun Color.cssHex(): String {
    val argb = toArgb()
    return "#" + Integer.toHexString(argb).padStart(8, '0').substring(2)
}

/**
 * 阅读模式 CSS。**这一段是排版契约**：字号/行高/段距/图片圆角都在这里，
 * 改这里等于改所有资讯站的阅读体验，别在 JS 里再散落样式。
 *
 * 一行为宜（会被塞进 JS 的字符串字面量里，换行要转义，没必要）。
 */
private fun readingCss(
    bg: Color,
    fg: Color,
    fgVar: Color,
    accent: Color,
    hair: Color,
    tint: Color,
): String = buildString {
    append("@font-face{font-family:'MiSans';src:url('$FONT_HOST/fonts/misans_regular.ttf') format('truetype');font-weight:400;font-display:swap}")
    append("@font-face{font-family:'MiSans';src:url('$FONT_HOST/fonts/misans_semibold.ttf') format('truetype');font-weight:600;font-display:swap}")
    append("html{margin:0;padding:0;background:${bg.cssHex()};-webkit-text-size-adjust:100%}")
    append("body{margin:0 auto;padding:0 16px calc(28px + env(safe-area-inset-bottom));max-width:100%;")
    append("background:${bg.cssHex()};color:${fg.cssHex()};")
    append("font-family:'MiSans',-apple-system,'PingFang SC','Noto Sans CJK SC','Source Han Sans SC',sans-serif;")
    append("font-size:${ARTICLE_BASE_PX}px;line-height:1.75;font-weight:400;")
    // justify + break-word：中文正文两端对齐才像 App，不然右边参差很难看；
    // 长 URL / 英文单词必须允许断，否则窄屏会横向滚动。
    append("text-align:justify;text-justify:inter-ideograph;word-break:break-word;overflow-wrap:anywhere;")
    append("-webkit-font-smoothing:antialiased}")
    append("h1{font-size:1.35em;line-height:1.4;font-weight:600;margin:6px 0 10px;letter-spacing:-0.01em}")
    append("h2{font-size:1.15em;line-height:1.45;font-weight:600;margin:22px 0 10px}")
    append("h3,h4{font-size:1.02em;line-height:1.5;font-weight:600;margin:18px 0 8px;color:${fg.cssHex()}}")
    append("p{margin:0 0 14px}")
    append("p:has(>img):first-child{margin-top:0}")
    append("img,video,canvas{max-width:100%;height:auto;display:block;margin:14px auto;border-radius:8px}")
    append("p>img:only-child{margin:14px auto}")
    append("figure{margin:16px 0}")
    append("figcaption{font-size:.8em;line-height:1.5;color:${fgVar.cssHex()};text-align:center;margin:6px 0 0}")
    append("table{display:block;max-width:100%;overflow-x:auto;border-collapse:collapse;margin:16px 0;font-size:.92em}")
    append("th,td{border:1px solid ${hair.cssHex()};padding:7px 9px;text-align:left;vertical-align:top;white-space:nowrap}")
    append("a{color:${accent.cssHex()};text-decoration:none;border-bottom:1px solid ${accent.copy(alpha = 0.35f).cssHex()}}")
    append("strong,b{font-weight:600}")
    append("blockquote{margin:16px 0;padding:10px 12px;border-left:3px solid ${accent.cssHex()};")
    append("background:${tint.cssHex()};border-radius:0 8px 8px 0;color:${fgVar.cssHex()}}")
    append("ul,ol{margin:0 0 14px;padding-left:22px}")
    append("li{margin:0 0 6px}")
    append("hr{border:0;border-top:1px solid ${hair.cssHex()};margin:22px 0}")
    append("pre,code{font-family:ui-monospace,Menlo,Consolas,monospace;background:${tint.cssHex()};border-radius:6px}")
    append("code{padding:2px 5px;font-size:.9em}pre{padding:12px;overflow-x:auto}pre code{padding:0}")
    // 我们的元信息行与页脚
    append(".os-meta{font-size:.78em;line-height:1.6;color:${fgVar.cssHex()};margin:0 0 18px;")
    append("padding-bottom:14px;border-bottom:1px solid ${hair.cssHex()}}")
    append(".os-tail{margin:26px 0 0;padding-top:14px;border-top:1px solid ${hair.cssHex()};")
    append("font-size:.76em;line-height:1.6;color:${fgVar.cssHex()}}")
    // 网页自带的固定条/浮层：和我们工具栏打架，直接压掉
    append("[style*='position:fixed'],[style*='position: fixed']{display:none!important}")
    append("@media (max-width:360px){body{padding:0 12px}}")
}

/**
 * 阅读模式注入脚本（DOM 级重排）。
 *
 * 幂等：跑过一次就 `window.__osRead=1`，重复注入直接返回 `skip`。
 * 返回 JSON 字符串给 Kotlin 记日志：`{"ok":1,"chars":1234,"imgs":3,"src":"#ContentBody"}`，
 * `ok:0` 时 Kotlin 会 700ms 后再试一次（应对 JS 渲染的站点）。
 */
private fun readingScript(css: String): String {
    // CSS 要嵌进 JS 字符串字面量：换行压成空格，双引号转义（CSS 里我们都用单引号）
    val flat = css.replace("\n", " ").replace("\"", "\\\"")
    return """
(function(){
  if (window.__osRead === 1) return '{"ok":1,"skip":1}';
  window.__osRead = 1;

  // 0) 注入样式表（react 站点会重写 head，先插进去，后面对 body 的替换不会丢它）
  try {
    var st = document.getElementById('os-read-style');
    if (!st) { st = document.createElement('style'); st.id = 'os-read-style'; (document.head || document.documentElement).appendChild(st); }
    st.textContent = "$flat";
  } catch (e) {}

  // 1) 噪音节点：广告/推荐/分享/评论/浮动条/面包屑/订阅
  var NOISE = 'script,style,noscript,link,iframe,form,input,button,select,textarea,'
    + 'nav,footer,aside,header[class*=ad],'
    + '[class*=ad-],[class*=" ad"],[class*=-ad],[id*=ad-],[id^=ad_],.ad,.ads,.adv,.advert,.advertisement,'
    + '[class*=recommend],[id*=recommend],[class*=related],[class*=hot-],[class*=share],[class*=comment],'
    + '[class*=subscribe],[class*=download],[class*=popup],[class*=float-],[class*=toolbar],[class*=breadcrumb],'
    + '[class*=sidebar],[class*=qrcode],[class*=follow],[class*=newsletter],[class*=app-download]';
  function strip(root){
    try { root.querySelectorAll(NOISE).forEach(function(e){ e.remove(); }); } catch(e) {}
  }

  // 2) 正文容器：站点专用选择器优先，其次启发式打分
  var CAND = ['#ContentBody','#article_content','#artibody','#articleBody','.article-content',
              '.article_content','.post_body','.post-body','#article','.article','article'];
  var body = null, src = null;
  for (var i = 0; i < CAND.length; i++) {
    var el = document.querySelector(CAND[i]);
    if (el) {
      strip(el);
      if ((el.innerText || '').trim().length >= 200) { body = el; src = CAND[i]; break; }
    }
  }
  if (!body) {
    // 启发式：段落数×60 + 文本长度 + 图片×30，取最高分（排除嵌套的小容器）
    var best = null, bestScore = 0;
    var divs = document.querySelectorAll('div,section,article,td');
    for (var j = 0; j < divs.length; j++) {
      var d = divs[j];
      var ps = d.querySelectorAll('p').length;
      if (ps < 3) continue;
      var len = (d.innerText || '').trim().length;
      if (len < 200) continue;
      var imgs = d.querySelectorAll('img').length;
      var score = ps * 60 + len + imgs * 30 - d.querySelectorAll('div').length * 5;
      if (score > bestScore) { bestScore = score; best = d; }
    }
    if (best) { strip(best); body = best; src = 'heuristic:' + bestScore; }
  }
  if (!body) return '{"ok":0,"why":"no-container"}';

  // 3) 克隆 + 清洗
  var c = body.cloneNode(true);
  // 去掉一切内联样式（原站的 font-size:14px / width:750px 这几条是最致命的）
  try { c.querySelectorAll('[style]').forEach(function(e){ e.removeAttribute('style'); }); } catch(e) {}
  try {
    c.querySelectorAll('img,video,iframe').forEach(function(e){
      e.removeAttribute('width'); e.removeAttribute('height');
      var lazy = e.getAttribute('data-src') || e.getAttribute('data-original') || e.getAttribute('data-lazy-src');
      if (lazy && (!e.getAttribute('src') || /blank|spacer|loading|placeholder/i.test(e.getAttribute('src')))) e.setAttribute('src', lazy);
      var s = e.getAttribute('src') || '';
      if (/blank\.(gif|png)|spacer|pixel|1x1/i.test(s)) { e.remove(); return; }
      e.setAttribute('loading', 'lazy');
      e.setAttribute('decoding', 'async');
      e.setAttribute('referrerpolicy', 'no-referrer');
    });
  } catch(e) {}
  // 图片外层链接只留图，避免点一下跳出 App 内容
  try {
    c.querySelectorAll('a').forEach(function(a){
      var onlyImg = a.querySelector('img') && (a.innerText || '').trim().length === 0;
      if (onlyImg) { a.replaceWith(a.querySelector('img')); }
    });
  } catch(e) {}
  // 空的 p / div / 纯分隔符
  try {
    c.querySelectorAll('p,div,span,section').forEach(function(e){
      if (e.querySelector('img,video,table,iframe')) return;
      var t = (e.innerText || '').replace(/\s|&nbsp;/g, '');
      if (t.length === 0) e.remove();
    });
  } catch(e) {}
  // 嵌套的单层 div 直接展开，少一层就少一层布局不确定性
  try {
    for (var k = 0; k < 3; k++) {
      c.querySelectorAll('div').forEach(function(d){
        if (d.children.length === 1 && d.children[0].tagName === 'DIV' && !d.id && !d.className) {
          d.replaceWith(d.children[0]);
        }
      });
    }
  } catch(e) {}

  // 4) 标题与元信息
  var h1 = document.querySelector('h1');
  var title = h1 ? (h1.innerText || '').trim() : '';
  if (!title) title = (document.title || '').split(/[_|\-–]/)[0].trim();
  var metaBits = [];
  try {
    // 东财把「时间 / 作者」放在 #topbox .infos .item 里（正文容器之外），
    // 新浪是 #pubtime_baidu / #source_baidu，其它站再兜底 class*=time。
    var metaPool = ['#topbox .infos .item','.infos .item','#pubtime_baidu','#source_baidu',
                    '.time','.date','[class*=time]','[class*=date]','.source','[class*=source]','.origin'];
    for (var m = 0; m < metaPool.length; m++) {
      var me = document.querySelector(metaPool[m]);
      if (me) { var t2 = (me.innerText || '').trim(); if (t2 && t2.length <= 60 && t2.indexOf('作者') !== 0 && metaBits.indexOf(t2) < 0 && metaBits.length < 2) metaBits.push(t2.replace(/[：:]\s*$/, '')); }
    }
  } catch(e) {}
  var host = location.hostname.replace(/^www\./, '');

  // 5) 重建 body
  var chars = 0, imgs = 0;
  try { chars = (c.innerText || '').length; imgs = c.querySelectorAll('img').length; } catch(e) {}
  var html = '<div class="os-art">'
    + (title ? '<h1>' + title.replace(/</g, '&lt;') + '</h1>' : '')
    + '<div class="os-meta">' + (metaBits.length ? metaBits.join(' · ') + ' · ' : '') + host + '</div>'
    + c.innerHTML
    + '<div class="os-tail">来源：' + host + ' · 由 Ceres 阅读模式重排，原文排版与广告已移除。</div>'
    + '</div>';
  try {
    document.body.innerHTML = html;
    document.documentElement.style.background = getComputedStyle(document.body).backgroundColor;
  } catch(e) { return '{"ok":0,"why":"rebuild"}'; }
  window.scrollTo(0, 0);
  return '{"ok":1,"chars":' + chars + ',"imgs":' + imgs + ',"src":"' + src + '"}';
})();
""".trimIndent()
}


private fun webErrorText(code: Int?, desc: String): String = when {
    desc.contains("CLEARTEXT", true) || code == WebViewClient.ERROR_UNSUPPORTED_SCHEME ->
        "这个链接是 http 明文地址，系统禁止客户端直接访问。可以点「在浏览器打开」，浏览器不受这条限制。"
    code == WebViewClient.ERROR_HOST_LOOKUP -> "域名解析失败，检查一下网络连接。"
    code == WebViewClient.ERROR_TIMEOUT -> "加载超时，发布方服务器响应太慢。"
    code == WebViewClient.ERROR_CONNECT || code == WebViewClient.ERROR_FAILED_SSL_HANDSHAKE ->
        "连不上发布方服务器（或证书校验失败）。"
    else -> "网页没有打开" + if (desc.isNotBlank()) "：$desc" else "。"
}

/** 用系统浏览器打开（WebView 拦不住的限制，浏览器能处理）。 */
private fun openInBrowser(ctx: android.content.Context, url: String) {
    if (url.isBlank()) return
    runCatching {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/** 失败说明面板：图标 + 原因 + 两个 40dp 按钮（不依赖 component 包，app 模块自己画）。 */
@Composable
private fun WebErrorPanel(
    message: String,
    onRetry: () -> Unit,
    onExternal: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier.fillMaxSize().background(scheme.background.copy(alpha = 0.96f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                "网页打不开",
                style = MaterialTheme.typography.titleMedium,
                color = scheme.onSurface,
            )
            Box(Modifier.height(8.dp))
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            Box(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PanelButton("重试", filled = false, onClick = onRetry)
                PanelButton("在浏览器打开", filled = true, onClick = onExternal)
            }
        }
    }
}

@Composable
private fun PanelButton(text: String, filled: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier
            .height(40.dp)
            .background(
                if (filled) scheme.primary else scheme.surfaceContainerHigh,
                RoundedCornerShape(20.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge,
            color = if (filled) scheme.onPrimary else scheme.onSurface,
            maxLines = 1,
        )
    }
}
