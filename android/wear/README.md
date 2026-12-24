# LibrePods Relay

Install the phone and watch APKs from the same signed relay release. The previous
80/120 test transmitter has been removed. Keep the original LibrePods app stopped
while its fork manages the earbuds.

1. Wear the AirPods Pro 3 and open the earbuds' Heart Rate screen in LibrePods Relay
   on the phone. The watch should be nearby and on the same automatic clock.
2. Review the Bluetooth name switch, then tap Start relay. This starts AirPods
   monitoring if needed. If Wear OS requires a visible start, open LibrePods Relay
   on your watch, allow Nearby devices and tap Start relay.
3. On Strava's Record screen, connect the Bluetooth heart rate sensor. Compare
   several changing readings to the phone before starting a workout. The watch
   can report subscriptions and Bluetooth sends but cannot identify Strava.
4. Use Fitbit normally for an independent wrist trace. Stop relay on the phone or
   watch when finished. Stop monitoring separately if it was already running.

The optional name switch requests AirPods Pro 3 as the watch's Bluetooth name
during a session. This affects other Bluetooth clients. Strava or Android may
keep the paired watch name. The service requests restoration at shutdown.
If the process is killed, reopen the watch app with Bluetooth on to retry recovery.

Only live samples from the selected LibrePods device are forwarded. The watch
never reads wrist data. BLE heart rate is visible to nearby subscribing clients.
The phone retries the same watch after a transport failure. Sessions stop after
60 seconds without a link, two minutes waiting for the first reading, ten minutes
between readings, or four hours total. During a gap the watch keeps the Bluetooth
session available and resumes on the next fresh sample. No background scanning
is scheduled by the live relay.

Build from android with JDK 21 using
`./gradlew :updates:testDebugUnitTest :wear:assembleDebug :app:assembleFossDebug`.
Use signed releases to update an installed pair.
