# 智能同步验证记录

2026-12-29 在 Windows amd64 上，从 `main` 的 `8225dd0025e7e36bf5d16fc557d3e046a9f00914` 开始验证。应用版本为 2.2.0.1，最低 API 26，目标 API 37。原生子模块为 Syncthing v2.2.0，提交 `4c7658921531133bfcb7f73679bf4263555d5332`，沿用仓库补丁。

## PR #11 收尾记录

审查和实际起点均为 `8ce5527e`，没有重置分支。应用仍为 2.2.0.1，子模块仍为 `4c765892`。首轮同机修后取 `2e7cfee9`，后续维护和压力测试修订为 `600ce6f0` 与 `7b8bba87`。下文保留上轮记录。下面各项均在 2026-12-29 至 30 重新执行。

| 项目 | 实测结果与范围 |
| --- | --- |
| 旧版失败复现 | 在单独展开的审查版上加回能编译的回归用例，定向 68 项中 13 项失败。包括导入回滚后 A 复活或 B 丢失、固定窗口修改、开机退出判定、条件暂停、首探离线后的复查、混合目标退避、同名写入及扫描状态。仅说明相应夹具能复现，未在真实资料上做试验 |
| 故障注入 | 交叉审查另跑了两组定向回归。第一组 36 项中 4 项失败，包含并发编辑、等长内容变化、REST 总时限和过期本地序号。修正后第二组 70 项中仅新增的 2 项失败，分别是 10 分钟索引推进导致 199 次复查，以及首个脚本执行期间误消费第二个目录的完成动作。后续完整套件均已覆盖 |
| 最终 Debug 单测 | 49 类共 412 项全部通过。相对审查版 349 项净增 63 项。错误、失败、跳过均为 0。包括 2 个虚拟 24 小时序列、Robolectric、MockWebServer、真实事件分发和可控的核心执行回调 |
| 主机采集测试 | 14 项通过，较上次净增 5。Windows 本机双端 5 个阶段与扩展三端 9 个阶段均通过，详见[双端实测](smart-sync-peer-check.md) |
| Debug 和 Release | 使用下方 Windows 命令。强制重编原生核心通过，四种 ABI 均生成。两种 Lint 各 0 错误、85 警告、7 提示。Debug 为两个 64 位 ABI，Release 使用 R8 和资源裁剪，含通用 APK 和四个分包。六份本地产物使用 apksigner 确认为未签名，仅对隔离的 Debug 副本使用临时 v2/v3 签名。既有正式签名文件保持原哈希 |

### 变更和回归定位

| 问题 | 修复位置 | 回归入口 |
| --- | --- | --- |
| 导入、取消、进程中断、回滚失败 | `BackupConfig` 检查实际加载必要字段，`ConfigBackupManager`、`ImportJournal`、`SyncthingService` 在维护边界处理文件及偏好事务 | `ConfigBackupTransactionsTest`、`ConfigBackupXmlTest`、`SmartSafBridgeTest` |
| SAF 写回、旧映射迟到、标记与同名冲突 | `SafBridge` 核对物理目录、授权 URI、文件夹 ID 和实际标记，保留本机恢复信息和已验证上传哈希，无法确定的替换保留副本 | `SafDocumentsProviderTest`、`AtomicFileCopyTest`、`SmartSafBridgeTest` |
| 握手、重复探测、多个共享 | `EventPoller`、`SmartProbe`、`SmartPolicy`、`SmartSync` 将首探、提前复查与绝对截止分开，保留失败共享的有限退避。每轮最多三次提前复查，丢事件可在初次离线后补查一次。真实进度延长活动保护，不补充提前探测预算 | `SmartPolicyTest`、`SmartSessionTest`、`SmartEvidenceTest` |
| 过期完成动作和扫描 | `RestApi` 逐目录重新核实并等待动作交接。索引事件必须匹配当前会话且有晚于变化的扫描边界才消去同名提示。按范围、票号和后续干净状态确认失败修复 | `SmartFoldersTest`、`SmartEvidenceTest`、`SmartSessionTest` |
| 手动与自动暂停 | `ConditionalPauses` 序列化读写和确认，编辑器显示用户意图。导出副本去掉可归因的临时暂停，导入按本机条件执行 | `RunConditionMonitorTest`、`RestApiTest` |
| 退出与重启、窗口重算 | `JobUtils`、`BootReceiver`、`SyncTriggerJobService`、`RunConditionMonitor` 用本次开机、模式代次和原窗口起点校验触发 | `SmartJobsTest`、`SmartSessionTest` |

**保守处理的情况**包括无法确认重启、外部编辑器没有提供中间状态、旧备份来源不明的暂停、变更的目录身份、标记不可见和异常整树为空。系统不给开机计数且单调时钟未回退时，主动打开恢复。无法区分同一有效暂停位的两次外部操作时，需在应用编辑器确认。若删除 Provider 最后一项会导致整棵镜像清空，自动传播可能暂缓，需人工核实。双向同时改写同一路径仍采用既有合并规则。模拟断电式重建不代表硬件断电验证。

### 本轮 Android 设备界限

Android 17 真机使用单独的 Debug 包及测试身份，完成旧版至 `2e7cfee9` 的覆盖安装、普通目录 304 文件双端校验和三对独立冷启动。真实独立 DocumentsProvider 的持久读写、跨进程复查、撤权通过。按用户要求提前交还设备，息屏自然周期尝试约 24 分 30 秒，未到目标时间。没有运行最终 `7b8bba87` 在设备上的完整应用测试、Root、真实双向桥接、混合、断电、跨网络和长测。详见[本轮设备记录](smart-sync-peer-check.md)和[时序对照](smart-sync-power.md)。

下文的 349 项、旧 APK、手机端 300 文件与缩时结果属于前次验证。

## 构建和自动化

使用 Temurin JDK 21、Android SDK 37、NDK 30.0.16248370 和 Go 1.27.4。以下命令适用于依赖已缓存、设置好 SDK 和 Go 且没有配置签名的检出目录。首次准备依赖时去掉 `--offline`。Android 原生库先单独构建，后续 Gradle 调用复用产物。CI 使用的密钥不参与本次验证。

```powershell
$env:IS_COPILOT = "true"
$common = @("--no-daemon", "--max-workers=6", "-Pkotlin.compiler.execution.strategy=in-process", "--offline")
.\gradlew.bat @common :syncthing:buildNative --rerun-tasks
.\gradlew.bat @common :app:testDebugUnitTest :app:lintDebug :app:assembleDebug --continue
.\gradlew.bat @common :app:lintRelease :app:assembleRelease --continue
python scripts/test_measure_smart_sync.py -v
```

| 验证 | 结果 | 证据范围 |
| --- | --- | --- |
| 改前 Debug 单测 | 284 项中 17 项失败 | 独立展开基线。Windows 不能直接执行测试用的 shell 脚本，路径分隔与文件替换行为也有差异 |
| 改后 Debug 单测 | 349 项通过，失败、错误、跳过均为 0 | 49 个测试类。Windows 使用 Git for Windows 的 shell 执行相同夹具，保留原有断言 |
| 原生构建 | 4 种 ABI 通过 | 包含仓库的 notify 补丁检查 |
| Debug | 构建通过，Lint 0 错误、90 警告、7 提示 | 保留 arm64-v8a 和 x86_64，临时副本通过 v2 和 v3 签名校验 |
| Release | 构建通过，Lint 0 错误、90 警告、7 提示 | R8 及资源裁剪开启，通用包和 4 个 ABI 分包。通用包与 ARM64 的本机正式签名副本通过 v2、v3、证书一致性和 16 KB 对齐检查 |
| 新文案 | 默认英文及 38 个翻译目录均含 20 个新增键 | 数值范围格式共用，未做全语言真机排版检查 |
| 主机采集工具 | 9 项通过 | 模拟采样、进程归属、隐私过滤、断点恢复和延迟统计 |
| 模拟调度 | 虚拟 24 小时，启动和释放各 46 次 | 含 3 小时离线，无法推断真实耗电 |
| 真实核心 | Windows 双进程、API 26 ARM64 原生核心和 Android 17 实机 Debug 应用均完成双端哈希校验 | [文件数、哈希和复测方法](smart-sync-peer-check.md) |
| 设备能耗 | Android 17 三组各约 201 秒，USB 供电，放电及长测未测 | [短测和三组 24 小时方案](smart-sync-power.md) |

Debug 和 Release 结果分别在 `app/build/outputs/apk/debug` 和 `app/build/outputs/apk/release`。检查报告位于 `app/build/reports`。临时测试签名只用于独立 Debug 副本。不要用它覆盖任何正式安装。

## 自动化覆盖边界

* `SmartPolicyTest` 使用单调时钟和模拟核心，验证连续写入、预算、同网重复回调、电量滞回、慢传、无进展和退避。`SmartSessionTest` 使用 Robolectric 服务和真实条件监控，替换核心和 REST，覆盖第 59 秒写入、迟到的 API 就绪、无本地变更的周期请求和 Root 偏好与实际身份不一致。
* `SmartJobsTest` 使用系统调度器的 Robolectric 实现，覆盖旧任务失效、冷启动交接、显式退出和模式恢复。`SmartFoldersTest` 模拟文件事件。文件描述符上限为 512，初始枚举预算为 8,192 个条目。每个目录最多保留 16 个相对路径，超出后折叠为该目录。
* `SmartEvidenceTest` 和 `RestApiTest` 检查方向、索引序号、缺字段、未共享、仅余删除或空文件以及定向扫描。请求成功只代表扫描已受理。空闲复核还需要本轮有效的目录与对端结果及同一代次。
* `SmartSafBridgeTest` 使用合成树验证双向处理、撤权和写回重试。`SafDocumentsProviderTest` 在 Robolectric 内注册测试 Provider。真实厂商 Provider 及 su 授权行为仍需设备验证。

## Android 17 真机的备份回归

使用独立 Debug 包、新设备身份、普通测试目录和回环对端。导出前正在同步，维护期间核心正常退出。两次对照使用同名测试 ZIP，保留独立副本比对哈希。

* 修复前，Android 不支持原 XML 校验器设置的部分桌面解析器功能，导出进入错误页，目标 ZIP 保持原哈希。修复版用系统拉式解析器读到文档末尾，拒绝 DTD、XInclude、未解析实体和错误根节点。Robolectric 在 API 29 和 34 分别运行导入校验及路径回归。
* 同一共享存储路径的导出、导入均通过。若相对路径明确指定本包的外部文件目录，先调用系统接口初始化。这个目录也完成了导出和恢复，卸载应用会清除专属目录，长期备份应另存。两处测试存档均通过 CRC 校验，包含两个测试数据库，导入后两对证书和密钥分别与存档匹配。测试未设置 ZIP 密码。
* 导入不再根据包装应用暂时看不到某个目录或标记就清空所有索引。先核对卷、授权和标记。导入后的连接、收发和 SHA-256 结果见[双端联调](smart-sync-peer-check.md)。正式签名 APK 仅做构建和签名检查，未替换日常安装。

## Android 17 后台和快捷设置

复核后退出核心，休眠时向新子目录写入 300 个合成文件，只观察到一次核心启动。添加“同步一次”磁贴没有启动核心，连续点击两次只启动一次。通过只修改测试包上次检查的单调时间模拟距离检查还有 65 秒，未修改系统时间。手机端无新增时也能在后台收取远端的单独写入，最终 307 个文件逐一核对一致。未验证自然 30 分钟、后台服务被系统回收后的真实冷启动或 Doze 延期。见[各阶段的实测等待时间](smart-sync-peer-check.md)。

## 待跑的设备清单

使用独立的测试设备或空白模拟器，分别覆盖 API 26、较新系统及 API 37。API 26 ARM64 软件模拟器仅可使用 ADB，系统服务未完成启动。API 29 x86_64 无法启动。本轮在 Android 17 真机的独立 Debug 包上验证了部分场景。以下完整矩阵仍需在专用设备上复测。

1. 用同一测试签名分别构建基线和新版 Debug 副本。只在空白设备安装基线，设置固定窗口、手动暂停及测试共享，再覆盖升级。核实智能默认关闭。启用智能后核对原窗口停止，关闭后保留原参数并从新间隔开始。旧备份导入后再次核对。
2. 先完成首次索引，再按[隔离对端步骤](smart-sync-peer-check.md)验证应用退后台后的接收、发送与空闲休眠。使用独立测试网络切换允许的 SSID 和禁止的移动网络。拒绝定位权限时不得放宽白名单。断网期间合并写入 300 个文件，恢复后验证只有一个核心实例。
3. 熄屏进入系统自然空闲，记录目标与实际唤醒时间。唤醒后确认保留的任务补齐。通过磁贴反复展开、单击、连击，核对仅点击时发起一次请求。交错使用 STOP、START、FOLLOW 和退出，确认退出后无调度任务、无组播锁或原生进程。测试期间保持所有系统电量统计。
4. 对 SAF 分别模拟授权失效、重复通知、无通知、写入失败及授权恢复，检查实际 Provider、转发目录和对端的哈希。转发树的标记或快照无法核实时会推迟整轮启动，避免让核心把镜像故障索引成删除。
5. 在已授权的隔离 Root 设备，仅使用专为测试创建的普通、Root 专属和 SAF 共享。分别修改、移动和删除测试文件，检查实时提示或周期兜底。撤回授权后确认待办保留、不会反复弹窗，重新授权后手动触发。测试 Root 切换、包装进程被系统回收以及核心残留时，核实单实例、配置可读和应用存储所有权。不要修改 SELinux 或第三方文件权限。
6. 保持内嵌 Web GUI 打开并跨过空闲截止时间，随后退出页面。交错执行备份、恢复、证书替换和数据库维护，核实正常结束后重新判断条件。连续写入或核心自身重扫频率高于空闲确认频率时，观察实际常驻时间。
7. 完成短时采集后再分组长测。结束后停止测试实例，撤销本次临时共享及授权并恢复网络状态。仅清理本轮生成的测试数据。
