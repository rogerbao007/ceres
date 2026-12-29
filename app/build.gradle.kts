import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    // 只消费（不录制）：读 src/main/baseline-prof.txt，产出 assets/dexopt/baseline.prof
    id("androidx.baselineprofile")
}

// Lock Android shipping graphs only. Desktop dependencies vary by host OS.
dependencyLocking { lockMode.set(LockMode.STRICT) }
val lockedGraphs = setOf("debugCompileClasspath", "debugRuntimeClasspath", "releaseCompileClasspath", "releaseRuntimeClasspath")
configurations.configureEach {
    if (name in lockedGraphs) resolutionStrategy.activateDependencyLocking()
}
tasks.register("checkLockedGraphs") {
    doLast {
        lockedGraphs.sorted().forEach { graph ->
            val modules = configurations.getByName(graph).resolvedConfiguration.resolvedArtifacts
            check(modules.isNotEmpty())
            println("$graph: ${modules.size}")
        }
    }
}

// ── 版本唯一来源 ───────────────────────────────────────────────────────────
// 读根目录 version.properties，Android 的 versionCode/versionName 与 UI 里显示的版本
// 都由它派生（UI 那份由 generateAppVersionSource 生成，见文件末尾）。
val appVersion: Properties = Properties().apply {
    rootProject.file("version.properties").inputStream().use { load(it) }
}
val appVersionCode: Int = appVersion.getProperty("versionCode").trim().toInt()
val appVersionName: String = appVersion.getProperty("versionName").trim()

android {
    namespace = "com.ceres.android"
    compileSdk = 35
    // Must be pinned: AGP 8.7 defaults to 34.0.0, and auto-installing it triggers a
    // setExecutablePermission crash ("Collection is empty") on this filesystem.
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.ceres.android"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        // 随包日线基础库的**种子标识**（tools/seed_db.sh 写入 assets/seeddb/seed-id.txt）。
        // 为什么不用文件 mtime/hash：那要扫 35MB，而且配置期读文件会让 Gradle 把大目录当输入、
        // 每次构建都重算 hash。种子脚本写一行 `yyyyMMdd-<只数>` 就够用——换种子必然换这一行。
        buildConfigField("String", "SEED_DB_ID", "\"" + (file("src/main/assets/seeddb/seed-id.txt")
            .takeIf { it.isFile }?.readText()?.trim() ?: "") + "\"")
    }

    // Compose UI and data layer are shared with :preview (plain source dirs, not modules).
    sourceSets.getByName("main") {
        java.srcDirs("src/main/kotlin", "../ui/src/main/kotlin", "../data/src/main/kotlin")
        res.srcDirs("src/main/res")
        // native 层（OpenCL 算力桥）：由 tools/ocl_build.sh 预编译好放在 jniLibs，
        // **不走 externalNativeBuild** —— Google NDK 只发 x86_64 宿主的 clang，

        jniLibs.srcDirs("src/main/jniLibs")
        // Escape hatch used by buildsmith to type-check the tree while a shared file is still

        (project.findProperty("extraUiSource") as String?)?.let { java.srcDir(it) }
    }

    // ── 签名：debug 也走**仓库自带**的 tools/debug.keystore（2026-12-01 事故）──
    // AGP 默认用 `$HOME/.android/debug.keystore`（AGP 自己生成的那把），与仓库里那把
    // 的证书指纹完全不同（ad14…af98 vs 5701…b1fb）。后果：`tools/build.sh` 出的包能覆盖安装，

    // 直接拒绝（签名不符）。出现在 2.0.7 上就是这个形状。
    // 现在把 debug 也钉到仓库密钥：两条路径产出的包签名必然一致，不再依赖"记得走 build.sh"。
    //

    // 见 .gitignore）。所以这里改成"文件在才钉"：

    //   · 没有（干净 clone / 发布快照）→ **不设置** storeFile，交回 AGP 默认
    //     （$HOME/.android/debug.keystore，首次 assembleDebug 自动生成；口令/别名同为
    //     android / androiddebugkey）。这样 fresh clone 也能直接构建，且 tools/build.sh
    //     的回退选的是**同一把**钥匙，两边签名仍一致。
    // 想换项目密钥：放回 tools/debug.keystore 即可，无需改代码。
    signingConfigs {
        getByName("debug") {
            val repoDebugKs = rootProject.file("tools/debug.keystore")
            if (repoDebugKs.isFile) {
                storeFile = repoDebugKs
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
        }
        debug {
            // **不加 `.debug` 后缀**：debug 与 release 共用同一个 applicationId
            // （`com.ceres.android`），装哪个都是同一个应用，数据也同一份。

            // 否则 AGP 默认 `$HOME/.android/debug.keystore`；`tools/build.sh` 的重签按同一顺序挑钥匙，
            // 所以"assembleDebug 产物"与"build.sh 产物"签名一致，可互相覆盖安装。
            // 这一行是 `buildTypes.debug.signingConfig`（合法标准写法），不是给 debug 自己赋值。
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/DEPENDENCIES")
    }

    // 随包日线基础库（assets/seeddb/seed.zip，19MB）**原样存**，不让 aapt 再压一遍：
    // ①它已经是 deflate 过的，二次压缩几乎无收益；②`compressReleaseAssets` 处理大体量资产时
    // 会在守护进程里吃掉上千 MB —— 2026-12-14 在空闲 2GB 的机器上连挂三次
    // (`Gradle build daemon disappeared unexpectedly`，earlyoom 优先杀 java)。
    // 解压由 App 首次启动时 `BundledDb` 做（边解边落盘，一两秒）。
    androidResources {
        noCompress += listOf("zip")
    }

    lint {

        // `abortOnError = false` + `checkReleaseBuilds = false` —— lint 每次都跑、每次都出数，
        // 但**永远不会让构建失败**，于是「Error 3 / Warning 164」这个真实基线没人管，
        // 也就没人知道下次是哪一条新错误混进去的。审计抓到的三条 Error 已全部修掉
        // （QuantScreens.kt 缩进、MainActivity 的 remember-return-Unit、App.kt 的未用
        // Scaffold padding），所以现在可以把开关翻过来：从此新 Error 直接阻断构建。
        //
        // 为什么不开 `warningsAsErrors`：Warning 164 里 DefaultLocale 占 123 条，那是
        // 「数字格式化没带 Locale」——中文目标语言下跟着系统语言走其实是我们想要的行为，
        // 全改成 Locale.US 会引入另一类风险。分级推进：先让 Error 阻断，Warning 只登记。
        abortOnError = true
        checkReleaseBuilds = true
        // 显式忽略的类别写在这里，附理由（没有就不写）。留空 = 默认规则集全开。
        // 安全/恶意代码类不在 `disable` 里出现，意味着它们仍会报出并阻断。
        checkDependencies = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    // 后台预警检查（15 分钟周期，系统下限）。用 WorkManager 而不是 AlarmManager：
    // 我们要的是"大致每 15 分钟看一眼"，不需要精确唤醒，也就不需要 SCHEDULE_EXACT_ALARM 这种重权限。
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Provides the Theme.Material3.* XML themes referenced from res/values/themes.xml
    implementation("com.google.android.material:material:1.12.0")

    // 首启后台 AOT：把 assets/dexopt/baseline.prof 写进 code-cache，交给系统空闲时做 speed-profile 编译。
    // 版本钉死 1.4.0（Aliyun google 镜像已确认 200）；不要升到 1.4.1 及以上未经真机验证的版本。
    implementation("androidx.profileinstaller:profileinstaller:1.4.0")

    debugImplementation("androidx.compose.ui:ui-tooling")

}

/**
 * 1.9.7 AOT —— 把手写的 HSPL 规则变成真正进包的 `assets/dexopt/baseline.prof(+.profm)`。
 *
 * 为什么需要这段：AGP 8 已经**不再**自动把 `src/main/baseline-prof.txt` 打进 assets（实测
 * `unzip -l app-debug.apk | grep dexopt` 里只有 profileinstaller 的 6 字节版本文件）。
 * 而 `androidx.baselineprofile` 插件在 app 侧只创建 `mergeDebugArtProfile` /
 * `compileDebugArtProfile` 两个任务，却不把它们接进 `assembleDebug`（producer 侧那个
 * `:baselineprofile` 模块只做「设备录制后收集」，不消费手写 txt）。
 *
 * 所以这里自己做三件事：
 *   1) 依赖 AGP 自己的 `compile<Variant>ArtProfile`（它用 com.android.tools.profgen 把
 *      合并后的 baseline-prof.txt 解析成二进制，并按真实 dex 算校验和——校验和必须对，
 *      否则 ART 会静默忽略 profile）；
 *   2) 把产物 `baseline.prof` / `baseline.profm` 收进一个 generated assets 目录的 `dexopt/` 下；
 *   3) 用 `variant.sources.assets.addGeneratedSourceDirectory` 把该目录挂进资源合并，
 *      于是 release/debug 包都会带上它。
 *
 * 只依赖 AGP 内部产物路径（`intermediates/binary_art_profile/<variant>/compile…ArtProfile`），
 * AGP 升级时若挪了位置，这里会拿到空目录——`tools/smoke/.../AotResearchProbe.kt` 会报出来。
 */
abstract class GenerateAotAssets : DefaultTask() {
    /** AGP `compile<Variant>ArtProfile` 的产物目录（baseline.prof / baseline.profm）。 */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val profFiles: ConfigurableFileCollection

    /** 挂进 assets 的根目录，最终形成 assets/dexopt/baseline.prof。 */
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copyProfiles() {
        val dst = outputDir.get().asFile.resolve("dexopt")
        dst.deleteRecursively()
        dst.mkdirs()
        profFiles.files.filter { it.isFile }.forEach { f ->
            f.copyTo(dst.resolve(f.name), overwrite = true)
            logger.lifecycle("AOT: ${f.name} -> assets/dexopt/${f.name} (${f.length()} B)")
        }
    }
}

androidComponents {
    onVariants { variant ->
        val variantCap = variant.name.replaceFirstChar { it.uppercase() }
        val compileTaskName = "compile${variantCap}ArtProfile"
        val aotAssets = tasks.register<GenerateAotAssets>("generate${variantCap}AotAssets") {
            group = "build"
            description = "把 ${variant.name} 的二进制 baseline profile 放进 assets/dexopt/（1.9.7）"
            dependsOn(compileTaskName)
            profFiles.from(
                fileTree(layout.buildDirectory.dir("intermediates/binary_art_profile/${variant.name}/$compileTaskName")) {
                    include("baseline.prof")
                },
                fileTree(layout.buildDirectory.dir("intermediates/binary_art_profile_metadata/${variant.name}/$compileTaskName")) {
                    include("baseline.profm")
                }
            )
        }
        // 2026-12-14：**默认不再注入**。AGP 8.9 自己就会把 `compile<variant>ArtProfile` 的产物
        // 打成 `assets/dexopt/baseline.prof` + `baseline.profm`（实测 `unzip -l` 两件都在，9311B/434B）；
        // 我们再注入一次同一路径 → `packageRelease` 直接失败：
        //   「Zip file … already contains entry 'assets/dexopt/baseline.prof', cannot overwrite」
        // 保留开关是给"AGP 哪天不再自动打包"留的回退，默认关。
        if (providers.gradleProperty("ceres.aotAssets").orNull == "1") {
            variant.sources.assets?.addGeneratedSourceDirectory(aotAssets) { it.outputDir }
        }
    }
}

// ── 生成 AppVersion.kt（与 version.properties 同源）─────────────────────────
// 为什么不是直接用 AGP 的 BuildConfig：`ui/` 源码被 `:app` 与 `:preview` **两个模块共同编译**，
// 而 `:preview` 是纯 Kotlin JVM 模块、没有 BuildConfig。用 BuildConfig 会让 ui 编不进 preview，
// 出图链路整条断掉。所以版本信息也走"同一份生成源码"这条路：两边各生成一份同名文件。
abstract class GenerateAppVersionSource : DefaultTask() {
    @get:InputFile
    abstract val propsFile: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val p = Properties().apply { propsFile.get().asFile.inputStream().use { load(it) } }
        val code = p.getProperty("versionCode").trim()
        val name = p.getProperty("versionName").trim()
        val out = outputDir.get().file("com/ceres/ui/screen/AppVersion.kt").asFile
        out.parentFile.mkdirs()
        out.writeText(
            """
            |// 生成文件，不要手改。来源：仓库根 version.properties
            |// 生成任务：:app:generateAppVersionSource / :preview:generateAppVersionSource
            |package com.ceres.ui.screen
            |
            |/** 版本号代码（APK 的 versionCode），与 version.properties 同源。 */
            |internal const val APP_VERSION_CODE: Int = $code
            |
            |/** 版本名（界面显示、备份头、诊断日志），与 version.properties 同源。 */
            |internal const val APP_VERSION: String = "$name"
            |
            """.trimMargin()
        )
    }
}

val generateAppVersionSource by tasks.registering(GenerateAppVersionSource::class) {
    propsFile.set(rootProject.file("version.properties"))
    outputDir.set(layout.buildDirectory.dir("generated/appVersion/kotlin"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.java?.addGeneratedSourceDirectory(generateAppVersionSource) { it.outputDir }
    }
}
