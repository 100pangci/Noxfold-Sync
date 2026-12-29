# 智能同步耗电与延迟复测

## 当前证据

以下是待填的设备结果表。时长按每组独立计算。没有可比的设备读数时请保留“未测”，不能用核心存活时间代替能耗。每种目录类型复制一份表格，冷启动与首轮索引单列。

| 组别 | 生效设置 | 设备实测时长 | 核心启动次数 / 存活秒 | 就绪中位毫秒 | 包装层 / 普通核心 / Root 核心 CPU 秒 | 读写字节 | 补扫整目录 / 子路径 | SAF 全量 / 局部 / 哈希 | Job / 唤醒次数 / 锁秒 | 放电 µAh / UID 估算 mAh | 同步延迟中位 / P95 秒 | 失败 / 漏同步 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 改前基线 | 8225dd0，常驻 | 未测 | — | — | — | — | — | — | — | — | — | — |
| A 常驻 | 智能关，定时关 | 未测 | — | — | — | — | — | — | — | — | — | — |
| B 原定时 | 智能关，运行 5 分钟，暂停 60 分钟 | 未测 | — | — | — | — | — | — | — | — | — | — |
| C 智能 | 防抖 15 秒，空闲 60 秒，检查 30 分钟，等待 2 分钟，电量 20% | 未测 | — | — | — | — | — | — | — | — | — | — |

2026-12-29 的采集前检查结果如下。

* `SmartPolicyTest.simulatedDayUsesOneDeadlineAndReleasesEverySession` 用虚拟时钟模拟一天，其中对端离线 3 小时，退避依次为 5、15、30、60、60 分钟。模拟执行器启动、释放各 46 次。这项测试验证调度逻辑，无法推断电量或传输速度。
* `python scripts/test_measure_smart_sync.py -v` 的 9 项主机测试均通过，覆盖采样、隐私过滤、UID 识别、旧系统 PID 回退、模式切换、断点恢复与分位数。主机上生成并校验了 7 类共 1,381 个合成文件，确认能拒绝覆盖已有测试目录，能识别内容损坏与文件缺失。[隔离核心双端结果](smart-sync-peer-check.md)单列。
* Android 8.0 API 26 ARM64 模拟器上，ADB 只读检查确认可读开机时间、虚拟电池、进程表和包 UID，可按 PID 筛选日志。检查时系统尚未完成启动，模拟电池显示接电，未取得可用的应用能耗数据。
* 部分 x86 模拟器上的原定时策略沿用仓库内的缩时分支。确认实际窗口后单独记录，不能与真机的 5/60 分钟结果混在一起。

### 真机短时采集

2026-12-29，Android 17 API 37，Xiaomi ARM64。三组使用同一份 v2.2.0.1 Debug APK、同一套已索引的 304 个合成文件、同一回环转发的 Windows v2.2.0 临时对端。运行条件为 FOLLOW，未设置指定 Wi-Fi，普通私有目录可观察。每组启动临时应用后将界面切到后台，约每分钟读一次指标，共 5 次。每组仅观察无新增文件的 200 秒，组间重启测试包，未重置系统电量统计。

| 组别 | 实测秒 | 采样窗口内启动 / 退出 | 核心存在时间 | 包装层 / 核心的采样 CPU 秒 | 包装层 / 核心的采样写入字节 |
| --- | ---: | --- | --- | --- | --- |
| A 常驻 | 200.86 | 0 / 0，首样前已启动 | 全段约 201 秒 | 16 / 1 | 987136 / 12288 |
| B 运行 5 分钟，暂停 60 分钟 | 200.66 | 0 / 0，处于等待窗口 | 未观察到核心 | 7 / — | 16384 / — |
| C 默认参数 | 200.82 | 1 / 1，成功复核 | 181.349 秒 | 17 / 0 | 1069056 / 0 |

C 就绪耗时 351 毫秒，首次观察到已索引结果在就绪后 283 毫秒。当时尚未握手，约 120 秒复核时已完成。持续空闲 60 秒后重新确认，随后正常退出。未观察到额外的包装层补扫或 Job 执行。C 组读写和 CPU 的差值缺少核心启动及退出部分，0 不能解释为没有消耗。

各组能读到的进程读字节增量为 0。CPU 为系统进程表整数秒，相邻采样只累加同一 PID 的差值。启动或退出时两个采样点之外的开销可能漏计。Android 17 上进程表可能只给出核心短名称，采集器按包 UID 校对。Root 归属仍需匹配完整路径。三组采样都未见测试包双核。手机通过 USB 供电，系统未提供可用的 UID 能耗和部分唤醒锁计数，无法比较放电或推算节电百分比。屏幕、其他进程及系统后台活动未隔离。B 未覆盖下次正式运行，C 未覆盖自然 30 分钟到点。本表用于核对运行和采集行为，长期复测仍按上表独立记录。

每组用 `python scripts/measure-smart-sync.py --group A --layout plain --duration 200s --sample 60s --out build/power-short`，另两组相应替换为 B、C。在切换前确认数据已一致。

## 准备独立的测试环境

1. 使用专用 Android 测试机、专用 Wi-Fi、两个新身份及临时 Syncthing v2.2.0 对端。仅共享新建空目录，停用相机目录和其他共享。不要拿日常 NAS、相册、现有账户或其他应用数据做试验。使用独立 Debug 包或实验机上专用签名的版本，三组必须用同一 APK。记录构建提交、ROM、API、设备型号、屏幕及供电状态、测试网络限制和对端在线时间。记录只使用代号。
2. 配置相同的网络、供电、自动同步、省电和文件夹规则，三组均使用 FOLLOW。启用相同的指定 Wi-Fi 规则，授权定位。C 组打开入网检查和充电豁免。按 `plain`、`saf`、`root`、`mixed` 分组，记录实际观察能力。Root 路径仅用已明确授权的实验机，SAF 仅用专用 Provider 或单独授权的空树。
3. 首次启动单独采集，用 `initial` 数据集测量冷启动与首次索引。确认两端索引已完成、无待同步项、哈希一致后，再开始计时。各组使用新的测试共享及相同初始文件，避免命中上轮缓存或删除记录。
4. 优先通过已配置的无线 ADB 和同一外部功耗计采集。不要在 USB 持续充电时比较放电量。不要重置全局 Batterystats、关闭电池优化、清空 logcat 或开启详细日志。采集器只读取信息，不申请 su，不激活服务，不改变模式或系统状态。Wi-Fi 波动试验可能影响无线 ADB，请记录中断，恢复后使用同一设备续测。

## 运行与恢复

主机需要 Python 3.10+ 和 ADB。以下命令在仓库根目录运行。默认包为 Debug，可用 `--package com.github.ywpc05.syncthingfork` 指定实验机上的 Release。连接多台设备时使用 `--serial` 选择实验机。每次启动前在应用中切到相应模式。脚本在 Debug 可读时核对设置和 FOLLOW，若无法读取请人工记录生效参数。

### 隔离模拟器快速检查

使用没有安装过该 Debug 包的空白 AVD，选择符合其 ABI 的已签名测试副本。不要在用户设备上执行。以下命令会在双向校验和断开后调用 `short-avd-power.py`，对同一 Debug 副本先后采集 C、A、B。需要在启动前确认 `build/power-short` 中没有本次同名文件。

```sh
python scripts/test-smart-android.py --binary build/test-peer.exe --emulator emulator-5582 --apk build/app-debug-test.apk --measure
```

该实验只接受带有本轮夹具标记的模拟器安装。C 使用缩时设置（防抖 3 秒、空闲 15 秒、检查 15 分钟），保留已完成首轮同步的进程。A、B 通过停止临时应用后切换测试偏好重新启动，比较各自至少 60 秒的后台状态。夹具恢复原测试偏好、卸载临时应用并回收主机对端。启动历史和缓存存在差异，数据只用于验证采集与模式切换，模拟器电池读数没有实际功耗意义。

### 独立真机采集

先逐组执行短测，确认启动、进入空闲、重新唤醒和指标权限正常。短测不满足定时到点和远端轮询的覆盖要求时，延长至至少一个实际窗口。

```sh
python scripts/measure-smart-sync.py --group A --layout plain --duration 10m --sample 2m --out build/power-short
python scripts/measure-smart-sync.py --group B --layout plain --duration 10m --sample 2m --out build/power-short
python scripts/measure-smart-sync.py --group C --layout plain --duration 10m --sample 2m --out build/power-short
```

长测默认 24 小时，每 15 分钟采样一次。每组单独运行，中间按上述规则换模式和准备新共享。将 `plain` 替换为相应目录类型。基线另用 `--group baseline` 和改前构建采集。

```sh
python scripts/measure-smart-sync.py --group A --layout plain
python scripts/measure-smart-sync.py --group B --layout plain
python scripts/measure-smart-sync.py --group C --layout plain
python scripts/measure-smart-sync.py --group C --layout plain --resume
python scripts/measure-smart-sync.py --group C --layout plain --report --checks build/power/checks-C.csv
```

* 每次采集后原子替换 `build/power/plain-C.json`。中断后 `--resume` 使用原时长和采样间隔，按设备开机时间计算经过时间。若采样间隔异常、日志轮转或中途断电，检查 `max_gap_s` 和原始计数，缺失数据不能视为零。重启、时钟跳变、设置或版本变化后用新的 `--out` 重测。
* `--report` 离线生成或更新 `*.summary.json`。核对 `completed`、`metadata`、`logs_readable` 与 `power_connected_or_unknown`。脚本不会自动切换模式，若组别与设置不符应废弃本次结果。

## 固定工作量

下例使用 PowerShell。`$Peer` 指向独立主机对端的临时共享，`$Phone` 指向专用测试机上本轮普通空共享。所有变量应预先设置并核实，`$Stage` 和 `$Received` 需为主机上独立的临时目录。SAF 和 Root 切换到对应的授权路径，使用测试 Provider 或已授权的本地测试工具导入、导出相同的合成文件，不给 ADB 扩权。

| 时间 | 阶段 | 操作 |
| --- | --- | --- |
| 计时前 | initial | 对端生成 1,000 个 4 KiB 文件，确认两端首次索引完成 |
| 0–2 小时 | idle | 熄屏，双方不写入，检查稳定空闲 |
| 第 2 小时 | burst | 手机短时间写入 300 个 256 KiB 文件，记录第一笔与最后一笔 |
| 第 4 小时 | continuous | 对端每 60 秒写入 1 个 4 KiB 文件，共 60 次 |
| 第 6 小时 | remote | 仅对端新增 10 个 1 MiB 文件，手机保持无写入 |
| 第 8–12 小时 | offline | 停止临时对端，手机新增 5 个 32 KiB 文件，第 12 小时恢复对端 |
| 第 14 小时 | wifi | 在隔离接入点断开和重连 3 次，间隔 20 秒，手机新增 5 个 32 KiB 文件 |
| 第 16 小时 | slow | 仅对端创建 64 MiB 文件，对端限速 64 KiB/s，全组保持相同速度，完成后恢复限速 |
| 第 18–24 小时 | idle | 保持熄屏和网络，观察补齐、锁释放与额外唤醒 |

```powershell
python scripts/smart-workload.py generate initial $Peer
python scripts/smart-workload.py generate burst $Stage
# Start this timed check on the peer, then push from a second terminal immediately.
python scripts/smart-workload.py verify burst $Peer --wait 7200 --checks build/power/checks-C.csv
adb push "$Stage/burst" "$Phone/"
python scripts/smart-workload.py generate continuous $Peer --gap 60
python scripts/smart-workload.py generate remote $Peer
# After the receive interval, copy the synthetic subfolder to a new empty host directory.
adb pull "$Phone/remote" "$Received/"
python scripts/smart-workload.py verify remote $Received
```

换用表中其他阶段名即可生成和校验对应文件。生成时若同名子目录已存在会拒绝写入。校验器检查每个阶段的精确文件集合、大小和 SHA-256。主机定时校验从启动命令起计时，约 5 秒采样分辨率，含哈希时间。手机端接收应通过独立测试工具或 Provider 的完成事件记录延迟，避免持续 ADB 轮询。事后取回文件只能校验一致性。另测双方改名、删除和中断重连，不改变主工作负载。

`--checks` 接受 CSV 表头 `case,status,seconds`。阶段名见上表，状态为 `ok`、`failed` 或 `missed`。成功记录非负秒数，失败和遗漏留空。中位数和最近秩 P95 只统计成功项，失败和遗漏分开计数。未采集的时延不得填 0。各组用相同采样方法和超时，离线等待和恢复后的时延应另行拆分记录。

结束时在应用中撤销测试共享并退出，停止临时对端，恢复测试网络和限速，撤销临时授权，确认已释放组播锁且无残留任务。仅移除确认属于本轮的测试目录和临时身份。

## 指标边界

* `observed_starts` 是启动尝试次数。结合 `exit`、`ready`、`probe` 和 `outcomes` 检查就绪延迟、首轮文件规模、失败与停止原因。`native_estimated_s`、`multicast_estimated_s` 来自开始、退出和组播锁事件以及初始采样。日志轮转、异常退出和开始前已持锁可能导致缺失。智能模式的 `first_index_samples` 给出每次就绪后首次观察到索引状态的毫秒数和文件数量。等待采样和连接也会计入这个上界，不能当作扫描器精确耗时。若出现双核、虚假完成、锁泄漏或最终数据不一致，功能验收失败。
* `wrapper_sampled`、`native_sampled`、`root_sampled` 分别按进程记录 CPU 秒及可读的块设备 I/O 差值。只匹配本包的可执行文件和 `serve` 参数。Root 进程独立计量，不归并系统 UID 0 的其他工作。短于采样间隔的进程、受限的 `/proc` 和日志缺口会造成少记。完整数据需另用实验机允许的系统跟踪。未获得的字段为 `null` 或缺省。
* `scan_requests` 只计包装层按目录和子路径发出的扫描请求，不能代表 Go 内部全部扫描。SAF 累计计数按采样差值报告，末尾未上报的局部操作可能缺失。`jobs` 为已记录的 Job 交接，不能换算为硬件唤醒次数。唤醒、首扫完整耗时或无法读取的 I/O 需要独立功耗仪或受支持的系统跟踪。
* `charge_drop_uah` 表示整机电荷变化。`uid_mah` 为系统对应用 UID 的估算，不能覆盖 Root 核心。`partial_ms` 与 `partial_count` 来自应用部分唤醒锁统计，可能包含重叠。只比较同条件、同样数据量且全部正确完成的组。若频繁重启、大目录重扫、Provider 高成本或重连使智能模式更耗电，应先复查这些指标，再调整合并和重试并复测。持续写入或要求即时双向到达时可优先使用常驻。
