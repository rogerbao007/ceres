package com.ceres.ui.data

import com.ceres.ui.AlertFiring
import com.ceres.ui.PriceAlert


interface AlertNotifier {
    /** 系统通知权限是否已授予（Android 13+ 的 `POST_NOTIFICATIONS` 是运行时权限）。 */
    val permitted: Boolean

    /**
     * 发一条命中通知。返回 true 表示真的交给了系统（已授权、渠道已建）。
     * 去重由调用方负责（`AlertEngine` 已保证"一条预警只触发一次"）。
     */
    fun notifyHit(alert: PriceAlert, firing: AlertFiring): Boolean


    fun requestPermission()
}


object AlertNotify {
    @Volatile
    var impl: AlertNotifier? = null


    @Volatile
    var onPermissionChange: (() -> Unit)? = null

    val wired: Boolean get() = impl != null

    val permitted: Boolean get() = impl?.permitted == true

    fun notifyHit(alert: PriceAlert, firing: AlertFiring): Boolean {
        val target = impl ?: return false
        if (!target.permitted) return false
        return runCatching { target.notifyHit(alert, firing) }.getOrDefault(false)
    }

    fun requestPermission() {
        impl?.let { runCatching { it.requestPermission() } }
    }

    /** 宿主侧（`:app`）在系统权限结果回来时调用。 */
    fun notifyPermissionChanged() {
        onPermissionChange?.let { runCatching { it() } }
    }
}
