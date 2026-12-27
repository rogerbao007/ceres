package com.ceres.ui.data

/**
 * 触感反馈的种类。
 *
 * 取值照抄 NeriPlayer 的做法（`ui/haptic/Haptic.kt`）：**用 Android 的"预定义振动效果"而不是自定义波形**，
 * 因为预定义效果由厂商调过参数（不同手机的 click 手感本来就该不同），自定义波形在国产 ROM 上经常被削成
 * 一段糊噪音。[predefined] 就是 `VibrationEffect.EFFECT_*` 的常量值，之所以在这里写成普通 Int：
 *
 * 1. `ui` 模块不 import `android.os`（桌面预览进程里没有这些类），
 * 2. 这样这张表可以被 JVM 探针直接断言（[HapticsProbe](tools/smoke/...) 检查"表和常量没漂"）。
 *
 * [fallbackMs]/[fallbackAmplitude] 是给 API 26–28（没有 `createPredefined`）和"厂商说这个效果不支持"时用的
 * 退路：宁可短一点、轻一点，也不要长震。
 */
enum class HapticKind(
    val predefined: Int,
    val fallbackMs: Long,
    val fallbackAmplitude: Int,
) {
    /** 极轻：手指划过一根 K 线、切一个胶囊、滚动经过一个档位。**必须短到不引起注意**。 */
    TICK(2, 8L, 32),

    /** 轻点：按钮、切 tab、加自选、下拉刷新触发。 */
    CLICK(0, 12L, 72),

    /** 确认：进入某种"状态改变"（开始拖拽、落位、进入十字光标、开启预警）。 */
    CONFIRM(1, 20L, 96),

    /** 重：边界（已经是第一只）、破坏性操作（清空缓存）、长按起手。 */
    HEAVY(5, 24L, 160),
}

/**
 * 平台侧执行者。`ui` 只声明接口，实现在 `app/src/main/kotlin/com/ceres/android/HapticAndroid.kt`
 * （拿 `Context.getSystemService(Vibrator)`）。预览器不注入 → 静默无操作，出图不受影响。
 */
interface HapticHost {
    /** 真正震一下。调用方不需要判开关，[Haptics] 已经判过。 */
    fun fire(kind: HapticKind)

    /** 这台设备有没有振动器（设置页拿它决定要不要把开关置灰）。 */
    val hasVibrator: Boolean
}

/**
 * 全局触感入口。
 *
 * 三条设计约束（都是踩过的坑）：
 *
 * 1. **开关在 `ui` 侧判一次**，平台侧只管震。否则每个调用点都要记得判，漏一个就是"关不掉"。
 * 2. **节流 24ms**：`TICK` 在拖动时每跨一格就触发，手指快划会在一帧内连调多次；不节流的话
 *    振动器驱动层会把它们合并成一次长震（听起来像"嗡"而不是"哒"）。
 * 3. **预览/探针可替换**：[install] 一个记录型 host 就能断言"哪个动作触发了哪种触感"，
 *    这也是唯一能在无真机的情况下验证触感逻辑的办法。
 */
object Haptics {

    @Volatile
    private var host: HapticHost? = null


    @Volatile
    var enabled: Boolean = true


    @Volatile
    var enabledProvider: (() -> Boolean)? = null

    /** 当前该不该震：优先问 provider（真机），否则用兜底字段（探针/无偏好环境）。 */
    val effectiveEnabled: Boolean get() = enabledProvider?.invoke() ?: enabled

    /** 上一次真正震动的时刻（`System.nanoTime()` 口径），用于节流。探针可以直接改它。 */
    @Volatile
    var lastFireNanos: Long = 0L

    /** 节流窗口：24ms ≈ 两帧。低于它的连续请求被丢弃（不是排队，排队会迟到更怪）。 */
    var throttleNanos: Long = 24_000_000L

    fun install(h: HapticHost?) {
        host = h
    }

    val currentHost: HapticHost? get() = host

    fun tick() = fire(HapticKind.TICK)
    fun click() = fire(HapticKind.CLICK)
    fun confirm() = fire(HapticKind.CONFIRM)
    fun heavy() = fire(HapticKind.HEAVY)

    /**
     * 唯一的触发点。
     *
     * @return 真的震了返回 true。返回值是给探针用的——生产代码不需要判。
     */
    fun fire(kind: HapticKind): Boolean {
        if (!effectiveEnabled) return false
        val h = host ?: return false
        if (!h.hasVibrator) return false
        val now = System.nanoTime()
        if (now - lastFireNanos < throttleNanos) return false
        lastFireNanos = now
        // 平台侧再兜一次异常：某些 ROM 在省电模式下会抛 SecurityException / IllegalStateException，
        // 触感失败绝不能影响主流程（历史上 App 崩在振动上是常见报错）。
        runCatching { h.fire(kind) }
        return true
    }

    /** 探针/单测用：把状态恢复到"刚启动"，避免用例之间互相污染。 */
    fun resetForTest() {
        host = null
        enabled = true
        enabledProvider = null
        lastFireNanos = 0L
        throttleNanos = 24_000_000L
    }
}
