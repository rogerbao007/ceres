package com.ceres.android

import android.content.Context
import android.util.Log
import androidx.profileinstaller.ProfileInstaller
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean


object AotWarmup {

    const val TAG = "CeresAot"

    /** 探针与设置页都读这个名字，别改（`tools/smoke/.../AotResearchProbe.kt` 会校验）。 */
    const val PREFS = "ceres.aot"
    const val KEY_MAIN_US = "mainThreadUs"
    const val KEY_RESULT = "lastResult"
    const val KEY_AT = "lastAtMs"

    private val started = AtomicBoolean(false)

    /** 单线程 + 最低优先级：写完 profile 就退出，不跟首帧/取数抢 CPU。 */
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ceres-aot").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    private val callback = object : ProfileInstaller.DiagnosticsCallback {
        override fun onDiagnosticReceived(code: Int, data: Any?) {
            Log.d(TAG, "diagnostic ${describe(code)} data=$data")
        }

        override fun onResultReceived(code: Int, data: Any?) {
            val text = describe(code)
            Log.i(TAG, "profile result: $text data=$data")
            runCatching {
                appPrefs?.edit()
                    ?.putString(KEY_RESULT, text)
                    ?.putLong(KEY_AT, System.currentTimeMillis())
                    ?.apply()
            }
        }
    }

    @Volatile
    private var appPrefs: android.content.SharedPreferences? = null

    /**
     * 只在 `Application.onCreate()` 里调一次。返回主线程付出的时间（微秒）——正常情况下是
     * 个位数到几十微秒量级（一次 CAS + 一次队列投递），不会计进首帧。
     */
    fun schedule(context: Context, force: Boolean = false): Long {
        if (!force && !started.compareAndSet(false, true)) return 0L
        val app = context.applicationContext
        appPrefs = runCatching {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        }.getOrNull()
        val t0 = System.nanoTime()
        executor.execute {
            try {
                // 库内部会先判断「这个 versionCode 是否已经写过」，写过直接回 RESULT_ALREADY_INSTALLED
                ProfileInstaller.writeProfile(app, executor, callback)
            } catch (t: Throwable) {
                // 装不上 profile 不能影响启动：静默降级，下次冷启还会再试
                Log.w(TAG, "profile install failed: ${t.javaClass.simpleName}: ${t.message}", t)
                runCatching {
                    appPrefs?.edit()
                        ?.putString(KEY_RESULT, "failed: ${t.javaClass.simpleName}")
                        ?.putLong(KEY_AT, System.currentTimeMillis())
                        ?.apply()
                }
            }
        }
        val mainUs = (System.nanoTime() - t0) / 1000
        runCatching {
            appPrefs?.edit()?.putLong(KEY_MAIN_US, mainUs)?.apply()
        }
        Log.i(TAG, "profile install queued on ceres-aot, main-thread cost ${mainUs}us")
        return mainUs
    }

    /** 把库的 result code 翻成可读串；直接引用 `ProfileInstaller.RESULT_*` 常量，避免数字漂移。 */
    fun describe(code: Int): String = when (code) {
        ProfileInstaller.RESULT_INSTALL_SUCCESS -> "installed"
        ProfileInstaller.RESULT_ALREADY_INSTALLED -> "already-installed"
        ProfileInstaller.RESULT_UNSUPPORTED_ART_VERSION -> "unsupported-art-version"
        ProfileInstaller.RESULT_NOT_WRITABLE -> "not-writable"
        ProfileInstaller.RESULT_DESIRED_FORMAT_UNSUPPORTED -> "format-unsupported"
        ProfileInstaller.RESULT_BASELINE_PROFILE_NOT_FOUND -> "profile-not-found"
        ProfileInstaller.RESULT_IO_EXCEPTION -> "io-exception"
        ProfileInstaller.RESULT_PARSE_EXCEPTION -> "parse-exception"
        ProfileInstaller.RESULT_META_FILE_REQUIRED_BUT_NOT_FOUND -> "meta-file-missing"
        ProfileInstaller.RESULT_INSTALL_SKIP_FILE_SUCCESS -> "skip-file-install-ok"
        ProfileInstaller.RESULT_DELETE_SKIP_FILE_SUCCESS -> "skip-file-delete-ok"
        ProfileInstaller.RESULT_SAVE_PROFILE_SIGNALLED -> "save-profile-signalled"
        ProfileInstaller.RESULT_SAVE_PROFILE_SKIPPED -> "save-profile-skipped"
        else -> "code=$code"
    }
}
