# Selective Android wrapper backports (December 2026)

Noxfold remains an independent Kotlin/Compose implementation. These changes are adapted from researchxxl/syncthing-android, without importing its Java/View stack.

| Origin | Upstream commit | Original author |
| --- | --- | --- |
| [#440](https://github.com/researchxxl/syncthing-android/pull/440) | 0dc36a342f663d0dc1111eef8ea3b62fc48da771 | Elliot Allen |
| [#441](https://github.com/researchxxl/syncthing-android/pull/441) | 48bff9686213b54e87336adf7e4da228c9cf6637 | Elliot Allen |
| [#356](https://github.com/researchxxl/syncthing-android/pull/356) | da8016d105e902426a9daa502c8b06c4b28e05c6 | Dhruv Bhavsar; Jonas |
| [#443](https://github.com/researchxxl/syncthing-android/pull/443) | 6fa89262b68ba6cf186e57244ade4003edf1e14c | Jonas |
| [#403](https://github.com/researchxxl/syncthing-android/pull/403) | 43bffbded606f2a3629dc0b7581a7fd692fb5e5b | Jonas |
| [#448](https://github.com/researchxxl/syncthing-android/pull/448) | 5c156a915439cd50330e60694c99f4820a7c7b7c | ringelbaer |
| [#446](https://github.com/researchxxl/syncthing-android/pull/446) | 10e4fe6d34d21d37ea47e23a83a5dd1ba83bf236 | 凡人一朝成神 (rkdawn) |
| ADB log capture | 149e43a0e1906addacd5e1d11b994938493a43a5 | researchxxl |

## Device acceptance

- Reconnect peers repeatedly with a large unchanged folder; no repeated conflict find after a successful nonzero-sequence scan. Change/remove a conflict to verify refresh.
- Disable local discovery from app settings and Web GUI; check multicast lock release using adb dumpsys wifi. Re-enable, stop, restart, switch network and Root mode.
- Apply matching RSA/EC certificates; reject an encrypted/mismatching key; verify the actual leaf fingerprint. Check a failed native start, reset, deferred apply (including app process death) and rollback.
- Verify external camera URI writes, cancellation and rotation.
- Test raw file access with ordinary, SAF bridge and Root folders; confirm a third-party app retains URI access after file replacement on affected Android builds. The manifest attribute alone is not proof of compatibility.
- Toggle Settings → Behavior → Hide from recent apps. The sync service, launcher, notification, and externally invoked share task must keep their expected behavior.
- Check local file counts and bytes when local/global values differ, and collect adb logs while the app is stopped.

Certificate tests generate synthetic keys and certificates at runtime using the JDK keytool; no private keys are checked in.
