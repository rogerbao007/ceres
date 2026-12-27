package com.ceres.ui.component


internal object DisplayThresholds {


    const val EMPTY_GRACE_MS: Long = 5_000L

    /** 长按拖动排序时的提示气泡停留时长。纯交互。 */
    const val REORDER_HINT_MS: Long = 1_600L

    /** 越界（已经是第一只/最后一只）提示的停留时长。纯交互。 */
    const val EDGE_HINT_MS: Long = 1_200L
}
