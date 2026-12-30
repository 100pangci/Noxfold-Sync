# Smart sync verification with isolated peers and SAF

## Optional manual test tools

The following manual commands use the archived fixtures. In a fresh, disposable checkout containing the tested commit, restore the tools as untracked files first. Leave any existing local scripts untouched. The app and automated tests do not require these files.

```sh
git restore --source=1e71bf4a32d01ce0f5f7943e2de854a09b207df6 --worktree -- scripts/test-smart-android.py scripts/test-smart-root.py scripts/test-smart-peers.py scripts/saf-fixture
```

## Windows or Linux host peers

The [host fixture](https://github.com/100pangci/Noxfold-Sync/blob/1e71bf4a32d01ce0f5f7943e2de854a09b207df6/scripts/test-smart-peers.py) needs Python 3.10+ and a host build of the pinned Syncthing submodule. Run it from the repository root. With an existing host executable, only the last command is needed. Use a clean checkout when rebuilding the host executable because the upstream build replaces its own output.

```powershell
Push-Location syncthing/src/github.com/syncthing/syncthing
go run build.go -no-upgrade build syncthing
Pop-Location
python scripts/test-smart-peers.py --binary syncthing/src/github.com/syncthing/syncthing/syncthing.exe
```

On Linux, run the same Go command inside the submodule and omit the executable suffix in the Python command. The fixture generates two new device identities and temporary homes. Both REST and sync listeners bind to loopback. The peers have static addresses, with discovery, NAT traversal, relays, usage reports, crash reports and upgrades disabled. It uses no existing Syncthing credentials or folders. On normal exit, test failure or Ctrl+C, cleanup stops each owned process and removes both temporary trees.

The default run allows up to 90 seconds per stage. Both local databases must be idle without errors or pending items, bytes or deletions. The peer must be connected, sharing the folder with a valid remote state and no outstanding work. The script compares both actual directory manifests against a third, independently updated expected manifest. The digest covers the sorted JSON map of synthetic relative paths to SHA-256 file hashes. Only the folder marker is excluded. The fixture also checks that old names and deleted paths no longer exist.

### Observed run on 2026-12-29

The command was `python scripts/test-smart-peers.py --binary build/test-peer.exe` with Syncthing v2.2.0, revision `4c7658921531`, Go 1.27.4 on Windows amd64. Times are cumulative wall-clock seconds from the start of the fixture.

| Stage | Seconds | Files on each peer | Expected and observed manifest SHA-256 |
| --- | ---: | ---: | --- |
| Local startup scan of 300 synthetic files and one empty file | 12.0 | 301 | `56040486cf4443c6e407899aff2501fefd705492428d6bf213818a6b2eed3ac2` |
| Local peer stopped, remote file added, local peer restarted | 16.3 | 302 | `f0c364daabcee99b2706177d77e9fcf9a33806dc348b73cad407e969eadc6d07` |
| Local rename and empty-file deletion | 19.9 | 301 | `18fb6fd1132663217e19fef0c75bd6ae3a1fa0492ebd07761a54463c4a9b7803` |
| Remote rename and deletion | 28.9 | 300 | `a59330f4b092c448a4289ed308b5d5b3383c2bd871af6028c59506d1eeb7d126` |
| Remote peer offline, local addition, reconnect | 37.4 | 301 | `1e7f89e14712f9cc774e0c1748314936a73a336f4bbde461179ee9de7895a360` |

All five stages converged. A repeat run also required a nonzero connection timestamp, a current scan at or after process startup and a matching remote sequence in both status and completion. It reached the same five digests at 14.7, 20.6, 26.3, 29.2 and 34.0 seconds respectively. Both processes stopped and both temporary homes were removed. This checks actual host cores and data transfer. The fixture restarts the local core explicitly. Android scheduling, handset power, SAF and Root require separate tests.

### Regression run against the 8ce5527 fixture

The unmodified five-stage command ran again on Windows amd64 with the same v2.2.0 executable. It reached the five digests above at 4.8, 9.1, 12.0, 15.4 and 19.2 seconds. The final count of 301 includes the offline addition and reflects both deletions. The 304-file Android workload below uses a different starting tree.

The following commands each run the original batch first. Pick one. The second extends the duration of the same controls. All listeners are local. No APK, Android permissions, home NAS, existing profile, cloud service or external relay is involved.

```powershell
python -B scripts/test-smart-peers.py --binary build/test-peer.exe --extended
python -B scripts/test-smart-peers.py --binary build/test-peer.exe --soak
```

The second stage starts three fresh cores. A hub shares a folder with a NAS and a laptop. Both targets are paired only with the hub. Each positive check requires agreement between the expected manifest, the hub and **every participating target**, with current connection, index and remaining-work checks in both directions. During disconnection the offline target is explicitly excluded from positive checks. It must be disconnected with an unconfirmed share and later catch up, including the deletion.

To reproduce a stale laptop index, the fixture disables that test folder's watcher and uses a one-hour rescan interval. The old index can still report complete. The independent expected hash inventory must disagree until a scoped scan runs on the laptop. This models an unpublished edit. Delays in network transport of an already published index require a separate test.

The shorter extended run passed all five original checks and nine additional convergence checks. It exercised 50 close-and-rewrite operations on the same path, a same-size atomic replacement from the NAS, a five-second index delay, a missing laptop, ten negative offline observations, two reconnects, catch-up and an 8 MiB transfer. The NAS upload limit was 128 KiB/s with LAN limiting enabled. The last transfer took 65.0 seconds to verify on both destinations. The three-core stage took 109.7 seconds. All three six-file manifests matched the expected digest `dcf193861baa32a5528d3ba6109c9e078fe6da91f65a7f6780e2e6e53d61f66b`.

The longer run allows up to 300 seconds for a 16 MiB transfer. The fixture checks a nonzero outstanding byte count before the final manifest and rejects a transfer that appears complete while still pending. The five original checks all passed in 19.3 seconds. The following times are cumulative from creation of the three fresh peers in the longer run.

| Three-peer stage | Seconds | Files per participating peer |
| --- | ---: | ---: |
| All peers online, including one empty file | 4.2 | 2 |
| 130 rewrites of the same file, 500 ms apart | 71.5 | 2 |
| Same-size atomic replacement from the NAS | 75.6 | 2 |
| Withhold the laptop index for 65 seconds, reject stale completion, scan one path | 143.8 | 3 |
| NAS online, laptop offline, add one file and delete the empty file | 146.6 | 3 |
| Both targets offline for 130 seconds, 13 negative checks, local edit and first NAS reconnect | 279.8 | 4 |
| Disconnect NAS again, queue another edit, reconnect | 282.4 | 5 |
| Both targets resume, laptop catches up with all edits and deletion | 285.7 | 5 |
| NAS adds a 16 MiB file at 128 KiB/s, taking 129.7 seconds to verify | 415.4 | 6 |

All three six-file manifests matched `06954cf850258d25aea6123e4a8bd828b9e5397b31c2d5731ab8cbad0ffd4ee8`. The two commands used independent temporary homes, keys and ports, with the shorter run overlapping the longer one. Both completed cleanup. Durations include local REST, disk and hash verification. These controls check the pinned cores and the acceptance criteria. Only an Android run can demonstrate when the app chooses to stop or retry.

### Reading the Android session timeline

Start the [read-only sampler](smart-sync-power.md) before launching the isolated app. Use a different output directory for each build and repetition. Leave the sampler running through the actual native exit and the following sample. A report can be regenerated offline with `--report`. A checkpoint collected with an older sampler cannot recover previously discarded log messages.

* In `sessions`, `start_ms` is the offset of the logged start from the first sample's epoch second. `ready_ms` is the elapsed time reported at API readiness. `first_probe_ms`, `first_complete_probe_ms`, `last_probe_ms`, `finish_ms` and `exit_ms` are log timestamp differences from that session's start. Only `exit` records actual process termination.
* `after_ready_ms` contains only explicit milestone offsets from API readiness. It retains the first `firstProbe`, `handshake`, `index`, `available`, `candidate` and the last `final`. Keep missing fields unknown on older builds. A complete observation alone cannot establish the handshake time or prove a final check.
* `first_probe_state` is the first accepted result. `probe_count` per session and `rest_probe_count` for the window count `probe begin` events, including discarded responses. One probe can make several HTTP requests. The accepted counts are `probe_results` and `rest_probe_results`. With the old logging format, `probe_source=results` and `rest_probe_source=results` indicate that only the lower bound from accepted results is available.
* `paired_start_exit_ms` and `paired_start_exit_median_ms` include only starts paired with exits. An unmatched start has a null exit, even if the app reported success or the next PID sample found no core.
* For each comparison, retain individual traces, verify the expected 304-file hashes before and after the idle window and separate any runs with a different first-probe state. Compare at least three matching repetitions per build. Keep consecutive sessions from a continuously running wrapper separate from cold app launches. Use the original timing settings, identical network conditions and an already indexed share. Reject runs with missing boundaries, clock discontinuity, unintended writes or another trigger.

## Android native core and Windows peer

The [Android fixture](https://github.com/100pangci/Noxfold-Sync/blob/1e71bf4a32d01ce0f5f7943e2de854a09b207df6/scripts/test-smart-android.py) uses the same isolated host setup. Supply a dedicated empty emulator, the project Debug APK, the host executable and ADB on PATH. Select the emulator explicitly. The native-only test needs a working ADB shell. It extracts the APK's matching ABI binary, stages a temporary home under `/data/local/tmp` with mode 0700 and uses `adb reverse --no-rebind` to reach the loopback listener on the host. The core runs under the emulator shell UID. The fixture stops its own processes, removes its reverse mapping and deletes its temporary test homes.

```powershell
python scripts/test-smart-android.py --binary build/test-peer.exe --emulator emulator-5582 --apk build/app-debug-test.apk --native-only
```

### Observed native-only run on 2026-12-29

Android 8.0 API 26 ARM64 ran the Syncthing v2.2.0 binary from the temporary signed Debug APK. The Windows amd64 peer used the same core revision and Go 1.27.4. The AVD ran under software emulation with Emulator 33.1.24 and the API 26 default ARM64 system image. Each row reports the elapsed **verification wait** for that stage. These waits include ADB overhead and exclude setup and preparation of test files.

| Stage | Wait in seconds | Files per side | SHA-256 manifests |
| --- | ---: | ---: | --- |
| Upload including an empty file | 15.8 | 3 | Matched |
| Host addition while connected | 7.4 | 4 | Matched |
| Independent renames on both sides | 8.1 | 4 | Matched |
| Independent deletions on both sides | 6.0 | 2 | Matched |
| Host offline, edits on both sides, reconnect | 7.6 | 4 | Matched |
| Android core stopped, host addition, explicit Android core restart | 15.3 | 5 | Matched |

The host confirmed idle status, no local errors or needs, a connected target and a valid share with no remote needs. The actual names, counts and SHA-256 data on both sides matched the expected manifest. An earlier run caught truncation of binary input through Windows ADB. The fixture now sends synthetic content as base64 and verifies the decoded files. The failed run and the successful rerun both cleaned up. A separate two-host REST check confirmed a valid zero sequence on an empty connected share. A disconnected share could report 100% with `remoteState=unknown`. A pending deletion had `needBytes=0` and `needDeletes=1`.

## Android 17 handset and Windows peer

On 2026-12-29, a Xiaomi handset running Android 17 (API 37, ARM64) ran the Debug application alongside the regular installation. The app and isolated Windows amd64 peer both used Syncthing v2.2.0. The phone had a temporary private ordinary folder, one new identity, a folder marker, a one-second core watcher delay, a 15-second Android debounce and a 60-second idle confirmation. The test used ADB reverse to one loopback listener. Discovery, relays and NAT traversal were off. This exercises real storage, process management and protocol traffic. It does not measure home Wi-Fi, mobile data, SAF, or privileged folder access.

| Operation | Files on each side | Verification wait |
| --- | ---: | ---: |
| Upload including an empty file, followed by a backup and restore | 3 | Matched before and after import |
| Add on Windows with the app in the background | 4 | 3.4 s |
| Rename one file on each side | 4 | 3.4 s |
| Delete the empty file on Android and another file on Windows | 2 | 4.5 s |
| Stop the host, write on each side, start the host | 4 | 7.4 s |
| Let the app retire the core, then create 300 small synthetic files under a new directory on Android | 304 | 29.7 s |

The background process remained alive while the native core exited with code zero after two complete observations 60 seconds apart. One native start followed the burst. The final 304-file manifest digest was `3e5a38870a4a5daeb394d4cc3d3febe243dea82eebdc266da9ce965e8dd41b6c`. Each check compared both filesystems against an independent synthetic manifest and checked the host's REST result. These times include verification overhead and describe a single run. During this run, extra subpath scan requests after native index updates were observed. The final build batches requests and removes paths reported by the current core from the outstanding set. A second export/import on that build preserved the 304-file digest.

### Earlier handset checks before the scheduling follow-up

* With smart defaults, the background core was released after an initial offline sample, a connected complete sample and a second complete sample 60 seconds later. See [three short sampling windows](smart-sync-power.md).
* Adding the Debug **Sync once** tile left the core asleep. Two consecutive clicks triggered one native start. One new file on each side converged in 3.6 seconds with all 306 files matching. No supplementary scan request was logged before the next test. Removing the temporary tile restored the previous Quick Settings list.
* For a shortened periodic test, the isolated app was stopped after verification. The fixture seeded the current boot number, no pending changes, no retry, no automatic start history and a last-check time 1,735 seconds before the current elapsed time, keeping the 30-minute interval. The Android clock was unchanged. After launching the app and returning to the home screen, only the wrapper was present. There was one smart Job with about 62 seconds of latency. A Windows-only addition converged after 53.9 seconds of verification wait. The app started the core without local writes or a user request. All 307 files matched (manifest SHA-256 `9f51394d64e23283ec8c3424753f55d603a6ba6642e1c12f9e2389b916079b75`). This exercises a near-due check with a live monitoring service. It does not establish a full natural interval, a cold job handoff or Doze behavior.
* The host fixture, reverse mapping, temporary tile, shared-storage test ZIP, Debug application and its jobs were removed. The regular signed installation and its existing archive were unchanged.

### Reproducing the emulator test

Hardware acceleration was unavailable. API 29 x86_64 failed to boot. API 26 ARM64 provided ADB with `-accel off -qemu -machine type=virt`, but repeated audio HAL crashes and system service failures left `sys.boot_completed` unset and no usable Android network. APK installation stalled. The AVD was shut down after cleanup. The table covers the real Android native binary through ADB forwarding. It provides no evidence for Android app scheduling, Wi-Fi restrictions, SAF, Root or energy savings.

On a fully booted disposable AVD with a working network, set `ANDROID_HOME` to an SDK with build tools and use a signed Debug APK. The following command checks the package identity and refuses an existing Debug install. It creates a new ordinary folder in the disposable app's private files, seeds only synthetic configuration and starts the launcher. It switches to the background after the initial upload. The test uses a 3-second debounce, 15-second idle and 15-minute check target. It also writes a local file from the test shell during sleep and verifies the background wake before the remote-only stage. It waits up to 25 minutes for the optional scheduled check. The app connects to the host loopback via the emulator alias `10.0.2.2`. The fixture removes the temporary install on exit.

```powershell
python scripts/test-smart-android.py --binary build/test-peer.exe --emulator emulator-5582 --apk build/app-debug-test.apk --periodic
```

Use `--measure` to run the [short comparison](smart-sync-power.md) after the app reaches sleep. This shortened setup is for integration checks. Use default settings and a dedicated physical device for the full energy study.

## SAF tests

### Private test DocumentsProvider on an isolated Android device

The [standalone fixture](https://github.com/100pangci/Noxfold-Sync/blob/1e71bf4a32d01ce0f5f7943e2de854a09b207df6/scripts/saf-fixture/AndroidManifest.xml) is a test-only APK built outside the application and its Gradle configuration. It requests no Android permissions. The provider requires the system's `MANAGE_DOCUMENTS` permission or a URI grant. It serves only its private `files/tree` directory. The instrumentation targets exactly `com.github.ywpc05.syncthingfork.debug`. It can acquire or release access only to `content://org.noxfold.fixture.saf.documents/tree/root`. Granting access does not edit the app's config or register a bridge.

Use a disposable device with an isolated, temporary-key-signed Debug install. Ensure the fixture package is absent before proceeding. Do not reuse or replace an installed package, daily sync profile or production key. Set `ANDROID_HOME` and `JAVA_HOME`. The [builder](https://github.com/100pangci/Noxfold-Sync/blob/1e71bf4a32d01ce0f5f7943e2de854a09b207df6/scripts/saf-fixture/build.py) defaults to Android platform `android-37.0` and SDK build tools `37.0.0` and supports explicit `--platform` and `--build-tools`. Set PowerShell variables `$Serial` to the dedicated ADB target and `$TestKey` to the same disposable keystore used for the test app. The signing command prompts for secrets.

```powershell
python -B scripts/saf-fixture/build.py
& "$env:ANDROID_HOME/build-tools/37.0.0/apksigner.bat" sign --ks $TestKey --out build/saf-fixture-test.apk build/saf-fixture-unsigned.apk
adb -s $Serial install -t build/saf-fixture-test.apk
$Fixture = "org.noxfold.fixture.saf"
adb -s $Serial shell run-as $Fixture mkdir -p files
adb -s $Serial shell run-as $Fixture touch files/allow-grant
adb -s $Serial shell am instrument -w -e op grant "$Fixture/.GrantTest"
adb -s $Serial shell am instrument -w -e op check "$Fixture/.GrantTest"
```

Run instrumentation **before** starting the workload or after a clean exit. Android can restart the Debug process each time. The one-use marker enables a grant to the same-signed Debug application. The test checks the persisted read/write flags, creates a temporary subdirectory, writes and renames a file, verifies its bytes and listing, and deletes both test entries. Require `fixture=persisted-rw-crud-ok` and result code `-1` on both runs. A second run checks persistence without a new grant. An error reports the phase and exception class. For manual authorization, select **Noxfold synthetic test tree** in Android's folder picker.

Create a new test share in the Debug app through its SAF picker, select this root and pair only with an isolated host. Use separate temporary directories for ordinary shares. Wait for initial indexing and verify the empty baseline. The following commands add one synthetic file directly in the provider's own sandbox. Deliberately omit the last two commands for a missing-notification case. To issue duplicate hints, repeat both of the last two commands.

```powershell
adb -s $Serial shell "run-as org.noxfold.fixture.saf sh -c 'set -C; echo synthetic > files/tree/from-provider.txt'"
adb -s $Serial shell run-as $Fixture touch files/allow-notify
adb -s $Serial shell am broadcast -a notify -n "$Fixture/.Signal"
```

Compare the new file's SHA-256 on the provider, forwarded tree and peer. Create a second synthetic file on the peer, let the app receive it, and check the three copies again. Use `adb -s $Serial shell run-as $Fixture touch files/deny-write` to reject provider mutations or substitute `files/loading`, `files/error` or `files/silent` for an incomplete listing, query failure or suppressed automatic notifications. Place only one flag at a time. Remove that exact flag with `adb -s $Serial shell run-as $Fixture rm files/deny-write` or the corresponding name, then run a legal check. Confirm that the pending write survives and that neither transient listing propagates a deletion. To revoke the fixture grant during a run, create `files/allow-revoke` and broadcast `-a revoke` to the same receiver. Reauthorize the same tree via the picker or repeat the grant after exiting the Debug app.

After verifying final hashes, remove the temporary share in the Debug app and exit it. To explicitly verify release before removing this run's test APK, execute the following commands. Keep APKs, signing material, file manifests and device logs out of Git.

```powershell
adb -s $Serial shell run-as $Fixture touch files/allow-revoke
adb -s $Serial shell am instrument -w -e op revoke "$Fixture/.GrantTest"
# Expect fixture=released and result code -1.
adb -s $Serial uninstall $Fixture
```

### JVM and Robolectric controls

```powershell
.\gradlew.bat --no-daemon :app:testDebugUnitTest --tests "*Saf*Test" --tests "*ConfigBackup*Test" --tests "*ReconcileSchedulerTest" --tests "*DirtyPathTrackerTest" --tests "*AtomicFileCopyTest" --tests "*GenerationGateTest" --tests "*SnapshotStoreTest"
```

- `SafDocumentsProviderTest` registers a temporary writable DocumentsProvider under Robolectric. The production adapter handles valid, loading and errored cursors. A second case denies file mutations, revokes access, recreates the bridge, then grants the original tree and verifies deletion and replacement by SHA-256. Its test-only resolver forwards legacy queries to the Android 8+ provider overload.
- `SmartSafBridgeTest` exercises private files and the real bridge, scheduler and snapshot commit gate against an injectable synthetic tree. It tests duplicate and missing hints, delayed visibility, write failures, lost grants, interruption by import and recovery. The sleep sequence advances a virtual clock.
- The regular five-minute full fallback remains active when the bridge is awake. During smart sleep, observer hints are batched for five seconds before local verification. A true provider change can then enter the smart debounce window. A provider without a working observer is checked at the next legal session, normally targeting 30 minutes with default settings. Android scheduling, user restrictions and backoff can extend that interval.
- A failed provider remains incomplete. A mixed session can proceed only when the unavailable mirror has an intact marker and matches a verified snapshot by paths, types, sizes and stored hashes or reliable modification times. Missing baselines, unverified edits and missing markers defer startup to protect the other copy. Reauthorize the original provider if its grant was lost.

### Regression for an interrupted import

Start with file A verified on both sides of a bridge. Simulate the native core deleting A and writing B in the forwarded directory, with the provider denying both operations. In `8ce5527`, the failed preference commit test restored A alongside B. After pausing and losing the grant, the reauthorization test lost B. The two original failing methods are `SmartSafBridgeTest.rejectedImportCommitPreservesUnfinishedDeletionAndWrite` and `SmartSafBridgeTest.unsuccessfulWriteAndDeletionSurviveRecreationAndGrantLoss`.

The expanded tests use real temporary ZIPs, keys represented by synthetic bytes and a synthetic database file. They inject cancellation after pause, interruption after file replacement, preference rejection and rollback interruption. Restoring the original tree must leave only B with matching hashes and no rescan triggered by the local writeback. A successful import with the same folder keeps that installation's verified snapshot. Remapping unconfirmed edits to another tree is rejected before replacement. The destination's forced stop survives. `ConfigBackupTransactionsTest` separately interrupts the journal at three checkpoints without running normal cleanup. These tests simulate process loss. They cannot establish durability under a physical power cut or validate a vendor provider.

导入前先核对配置能否供包装应用读取。只要原树还有未写回的内容，就应重新授予原目录权限，等写回完成后再改绑。备份只携带映射，当前设备的快照、恢复记录和本机强停状态不会迁移到其他设备。导入中断时，应用会在恢复服务和桥接前尝试回滚。如果回滚仍无法完成，会保留原文件并暂停启动。不要在此时清空应用数据或手动删除转发目录。

## Repeatable batch and native checks

For the disposable emulator described above, add `--defaults --burst --periodic` to send a batch of 300 files after the first sleep, overwrite one with the same byte count, and use the real 30-minute target. The host monitors its own connection while waiting. Do not combine this with `--native-only`. If a later Android build needs the app's own background-start permission or if the emulator cannot boot, report that stage separately.

```powershell
python -B scripts/test-smart-android.py --binary build/test-peer.exe --emulator emulator-5582 --apk build/app-debug-test.apk --defaults --burst --periodic
```

For a dedicated ARM64 lab device, run the next command **only when ADB shell already has a verified permanent Root grant**. Supply its current transport number. The script does not check or grant authorization. It uses one authorized session to supervise a separate instance of the pinned Android native binary. It verifies the executable, UID, parent, process exit and enforcing SELinux state. The protected directory is inaccessible to the ordinary shell. The second directory belongs to the test shell. Both folders use temporary identities and loopback addresses. Neither the application nor a provider is involved. Keep ADB connected until the script verifies cleanup. Stop on any unexpected permission request.

```powershell
python -B scripts/test-smart-root.py --transport <transport-id> --isolated-preauthorized-shell
```

## PR #11 device follow-up on Android 17

The separate Debug profile used a disposable v2/v3 test signature. The `8ce5527` and `2e7cfee9` builds each completed three cold sessions with 304 indexed files. Every accepted sample matched the independent SHA-256 inventory on both sides. The last baseline installation was upgraded in place. The test app had a private ordinary folder and a separate v2.2.0 Windows peer over an exclusive ADB reverse mapping. See [timings and exclusions](smart-sync-power.md).

On the same phone a separately installed, same-signed test DocumentsProvider returned `persisted-rw-crud-ok` for both grant and check in separate instrumentation invocations. The independent tree supported creation, writing, reading, renaming, listing and deleting. Revoke returned `released`. These results validate a real persisted Android URI grant and document operations only. The extended end-to-end mirror, [backup rollback instrumentation](https://github.com/100pangci/Noxfold-Sync/blob/1e71bf4a32d01ce0f5f7943e2de854a09b207df6/scripts/saf-fixture/README.md), mixed and authorized native Root runs were not started before the device was returned. ADB shell had an existing grant. The temporary app had none and was never granted Root. No settings or content in the regular installation were used.

用户要求提前拔线后，停止自然周期等待并回收测试进程、两个测试包、持久授权、Job 和端口映射。未在本轮手机上重复旧版 300 文件、双向改名删除、离线重连、混合写回和回滚场景。历史设备记录、主机双端与 JVM 模拟故障分别列出。

## Android device follow-up

Use a dedicated test installation and a disposable second peer. Keep user photos, normal NAS shares and unrelated private data out of the test. Complete the initial index before comparing steady-state costs.

1. Create a synthetic tree through a third-party DocumentsProvider and share only this tree. Record the initial content hashes on both sides.
2. Let the core sleep. Modify the provider while the device is offline. Confirm that repeated provider notifications alone cause no core launch. Restore allowed connectivity and verify the peer receives the new bytes.
3. Withhold notifications for another change. Verify it appears at the next permitted periodic check. Add a remote-only file while the core sleeps and verify the provider receives it on the next session.
4. Deny one staged provider write, interrupt the session, then restore the grant to the same test tree. Confirm that previously verified files are intact, the pending content survives, and the retry converges without a false success.
5. Include an ordinary share alongside the SAF mapping. Simulate loading or failed queries without changing the verified mirror. Confirm that the ordinary share can make progress. Repeat with a missing marker or changed mirror and confirm that startup is deferred until verification succeeds.
6. Compare manifests including renames, deletions and empty files. Check the existing service notification and the aggregate `SafBridge` counters. Record provider and Android versions, actual elapsed time and failure mode. Remove the synthetic mapping and revoke only its test grant when done.

这些步骤区分主机双端实测、Robolectric 虚拟时钟和 Android 设备验收。两台主机进程都使用临时身份。表中的耗时包含建库、扫描和重连，不能用于估算手机的定期唤醒延迟或节电幅度。混合目录中，若失效的 SAF 转发树缺少标记、没有可验证的快照，或存在未经核实的修改，会暂缓本次启动，避免把不完整的目录传播给对端。

## Android 17 follow-up on 8614fc8f

On a locked ARM64 phone with an isolated Debug profile and a disposable Windows v2.2.0 peer over USB reverse, upload, download, two-way rename, deletion and reconnect passed. After the Debug core exited, 300 additional files converged in 18.3 s and a same-size overwrite in 3.5 s. Both comparisons checked all 304 paths and SHA-256 hashes. The first harness timed out counting another UID's running core. The batch was triggered separately after verifying Debug exit. Filter by the test UID on shared hardware.

An independent run used default smart settings. After initial sleep, only the peer changed. The next connection arrived after 1799.2 s, four hashes matched 2.2 s later and the test core slept again after 110.3 s. No forced Job or timestamp edits. This covers a live monitor on USB, with no energy measurement or cold-process claim.

The isolated backup fixture rejected the private directory at its absolute canonical path check. Anchoring to the canonical app files directory passed twice, including both rollback injections and normal reimport. Reuse without fresh consent was rejected. This run used ordinary storage and seeded STOP in the offline test profile. Real SAF bridge recovery, Root and mixed operation remain open.
