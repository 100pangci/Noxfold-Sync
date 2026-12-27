## Building

Use Git, JDK 21, Python 3, Go and the Android SDK command-line tools. Set `ANDROID_HOME` to the SDK root and put `sdkmanager` on your path. The [version catalog](../../gradle/libs.versions.toml) pins API 37, NDK 30.0.16248370 and Go 1.27.4. The [native builder](../../syncthing/build-syncthing.py) needs a working Go installation. If the version differs, it attempts to build the pinned toolchain from source.

### Linux / WSL

```bash
git clone --recurse-submodules https://github.com/100pangci/Noxfold-Sync.git
cd Noxfold-Sync
sdkmanager "platforms;android-37" "platform-tools" "ndk;30.0.16248370"
./gradlew :syncthing:buildNative :app:assembleDebug
./gradlew :app:lintDebug :app:testDebugUnitTest
```

### Windows (Command Prompt)

```bat
git clone --recurse-submodules https://github.com/100pangci/Noxfold-Sync.git
cd Noxfold-Sync
call sdkmanager.bat "platforms;android-37" "platform-tools" "ndk;30.0.16248370"
call gradlew.bat :syncthing:buildNative :app:assembleDebug
call gradlew.bat :app:lintDebug :app:testDebugUnitTest
```

For an existing checkout, run `git submodule update --init --recursive` before building. The optional [SDK bootstrap script](../../scripts/install_minimum_android_sdk_prerequisites.py) runs `sdkmanager --update` and accepts SDK licenses automatically. If it cannot find `sdkmanager`, it creates `../syncthing-android-prereq` next to the checkout. In that case set `ANDROID_HOME` in your shell to that directory and add its `cmdline-tools/latest/bin` to your path before installing the packages above.

### Outputs and local signing

- `app/build/outputs/apk/debug/` contains a single APK for `arm64-v8a` and `x86_64`. Its application ID ends in `.debug`. By default the file is `app-debug-unsigned.apk`.
- To sign a local debug build, configure `SYNCTHING_DEBUG_STORE_FILE`, `SYNCTHING_DEBUG_STORE_PASSWORD` and `SYNCTHING_DEBUG_KEY_ALIAS` in your environment or local, untracked `local.properties`. If the key password differs, also set `SYNCTHING_DEBUG_KEY_PASSWORD`. Rebuild and use `app-debug.apk`.
- Run `./gradlew :app:lintRelease :app:assembleRelease` separately for release builds. The [app build script](../../app/build.gradle.kts) enables splits when a requested task contains `Release`. Expect ARMv7, ARM64, x86, x86-64 and universal outputs in `app/build/outputs/apk/release/`. Release artifacts are unsigned without a configured release keystore.
- For a ready-to-install debug APK, use the signed artifact from [Build App](../../.github/workflows/build-app.yaml). See [channel and signature checks](../Switch-between-releases_Verify-APK-is-genuine.md).

## Development Notes

The Syncthing native used for this android application provides a web interface by default. It can be accessed via the Settings menu -> 'Web GUI'. It is quite helpful to access this web interface from your development machine. Read android documentation on how to access the network of your emulator. Or use the following command to connect to the single currently running emulator/AVD.

```bash
adb forward tcp:18384 tcp:8384
```

Start Syncthing app on your emulator and access the web interface from your preferred browser of your development machine via [`127.0.0.1:18384`](https://127.0.0.1:18384)
