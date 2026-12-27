# Moving to Noxfold-Sync

Noxfold-Sync has its own application ID, `com.github.ywpc05.syncthingfork`. You can keep your old app installed during migration. Make a separate backup of the synced files, especially any under the old app's Android data or media directories. A configuration backup does not copy your synced folders.

## Check your backup first

[ConfigBackupManager](../../app/src/main/java/com/nutomic/syncthingandroid/service/ConfigBackupManager.kt) checks for six non-empty files at the root of the ZIP. The filenames come from [Constants.kt](../../app/src/main/java/com/nutomic/syncthingandroid/service/Constants.kt).

| Files | Purpose |
|---|---|
| `config.xml` | Syncthing configuration |
| `cert.pem`, `key.pem` | Device identity |
| `https-cert.pem`, `https-key.pem` | Web GUI certificate and key |
| `sharedpreferences.dat` | Android wrapper preferences in the expected serialized format |

If the old app exports only the five core files, zipping those files together will fail validation. An empty preferences file will also fail. Keep that installation intact. If you have no compatible export, set up a new device, pair it with your peers and check folder locations before resuming sync.

## Restore a compatible archive

1. Export the configuration from the old app and keep a protected copy outside the app's own storage. Stop the old instance before running another core with the same device identity.
2. Install [Noxfold-Sync](https://github.com/100pangci/Noxfold-Sync/releases/latest) and finish onboarding. Open **Settings → Import & Export**.
3. Put your trusted archive at the configured location. The default is `backups/syncthing/config.zip` relative to primary shared storage. Set the corresponding password if the export is encrypted.
4. Import the backup. The app checks the XML and preferences before replacing live files. If import fails, preserve the original export and investigate the error before continuing.
5. Check the device ID, shared folders, peers, storage permissions and folder markers. Verify a small sync before retiring the old app. Keep only one instance with a given device identity running.
