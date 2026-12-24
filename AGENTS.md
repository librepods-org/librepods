# Working on LibrePods Relay

This guide applies across the repository. The default branch is `main` in `MenachemErps/librepods`. The upstream project is `librepods-org/librepods`. Check the current branch, remote and working tree before editing. Preserve unrelated work.

## Product behavior

- The phone reads AirPods Pro 3 BPM, plays music and runs Strava. The watch relays those readings over BLE while Fitbit independently records the wrist sensor.
- Keep live samples tied to the selected device and active session. Reject malformed, duplicate, out-of-order and stale samples. Never fill gaps with wrist data, remembered BPM or test values.
- Preserve phone Start and Stop, the visible watch fallback when background startup fails, and manual stop on the watch. Only stop AirPods monitoring that the relay started.
- Preserve the existing watch pairing. A cached Pixel Watch label in Strava is expected. Do not recommend unpairing to fix a label. Keep the temporary Bluetooth name optional and restore the prior name without overwriting a subsequent manual rename.
- Do not start a second watch exercise session. Keep Bluetooth advertising and wake locks bounded to active sessions. Current limits are 60 seconds without contact, two minutes for the first reading, ten minutes between readings and four hours total. Only cycle monitoring owned exclusively by the relay.
- Keep credentials, private keys, pairing codes, device identifiers, raw heart-rate traces and workout routes out of commits, screenshots and shared logs.

## Where to work

Paths below are relative to `android/`.

| Area | Entry points |
| --- | --- |
| Phone controls and transport | `app/src/foss/kotlin/.../presentation/screens/apple/LiveRelay.kt`, `HeartRateScreen.kt`, `AppleViewModel.kt`, `LibrePodsService.kt` |
| Play flavor | `app/src/play/kotlin/.../LiveRelay.kt` supplies the stub. Keep its shared call sites compatible. |
| AirPods readings | `core/.../AACPManager.kt` parses the sensor data. `AppleDevice.kt` controls monitoring. |
| Shared protocol | `updates/src/main/java/org/librepods/updates/RelayPacket.java` and its unit tests |
| Watch | `wear/src/main/java/org/librepods/relay/` contains `LiveListener`, `Probe`, `BluetoothName` and `Main`. Despite its historical name, `Probe` is the live GATT server. |
| App updates | `updates/` handles release selection, APK verification, watch transfer and version checks. Read [the updater guide](android/updates/README.md). |

Keep the live request path `/relay/live/v1`, watch status path `/relay/status` and APK data path `/relay/apk` distinct. Update both ends and manifest filters together when changing the protocol. Preserve BLE Heart Rate Service `0x180D`, measurement `0x2A37` and notification descriptor `0x2902`.

## Build and test

Use JDK 21 and the checked-in Gradle wrapper from `android/`. The current phone build uses Android SDK 37, NDK 30.0.14904198 and CMake 3.22.1. Wear and updates compile against SDK 36. Use the application build files and [release workflow](.github/workflows/relay-release.yml) as the source of truth.

```sh
cd android
./gradlew --no-configuration-cache :updates:testDebugUnitTest :wear:testDebugUnitTest :wear:assembleDebug :app:assembleFossDebug
```

On Windows use `.\gradlew.bat` in place of `./gradlew`. For a watch-only iteration, add `--configure-on-demand` and omit `:app:assembleFossDebug`. Run both builds for shared changes. Add tests for packet handling, timeouts or version policy when changing those behaviors. For documentation-only edits, check links, commands and `git diff --check`.

## Device verification

Use a paired test device only when authorized. Verify the target with `adb devices -l` and select it explicitly with `-s`. Avoid uninstalling an existing signed app to work around a signature mismatch.

1. Confirm matching phone and watch versions with **Check watch connection**. This checks the companion link only.
2. Start the relay with fresh AirPods readings. Check the phone and watch status, Strava's changing BPM and independent Fitbit recording with the watch screen off.
3. Stop sharing and check that Strava stops receiving new samples while Fitbit continues. Check name restoration, reconnection, timeouts and the absence of idle advertising. Keep test activities private and discard synthetic recordings.
4. For updater changes, test an older signed pair through download, watch delivery, installation and version confirmation. Include retry, wrong signer and downgrade cases.

Report automated builds, device observations and untested behavior separately. A sent Bluetooth notification does not prove Strava displayed or saved that sample.

## Publishing

- Android or release-workflow changes pushed to the default branch can publish signed releases marked Latest automatically. Confirm the intended scope before pushing. Root README and AGENTS edits alone do not trigger that workflow.
- Keep both APKs on application ID `org.librepods.menachemerps`, with matching certificates and increasing version codes. Signing material belongs in encrypted Actions secrets. Never print or commit it.
- The [Relay releases workflow](.github/workflows/relay-release.yml) publishes `phone.apk`, `watch.apk` and `checksums.json` under `relay-N`. Verify both published checksums, signing certificates, device targets and version codes before recommending an update. Use signed release assets for installs.
- Update the user guide and release notes when controls or installation steps change. Preserve upstream licensing, acknowledgments and trademark notices.
