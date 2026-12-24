<p align="center"><img src="imgs/relay.svg" width="270" alt="An earbud connected to a heart by a pulse line"></p>

# LibrePods Relay

Use AirPods Pro 3 heart rate in Strava on an Android phone while Fitbit records wrist heart rate independently on a Pixel Watch 2. Music and GPS stay on the phone. The watch acts as a Bluetooth Low Energy (BLE) heart-rate sensor.

This is an independent fork of [LibrePods](https://github.com/librepods-org/librepods). The relay is experimental.

**[Download the latest signed release](https://github.com/MenachemErps/librepods/releases/latest)** · [First live release](https://github.com/MenachemErps/librepods/releases/tag/relay-1004) · [Build and test](AGENTS.md)

```text
AirPods Pro 3 → LibrePods Relay on phone → Wear OS companion → Strava on phone
                  AirPods readings         BLE transmitter

Pixel Watch 2 wrist sensor → Fitbit
```

## Install the pair

1. Choose the newest **relay** release numbered **1004 or higher**. Download `phone.apk` and `watch.apk` from the same release. Versions 1002 and 1003 broadcast simulated readings.
2. Install `phone.apk` on your Android phone. If you also have upstream LibrePods, stop it before connecting the fork to your AirPods.
3. Install the watch APK using the [phone-only steps](#install-from-an-android-phone) below or [wireless ADB](https://developer.android.com/training/wearables/get-started/debugging) on a computer. For the computer route, run `adb devices -l` and then `adb -s WATCH_SERIAL install -r watch.apk` with the watch's serial from that list. Turn off wireless debugging afterward.
4. Open **LibrePods Relay** on both devices. Allow Nearby devices when prompted. On the phone, open the device list, then **Settings → Phone and watch updates → Check watch connection**. Look for matching versions.

The relay uses Google Play services on both devices. It does not need root or a second phone.

### Install from an Android phone

For a first install or recovery, start with the signed phone release (1008 or newer). The watch has no companion receiver until the app is installed.

1. Open **Settings → Phone and watch updates → First install or recovery** in LibrePods Relay. Tap **Save watch APK** and choose **Downloads**. Wait for the verified filename.
2. Tap **Open or get Wear Installer 2**. This separate [Android installer](https://play.google.com/store/apps/details?id=org.freepoc.wearinstaller2) uses wireless debugging. Use a trusted Wi-Fi network and [pair your phone with the watch](https://freepoc.org/wear-installer-2-help-page/). Pairing the watch with a PC does not pair it with this app.
3. In Wear Installer 2 choose **Custom APK** and pick the saved `LibrePods-watch-N.apk`. Confirm the installation, then turn off wireless debugging.

## Start a workout

1. Wear your AirPods. Open their **Heart Rate** screen in LibrePods Relay on the phone.
2. To keep your watch's usual Bluetooth name, turn off **Temporarily name watch Bluetooth “AirPods Pro 3”**. Tap **Start relay**. The relay starts AirPods monitoring if needed.
3. If the phone asks for confirmation, open **LibrePods Relay** on the watch and tap **Start relay**.
4. In Strava on the phone, open **Record** and select the heart-rate sensor. **The sensor may appear as Google Pixel Watch 2.** Keep the watch paired. Compare several changing BPM readings with the phone's Heart Rate screen.
5. Start Fitbit separately on the watch if you want a second recording. After the workout, tap **Stop relay** on either device. If you started AirPods monitoring separately, stop it separately too.

> [!IMPORTANT]
> Nearby Bluetooth clients can subscribe to your live heart rate while sharing is active. The watch relays AirPods samples only. It never substitutes wrist readings or generates simulated BPM.

## Compare AirPods with Fitbit

1. On the phone, open **Heart Rate → Heart rate history**, or **Settings → Heart rate history** with the earbuds disconnected. AirPods history works without Health Connect. The graph shows saved phone readings, including readings outside a relay session. The database does not distinguish different pairs of AirPods.
2. In Health Connect, allow Fitbit (Google Health) to write heart rate. Sync your watch. In LibrePods, tap **Allow Fitbit comparison** and grant heart-rate read access. The separate write permission is optional.
3. The phone automatically overlays available Fitbit readings when you open the screen and checks again every minute while it is visible. Tap **Refresh** after syncing or **Earlier** to review previous recordings. Five minutes without an AirPods reading starts a new group. Each view covers up to four hours.
4. Drag the time slider or tap **Largest gap** to inspect the biggest BPM difference. Each source contributes its last sample per rounded second. Missing seconds stay blank. The comparison uses only seconds with both values. The phone timestamps AirPods reports on receipt, so sensor delays and different sampling rates can affect agreement.

The comparison reads only records from the Fitbit app through Health Connect. It cannot confirm which device wrote a reading inside Fitbit. Older readings may be unavailable. Fitbit samples stay in memory for this screen and never enter the relay. Use **Turn off comparison** to stop reading or revoke access in Health Connect.

## Inspect AirPods reports on the phone

Open **Heart Rate → Show sensor details**. The counters cover the current AirPods connection, including time before the relay started. Compare them at the start and end of a test, before disconnecting the earbuds. They reset on disconnect.

- **Accepted** counts reports that passed the existing decoder checks. It does not confirm accuracy or delivery to Strava.
- **Same BPM in a row** can rise even when other packet fields change. **Matching packet fingerprints** counts consecutive accepted reports with the same hash, a clue to possible repeats.
- **Byte 2** and **byte 3** are experimental observations. Their meaning may vary by firmware. Neither changes the BPM or filters readings.

## Check the source

The Pixel Watch 2 test confirmed that Strava received the earlier alternating 80/120 signal while Fitbit recorded. Live readings have also been reported in Strava. These observations do not establish sensor accuracy.

For a quick check, leave Fitbit running and stop the relay while watching Strava's sensor preview. Strava should stop receiving new readings after a short delay. Restart the relay and look for changing values that match LibrePods. A Bluetooth subscription alone cannot identify the receiving app.

| What you see | What to try |
| --- | --- |
| Strava shows the watch name | Select it. Android or Strava may retain the paired name even when the watch requests a temporary name. There is no need to unpair or reset the watch. |
| Waiting for AirPods | Check for fresh BPM on the phone, check the fit of your earbuds and check that the phone and watch clocks agree. |
| Waiting for app | Open Strava's heart-rate sensor picker and reconnect the sensor. |
| Watch still on an older version | Resend the watch update, then open **Updates → Install** on the watch. If its installer is unavailable, use wireless ADB with the matching signed APK. |

Update both apps for automatic recovery. If readings pause, the phone requests the AirPods sensor again after six seconds. The watch shows the gap duration and forwards only fresh readings when they return. If you see **Waiting for app** or **Waiting to reconnect**, check the sensor connection in Strava. The relay cannot backfill missing samples.

The relay stops after 60 seconds without phone–watch contact, two minutes waiting for the first reading, ten minutes without another reading, or four hours total. Tap **Stop relay** when you finish. If a forced close interrupts Bluetooth name restoration, reopen the watch app with Bluetooth enabled.

## Updates and development

The phone checks GitHub daily over Wi-Fi by default. In **Settings → Phone and watch updates**, tap **Download and send to watch**. Once the transfer completes, tap **Open installer on watch** and confirm on the watch. If the watch is running a version before 1008, open **LibrePods Relay → Updates → Install** on the watch for this upgrade. Confirm any phone update separately. Use **Check watch connection** to verify both installed versions.

- [Watch setup and behavior](android/wear/README.md)
- [Updates and release signing](android/updates/README.md)
- [Contributor and coding agent guide](AGENTS.md)

## Upstream credits

LibrePods contributors built the underlying AirPods support. See the [original README](https://github.com/MenachemErps/librepods/blob/62216190dcccfea976b1014b362d89d24667c5c1/README.md) for the broader feature list, acknowledgments, supporters and development history. This fork used AI assistance to develop the relay and updater. Some Android UI components come from [Kyant0's demo app](https://github.com/Kyant0/AndroidLiquidGlass/tree/master/catalog) under [Apache 2.0](https://www.apache.org/licenses/LICENSE-2.0).

See the [GPL license](LICENSE) and upstream notices below.

## License

LibrePods - AirPods liberated from Apple’s ecosystem
Copyright (C) 2025 LibrePods contributors

This program is free software: you can redistribute it and/or modify
it under the terms of the GNU General Public License as published by
the Free Software Foundation, either version 3 of the License, or
any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU General Public License for more details.

You should have received a copy of the GNU General Public License
along with this program.  If not, see <https://www.gnu.org/licenses/>.

## Trademark Notice

The GPL does not grant any rights to use the LibrePods name, logo, or branding. The LibrePods name and logo may not be used for software, websites, domains, products, services, or other projects in a manner that suggests affiliation with, endorsement by, or association with the official LibrePods project without prior permission.

If you see any misuse of the LibrePods name or logo, please report it to [me@kavish.xyz](mailto:me@kavish.xyz).

The SF Pro font used in the Android app is the property of Apple Inc.. This will be removed in future versions of the app and replaced with an open alternative soon.

AirPods, AirPods Pro, AirPods Max, and the AirPods logo are trademarks of Apple Inc. The LibrePods project is not affiliated with or endorsed by Apple Inc. in any way.
