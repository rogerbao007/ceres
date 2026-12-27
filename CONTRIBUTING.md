# 协作规范（CONTRIBUTING）

> 本文件是工程纪律的**完整陈述**。发布集里没有静态门脚本（`tools/` 除 `tools/smoke/` 与 `tools/env.sh` 外不随仓），所以下面每条都标了**怎么核对**：标「探针」的可以重跑命令，标「评审」的由评审者人工核对。
> 规则目的只有一个：**结论必须能被别人用一条命令重新验证**。

## 0. 三条永远先看

| # | 规则 | 怎么核对 |
|---|---|---|
| R0.1 | 数据只由 `data/` 管（源层 / 编排层 / 缓存层），`ui/` 只渲染，`app/` 只做平台胶水 | 评审：PR 里出现「UI 直连数据源」「在 Composable 里算阈值」即退回 |
| R0.2 | 行为规则不许绕缓存与闸门：不 `runCatching` 吞掉落盘失败、不自己另算陈旧阈值 | 评审 + 探针（改动触及缓存/新鲜度时必须给探针） |
| R0.3 | 改完必须编译过，并跑过相关探针 | `./gradlew :app:assembleDebug` + `./gradlew :preview:probe -PprobeMain=com.ceres.preview.LocaleFormatProbeKt` |

## 1. 文件所有权（单写者）

- **一个文件同一时间只有一个写者**。改别人负责的文件前先在协作频道问，得到明确同意再动。
- `App.kt`（路由 / 壳 / 接线）由维护者集中改：接线需求请用「我要在 App.kt 第 N 处加什么」的方式提出，不要自己动。
- `version.properties` 是版本号唯一来源（`versionCode` / `versionName` 同源），只由维护者在发版时改；不要在 Kotlin 里再写死一份版本号。

## 2. 构建纪律

- 编译唯一入口是 `./gradlew`（它读 `tools/env.sh` 解析 JDK 17 / Gradle 8.9 / Android SDK）。**不要**在仓库里另起第二套 Gradle 入口，也不要同时开两个构建。
- `gradle.properties` 已按小内存机器调好（Gradle 堆 1536m / Kotlin 守护进程 2560m / `workers.max=2` / 空闲 10 分钟自退）。**不要**用 `-Dorg.gradle.jvmargs` 或环境变量再往上调堆；机器紧张时先 `free -g`，`MemAvailable < 4G` 就别开新编译。
- 一次只跑一个探针（一个探针一个 JVM）。随仓发布只有 8 支 `.kt`（`ProbeUtil`、`LocaleFormatProbe`、`AlertRetargetProbe`、`KeyEncryptionProbe`、`NewsLayoutProbe`、`EdgeFadePaintProbe`、`AnalysisQueueProbe`、`AnalysisFixtures`），其中 `ProbeUtil` 与 `AnalysisFixtures` 是无 `main` 的公共 helper。
- 首次构建必须联网（AGP / Kotlin / Compose 依赖要下载）；`--offline` 只在依赖已缓存后使用。

## Android 依赖锁

`./gradlew :app:checkLockedGraphs` 严格检查 debug 与 release 的编译、运行依赖。主动升级时执行 `./gradlew :app:checkLockedGraphs --write-locks`，审查 `app/gradle.lockfile` 差异后随依赖声明一起提交。跨平台桌面预览及构建插件不在锁定范围内。

## 3. 签名与密钥（仓库内零密钥）

- 仓库**不含任何签名文件**：debug 变体用 **AGP 默认的用户调试签名**（`~/.android/debug.keystore`，首次构建由 AGP 在本机自动生成，不属于仓库内容）。
- 这个签名只够自己装机验证，**不能当作发布版**；发布签名在仓库外准备，任何人不得把 `.jks` / `.keystore` / `keystore.properties` / API Key 提交进仓。
- 疑似密钥泄露请遵循 [SECURITY.md](SECURITY.md)，切勿在公开讨论中粘贴凭据。

## 4. 证据格式（PR / 交接 / 报告都按这个写）

任何"改好了"的说法必须带三件套，缺一件视为没做：

1. **位置**：`文件:行号`（不是文件名）。
2. **判据**：探针名 + 它自己的结论行（如 `LocaleFormatProbe` 打印 `· LOCALE_FORMAT=pass=N fail=0 … — 通过`），或出图路径 + 看图结论。
3. **可复现命令**：一条能重跑出同样结论的命令。

禁止的写法：「应该好了」「看起来没问题」「已优化」——这三句在本仓都算未验证。

## 5. 交叉审计（审别人，不审自己）

- 任一轮改动完成后，**由另一位评审者（人或 AI 助手）复核**，复核者不看你的解释只看证据。
- 复核至少回答三问：① 这个改动真的改了行为吗（有没有死代码 / 未接线）？② 判据会不会恒真？③ 有没有同型缺陷留在别处（按"模式"全库扫）。
- 发现"声称改了其实没改"必须当场报 —— 这是本项目历史上真实发生过的事故类型，而探针能抓到它。

## 6. 提交前自检（4 条）

| # | 检查 | 命令 |
|---|---|---|
| 1 | 编译过 | `./gradlew :app:assembleDebug` |
| 2 | 相关探针能跑 | `./gradlew :preview:probe -PprobeMain=com.ceres.preview.LocaleFormatProbeKt` |
| 3 | 版本号没在代码里写死 | `grep -rn "versionName" --include=*.kt` 只应出现在读取 `version.properties` 的生成逻辑里 |
| 4 | 没把产物 / 垃圾 / 密钥带进树 | `git status --short`（`.apk`、`build/`、`*.jks` 一律不该出现） |

## 7. 顺序（别跳步）

先写清规则（变更说明 / 需求）→ 再落代码 → 再写探针 → 最后交付。

理由：本项目的 bug 里"文案说一套、行为做另一套"占很大比例，先说清再做，成本比事后审计低一个数量级。

## 8. 分支 / 提交 / 评审 / 安全

| 主题 | 位置 |
|---|---|
| 提交信息：一句话说清改动与影响面，正文带上"证据三件套" | PR 描述 |
| 评审必填项 | [.github/PULL_REQUEST_TEMPLATE.md](.github/PULL_REQUEST_TEMPLATE.md) |
| 缺陷报告（要能复现、有证据、口径清楚） | [.github/ISSUE_TEMPLATE/bug.yml](.github/ISSUE_TEMPLATE/bug.yml) |
| 安全漏洞**不要开公开 issue** | [SECURITY.md](SECURITY.md) |

- 分支从主干拉、保持小而可回滚；回滚方式写在 PR 里（`git revert <sha>` 能否干净回退）。
- CI 只跑托管 runner 与固定到 commit SHA 的 action，不使用任何 secrets。

## 9. 入站许可

- 向本仓提交贡献即视为同意**按 [AGPL-3.0](LICENSE) 授权并入本仓**（inbound = outbound），无需另签贡献者协议；你保留自己作品的著作权。
- 不要提交你无权授权的第三方素材（图片、字体、数据表、逆向得到的二进制等）；引用第三方资源时在 PR 里写明来源与许可，并确保与本仓 AGPL-3.0 兼容。
