package com.ceres.preview

import kotlin.system.exitProcess

/**
 * 探针统一出口（`ProbeGate`：避免与 RenderPerf.kt 里 `private class Probe` 撞名）。
 *
 * 为什么要有它：曾经有 20 多支探针只 `println("RESULT pass=… fail=N")` 就结束，
 * **退出码永远是 0**。于是任何"看退出码"的调用方都会假绿：
 *
 *  - `./tools/gbuild.sh :preview:briefsStoreCheck` → BUILD SUCCESSFUL（断言其实失败了）
 *  - `gbuild … && echo ok` → 照样 echo ok
 *  - `timeout 60 ./gradlew … ; echo $?` → 0
 *
 * `verify.sh` 之所以还能红，纯粹是因为它另外 grep 了 stdout 文本 —— 一旦哪天改成按
 * 退出码判定，或者某支探针改成"只写文件不打印"，失败就彻底静默了。
 *
 * 约定：**探针的 `main` 结尾必须调用 `ProbeGate.exit(fail)`**（打印由探针自己负责，
 * 这里只管退出码 + flush，避免 stdout 被吞）。
 *
 * 注意：本文件与探针同包、且**没有顶层入口函数**，所以 `-PprobeMain=<某支探针>` 时会被
 * `prepareProbeSources` 当成"公共 helper"一起平铺进 `build/gen/probes` 参与编译，不需要注册。
 * 反过来说：注释里千万别写那 8 个字符（`fun ma` + `in`），Gradle 侧的裁剪是**按文本**判定的，
 * 写了就会被当成"另一支探针"排除掉，症状是 `Unresolved reference 'ProbeGate'`。
 */
object ProbeGate {

    /**
     * 用失败条数收尾：`fail > 0` 退出码 1，否则 0。
     *
     * 返回类型**必须是 `Unit` 而不是 `Nothing`**：探针的 `main` 没有显式返回类型，
     * 若最后一个语句是返回 `Nothing` 的调用，Kotlin 会报
     * `Return type 'Nothing' needs to be specified explicitly`（实测 `ContractFuzzProbe` 撞上）。
     */
    fun exit(fail: Int): Unit {
        System.out.flush()
        System.err.flush()
        exitProcess(if (fail > 0) 1 else 0)
    }

    /** `pass`/`fail` 都传的写法，方便新探针直接用。 */
    fun exit(pass: Int, fail: Int): Unit {
        System.out.flush()
        System.err.flush()
        exitProcess(if (fail > 0) 1 else 0)
    }
}
