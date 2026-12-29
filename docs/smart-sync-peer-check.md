# Smart sync verification with isolated peers and SAF

## Windows or Linux host peers

The [host fixture](../scripts/test-smart-peers.py) needs Python 3.10+ and a host build of the pinned Syncthing submodule. Run it from the repository root. With an existing host executable, only the last command is needed. Use a clean checkout when rebuilding the host executable because the upstream build replaces its own output.

```powershell
Push-Location syncthing/src/github.com/syncthing/syncthing
go run build.go -no-upgrade build syncthing
Pop-Location
python scripts/test-smart-peers.py --binary syncthing/src/github.com/syncthing/syncthing/syncthing.exe
```

On Linux, run the same Go command inside the submodule and omit the executable suffix in the Python command. The fixture generates two new device identities and temporary homes. Both REST and sync listeners bind to loopback. The peers have static addresses, with discovery, NAT traversal, relays, usage reports, crash reports and upgrades disabled. It uses no existing Syncthing credentials or folders. On normal exit, test failure or Ctrl+C, cleanup stops each owned process and removes both temporary trees.

Each stage allows up to 90 seconds. Both local databases must be idle without errors or pending items, bytes or deletions. The peer must be connected, sharing the folder with a valid remote state and no outstanding work. The script compares both actual directory manifests against a third, independently updated expected manifest. The digest covers the sorted JSON map of synthetic relative paths to SHA-256 file hashes. Only the folder marker is excluded.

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

## Android native core and Windows peer

The [Android fixture](../scripts/test-smart-android.py) uses the same isolated host setup. Supply a dedicated empty emulator, the project Debug APK, the host executable and ADB on PATH. Select the emulator explicitly. The native-only test needs a working ADB shell. It extracts the APK's matching ABI binary, stages a temporary home under `/data/local/tmp` with mode 0700 and uses `adb reverse --no-rebind` to reach the loopback listener on the host. The core runs under the emulator shell UID. The fixture stops its own processes, removes its reverse mapping and deletes its temporary test homes.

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

### Final build checks on the handset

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

```powershell
.\gradlew.bat --no-daemon :app:testDebugUnitTest --tests "*Saf*Test" --tests "*ReconcileSchedulerTest" --tests "*DirtyPathTrackerTest" --tests "*AtomicFileCopyTest" --tests "*GenerationGateTest" --tests "*SnapshotStoreTest"
```

- `SafDocumentsProviderTest` registers a temporary read-only DocumentsProvider under Robolectric. The test exercises the production adapter with valid, still-loading and errored cursors. Its test-only resolver forwards legacy queries to the Android 8+ provider overload.
- `SmartSafBridgeTest` exercises private files and the real bridge, scheduler and snapshot commit gate against an injectable synthetic tree. It tests duplicate and missing hints, delayed visibility, write failures, lost grants, interruption by import and recovery. The sleep sequence advances a virtual clock.
- The regular five-minute full fallback remains active when the bridge is awake. During smart sleep, observer hints are batched for five seconds before local verification. A true provider change can then enter the smart debounce window. A provider without a working observer is checked at the next legal session, normally targeting 30 minutes with default settings. Android scheduling, user restrictions and backoff can extend that interval.
- A failed provider remains incomplete. A mixed session can proceed only when the unavailable mirror has an intact marker and matches a verified snapshot by paths, types, sizes and stored hashes or reliable modification times. Missing baselines, unverified edits and missing markers defer startup to protect the other copy. Reauthorize the original provider if its grant was lost.

## Android device follow-up

Use a dedicated test installation and a disposable second peer. Keep user photos, normal NAS shares and unrelated private data out of the test. Complete the initial index before comparing steady-state costs.

1. Create a synthetic tree through a third-party DocumentsProvider and share only this tree. Record the initial content hashes on both sides.
2. Let the core sleep. Modify the provider while the device is offline. Confirm that repeated provider notifications alone cause no core launch. Restore allowed connectivity and verify the peer receives the new bytes.
3. Withhold notifications for another change. Verify it appears at the next permitted periodic check. Add a remote-only file while the core sleeps and verify the provider receives it on the next session.
4. Deny one staged provider write, interrupt the session, then restore the grant to the same test tree. Confirm that previously verified files are intact, the pending content survives, and the retry converges without a false success.
5. Include an ordinary share alongside the SAF mapping. Simulate loading or failed queries without changing the verified mirror. Confirm that the ordinary share can make progress. Repeat with a missing marker or changed mirror and confirm that startup is deferred until verification succeeds.
6. Compare manifests including renames, deletions and empty files. Check the existing service notification and the aggregate `SafBridge` counters. Record provider and Android versions, actual elapsed time and failure mode. Remove the synthetic mapping and revoke only its test grant when done.

这些步骤区分主机双端实测、Robolectric 虚拟时钟和 Android 设备验收。两台主机进程都使用临时身份。表中的耗时包含建库、扫描和重连，不能用于估算手机的定期唤醒延迟或节电幅度。混合目录中，若失效的 SAF 转发树缺少标记、没有可验证的快照，或存在未经核实的修改，会暂缓本次启动，避免把不完整的目录传播给对端。
