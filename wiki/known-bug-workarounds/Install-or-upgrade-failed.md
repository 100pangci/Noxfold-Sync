# Installation or upgrade failed

Before removing an app, record Android's exact installation error. Keep the current installation and a verified backup of its configuration and synced data.

- **Package conflict or `INSTALL_FAILED_DUPLICATE_PERMISSION`**. Identify the package and permission named by Android. The [manifest](../../app/src/main/AndroidManifest.xml) prefixes the sync-status permission with the application ID. Release and Debug use separate IDs. Removing several upstream packages can destroy unrelated configurations.
- **Signature mismatch**. Compare the [APK and certificate](../Switch-between-releases_Verify-APK-is-genuine.md) with your existing channel. A release signed with a temporary CI key may not update a stable installation.
- **Incompatible device**. Check Android 8.0 (API 26) or newer and the ABI. The Debug APK targets ARM64 and x86-64. Releases also cover ARMv7 and x86. Use the universal release if unsure.
- **Migrating from another app**. Noxfold-Sync installs alongside upstream packages. Follow the [migration guide](../migration/Switching-from-the-deprecated-official-version.md) to check whether your export can be restored.
