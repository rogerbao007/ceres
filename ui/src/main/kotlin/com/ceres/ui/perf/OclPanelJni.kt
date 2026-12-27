package com.ceres.ui.perf


object OclPanelJni {

    /** 输出列数（= `DerivedMatrix.Col.ALL.size`）。 */
    const val COLS = 29

    @Volatile
    private var loaded: Boolean? = null

    /** 加载失败的原因（供诊断显示，不要吞掉）。 */
    @Volatile
    var loadError: String? = null
        private set


    fun ensureLoaded(absolutePath: String? = null): Boolean {
        loaded?.let { return it }
        val ok = runCatching {
            if (absolutePath != null) System.load(absolutePath) else System.loadLibrary("ceres_ocl")
            true
        }.getOrElse {
            loadError = it.message ?: it::class.java.simpleName
            false
        }
        loaded = ok
        return ok
    }

    external fun nativePanelOpen(paths: Array<String>): Long
    external fun nativePanelDetail(): String?
    external fun nativePanelRun(
        handle: Long, m: Int, k: Int,
        close: FloatArray, high: FloatArray, low: FloatArray, vol: FloatArray,
        aux: FloatArray, out: FloatArray,
    ): Int
    external fun nativePanelClose(handle: Long)
}
