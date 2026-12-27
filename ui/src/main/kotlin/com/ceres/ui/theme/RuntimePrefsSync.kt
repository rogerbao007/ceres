package com.ceres.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import com.ceres.ui.component.effectiveMaterialLevel
import com.ceres.ui.data.Haptics


@Composable
fun RuntimePrefsSync() {
    // ── ① 组合期读值（这三行是"重建触发器"，别挪进 SideEffect ────────────────
    val materialLevelNow = effectiveMaterialLevel()
    // 云雾底与材质档正交：开关直接读偏好；「减少透明」只把它减半（不是关掉，

    val cloudOnNow = DisplayPrefs.cloudBackground
    val cloudIntensityNow = if (DisplayPrefs.reduceTransparency) 0.5f else 1f
    // 触感的真值不走复制：装上 provider，`Haptics.fire()` 读时才求值（见文件头 §2）。
    val hapticsProvider = HAPTICS_PROVIDER

    // ── ② 下发（只写、不读偏好 ────────────────────────────────────────────
    SideEffect {
        GlassState.level = materialLevelNow
        CloudState.enabled = cloudOnNow
        CloudState.intensity = cloudIntensityNow
        Haptics.enabledProvider = hapticsProvider
    }
}

/**
 * 触感的唯一取值口径。抽成常量而不是内联 lambda，是为了让 `tools/pref_sync_check.py`
 * 能按名字检查"provider 装的是不是同一个口径"（也方便探针直接拿它当"真值"对照）。
 */
val HAPTICS_PROVIDER: () -> Boolean = { DisplayPrefs.hapticFeedback }
