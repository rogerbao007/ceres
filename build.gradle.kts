plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.jvm") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
    id("org.jetbrains.compose") version "1.7.3" apply false
    // 1.9.7 AOT：消费型 baseline profile 插件 —— 把 app/src/main/baseline-prof.txt 编成
    // assets/dexopt/baseline.prof（AGP 8 起旧的隐式路径已移除，必须显式加插件）
    id("androidx.baselineprofile") version "1.3.4" apply false
}

tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}
