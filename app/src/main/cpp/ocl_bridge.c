/*
 * ocl_bridge.c —— OpenCL 算力桥（照 MNN 的接入方式，Android 上没有平台 API 只能 dlopen）。
 *
 * 三条硬规矩（都来自踩过的坑，见 docs/gpu-opencl-vulkan.md）：
 *   1. **失败只能是"加速不可用"，不能是"app 起不来"**。所有路径都走返回值，
 *      连 dlopen 失败也只记一条原因。
 *   2. **本地尺寸必须传 NULL，不能传指向 0 的指针**。踩过：clEnqueueNDRangeKernel
 *      传 `&local_size` 且 local_size=0 → 返回 -54（CL_INVALID_WORK_GROUP_SIZE），
 *      而返回值没检查时表现为"成功但 0 命中"——比报错更糟。
 *   3. **每个 cl_* 返回值都要查**。上面那个 -54 就是这样被"沉默地"吞掉的。
 */
#include "ocl_bridge.h"

#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <android/log.h>
#include <stdarg.h>

/* 前置声明：TRYN 里要调 ocl_close */
void ocl_close(OclSession *s);

#define TAG "ceres-ocl"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/* 内核：一个 work-item 一票，按 7 个区间条件筛；命中索引写 out，总数原子加。
 *
 * 写成"每个条件失败就 return"而不是 big boolean：移动 GPU 对提前 return 很友好，
 * 而且这正好是最坏情况（大部分票在第一两个条件就被淘汰）。
 *
 * 为什么输出上限 64：调用方只展示前 60 只（QuantScreens 的 limit=60）；
 * 写满就停，但 outCount 仍然累加真实命中数 —— 和 CPU 路径的 ScanSummary.hits 对齐。
 */
/* 内核：一个 work-item 一票，按**与 CPU 完全相同的语义**判 6 个旧轴。
 *
 * 语义必须逐条对齐 `Screening.legacyPass`（ui/.../quant/Screening.kt:296），否则会
 * **静默丢票**——比崩溃更难发现。三条对齐点：
 *
 * 1. **axis 未设 = 不参与**。用 flags 位掩码表达，不设的轴连读都不读。
 * 2. **值缺失（<=0 / NaN）= 缺数据**，不是"值为 0"。
 *    缺失时行为取决于 `requireMissing`：
 *      legacyMissing == REQUIRE → 否决（return）
 *      legacyMissing == SKIP    → 放行（continue），但该票会进 missing 清单（CPU 侧负责记）
 *    CPU 里 pct 用 prevClose<=0 判缺、turnover/pe/cap/amount 都用 `takeIf { it > 0.0 }`，
 *    所以内核统一用 `v <= 0.0f` 判缺 —— 这几轴在 A 股里 0 也不可能是有效值。
 * 3. **成交额只有下限**（CPU 的 legacyPass 只有 `filter.minAmount`，没有 maxAmount）；
 *    振幅是富轴，**不在这里判**（CPU 判定链里没有它，加了就会不一致）。
 *
 * NaN 哨兵：-1e30f。用 `< min` 判会自然落进"缺失"分支，不需要额外分支指令。
 */
static const char *KERNEL_SRC =
"__kernel void screen(__global const float *pct,\n"
"                     __global const float *turnover,\n"
"                     __global const float *pe,\n"
"                     __global const float *cap,\n"
"                     __global const float *amount,\n"
"                     __global const float *amplitude,\n"
"                     __global const float *price,\n"
"                     const float minPct, const float maxPct,\n"
"                     const float minTurn, const float maxTurn,\n"
"                     const float minPe, const float maxPe,\n"
"                     const float minCap, const float maxCap,\n"
"                     const float minAmt,\n"
"                     const int flags, const int requireMissing,\n"
"                     __global int *outIdx, __global int *outCount,\n"
"                     const int outMax)\n"
"{\n"
"    int gid = get_global_id(0);\n"
"    float v;\n"
"    /* bit0 涨跌幅 */\n"
"    if ((flags & 1) != 0) {\n"
"        v = pct[gid];\n"
"        if (v <= -1e29f) { if (requireMissing) return; }\n"
"        else { if (v < minPct || v > maxPct) return; }\n"
"    }\n"
"    /* bit1 换手率 */\n"
"    if ((flags & 2) != 0) {\n"
"        v = turnover[gid];\n"
"        if (v <= 0.0f) { if (requireMissing) return; }\n"
"        else { if (v < minTurn || v > maxTurn) return; }\n"
"    }\n"
"    /* bit2 PE */\n"
"    if ((flags & 4) != 0) {\n"
"        v = pe[gid];\n"
"        if (v <= 0.0f) { if (requireMissing) return; }\n"
"        else { if (v < minPe || v > maxPe) return; }\n"
"    }\n"
"    /* bit3 总市值（单位：亿） */\n"
"    if ((flags & 8) != 0) {\n"
"        v = cap[gid];\n"
"        if (v <= 0.0f) { if (requireMissing) return; }\n"
"        else { if (v < minCap || v > maxCap) return; }\n"
"    }\n"
"    /* bit4 成交额（只有下限，与 CPU 一致） */\n"
"    if ((flags & 16) != 0) {\n"
"        v = amount[gid];\n"
"        if (v <= 0.0f) { if (requireMissing) return; }\n"
"        else { if (v < minAmt) return; }\n"
"    }\n"
"    /* bit5 价格必须有效（CPU 的 toQuote 已保证 price>0，这里只做防呆，不参与 flags） */\n"
"    if (price[gid] <= 0.0f) { return; }\n"
"    /* 只有全部条件通过才计数。上面若先原子加再加条件，outCount 就会等于总行数、\n"
"     * 界面上「命中 N 只」直接变成「扫了 N 只」——这种错不会崩，只会把数说假。 */\n"
"    int slot = atomic_add(outCount, 1);\n"
"    if (slot < outMax) outIdx[slot] = gid;\n"
"}\n";

static double now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000.0 + ts.tv_nsec / 1e6;
}

static void set_err(OclSession *s, const char *fmt, ...) {
    if (!s) return;
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(s->last_error, sizeof(s->last_error), fmt, ap);
    va_end(ap);
    LOGE("%s", s->last_error);
}

/* 两个版本的检查宏：返回 int 的函数用 TRY（-1），返回指针的函数用 TRYN（NULL）。
 * 踩过：一个宏到处用 → ocl_open 里 return -1 与 OclSession* 不兼容（编译期能抓，但很吵）。 */
#define TRY(expr, what) do { cl_int _e = (expr); if (_e != 0) { \
    set_err(s, "%s 失败 cl=%d", what, _e); return -1; } } while (0)
#define TRYN(expr, what) do { cl_int _e = (expr); if (_e != 0) { \
    set_err(s, "%s 失败 cl=%d", what, _e); ocl_close(s); return NULL; } } while (0)

static int load_fns(void *h, OclFns *f, char *why, int why_len) {
    struct { const char *name; void **slot; } table[] = {
        {"clGetPlatformIDs",              (void**)&f->GetPlatformIDs},
        {"clGetPlatformInfo",             (void**)&f->GetPlatformInfo},
        {"clGetDeviceIDs",                (void**)&f->GetDeviceIDs},
        {"clGetDeviceInfo",               (void**)&f->GetDeviceInfo},
        {"clCreateContext",               (void**)&f->CreateContext},
        {"clCreateCommandQueue",          (void**)&f->CreateCommandQueue},
        {"clReleaseContext",              (void**)&f->ReleaseContext},
        {"clReleaseCommandQueue",         (void**)&f->ReleaseCommandQueue},
        {"clCreateProgramWithSource",     (void**)&f->CreateProgramWithSource},
        {"clBuildProgram",                (void**)&f->BuildProgram},
        {"clGetProgramBuildInfo",         (void**)&f->GetProgramBuildInfo},
        {"clReleaseProgram",              (void**)&f->ReleaseProgram},
        {"clCreateKernel",                (void**)&f->CreateKernel},
        {"clReleaseKernel",               (void**)&f->ReleaseKernel},
        {"clSetKernelArg",                (void**)&f->SetKernelArg},
        {"clCreateBuffer",                (void**)&f->CreateBuffer},
        {"clReleaseMemObject",            (void**)&f->ReleaseMemObject},
        {"clEnqueueWriteBuffer",          (void**)&f->EnqueueWriteBuffer},
        {"clEnqueueReadBuffer",           (void**)&f->EnqueueReadBuffer},
        {"clEnqueueNDRangeKernel",        (void**)&f->EnqueueNDRangeKernel},
        {"clFinish",                      (void**)&f->Finish},
    };
    const int n = (int)(sizeof(table) / sizeof(table[0]));
    int missing = 0;
    char missing_names[512] = {0};
    for (int i = 0; i < n; i++) {
        *table[i].slot = dlsym(h, table[i].name);
        if (!*table[i].slot) {
            missing++;
            size_t used = strlen(missing_names);
            if (used + strlen(table[i].name) + 2 < sizeof(missing_names)) {
                strcat(missing_names, table[i].name);
                strcat(missing_names, " ");
            }
        }
    }
    if (missing) {
        /* 缺符号就整条路径作废，这一点与 MNN 一致（它也只打一句 "Parsing OpenCL symbols
         * error !!!"）。与 MNN 的区别只在于**报得清楚**：我们把缺了哪几个逐名列出来，
         * 用户对着日志就知道是驱动版本问题还是白名单问题。
         * 2026-12-05 复核时的取舍：不改成"缺多少都硬跑"——21 个符号里任何一个缺，
         * 后面 SetKernelArg/EnqueueNDRangeKernel 就会在**运行时**以 -30/-52 的形式失败，
         * 那时更难解释。宁可探测阶段就诚实地说不可用。 */
        snprintf(why, why_len, "符号缺失 %d 个：%s", missing, missing_names);
        return 0;
    }
    return 1;
}

/* `with_kernel == 0` 时只做到"会话可用"（dlopen + dlsym + 平台/设备 + 上下文/队列），
 * 不 JIT 编内核 —— 设置页只需要这个答案。见头文件里 ocl_probe_light 的说明。 */
static OclSession *ocl_open_impl(const char *const *lib_paths, int path_count, char *why, int why_len,
                                 int with_kernel);

/* 把一次探测的收尾（写设备串 + 关会话 + why=ok:路径）抽出来，两个入口共用。 */
static int probe_result(OclSession *s, char *why, int why_len, char *dev_info, int dev_len) {
    if (dev_info && dev_len > 0) {
        snprintf(dev_info, dev_len, "%s / %s / %s · %u CU · %u MHz · %.1f GB",
                 s->plat_name, s->dev_name, s->dev_version,
                 s->compute_units, s->clock_mhz,
                 s->global_mem / (1024.0 * 1024.0 * 1024.0));
    }
    char path_copy[512];
    snprintf(path_copy, sizeof(path_copy), "%s", s->lib_path ? s->lib_path : "?");
    ocl_close(s);
    if (why && why_len > 0) snprintf(why, why_len, "ok: %s", path_copy);
    return 1;
}

int ocl_probe(const char *const *lib_paths, int path_count, char *why, int why_len, char *dev_info, int dev_len) {
    if (dev_info && dev_len > 0) dev_info[0] = '\0';
    if (why && why_len > 0) why[0] = '\0';

    OclSession *s = ocl_open(lib_paths, path_count, why, why_len);
    if (!s) return 0;
    return probe_result(s, why, why_len, dev_info, dev_len);
}

int ocl_probe_light(const char *const *lib_paths, int path_count, char *why, int why_len, char *dev_info, int dev_len) {
    if (dev_info && dev_len > 0) dev_info[0] = '\0';
    if (why && why_len > 0) why[0] = '\0';

    OclSession *s = ocl_open_impl(lib_paths, path_count, why, why_len, 0);
    if (!s) return 0;
    return probe_result(s, why, why_len, dev_info, dev_len);
}

OclSession *ocl_open(const char *const *lib_paths, int path_count, char *why, int why_len) {
    return ocl_open_impl(lib_paths, path_count, why, why_len, 1);
}

static OclSession *ocl_open_impl(const char *const *lib_paths, int path_count, char *why, int why_len,
                                 int with_kernel) {
    if (why && why_len > 0) why[0] = '\0';
    OclSession *s = calloc(1, sizeof(OclSession));
    if (!s) { snprintf(why, why_len, "calloc 失败"); return NULL; }

    /* ① 依次试候选路径，把每一步的失败原因都记下来 */
    char tried[1024] = {0};
    for (int i = 0; i < path_count; i++) {
        void *h = dlopen(lib_paths[i], RTLD_NOW | RTLD_LOCAL);
        if (!h) {
            const char *e = dlerror();
            LOGE("dlopen %s 失败：%s", lib_paths[i], e ? e : "?");
            size_t used = strlen(tried);
            if (used + 200 < sizeof(tried)) {
                snprintf(tried + used, sizeof(tried) - used, "%s←%s | ",
                         lib_paths[i], e ? e : "?");
            }
            continue;
        }
        char sym_why[512] = {0};
        if (!load_fns(h, &s->fns, sym_why, sizeof(sym_why))) {
            LOGE("dlopen %s 成功但%s", lib_paths[i], sym_why);
            size_t used = strlen(tried);
            if (used + 200 < sizeof(tried)) {
                snprintf(tried + used, sizeof(tried) - used, "%s←%s | ", lib_paths[i], sym_why);
            }
            dlclose(h);
            continue;
        }
        s->lib = h;
        s->lib_path = lib_paths[i];
        break;
    }
    if (!s->lib) {
        snprintf(why, why_len, "没有可用的 libOpenCL。试过：%s", tried[0] ? tried : "(空列表)");
        free(s);
        return NULL;
    }

    /* ② 平台 / 设备 */
    /* ★ 2026-12-05 修两处能在高通上直接 SIGSEGV 的写法（这是"高级设置一进就闪退"的元凶）：
     *
     * 1) `clGetDeviceIDs(plat, type, 4, devs, NULL)` —— devices 非空时 num_devices **不能传 NULL**。
     *    规范要求 num_devices 是合法输出指针；Mali 驱动容忍 NULL（所以我们从没发现），
     *    而 Adreno 的实现会无条件写 *num_devices → 主线程空指针写 → 进程直接死。
     * 2) 取不到设备时 `s->dev` 仍是 NULL，却继续拿它调 clGetDeviceInfo —— 同样是空指针解引用。
     *    现在任何一步拿不到设备就立刻返回"No device"原因，绝不带着 NULL 往下走。
     */
    cl_uint np = 0;
    TRYN(s->fns.GetPlatformIDs(0, NULL, &np), "GetPlatformIDs");
    if (np == 0) { set_err(s, "没有 OpenCL 平台"); ocl_close(s); return NULL; }
    cl_platform_id plats[4] = {0};
    cl_uint np_fill = 0;
    TRYN(s->fns.GetPlatformIDs(np > 4 ? 4 : np, plats, &np_fill), "GetPlatformIDs(填充)");
    if (!plats[0]) { set_err(s, "平台句柄为空"); ocl_close(s); return NULL; }
    s->fns.GetPlatformInfo(plats[0], OCL_PLATFORM_NAME, sizeof(s->plat_name), s->plat_name, NULL);

    /* 逐个平台找 GPU（高通机器上常有 2 个平台：Adreno 与 [可能存在的] 计算平台）。
     * 原来只看 plats[0]，若它是个没有 GPU 设备的空平台，就白跑一次。 */
    {
        cl_device_id devs[4] = {0};
        int found = 0;
        for (cl_uint pi = 0; pi < np_fill && pi < 4 && !found; pi++) {
            if (!plats[pi]) continue;
            cl_uint nd = 0;
            /* 先问数量，再取句柄 —— 两步都传合法指针。 */
            cl_int e = s->fns.GetDeviceIDs(plats[pi], OCL_DEVICE_TYPE_GPU, 0, NULL, &nd);
            if (e == 0 && nd > 0) {
                cl_uint got = 0;
                e = s->fns.GetDeviceIDs(plats[pi], OCL_DEVICE_TYPE_GPU, 1, devs, &got);
                if (e == 0 && got > 0 && devs[0]) { s->dev = devs[0]; found = 1; break; }
            }
            /* 有些驱动（尤其部分 Mali / Adreno 的 OpenCL 插件）把设备报成 ALL 而不是 GPU。 */
            nd = 0;
            e = s->fns.GetDeviceIDs(plats[pi], OCL_DEVICE_TYPE_ALL, 0, NULL, &nd);
            if (e == 0 && nd > 0) {
                cl_uint got = 0;
                e = s->fns.GetDeviceIDs(plats[pi], OCL_DEVICE_TYPE_ALL, 1, devs, &got);
                if (e == 0 && got > 0 && devs[0]) {
                    s->dev = devs[0];
                    s->platform = plats[pi];
                    found = 1;
                    break;
                }
            }
        }
        if (!found || !s->dev) {
            set_err(s, "平台 %s 下没有可用设备（GPU/ALL 都查过）", s->plat_name);
            ocl_close(s);   /* 这里 dlopen 已经成功了，必须走 ocl_close 才会 dlclose —— 原来直接 free(s) 会漏 */

            return NULL;
        }
        if (!s->platform) s->platform = plats[0];
    }
    /* 到这里 s->dev 一定非 NULL，才允许调 GetDeviceInfo。 */
    s->fns.GetDeviceInfo(s->dev, OCL_DEVICE_NAME, sizeof(s->dev_name), s->dev_name, NULL);
    s->fns.GetDeviceInfo(s->dev, OCL_DEVICE_VERSION, sizeof(s->dev_version), s->dev_version, NULL);
    s->fns.GetDeviceInfo(s->dev, OCL_DEVICE_MAX_COMPUTE_UNITS, sizeof(cl_uint), &s->compute_units, NULL);
    s->fns.GetDeviceInfo(s->dev, OCL_DEVICE_MAX_CLOCK_FREQUENCY, sizeof(cl_uint), &s->clock_mhz, NULL);
    s->fns.GetDeviceInfo(s->dev, OCL_DEVICE_GLOBAL_MEM_SIZE, sizeof(cl_ulong), &s->global_mem, NULL);

    /* ③ 上下文 / 命令队列 */
    {
        cl_int e = 0;
        /* 显式带 CL_CONTEXT_PLATFORM：高通上若不指定，驱动可能去挑"别的"平台，
         * 后面的 kernel 就在错的上下文里建 —— 表现为 -30 CL_INVALID_VALUE 甚至崩。
         * properties 必须以 0 结尾（规范），漏了它驱动会读越界。 */
        cl_context_properties props[3];
        props[0] = (cl_context_properties)CL_CONTEXT_PLATFORM;
        props[1] = (cl_context_properties)s->platform;
        props[2] = 0;
        s->ctx = s->fns.CreateContext(props, 1, &s->dev, NULL, NULL, &e);
        if (!s->ctx || e != 0) { set_err(s, "CreateContext cl=%d", e); ocl_close(s); return NULL; }
        s->q = s->fns.CreateCommandQueue(s->ctx, s->dev, 0, &e);
        if (!s->q || e != 0) { set_err(s, "CreateCommandQueue cl=%d", e); ocl_close(s); return NULL; }
    }

    /* ④ JIT 编内核（MNN 同款：源码内嵌、运行时编）；轻量探测跳过这一步 */
    if (!with_kernel) {
        LOGI("OpenCL 就绪（轻量）：%s / %s · %u CU · %u MHz（未编内核）", s->plat_name,
             s->dev_name, s->compute_units, s->clock_mhz);
        return s;
    }
    {
        double t0 = now_ms();
        cl_int e = 0;
        s->prog = s->fns.CreateProgramWithSource(s->ctx, 1, &KERNEL_SRC, NULL, &e);
        if (!s->prog || e != 0) { set_err(s, "CreateProgramWithSource cl=%d", e); ocl_close(s); return NULL; }
        e = s->fns.BuildProgram(s->prog, 1, &s->dev, "", NULL, NULL);
        if (e != 0) {
            char log[2048] = {0};
            s->fns.GetProgramBuildInfo(s->prog, s->dev, OCL_PROGRAM_BUILD_LOG, sizeof(log), log, NULL);
            set_err(s, "BuildProgram cl=%d 日志=%s", e, log);
            ocl_close(s);
            return NULL;
        }
        s->kernel = s->fns.CreateKernel(s->prog, "screen", &e);
        if (!s->kernel || e != 0) { set_err(s, "CreateKernel cl=%d", e); ocl_close(s); return NULL; }
        s->build_ms = (int)(now_ms() - t0);
    }
    LOGI("OpenCL 就绪：%s / %s · %u CU · %u MHz · JIT %dms", s->plat_name, s->dev_name,
         s->compute_units, s->clock_mhz, s->build_ms);
    return s;
}

void ocl_close(OclSession *s) {
    if (!s) return;
    if (s->buf_out_idx) s->fns.ReleaseMemObject(s->buf_out_idx);
    if (s->buf_out_cnt) s->fns.ReleaseMemObject(s->buf_out_cnt);
    if (s->buf_pct)   s->fns.ReleaseMemObject(s->buf_pct);
    if (s->buf_turn)  s->fns.ReleaseMemObject(s->buf_turn);
    if (s->buf_pe)    s->fns.ReleaseMemObject(s->buf_pe);
    if (s->buf_mcap)  s->fns.ReleaseMemObject(s->buf_mcap);
    if (s->buf_amt)   s->fns.ReleaseMemObject(s->buf_amt);
    if (s->buf_amp)   s->fns.ReleaseMemObject(s->buf_amp);
    if (s->buf_price) s->fns.ReleaseMemObject(s->buf_price);
    /* panel 资源（2026-12-13）：漏释放会在反复"探测→建矩阵"时把显存耗光，
     * 而症状是若干轮后 CreateBuffer 返回 -5（CL_OUT_OF_RESOURCES）—— 查起来很远。 */
    if (s->panel_cl) { s->fns.ReleaseMemObject(s->panel_cl); s->panel_cl = NULL; }
    if (s->panel_hi) { s->fns.ReleaseMemObject(s->panel_hi); s->panel_hi = NULL; }
    if (s->panel_lo) { s->fns.ReleaseMemObject(s->panel_lo); s->panel_lo = NULL; }
    if (s->panel_vo) { s->fns.ReleaseMemObject(s->panel_vo); s->panel_vo = NULL; }
    if (s->panel_aux) { s->fns.ReleaseMemObject(s->panel_aux); s->panel_aux = NULL; }
    if (s->panel_out) { s->fns.ReleaseMemObject(s->panel_out); s->panel_out = NULL; }
    if (s->panel_kernel) s->fns.ReleaseKernel(s->panel_kernel);
    if (s->panel_prog)   s->fns.ReleaseProgram(s->panel_prog);
    if (s->kernel) s->fns.ReleaseKernel(s->kernel);
    if (s->prog)   s->fns.ReleaseProgram(s->prog);
    if (s->q)      s->fns.ReleaseCommandQueue(s->q);
    if (s->ctx)    s->fns.ReleaseContext(s->ctx);
    free(s->host_idx);
    if (s->lib)    dlclose(s->lib);
    free(s);
}

int ocl_upload(OclSession *s, int slot, const float *data, int n) {
    if (!s || !data || n <= 0) return -1;
    cl_mem *target = NULL;
    switch (slot) {
        case OCL_SLOT_PCT:       target = &s->buf_pct;   break;
        case OCL_SLOT_TURNOVER:  target = &s->buf_turn;  break;
        case OCL_SLOT_PE:        target = &s->buf_pe;    break;
        case OCL_SLOT_CAP:       target = &s->buf_mcap;  break;
        case OCL_SLOT_AMOUNT:    target = &s->buf_amt;   break;
        case OCL_SLOT_AMPLITUDE: target = &s->buf_amp;   break;
        case OCL_SLOT_PRICE:     target = &s->buf_price; break;
        default: set_err(s, "未知 slot %d", slot); return -1;
    }
    double t0 = now_ms();
    /* 尺寸变了才重建；否则复用 —— "常驻显存"就是靠这一句。
     * **判据必须是这一列自己的容量**（buf_cap[slot]），不是全局 s->rows（见头文件里的说明）。 */
    if (slot < 0 || slot >= OCL_SLOT_COUNT) { set_err(s, "slot 越界 %d", slot); return -1; }
    if (*target && s->slot_cap[slot] != n) {
        s->fns.ReleaseMemObject(*target);
        *target = NULL;
        s->slot_cap[slot] = 0;
    }
    if (!*target) {
        cl_int e = 0;
        *target = s->fns.CreateBuffer(s->ctx, OCL_MEM_READ_ONLY, (cl_size_t)n * 4, NULL, &e);
        if (!*target || e != 0) { set_err(s, "CreateBuffer(slot=%d size=%d) cl=%d", slot, n, e); return -1; }
        s->slot_cap[slot] = n;
    }
    TRY(s->fns.EnqueueWriteBuffer(s->q, *target, OCL_TRUE, 0, (cl_size_t)n * 4, data, 0, NULL, NULL),
        "EnqueueWriteBuffer");
    s->rows = n;   /* 以最后一个上传为准；调用方保证各列同长 */
    s->upload_ms = (int)(now_ms() - t0);
    return 0;
}

int ocl_filter(OclSession *s, const float *bounds, int bound_count, int flags,
               int require_missing, int *out, int out_cap) {
    if (!s || !out || out_cap <= 0) return -1;
    if (!s->buf_pct || s->rows <= 0) { set_err(s, "还没上传行情"); return -1; }
    /* 所有要读的列必须同长 —— 否则 kernel 按 s->rows 取下标会越界读。 */
    if (s->slot_cap[OCL_SLOT_PCT] != s->rows || s->slot_cap[OCL_SLOT_TURNOVER] != s->rows ||
        s->slot_cap[OCL_SLOT_PE] != s->rows || s->slot_cap[OCL_SLOT_CAP] != s->rows ||
        s->slot_cap[OCL_SLOT_AMOUNT] != s->rows || s->slot_cap[OCL_SLOT_PRICE] != s->rows) {
        set_err(s, "列长度不一致（pct=%d rows=%d），拒绝执行",
                s->slot_cap[OCL_SLOT_PCT], s->rows);
        return -1;
    }
    if (bound_count < 9) { set_err(s, "边界参数不足（%d < 9）", bound_count); return -1; }
    if (!s->host_idx) {
        s->host_idx = (int *)calloc(OCL_OUT_MAX, sizeof(int));
        if (!s->host_idx) { set_err(s, "host_idx 分配失败"); return -1; }
        s->host_idx_cap = OCL_OUT_MAX;
    }

    /* 两个输出缓冲：索引表与计数。**必须是两个独立 cl_mem**，与 kernel 两个参数一一对应。
     * 踩过：把计数塞进索引缓冲头部（一个 cl_mem 顶两个参数）→ -52 CL_INVALID_KERNEL_ARGS。 */
    if (!s->buf_out_idx) {
        cl_int e = 0;
        s->buf_out_idx = s->fns.CreateBuffer(s->ctx, OCL_MEM_WRITE_ONLY, (cl_size_t)OCL_OUT_MAX * 4, NULL, &e);
        if (!s->buf_out_idx || e != 0) { set_err(s, "CreateBuffer(outIdx) cl=%d", e); return -1; }
    }
    if (!s->buf_out_cnt) {
        cl_int e = 0;
        s->buf_out_cnt = s->fns.CreateBuffer(s->ctx, OCL_MEM_READ_WRITE, sizeof(int), NULL, &e);
        if (!s->buf_out_cnt || e != 0) { set_err(s, "CreateBuffer(outCnt) cl=%d", e); return -1; }
    }
    int zero = 0;
    TRY(s->fns.EnqueueWriteBuffer(s->q, s->buf_out_cnt, OCL_TRUE, 0, 4, &zero, 0, NULL, NULL), "清零 outCount");

    cl_mem bPct = s->buf_pct, bTurn = s->buf_turn, bPe = s->buf_pe, bCap = s->buf_mcap;
    cl_mem bAmt = s->buf_amt, bAmp = s->buf_amp, bPrice = s->buf_price;
    cl_mem bOutIdx = s->buf_out_idx, bOutCnt = s->buf_out_cnt;
    cl_int  iFlags = (cl_int)flags, iReq = (cl_int)(require_missing ? 1 : 0), iOutMax = (cl_int)OCL_OUT_MAX;
    /* 参数序号必须与 KERNEL_SRC 签名逐字一致。写错不报错、只是结果不对——
     * 所以这里一条条列出来，不写循环。 */
    TRY(s->fns.SetKernelArg(s->kernel,  0, sizeof(cl_mem), &bPct),    "arg0 pct");
    TRY(s->fns.SetKernelArg(s->kernel,  1, sizeof(cl_mem), &bTurn),   "arg1 turnover");
    TRY(s->fns.SetKernelArg(s->kernel,  2, sizeof(cl_mem), &bPe),     "arg2 pe");
    TRY(s->fns.SetKernelArg(s->kernel,  3, sizeof(cl_mem), &bCap),    "arg3 cap");
    TRY(s->fns.SetKernelArg(s->kernel,  4, sizeof(cl_mem), &bAmt),    "arg4 amount");
    TRY(s->fns.SetKernelArg(s->kernel,  5, sizeof(cl_mem), &bAmp),    "arg5 amplitude");
    TRY(s->fns.SetKernelArg(s->kernel,  6, sizeof(cl_mem), &bPrice),  "arg6 price");
    TRY(s->fns.SetKernelArg(s->kernel,  7, sizeof(float), &bounds[0]), "arg7 minPct");
    TRY(s->fns.SetKernelArg(s->kernel,  8, sizeof(float), &bounds[1]), "arg8 maxPct");
    TRY(s->fns.SetKernelArg(s->kernel,  9, sizeof(float), &bounds[2]), "arg9 minTurn");
    TRY(s->fns.SetKernelArg(s->kernel, 10, sizeof(float), &bounds[3]), "arg10 maxTurn");
    TRY(s->fns.SetKernelArg(s->kernel, 11, sizeof(float), &bounds[4]), "arg11 minPe");
    TRY(s->fns.SetKernelArg(s->kernel, 12, sizeof(float), &bounds[5]), "arg12 maxPe");
    TRY(s->fns.SetKernelArg(s->kernel, 13, sizeof(float), &bounds[6]), "arg13 minCap");
    TRY(s->fns.SetKernelArg(s->kernel, 14, sizeof(float), &bounds[7]), "arg14 maxCap");
    TRY(s->fns.SetKernelArg(s->kernel, 15, sizeof(float), &bounds[8]), "arg15 minAmt");
    TRY(s->fns.SetKernelArg(s->kernel, 16, sizeof(cl_int), &iFlags),  "arg16 flags");
    TRY(s->fns.SetKernelArg(s->kernel, 17, sizeof(cl_int), &iReq),    "arg17 requireMissing");
    TRY(s->fns.SetKernelArg(s->kernel, 18, sizeof(cl_mem), &bOutIdx), "arg18 outIdx");
    TRY(s->fns.SetKernelArg(s->kernel, 19, sizeof(cl_mem), &bOutCnt), "arg19 outCount");
    TRY(s->fns.SetKernelArg(s->kernel, 20, sizeof(cl_int), &iOutMax), "arg20 outMax");

    /* 局部尺寸传 NULL，绝不传"指向 0 的指针"：
     * 踩过 clEnqueueNDRangeKernel 返回 -54(CL_INVALID_WORK_GROUP_SIZE)，
     * 不查返回值时表现为"成功但 0 命中"，比报错更难查。 */
    cl_size_t gsz = (cl_size_t)s->rows;
    TRY(s->fns.EnqueueNDRangeKernel(s->q, s->kernel, 1, NULL, &gsz, NULL, 0, NULL, NULL),
        "EnqueueNDRangeKernel");

    int count = 0;
    TRY(s->fns.EnqueueReadBuffer(s->q, s->buf_out_cnt, OCL_TRUE, 0, 4, &count, 0, NULL, NULL), "读命中数");
    int n = 0;
    if (count > 0) {
        int want = count < OCL_OUT_MAX ? count : OCL_OUT_MAX;
        if (want > out_cap) want = out_cap;
        TRY(s->fns.EnqueueReadBuffer(s->q, s->buf_out_idx, OCL_TRUE, 0, (cl_size_t)want * 4,
                                     s->host_idx, 0, NULL, NULL), "读命中索引");
        n = want;
    }
    TRY(s->fns.Finish(s->q), "Finish");
    for (int i = 0; i < n; i++) out[i] = s->host_idx[i];
    return count;   /* 真实命中总数（可能大于 out_cap）；负 = 出错 */
}


 
static const char *PANEL_SRC =
"#define NAN_ as_float(0x7fc00000u)\n"
"__kernel void panel(__global const float *cls, __global const float *his,\n"
"                    __global const float *los, __global const float *vos,\n"
"                    __global const float *auxs, const int m,\n"
"                    __global float *outs)\n"
"{\n"
"    int g = get_global_id(0);\n"
"    __global const float *cl = cls + g * m;\n"
"    __global const float *hi = his + g * m;\n"
"    __global const float *lo = los + g * m;\n"
"    __global const float *vo = vos + g * m;\n"
"    __global const float *ax = auxs + g * 8;\n"
"    __global float *o = outs + g * 29;\n"
"    for (int c = 0; c < 29; c++) o[c] = NAN_;\n"
"    int len = (int)ax[0];\n"
"    if (len < 21 || len > m) return;\n"
"    float c0 = cl[len - 1];\n"
"    if (!(c0 > 0.0f)) return;\n"
"    /* 0 FIVE_RET：与 5 个交易日前收盘比 */\n"
"    if (ax[1] > 0.0f) o[0] = (c0 / ax[1] - 1.0f) * 100.0f;\n"
"    /* 1 DIST60：距最近 60 根最高价（hi60 由 CPU 侧按 max(0,n-60) 取） */\n"
"    if (ax[6] > 0.0f) o[1] = (c0 / ax[6] - 1.0f) * 100.0f;\n"
"    /* 2/3/4 距 MA5/MA10/MA20 */\n"
"    for (int k = 0; k < 3; k++) {\n"
"        int period = (k == 0) ? 5 : ((k == 1) ? 10 : 20);\n"
"        if (len >= period) {\n"
"            float sum = 0.0f;\n"
"            for (int i = len - period; i < len; i++) sum += cl[i];\n"
"            float ma = sum / (float)period;\n"
"            if (ma > 0.0f) o[2 + k] = (c0 / ma - 1.0f) * 100.0f;\n"
"        }\n"
"    }\n"
"    /* 5 AMPLITUDE20：最近 20 天 (high-low)/昨收 的均值 */\n"
"    {\n"
"        float sum = 0.0f; int cnt = 0;\n"
"        int start = (len - 20 > 0) ? len - 20 : 0;\n"
"        for (int i = start; i < len; i++) {\n"
"            float prev = (i > 0) ? cl[i - 1] : ax[5];\n"
"            if (prev > 0.0f) { sum += (hi[i] - lo[i]) / prev * 100.0f; cnt++; }\n"
"        }\n"
"        if (cnt > 0) o[5] = sum / (float)cnt;\n"
"    }\n"
"    /* 6 TURNOVER5：库里没有流通股本 → 恒缺失（与 CPU 一致） */\n"
"    /* 7 VOL_RATIO：当日量 / 前 5 日均量（不含当日） */\n"
"    if (len >= 6) {\n"
"        float sum = 0.0f;\n"
"        for (int i = len - 6; i < len - 1; i++) sum += vo[i];\n"
"        float base = sum / 5.0f;\n"
"        if (base > 0.0f && vo[len - 1] > 0.0f) o[7] = vo[len - 1] / base;\n"
"    }\n"
"    /* 8 AMPLITUDE（当日振幅）：昨收取前一根 */\n"
"    if (len >= 2 && cl[len - 2] > 0.0f) o[8] = (hi[len - 1] - lo[len - 1]) / cl[len - 2] * 100.0f;\n"
"    /* 9 MA20_SLOPE */\n"
"    if (len >= 21) {\n"
"        float s1 = 0.0f, s2 = 0.0f;\n"
"        for (int i = len - 20; i < len; i++) s1 += cl[i];\n"
"        for (int i = len - 21; i < len - 1; i++) s2 += cl[i];\n"
"        float cur = s1 / 20.0f, prev = s2 / 20.0f;\n"
"        if (prev > 0.0f) o[9] = (cur / prev - 1.0f) * 100.0f;\n"
"    }\n"
"    /* 10 RET20 / 11 RET60 / 12 MOM_120_20 */\n"
"    if (ax[2] > 0.0f) o[10] = (c0 / ax[2] - 1.0f) * 100.0f;\n"
"    if (ax[3] > 0.0f) o[11] = (c0 / ax[3] - 1.0f) * 100.0f;\n"
"    if (ax[4] > 0.0f && ax[2] > 0.0f) o[12] = (ax[2] / ax[4] - 1.0f) * 100.0f;\n"
"    /* 13 REL_STRENGTH_60：需要全样本中位数 → CPU 侧回填，这里恒 NaN */\n"
"    if (len >= 60) {\n"
"        /* 14 VOL_60：60 日收益率标准差（两趟：先均值再离差平方，避免 float 抵消误差） */\n"
"        float mean = 0.0f;\n"
"        for (int i = len - 60; i < len; i++) {\n"
"            float prev = cl[i - 1];\n"
"            if (prev > 0.0f) mean += cl[i] / prev - 1.0f;\n"
"        }\n"
"        mean /= 60.0f;\n"
"        float var = 0.0f;\n"
"        for (int i = len - 60; i < len; i++) {\n"
"            float prev = cl[i - 1];\n"
"            if (prev > 0.0f) { float r = cl[i] / prev - 1.0f - mean; var += r * r; }\n"
"        }\n"
"        var /= 60.0f;\n"
"        if (var > 0.0f) o[14] = sqrt(var) * 100.0f;\n"
"        /* 15 MDD_60：60 日最大回撤 */\n"
"        float maxC = 0.0f, mdd = 0.0f;\n"
"        for (int i = len - 60; i < len; i++) {\n"
"            if (cl[i] > maxC) maxC = cl[i];\n"
"            if (maxC > 0.0f) { float dd = (1.0f - cl[i] / maxC) * 100.0f; if (dd > mdd) mdd = dd; }\n"
"        }\n"
"        if (maxC > 0.0f) o[15] = mdd;\n"
"    }\n"
"    /* 16/17 250 日口径：不足 200 根一律缺失（与 CPU 的 enoughFor250 同口径） */\n"
"    {\n"
"        float maxH = 0.0f, minL = 1e30f;\n"
"        for (int i = 0; i < len; i++) {\n"
"            if (hi[i] > maxH) maxH = hi[i];\n"
"            if (lo[i] < minL) minL = lo[i];\n"
"        }\n"
"        if (len >= 200) {\n"
"            if (maxH > 0.0f) o[16] = (c0 / maxH - 1.0f) * 100.0f;\n"
"            if (maxH > minL) o[17] = (c0 - minL) / (maxH - minL) * 100.0f;\n"
"        }\n"
"    }\n"
"    /* 18 ATR_PCT：最近 14 根 (high-low) 均值 / 收盘 */\n"
"    if (len >= 14) {\n"
"        float atr = 0.0f;\n"
"        for (int i = len - 14; i < len; i++) atr += hi[i] - lo[i];\n"
"        o[18] = (atr / 14.0f) / c0 * 100.0f;\n"
"    }\n"
"    /* 19 UP_DAYS_50：最近 50 根里上涨日占比（样本 <40 天缺失） */\n"
"    {\n"
"        int up = 0, cnt = 0;\n"
"        for (int i = (len - 50 > 1) ? len - 50 : 1; i < len; i++) {\n"
"            float prev = cl[i - 1];\n"
"            if (prev > 0.0f) { cnt++; if (cl[i] > prev) up++; }\n"
"        }\n"
"        if (cnt >= 40) o[19] = (float)up / (float)cnt * 100.0f;\n"
"    }\n"
"    /* 20 VOL_TREND：5 日均量 / 20 日均量 */\n"
"    if (len >= 20) {\n"
"        float v5 = 0.0f, v20 = 0.0f;\n"
"        for (int i = len - 20; i < len; i++) { v20 += vo[i]; if (i >= len - 5) v5 += vo[i]; }\n"
"        if (v20 > 0.0f) o[20] = (v5 / 5.0f) / (v20 / 20.0f);\n"
"    }\n"
"    /* ── 21..28 v6 八列（与 extrasOf 同序同步长；种子取窗口首根收盘，CPU 侧也是如此）── */\n"
"    /* 21/22/23 MACD DIF/DEA/柱：EMA12/EMA26 → dif → dea 全在**同一遍**推进 */\n"
"    if (len >= 26) {\n"
"        float k12 = 2.0f / 13.0f, k26 = 2.0f / 27.0f, k9 = 2.0f / 10.0f;\n"
"        float a12 = cl[0], a26 = cl[0], dea = 0.0f, dif = 0.0f;\n"
"        for (int i = 1; i < len; i++) {\n"
"            a12 = cl[i] * k12 + a12 * (1.0f - k12);\n"
"            a26 = cl[i] * k26 + a26 * (1.0f - k26);\n"
"            dif = a12 - a26;\n"
"            dea = dif * k9 + dea * (1.0f - k9);\n"
"        }\n"
"        o[21] = dif / c0 * 100.0f;\n"
"        o[22] = dea / c0 * 100.0f;\n"
"        o[23] = (dif - dea) / c0 * 100.0f;\n"
"    }\n"
"    /* 24 RSI14：近 14 根涨跌幅之和（平盘=50、全涨=100、全跌=0） */\n"
"    if (len >= 15) {\n"
"        float gain = 0.0f, loss = 0.0f;\n"
"        for (int i = len - 14; i < len; i++) {\n"
"            float d = cl[i] - cl[i - 1];\n"
"            if (d > 0.0f) gain += d; else loss -= d;\n"
"        }\n"
"        if (gain == 0.0f && loss == 0.0f) o[24] = 50.0f;\n"
"        else if (loss == 0.0f) o[24] = 100.0f;\n"
"        else if (gain == 0.0f) o[24] = 0.0f;\n"
"        else o[24] = 100.0f - 100.0f / (1.0f + gain / loss);\n"
"    }\n"
"    /* 25/26 KDJ K/D：从第 9 根起递推（RSV 用 9 日高低），初值 50 */\n"
"    if (len >= 9) {\n"
"        float kk = 50.0f, dd = 50.0f;\n"
"        for (int i = 8; i < len; i++) {\n"
"            float hh = hi[i], ll = lo[i];\n"
"            for (int j = i - 8; j < i; j++) { if (hi[j] > hh) hh = hi[j]; if (lo[j] < ll) ll = lo[j]; }\n"
"            float rsv = (hh > ll) ? (cl[i] - ll) / (hh - ll) * 100.0f : 50.0f;\n"
"            kk = kk * 2.0f / 3.0f + rsv / 3.0f;\n"
"            dd = dd * 2.0f / 3.0f + kk / 3.0f;\n"
"        }\n"
"        o[25] = kk; o[26] = dd;\n"
"    }\n"
"    /* 27/28 BOLL %b / 带宽：20 日两趟（先均值再离差平方，避免 float 抵消） */\n"
"    if (len >= 20) {\n"
"        float s20 = 0.0f;\n"
"        for (int i = len - 20; i < len; i++) s20 += cl[i];\n"
"        float mid = s20 / 20.0f;\n"
"        float vs = 0.0f;\n"
"        for (int i = len - 20; i < len; i++) { float x = cl[i] - mid; vs += x * x; }\n"
"        float sd = sqrt(vs / 20.0f);\n"
"        float up = mid + 2.0f * sd, dn = mid - 2.0f * sd;\n"
"        if (up > dn) o[27] = (c0 - dn) / (up - dn) * 100.0f;\n"
"        if (mid > 0.0f) o[28] = (up - dn) / mid * 100.0f;\n"
"    }\n"
"}\n";

/* ── panel：派生矩阵批量（语义见 PANEL_SRC 顶部注释）────────────────────── */
static int panel_build(OclSession *s) {
    if (s->panel_kernel) return 0;
    cl_int e = 0;
    s->panel_prog = s->fns.CreateProgramWithSource(s->ctx, 1, &PANEL_SRC, NULL, &e);
    if (!s->panel_prog || e != 0) { set_err(s, "panel CreateProgramWithSource cl=%d", e); return -1; }
    e = s->fns.BuildProgram(s->panel_prog, 1, &s->dev, "", NULL, NULL);
    if (e != 0) {
        char log[4096] = {0};
        s->fns.GetProgramBuildInfo(s->panel_prog, s->dev, OCL_PROGRAM_BUILD_LOG, sizeof(log), log, NULL);
        set_err(s, "panel BuildProgram cl=%d 日志=%s", e, log);
        s->fns.ReleaseProgram(s->panel_prog); s->panel_prog = NULL;
        return -1;
    }
    s->panel_kernel = s->fns.CreateKernel(s->panel_prog, "panel", &e);
    if (!s->panel_kernel || e != 0) { set_err(s, "panel CreateKernel cl=%d", e); return -1; }
    return 0;
}

static void panel_free_bufs(OclSession *s) {
    if (s->panel_cl) { s->fns.ReleaseMemObject(s->panel_cl); s->panel_cl = NULL; }
    if (s->panel_hi) { s->fns.ReleaseMemObject(s->panel_hi); s->panel_hi = NULL; }
    if (s->panel_lo) { s->fns.ReleaseMemObject(s->panel_lo); s->panel_lo = NULL; }
    if (s->panel_vo) { s->fns.ReleaseMemObject(s->panel_vo); s->panel_vo = NULL; }
    if (s->panel_aux) { s->fns.ReleaseMemObject(s->panel_aux); s->panel_aux = NULL; }
    if (s->panel_out) { s->fns.ReleaseMemObject(s->panel_out); s->panel_out = NULL; }
    s->panel_cap = 0; s->panel_k = 0;
}

static int panel_buffers(OclSession *s, int m, int k) {
    int need = m * k;
    if (s->panel_cap >= need && s->panel_k == k && s->panel_out) return 0;
    panel_free_bufs(s);
    cl_int e = 0;
    cl_size_t bytes = (cl_size_t)need * 4;
    s->panel_cl = s->fns.CreateBuffer(s->ctx, OCL_MEM_READ_ONLY, bytes, NULL, &e);
    if (!s->panel_cl || e != 0) { set_err(s, "panel CreateBuffer(cl) cl=%d", e); return -1; }
    s->panel_hi = s->fns.CreateBuffer(s->ctx, OCL_MEM_READ_ONLY, bytes, NULL, &e);
    if (!s->panel_hi || e != 0) { set_err(s, "panel CreateBuffer(hi) cl=%d", e); return -1; }
    s->panel_lo = s->fns.CreateBuffer(s->ctx, OCL_MEM_READ_ONLY, bytes, NULL, &e);
    if (!s->panel_lo || e != 0) { set_err(s, "panel CreateBuffer(lo) cl=%d", e); return -1; }
    s->panel_vo = s->fns.CreateBuffer(s->ctx, OCL_MEM_READ_ONLY, bytes, NULL, &e);
    if (!s->panel_vo || e != 0) { set_err(s, "panel CreateBuffer(vo) cl=%d", e); return -1; }
    s->panel_aux = s->fns.CreateBuffer(s->ctx, OCL_MEM_READ_ONLY, (cl_size_t)k * 8 * 4, NULL, &e);
    if (!s->panel_aux || e != 0) { set_err(s, "panel CreateBuffer(aux) cl=%d", e); return -1; }
    s->panel_out = s->fns.CreateBuffer(s->ctx, OCL_MEM_WRITE_ONLY, (cl_size_t)k * OCL_PANEL_COLS * 4, NULL, &e);
    if (!s->panel_out || e != 0) { set_err(s, "panel CreateBuffer(out) cl=%d", e); return -1; }
    s->panel_cap = need; s->panel_k = k;
    return 0;
}

int ocl_panel(OclSession *s, int m, int k, const float *cl, const float *hi, const float *lo,
              const float *vo, const float *aux, float *out) {
    if (!s || !s->fns.EnqueueNDRangeKernel) { return -1; }
    if (m <= 0 || k <= 0 || m > 4096 || k > 200000) { set_err(s, "panel 尺寸非法 m=%d k=%d", m, k); return -1; }
    if (panel_build(s) != 0) return -1;
    if (panel_buffers(s, m, k) != 0) return -1;
    cl_size_t bytes = (cl_size_t)m * k * 4;
    TRY(s->fns.EnqueueWriteBuffer(s->q, s->panel_cl, OCL_TRUE, 0, bytes, cl, 0, NULL, NULL), "panel 上传 cl");
    TRY(s->fns.EnqueueWriteBuffer(s->q, s->panel_hi, OCL_TRUE, 0, bytes, hi, 0, NULL, NULL), "panel 上传 hi");
    TRY(s->fns.EnqueueWriteBuffer(s->q, s->panel_lo, OCL_TRUE, 0, bytes, lo, 0, NULL, NULL), "panel 上传 lo");
    TRY(s->fns.EnqueueWriteBuffer(s->q, s->panel_vo, OCL_TRUE, 0, bytes, vo, 0, NULL, NULL), "panel 上传 vo");
    TRY(s->fns.EnqueueWriteBuffer(s->q, s->panel_aux, OCL_TRUE, 0, (cl_size_t)k * 8 * 4, aux, 0, NULL, NULL), "panel 上传 aux");
    cl_mem bCl = s->panel_cl, bHi = s->panel_hi, bLo = s->panel_lo, bVo = s->panel_vo;
    cl_mem bAux = s->panel_aux, bOut = s->panel_out;
    cl_int iM = (cl_int)m;
    TRY(s->fns.SetKernelArg(s->panel_kernel, 0, sizeof(cl_mem), &bCl), "panel arg0 cl");
    TRY(s->fns.SetKernelArg(s->panel_kernel, 1, sizeof(cl_mem), &bHi), "panel arg1 hi");
    TRY(s->fns.SetKernelArg(s->panel_kernel, 2, sizeof(cl_mem), &bLo), "panel arg2 lo");
    TRY(s->fns.SetKernelArg(s->panel_kernel, 3, sizeof(cl_mem), &bVo), "panel arg3 vo");
    TRY(s->fns.SetKernelArg(s->panel_kernel, 4, sizeof(cl_mem), &bAux), "panel arg4 aux");
    TRY(s->fns.SetKernelArg(s->panel_kernel, 5, sizeof(cl_int), &iM), "panel arg5 m");
    TRY(s->fns.SetKernelArg(s->panel_kernel, 6, sizeof(cl_mem), &bOut), "panel arg6 out");
    cl_size_t gsz = (cl_size_t)k;
    TRY(s->fns.EnqueueNDRangeKernel(s->q, s->panel_kernel, 1, NULL, &gsz, NULL, 0, NULL, NULL),
        "panel EnqueueNDRangeKernel");
    TRY(s->fns.EnqueueReadBuffer(s->q, s->panel_out, OCL_TRUE, 0,
        (cl_size_t)k * OCL_PANEL_COLS * 4, out, 0, NULL, NULL), "panel 读回");
    TRY(s->fns.Finish(s->q), "panel Finish");
    return 0;
}
