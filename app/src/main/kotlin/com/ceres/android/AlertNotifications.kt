package com.ceres.android

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.ceres.ui.AlertFiring
import com.ceres.ui.PriceAlert
import com.ceres.ui.data.AlertNotifier


class AlertNotifications(
    private val context: Context,
    /** 只有 Activity 在的时候才能弹权限框；后台 Worker 里为 null（那里不需要申请权限）。 */
    @Volatile var activity: Activity? = null,
) : AlertNotifier {

    private val manager: NotificationManager?
        get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    override val permitted: Boolean
        get() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
            return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        }

    override fun notifyHit(alert: PriceAlert, firing: AlertFiring): Boolean {
        val nm = manager ?: return false
        ensureChannel(nm)

        // 标题写"哪只票 + 命中了什么条件"，正文写"现在的值"。
        // 不用 alert.name 兜底空串：取不到名字时用 secid，至少能定位。
        val who = alert.name.ifBlank { alert.secid }
        val title = "「$who」${alert.condition}"
        val body = "${firing.reason} · ${clockText(firing.atMs)}"

        val tap = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_ALERT_SECID, alert.secid)
            putExtra(EXTRA_ALERT_NAME, who)
        }
        val pi = PendingIntent.getActivity(
            context,
            alert.id.hashCode(),
            tap,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        // minSdk 26 ⇒ 渠道版 Builder 一定可用，不需要老构造器的兼容分支。
        val built = android.app.Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(android.app.Notification.BigTextStyle().bigText("$title\n$body"))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        return runCatching {
            nm.notify(alert.id.hashCode(), built)
            true
        }.getOrDefault(false)
    }

    override fun requestPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val a = activity ?: return
        runCatching { a.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_CODE) }
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "预警命中",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            // 只在新装设备上生效（Android 不允许改已有渠道的文案）；文案不许再写"仅 App 运行时有效"
            // —— 后台 Worker 也会往这个渠道发，那句话现在是假的。
            description = "股票预警被触发时提醒（前台秒级，后台由系统每 15 分钟检查）"
            enableVibration(true)
        }
        nm.createNotificationChannel(channel)
    }

    /** `MM-dd HH:mm`，固定 Asia/Shanghai —— 交易时段一律按上海算。 */
    private fun clockText(ms: Long): String {
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
        return fmt.format(java.util.Date(ms))
    }

    companion object {
        const val CHANNEL_ID = "alerts.hit"
        const val REQ_CODE = 1001
        const val EXTRA_ALERT_SECID = "alert.secid"
        const val EXTRA_ALERT_NAME = "alert.name"
    }
}

/**
 * 装上系统通知出口。
 * - `CeresApp.onCreate` 先装一次（`activity = null`）：后台 Worker 也能发通知；
 * - `MainActivity.onCreate` 再调一次并把 Activity 挂上：这样「去授权」才弹得出系统框。
 */
fun installAlertNotifications(context: Context, activity: Activity? = null) {
    val impl = com.ceres.ui.data.AlertNotify.impl as? AlertNotifications
    if (impl != null && activity == null) return // 已装过且不换 Activity，别重复建渠道对象
    if (impl != null) {
        impl.activity = activity
        return
    }
    com.ceres.ui.data.AlertNotify.impl = AlertNotifications(context.applicationContext, activity)
}
