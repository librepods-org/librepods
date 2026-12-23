# Relay updates

The FOSS phone app and Wear app use the same application ID and must have the
same signing certificate. Install the signed pair once, each on its own device.
The old test probe and upstream LibrePods have different IDs. Stop upstream
LibrePods before using this fork to avoid two AirPods connections.

Open App settings → Phone and watch updates on the phone. Daily Wi-Fi checks
and automatic downloads default to on. Manual downloads use the current network.
The public GitHub API lists the most recent 30 releases. Only relay-N tags
are considered. Each release contains phone.apk, watch.apk and checksums.json.
Both APKs are checked against the installed signing identity, expected version
and device type. No GitHub credentials are bundled with the apps.

After the phone queues the watch asset in the Wear OS Data Layer, open Updates
on the watch and tap Install. Confirm the system prompt on each device. A queued
asset does not establish delivery. Tap Check watch connection on the phone
to request the installed and verified pending version numbers directly from
the watch. This runs only on demand. Matching versions confirm the companion
link. They say nothing about Strava or the watch's Bluetooth broadcast.
For a missed transfer, tap **Download and send to watch** again. The watch never
polls GitHub. From watch build 1008, **Open installer on watch** asks the verified
companion to open its update screen when a newer verified APK is ready.
The deep link opens only the screen. No external APK URI is accepted and the
wearer confirms the installation. Older versions require opening Updates manually.

For first installation or recovery, **Save watch APK** downloads the watch
APK corresponding to the installed phone version, verifies its SHA-256, package,
certificate, version and watch feature, and exports it to a user-chosen location.
See the [phone-only installation steps](../../README.md#install-from-an-android-phone).

## Publishing

The relay-release workflow builds the pair on Android changes to the default
branch. Protect access to workflows before enabling signing. Configure the fork's
Actions secrets RELAY_KEYSTORE_BASE64 (base64 PKCS12, alias relay) and
RELAY_STORE_PASSWORD (store and key share this password). Back up the key and
password securely. Never commit either. Enable Actions in the fork. Without
secrets the workflow only builds unsigned artifacts. Use Releases for installs.
The published version code is 1000 plus the workflow run number. Keep it increasing
when renaming workflows. Never distribute a debug-signed job artifact as an update.

Live heart-rate samples use a separate request path from APK transfers.
For a two-version test, install an older signed pair,
publish a newer pair, confirm transfer and install on both devices, then
verify that checking again offers no reinstall. Repeat with Wi-Fi disabled,
the watch disconnected, and a package signed with a different key.
