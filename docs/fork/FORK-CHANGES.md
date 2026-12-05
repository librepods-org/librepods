# Fork Changes (`fork` vs. `upstream/android/rewrite`)

Base: `upstream/android/rewrite` (`2e244d3`, `2.0.0-alpha.4`).
This document summarizes the fixes and features carried on `oenderg/librepods-personal` (`fork`).

## Multi-Device Handoff & Apple Smart Routing
- **Active-A2DP handoff & Apple Smart Routing handshake (`ac2a1c9`, `8e596a1`):**
  - Reverses little-endian MAC bytes in `AudioSourcePacket` and fixes the OPACK length byte for `"YES"` in `AACPManager.sendMediaInformataion()` (upstream `#943`).
  - Releases the ACL/AACP link on Android Bluetooth Settings → Disconnect after a 3 s grace window (only when LibrePods didn't release audio itself), and only attaches AACP in the background when A2DP/HFP is connected or connecting (upstream `#921`).
  - Guards `alwaysConnectWhenAccessoryDisconnected` to require `AccessoryState.Disconnected` (upstream `#942`).
  - Yields audio to other Apple hosts via `AudioManager.setPreferredDeviceForStrategy(TYPE_BUILTIN_SPEAKER)` on non-call strategies when `MODIFY_AUDIO_ROUTING` is granted (keeping A2DP attached in `AudioPolicyManager` to shave ~300–440 ms off takeover latency, with automatic fallback to `removeActiveDevice(0)`), silently mutes phone speaker `STREAM_MUSIC` once `AudioPolicyManager` routes to `TYPE_BUILTIN_SPEAKER` (preventing ~45 ms speaker bleed on takeover; restored safely on disconnect/stop/unwear), and claims ownership / clears strategies on phone playback.
  - Implements the Smart Routing handshake (TiPi/MediaInfo registration, `OWNS_CONNECTION`, `sendSmartRoutingShowUI` for macOS *"Moved to iPhone"* banner, `sendHijackRequest`, and `OwnershipToFalseRequest` yield + pause).
  - Doesn't trust a stale audio-source report (`c4dca0c`): right after the phone starts media or A2DP connects, the AirPods can still name the device they were on before. While the phone is playing, within 5 s of media starting or 10 s of A2DP connecting, LibrePods claims the AirPods instead of yielding. A real yield now pauses phone playback and mutes the speaker until the claim back.
  - Details in [`SMART-ROUTING.md`](SMART-ROUTING.md).
- **Non-MediaSession audio takeover toggle (`56121a4`):**
  - Adds *Settings → Interaction → Switch audio for games & social apps* (`takeover_non_media_session_audio`, **off by default**).
  - When disabled, requires an active `STATE_PLAYING` `MediaSession` (via `LibrePodsNotificationListener`), preventing muted YouTube home-feed previews or games from stealing audio.

## Stability, BLE & Protocol Fixes
- **BLE scanner & battery-drain fixes (`076130e`, upstream `#911`):**
  - Unified `lastSeenMap` and timeouts on monotonic `SystemClock.elapsedRealtime()`.
  - Made `start()`/`stop()` idempotent and restarted `connectionTimeoutJob` cleanly.
  - Guarded `flushPendingScanResults` behind `reportDelay > 0L`.
  - Added a 128-entry LRU case-advert decryption cache, caps on `rejectedRandomMac` (512) and `rpasByPublicMac` (16/device), and a `data.size < 16` bounds check.
- **Slower BLE scan while the screen is off:**
  - The always-on scan used to run in `BALANCED` mode nonstop, overnight included. 30 s after the screen turns off it now switches to `LOW_POWER` and batches results for at least 5 s (`BLEManager.setScreenOff()`), and switches back as soon as the screen turns on. A user choice of `LOW_POWER` or lower is left as is.
  - While the slower scan runs (and for 10 s after), a device stays "nearby" for 15 s without adverts instead of 5 s, so it doesn't flicker away between scan windows and trigger reconnect logic.
  - The saved scan mode and report delay are now applied when the service starts, with a single scan restart. Before, the scanner kept its built-in defaults until a setting changed while the service was running.
  - Scan failures (`onScanFailed`) are logged.
- **Battery level no longer ticks back:**
  - BLE advert levels can lag behind AACP, and an advert reading used to replace the AACP one (91 → 92 → 91). While AACP is connected, buds it reports as present keep the AACP level (`withAdvertBatteries`); a bud in the closed case and the case still come from adverts.
- **Status bar battery with one bud in:**
  - ColorOS sets the system battery level to `min(left, right)` and only treats a missing bud as 0, so with one bud in and the other unknown (-1) it cleared the status bar level. The `com.android.bluetooth` hook now sets the level itself through `AdapterService.setBatteryLevel()` when only one bud is known.
- **AACP link can't go silent (`03593ee`):**
  - Two concurrent `AACPManager.connect()` calls opened two L2CAP channels; the AirPods answer only on the first, and the second was kept, so LibrePods looked connected with no ear detection, battery or Smart Routing. `connect()` now runs one at a time, and if the AirPods send nothing within 10 s of connecting it reconnects (at most twice per 5 minutes).
- **"Pause media when falling asleep" pauses only when asleep (`6d4f912`, replacing the log-only stopgap `7f50e29`):**
  - The AirPods also send `0x57` as a general state report (pod-in, while awake), so pausing on every one paused media by mistake. The payload is `07 00 02 SS ?? LL RR ?? FL`, with `SS` = `00` none (pod in/out), `01` asleep, `02` awake (decoded from two nights of captures on AirPods Pro 3), and LibrePods now pauses only on `01`. On the second night it paused YouTube about 8.5 minutes after each time the wearer restarted it at night and never while they were awake.
  - The AirPods report sleep with AACP opcode `0x57` and leave pausing to the host. LibrePods now handles it: it pauses media when the setting is on, the AirPods are connected and media is playing on them (not on another output), at most once per 5 minutes, and nothing resumes playback afterwards. Payload format from CAPod (`d4rken-org/capod#547`).
- **AACP / `AppleDevice` lifecycle hardening (`065fe28`):**
  - Serialized `AACPManager` socket teardown and guarded immediate EOF vs. `CONNECTED`.
  - Scoped ATT reads/polling in `AppleDevice` to a per-connection `CoroutineScope`.
  - Added AACP-only teardown in `LibrePodsService.onDestroy()`, `STATE_DISCONNECTING` guard during external disconnects, and pending A2DP receiver cleanup.
  - Fixed ear-detection / A2DP reconnect race when buds are re-inserted within 3 s of LibrePods releasing audio (`audioReleasedByLibrePods` no longer schedules `pendingAudioReleaseChecks`), plus a media-start A2DP recovery safety net in `restoreYieldedAudioDevice()`.
- **No speaker blip when inserting one bud:**
  - With *disconnect when not wearing* on, putting one bud back in sent `KEYCODE_MEDIA_PLAY` before A2DP had reconnected, so playback resumed on the phone speaker for several seconds (upstream behavior too).
  - Play is now sent immediately only if A2DP is already connected; otherwise it waits for the `waitForA2dpConnection` callback, then for media to leave `TYPE_BUILTIN_SPEAKER` (up to 1.5 s).
- **Manual disconnects are respected:**
  - Disconnecting the AirPods from Android's Bluetooth menu (or LibrePods' own Disconnect) was undone within ~10 s by auto-connect (*connect on media*, *always connect when nearby*), because the only guard was a 5 s window after `lastDisconnected`.
  - When A2DP goes through `STATE_DISCONNECTING` (this phone asked for the disconnect) and LibrePods didn't release the audio itself, the device is added to `manuallyDisconnected`. Remote drops (case, out of range) go straight to `DISCONNECTED` and aren't flagged.
  - A drop by the AirPods themselves (e.g. a firmware crash) can still show `STATE_DISCONNECTING`, but only after the ACL is already down. A `DISCONNECTING` within 5 s of the ACL dropping isn't flagged, so auto-connect brings them back.
  - While flagged, the media/call takeover, nearby auto-connect, media-start A2DP recovery and ear-detection reconnect skip the device. The flag clears when its audio connects again, the case lid closes, or Bluetooth turns off.
- **Media audio / Phone calls no longer stay off:**
  - With *disconnect when not wearing*, taking both buds out turns the AirPods' A2DP/HFP off (connection policy `FORBIDDEN`), and only a "not worn → worn" change turned them back on. After a restart the cached ear state could already say "worn", so they stayed off: Android's Bluetooth menu couldn't connect the AirPods and LibrePods didn't attach either.
  - They're now turned back on when the AirPods disconnect (if LibrePods turned them off), at startup if they were left off, and a few seconds after connecting while the buds are worn (unless disconnected manually).
- **`RenamePacket` & `RenameScreen` fix (`4ca583a`):**
  - Fixed 16-bit LE length and UTF-8 byte-length encoding in `RenamePacket` (prevented AirPods firmware crashes/reboots when opening the Rename screen).
  - Skipped sending on screen open/unchanged text and debounced typing by 400 ms.
- **Immediate audio-profile connect (`ce0b447`):**
  - `AppleDevice.connect()` proactively connects audio profiles in parallel with AACP.
- **Bluetooth toggle recovery (`96258bd`):**
  - Listens to `BluetoothAdapter.ACTION_STATE_CHANGED` (`STATE_ON` / `STATE_OFF`) in `LibrePodsService` to re-register audio profile proxies and restart BLE scanning after toggling Bluetooth.

## AirPods Hi-Res Mic (AACP `0x58`, experimental, off by default)
- **System-wide hi-res AirPods mic without the call link:**
  - *Microphone → Research → Hi-res mic (test)* turns it on. While the AirPods are worn, LibrePods starts the AirPods' AAC-ELD mic stream (64 kHz mono, same as iOS's studio mic stream) when an app records, decodes it with MediaCodec and injects it at 48 kHz through a remote-submix `AudioMix`, so recorders get it as their mic and music keeps playing in stereo over A2DP (no HFP/SCO).
  - *Only apps that ask for the Bluetooth mic* (on by default): other apps keep the phone mic. Assistants that would open the Bluetooth call link (`startVoiceRecognition`) get the hi-res mic instead, through the LSPosed hook in `com.android.bluetooth`, which needs a Bluetooth restart to load.
  - The stream stays up 10 s after the last recorder stops, then stops.
  - Conversation Awareness is turned off while an app records and restored as soon as the last recording ends (not after the linger) (also on the next connect if the app died mid-stream). It reacted to the wearer's own voice and kept taking the AirPods out of ANC; iPadOS stays in ANC while recording.
- **Safety:** the stream stays off while any call or Bluetooth call link is active or opening (sending `0x58` during SCO setup crashed the AirPods). After STOP, a short AVDTP suspend/start (`A2dpSuspended`) fixes the quiet right bud instead of upstream's A2DP reconnect, which paused media apps.
- **Audio quality fixes:** frames are delivered in arrival order (upstream sent 5–9 % out of order, which sounded robotic; upstream PR `#957`). Injection runs at 48 kHz because the remote submix falls back to 8 kHz at 64 kHz. A queue with blocking writes stops audio from being dropped, and the playback rate is steered by the queue level so clock drift neither drains nor overfills it.
- Debug (adb only, needs `DUMP`): `debug.HIRES_ENABLE`, `debug.AACP_CONTROL`, `debug.DUMP_STATE`, `debug.A2DP_SUSPEND_CYCLE` broadcasts; `cacheDir/hires_dump_on` saves every audio stage of a session.

## ColorOS 17 Native Battery Integration
- **Native Status Bar & Bluetooth Settings battery injection (`96258bd`):**
  - Hooks `RemoteDevices` → `OplusRemoteDevicesExtImpl` inside `com.android.bluetooth` via LSPosed to feed live AirPods battery into ColorOS's native Status Bar Bluetooth battery bar and `In use. Battery: XX %` subtitle in Bluetooth Settings.
  - Guards `broadcastColorOsBattery()` on `ConnectionState.CONNECTED` (and broadcasts disconnected on leaving `CONNECTED`) so BLE case adverts don't show a status bar battery icon while AirPods are in the case.
  - Safely no-ops on AOSP and non-ColorOS OEMs. Details in [`COLOROS-BATTERY.md`](COLOROS-BATTERY.md).

## Quick Settings, Shortcuts, Widgets & Dynamic Island
- **Quick Settings tile (`49ea47d`, `36cb4f3`, `ef5c55d`):**
  - Wired `AirPodsQSService` to `LibrePodsService` with tap-to-reconnect when disconnected and a Compose `TileService.showDialog()` listening-mode + Conversation Awareness picker when connected.
  - Added an open-app pill button next to the battery badge and *Settings → Interaction → Quick Settings tile action* (`Open listening mode dialog` / `Cycle all available modes` / `Cycle selected modes`).
  - Fixed Apple-theme Adaptive mode label clipping in `NoiseControlSettings.kt`.
  - The disconnected tile uses a square copy of the AirPods icon (`ic_airpods_square`): ColorOS fits tile icons into a square without keeping their aspect ratio, which squeezed the wide original sideways.
- **Dynamic app-icon shortcuts (`30ff029`, `57c2c53`, `ce0b447`, `3910e55`, `ef5c55d`):**
  - Live launcher shortcuts reflecting connection state & model capabilities (supported listening modes including **Off** when `ALLOW_OFF_OPTION` is enabled, plus Connect/Disconnect).
  - Uniform white tint on `#1C222A` adaptive badges via `Icon.createWithAdaptiveBitmap()`.
- **Notification & Widget improvements (`ef5c55d`):**
  - Added *Settings → Interaction → Notification mode buttons* toggle.
  - Fixed `NoiseControlWidget` (`LibrePodsIntents` action/extra, active-mode highlight, `ALLOW_OFF_OPTION` visibility, live updates) and `BatteryWidget.onUpdate()`.
- **Dynamic Island & overlay lifecycle polish (`bebd347`, `ba7115b`, overlay lifecycle fix):**
  - Preserves BLE-advertised battery across `loadInitialState()`, fixes single-bud `0%` flash via `computeDisplayBatteryLevel()`, and hides battery ring/text until a `> 0` level is known.
  - Wires `IslandType.MOVED_TO_OTHER_DEVICE` (with circular iOS-blue undo button calling `sendHijackReversed` to reclaim audio) and `IslandType.TAKING_OVER`.
  - Fixes `ComposeView` / `LifecycleRegistry` crash in `IslandWindow` and `ProximityCardWindow` (`updateContext()` no longer adds a closed island overlay, tears down with the old `WindowManager` via `removeViewImmediate()`, and guards `start()`/`stop()`).

## Upstream PRs Integrated
- `#850` (`30ff029`) — Toggle listening mode app shortcut
- `#855` (`41da501`) — Prevent Conversation Awareness volume overshoot & stale ramp
- `#875` (`72bfa27`) — Stop AACP reader loop spinning on peer disconnect
- `#881` (`bebd347`) — iOS-style AirPods card for Dynamic Island
- `#883` (`49ea47d`) — Wire Quick Settings tile to `LibrePodsService`
- `#914` (`5b8146f`) — Harden AirPods Pro 3 heart rate monitoring
- `#930`, `#931` (`6571b22`) — Preserve connected device types and guard short AACP packets

## Tooling / CI
- **`upstream-watch.yml` (`3121e2b`):** Daily GitHub Actions workflow mirroring `upstream/main` and `upstream/android/rewrite` and opening/updating a tracking issue when upstream advances.
