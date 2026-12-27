package com.ceres.ui.data


object ExternalLinks {

    @Volatile
    var handler: ((String) -> Unit)? = null
        private set

    /** 是否已接线。界面用它决定"要不要显示这个入口"。 */
    val available: Boolean
        get() = handler != null

    /** 由 `app` 模块在 `Application`/`Activity` 启动时调用；传 null 表示卸载。 */
    fun install(h: ((String) -> Unit)?) {
        handler = h
    }

    /**
     * 打开链接。返回是否真的派发出去 —— 调用方不需要用返回值做 UI 分支
     * （显示与否应看 [available]），这里返回值主要给探针断言用。
     */
    fun open(url: String): Boolean {
        val h = handler ?: return false
        if (url.isBlank()) return false
        h(url)
        return true
    }
}
