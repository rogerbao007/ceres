package com.ceres.android

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.ceres.ui.data.HapticHost
import com.ceres.ui.data.HapticKind


class HapticAndroid(context: Context) : HapticHost {

    private val appContext = context.applicationContext

    private val vibrator: Vibrator? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (appContext.getSystemService(VibratorManager::class.java))?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Vibrator::class.java)
        }
    }.getOrNull()

    override val hasVibrator: Boolean = vibrator?.hasVibrator() == true

    override fun fire(kind: HapticKind) {
        val v = vibrator ?: return
        if (!hasVibrator) return
        val effect = buildEffect(v, kind)
        // 某些 ROM 在省电/静音模式下抛 SecurityException 或 IllegalArgumentException；
        // 触感失败绝不能影响主流程，[Haptics.fire] 外层还有一层 runCatching，这里再兜一层。
        runCatching { v.vibrate(effect) }
    }

    private fun buildEffect(v: Vibrator, kind: HapticKind): VibrationEffect =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && supports(v, kind.predefined)) {
            VibrationEffect.createPredefined(kind.predefined)
        } else {
            VibrationEffect.createOneShot(kind.fallbackMs, kind.fallbackAmplitude)
        }

    private fun supports(v: Vibrator, effect: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true
        val support = runCatching { v.areEffectsSupported(effect).firstOrNull() }.getOrNull()
        return support == null ||
            support == Vibrator.VIBRATION_EFFECT_SUPPORT_YES ||
            support == Vibrator.VIBRATION_EFFECT_SUPPORT_UNKNOWN
    }
}
