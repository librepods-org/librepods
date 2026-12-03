# External heart rate control API (Android)

Lets another app on the same phone start and stop AirPods heart rate monitoring (AirPods Pro 3) without
the user opening LibrePods. Everything is local: no network, no root, no new permission for the caller.
Heart rate readings still flow only through the existing LibrePods → Health Connect path; this API
carries **no heart rate data**, only start/stop requests and a coarse state.

> Requires the heart rate feature, which currently lives in the `android/rewrite` branch.

## Mechanism

A bound service using a `Messenger`.

| | |
|---|---|
| Package | `me.kavishdevar.librepods` |
| Service | `me.kavishdevar.librepods.external.HrmControlService` |
| Bind action | `me.kavishdevar.librepods.action.HEART_RATE_CONTROL` |

The caller must declare `<queries><package android:name="me.kavishdevar.librepods"/></queries>` (Android 11+
package visibility) and bind with the **application** context so the connection outlives any activity.

Why a bound service rather than a broadcast: Android gives LibrePods the caller's uid on every message, and
tells LibrePods when the caller unbinds or its process dies. A crashed client therefore can never leave
monitoring running.

## Messages (client → LibrePods)

| `what` | Name | Meaning |
|---|---|---|
| 1 | `MSG_REQUEST_START` | Hold a request for monitoring. **`replyTo` is required.** Idempotent. |
| 2 | `MSG_RELEASE` | Drop your request. |
| 3 | `MSG_GET_STATE` | Ask for the current state. |

Every message gets one reply (`what = 100`, `MSG_STATE`) with a `Bundle`:

| Key | Type | Meaning |
|---|---|---|
| `state` | String | `INACTIVE`, `NO_DEVICE`, `WAITING`, `ACTIVE` |
| `external_session` | Boolean | LibrePods started monitoring for external apps and will stop it |
| `holds_request` | Boolean | the caller currently holds a request |
| `user_stopped` | Boolean | the user turned monitoring off by hand; requests do not restart it |
| `error` | String | instead of the above: `librepods_service_unavailable`, or `session_expired` (your request was dropped) |

## Rules

* Any app may use the API. Requests are keyed by the caller's uid (taken from the uid Android attaches to
  each message), so apps never mix up their requests, and two apps sharing one uid count as one caller.
* A start is only sent if monitoring is off. If the user (Heart Rate screen) or the "alert" setting already
  runs it, LibrePods leaves it alone and **never stops it** on release. With the alert setting on, whatever
  runs is never considered external, even if a request got there first.
* Several apps may hold requests; monitoring stops when the last one releases.
* A caller that holds no request cannot stop anything.
* A manual stop wins. If the user turns monitoring off on the Heart Rate screen while a request is held, it is
  not restarted by repeated requests or reconnections (`user_stopped` is true, and holders are sent a
  `MSG_STATE`). It resumes when the user starts it again, and the next session starts normally once every
  request is gone.
* A request made while no compatible AirPods is connected (`NO_DEVICE`) is remembered and applied when the
  device connects; after a Bluetooth drop, or if LibrePods' main service restarts, it is re-applied on
  reconnection.
* Release happens automatically when the client unbinds or dies.
* Each caller has one deadline of 8 hours, set when it first asks. Asking again does not move it. When it
  passes, the request is dropped and the client is sent `MSG_STATE` with `error = session_expired`.
* A client that is already dead when it asks is ignored, so it can never become an owner nobody can release.

## Client sketch

```kotlin
val intent = Intent(ExternalHrmApi.ACTION_BIND).setPackage("me.kavishdevar.librepods")
context.applicationContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
// onServiceConnected(binder): service = Messenger(binder)
service.send(Message.obtain(null, 1).also { it.replyTo = myMessenger })   // start
service.send(Message.obtain(null, 2).also { it.replyTo = myMessenger })   // release
```

## Limitations

* If LibrePods' foreground service is not running, Android may refuse to start it from the background; the
  reply is then `librepods_service_unavailable`. LibrePods normally runs from boot.
* There is no caller restriction yet: the service is exported without a permission, so any installed app can
  ask LibrePods to run heart rate monitoring and can read whether AirPods are connected and heart rate is
  coming in. It can never stop a session it did not start.
