package com.ceres.android

import android.content.Context
import android.content.SharedPreferences
import com.ceres.ui.theme.PrefsStore

/**
 * Android 侧的偏好持久化：把 [PrefsStore] 映射到 SharedPreferences，于是设置页的每一项都能
 * 跨启动保留。预览器（Compose Desktop）不注入它，改动只活在内存里。
 */
class AndroidPrefsStore(context: Context) : PrefsStore {
    private val sp: SharedPreferences =
        context.getSharedPreferences("ceres.prefs", Context.MODE_PRIVATE)

    override fun getString(key: String, def: String): String = sp.getString(key, def) ?: def
    override fun getInt(key: String, def: Int): Int = sp.getInt(key, def)
    override fun getFloat(key: String, def: Float): Float = sp.getFloat(key, def)
    override fun getBool(key: String, def: Boolean): Boolean = sp.getBoolean(key, def)

    override fun putString(key: String, value: String) {
        sp.edit().putString(key, value).apply()
    }

    override fun putInt(key: String, value: Int) {
        sp.edit().putInt(key, value).apply()
    }

    override fun putFloat(key: String, value: Float) {
        sp.edit().putFloat(key, value).apply()
    }

    override fun putBool(key: String, value: Boolean) {
        sp.edit().putBoolean(key, value).apply()
    }
}
