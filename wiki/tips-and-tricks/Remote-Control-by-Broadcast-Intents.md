# Control Syncthing from an automation app

Enable **Settings → Behavior → Service Control by Broadcast** on the device you want to control. This switch is off by default. When enabled, other apps on the device can request changes to the service state.

The [receiver](../../app/src/main/java/com/nutomic/syncthingandroid/receiver/AppConfigReceiver.kt) supports three actions. Use an explicit component for devices that restrict implicit broadcasts. These examples target the release build.

```sh
# Follow the configured run conditions again
adb shell am broadcast -n com.github.ywpc05.syncthingfork/com.nutomic.syncthingandroid.receiver.AppConfigReceiver -a com.github.ywpc05.syncthingfork.action.FOLLOW

# Force start
adb shell am broadcast -n com.github.ywpc05.syncthingfork/com.nutomic.syncthingandroid.receiver.AppConfigReceiver -a com.github.ywpc05.syncthingfork.action.START

# Force stop
adb shell am broadcast -n com.github.ywpc05.syncthingfork/com.nutomic.syncthingandroid.receiver.AppConfigReceiver -a com.github.ywpc05.syncthingfork.action.STOP
```

For Debug, replace both occurrences of `com.github.ywpc05.syncthingfork` with `com.github.ywpc05.syncthingfork.debug`. Keep the receiver class unchanged.

In Tasker, use **Send Intent** with **Broadcast Receiver** as the target. Set Package to the application ID, Class to `com.nutomic.syncthingandroid.receiver.AppConfigReceiver`, and Action to the full action string above. Leave data and extras empty. Check the resulting state in the app. Android may restrict foreground service starts from the background even after the receiver gets the command.
