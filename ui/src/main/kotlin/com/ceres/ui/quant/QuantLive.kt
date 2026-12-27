package com.ceres.ui.quant


object QuantLive {

    @Volatile
    var phase: String? = null
        private set

    @Volatile
    var done: Int = 0
        private set

    @Volatile
    var total: Int = 0
        private set

    fun start(phase: String, total: Int) {
        this.phase = phase
        this.done = 0
        this.total = total
    }

    fun step(n: Int) {
        done = n
    }

    fun clear() {
        phase = null
        done = 0
        total = 0
    }

    /** 界面用：`核对财报 12/30`；不知道总量时只有阶段名。 */
    fun label(): String? = phase?.let { if (total > 0) "$it $done/$total" else it }

    /** 界面用：定量条的值；不知道总量时 null（画不确定态）。 */
    fun fraction(): Float? = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null
}
