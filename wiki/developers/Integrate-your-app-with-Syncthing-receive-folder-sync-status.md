# Folder sync completion broadcasts

This page describes the current source. A general subscription by third-party apps is not available in this build.

## Delivery path

1. [RestApi.kt](../../app/src/main/java/com/nutomic/syncthingandroid/service/RestApi.kt) creates an intent in `sendBroadcastFolderSyncComplete` with the extras `deviceId`, `folderId`, `folderLabel`, `folderPath` and `folderState`.
2. `sendBroadcastToApps` explicitly sets the recipient package. The active list contains only `org.decsync.cc`. The [sample receiver](../../scripts/debug/SyncthingReceiverTestApp) is commented out in the sender's list, so installing it alone will not result in delivery.
3. The sender passes the literal action `.ACTION_NOTIFY_FOLDER_SYNC_COMPLETE` and permission `.permission.RECEIVE_SYNC_STATUS`. The [manifest](../../app/src/main/AndroidManifest.xml) declares the permission with an application ID prefix. [SyncthingApp](../../app/src/main/java/com/nutomic/syncthingandroid/SyncthingApp.kt) does not add a prefix before dispatch.

The permission names therefore differ. A manifest using the declared permission alone cannot establish that this notification is delivered. Before relying on the integration, align the sender and receiver contract and verify actual delivery with synthetic folders on a test device. Avoid logging real device IDs or folder paths.

For starting or stopping the service from an automation app, see [service control broadcasts](../tips-and-tricks/Remote-Control-by-Broadcast-Intents.md). They use a different receiver and an opt-in setting.
