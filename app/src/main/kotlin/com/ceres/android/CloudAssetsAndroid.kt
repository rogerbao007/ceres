package com.ceres.android

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.asImageBitmap
import com.ceres.ui.theme.CloudAssets
import com.ceres.ui.theme.CloudImageLoader

/**
 * 把预渲染的云雾位图接进 UI 层。
 *
 * 位图由 `tools/gen_cloud.py` 生成（540×1200、Bayer 8×8 有序抖动、**已合成到页面底色**），
 * 放在 `app/src/main/res/drawable-nodpi/cloud_{dark,light}.png`。
 * `ui` 模块不能引 `R.drawable`（它同时要编 Desktop），所以走 [CloudAssets] 注册表注入。
 *
 * 必须在 `setContent` 之前调用（和字体、WebView 宿主同一条规矩）：云雾是**根节点**的底，
 * 第一帧没有它就会先闪一下纯底色。
 */
fun installCloudAssets(context: Context) {
    val res = context.applicationContext.resources
    CloudAssets.loader = CloudImageLoader { dark ->
        val id = if (dark) R.drawable.cloud_dark else R.drawable.cloud_light
        // `drawable-nodpi` 里的 PNG 按原像素解码，不做 density 缩放 —— 我们靠 `FillBounds` 铺满，
        // 让系统按屏幕密度重采样一次只会多一层模糊。
        BitmapFactory.decodeResource(res, id)?.asImageBitmap()
    }
}
