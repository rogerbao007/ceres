/*
 * ocl_bridge.h —— OpenCL 算力桥的内部接口（不对外，Kotlin 只看到 JNI）。
 *
 * 设计约束（照 MNN，见 docs/gpu-opencl-vulkan.md §二）：
 *   1. **不链接 libOpenCL**：Android 没有平台 API。只能 dlopen，找不到就"不可用"。
 *   2. 候选路径按厂商优先级试；失败要能说出试过哪些、各自错在哪 ——
 *      MNN 只打一句 "Parsing OpenCL symbols error !!!"，用户没法诊断，我们不重复这个错。
 *   3. 内核源码内嵌、运行时 JIT 编译（和 MNN 一样）。编译失败要把 build log 原样带出来。
 *   4. **任何一步失败都只让"加速"不可用，绝不影响 app 启动** —— 全部走返回值，不 abort。
 *
 * 为什么用 float 不用 double：Mali/Adreno 的 double 是 1/64 速率或直接不支持
 * （cl_khr_fp64 在移动 GPU 上常缺席）。行情筛选用 float 足够：价格 2 位小数、
 * 涨跌幅 2 位小数、PE/市值/成交额量级差大但只做区间比较。
 */
#ifndef CERES_OCL_BRIDGE_H
#define CERES_OCL_BRIDGE_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/* ── 类型（不 include CL/CL.h：Android 没有那份头文件）────────────────────── */
typedef int            cl_int;
typedef unsigned int   cl_uint;
typedef unsigned long  cl_ulong;
typedef unsigned long  cl_bitfield;
typedef unsigned long  cl_device_type;
typedef void          *cl_platform_id;
typedef void          *cl_device_id;
typedef void          *cl_context;
typedef void          *cl_command_queue;
typedef void          *cl_program;
typedef void          *cl_kernel;
typedef void          *cl_mem;
typedef cl_bitfield    cl_mem_flags;
typedef cl_uint        cl_bool;
typedef size_t         cl_size_t;
/* android aarch64 上 intptr_t 就是 long（ILP32 LP64）；-nostdlib 下不引 stdint.h，直接写 long。 */
typedef long           cl_context_properties;

/* ── 常量 ─────────────────────────────────────────────────────────────── */
#define OCL_TRUE                    1
#define OCL_DEVICE_TYPE_GPU         (1UL << 2)
/* CL_DEVICE_TYPE_ALL 是 0xFFFFFFFF，不是 0xFF —— 之前注释里的"近似"写错了：
 * 0xFF 把 accelerator/custom 等位全丢掉，在某些只报 ALL 的驱动上就查不到设备。 */
#define OCL_DEVICE_TYPE_ALL         0xFFFFFFFFUL
/* clCreateContext 的 properties 键。Android 没有 CL/cl.h，只能自己写值。 */
#define CL_CONTEXT_PLATFORM         0x1084
#define OCL_MEM_READ_ONLY           (1UL << 2)
#define OCL_MEM_WRITE_ONLY          (1UL << 1)
#define OCL_MEM_READ_WRITE          (1UL << 0)
#define OCL_MEM_COPY_HOST_PTR       (1UL << 5)

/* panel 输出列数 = DerivedMatrix.Col.ALL.size（21）。写死在这里而不是从 Java 传：
 * 列顺序是**两端共同契约**，传错了不会崩、只会把数值填进错列。 */
/* 2026-12-14：21 → 29。v6 八列（MACD/RSI/KDJ/BOLL）搬进内核后必须同步这个数与 C 侧
 * kernel 的 stride —— 两处不等 = 读回按 21 步长切 29 列的数据，整列错位。 */
#define OCL_PANEL_COLS              29

#define OCL_PLATFORM_NAME           0x0902
#define OCL_PLATFORM_VENDOR         0x0903
#define OCL_PLATFORM_VERSION        0x0901
#define OCL_DEVICE_NAME             0x102B
#define OCL_DEVICE_VENDOR           0x102C
#define OCL_DEVICE_VERSION          0x102F
#define OCL_DEVICE_MAX_COMPUTE_UNITS 0x1002
#define OCL_DEVICE_MAX_CLOCK_FREQUENCY 0x100C
#define OCL_DEVICE_GLOBAL_MEM_SIZE  0x101F
#define OCL_DEVICE_MAX_WORK_GROUP_SIZE 0x1004
#define OCL_PROGRAM_BUILD_LOG       0x1183

/* ── 函数指针表 ────────────────────────────────────────────────────────── */
typedef struct {
    cl_int (*GetPlatformIDs)(cl_uint, cl_platform_id *, cl_uint *);
    cl_int (*GetPlatformInfo)(cl_platform_id, cl_uint, cl_size_t, void *, cl_size_t *);
    cl_int (*GetDeviceIDs)(cl_platform_id, cl_device_type, cl_uint, cl_device_id *, cl_uint *);
    cl_int (*GetDeviceInfo)(cl_device_id, cl_uint, cl_size_t, void *, cl_size_t *);
    cl_context (*CreateContext)(const void *, cl_uint, const cl_device_id *, void *, void *, cl_int *);
    cl_command_queue (*CreateCommandQueue)(cl_context, cl_device_id, cl_bitfield, cl_int *);
    cl_int (*ReleaseContext)(cl_context);
    cl_int (*ReleaseCommandQueue)(cl_command_queue);
    cl_program (*CreateProgramWithSource)(cl_context, cl_uint, const char **, const cl_size_t *, cl_int *);
    cl_int (*BuildProgram)(cl_program, cl_uint, const cl_device_id *, const char *, void *, void *);
    cl_int (*GetProgramBuildInfo)(cl_program, cl_device_id, cl_uint, cl_size_t, void *, cl_size_t *);
    cl_int (*ReleaseProgram)(cl_program);
    cl_kernel (*CreateKernel)(cl_program, const char *, cl_int *);
    cl_int (*ReleaseKernel)(cl_kernel);
    cl_int (*SetKernelArg)(cl_kernel, cl_uint, cl_size_t, const void *);
    cl_mem (*CreateBuffer)(cl_context, cl_mem_flags, cl_size_t, void *, cl_int *);
    cl_int (*ReleaseMemObject)(cl_mem);
    cl_int (*EnqueueWriteBuffer)(cl_command_queue, cl_mem, cl_bool, cl_size_t, cl_size_t, const void *, cl_uint, const void *, void *);
    cl_int (*EnqueueReadBuffer)(cl_command_queue, cl_mem, cl_bool, cl_size_t, cl_size_t, void *, cl_uint, const void *, void *);
    cl_int (*EnqueueNDRangeKernel)(cl_command_queue, cl_kernel, cl_uint, const cl_size_t *, const cl_size_t *, const cl_size_t *, cl_uint, const void *, void *);
    cl_int (*Finish)(cl_command_queue);
} OclFns;

/* ── slot 编号（必须排在结构体之前，buf_cap 数组要用 OCL_SLOT_COUNT）── */
#define OCL_SLOT_PCT       0
#define OCL_SLOT_TURNOVER  1
#define OCL_SLOT_PE        2
#define OCL_SLOT_CAP       3
#define OCL_SLOT_AMOUNT    4
#define OCL_SLOT_AMPLITUDE 5
#define OCL_SLOT_PRICE     6
#define OCL_SLOT_COUNT     7

/* ── 我们的列存：与 Kotlin 侧 ComputeEngine.Columns 的字段一一对应 ────── */
typedef struct {
    int       size;
    float    *pct;
    float    *turnover;
    float    *pe;
    float    *cap;         /* 总市值，元 */
    float    *amount;      /* 成交额，元 */
    float    *amplitude;   /* 振幅 % */
    float    *price;
    float    *high;
    float    *low;
    float    *volume;
} OclColumns;

/* ── 会话：一次 init 之后反复用（数据常驻显存，这是 GPU 唯一可能赢的形态）── */
typedef struct {
    OclFns        fns;
    void         *lib;              /* dlopen 句柄 */
    const char   *lib_path;         /* 实际用上的路径（诊断用） */
    cl_context    ctx;
    cl_command_queue q;
    cl_program    prog;
    cl_kernel     kernel;
    cl_device_id  dev;
    cl_platform_id platform;        /* 设备所属平台；CreateContext 必须用它（不指定会被驱动乱挑） */
    /* 设备信息（诊断用） */
    char          dev_name[160];
    char          plat_name[160];
    char          dev_version[160];
    unsigned int  compute_units;
    unsigned int  clock_mhz;
    unsigned long global_mem;
    /* 列缓冲：init 后常驻 */
    cl_mem        buf_pct, buf_turn, buf_pe, buf_mcap, buf_amt, buf_amp, buf_price, buf_vextra;
    cl_mem        buf_out_idx;     /* cl_mem，输出命中索引 */
    cl_mem        buf_out_cnt;     /* cl_mem，输出命中计数（kernel 里 atomic_add）*/
    int           rows;             /* 已上传的行数；0 = 还没上传 */
    /* **每个 slot 各自的缓冲容量**。不能只看 s->rows：
     * 踩过 —— 行数从 2000 变 4000 时，第一列（PCT）因为 s->rows!=n 会重建，
     * 而它顺手把 s->rows 改成了 4000，后面六列就以为"尺寸没变"继续用 2000 元素的旧缓冲，
     * 于是往 2000 元素的缓冲写 4000 个 float → 命中数随轮次乱爬、大样本直接返回错误。
     * 这类错不崩、只把数字弄假，必须靠"逐列记尺寸"根治。 */
    int           slot_cap[OCL_SLOT_COUNT];
    /* 命中索引的宿主侧暂存区。放在会话里而不是函数栈/TLS：
     * 4096 个 int = 16KB，栈上放会爆（Android 主线程栈 1MB，但探针线程不一定）；
     * `__thread` 在 -nostdlib 链接下需要 __emutls_get_address（libc 才有），链不出来。 */
    int          *host_idx;
    int           host_idx_cap;
    /* ── panel：派生矩阵批量（2026-12-13）。缓冲按 m×k 复用，只增不减地重建。 ── */
    cl_program    panel_prog;
    cl_kernel     panel_kernel;
    cl_mem        panel_cl, panel_hi, panel_lo, panel_vo, panel_aux, panel_out;
    int           panel_cap;        /* 已分配容量（行数 m×k） */
    int           panel_k;          /* aux/out 是按 k 分配的，k 变了必须重建 */
    /* 诊断 */
    char          last_error[1024];
    int           build_ms;
    int           upload_ms;
} OclSession;

/* ── API ─────────────────────────────────────────────────────────────── */

/**
 * 交给我们一组"候选路径 + 已试记录"的探测。
 * 返回非 0 = 可用；0 = 不可用（`why` 里写清试过哪些、各自错在哪）。
 * `why` 至少 512 字节缓冲。
 */
int ocl_probe(const char *const *lib_paths, int path_count, char *why, int why_len, char *dev_info, int dev_len);

/**
 * **轻量探测**（2026-12-05）：只做 dlopen + dlsym + 枚举平台/设备 + 读设备信息，
 * **不建上下文、不 JIT 编内核**。
 *
 * 为什么要单独一档：设置页只需要"这台机器有没有 OpenCL、是什么设备"这一个答案，
 * 而 `ocl_probe` 会连内核一起编——那是整条链路里最重的两步，也是最容易踩厂商驱动实现差异的
 * 两步（BuildProgram 会在驱动里起编译器）。界面展示不该为此承担风险：
 * 真正要用 GPU 时（用户打开开关后第一次筛选）才走完整 `ocl_open`。
 */
int ocl_probe_light(const char *const *lib_paths, int path_count, char *why, int why_len, char *dev_info, int dev_len);

/** 打开会话：dlopen + 建上下文 + JIT 编内核。失败返回 NULL，`why` 里写原因。 */
OclSession *ocl_open(const char *const *lib_paths, int path_count, char *why, int why_len);

/** 释放会话（含 dlclose）。传 NULL 安全。 */
void ocl_close(OclSession *s);

/**
 * 派生矩阵批量计算（一个 work-item 一只票，遍历窗口内最多 250 根）。
 *
 * 语义与 `data/.../localdb/DerivedMatrix.kt::computeRow` 逐列对齐（列号见 PANEL_SRC 注释）；
 * 算不出来写 NaN，**绝不写 0**（0 会被排序当成有效值，比缺失更危险）。
 * 返回 0 成功；负 = 错误（原因在 s->last_error）。
 */
int ocl_panel(OclSession *s, int m, int k, const float *cl, const float *hi, const float *lo,
              const float *vo, const float *aux, float *out);

/**
 * 把一列 float 上传/刷新到显存。`slot` 取值见 OCL_SLOT_*。
 * 第一次调用会建缓冲；后续同 slot 调用是"复用 + 拷贝"，不重新分配 —— 这就是常驻的意义。
 */
int ocl_upload(OclSession *s, int slot, const float *data, int n);

/** 用已上传的列执行筛选。命中索引写进 `out`（最多 `out_cap` 个），返回命中总数（负 = 出错）。 */
/*
 * 用已上传的列执行筛选。
 *
 * `bounds` 布局（与 kernel 参数逐字对应，改一处必须两处一起改）：
 *   [0]minPct [1]maxPct [2]minTurn [3]maxTurn [4]minPe [5]maxPe
 *   [6]minCap(亿) [7]maxCap(亿) [8]minAmt
 *
 * `flags` 位掩码决定哪几个轴参与（bit0 pct / bit1 turnover / bit2 pe / bit3 cap / bit4 amount）。
 * **不设的轴连读都不读** —— 与 CPU 的 `Screening.legacyPass`（`if (filter.minPct != null || …)`）一致。
 *
 * `requireMissing` = 缺数据是否否决（1 = REQUIRE，0 = SKIP），对齐 ScreenFilter.legacyMissing。
 *
 * @return 命中总数（可能大于 out_cap，但索引只回前 out_cap 个）；负数 = 出错。
 */
int ocl_filter(OclSession *s, const float *bounds, int bound_count, int flags,
               int require_missing, int *out, int out_cap);


/*
 * 命中索引输出的上限。**不能小**：CPU 路径返回全部命中（实测 5585 行里最多 2388 个），
 * 若这里只给 64，GPU 返回的命中数就和 CPU 对不上 —— 界面上的「命中 N 只」会变成假的。
 * 4096 与数据层 SCREEN_HITS_MAX(4000) 同量级；超出时 outCount 仍返回真实总数，
 * 但只回前 4096 个索引（调用方排序要看前面的，够用）。
 */
#define OCL_OUT_MAX        4096

#ifdef __cplusplus
}
#endif
#endif /* CERES_OCL_BRIDGE_H */
