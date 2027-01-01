# Noxfold-Sync

<a name="project-top"></a>

<p align="center"><img src=".github/readme-banner.svg" width="100%" alt="Android / Syncthing — Keep your folders in sync"></p>

<p align="center"><strong>English</strong> · <a href="README_zh-CN.md">简体中文</a></p>

<p align="center"><a href="#guide-3">Download</a> &nbsp; · &nbsp; <a href="#guide-1">Showcase</a> &nbsp; · &nbsp; <a href="#guide-4">Known limitations</a></p>

[![License: MPLv2](https://img.shields.io/badge/License-MPLv2-blue.svg)](https://opensource.org/licenses/MPL-2.0)
[![Build App](https://github.com/100pangci/Noxfold-Sync/actions/workflows/build-app.yaml/badge.svg)](https://github.com/100pangci/Noxfold-Sync/actions/workflows/build-app.yaml)
[![Release](https://img.shields.io/github/v/release/100pangci/Noxfold-Sync)](https://github.com/100pangci/Noxfold-Sync/releases/latest)

An Android wrapper for [Syncthing](https://github.com/syncthing/syncthing). The Syncthing core, written in Go, is packaged as `libsyncthingnative.so` and executed as a child process managed by a foreground service, with a native Android UI on top — private, decentralized file syncing across devices, no root required.

<a name="guide-1"></a>

## Showcase

<p align="center">
  <img src="docs/screenshots/noxfold-showcase-status.jpg" alt="Status screen showcase" width="31%" />
  <img src="docs/screenshots/noxfold-showcase-devices.jpg" alt="Devices screen showcase" width="31%" />
  <img src="docs/screenshots/noxfold-showcase-folders.jpg" alt="Folders screen showcase" width="31%" />
</p>

## Changes in this Fork

An intensive rewrite on top of [researchxxl/Syncthing-Fork](https://github.com/researchxxl/syncthing-android):

### Full UI Rewrite
- The legacy Java/View UI has been completely rewritten with **Jetpack Compose + Material 3**, using a single-Activity **Navigation 3** architecture
- Folders, devices and status use bottom navigation on narrow screens and a side rail on wide screens. A dot and text show sync status. Tap + to add a folder or device.
- Settings groups related options under a compact toolbar. Wide screens can show categories and details side by side.
- Save folder and device edits from the top right. Run options on the status page stack vertically on narrow screens or with larger text.
- All legacy View code and resources removed

### New Features

- On Android 17+, allow local network access for LAN discovery and direct transfers. If you skipped the prompt, open Settings → Behavior to reach Android’s permission screen. See [local network access](docs/android-17-local-network.md).
- **SAF bridge**: folders exposed by third-party DocumentsProviders (no real filesystem path, e.g. another app's data root) are bridged into the Syncthing core via an in-app forwarding layer and synced like any other folder
- **Root mode (optional, off by default)**: run the Syncthing core as root to sync any directory — e.g. other apps' data — without any bridging. Toggling the setting asks for su authorization with a confirmation warning; the built-in folder picker gains a root browse mode; app-private files are handed back to the app automatically when root is switched off. See the [root mode guide](wiki/tips-and-tricks/Run-as-root-on-rooted-devices.md)
  - Security note: in root mode the core has root-level filesystem access, so the REST API / Web GUI becomes the only barrier — keep GUI authentication enabled and never expose the GUI port beyond localhost.
- **AMOLED black theme**: follow system / light / dark / AMOLED, switching instantly, with the embedded Web GUI synced to its black theme
- **Full i18n coverage**: all 38 language packs include the smart sync settings (az / be / ckb / gl created from scratch in this fork). Missing keys were filled in with AI assistance; pre-existing human translations were left untouched. zh-CN has additionally been proofread by the maintainer — corrections for any language via PR are welcome.
- Application ID changed to `com.github.ywpc05.syncthingfork` (`ywpc05` is the author's former GitHub username; the current account is `100pangci` — same person, historical naming), so it installs alongside the upstream app

### Smart sync on Android

In **Settings → Run conditions**, leave both schedules off to keep the core running whenever conditions allow. A fixed schedule runs for a configured duration and then waits. **Smart sync** is off by default. Enabling it suspends the fixed schedule and keeps its settings. Switching it off restores your previous policy with a fresh interval.

For a phone backing up to an always-on NAS, allow your home Wi-Fi, select its SSID and turn on smart sync. Local changes are batched for 15 seconds. Joining the allowed network also triggers a check. The core sleeps after 60 idle seconds and a final verification. If no shared peer is available, it normally waits two minutes and retries later. Below 20% battery it waits unless charging. Use the **Sync once** Quick Settings tile for a manual check within your run conditions.

An available NAS can receive new photos even while an offline laptop waits for a retry. Connecting prompts a fresh check. Sleep still requires the full idle period and a final check. If a SAF write fails, grant access to the original tree and let the pending write finish before switching trees or importing a different mapping.

A sleeping core cannot accept incoming requests. The default 30-minute remote check can be delayed by Android. Two sleeping devices need overlapping online time. Some SAF providers and root-only paths rely on periodic or manual checks. See the [setup and troubleshooting guide](wiki/tips-and-tricks/Smart-sync.md) and [power measurement procedure](docs/smart-sync-power.md).

### Service Layer Rewrite
- The service layer is now fully Kotlin + coroutines / Flow (`SyncthingService` / `RestApi` / event polling / run condition monitoring / `ConfigXml` / receivers / quick-settings tiles / TLS trust manager / notification & config helpers) — zero Java left in the app sources. Dagger has been removed in favor of manual DI, and Volley/guava have been replaced by OkHttp/stdlib.
- The remaining Java-era machinery is gone as well: Gson gave way to kotlinx.serialization (all models are `@Serializable` data holders), LocalBroadcastManager to an in-process Flow event bus, and the mixed thread/handler code to structured coroutines. Legacy storage APIs and a few one-shot command bridges are intentionally kept.

### Stability & Fixes
- Migrated the deprecated `CONNECTIVITY_ACTION` receiver to `NetworkCallback`, and split `SyncthingService` responsibilities into dedicated managers (HTTPS cert, config backup)
- Fixed planned-shutdown SIGKILL (exit code 137) being misreported as a crash, root sessions locking the app out of `config.xml` (0600 root ownership), and stale root cores surviving force-stop; narrowed root `find`/kill scope to this app's sync dirs. See the [release notes](https://github.com/100pangci/Noxfold-Sync/releases) for the full changelog.

### Engineering
- Added Robolectric unit tests for core sync paths (event processing, run conditions, config parsing)
- Release builds run R8 with resource shrinking and symbol-stripped native cores: the arm64 APK shrinks from ~31 MB to ~16 MB (universal ~65 MB to ~50 MB)
- CI fully takes over: automated debug / release builds with signing

<a name="guide-3"></a>

## Download

Grab an APK from [Releases](https://github.com/100pangci/Noxfold-Sync/releases/latest), or subscribe via [Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fapp%2F%7B%22id%22%3A%22com.github.ywpc05.syncthingfork%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2F100pangci%2FNoxfold-Sync%22%2C%22author%22%3A%22100pangci%22%2C%22name%22%3A%22Noxfold-Sync%22%2C%22preferredApkIndex%22%3A0%2C%22additionalSettings%22%3A%22%7B%5C%22verifyLatestTag%5C%22%3Atrue%7D%22%2C%22overrideSource%22%3Anull%7D).

> The application ID is `com.github.ywpc05.syncthingfork` (debug builds get a `.debug` suffix). It differs from both the official app and the upstream `com.github.catfriend1.syncthingfork`, so it installs side by side and **cannot** upgrade either of them in place. Keep the old installation until you verify the migration. Import a compatible `config.zip` via Settings → Import & Export. A five-file core backup without `sharedpreferences.dat` will fail validation. See the [migration guide](wiki/migration/Switching-from-the-deprecated-official-version.md) for the step-by-step flow.

The archive contains private keys. Keep a separate, protected copy and choose a new filename when testing an export. Android removes files in the app-specific external directory on uninstall. After importing, check folder markers, removable storage and SAF permissions before reconnecting. An inaccessible folder no longer triggers a reset of the entire imported index.

### Signature verification

Automatic stable publication requires a configured release key. Debug and temporary CI signatures are separate. See [APK verification](wiki/Switch-between-releases_Verify-APK-is-genuine.md). For example, if you downloaded the universal 2.2.0.1 release:

```bash
apksigner verify --print-certs com.github.ywpc05.syncthingfork_release_v2.2.0.1.apk
```

The certificate fingerprint should stay constant across releases. If it ever changes, treat the build as suspect and report it. Obtainium users can additionally enable `verifyLatestTag` (already set in the subscribe link above).

<a name="guide-4"></a>

## Known limitations

- Root mode is verified only on a single Magisk / HyperOS device; **KernelSU / APatch are untested** — test reports welcome (device, su implementation, result).
- On Android 16 / HyperOS, implicit broadcasts to `AppConfigReceiver` are blocked — use [explicit broadcasts](wiki/tips-and-tricks/Remote-Control-by-Broadcast-Intents.md).

## Building

Install Git, JDK 21, Python 3 and Go (CI uses 1.27.4). Set `ANDROID_HOME` to an SDK with `sdkmanager` on `PATH`. Run these commands on Linux:

```bash
git clone --recurse-submodules https://github.com/100pangci/Noxfold-Sync.git
cd Noxfold-Sync
sdkmanager "platforms;android-37" "platform-tools" "ndk;30.0.16248370"
./gradlew :syncthing:buildNative :app:assembleDebug
```

The default debug APK is unsigned and includes ARM64 and x86-64. See [Building and Development](wiki/developers/Building-and-Development.md) for Windows, local signing and release splits.

## Docs / Wiki

The knowledge base (FAQ, battery optimization, vendor-specific background restrictions, troubleshooting, etc.) lives in the [wiki](wiki#readme).

## Tech Stack

| Layer | Technologies |
|---|---|
| UI | Kotlin, Jetpack Compose, Material 3, Navigation 3 |
| Service layer | Kotlin + coroutines / Flow (foreground service, REST API, event polling, run condition monitoring, config XML, receivers, quick-settings tiles, notifications & backups) — zero Java |
| Sync core | Syncthing (Go, git submodule), packaged as `libsyncthingnative.so`, executed as a child process of the foreground service |
| DI / data | Manual DI, kotlinx.serialization, OkHttp, SharedPreferences |
| Optional root | libsu (su detection, root shell, storage ownership hand-back) |
| Build | Gradle (Kotlin DSL) + Version Catalog, JDK 21, AGP 9.x |

- minSdk 26 (Android 8.0) / targetSdk 37 / compileSdk 37

## Acknowledgments

- Upstream fork source: [researchxxl/syncthing-android](https://github.com/researchxxl/syncthing-android)
- Former maintainers: [Catfriend1](https://github.com/Catfriend1), [imsodin](https://github.com/imsodin), [nutomic](https://github.com/nutomic)
- The [Syncthing](https://github.com/syncthing/syncthing) core team

## Privacy Policy

See [privacy-policy.md](privacy-policy.md).

## License

[MPLv2](LICENSE)

---

<p align="center"><a href="https://github.com/100pangci">100pangci</a> &nbsp; · &nbsp; <a href="#project-top">↑ Noxfold-Sync</a></p>
