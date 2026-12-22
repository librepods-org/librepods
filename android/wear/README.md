# LibrePods HR Test

A standalone five-minute Wear OS diagnostic for BLE Heart Rate Service discovery.
It sends synthetic samples only. It cannot read wrist data, access AirPods or control Fitbit.
No phone installation is needed. The system chooses the Bluetooth device name.

Build from android with JDK 21 and the Android SDK using
`./gradlew --configure-on-demand --no-configuration-cache :wear:testDebugUnitTest :wear:assembleDebug`.
Install wear/build/outputs/apk/debug/wear-debug.apk on the watch via wireless ADB.
For a paired watch use `adb -s WATCH_SERIAL install -r wear-debug.apk`.
Disable wireless debugging after testing.

1. Open LibrePods HR Test on the watch. Tap Start and grant Nearby devices.
2. In Strava on the paired Android phone, open Record and the heart rate sensor picker.
   Look for the watch. A connected watch alone does not prove GATT subscription.
3. Check that the watch's Sent count increases and Strava shows 80 and 120 BPM
   alternating every ten seconds. Nearby BLE clients may subscribe to these simulated values.
4. Repeat with the watch screen asleep and Fitbit active. Avoid saving or uploading
   synthetic readings. Use the sensor preview where available.
5. Tap Stop or wait five minutes. Confirm the data stops. Disconnect the test sensor
   in Strava before a real workout.

The last-test summary stores only a subscription result and the count of
successful Bluetooth notifications on the watch. No app subscribed means no
client enabled notifications, even if the watch itself was paired. A positive
count is a local Bluetooth result. Check the changing pattern in Strava to
establish reception. A second client could also have subscribed.

The service holds a bounded partial wake lock for this screen-off experiment.
No boot receiver, scheduled jobs, or background listener runs between tests.
The probe omits the optional body location field. Real readings and phone control
are deferred until this BLE path has been verified.
