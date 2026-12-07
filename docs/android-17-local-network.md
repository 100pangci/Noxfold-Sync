# Android 17 local network access

Target SDK 37 requires explicit ACCESS_LOCAL_NETWORK permission for direct LAN communication. This is separate from location permission. See https://developer.android.com/privacy-and-security/local-network-permission.

- Onboarding offers the permission on API 37+ only. Denial does not block onboarding or internet/relay synchronization.
- MainActivity offers it to existing users (including direct recent-task entry). The prompt is not repeated on every launch after dismissal. Settings → Behavior opens Android app permission settings for recovery, including permanent denial. Once a grant is observed, a later revocation can be offered again.
- A grant observed after a denied state in MainActivity requests a core restart so sockets can be reopened. Do not change the Syncthing submodule or force enable local discovery.
- The operating system enforces access; do not assume root-mode child process enforcement is identical to app-UID mode.

## Device acceptance checklist (not yet run)
- Android 16 and below: no new permission UI; existing flows still work.
- Android 17: clean installation, upgrade from target 36, direct launch from recents, accept, deny, dismiss, revoke in settings, grant again, repeated denial.
- Verify loopback REST/Web GUI, LAN discovery, direct TCP/QUIC transfers, internet relay, existing Wi-Fi conditions, background sync and boot.
- Test normal, SAF and optional root modes separately; verify core restarts do not lose config or drafts.
- Check other target 37 behavior changes separately, especially native binary execution, large screen resizing and foreground service behavior.

Reference implementation: researchxxl/syncthing-android's LocalNetworkPermissionPage and onboarding permission handling; adapted to Noxfold's Kotlin/Compose architecture and optional permission flow. Core stays on the stable release.
