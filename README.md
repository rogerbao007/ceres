<div align="center">

<img src="assets/readme/banner.webp" width="100%" alt="谷神星 Ceres" />

<h1>谷神星 · Ceres</h1>

<p><strong>量化筛选与分析 · 个股页面信息齐全 · 多源资讯</strong><br/>
Android 原生行情应用（Kotlin + Jetpack Compose）</p>

<p>由 <a href="https://github.com/rogerbao007">@rogerbao007</a> 与 AI 开发助手 <strong>DeepSeek V4.1flash</strong> 协作开发</p>

<p>
  <img alt="Android 8.0 及以上" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=for-the-badge&logo=android&logoColor=white" />
  <img alt="Kotlin + Compose" src="https://img.shields.io/badge/Kotlin-Compose-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white" />
  <img alt="AGPL-3.0" src="https://img.shields.io/badge/License-AGPL--3.0-2E86DE?style=for-the-badge" />
</p>

<p><a href="#特色">特色</a> · <a href="#界面">界面</a> · <a href="#数据从哪来">数据</a> · <a href="#开发与构建">开发</a> · <a href="#常见问题">常见问题</a></p>

<p><img src="assets/readme/hero-screens.webp" width="100%" alt="谷神星实拍界面：量化选股、个股详情、发现资讯" /></p>

</div>

## 为什么是谷神星

A 股行情软件很多，但把下面三件事同时做扎实的并不多：

1. **筛选与分析**——不止「涨得好」，而是从估值、质量、成长、趋势、量价、资金等因子出发做量化筛选，给出可追溯的命中理由与因子分层统计；
2. **个股页面信息齐全**——分时 / 五日 / K 线、五档、逐笔、资金流、关键指标、估值财务、公告与资讯，一页看完；
3. **资讯与消息面**——多源快讯与资讯按时间混排、来源标清，还能把当日行情、涨跌家数、热点板块与新闻归纳成结构化的消息面分析。

还有一条贯穿全部界面的原则：**数据不说谎**——缺就是缺（「—」而不是 0）、部分就是部分、时间写在脸上、源不支持的能力直接说明。

## 特色

### 筛选与分析

- 四档量化：**长线**（估值 / 质量 / 股息 / 成长）、**中线**（趋势 / 相对强度 / 板块共振）、**短线**（量价 / 换手 / 资金流 / 形态）、**精选**（小市值成长趋势）；
- 预设策略可改可存，命中股票给出打分与理由；缺数据的因子跳过，不拿 0 分糊弄；
- **因子实验室**：单因子分层回测 / IC / 分组表现（历史统计，不构成未来收益承诺）；
- **双池交集**：两个观察池取交集，快速收窄范围；
- 最近跑过的筛选记录可回看。

### 个股页面

- 分时 / 五日 / 日 / 周 / 月 K 线（A 股支持 30 / 60 分钟）；
- 五档、逐笔成交（默认收起，点开看 15 笔）、资金流、关键指标、估值与财务摘要、公告与简况、相关资讯；
- 全屏图表支持缩放平移、十字光标、水平线 / 趋势线 / 文字画线。

### 资讯与发现

- 多源快讯与资讯混排，按时间新旧排序，来源标清；
- AI 消息面分析把当日指数走势、涨跌家数、热点板块与相关新闻归纳成结构化结论；
- **AI 只做归纳，不编造数据**：没有数字来源的地方就明说看不到。

### 其他常用功能

自选多分组与排序、行情页（指数 / 涨跌家数 / 板块榜）、板块与热力图（按成交额热度）、条件预警、搜索（股票 / 指数 / 板块 / 基金）、关键指标页、转债池、基金自选、数据源设置与诊断、备份恢复。

## 界面

- 浅色 / 深色双主题；**材质三档**：关闭 / 轻 / 强（玻璃底栏与卡片层次）；
- 主题色与云背景可调，低端机可关闭重效果；
- 字体缩放、大字号与平板 / 折叠屏 / 大屏自适应；
- 主要控件带无障碍语义；触感反馈可开关；
- 非交易时段保留缓存快照并标注时间；陈旧数据有视觉提示。

## 数据从哪来

谷神星没有自己的服务器，行情请求由你的手机直接发往公开数据源：

- **行情**：通达信（本地 socket）、腾讯、新浪、东方财富、同花顺（有 Key 时）、Tushare（建库回补）、Finnhub / Twelve Data（港美补充）；
- **调度**：并发与令牌预算、限频、退让、失败冷却、多源降级；
- **缓存**：内存 TTL、磁盘缓存、骨架快照、本地日线库（种子 + 增量），离线也能看最近的数据并标明时间；
- **新鲜度**：价格、成交量、估值、资金流都带时间戳与覆盖范围，过期就标过期。

> 行情来自公开接口，可能因限流、网络或维护暂时缺失；界面会解释原因，而不是给一个看起来正常的值。

### 市场覆盖

- **A 股是主线**：功能最全（自选 / 行情 / 板块 / 热力图 / 量化 / 资讯 / 预警 / 转债 / 基金）。
- **港股 / 美股 / 期货**：只提供基础的自选、行情、分时与日周月 K 线；免费数据源覆盖有限，能力还在完善中，**不是专业的跨市场终端**。不支持的周期或字段会从界面隐藏，不会画一条假的曲线。

## 开发与构建

**前置**：JDK 17、Gradle 8.9、Android SDK（`compileSdk 35` / `build-tools 35.0.0`）。仓库**不含** Gradle wrapper jar，`./gradlew` 是本仓自带的入口脚本（读 `tools/env.sh` 解析工具链，不连任何私有仓库）。

```bash
. tools/env.sh                     # 解析 JDK 17 / Gradle 8.9 / Android SDK，arm64 宿主顺带注入 aapt2 覆盖
./gradlew :app:assembleDebug       # 首次会联网拉取 AGP 8.7.3 / Kotlin 2.0.21 / Compose 1.7.3
# 产物：app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell dumpsys package com.ceres.android | grep -E "versionName|versionCode"   # 应与 version.properties 一致
```

- **签名**：debug 变体走 **AGP 默认的用户调试签名**（首次构建时在 `~/.android/debug.keystore` 自动生成，**不在仓库里**）。这个签名只够你自己装到手机上验证，**不能当作发布版**；要分发请自备正式签名，并在仓库外配置。
- **内存**：`gradle.properties` 已按小内存机器调好（Gradle 堆 1536m / Kotlin 守护进程 2560m / `workers.max=2`）。**不要**用 `-Dorg.gradle.jvmargs` 再往上调；机器吃紧时先 `free -g` 看一眼，别同时开两个 Gradle。
- **离线构建**：依赖已经缓存过，才加 `--offline`；首次构建必须联网。
- **探针**（`tools/smoke/**`，随仓发布 **8 支 `.kt`**：6 支可跑探针 + `ProbeUtil` / `AnalysisFixtures` 两个公共 helper）：

```bash
./gradlew :preview:probe -PprobeMain=com.ceres.preview.LocaleFormatProbeKt
```

| 目录 / 文件 | 内容 |
|---|---|
| `app/` | Android 壳（Application / MainActivity / 打包 / 资源 / 版本注入） |
| `data/` | 数据层（源腿、调度、缓存、本地库、派生矩阵） |
| `ui/` | Compose 页面、组件、图表、主题、文案 |
| `preview/` | 离屏渲染与探针宿主（开发工具，不进 APK） |
| `tools/smoke/` | 探针源码（仅 8 支 `.kt`：`ProbeUtil`、`LocaleFormatProbe`、`AlertRetargetProbe`、`KeyEncryptionProbe`、`NewsLayoutProbe`、`EdgeFadePaintProbe`、`AnalysisQueueProbe`、`AnalysisFixtures`） |
| `tools/env.sh` | 工具链解析（JDK / Gradle / SDK / aapt2） |
| `gradlew`、`gradle.properties`、`*.gradle.kts` | 构建入口与配置；版本号唯一来源是 `version.properties` |
| `.github/` | CI、PR / issue 模板、CODEOWNERS、workflow 策略脚本 |

更多入口：[CONTRIBUTING.md](CONTRIBUTING.md) · [SECURITY.md](SECURITY.md) · [LICENSE](LICENSE)。架构与数据源的详细说明不随本仓发布，以代码与探针为准。

## 常见问题

**要花钱吗？**  
不用。应用免费、无广告、无内购。

**数据安全吗？**  
没有统计 / 崩溃 / 广告 SDK，自选与偏好只在本机；API Key 仅在本机加密存储，界面只显示末 4 位，备份不包含 Key。行情请求由手机直接发往公开数据源，不经过开发者服务器。

**为什么某项显示「—」？**  
可能是数据源没有这项、不在当前免费能力范围内，或暂时取数失败；页面上的能力说明会告诉你是哪一种。

**支持哪些市场？**  
A 股是完整主线；港股 / 美股 / 期货目前是附带基础视图，能力有限，不建议当作专业跨市场终端使用。

## 声明与许可

- 行情与资讯来自公开网络接口，**仅供学习与研究，不构成投资建议**；请遵守各数据源使用条款，不要对本应用只读的第三方接口做压测或扫描。
- **本仓以 [AGPL-3.0](LICENSE) 发布**；分发修改版需同样以 AGPL-3.0 开源（含通过网络提供服务的场景）。
- **入站许可**：向本仓提交的贡献（代码、文档、图片等）默认按 AGPL-3.0 授权并入本仓，无需另签贡献者协议；你保留自己作品的著作权，但请勿提交你无权授权的第三方素材。
- **字体**：界面字体为 **MiSans**（小米科技发布，来源 <https://hyperos.mi.com/font/> ，面向全社会免费商用、允许嵌入到应用中）。按该字体的许可协议，本项目：①在应用内明确注明使用 MiSans 字体；②未对字体做改编或二次开发（`app/src/main/assets/fonts/` 内为原样字体文件，仅用于随应用打包）；③**不单独分发、再许可或售卖字体文件本身**。需要使用 MiSans 请到官方站点自行下载并遵守其许可；该许可不覆盖本仓其他代码与内容。
- **签名**：仓库不含任何签名文件；debug 包使用 AGP 默认的用户调试签名，仅用于本机自测。对外分发请使用你自己的正式签名，并自行承担签名与合规责任。
- 开发协作：**[@rogerbao007](https://github.com/rogerbao007) + AI 开发助手 DeepSeek V4.1flash**。
- 感谢 Jetpack Compose、Kotlin 与各开源数据接口生态。

<div align="center">
<br/>
<sub>谷神星 · Ceres — 数据不说谎，行情有来处。</sub>
</div>
