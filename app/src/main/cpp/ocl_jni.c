/*
 * ocl_jni.c —— 只做数据搬运与类型转换，不含逻辑（逻辑全在 ocl_bridge.c）。
 *
 * 为什么单独一个文件：JNI 函数表（Java_com_..._XXX）必须与 Kotlin 侧 external fun
 * 的包名类名逐字对应，改动频繁；而桥接逻辑是稳定的。分开改不会互相牵连。
 */
#include "ocl_bridge.h"
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>

#define TAG "ceres-ocl"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/* 最近一次 probe/open 的详细说明。native 侧唯一一块全局可变状态，
 * 只在 open/probe 时写、Kotlin 侧紧接着读，不会跨线程竞争（调用方串行）。 */
static char g_last_detail[2048];

/* ── 句柄包装：Java 侧拿 long 存指针，避免把 native 指针散到多处 ────────── */
static OclSession *session_of(jlong h) { return (OclSession *)(intptr_t)h; }

/* 把字符串数组摊成 C 数组。调用方负责释放（ocl_free_paths）。 */
static const char **to_paths(JNIEnv *env, jobjectArray arr, int *count) {
    if (!arr) { *count = 0; return NULL; }
    int n = (*env)->GetArrayLength(env, arr);
    if (n <= 0) { *count = 0; return NULL; }
    if (n > 16) n = 16;
    const char **paths = calloc((size_t)n, sizeof(char *));
    if (!paths) { *count = 0; return NULL; }
    for (int i = 0; i < n; i++) {
        jstring js = (jstring)(*env)->GetObjectArrayElement(env, arr, i);
        if (!js) { paths[i] = ""; continue; }
        const char *c = (*env)->GetStringUTFChars(env, js, NULL);
        paths[i] = c ? strdup(c) : "";
        if (c) (*env)->ReleaseStringUTFChars(env, js, c);
        (*env)->DeleteLocalRef(env, js);
    }
    *count = n;
    return paths;
}
static void free_paths(const char **p, int n) {
    if (!p) return;
    for (int i = 0; i < n; i++) free((void *)p[i]);
    free((void *)p);
}

/*
 * native 侧固定一组候选：MNN 那四条 + 我们自己的。**顺序照 MNN：vendor 优先**。
 * 为什么写死在 native 而不是从 Java 传：路径是平台事实，不该让上层每次传；
 * Kotlin 侧只负责展示 ocl_probe 回填的 tried 列表。
 */
static const char *const DEFAULT_PATHS[] = {
    "/system/vendor/lib64/libOpenCL.so",       /* 高通 Adreno：vendor 分区 */
    "/system/lib64/libOpenCL.so",              /* 部分机型放在 system */
    "libOpenCL.so",                            /* 走 linker 命名空间 */
    "libOpenCL-pixel.so",                      /* Pixel 私有实现 */
    "libmali.so",                              /* ARM Mali 驱动自带 */
    "/vendor/lib64/libOpenCL.so",              /* 32/64 布局差异的另一条 */
    "/system/vendor/lib/libOpenCL.so",         /* 32 位机型 */
     
    "/system/lib64/egl/libGLES_mali.so",
    "/system/vendor/lib64/egl/libGLES_mali.so",
};
#define DEFAULT_PATHS_N ((int)(sizeof(DEFAULT_PATHS) / sizeof(DEFAULT_PATHS[0])))

JNIEXPORT jboolean JNICALL
Java_com_ceres_android_gpu_OclNative_nativeProbe(JNIEnv *env, jclass cls,
                                                     jobjectArray jpaths,
                                                     jstring jwhy, jstring jdev) {
    int n = 0;
    const char **paths = to_paths(env, jpaths, &n);
    if (!paths) { paths = (const char **)DEFAULT_PATHS; n = DEFAULT_PATHS_N; }

    char why[2048];
    char dev[512];
    why[0] = '\0';
    dev[0] = '\0';
    /* ★ 2026-12-05：这里从 ocl_probe 换成 **ocl_probe_light**。
     * 原因：`nativeProbe` 是设置页打开"GPU 是否可用"时的入口，它原来会连内核一起 JIT 编
     * （BuildProgram 在驱动里起编译器，是整条链路最重、最易踩厂商实现差异的一步）。
     * 界面只需要"有没有、是什么设备"，不该为此让驱动进编译器。真要用 GPU 时
     * （`nativeOpen`）才走完整链路。 */
    int ok = ocl_probe_light(paths, n, why, (int)sizeof(why), dev, (int)sizeof(dev));

    if (paths != (const char **)DEFAULT_PATHS) free_paths(paths, n);

    /* 回填：why/dev 由调用方传 String 缓冲会很难用（Java 字符串不可变），
     * 改成在 Kotlin 侧拿 nativeGetLastWhy()。为了少一次 JNI 往返，
     * 这里把结果写进一个全局，Kotlin 侧再读。见 nativeLastDetail。 */
    snprintf(g_last_detail, sizeof(g_last_detail), "%s\n%s", why, dev);
    return ok ? JNI_TRUE : JNI_FALSE;
}

/* 最近一次 probe/open 的详细说明（不可用原因或设备信息）。 */
JNIEXPORT jstring JNICALL
Java_com_ceres_android_gpu_OclNative_nativeLastDetail(JNIEnv *env, jclass cls) {
    return (*env)->NewStringUTF(env, g_last_detail);
}

JNIEXPORT jlong JNICALL
Java_com_ceres_android_gpu_OclNative_nativeOpen(JNIEnv *env, jclass cls, jobjectArray jpaths) {
    int n = 0;
    const char **paths = to_paths(env, jpaths, &n);
    if (!paths) { paths = (const char **)DEFAULT_PATHS; n = DEFAULT_PATHS_N; }
    char why[2048];
    why[0] = '\0';
    OclSession *s = ocl_open(paths, n, why, (int)sizeof(why));
    if (paths != (const char **)DEFAULT_PATHS) free_paths(paths, n);
    if (!s) {
        snprintf(g_last_detail, sizeof(g_last_detail), "%s", why);
        return 0;
    }
    snprintf(g_last_detail, sizeof(g_last_detail),
             "路径=%s · %s / %s / %s · %u CU · %u MHz · JIT %dms",
             s->lib_path ? s->lib_path : "?", s->plat_name, s->dev_name, s->dev_version,
             s->compute_units, s->clock_mhz, s->build_ms);
    return (jlong)(intptr_t)s;
}

JNIEXPORT void JNICALL
Java_com_ceres_android_gpu_OclNative_nativeClose(JNIEnv *env, jclass cls, jlong handle) {
    ocl_close(session_of(handle));
}

/* 上传一列。data 是 float[]，Kotlin 侧已转好；这里只 GetFloatArrayElements。 */
JNIEXPORT jint JNICALL
Java_com_ceres_android_gpu_OclNative_nativeUpload(JNIEnv *env, jclass cls, jlong handle,
                                                      jint slot, jfloatArray jdata, jint len) {
    OclSession *s = session_of(handle);
    if (!s || !jdata) return -1;
    int n = (*env)->GetArrayLength(env, jdata);
    if (len > 0 && len < n) n = len;
    jfloat *arr = (*env)->GetFloatArrayElements(env, jdata, NULL);
    if (!arr) return -2;
    int rc = ocl_upload(s, slot, (const float *)arr, n);
    (*env)->ReleaseFloatArrayElements(env, jdata, arr, JNI_ABORT);
    return rc == 0 ? n : rc;
}

JNIEXPORT jint JNICALL
Java_com_ceres_android_gpu_OclNative_nativeFilter(JNIEnv *env, jclass cls, jlong handle,
                                                      jfloatArray jbounds, jint flags,
                                                      jboolean requireMissing,
                                                      jintArray jout, jint outCap) {
    OclSession *s = session_of(handle);
    if (!s || !jbounds || !jout) return -1;
    int bn = (*env)->GetArrayLength(env, jbounds);
    int on = (*env)->GetArrayLength(env, jout);
    if (on < outCap) outCap = on;
    jfloat *b = (*env)->GetFloatArrayElements(env, jbounds, NULL);
    if (!b) return -2;
    jint *o = (*env)->GetIntArrayElements(env, jout, NULL);
    if (!o) { (*env)->ReleaseFloatArrayElements(env, jbounds, b, JNI_ABORT); return -3; }
    int rc = ocl_filter(s, (const float *)b, bn, (int)flags,
                        requireMissing == JNI_TRUE ? 1 : 0, (int *)o, outCap);
    (*env)->ReleaseFloatArrayElements(env, jbounds, b, JNI_ABORT);
    (*env)->ReleaseIntArrayElements(env, jout, o, 0 /* 写回 */);
    return rc;
}

/* ════════════════════════════════════════════════════════════════════════
 * panel JNI（`com.ceres.ui.perf.OclPanelJni`，2026-12-13）
 *
 * 为什么这个类放在 **:ui** 而不是 :app：宿主机对拍（:preview 的探针）要能加载
 * **同一份 Kotlin 声明 + 同一个导出符号**去和 `DerivedMatrix.computeRow` 逐列比对。
 * 放 :app 就只有手机能跑到，验证退化成"看着没问题"。
 * ════════════════════════════════════════════════════════════════════════ */
static char g_panel_detail[2048];

JNIEXPORT jlong JNICALL
Java_com_ceres_ui_perf_OclPanelJni_nativePanelOpen(JNIEnv *env, jclass cls, jobjectArray jpaths) {
    int n = 0;
    const char **paths = to_paths(env, jpaths, &n);
    if (!paths) { paths = (const char **)DEFAULT_PATHS; n = DEFAULT_PATHS_N; }
    char why[2048];
    why[0] = '\0';
    OclSession *s = ocl_open(paths, n, why, (int)sizeof(why));
    if (paths != (const char **)DEFAULT_PATHS) free_paths(paths, n);
    if (!s) { snprintf(g_panel_detail, sizeof(g_panel_detail), "%s", why); return 0; }
    snprintf(g_panel_detail, sizeof(g_panel_detail), "%s / %s · %u CU · %u MHz",
             s->plat_name, s->dev_name, s->compute_units, s->clock_mhz);
    return (jlong)(intptr_t)s;
}

JNIEXPORT jstring JNICALL
Java_com_ceres_ui_perf_OclPanelJni_nativePanelDetail(JNIEnv *env, jclass cls) {
    return (*env)->NewStringUTF(env, g_panel_detail);
}

JNIEXPORT jint JNICALL
Java_com_ceres_ui_perf_OclPanelJni_nativePanelRun(JNIEnv *env, jclass cls, jlong h, jint m, jint k,
                                                     jfloatArray jcl, jfloatArray jhi, jfloatArray jlo,
                                                     jfloatArray jvo, jfloatArray jaux, jfloatArray jout) {
    OclSession *s = session_of(h);
    if (!s) { snprintf(g_panel_detail, sizeof(g_panel_detail), "会话为空"); return -1; }
    jfloat *pcl = (*env)->GetFloatArrayElements(env, jcl, NULL);
    jfloat *phi = (*env)->GetFloatArrayElements(env, jhi, NULL);
    jfloat *plo = (*env)->GetFloatArrayElements(env, jlo, NULL);
    jfloat *pvo = (*env)->GetFloatArrayElements(env, jvo, NULL);
    jfloat *paux = (*env)->GetFloatArrayElements(env, jaux, NULL);
    jfloat *pout = (*env)->GetFloatArrayElements(env, jout, NULL);
    int rc = -1;
    if (pcl && phi && plo && pvo && paux && pout) {
        rc = ocl_panel(s, (int)m, (int)k, pcl, phi, plo, pvo, paux, pout);
    } else {
        snprintf(g_panel_detail, sizeof(g_panel_detail), "数组为空");
    }
    if (pout) (*env)->ReleaseFloatArrayElements(env, jout, pout, 0);   /* 0 = 回写 */
    if (paux) (*env)->ReleaseFloatArrayElements(env, jaux, paux, JNI_ABORT);
    if (pvo) (*env)->ReleaseFloatArrayElements(env, jvo, pvo, JNI_ABORT);
    if (plo) (*env)->ReleaseFloatArrayElements(env, jlo, plo, JNI_ABORT);
    if (phi) (*env)->ReleaseFloatArrayElements(env, jhi, phi, JNI_ABORT);
    if (pcl) (*env)->ReleaseFloatArrayElements(env, jcl, pcl, JNI_ABORT);
    if (rc != 0) snprintf(g_panel_detail, sizeof(g_panel_detail), "%s", s->last_error);
    return rc;
}

JNIEXPORT void JNICALL
Java_com_ceres_ui_perf_OclPanelJni_nativePanelClose(JNIEnv *env, jclass cls, jlong h) {
    OclSession *s = session_of(h);
    if (s) ocl_close(s);
}
