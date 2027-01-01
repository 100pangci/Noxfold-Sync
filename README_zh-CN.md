# Noxfold-Sync

<a name="project-top"></a>

<p align="center"><img src=".github/readme-banner.svg" width="100%" alt="Android / Syncthing — Keep your folders in sync"></p>

<p align="center"><a href="README.md">English</a> · <strong>简体中文</strong></p>

<p align="center"><a href="#guide-3">下载</a> &nbsp; · &nbsp; <a href="#guide-1">Showcase</a> &nbsp; · &nbsp; <a href="#guide-4">已知限制</a></p>

[![License: MPLv2](https://img.shields.io/badge/License-MPLv2-blue.svg)](https://opensource.org/licenses/MPL-2.0)
[![Build App](https://github.com/100pangci/Noxfold-Sync/actions/workflows/build-app.yaml/badge.svg)](https://github.com/100pangci/Noxfold-Sync/actions/workflows/build-app.yaml)
[![Release](https://img.shields.io/github/v/release/100pangci/Noxfold-Sync)](https://github.com/100pangci/Noxfold-Sync/releases/latest)

[Syncthing](https://github.com/syncthing/syncthing) 的 Android 封装。Syncthing 核心以 Go 编写，打包为 `libsyncthingnative.so`、由前台服务以子进程方式拉起运行，上层提供原生 Android 界面，无需 ROOT 即可在多台设备间私密、去中心化地同步文件。

<a name="guide-1"></a>

## Showcase

<p align="center">
  <img src="docs/screenshots/noxfold-showcase-status.jpg" alt="Status screen showcase" width="31%" />
  <img src="docs/screenshots/noxfold-showcase-devices.jpg" alt="Devices screen showcase" width="31%" />
  <img src="docs/screenshots/noxfold-showcase-folders.jpg" alt="Folders screen showcase" width="31%" />
</p>

## 本 Fork 的改动

在 [researchxxl/Syncthing-Fork](https://github.com/researchxxl/syncthing-android)的基础上完成的集中重构：

### 界面全面重构
- 旧 Java/View 界面整体重写为 **Jetpack Compose + Material 3**，采用单 Activity + **Navigation 3** 导航
- 文件夹、设备和状态页在窄屏使用底部导航，宽屏使用侧边导航。列表中的圆点和文字表示同步状态，点按加号可新建文件夹或添加设备。
- 设置按用途分组，标题与返回按钮同行。宽屏下可同时查看设置分类和详情。
- 编辑文件夹或设备时，点按右上角的保存图标。屏幕较窄或系统字体较大时，状态页的运行选项会纵向排列。
- 移除全部旧 View 遗留代码与资源

### 新特性

- Android 17 及以上需要授权本地网络访问，才能使用局域网发现和直连。首次跳过后可从「设置 → 行为」前往系统权限页，详见[本地网络说明](docs/android-17-local-network.md)。
- **SAF 桥接**：第三方 DocumentsProvider 提供的虚拟文件夹（无真实文件路径，如其他应用的数据根目录）通过应用内转发桥接入 Syncthing 核心，与普通文件夹一样同步
- **Root 模式（可选，默认关闭）**：以 root 身份运行 Syncthing 核心，可直接同步任意目录（如其他应用的数据），无需任何桥接。开关打开时请求 su 授权并弹窗确认；内置目录选择器提供 Root 浏览模式；关闭 root 时自动把应用私有文件的所有权交还给应用。详见 [root 模式说明](wiki/tips-and-tricks/Run-as-root-on-rooted-devices.md)
  - 安全提醒：root 模式下核心拥有 root 级文件系统访问权限，REST API / Web GUI 成了唯一防线——请保持 GUI 鉴权开启，不要把 GUI 端口暴露到 localhost 之外。
- **AMOLED 纯黑主题**：跟随系统 / 浅色 / 深色 / AMOLED 四档即时切换，同步内嵌 Web GUI 的 black 主题
- **全量本地化补全**：38 种语言均已包含智能同步文案（其中 az / be / ckb / gl 为本 fork 从零新建）。缺失的键由 AI 补全，原有人工翻译未做改动；简体中文已由维护者重新校对——欢迎为任何语言提 PR 指正。
- 包名改为 `com.github.ywpc05.syncthingfork`（`ywpc05` 是作者的旧 GitHub 用户名，现账号为 `100pangci`，系同一人，属历史命名），可与上游版本并存安装

### Android 智能同步

在**设置 → 运行条件**中，关闭两种调度时，核心会在条件允许时常驻。固定定时按设置的时长运行，再等待下一个窗口。**智能同步**默认关闭。开启后暂停原定时并保留参数，关闭后按原策略重新计时。

例如，手机向常在线 NAS 备份照片时，选择只允许家中 Wi-Fi 并开启智能同步。在外拍摄的照片会合并处理，回到允许的网络后主动检查。默认等待本地变化停下 15 秒，完成后持续空闲 60 秒再复核休眠。没有可用对端时通常等待 2 分钟，保留待办并稍后重试。电量低于 20% 时暂缓，充电时可放行。需要立即检查时，添加快捷设置磁贴**同步一次**，仍遵守运行条件。

笔记本离线等待重试时，新照片仍可按原条件发往在线 NAS。握手会提前触发检查，成功休眠仍需完整的空闲期和最后复核。SAF 写回失败时，先重新授权原目录并等待写入完成，再换目录或导入不同的映射。

休眠中的核心不能直接接收对端请求。默认每 30 分钟尝试检查远端，Android 可能推迟执行。两端都休眠时，需要安排重叠的在线时间。部分 SAF 和仅 Root 可读的路径依赖周期或手动检查。详见[使用说明](wiki/tips-and-tricks/Smart-sync.md)和[耗电复测方法](docs/smart-sync-power.md)。

### 服务层重写
- 服务层已全部迁移为 Kotlin + 协程 / Flow（`SyncthingService` / `RestApi` / 事件轮询 / 运行条件监视 / `ConfigXml` / 广播接收器 / 快捷设置磁贴 / TLS 信任管理器 / 通知与配置辅助类）——应用源码零 Java。Dagger 已移除，改为手动 DI；Volley/guava 已替换为 OkHttp/标准库。
- Java 时代的遗留机制也已清理：Gson 换成 kotlinx.serialization（所有模型改为 `@Serializable` 数据类），LocalBroadcastManager 换成进程内 Flow 事件总线，混杂的 Thread/Handler 改为结构化协程。旧存储 API 与少量一次性命令桥是有意保留的。

### 稳定性与修复
- 废弃的 `CONNECTIVITY_ACTION` 广播接收迁移到 `NetworkCallback`，`SyncthingService` 职责拆分到专职管理器（HTTPS 证书、配置备份）
- 修复计划内关停的 SIGKILL（退出码 137）被误报为崩溃、root 会话把 `config.xml` 锁成 0600 属主致应用侧无法读写、强停后 root 残留核心等问题；root 下 `find`/kill 范围收窄到本应用同步目录。完整更新日志见 [release notes](https://github.com/100pangci/Noxfold-Sync/releases)。

### 工程化
- 为核心同步路径（事件处理、运行条件、配置解析）补充 Robolectric 单元测试
- release 构建开启 R8 + 资源压缩，原生产物剥离符号：arm64 APK 从约 31 MB 降到约 16 MB（universal 约 65 MB → 50 MB）
- CI 完整接管：自动构建 debug / release 并签名

<a name="guide-3"></a>

## 下载

前往 [Releases](https://github.com/100pangci/Noxfold-Sync/releases/latest) 下载 APK，或使用 [Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fapp%2F%7B%22id%22%3A%22com.github.ywpc05.syncthingfork%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2F100pangci%2FNoxfold-Sync%22%2C%22author%22%3A%22100pangci%22%2C%22name%22%3A%22Noxfold-Sync%22%2C%22preferredApkIndex%22%3A0%2C%22additionalSettings%22%3A%22%7B%5C%22verifyLatestTag%5C%22%3Atrue%7D%22%2C%22overrideSource%22%3Anull%7D) 订阅更新。

> 应用包名为 `com.github.ywpc05.syncthingfork`（debug 构建带 `.debug` 后缀），与官方版、上游 `com.github.catfriend1.syncthingfork` 均不同，可并存安装，**无法**在它们基础上原地升级。迁移时先保留旧应用，在「设置 → 导入导出」中导入兼容的 `config.zip`。只含五个核心文件、缺少 `sharedpreferences.dat` 的备份无法通过校验。分步流程见[迁移指南](wiki/migration/Switching-from-the-deprecated-official-version.md)。

存档包含设备私钥，请另存受保护的副本，试导出时使用新文件名。卸载应用会清除应用专属的外部文件目录。恢复配置后，先检查文件夹标记、外置卷和 SAF 授权，再恢复联网。单个目录暂时不可见时，导入流程会保留整套索引。

### 签名校验

自动发布正式版时必须配置固定签名。Debug 包和临时签名包的身份不同，详见 [APK 校验说明](wiki/Switch-between-releases_Verify-APK-is-genuine.md)。以 2.2.0.1 通用包为例，执行以下命令。

```bash
apksigner verify --print-certs com.github.ywpc05.syncthingfork_release_v2.2.0.1.apk
```

证书指纹在各版本间应保持不变；若发生变化请视为可疑并上报。Obtainium 用户可额外开启 `verifyLatestTag`（上方订阅链接已默认带上）。

<a name="guide-4"></a>

## 已知限制

- Root 模式仅在单台 Magisk / HyperOS 设备验证过；**KernelSU / APatch 未测试**——欢迎反馈测试结果（机型、su 方案、结果）。
- Android 16 / HyperOS 会拦截发往 `AppConfigReceiver` 的隐式广播，请用[显式广播](wiki/tips-and-tricks/Remote-Control-by-Broadcast-Intents.md)。

## 构建

先准备 Git、JDK 21、Python 3 和 Go（CI 使用 1.27.4）。将 `ANDROID_HOME` 指向 SDK 根目录，确保 `PATH` 中有 `sdkmanager`。Linux 下运行以下命令。

```bash
git clone --recurse-submodules https://github.com/100pangci/Noxfold-Sync.git
cd Noxfold-Sync
sdkmanager "platforms;android-37" "platform-tools" "ndk;30.0.16248370"
./gradlew :syncthing:buildNative :app:assembleDebug
```

默认 Debug 包未签名，包含 ARM64 与 x86-64 两种架构。Windows 构建、本地签名与 Release 分包见[开发指南](wiki/developers/Building-and-Development.md)。

## 文档 / Wiki

知识库（常见问题、电池优化、厂商后台限制、故障排除等）见 [wiki](wiki#readme)。

## 技术栈

| 层 | 技术 |
|---|---|
| UI | Kotlin, Jetpack Compose, Material 3, Navigation 3 |
| 服务层 | Kotlin + 协程 / Flow（前台服务、REST API、事件轮询、运行条件监视、配置 XML、广播接收器、快捷设置磁贴、通知与备份）——零 Java |
| 同步核心 | Syncthing (Go, git submodule)，打包为 `libsyncthingnative.so`，以前台服务的子进程方式运行 |
| DI / 数据 | 手动 DI, kotlinx.serialization, OkHttp, SharedPreferences |
| 可选 Root | libsu（su 检测、root shell、存储所有权交还） |
| 构建 | Gradle (Kotlin DSL) + Version Catalog, JDK 21, AGP 9.x |

- minSdk 26 (Android 8.0) / targetSdk 37 / compileSdk 37

## 致谢

- 上游 Fork 源：[researchxxl/syncthing-android](https://github.com/researchxxl/syncthing-android)
- 历史维护者：[Catfriend1](https://github.com/Catfriend1)、[imsodin](https://github.com/imsodin)、[nutomic](https://github.com/nutomic)
- [Syncthing](https://github.com/syncthing/syncthing) 核心团队

## 隐私政策

见 [privacy-policy.md](privacy-policy.md)。

## 许可证

[MPLv2](LICENSE)

---

<p align="center"><a href="https://github.com/100pangci">100pangci</a> &nbsp; · &nbsp; <a href="#project-top">↑ Noxfold-Sync</a></p>
