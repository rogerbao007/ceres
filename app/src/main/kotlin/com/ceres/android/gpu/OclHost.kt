/*
 * OclHost.kt —— 把 OclFilter 接成 ui 侧的 GpuCompute.Host（2026-12-04）。
 *
 * 为什么要注入而不是让 ui 直接依赖 android.gpu 包：
 *   `:ui` 要被 `:preview`（纯 JVM，无 android.*、无 native 库）编译。
 *   如果 ui 里出现 `import com.ceres.android.gpu.*`，preview 立刻编不过。
 *   所以唯一的耦合是 `GpuCompute.Host` 这个接口，实现留在 :app。
 */
package com.ceres.android.gpu

import com.ceres.ui.perf.ComputeEngine
import com.ceres.ui.perf.GpuCompute
import com.ceres.data.ScreenFilter

class OclHost : GpuCompute.Host {

    override fun status(): GpuCompute.Status {
        val t0 = System.nanoTime()
        val ok = OclFilter.available
        val ms = ((System.nanoTime() - t0) / 1_000_000L).toInt()
        val detail = if (ok) {
            OclFilter.detail
        } else {

            OclFilter.detail.ifBlank { "OpenCL 不可用（原因未记录）" }
        }
        return GpuCompute.Status(ok, detail, ms)
    }

    override fun screen(columns: ComputeEngine.Columns, filter: ScreenFilter, outCap: Int): IntArray? =
        OclFilter.screen(columns, filter, outCap)
}
