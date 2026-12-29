# Backup round trip on a disposable Debug install

Follow the [test provider setup](../../docs/smart-sync-peer-check.md) to build and
install this fixture with the same temporary signing key as the separate Debug APK.
Use a dedicated device and fresh synthetic identity. Instrumentation can restart
the target process. Never run it against a working profile.

Before starting the workload, create the private marker `files/pr11-lab` in the
new test install. Configure only `smart-fixture` at the app's private `files/pr11`.
Optionally add `saf-fixture` through this provider and grant persistent read/write
access. Its mirror must be under the Debug app's `files/saf-bridge` directory.
Enable smart sync, leave Root off and use the unencrypted backup destination
`Android/data/com.github.ywpc05.syncthingfork.debug/files/pr11.zip`.
Require a fresh destination. Never remove an existing archive to pass this check.

Finish the initial sync, compare both manifests and let all provider writes settle.
Use the app's **Force stop** control. Wait for the native process to exit cleanly
and its lock file to disappear. Pause any test writers. Keep the Debug app at STOP
throughout the test. With PowerShell and the dedicated device's serial in `$Serial`,
authorize one transaction sequence and invoke it.

```powershell
$DebugPackage = 'com.github.ywpc05.syncthingfork.debug'
adb -s $Serial shell run-as $DebugPackage touch files/allow-pr11-roundtrip
adb -s $Serial shell am instrument -w -e op roundtrip org.noxfold.fixture.saf/.GrantTest
```

Require `fixture=export-install-rollback-prefs-rollback-import-ok` and result
code `-1`. The bound service exports its own archive. The fixture checks SHA-256
for the configuration, both certificate/key pairs and the entire index. It interrupts
one import after three installed files and a second after the preferences commit.
Each rejection must restore the original inodes and preferences, including a
test-only key added after export. A successful third import must replace all six
slots, remove that key, preserve STOP and leave all synthetic file hashes intact.
These exceptions exercise in-process rollback. A process-death test requires
separate cold-start verification.

Success removes only this run's archive. If a phase fails, leave STOP active and
preserve any archive and pending journal in the isolated install for recovery.
Do not publish the archive, log credentials or reuse the device identity. After
success, invoking the operation again without fresh consent must return
`fixture=failed-markers`. Resume automatic operation via **Follow**, check the
same identity and manifests after a legal sync, and retire the disposable installs
and test keys as described in the provider setup.
