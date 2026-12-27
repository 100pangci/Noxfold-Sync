# Choosing and verifying an APK

Use the [GitHub releases for this fork](https://github.com/100pangci/Noxfold-Sync/releases/latest) for everyday use. The upstream F-Droid package and signing fingerprint describe a different installation.

| Channel | Installed application ID | Where to get it |
|---|---|---|
| Release | `com.github.ywpc05.syncthingfork` | [Release attachments](https://github.com/100pangci/Noxfold-Sync/releases) |
| Debug | `com.github.ywpc05.syncthingfork.debug` | Signed artifact from [Build App](https://github.com/100pangci/Noxfold-Sync/actions/workflows/build-app.yaml) |

The [build workflow](../.github/workflows/common-build.yaml) appends an ABI such as `_arm64-v8a` to split release APKs. The universal file has no ABI suffix. For example, to inspect the universal 2.2.0.1 package with Android Build-Tools:

```bash
apksigner verify --print-certs com.github.ywpc05.syncthingfork_release_v2.2.0.1.apk
```

Compare the signer certificate SHA-256 digest with a previously trusted release of this fork. The automatic [stable release workflow](../.github/workflows/release-app.yaml) requires the configured signing key and creates GitHub provenance attestations. You can also inspect the [repository attestations](https://github.com/100pangci/Noxfold-Sync/attestations).

CI debug APKs use a public test key. A matching debug certificate does not identify the author of a build. Separate release build jobs may use temporary keys when signing secrets are unavailable. Keep test installations separate from your daily sync data.

If Android rejects an upgrade, check the package name, version code and certificate before changing anything. Keep your working installation and follow the [migration guide](migration/Switching-from-the-deprecated-official-version.md) before switching packages.
