# 更新日志

> 格式遵循 [Keep a Changelog 1.1.0](https://keepachangelog.com/zh-CN/1.1.0/)；版本号以 `version.properties` 为唯一来源（`versionCode` / `versionName` 同源，构建时注入代码，不在 Kotlin 里写死）。
> 这里只写对用户可见的变化；逐条改动看 `git log`。

## [Unreleased]

### Changed
- 量化页：本轮结果明确「派生轴未就绪」时，等待后台矩阵算完后自动清缓存重跑一次（不再需要手动点“重算”）；进页 / 切档仍不自动重筛。
- 预警编辑中切换标的时，若已有修改，先询问是否保留当前编辑。
- 主题主色接线：切换「主色」后，底栏选中态、`OsButton` / `OsChip`、链接、标签、WebView CSS 与 LIVE 状态色统一跟随派生 `MaterialTheme.colorScheme.primary`（此前大量调用固定蓝 `Pal.accent`，改主色不生效）；`OsButton Filled` 前景改用 `onPrimary`（深色下白字压浅蓝的对比度问题一并修复）。

### Security
- 仓库不分发签名材料，调试构建默认使用本地 Android 调试密钥。

## [0.0.1] - 2026-12-27

`versionCode 1`｜包名 `com.ceres.android`｜源码 namespace `com.ceres.android`

### Added
- 谷神星（Ceres）首个独立版本：以 A 股为主线的行情与量化分析终端（Android，Kotlin + Compose）；港股 / 美股 / 期货仅带基础行情与图表视图。
- 自选、行情、热力图、个股详情（分时 / K 线 / 五档 / 逐笔 / 资讯 / 关键指标）、板块与成分股。
- 量化选股：长线 / 中线 / 短线 / 精选四档，条件筛选、因子实验室、双池交集。
- 发现页资讯、AI 消息面分析、板块热度、转债池、基金自选、预警。
- 多数据源编排与降级、本地库与落盘缓存、数据新鲜度与能力边界提示。
- 主题与界面：浅色 / 深色、玻璃材质三档、字体缩放、大屏适配、无障碍语义。
- 提供 Compose 离屏预览和部分回归探针。
