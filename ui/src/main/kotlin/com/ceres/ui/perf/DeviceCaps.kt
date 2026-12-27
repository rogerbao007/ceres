package com.ceres.ui.perf

import java.io.File


object DeviceCaps {

    data class Info(
        /** "Android 34 (aarch64)" 或 "JVM 预览（非 Android）" */
        val platform: String,
        val abis: List<String>,
        val cores: Int,
        /** 大核最高频 MHz，读不到为 0 */
        val maxFreqMhz: Int,
        /** "Adreno 740" / "Mali-G715" / "unknown" */
        val gpu: String,
        /** "GLES 3.2（系统库存在，无法在此处创建 EGL 上下文故为推断值）" 之类 */
        val gles: String,
        /** NNAPI 运行时是否装在系统里（vendor/system 分区的 libneuralnetworks.so） */
        val nnapi: Boolean,
        val soc: String,
        /** 给设置页直接显示的多行文本 */
        val report: String,
    )

    /** 探测一次（全 try/catch，任何异常都退化成默认值，绝不抛给 UI）。 */
    fun probe(): Info {
        val abis = reflectStrings("android.os.Build", "SUPPORTED_ABIS")
        val sdk = reflectInt("android.os.Build\$VERSION", "SDK_INT")
        val hardware = reflectString("android.os.Build", "HARDWARE") ?: ""
        val socModel = reflectString("android.os.Build", "SOC_MODEL") ?: ""
        val isAndroid = sdk > 0 || abis.isNotEmpty()
        val arch = System.getProperty("os.arch") ?: "unknown"
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val maxFreq = readLong("/sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq") / 1000
        val gpu = detectGpu()
        val gles = detectGles()
        val nnapi = exists("/vendor/lib64/libneuralnetworks.so") ||
            exists("/system/lib64/libneuralnetworks.so") ||
            exists("/vendor/lib/libneuralnetworks.so") ||
            exists("/system/lib/libneuralnetworks.so")
        val soc = when {
            socModel.isNotEmpty() -> socModel
            hardware.isNotEmpty() -> hardware
            else -> arch
        }
        val platform = if (isAndroid) {
            "Android SDK $sdk (" + abis.joinToString("/").ifEmpty { arch } + ")"
        } else {
            "JVM 预览（非 Android）"
        }
        val lines = ArrayList<String>(8)
        lines.add("平台：$platform")
        lines.add("SoC：$soc · 核数：$cores" + if (maxFreq > 0) " · 最高 ${maxFreq} MHz" else "")
        lines.add("GPU：$gpu · $gles")
        lines.add(
            if (nnapi) "NNAPI：系统存在 libneuralnetworks.so，但 Kotlin 无 C 绑定 → 未调用"
            else "NNAPI：未检测到（本机无 libneuralnetworks.so）"
        )
        lines.add("当前加速方式：CPU 并行筛选（" + cores + " 线程，实测加速比见基准）")
        lines.add("GPU/NPU 加速：未启用（需接 NNAPI/ML Kit，违反零第三方依赖约束）")
        return Info(
            platform = platform,
            abis = abis,
            cores = cores,
            maxFreqMhz = maxFreq,
            gpu = gpu,
            gles = gles,
            nnapi = nnapi,
            soc = soc,
            report = lines.joinToString("\n"),
        )
    }

    // ---------------------------------------------------------------- internals

    private fun reflectString(cls: String, field: String): String? = try {
        val v = Class.forName(cls).getField(field).get(null)
        if (v is String) v else null
    } catch (t: Throwable) {
        null
    }

    private fun reflectInt(cls: String, field: String): Int = try {
        (Class.forName(cls).getField(field).get(null) as? Int) ?: 0
    } catch (t: Throwable) {
        0
    }

    private fun reflectStrings(cls: String, field: String): List<String> = try {
        val v = Class.forName(cls).getField(field).get(null)
        if (v is Array<*>) v.filterIsInstance<String>() else emptyList()
    } catch (t: Throwable) {
        emptyList()
    }

    /** 高通 Adreno 会在 /sys/class/kgsl 下留型号；Mali 在 /proc/gpuinfo 或 /sys/class/misc/mali0。 */
    private fun detectGpu(): String {
        readText("/sys/class/kgsl/kgsl-3d0/gpu_model")?.let { return it.trim().ifEmpty { "Adreno" } }
        val gpuinfo = readText("/proc/gpuinfo")
        if (gpuinfo != null && gpuinfo.isNotBlank()) return gpuinfo.lineSequence().first().trim()
        when {
            exists("/dev/mali0") || exists("/sys/class/misc/mali0") -> return "Mali（型号未暴露）"
            exists("/dev/kgsl-3d0") -> return "Adreno（型号未暴露）"
            exists("/dev/dri/renderD128") -> return "DRM 渲染节点（型号未暴露）"
        }
        return "unknown（桌面 JVM / 未暴露）"
    }

    /** GLES 版本：必须有 Context/EGL 才能问，这里退一步看系统库（存在即支持对应大版本）。 */
    private fun detectGles(): String = when {
        exists("/system/lib64/libGLESv3.so") || exists("/vendor/lib64/libGLESv3.so") -> "GLES 3.x（系统库存在，推断值）"
        exists("/system/lib/libGLESv2.so") || exists("/vendor/lib/libGLESv2.so") -> "GLES 2.0（系统库存在，推断值）"
        else -> "未知（需 EGL 上下文，桌面 JVM 无）"
    }

    private fun exists(path: String): Boolean = try {
        File(path).exists()
    } catch (t: Throwable) {
        false
    }

    private fun readText(path: String): String? = try {
        val f = File(path)
        if (f.isFile && f.canRead()) f.readText().trim().ifEmpty { null } else null
    } catch (t: Throwable) {
        null
    }

    private fun readLong(path: String): Int = try {
        val f = File(path)
        if (f.isFile && f.canRead()) f.readText().trim().toLongOrNull()?.toInt() ?: 0 else 0
    } catch (t: Throwable) {
        0
    }
}
