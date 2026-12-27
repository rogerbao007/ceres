import java.util.Properties

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

kotlin {
    jvmToolchain(17)
}

// Same shared sources as :app — this is what makes offscreen screenshots pixel-identical.
sourceSets.getByName("main") {
    java.srcDirs("src/main/kotlin", "../ui/src/main/kotlin", "../data/src/main/kotlin")
    (project.findProperty("extraUiSource") as String?)?.let { java.srcDir(it) }
}

// 探针（tools/smoke/**）：18 个文件都在 package com.ceres.preview 里各有一个顶层 fun main()，
// 混进 main 会让 :preview:compileKotlin 报 "Conflicting overloads"（同包多 main），出图链路直接停摆。
// 所以单独一个 source set：main 保持干净，探针用 :preview:probe 或具名 task 跑。
val probes by sourceSets.creating {
    java.srcDir("../tools/smoke")
}

configurations["probesImplementation"].extendsFrom(configurations["implementation"])
configurations["probesRuntimeOnly"].extendsFrom(configurations["runtimeOnly"])

// 探针大量引用 data/ 里的 `internal` 符号（Em / Tencent / EmCircuit …）。probes 是独立编译单元，
// 需要把 main 的产物加成 friend module，等价于 Kotlin 给 test 源集做的处理。
// 探针编译裁剪：73 个探针文件在同一 package 里各有一个顶层 `fun main(...)`，一起编译必然
// "Conflicting overloads"（同包同签名）—— 整条探针链路停摆过一次（charts 因此拿不到帧时间）。
// 现在按 `-PprobeMain=com.ceres.preview.XxxProbeKt` 只编「那一支 + 无 main 的公共 helper」：
//   * 不再互相撞签名；
//   * 单次编译文件数从 73 降到个位数，探针迭代等待时间跟着降一个量级；
//   * 不带 `-PprobeMain` 时（IDE / :preview:classes）保持原来的全编行为，只是会报冲突 ——
//     所以出图链路只走 `render`（依赖 `classes`，不碰 probes），互不影响。
val probeMainName = providers.gradleProperty("probeMain").orNull
// 选定单支探针时，把「那一支 + 无 main 的公共 helper」同步到 build/gen/probes 再编译：
// 任务级 setSource 在 Kotlin 2.0 的 KotlinCompileTool 上不可用（不是 SourceTask），
// 改源集目录最稳，也不会影响 `:preview:render`（它只依赖 main）。
if (probeMainName != null) {
    val wanted = probeMainName.substringAfterLast('.').removeSuffix("Kt") + ".kt"
    val genDir = layout.buildDirectory.dir("gen/probes")
    // 名单在配置期算好（读 73 个小文件，几十毫秒），再平铺拷进 gen 目录：
    // 用 `exclude { readText() }` 会让 Gradle 把文件内容当输入属性，报
    // "Cannot access input property … Could not list contents of directory"。
    // 平铺是安全的 —— Kotlin 的 facade 类名只由文件名决定，目录结构与 `package` 声明无关。
    val srcRoot = file("../tools/smoke")
    // 判"这一支有没有顶层 main"用**行首正则**，不用 `text.contains("fun main")`：
    // 注释里写一句「不要写 fun main」就会把公共 helper（ProbeUtil.kt 的 ProbeGate）判成探针本体、
    // 从 helper 集合里剔掉 → 13 支探针集体 `Unresolved reference 'ProbeGate'`（2026-11-26 真发生）。
    val topLevelMain = Regex("(?m)^\\s*fun\\s+main\\s*\\(")
    val keep = srcRoot.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .filter { it.name == wanted || !topLevelMain.containsMatchIn(it.readText()) }
        .toList()
    val prep = tasks.register<Sync>("prepareProbeSources") {
        from(keep)
        into(genDir)
        eachFile { path = name } // 平铺
        includeEmptyDirs = false
    }
    probes.java.setSrcDirs(listOf(genDir))
    tasks.named("compileProbesKotlin") { dependsOn(prep) }
}
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileProbesKotlin") {
    val mainClasses = provider { sourceSets.getByName("main").output.classesDirs.files }
    compilerOptions.freeCompilerArgs.addAll(
        mainClasses.map { dirs -> listOf("-Xfriend-paths=" + dirs.joinToString(",") { it.absolutePath }) }
    )
}

dependencies {
    implementation(compose.runtime)
    implementation(compose.foundation)
    implementation(compose.animation)
    implementation(compose.material3)
    implementation(compose.ui)
    implementation(compose.materialIconsExtended)
    implementation(compose.desktop.currentOs) // pulls skiko-awt-runtime-linux-arm64 on aarch64
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
    // ui/ 是 Android 与 Desktop 共用的源码集：`ui/.../component/Load.kt` 用了
    // androidx.lifecycle.compose.LocalLifecycleOwner，桌面侧必须有对应的 MPP 实现，
    // 否则 :preview:compileKotlin 全红、所有人都出不了图。版本已在 gradle 缓存里（离线可用）。
    implementation("org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose:2.8.4")
    // 交互探针（FundUiProbe 等）需要语义树：ImageComposeScene.roots 已废弃且不再跟踪 root，
    // 官方离屏测试 API 是 SkikoComposeUiTest（同版本、走 skiko 软件光栅，无需显示器）。
    implementation("org.jetbrains.compose.ui:ui-test:1.7.3")

    // 探针要能看见 ui/ data/ 与 preview 自己的类
    "probesImplementation"(sourceSets.getByName("main").output)
}

compose.desktop {
    application {
        mainClass = "com.ceres.preview.MainKt"
    }
}

// ───────────────────────── 出图（唯一链路，优先级最高） ─────────────────────────
// Usage: ./gradlew :preview:render -PrenderArgs="Home /abs/out.png 1080 2400"
tasks.register<JavaExec>("render") {
    group = "verification"
    description = "Render a Compose screen offscreen to PNG."
    dependsOn("classes")
    mainClass.set("com.ceres.preview.MainKt")
    classpath = sourceSets.getByName("main").runtimeClasspath
    systemProperty("java.awt.headless", "true")
    // 渲染后端：默认软件光栅（任何机器都能跑），-PrenderApi=OPENGL 走宿主 GPU。
    // 注意这是 JVM 系统属性，优先级高于环境变量 SKIKO_RENDER_API，所以这里必须能覆盖；
    // tools/shot.sh 的 --gpu / --sw 就是通过 -PrenderApi 传进来的。
    systemProperty("skiko.renderApi", (project.findProperty("renderApi") as String?) ?: "SOFTWARE")
    // skiko unpacks libskiko-linux-arm64.so into "${user.home}/.skiko/<hash>". $HOME here is a
    // directory that does not exist, so mkdirs() silently fails and the JVM dies inside
    // File.createTempFile with "IOException: No such file or directory". Point skiko at a dir we own.
    val skikoData = layout.buildDirectory.dir("skiko").get().asFile
    doFirst { skikoData.mkdirs() }
    systemProperty("skiko.data.path", skikoData.absolutePath + "/")
    systemProperty("java.io.tmpdir", skikoData.absolutePath)
    maxHeapSize = "1g"
    jvmArgs("-XX:MaxMetaspaceSize=256m")
    val raw = (project.findProperty("renderArgs") as String?)
    if (!raw.isNullOrBlank()) args(raw.split(" ").filter { it.isNotEmpty() })
    // 透传 `preview.*` 开关（2026-12-15）：`liveBudgetMs` / `debugQuant` 这类只在核校时打开的
    // 开关，必须真进到**渲染子进程**。之前只认 `-PrenderApi`，`-Dpreview.xxx` 传进来会被静默丢掉 ——
    // 于是"加了调试打印却看不到"、"拉长出图预算却没生效"这种假阴性。
    project.properties
        .filterKeys { it.startsWith("preview.") }
        .forEach { (k, v) -> systemProperty(k, v.toString()) }
    // 本地库根：出图进程必须能读到**同一份**库，否则卡片里的"已扫/命中"全是空库口径
    // （实测：不传时 hub 的长线/中线永远 loading=true、短线落回榜单 20 只样本）。
    (project.findProperty("preview.localdbDir") as String?)
        ?.takeIf { it.isNotBlank() }
        ?.let { systemProperty("ceres.localdb.dir", it) }
}

// ───────────────────────── 探针（tools/smoke/**，不参与出图） ─────────────────────────
// 直接跑 JVM（绕过 Gradle）时需要的 classpath，写一次即可，用于精确计时：
//   ./tools/gbuild.sh :preview:renderCp -q && java -cp "$(cat preview/build/render-cp.txt)" …
tasks.register("renderCp") {
    group = "verification"
    description = "Write preview main runtimeClasspath to build/render-cp.txt (for direct java timing)."
    val cp = sourceSets.getByName("main").runtimeClasspath
    val out = layout.buildDirectory.file("render-cp.txt")
    inputs.files(cp)
    outputs.file(out)
    doLast {
        out.get().asFile.writeText(cp.files.joinToString(":") { it.absolutePath })
    }
}


fun org.gradle.api.tasks.JavaExec.skikoHeadless(buildDir: org.gradle.api.file.DirectoryProperty) {
    val dir = buildDir.dir("skiko").get().asFile
    doFirst { dir.mkdirs() }

    // 实测一个不设上限、连渲几十页的探针能吃到 6.9G RSS（skiko 位图 + 场景不释放），
    // 直接把 MemAvailable 压到 2.5G 以下。这里钉住 1G 堆，探针自己要分批渲染。
    maxHeapSize = "1g"
    jvmArgs("-XX:MaxMetaspaceSize=256m")
    systemProperty("skiko.renderApi", "SOFTWARE")
    systemProperty("skiko.data.path", dir.absolutePath + "/")
    systemProperty("java.io.tmpdir", dir.absolutePath)
}

/** 给探针注册一个 JavaExec：统一 UTF-8 输出、统一 classpath。 */
fun probeTask(taskName: String, mainClassName: String, desc: String) =
    tasks.register<JavaExec>(taskName) {
        group = "verification"
        description = desc
        dependsOn("probesClasses")
        mainClass.set(mainClassName)
        systemProperty("file.encoding", "UTF-8")

        // （IntradaySessionProbe 的凌晨场归属、MarketClock 的时段判定、DayPolicy 的交易时段档位）。
        // 以前只固定了文件编码，没固定 TZ —— 换台非东八区的机器或改系统时区跑，
        // 同一份代码会得出不同结论，而报告里看不出来是环境还是代码变了。
        jvmArgs(
            "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
            "-Duser.timezone=Asia/Shanghai",
            "-Duser.language=zh", "-Duser.country=CN",
        )
        skikoHeadless(layout.buildDirectory)
        classpath = probes.runtimeClasspath
    }

// 通用入口，新增探针不必再改本文件：
//   ./tools/gbuild.sh :preview:probe -PprobeMain=com.ceres.preview.UnitsCheckKt --offline --console=plain -q
tasks.register<JavaExec>("probe") {
    group = "verification"
    description = "Run any tools/smoke probe: -PprobeMain=com.ceres.preview.XxxKt [-PprobeArgs=\"a b\"]"
    dependsOn("probesClasses")
    val main = (project.findProperty("probeMain") as String?)
        ?: throw GradleException("missing -PprobeMain=com.ceres.preview.XxxKt")
    mainClass.set(main)
    systemProperty("file.encoding", "UTF-8")

    // 只在具名 task 上固定等于没固定。
    jvmArgs(
        "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
        "-Duser.timezone=Asia/Shanghai",
        "-Duser.language=zh", "-Duser.country=CN",
    )
    // 探针里只要碰 ImageComposeScene 就需要这三条（见 skikoHeadless 上的注释），
    // 否则每次都得手搓 classpath + -D 参数绕开 Gradle。
    skikoHeadless(layout.buildDirectory)
    classpath = probes.runtimeClasspath
    val raw = (project.findProperty("probeArgs") as String?)
    if (!raw.isNullOrBlank()) args(raw.split(" ").filter { it.isNotEmpty() })
}

probeTask("apiCheck", "com.ceres.preview.ApiCheckKt",
    "Hit every MarketRepository endpoint with real network data.")
probeTask("tdxCheck", "com.ceres.preview.TdxCheckKt",
    "Exercise the TDX 7709 binary protocol client against live servers.")
probeTask("bondCheck", "com.ceres.preview.BondCheckKt",
    "Verify the convertible-bond pool data layer live (list/detail/sanity/intraday).")
probeTask("finCheck", "com.ceres.preview.FinCheckKt",
    "Verify the financials data layer live (A-share / HK / US + unit checks).")
probeTask("axdataCheck", "com.ceres.preview.AxdataCheckKt",
    "Verify the ported AxData sources, latency probe and the network gate live.")
probeTask("quoteCheck", "com.ceres.preview.QuoteProbeKt",
    "Single-quote probe across sources.")
probeTask("consistencyCheck", "com.ceres.preview.ConsistencyCheckKt",
    "Cross-source / cross-market quote consistency regression (live network).")
probeTask("newsCheck", "com.ceres.preview.NewsCheckKt",
    "News article extraction + prefetch hit-rate probe (live network).")
probeTask("unitsCheck", "com.ceres.preview.UnitsCheckKt",
    "Unit-matrix regression: decimal / lots / amount / finance multipliers (live network).")
probeTask("factorCheck", "com.ceres.preview.FactorCheckKt",
    "Quant factor laboratory probe.")
probeTask("localCheck", "com.ceres.preview.LocalCheckKt",
    "Local cache / snapshot layer probe.")
probeTask("marketCheck", "com.ceres.preview.MarketCheckKt",
    "Market-mode routing probe (A/HK/US/futures).")
probeTask("perfCheck", "com.ceres.preview.PerfCheckKt",
    "Performance budget probe.")
probeTask("renderPerf", "com.ceres.preview.RenderPerfKt",
    "Offscreen render timing probe.")
probeTask("concurrencyCheck", "com.ceres.preview.ConcurrencyCheckKt",
    "Concurrency / request-gate probe.")
probeTask("indicatorCheck", "com.ceres.preview.IndicatorCheckKt",
    "Indicator math probe.")
probeTask("srCheck", "com.ceres.preview.SrCheckKt",
    "Support/resistance probe.")
probeTask("failoverCheck", "com.ceres.preview.FailoverCheckKt",
    "Data-source failover probe.")
probeTask("watchlistCheck", "com.ceres.preview.WatchlistCheckKt",
    "Watchlist persistence probe.")
probeTask("bench", "com.ceres.preview.BenchKt",
    "Benchmark probe.")
probeTask("chartBench", "com.ceres.preview.ChartBenchKt",
    "Chart rendering benchmark probe.")

// 1.8.0「AI 分析团队」的五个闸门。任务名刻意不与上面 21 个重复（重名会让配置阶段直接炸）：
// analystCheck  → 五路分析师输出契约（有数据要带数字、无数据要中性降权）
// debateCheck   → 多空辩论/交易员/风控三段联动（轮次、点评反驳、涨停不追、风控否决）
// engineCheck   → 执行器行为（进度单调、出结果即停、可取消、关掉的维度不联网）
// sentimentCheck→ 情绪面/消息面/环境实跑（联网）
// boardCtxCheck → 板块上下文实跑（联网，涨跌家数/连板梯队/同类排名）
probeTask("analystCheck", "com.ceres.preview.AnalystCheckKt",
    "AI 分析团队：五位分析师的输出契约。")
probeTask("debateCheck", "com.ceres.preview.DebateCheckKt",
    "AI 分析团队：多空辩论 → 交易员 → 风控 → 组合经理。")
probeTask("engineCheck", "com.ceres.preview.EngineCheckKt",
    "AI 分析团队：执行器冷/热耗时预算（联网）。")
probeTask("engineContractCheck", "com.ceres.preview.EngineContractCheckKt",
    "AI 分析团队：执行器行为契约（进度单调/重复点即掐旧/取消后无 Stage/选项不发请求，零网络）。")
probeTask("sentimentCheck", "com.ceres.preview.SentimentCheckKt",
    "AI 分析团队：情绪面/消息面/当日环境实跑。")
probeTask("boardCtxCheck", "com.ceres.preview.BoardCtxCheckKt",
    "AI 分析团队：板块上下文实跑。")
probeTask("aotResearch", "com.ceres.preview.AotResearchProbeKt",
    "1.9.7 AOT：baseline-prof.txt 结构 / APK 内 assets/dexopt/baseline.prof 证据 / 首启主线程代价 / 首帧对照。")
probeTask("a11yProbe", "com.ceres.preview.A11yProbeKt",
    "1.9.11 无障碍：逐屏审计无名可点节点 + 按 contentDescription 定位并点击关键控件。")


// 1.7.0：`unitsCheck` 已在上面（`com.ceres.preview.UnitsCheckKt`）注册过一次，
// 这里再注册同一个任务名会让整个 :preview 构建在配置阶段就挂掉
// （`Cannot add task 'unitsCheck' as a task with that name already exists.`），


// ── 生成 AppVersion.kt（与 :app 同源，读仓库根 version.properties）─────────
// `ui/` 同时被 `:app` 与 `:preview` 编译，而版本常量必须只有一份来源。
// 两个模块各自生成同名文件（package com.ceres.ui.screen），谁也不会缺。
val previewVersionDir = layout.buildDirectory.dir("generated/appVersion/kotlin")

val generateAppVersionSource by tasks.registering {
    val props = rootProject.file("version.properties")
    inputs.file(props)
    outputs.dir(previewVersionDir)
    doLast {
        val p = Properties().apply { props.inputStream().use { load(it) } }
        val code = p.getProperty("versionCode").trim()
        val name = p.getProperty("versionName").trim()
        val out = previewVersionDir.get().file("com/ceres/ui/screen/AppVersion.kt").asFile
        out.parentFile.mkdirs()
        out.writeText(
            """
            |// 生成文件，不要手改。来源：仓库根 version.properties
            |package com.ceres.ui.screen
            |
            |internal const val APP_VERSION_CODE: Int = $code
            |internal const val APP_VERSION: String = "$name"
            |
            """.trimMargin()
        )
    }
}

kotlin.sourceSets.getByName("main").kotlin.srcDir(generateAppVersionSource)
