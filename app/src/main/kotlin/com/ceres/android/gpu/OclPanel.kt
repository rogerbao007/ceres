package com.ceres.android.gpu

import com.ceres.data.localdb.PanelAccel
import com.ceres.ui.perf.OclPanelJni
import com.ceres.ui.theme.DisplayPrefs


class OclPanel : PanelAccel.Impl {

    @Volatile private var tried = false
    @Volatile private var ready = false
    @Volatile private var handle = 0L
    @Volatile private var detail = "尚未探测"
    @Volatile private var calls = 0
    @Volatile private var lastMs = 0L

    override fun available(): Boolean {
        if (!DisplayPrefs.gpuCompute) return false
        if (tried) return ready
        synchronized(this) {
            if (tried) return ready
            tried = true
            val libOk = OclPanelJni.ensureLoaded()
            if (!libOk) { detail = "native 库加载失败：" + (OclPanelJni.loadError ?: "?"); return false }
            val h = runCatching { OclPanelJni.nativePanelOpen(emptyArray()) }.getOrElse {
                detail = "打开会话抛异常：" + (it.message ?: it::class.simpleName); 0L
            }
            if (h == 0L) { detail = "打开会话失败：" + (OclPanelJni.nativePanelDetail() ?: "?"); return false }
            handle = h
            ready = true
            detail = OclPanelJni.nativePanelDetail() ?: "已就绪"
            return true
        }
    }

    override fun compute(
        m: Int, k: Int,
        close: FloatArray, high: FloatArray, low: FloatArray, vol: FloatArray,
        aux: FloatArray,
    ): FloatArray? {
        if (!available()) return null
        val out = FloatArray(PanelAccel.COLS * k)
        val t0 = System.nanoTime()
        val rc = runCatching {
            OclPanelJni.nativePanelRun(handle, m, k, close, high, low, vol, aux, out)
        }.getOrElse {
            detail = "计算抛异常：" + (it.message ?: it::class.simpleName)
            -1
        }
        if (rc != 0) { detail = "计算失败 rc=$rc：" + (OclPanelJni.nativePanelDetail() ?: "?"); return null }
        calls++
        lastMs = (System.nanoTime() - t0) / 1_000_000
        return out
    }

    override fun summary(): String =
        if (!ready) "GPU 矩阵：" + detail
        else "GPU 矩阵：" + detail + " · 已算 $calls 次 · 上次 ${lastMs}ms"
}
