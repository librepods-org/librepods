## Root Requirement

- Features requiring the VendorID hook ([the features marked with an asterisk here](https://github.com/kavishdevar/librepods#key-features)) will always require root regardless of your device/OS.
- You can use LibrePods without root on following device configurations:
  - All devices running Android 17+
  - Oppo/OnePlus/Realme devices running Android 16
  - Google Pixel devices running Android 16 March update or later **and the Google Play system update**
- On other devices, LibrePods needs root because of a bug in the Android Bluetooth stack Fluoride/non-compliance of Apple with Bluetooth standards. You must have an Xposed framework installed for the app to work around this and connect to AirPods. [This issue was being tracked here](https://issuetracker.google.com/issues/371713238). **Please do not comment on the issue thread.** The issue has already been resolved and should be available in **Android 17** for all devices.

> [!IMPORTANT]
> This workaround with Xposed is not guaranteed to work on all devices.

## Installation

### Google Play Store

If you are using a supported device/OS combination, you can install LibrePods from the Google Play Store. You can use the VendorID hook features with root even from the Play Store version.

<a href="https://play.google.com/store/apps/details?id=me.kavishdevar.librepods"><img width="170" alt="GetItOnGooglePlay_Badge_Web_color_English" src="https://github.com/user-attachments/assets/2948308f-af92-443f-94d9-ee381c3a6ccc"/></a>

### GitHub Releases

If you need Xposed because of the [root requirement](#root-requirement), you will have to use the apk/zip from the [GitHub releases](https://github.com/kavishdevar/librepods/releases/latest).

### AirPods in Android Bluetooth settings

On the Android rewrite, LibrePods can show battery levels, charging indicators and product images in Android's device details. The optional helper runs as the Android shell. Pair your AirPods normally and open LibrePods first.

* With Shizuku 13 or later running in ADB mode, turn on **Android Bluetooth integration** in the app settings and approve the request.
* With a computer and USB debugging enabled, run the following command and keep that terminal open. Set `pkg` to the installed application ID if you use a different build.

```sh
adb shell '
  pkg=me.kavishdevar.librepods
  apk=$(pm path "$pkg" | head -n 1 | cut -d: -f2)
  test -n "$apk" || exit 1
  CLASSPATH="$apk" exec app_process /system/bin me.kavishdevar.librepods.privileged.PrivilegedService "$pkg"
'
```

Reopen the device details if Android cached the old layout. The layout depends on the phone. Turning the switch off stops updates, but Android may retain previous values. The USB method needs a new start after the app process exits. After a reboot, start Shizuku again or rerun the command.

With the helper running, open the AirPods page and tap **Bluetooth audio details** to check the media and call profiles, codec, sample rate and selected media output. Reopen the dialog for a new reading. A connected profile can be idle while audio goes to the phone.

On supported phones, enable **Listening modes in Android Settings** there, then open the device details in Android's Bluetooth settings. The check mark follows the current mode. Turn the option off before uninstalling to clear the link. LibrePods leaves existing links from other apps alone.

With ear detection on, the helper pauses the current local player and can resume the same session for up to a minute. Starting another player, pausing manually or disconnecting the AirPods cancels that resume. With **Disconnect AirPods when not wearing** enabled, LibrePods can return media output to the phone after 750 ms while keeping both Bluetooth profiles connected. It only switches back if it released the output itself. Calls and other active outputs take precedence.

Tap the AirPods icon on the device list to connect or disconnect a paired set. LibrePods prefers Android's companion association when available. Otherwise the helper can handle that tap. No new pairing is required.

The shared Binder interface builds on [@EroNiiChan’s proposal in #885](https://github.com/librepods-org/librepods/pull/885).

### As a system app (root module)

If you want LibrePods to have privileged Bluetooth permissions to 
- show battery status in the system settings and widgets
- show AirPods icon in the system settings (xposed is also currently required for this)
- switch audio to phone speakers when you are not wearing your AirPods

you can install the root module. This is optional and only provides extra features, but it is not required for the app to work.

> [!IMPORTANT]
> When using the root module, do not install the Play Store version. There might be issues because of the signature mismatch between the Play Store version and the root module.

## Nightly/Development Builds

Want to try the latest features before they're officially released? You can grab nightly builds from the [latest nightly release](https://github.com/kavishdevar/librepods/releases?q=nightly).

> [!WARNING]
> These builds are automatically generated from the latest code and may contain new features and bug fixes that haven't been included in a stable release yet. However, please note that they may also be less stable than official releases, so use them at your own risk.

## Screenshots

|                                                                                 |                                            |                                                                      |
| ------------------------------------------------------------------------------- | ------------------------------------------ | -------------------------------------------------------------------- |
| ![Settings 1](./imgs/settings-1.png)                                            | ![Settings 2](./imgs/settings-2.png)       | ![Head Tracking and Gestures](./imgs/head-tracking-and-gestures.png) |
| ![Long Press Configuration](./imgs/long-press.png)                              | ![Customizations 1](./imgs/customizations-1.png)                                | ![accessibility](./imgs/accessibility.png) |
| ![transparency](./imgs/transparency.png)                                        | ![hearing-aid](./imgs/hearing-aid.png)     | ![hearing-test](./imgs/hearing-test.png)   |
| ![hearing-aid-adjustments](./imgs/hearing-aid-adjustments.png)                  | ![Battery Notification and QS Tile for NC Mode](./imgs/notification-and-qs.png) | ![Widget](./imgs/widget.png)               |


here's a very unprofessional demo video

https://github.com/user-attachments/assets/43911243-0576-4093-8c55-89c1db5ea533

### Troubleshooting steps for common errors
- Ensure the correct scope is set in LSPosed/Vector.
- Ensure there is no root-hiding module preventing the hook from loading on the Bluetooth app.
- Restart your phone after confirming the scope.

### A few notes

- Due to recent AirPods' firmware upgrades, you must enable `Off listening mode` to switch to `Off`. This is because in this mode, loud sounds are not reduced.

- When renaming your AirPods through the app, you'll need to re-pair them with your phone for the name change to take effect. This is a limitation of how Bluetooth device naming works on Android.
