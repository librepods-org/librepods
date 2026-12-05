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
| `error` | String | instead of the above: `librepods_service_unavailable` |

## Rules

* Any app may use the API. Requests are keyed by the caller's package (taken from the uid Android attaches to
  each message), so apps never mix up their requests.
* A start is sent only if monitoring is off. If the user (Heart Rate screen) or the "alert" setting already
  runs it, LibrePods leaves it alone and **never stops it** on release.
* Several apps may hold requests; monitoring stops when the last one releases.
* A package that holds no request cannot stop anything.
* A request made while no compatible AirPods is connected (`NO_DEVICE`) is remembered and applied when the
  device connects; after a Bluetooth drop it is re-applied on reconnection.
* Release happens automatically when the client unbinds or dies, and at the latest after 8 hours
  (`MAX_SESSION_MS`).
* If the user starts or stops monitoring by hand from the Heart Rate screen, LibrePods treats it as theirs.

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
* There is no caller allow-list: any installed app can ask LibrePods to run heart rate monitoring (it can
  never stop a session it did not start, and an external session ends after 8 hours at the latest).
