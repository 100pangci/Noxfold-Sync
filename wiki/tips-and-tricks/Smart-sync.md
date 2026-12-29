# Smart sync and run conditions

## When to use it

An always-on NAS and a phone that makes occasional changes are a good match. Keep the NAS online. On the phone, open **Settings → Run conditions**, turn off mobile data for sync, allow Wi-Fi, choose the home network and enable **Smart sync**. Grant SSID access when prompted. If Android cannot identify an allowed SSID, the Wi-Fi check fails closed. Keep the existing power and folder rules you need.

A batch of 300 pictures taken away from home can be handled in one session after the network settles. Incoming files and new pictures can join that session. The existing foreground monitor stays present while the native core sleeps. Your NAS cannot dial a sleeping core. If both devices sleep, arrange overlapping online windows or trigger **Sync once** when the other side is available.

| Strategy | What runs when conditions allow |
| --- | --- |
| Always on | The core stays available, useful for frequent edits, costly startup scans or low latency. |
| Fixed schedule | The core runs for the configured duration, then waits the configured interval. |
| Smart sync | Local hints, a selected Wi-Fi connection and periodic checks share a session. An idle session is verified before shutdown. |

Enabling smart sync preserves the fixed settings and replaces the old job. Turning it off starts a fresh interval if the fixed schedule is enabled. Existing installations default to the old policy. The original force tiles and opt-in automation still apply. STOP blocks requests, START keeps the core up, FOLLOW returns to automatic decisions. Exit stops automatic monitoring. Open the app again to resume. Editing a folder or granting access can change the next decision.

## Timing

The advanced section has **Restore defaults**. Use the existing SSID selector for the optional connection check. Charging bypasses only the minimum battery check.

| Setting | Default | Range |
| --- | --- | --- |
| Local quiet period | 15 seconds | 1–60 seconds |
| Idle verification | 60 seconds | 15–900 seconds |
| Remote check | 30 minutes | 15–1,440 minutes |
| No available peer | 2 minutes | 1–30 minutes |
| Minimum battery | 20% | 1–100% |

* Local events are merged for up to a minute. Automatic starts wait for seven seconds of stable eligibility. Leaving an allowed network applies the restriction immediately.
* Automatic starts have a 30-second gap and a budget of three in 15 minutes. Repeated starts or high startup cost can extend the idle period to three or five minutes. A longer configured wait is retained.
* The minimum battery uses a three percentage point recovery margin, capped at 100%. Unknown battery readings defer automatic starts. Plugging in without charging does not grant an exemption.
* The remote interval is a target after a verified check. Doze, vendor policies, a rejected foreground start, network restrictions and retry delays can defer it. No exact alarms are used. When Android rejects a background start, open the app to give pending work a legal opportunity.
* A successful check needs current scan, connection, index and remaining-work evidence for the relevant shares. A peer at 100% in the UI can still have a pending deletion. Offline or unconfirmed peers remain pending. The retry steps are about 5, 15, 30 and 60 minutes with jitter. A stalled transfer needs a new observation before it can be stopped. No fixed session limit cuts off advancing work.
* Add **Sync once** to Android Quick Settings or use the action in smart settings. It can skip a cooldown or the normal fixed interval. It cannot override STOP, permission or network restrictions. Repeated requests use the same session. A resident core or a valid fixed window continues after the request.

## Storage and recovery

The Android watcher follows accessible subdirectories with a descriptor and enumeration budget. It ignores Syncthing temporary files and version directories. The core applies ignore rules. A disabled watcher, missed FUSE event, unmounted storage or an app process killed by Android can delay discovery until the next permitted check. The core keeps its normal startup scan.

With SAF, provider changes and writes back to the provider are reconciled locally. The sleeping bridge skips the usual five-minute full passes. The next allowed startup checks for missed notifications, normally within the remote interval. Reauthorize an expired grant. An unverified mirror can defer startup to avoid propagating a false deletion. Preserve the application data and provider contents while resolving an error.

Root-only directories can be invisible to the Android observer. They rely on the authorized core’s startup scan at a periodic or manual wake. A denied root launch keeps work pending. Restore the grant and retry manually. Smart sync does not install a root daemon. Large directories or slow providers can make repeated startup scans more expensive than leaving the core online. Compare both delay and energy using the [measurement procedure](../../docs/smart-sync-power.md).

See the [isolated peer checks](../../docs/smart-sync-peer-check.md) for Android and host fixture commands, measured file counts and the limits of native-only testing. If a folder's own rescan interval is shorter than the idle verification period, repeated scan activity may postpone sleep. Use the always-on strategy if frequent work makes the startup scan costly.

## 中文速查

[本轮验证结果与设备复测清单](../../docs/smart-sync-validation.md) · [双端校验](../../docs/smart-sync-peer-check.md) · [耗电对照](../../docs/smart-sync-power.md)

在设置的“运行条件”页选择网络和供电条件，再打开“智能同步”。默认参数和选择策略见[中文说明](../../README_zh-CN.md#android-智能同步)。快捷设置里的“同步一次”可越过定时窗口和冷却时间。强制停止后需先恢复“遵循运行条件”。应用退出后重新打开才能继续监控。

批量变化最多合并约一分钟。允许条件稳定七秒后才自动启动，离开允许网络时立即重新判断。默认低于 20% 暂缓，回到 23% 恢复。实际充电或已充满可只豁免本项限制。15 分钟内最多自动冷启动三次，频繁启动时空闲保留可延长到三至五分钟。对端离线、未共享或剩余删除未确认时保留待办，失败通常按 5、15、30、60 分钟逐步延后。系统休眠或后台启动限制也会推迟检查。

SAF 休眠时保留轻量提示和必要的本地写回，下一次合法检查会核查漏报。授权失效应重新授权，不能把空树当作全部文件被删。普通监听关闭、FUSE 漏报和仅 Root 可读的路径依靠核心的周期启动扫描或手动检查。Root 被拒后先恢复授权，再点“同步一次”。频繁写入、首扫代价高或要求实时收取时，常驻可能更合适。
