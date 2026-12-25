# Google Play services (simulated)

apksim has no Google Play services and no Play Store. By default an app sees exactly that: it is told Play services are
unusable, and fused location, FCM registration, the older `GoogleSignIn` and Play Billing fail with an error. A
Credential Manager request (Sign in with Google) gets no answer at all, so an app that waits for it keeps waiting.
`--play-services sim` turns on a stand-in built into apksim. Your unmodified APK and the Google client libraries inside
it talk to it, so you can try the app's side of those flows with results you choose.

```bash
apksim --play-services sim app.apk
apksim --play-services sim --fcm local --google-account test@example.com --billing products.json --control 7400 app.apk
```

**Nothing the stand-in answers comes from Google.** There is no real account, Google signature, purchase or delivery
receipt, and the stand-in sends Google nothing; your app's own network requests go out as they do without it. The two
exceptions are ones you ask for separately: `--fcm real` ([Real push messages](#real-push-messages)) and
`--google-account oauth` ([A real Google sign-in](#a-real-google-sign-in)).

| Option | Values | Default | What it does |
|---|---|---|---|
| `--play-services` | `off`, `sim` | `off` | The stand-in for Play services and the Play Store |
| `--fcm` | `off`, `local`, `real` | `off` | How the app gets a push registration token |
| `--google-account` | `EMAIL[,NAME][,PHOTO_URL]`, `oauth[:PORT]` or `none` | none | The account Google sign-in answers with: a made-up one, or with `oauth` [your own, signed in in the browser](#a-real-google-sign-in) |
| `--billing` | a JSON file or inline JSON, repeatable, or `none` | none | The products the Play Store sells |
| `--billing-key` | an RSA private key file (PEM or PKCS#8 DER), or `none` | none | [Signs the purchases](#signed-purchases) |

The last four need `--play-services sim`. `none` drops an account, products or key given earlier on the line, by a
[saved option](saved-options.md) for one. The `gms` control command shows and changes the stand-in while the app runs:
send it over the [control channel](https://apksim.dev/latest/automation/) (`--control PORT`) or as
`adb shell apksim gms` (`--adb PORT`). `gms` alone reports what the app has connected to and what was refused.

What `gms` set stays when the app restarts its own process ([App restarts](restart.md)), as Play services on a device is
another process and is not restarted with the app: the account, the products added or removed, a next answer not used
yet, the verdict, the activity and `gms fcm mode`, and what the app registered with a `PendingIntent` (geofences,
location updates, activity recognition), but for one whose intent holds a `Binder` or another `PendingIntent` in its
extras, which no other process can be given (stderr says so). Mock mode ends with the app's process, as on a device.

**Registrations outlive the app**, as Play services holds them on a device. Geofences, `PendingIntent` location updates,
activity recognition and Sleep API requests are kept in the data slot: the next launch has them again, and an event
sends the `PendingIntent` to your app, also in a launch with no activity (`--no-activity`). Time that passed by the
app's clock counts against their durations and expiry. They go with the app's data (`--fresh`, a new data slot) and
with an update (another APK); a device drops them at a reboot too, which apksim does not have. Listeners and callbacks
end with the process, as on a device. An instrumented test keeps none. A registration whose `PendingIntent` the app
cancelled is not kept, and new extras (`FLAG_UPDATE_CURRENT`) are what the next launch sends.

A registration sends nothing while the app lacks the permission its request needed: a location permission for location
updates, fine and (from Android 10) background location for geofences, `ACTIVITY_RECOGNITION` for activity recognition
and sleep. Runtime grants are not kept from one launch to the next, so relaunch with `--permissions grant`, or let the
app ask again (`permission allow`), before expecting events; stderr says which registrations are held back. A device
keeps its grants, and what it does with a registration whose permission was taken away was not compared.

## What works

| The app uses | With `--play-services sim` | Controlled by |
|---|---|---|
| `GoogleApiAvailability` | Play services are available, unless you say they are missing, out of date, disabled or invalid | `gms availability` |
| Fused location, geofences, mock mode | Fixes from the simulated location | `--location`, `location` |
| Location settings check | Met with the switches on; with one off, the dialog that turns it on | `location off`, `location accuracy off`, `gms location` |
| Activity recognition and the Sleep API | The activity and the sleep events you name | `gms activity`, `gms sleep` |
| Fused device orientation | The pose of the simulated sensors | `sensor`, `rotate` |
| Firebase Cloud Messaging | A registration token (`--fcm`), messages you send, proxied notifications | `gms fcm`, `push` |
| Google sign-in (Credential Manager, One Tap and `GoogleSignIn`) | Your test account, a cancel or an error; or [a real sign-in](#a-real-google-sign-in) with Google's ID token | `--google-account`, `gms signin` |
| Google API access (`AuthorizationClient`, `GoogleAuthUtil`, server auth codes) | A consent screen, then fake access tokens and codes; or with a real sign-in, Google's consent screen, access tokens and codes | `gms signin consent` |
| Passwords and passkeys (Credential Manager, One Tap) | Saved in the data slot and given back; passkeys sign real WebAuthn answers, for sites that list the app | `gms signin password`, `gms signin passkey` |
| Play Billing | Your products and offers, the outcome of each purchase, subscriptions that renew, pause, expire or have declined payments, alternative billing and offer programs | `--billing`, `--billing-key`, `gms billing`, `clock` |
| Play Integrity (classic and standard requests, remediation dialogs) | A test token with the verdicts you choose, or an error, and a stand-in dialog. Google rejects the token | `gms integrity` |
| Advertising ID (`AdvertisingIdClient`) | An ID of the data slot's own, or zeros ([Advertising ID](#advertising-id)) | `gms adsid` |
| SafetyNet | Attestation and reCAPTCHA fail as on a device now, Verify Apps works, Safe Browsing lookups fail ([SafetyNet](#safetynet)) | `gms safetynet` |
| Wear OS Data Layer (messages, data items, capabilities, channels, `WearableListenerService`) | A phone with no watch paired, until you connect a virtual one ([Wear OS watch](#wear-os-watch)) | `gms wear` |
| Firebase Analytics (GA4) | What your app logs is kept for you to read, and nothing is sent ([Analytics](#analytics)) | `gms analytics` |
| Google Maps | No map: run the app with [`--engine droidsim`](droidsim-engine.md) | |
| Other modules | Refused, as on a device whose Play services lacks them | |

## When Play services are unavailable

`gms availability CODE` puts Play services in the state of one of the errors the library calls resolvable, to try what
your app does about it:

| Code | `GoogleApiAvailability` answers | The library's dialog offers |
|---|---|---|
| `1` | `SERVICE_MISSING` | Install: the Play Store's page |
| `2` | `SERVICE_VERSION_UPDATE_REQUIRED` | Update: the Play Store's page |
| `3` | `SERVICE_DISABLED` | Enable: the Settings page |
| `9` | `SERVICE_INVALID` | Nothing that repairs it |

The page that the error's resolution opens (from the dialog's button, the `PendingIntent` or
`makeGooglePlayServicesAvailable`) repairs codes 1 to 3 and comes back with `RESULT_OK`, as if you had pressed Install,
Update or Enable there. After `gms availability next cancel` the next one comes back cancelled instead. `gms availability
ok` repairs any of them, and `gms availability` reports the state.

The change disconnects the app's clients of Play services, and while they are missing or disabled no new one connects.
It lasts until the app quits (through the app restarting its own process), and every test starts with Play services
available. It does not change what the Play Store (Billing, Integrity) or Credential Manager answer, and no package
broadcast is sent.

## Location

`FusedLocationProviderClient` gets the same location as the framework's `LocationManager`: `--location LAT,LNG` at
launch, then `location LAT LNG`, the run, bike, drive and GPX routes, and `location none` for a device with no position.
Last location, current location, updates to a listener, callback or `PendingIntent`, and availability work, and the
app needs the location permission as on a device (`--permissions grant` starts with it). Without the permission the
client's calls, a flush included, fail with a `SecurityException` worded as a device words it.

**Without the fine location permission** the location is coarsened as Android does it: a slowly moving random offset,
snapped to a grid of about 2 km, with an accuracy of 2000 m. The offset follows from the data slot and the app's clock,
so `--clock` gives the same coordinates in every run. This holds for the fused location, for a fused request that asks
for `GRANULARITY_COARSE`, and for the framework's `LocationManager`, with or without `--play-services sim`. As Android
throttles such an app, its updates come 10 minutes apart at least, from either API, and `LocationManager`'s last known
location changes as seldom; the first fix of a request comes at once. A fused request follows a permission granted while
it runs. A `LocationManager` request keeps what it was made with, coarse and 10 minutes apart, as on a device, except
that one for a `PendingIntent` gets exact fixes after the grant. `location` still prints the exact position.

With neither location permission, `LocationManager` throws a `SecurityException` when an app reads a location or asks
for one, as Android does, with or without `--play-services sim`. apksim gave such an app the exact position before: an
app or a test that relied on that needs the permission (`--permissions grant`, `permission grant`).

**Location off.** `location off` turns the device's location setting off and `location on` back on;
`adb shell settings put secure location_mode 0` and `--setting secure:location_mode=0` do the same, and like a device's
setting it is kept in the data slot: a position or route given to such a slot goes nowhere until `location on`, and
apksim says so on stderr. `location none` is different: the setting is on and the device has no position. Either way
`LocationManager` forgets its last locations, as Android does. With the setting off:

- `LocationManager.isLocationEnabled` and `isProviderEnabled` are false and there is no last known location.
- The fused client's last and current location are null at once, updates stop, and availability is false, to a
  `LocationCallback` and in a `PendingIntent`'s `LocationAvailability` extra alike. A request made while the setting is
  off is told nothing, as on a device, and gets fixes once it is on again.
- `SettingsClient.checkLocationSettings` fails with a `ResolvableApiException` (`RESOLUTION_REQUIRED`), and
  `isGoogleLocationAccuracyEnabled` is false.
- `startResolutionForResult` answers without showing a dialog: what the request needs is turned on and the result is
  `RESULT_OK`. After `gms location next cancel`, the next one leaves the switches as they are and answers
  `RESULT_CANCELED`. The result's `LocationSettingsStates` say what is usable.

With the switches on, the settings check succeeds, whatever the request asks for. A `PendingIntent` gets the
`LocationAvailability` extra with each fix, and alone when location becomes unavailable.

**Google Location Accuracy.** `location accuracy off` turns off the network location a device's second switch gives,
and `location accuracy on` back on; `location accuracy` says which it is. `--setting secure:apksim_location_accuracy=0`
starts with it off (a setting of apksim's own, kept like the location setting; a device has no such key). With it off
and location on:

- `isGoogleLocationAccuracyEnabled` is false, and `LocationManager`'s network provider is disabled.
- The settings check fails with `RESOLUTION_REQUIRED` for a request above `PRIORITY_PASSIVE`, its
  `isNetworkLocationUsable` false; a request of passive ones alone succeeds.
- `PRIORITY_HIGH_ACCURACY` requests go on, on GPS. `PRIORITY_BALANCED_POWER_ACCURACY` and `PRIORITY_LOW_POWER` rely on
  network location: they get no fix and are told location is unavailable, unless a high accuracy request is waiting,
  whose GPS fixes they see too. Last location still answers. The accuracy of the fixes does not change.

**Geofences and the switches.** Turning location or Location Accuracy off ends every geofence: each `PendingIntent`
gets a `GeofencingEvent` with the error `GEOFENCE_NOT_AVAILABLE` (1000), and `addGeofences` fails with that code while
either is off. Turning it back on restores nothing: add the geofences again, as Google's guide says to after that error.

**Sleep.** Nothing is detected: `gms sleep classify CONFIDENCE [MOTION [LIGHT]]` sends a `SleepClassifyEvent`, and
`gms sleep segment MINUTES [SUCCESSFUL|MISSING_DATA|NOT_DETECTED]` a `SleepSegmentEvent` of that length which ends now,
on the app's clock. Each `requestSleepSegmentUpdates` gets the events of the kind it asked for. The app needs the
`ACTIVITY_RECOGNITION` permission.

**Device orientation.** `FusedOrientationProviderClient` reports the pose of apksim's [sensors](https://apksim.dev/latest/automation/):
upright portrait at rest, then what `rotate`, `sensor tilt` and `sensor accel` make it, at the rate you ask for (100 a
second at most). The heading is where the top of a device lying flat, or the back of one held upright, points; the
simulated sensors have no compass to turn, so an upright device faces north. The heading error is always 5 degrees,
and there is no conservative error. A device without sensors (a TV) gets one orientation: flat, facing north.

**Geofences.** `GeofencingClient` geofences are checked against each location: ENTER, EXIT and DWELL reach your
`PendingIntent`, with the initial trigger, expiry, removal by ID or `PendingIntent`, and the permissions of a device
(fine location, and from Android 10 background location). Registrations are kept in the data slot, as said at the top.

- A fix enters a geofence when its whole accuracy circle is within the radius, and leaves it when none of the circle is;
  in between nothing changes. apksim's own fixes are accurate to 5 m.
- A crossing is reported the geofence's notification responsiveness after the fix that made it, and not at all if the
  location crosses back first. What holds when the geofence is added is reported at once.
- DWELL comes the loitering delay after the ENTER is reported (so after the responsiveness). A geofence that is added
  with the location already inside sends it 4.6 s later than that.

Two devices showed this with mock locations of 3 m and 100 m accuracy and a responsiveness of 0. They also evaluated
about every 5 s, so their ENTER and EXIT came up to 5 s after the location moved; apksim sends them with the fix.

**Activity recognition** reports what you tell it: `gms activity WALKING` (`STILL` until then; also `RUNNING`,
`ON_BICYCLE`, `IN_VEHICLE`, `ON_FOOT`, `TILTING`, `UNKNOWN`), with a confidence of 100 or the number you add. Update
requests get it at once, at each change and every detection interval (a second at least); transition requests get EXIT
and ENTER at each change. The app needs the `ACTIVITY_RECOGNITION` permission.

The `location run`, `bike` and `drive` routes leave the activity alone unless you say otherwise: a test says both, and
gets the same result each time. After `gms activity routes on` a route sets it (`RUNNING`, `ON_BICYCLE`, `IN_VEHICLE`,
at once for the route under way), and `location LAT LNG` or `location none` after a route sets `STILL`. A GPX track has
no kind of its own and changes nothing.

**Mock mode** (`setMockMode`, `setMockLocation`) gives the fused location and the geofences your app's own locations,
with the provider you set and `isMock()` true. With the location setting off there are none, mock ones neither.
`setMockLocation` outside mock mode fails with `DEVELOPER_ERROR` (10). `LocationManager` keeps the simulated location
(whether a device's follows Play services' mock mode has not been compared).

**The mock location app.** A device lets only the app chosen under "Select mock location app" in its developer options
mock the location; any other gets a `SecurityException` from `setMockMode(true)` and `setMockLocation`. apksim asks for
no such choice by default. `gms location mock-app none` refuses your app as such a device does, `selected` stands for
your app having been chosen, and `any` is the default. It is kept in the data slot, and
`--setting secure:apksim_mock_location_app=none` starts with it.

Location libraries from 17 on work, the `GoogleApiClient` form of the API included.

**Compared with two devices:** geofences as above, the mock calls' failures and the mocked fix's provider, the
permission failures, and with location off the settings check, the reads, availability and a callback that is told
nothing. **Not compared:** what Google Location Accuracy changes, geofences when a switch is turned off, a subscription
whose location is turned off while it runs, the coarse location and its throttling, sleep and orientation. On the
devices, activity updates did not keep coming at the interval while a device lay still; here they do.

## Push messages (FCM)

`push` delivers a message to the app's `FirebaseMessagingService` whether or not the stand-in is on
(`push orderId=42`, or `push {"data":{…},"notification":{…}}`). What the stand-in adds is the registration token that an
app asks for before it can be messaged:

| `--fcm` | The app's token request | Messages |
|---|---|---|
| `off` | Fails: `FIS_AUTH_ERROR` when the library's Firebase Installations request failed first (a made-up project, no network), as on a phone, else `MISSING_INSTANCEID_SERVICE` | `push` |
| `local` | A token made by apksim: the same for the same install, a new one after `deleteToken` or `--fresh` | `push` |
| `real` | Google's token | Google's push servers, and `push` |

`gms fcm` shows the mode, the connection and the start of the token. `gms fcm mode local` (or `off`) switches a running
instance that was started without `--fcm`. Use `local` and `push` in tests.

The old client libraries that ask for a token with a `com.google.iid.TOKEN_REQUEST` broadcast (firebase-iid up to 11.4,
GCM's `play-services-iid` up to 11.8) get one too, as do later libraries, which bind to Play services.

An app whose manifest sets `firebase_messaging_installation_id_enabled` registers by installation ID instead
(`FirebaseMessaging.register()`, `onRegistered`): with `local` apksim answers that too, and the token is the
installation ID. It is not compared with a device.

**The versions apksim reports** are a phone's: Play services 26.49.34 and Play Store 55.1.15. With `--fcm real` they are
25.47.30 and 47.3.10, since apksim registers with Google through the older protocol only;
`--setting global:apksim_play_versions=old` gives those older ones with any mode.

### Priority and proxied notifications

A message `push` sends has the priority Google's servers tell the app (`RemoteMessage.getPriority()` and
`getOriginalPriority()`): normal, or what these flags say, put before the payload:

| Flag | Values | Meaning |
|---|---|---|
| `--priority` | `high`, `normal` | The priority the sender asked for (default, as [FCM's](https://firebase.google.com/docs/reference/fcm/rest/v1/projects.messages#AndroidMessagePriority): `high` for a notification message, `normal` for data) |
| `--delivered-priority` | `high`, `normal` | The priority it arrived with, if it was lowered (default: the sender's) |
| `--proxy` | `allow`, `deny`, `if_priority_lowered` (default) | As FCM's `android.notification.proxy` |

On Android, Play services can post an app's notification messages itself (notification delegation): the app gets no
`onMessageReceived`. firebase-messaging delegates by default, and
`FirebaseMessaging.setNotificationDelegationEnabled(false)` or the manifest's
`firebase_messaging_notification_delegation_enabled` turns it off. With `--play-services sim`, apksim does the same for
a notification message of an app that delegates when the message is `--proxy allow`, or when it is
`--priority high --delivered-priority normal` and not `--proxy deny`:

```bash
push --proxy allow {"notification":{"title":"Order shipped","body":"On its way"}}
```

The notification is posted with the app's channel, icon and color settings, and a tap opens the app; `notifications`
lists it. The app can turn delegation off, ask to read the messages that were proxied, and read them, as with Play
services. Without the permission to post notifications, the app is given the message instead. **Not compared with a
device:** which messages Google proxies is decided by Google's servers and Play services; apksim follows the documented
`proxy` values, proxies also while the app is in front (as a public bug report of firebase-messaging's users shows), and
builds the notification the way firebase-messaging does.

With `local`, apksim can also stand in for Firebase Installations (`firebaseinstallations.googleapis.com`), which an
app's Firebase library registers with before it asks for a token. The requests go to Google first, and a real Firebase
project gets its real answers, so Remote Config and the rest keep working. apksim answers only when Google cannot be
reached (no network, `--no-network`, `network offline`) or refuses the request (400, 401, 403 or 404, as for a made-up
project). So a token request goes through with made-up values and offline, and `FirebaseInstallations.getId()` and
`getToken()` work. apksim's auth token is accepted by no server.

- The [network tap](https://apksim.dev/latest/network/) shows both the attempt and apksim's answer, which is marked with
  an `X-Apksim-Stand-In` header.
- With `--network replay`, a recorded answer is used; apksim answers only where the recording has none.
- An inspector rule that answers or forwards these requests comes before both. A rule that only patches an answer is
  not applied to them.
- A data slot used with `local` can hold apksim's registration: start it with `--fresh` before using it with `off`,
  `real` or without the stand-in, where the requests go to Google as the app's other traffic does.
- It answers in an `apksim beam` session too, and for a client that uses a proxy of its own (OkHttp's `.proxy(...)`):
  once the proxy has opened the tunnel the client asked for, apksim answers what would have gone through it.

### Real push messages

`--fcm real` is for trying an app by hand and for demos. **Before using it, know what it does:**

- apksim registers an anonymous Android device (no account) with Google's servers, one for each data slot, and connects
  to `mtalk.google.com`. The registration stays with the slot until the slot is erased (or wiped with
  `apksim emulator -wipe-data`) or you run `gms fcm forget-device`.
- It sends Google the simulated device's `Build` values (model, manufacturer, fingerprint and the like), SDK level,
  locale and time zone. For a token it also sends the app's package name, signing certificate SHA-1 and version, the
  sender ID and what the app's library asks with, its Firebase installation ID and auth token among it.
- The device's credentials and your app's token are kept in the slot's `gms/private` folder, which recordings and a
  move of the data to another machine leave out. The app's own Firebase library keeps the same token in the app's data,
  and that does go into a `.apkrec`.
- `--fresh` forgets your app's token, not the device: the next token request asks for a new token for the same device.
  Erasing the slot (`ctl.py erase`, or Wipe Data of an AVD) and `gms fcm forget-device` forget the device too, on this
  computer only: Google keeps it, and the next token request registers another one.
- The next `--fcm real` launch after `--fresh` asks Google to delete the dropped token, before the app gets a new one,
  once a launch; what could not be deleted is tried again at the next launch. `gms fcm forget-device` forgets first and
  then asks, without waiting (`gms fcm` shows the answer): that request is made once, and is lost if apksim ends before
  Google answers. If Google refuses or is not reached, a push sent to an old token can still arrive. Erasing or wiping
  the slot asks nothing.
- Google publishes none of these protocols, may change them or refuse the registration, and its terms are yours to
  judge.

Also:

- The app needs a real Firebase project's configuration, as on a device. Sending a message needs your own sender:
  the Firebase console or your server with the project's credentials.
- Delivery time, order and Google's answers differ from run to run.
- It cannot be combined with `--instrument`, `--network replay` or `--no-network`.
- A proxy set for the JVM carries these connections too: `--jvm -Dhttps.proxyHost=HOST --jvm -Dhttps.proxyPort=PORT` (an
  HTTP proxy, which is asked to `CONNECT`; the push connection tries port 5228, then 443), else `-DsocksProxyHost` and
  `-DsocksProxyPort` (SOCKS 5), with `http.nonProxyHosts` and `socksNonProxyHosts`. Proxies and authenticators the app
  sets are not used.
- A proxy's password: `--jvm -Dhttps.proxyUser=NAME --jvm -Dhttps.proxyPassword=PASSWORD` for an HTTP proxy (sent as
  HTTP Basic), `-Djava.net.socks.username` and `-Djava.net.socks.password` for SOCKS. **A password on the command line is
  visible to other processes (`ps`) and is written into the JVM's crash report** (`hs_err_pid*.log`, so look before you
  attach one to a bug report), and the app, which runs in the same Java process, can read these properties. A test
  bundle's `repro.sh` leaves out the value of an option named `-D…password=`. To keep the password off the command line,
  set the JVM's default `Authenticator` from a Java agent, which apksim asks first:
  `--jvm -javaagent:/path/proxy-auth.jar`, a JAR whose manifest names a `Premain-Class` with

  ```java
  public static void premain(String args) {
    Authenticator.setDefault(new Authenticator() {
      @Override protected PasswordAuthentication getPasswordAuthentication() {
        // Only the proxy: the JDK also asks this for any server that answers 401. SOCKS: RequestorType.SERVER with
        // getRequestingProtocol() "SOCKS5".
        if (getRequestorType() != RequestorType.PROXY || !"proxy.example".equals(getRequestingHost())
            || getRequestingPort() != 3128) return null;
        return new PasswordAuthentication("NAME", readPassword());  // from a file, a keychain
      }
    });
  }
  ```

  The app's code runs in the same Java process, so an app that sets out to can ask the default `Authenticator` itself.
- Messages that arrive keep the priority Google's server gives them. Whether Google proxies a message cannot be read from
  it: the client libraries know a key for `proxy: DENY` and none for `ALLOW`. So apksim proxies a real message only when
  its priority was lowered (`DENY` is honoured), and never for `proxy: ALLOW`.
- apksim's connections to Google show in the network tap beside the app's own, and network conditions apply to them.
  `record` keeps the checkin and token requests with the device ID, security token, tokens and `Authorization` header
  replaced by `REDACTED` (both checkin bodies as a whole). Of the push connection it keeps only that it was made and how
  many bytes went each way. A connection whose TLS handshake or proxy fails is listed as a failed one. Inspector rules
  and `--network-host` do not apply to them, and their failures are not among the app's `network failures`.

`gms fcm disconnect` and `gms fcm connect` close and reopen the push connection. `gms fcm forget-device` closes it and
deletes the slot's device and token. The app's saved token is dead from then on, but the app does not know that: no push
arrives until you clear the app's data (`--fresh`) or the app asks for a token again.

## Google sign-in

A request for your Google account alone, with Credential Manager's `GetGoogleIdOption`, One Tap's `beginSignIn` or the
older `GoogleSignIn` API, is answered at once from your test account, with no account chooser. The "Sign in with Google" button
(`GetSignInWithGoogleOption`) and One Tap's `getSignInIntent` open an account screen, as a device does: choose the
account, or **Use another account** and type any address, which becomes the account (as `gms signin account` sets it).
Back, or a tap outside it, is `GetCredentialCancellationException`, "[16] Cancelled by user." (`getSignInIntent`:
`RESULT_CANCELED` with code 16). The screen opens with no account too. With a hosted domain it offers only accounts in
it, and with none in it goes straight to adding one, as `GoogleSignIn` with `setHostedDomain` then does (Back:
`SIGN_IN_CANCELLED`, 12501).
In [a real sign-in](#a-real-google-sign-in) you sign in in your browser, and no account screen opens.

The account, consent, saved sign-in, linking, phone number and save screens are activities of apksim's, as on a device
they are Play services': your activity is paused under them, and their result arrives as usual, also after a rotation.
Your `ActivityLifecycleCallbacks`, androidx.test's lifecycle monitor and `PackageManager`'s lists of your app's
activities do not have them. The `activity` control command names the one shown `dev.apksim.gms.signin.ScreenActivity`.
Espresso, unlike on a device, finds their views, and Espresso Intents records the start of a screen apksim opens for
Credential Manager. The `GoogleSignIn` screen answers on its own; after `gms signin next wait` the next one stays up
with no result, as a device's does while nobody touches it, so a test can hand your activity a result of its own.

| Command | Does |
|---|---|
| `gms signin account EMAIL [NAME] [PHOTO_URL]` | Sign-in answers with this account (`none`: no account), also after a restart of the app |
| `gms signin next cancel` | The next request: the user cancelled |
| `gms signin next error CODE` | The next request: an error with this status code |
| `gms signin next ok` | The next request: answered without a sheet or screen (the account, the phone number, the newest saved sign-in); a save goes through. Consent screens are `gms signin consent`'s |
| `gms signin next wait` | The next `GoogleSignIn` screen answers nothing |
| `gms signin consent allow\|deny` | Answers the next consent screen without showing it (`ask` shows it again) |
| `gms signin phone NUMBER\|none` | The number the phone number hint offers |

`gms signin` shows the account and the last request, and `gms signin jwks` the public key of the ID tokens
([below](#verifying-the-id-token)). The account of `gms signin account` is kept in the data slot until `--fresh`;
`--google-account` wins over it.

The account's photo is the `PHOTO_URL` (`http` or `https`) you give, or none: it is the credential's
`profilePictureUri`, `GoogleSignInAccount.getPhotoUrl()` with the `profile` scope, and the ID token's `picture`. apksim
does not fetch it; your app does, as any image. An address outside `gmail.com` and `googlemail.com` counts as a Google
Workspace account: its ID token has the `hd` claim, the address's domain.

**Easy to take for a fault:**

- A request with `filterByAuthorizedAccounts=true` finds no credential, even with an account set, until the app has
  signed in with that account once, as on a device. `revokeAccess` forgets that it has, and in `GoogleSignIn` fails with
  `SIGN_IN_REQUIRED` (4) when no account had signed in.
- When the app asks `GetGoogleIdOption` for a hosted domain that your account's address is not in, there is
  no credential: `NoCredentialException` in Credential Manager (not compared with a device). A hosted domain of `*` takes
  any address but a `gmail.com` one.
- When the app names another account than yours (`setAccountName`, `setAccount`), `GoogleSignIn` and
  `AuthorizationClient` fail with `INVALID_ACCOUNT` (5), as on a device.

**Different from a device:**

- apksim cannot check your server client ID, so any one gets a sign-in. A device with a client ID that Google does not
  know answers `GetGoogleIdOption` with `NoCredentialException`.
- The screens are plain ones of apksim's, with no screen lock asked for.

### One Tap

`Identity.getSignInClient(...).beginSignIn` offers the same credentials as Credential Manager: saved passkeys, saved
passwords and the account's ID token, with `filterByAuthorizedAccounts` and `gms signin next` as above. Its
`PendingIntent` gives the `SignInCredential` to `getSignInCredentialFromIntent`: at once for the ID token alone, after a
sheet as Credential Manager's for passwords and passkeys ([below](#passwords-and-passkeys)). With nothing to offer, `beginSignIn` fails with `ApiException` code 16 (`CANCELED`), "Cannot find a
matching credential.", and a cancel is `RESULT_CANCELED` with the same code (not compared with a device). `signOut`
succeeds.

`getSignInIntent` opens the account screen. `getPhoneNumberHintIntent` offers the number of `gms signin phone`, and with
none (the default) fails with `ApiException` 16, "No phone number is found on this device.".
`Identity.getCredentialSavingClient().savePassword` asks **Save** or **Never** (`RESULT_CANCELED`), and a saved password
is the one Credential Manager and One Tap give. Neither the hint's nor the save screen's results have been compared with
a device.

`saveAccountLinkingToken` asks **Agree and continue** or **Cancel** to link your app's account with the Google account
(`gms signin consent` answers it), then starts your `consentPendingIntent`: your screen's `RESULT_OK` with
`EXTRA_TOKEN` finishes the linking with `RESULT_OK`, anything else with `RESULT_CANCELED`. **The code goes nowhere:**
Google would now ask your token endpoint for tokens with it, and apksim does not. Test that part of your server by
sending it the request Google would.

### Access tokens and server auth codes

`Identity.getAuthorizationClient(...).authorize` answers with the granted scopes and a fake access token, and with
`requestOfflineAccess` a fake server auth code. A scope the app does not have yet comes back as `hasResolution()`: its
`PendingIntent` opens a consent screen with **Allow** and **Deny** (and first the account screen, when no account is
set). The scopes of a sign-in (`openid`, `email`, `profile`) need no consent once the account has signed in. Deny and
Back are `RESULT_CANCELED` with code 16. `revokeAccess` forgets the grants, and `clearToken` makes the next access token
another one.

`GoogleAuthUtil.getToken` shares the grants: `oauth2:SCOPES` gives the same access token, or throws
`UserRecoverableAuthException` whose Intent opens the consent screen; `audience:server:client_id:ID` gives an ID token.
`GoogleSignInOptions.requestServerAuthCode` puts the code into the `GoogleSignInAccount` (no consent screen: the sign-in
is the consent).

**Both are fake with a made-up account.** A token starts with `ya29.apksim-` and a code with `4/apksim-`; they follow
from the account and the scopes, or the client ID, so every run has the same ones. **Google's APIs refuse the token, and
your server's exchange of the code at Google's token endpoint fails** (`invalid_grant`). To test what your server does
after an exchange, have its test build accept the code, or use [a real sign-in](#a-real-google-sign-in), whose tokens and
codes are Google's.

### A real Google sign-in

With `--google-account oauth`, a sign-in opens your Mac's browser at Google. You choose your account and sign in there,
and the app gets **what Google issued for the web client it asked as**: the ID token (`aud`, with the app's nonce), and
where it asks for access, an **access token** for the scopes you allowed and a **server auth code**. The email and name
come from the ID token. apksim never sees your password, needs no client secret, and never exchanges the code.

**Tried against Google** (the web client of a new Cloud project): **the ID token only** (2026-12-24). Google's
`tokeninfo` confirms what the app got, with `iss` `https://accounts.google.com`, `aud` the web client's ID, the app's
`nonce` and an RS256 signature. **Not tried against Google: access tokens, server auth codes, silent requests
(`prompt=none`) and the exchange of a code.** apksim's own checks use a stand-in for Google's servers. Whether your
server, or Firebase Auth, accepts the ID token is for you to see, and a token's nonce can differ from a device's
([below](#differences-of-a-real-sign-in)).

**Set up once**, in the [Google Cloud Console](https://console.cloud.google.com/auth/clients), for the **web** client
whose ID the app passes as `serverClientId` (`setServerClientId`, `requestIdToken`, `requestServerAuthCode`,
`requestOfflineAccess`):

1. Add `http://localhost:8642/apksim-oauth` to its **Authorized redirect URIs**, exactly so. For another port, launch
   with `--google-account oauth:PORT` and register that one.
2. While the project's consent screen is in testing, add your account to its test users.
3. For scopes beyond the sign-in's, add them on the project's **Data access** page and enable their APIs, as the app's
   release needs anyway.

```bash
apksim --play-services sim --google-account oauth app.apk
```

When the app asks to sign in, the browser opens and the app waits, as for a device's chooser. apksim also prints the
address (`sign in with Google in your browser: …`): on Linux, open it yourself in a browser on the computer apksim runs
on. In a container, apksim listens on the container's own loopback, which the host's browser does not reach through
`-p`; only a container that shares the host's network (`--network host` on a Linux host) can get the answer (not tried).

| You | The app gets |
|---|---|
| sign in | the account and its ID token |
| deny access in the browser | a cancel (`GetCredentialCancellationException`, 12501, or `ApiException` 16 from `authorize`) |
| close the tab, or do nothing for 5 minutes | a cancel, after those 5 minutes |
| ask to sign in again while one waits | a cancel for the first; the browser opens for the new one |

A client ID, redirect URI or scope that Google does not accept stays on Google's error page, so the app gets the cancel
after 5 minutes; so would a `response_type`, should Google stop taking the ones apksim asks with. Look at the page in
the browser when a sign-in times out. A token that does not verify, a port another program holds or a second apksim
waiting on the same port is an error (`GetCredentialUnknownException`, or status 8); `network offline` is status 7.
`gms signin` says which.

#### Access tokens and server auth codes of a real sign-in

| The app calls | It gets |
|---|---|
| `AuthorizationClient.authorize` | A live token at once. Scopes you allowed this app before are asked of Google silently. Else `hasResolution()`, whose screen opens Google's consent in the browser |
| `…requestOfflineAccess` | The same, with a new server auth code each time, so never without the browser |
| `GoogleSignIn` with `requestServerAuthCode` or `requestScopes` | The browser's sign-in and consent, every time; the account has the code, and `GoogleAuthUtil` then the token |
| `GoogleAuthUtil.getToken("oauth2:…")` | A live token, or a silent fetch while the caller waits, else `UserRecoverableAuthException`, whose Intent opens the browser |
| `…("audience:server:client_id:…")` | The ID token of that client, in the same way |

- **What you have not allowed this app in this data slot shows Google's consent screen** (`prompt=consent`), even when
  Google remembers allowing it, to another slot, your phone or your web app: nothing is issued with no one asked.
- **A token is for what was asked**, with `openid`, `email` and `profile`, and in `authorize` (unless the request opts
  out) for the scopes you allowed this app before. Scopes Google holds from elsewhere are not added to it.
- **A silent request still opens a browser tab**, behind your other windows on a Mac, which answers at once when you are
  signed in to Google there (Google's `prompt=none`); close it yourself. It happens when the access token has expired (an
  hour), after `clearToken`, and after apksim or the app restarts, for tokens are kept in memory only. Requests for the
  same token made meanwhile share the one tab. When Google wants you, or nothing answers in 30 s, the app gets the
  consent screen or `UserRecoverableAuthException`, and that request is not made silently again for 5 minutes, or until
  you sign in.
- **Scopes you leave unticked** on Google's screen are not in the token or in `getGrantedScopes()`.
  `GoogleAuthUtil`'s recovery is `RESULT_CANCELED` unless all it asked were allowed.
- **Offline** (`network offline`), a live token is still given; a new one is `ApiException` 7 from `authorize` and an
  `IOException` from `getToken`.
- **`revokeAccess` does not revoke at Google**: apksim forgets its tokens, a request that is waiting for the browser
  gets nothing, and the next one shows Google's consent screen again. To remove the grant, use
  [your Google Account](https://myaccount.google.com/connections).
- **A request that names no client ID** (`authorize` without offline access, `GoogleAuthUtil`'s `oauth2:`) is made as
  the app's `default_web_client_id` string (the Google Services Gradle plugin's), else as the web client the app last
  named. With neither, it fails as on a device whose OAuth client is missing: status 10, or
  `UNREGISTERED_ON_API_CONSOLE`. A device's token is for the app's Android client; this one is for your web client, of
  the same project.
- `gms signin consent deny` answers the next consent without the browser; `allow` cannot answer for Google.

**Your server's exchange of the code** must send apksim's redirect URI, where for a device's code it sends your web
app's or an empty one:

```bash
curl https://oauth2.googleapis.com/token \
  -d grant_type=authorization_code -d "code=$CODE" \
  -d "client_id=$WEB_CLIENT_ID" -d "client_secret=$WEB_CLIENT_SECRET" \
  -d redirect_uri=http://localhost:8642/apksim-oauth
```

(with `oauth:PORT`, that port). Any other `redirect_uri` is `redirect_uri_mismatch`. So give the test build of your
server the redirect URI to use for apksim's codes. A code works once, and soon expires. A code from Google's consent
screen brings a refresh token, also where a device's would not (it does on your first consent for the client, or with
`forceCodeForRefreshToken`); one from a silent request does not.

#### Differences of a real sign-in

**Different from a device and from the made-up account:**

- The old `GoogleSignIn` API needs a web client ID too: `requestIdToken`'s or `requestServerAuthCode`'s, or else one
  found as above. With none, it fails with status 10.
- The ID token's `azp` is your web client, where a device's has the Android client.
- "Sign in with Google", One Tap's `getSignInIntent` and a saved sign-in sheet's "Sign in with Google in your browser"
  open the browser instead of an account screen, and `gms signin next ok` cannot skip it.
- With `filterByAuthorizedAccounts=true` no browser opens until an account has signed in to the app; after that the
  browser opens, and another account than those is no credential.
- A request without a nonce gets a token with one of apksim's, which the app does not know (the flows that need no client
  secret require one). `GoogleSignIn` takes no nonce, so it is always so there. **A server that compares the token's
  nonce with one the app sends can reject such a sign-in** (Supabase Auth refuses a token that has a nonce when the
  request has none), though the same app signs in on a device.
- `silentSignIn` answers from the library's saved account; once its token has expired it asks for a new sign-in.
- `gms signin next cancel|error CODE` still answers one request without the browser. `gms signin account EMAIL` replaces
  the real sign-in with that made-up account until apksim quits.
- The tokens, codes and your email are real. **Do not share a data slot, a recording or a test bundle made after a real
  sign-in:**
  - The app keeps what it gets: the old `GoogleSignIn` library saves the account, its ID token and server auth code in the
    app's data, which a recording copies, and the app may send tokens on, which the network tap shows. A token lasts an
    hour; an access token opens what you allowed.
  - apksim prints your email in `gms signin` and in its log (each sign-in's `ok EMAIL` line; the sign-in address, when
    the app names your account). It prints and writes no token or code of its own.
  - apksim keeps which accounts have signed in to the app, the scopes they granted and the web client ID, in the slot's
    `gms/private` folder, which recordings and moves to another machine leave out.
  - The tokens come back through your browser, to a fixed port on this computer. apksim keeps listening for up to 10
    minutes for a tab that has not answered, to take the tokens out of its address bar. A tab that answers after apksim
    has quit leaves them in the address of an error page, and a program that holds the port then gets them.
- It cannot be combined with `--instrument`, `--network replay` or `--no-network`. `apksim serve` and `beam` refuse it,
  since the browser would open on the server, and `apksim mcp` does too, since an agent that taps through the app would
  get tokens for your account.

**Try it with the test fixture** (`testapks/gms-fixture`), with your web client's ID:

```bash
testapks/gms-fixture/build.sh
APKSIM_LOGCAT=1 ./apksim --play-services sim --google-account oauth --control 7400 \
  testapks/gms-fixture/build/outputs/apk/debug/gms-fixture-debug.apk
# in another terminal
python3 scripts/drive.py 7400 'open gmsfixture://signin?serverClientId=YOUR_ID.apps.googleusercontent.com' \
  'wait 1000' 'tap-text Print ID token'
# access token and server auth code
python3 scripts/drive.py 7400 \
  'open gmsfixture://signin/auth?serverClientId=YOUR_ID.apps.googleusercontent.com&account=YOUR_EMAIL' \
  'wait 1000' 'tap-text Authorize offline'
```

The log prints `signin.token ok id=… token=…`. Check the token at
`https://oauth2.googleapis.com/tokeninfo?id_token=TOKEN`: `aud` is your client ID and `nonce` is `gms-fixture-nonce`.
`tap-text GoogleSignIn` tries the older API. **Authorize offline** opens Google's screen for the Drive file scope, then
prints `auth.offline ok token=… code=…`: check the token at
`https://oauth2.googleapis.com/tokeninfo?access_token=TOKEN`.

### Passwords and passkeys

A password the app saves with Credential Manager (`CreatePasswordRequest`) is given back to a `GetPasswordOption`
request. A passkey the app registers (`CreatePublicKeyCredentialRequest`) signs its later `GetPublicKeyCredentialOption`
requests. As on a device, a sheet comes up before an app gets one: **Continue** for the only one, or a choice among all
that the request allows, newest first (with the Google account, when the request has a Google option too). The only
password comes without a sheet when its option allows choosing it by itself (`isAutoSelectAllowed`, One Tap's
`setAutoSelectEnabled`). Back is `GetCredentialCancellationException`, "[16] Cancelled by user.". `gms signin next ok`
answers the next request without the sheet, with the first it would list, and `next cancel|error CODE` applies to these
requests too. No screen lock is asked for.

Saving one asks too (**Continue**): Back is `CreateCredentialCancellationException`, "[16] Cancelled by user.". `gms
signin next ok` saves without the sheet (also `savePassword`, without its screen), `next cancel` cancels and `next error
CODE` fails the request. A request that cannot be carried out (a site that does not list the app, `excludeCredentials`)
fails before the sheet.

A password saved on a website, as Chrome saves one, is added with `gms signin password add ID PASSWORD https://SITE`.
Your app gets it only when both sides name each other, as on a device: your manifest's `asset_statements` includes the
site's `assetlinks.json` (or states its web target), and that file gives your app `get_login_creds`.

| Command | Does |
|---|---|
| `gms signin password add ID PASSWORD [https://SITE]` | Saves a password (one word), the app's or a website's, replacing the ID's |
| `gms signin password remove ID`, `gms signin password clear` | Removes one, or all |
| `gms signin password list` | Lists the IDs, the passwords masked |
| `gms signin passkey list`, `gms signin passkey clear` | Lists the passkeys (site, user, credential ID), or removes them |
| `gms signin securitykey connect [no-uv]`, `disconnect` | Plugs a virtual security key in (`no-uv`: without a PIN), or takes it out |
| `gms signin securitykey list`, `gms signin securitykey reset` | Lists the key's credentials, or removes them |

Both are kept in the data slot, readable by your user alone, until `--fresh`, and are left out of recordings and of a
move of the data to another machine (`apksim beam`'s "With its data"). apksim's log and recordings show the password of
a `gms signin password` command as `*`; what your app logs itself is not changed.

A passkey is a real P-256 key pair, and its answers are WebAuthn's JSON, so a test server can verify them: attestation
`none`, algorithm ES256, and the origin `android:apk-key-hash:` followed by the base64url SHA-256 of your APK's signing
certificate. Your server has to accept that origin, as it does for a device; a debug build has another one than a
release build. The device's passkeys are synced ones, as Google Password Manager's: their data says backup eligible and
backed up, and their signature counter stays 0.

`authenticatorSelection` and these extensions are acted on: `credProps`, `largeBlob` (`support`, `write`, `read`) and
`prf` (`eval`, `evalByCredential`). The device's authenticator always verifies the user. One Tap's passkey result has
`prf`'s values but no `largeBlob`, which its library cannot carry.

**A security key.** While `gms signin securitykey connect` has one plugged in, a request that allows it (no
`authenticatorAttachment`, or `cross-platform`) makes its credential on the key, and a sign-in offers the key's
credentials that the request allows before the device's. Its passkeys are not backed up, it counts its signatures, and a credential made with
`residentKey` `discouraged` (or unset) is found only by `allowCredentials` and names no user. With `no-uv` it cannot
verify the user: `userVerification` `required` fails with a `NotAllowedError`. A request for `cross-platform` with no
key connected is cancelled at once, where a device waits for one.

**A browser's origin.** An app with `android.permission.CREDENTIAL_MANAGER_SET_ORIGIN` can ask for a web origin, as a
privileged browser does (`setOrigin`): the RP ID has to be the origin's host or a parent domain of it (`https`, or
`http://localhost`; a parent domain that is not a public suffix), the site's `assetlinks.json` is not read, and with a `clientDataHash` that hash is signed and the
answer's `clientDataJSON` is `{}`. A device's Google Password Manager takes an origin only from the browsers on its
list; apksim takes it from any app with the permission.

**The site has to list your app**, as for a device
([Digital Asset Links](https://developer.android.com/identity/sign-in/credential-manager#add-support-dal)). At each
registration and sign-in apksim reads `https://<rpId>/.well-known/assetlinks.json`: a statement with the relation
`delegate_permission/common.get_login_creds` for your package and signing certificate, served with status 200 (no
redirect) as `application/json`. `include` statements are followed. Else the request fails with a `DataError`
(`CreatePublicKeyCredentialDomException`, `GetPublicKeyCredentialDomException`), "RP ID cannot be validated.", and
apksim's log says which package and SHA-256 the file has to list.

- The relying party ID may not be a public suffix (`com`, `co.uk`, `github.io`): anyone registers under those. Nor an IP
  address.
- The request goes through apksim's network layer: the [network tap](https://apksim.dev/latest/network/) shows it,
  `--network record` and `replay` keep and answer it, and offline or with `--no-network` it fails. When the site cannot
  be reached, a passkey that was made while the site listed the app still signs in, and no new one is made.
- A site that only your computer reaches works with `--network-host RP=ADDR:PORT` and `--network-trust CERT`. A device
  has Google fetch the file, so it needs a public site.
- A file is used again for as long as its server says (`Cache-Control: max-age` or `Expires`, 8 days at most, on the
  app's clock), and for an hour when it says nothing; `no-store` reads it every time. It is kept in memory, so a restart
  of the app reads it anew. What a device shows for each of these cases has not been compared.

**Not simulated:** passkeys on another device (hybrid: a QR code and a phone nearby), which need the other device and
Bluetooth.

### Verifying the ID token

**The ID token of a made-up account is fake** (a [real sign-in](#a-real-google-sign-in)'s is Google's). It carries the
account's claims (`aud` is your web client ID, `iat` and `exp` follow the app's clock) and an RS256 signature made with
apksim's test key, not Google's. **Google's token check, Firebase Auth's `signInWithCredential` and a server that trusts
Google's keys still reject it.** A test server that you configure to trust the test key accepts it, and so does one that
only decodes it, or the Firebase Auth emulator.

The key is made once for each computer and kept in `~/.config/apksim/gms-signin-key.pem` (`$APKSIM_CONFIG_DIR` or
`$XDG_CONFIG_HOME/apksim` when set), a PKCS#8 PEM file with mode 0600. It stays the same across data slots and
`--fresh`, so a server is configured once, and recordings do not contain it. Delete the file to get a new key.

- **Apps that apksim runs on a Mac can read this file**, with or without `--play-services sim`, and could send it
  anywhere. Never let a server that trusts this key be reachable by others, or hold real data.
- **In a container** the key is made inside it, so each `docker run --rm` has a new one, and `gms-jwks` in another
  container prints another. Mount a folder and name it with `APKSIM_CONFIG_DIR`, or take the JWKS from the running
  instance with `gms signin jwks`.
- When an instance cannot read or make the file (a `beam` session, a read-only home), it warns on stderr and signs with
  a temporary key that only its own `gms signin jwks` gives.

The public half, as a JWKS:

```bash
apksim gms-jwks > jwks.json        # no app needed
adb shell apksim gms signin jwks   # or `gms signin jwks` on the control channel
```

The issuer (`iss`) is Google's `https://accounts.google.com`, so that a test server changes only where it takes the
keys from and keeps its other checks. The `kid` is the key's thumbprint, which is none of Google's, so a production
server does not accept a token by mistake. **Configure only test servers this way:** whoever has the key file can sign
a token for any account.

With Python's `google-auth` (and `pyjwt`), serve `jwks.json` over HTTP (`python3 -m http.server --bind 127.0.0.1
8765`) and give its address as the certificates URL. `verify_oauth2_token` has no such parameter, and `verify_token`
does not check the issuer:

```python
from google.auth.transport import requests
from google.oauth2 import id_token

claims = id_token.verify_token(token, requests.Request(), audience=WEB_CLIENT_ID,
                               certs_url="http://127.0.0.1:8765/jwks.json")
assert claims["iss"] == "https://accounts.google.com"
```

Most general JWT libraries take a JWKS URL or file too. **Google's Java and Node libraries mostly do not:**
`GoogleIdTokenVerifier` (google-api-java-client) and Node's `OAuth2Client` expect Google's X.509 certificates, so you
cannot just point them at the JWKS. Configure the public key (its `n` and `e`) directly, or verify with a general JWT
library in the test server. google-auth-library-java's `TokenVerifier.setCertificatesLocation` does take a JWKS.

## Purchases (Play Billing)

The app's Billing Library connects, lists your products, buys them and restores purchases. No money moves, and no
purchase screen is shown. The few cases below that need an answer show a dialog and wait for a button.

```json
{"products": [
  {"id": "coins", "type": "inapp", "price": "0.99", "currency": "USD", "title": "Coins"},
  {"id": "pro", "type": "subs", "price": "4.50", "currency": "EUR", "period": "P1M"}
]}
```

A subscription with one price and period like that has one base plan, `base`. For several base plans, free trials and
introductory prices, list them instead of `price` and `period`:

```json
{"country": "FR", "products": [
  {"id": "pro", "type": "subs", "currency": "EUR", "title": "Pro", "basePlans": [
    {"id": "monthly", "price": "4.50", "period": "P1M", "tags": ["m"], "gracePeriod": "P3D", "offers": [
      {"id": "trial", "tags": ["free"], "eligibility": "new-subscription", "phases": [
        {"price": "0", "period": "P1W"},
        {"price": "0.99", "period": "P1M", "cycles": 2}]}]},
    {"id": "yearly", "price": "39.99", "period": "P1Y"}
  ]}
]}
```

`queryProductDetailsAsync` lists, for each base plan, the offers the account may take and then the plan alone. An offer
token is `apksim.offer.ID` for the short form, `apksim.offer.ID.PLAN` or `apksim.offer.ID.PLAN.OFFER`. A token that
names no plan or offer, or an offer the account may no longer take, ends like a product the store does not have (below).

| Field | Means |
|---|---|
| `country` (beside `products`) | The billing country `getBillingConfigAsync` answers, two capital letters |
| base plan `id`, offer `id` | As in Play Console: `a-z`, `0-9` and `-` |
| base plan `type` | `auto-renewing` (default), `prepaid` or `installments` |
| `price`, `period` | Of each period, ISO 8601 (`P1W`, `P1M`, `P1Y`) |
| `commitmentPayments`, `subsequentCommitmentPayments` | Of an installment plan, paid monthly (`period` `P1M`): the payments the first commitment takes, and those after it (`0`, the default: a month at a time; or the same number again) |
| `tags` | Up to 20 characters each; an offer also has its base plan's |
| `gracePeriod` | `P0D` to `P30D`, `P7D` by default; account hold is 60 days less it (not for `prepaid`) |
| offer `phases` | Before the plan's own price: `price` (`0` is a free trial), `period`, `cycles` (1 by default) |
| offer `eligibility` | `developer` (default: always offered), `new-subscription` (never had this product), `new-app` (never had a subscription of the app), `upgrade:ID` (has subscription `ID` now) |

A `prepaid` plan has no offers. Installment plans are sold only where Play sells them (`BR`, `FR`, `IT`, `ES`): elsewhere
a subscription's other plans are listed, or with none it is unfetched (status 4, no eligible offer). An older client that
buys without an offer token gets the first base plan, without offers.

`--billing` takes such a file (or the JSON itself), and `gms billing product add ID inapp|subs PRICE CURRENCY [TITLE]`
adds one while the app runs. With no products, every query answers "not found". Purchases, added products, enrolled
programs, the billing country and the prices of `gms billing price` are kept in the data slot until `--fresh`, so a later
launch has them without the command. A price set that way applies over `--billing`'s until `gms billing product add`,
`remove` or `clear` of its product, or `--fresh`.

Where `--billing` and an added product have the same ID, a launch sells `--billing`'s; an `add` made while the app runs
replaces it until the app quits (a restart the app makes itself keeps it). `gms billing product remove` and `clear` take products of both kinds off sale and forget
the added ones; `--billing` brings its own back at the next launch.

| Command | Does |
|---|---|
| `gms billing` | Shows the products, the billing country, the enrolled programs, the next outcome and how many are owned |
| `gms billing product add ID inapp\|subs PRICE CURRENCY [TITLE]` | Adds a product, or replaces the one with that ID |
| `gms billing product remove ID`, `gms billing product clear` | Removes one product, or all |
| `gms billing next ok\|cancel\|pending\|error CODE` | Chooses the next purchase's outcome |
| `gms billing purchases` | Lists the purchases, and when each subscription's period ends or it resumes |
| `gms billing complete TOKEN` | Pays a pending purchase |
| `gms billing refund TOKEN`, `gms billing clear` | Removes one purchase, or all with the purchase history |
| `gms billing payment TOKEN grace\|hold\|ok` | Declines a subscription's renewal payment, or settles it |
| `gms billing pause TOKEN P1W`…`P4W`, `P1M`…`P3M` | Pauses a subscription from the end of its period: weeks for a weekly plan, months for longer ones |
| `gms billing resume TOKEN` | Resumes a paused subscription now, or drops a scheduled pause |
| `gms billing published off`, `on` | Whether the app is on Google Play, kept in the data slot (it is until you say otherwise). Off: Play Billing 4.1.0's `queryPurchaseHistoryAsync` answers `ERROR` (6), as two phones did for an unpublished app |
| `gms billing country CC\|default` | Sets the billing country, kept in the data slot; `default` goes back to `--billing`'s or the locale's |
| `gms billing price ID[/PLAN] PRICE [opt-in\|opt-out]` | Changes a [price](#price-changes) |
| `gms billing enroll PROGRAM on\|off` | Puts the app in an [alternative billing or offer program](#alternative-billing-and-external-offers), or takes it out |

`getBillingConfigAsync` answers with the billing country: `gms billing country`'s, else `--billing`'s `country`, else
that of the device's locale (`--locale`, `locale`; `US` if it has none).

A product the store does not sell (an app holding the `ProductDetails` of one you removed) starts the flow as usual,
then the store's error dialog comes up; once closed, the purchases listener gets `ERROR` (6), as measured on a device.

**Several products at once** (one-time products, or a subscription with add-ons) make one purchase that lists them all;
a subscription change replaces the whole purchase. One-time products and subscriptions in one flow are refused
(`DEVELOPER_ERROR`, not compared with a device).

**Older libraries.** Play Billing Library 4 and 5 work too, with what later ones dropped: `querySkuDetailsAsync`,
`queryPurchaseHistoryAsync` (the last purchase of each product, consumed and refunded ones too) and a
`launchBillingFlow` from `SkuDetails`. So do the calls of the old `IInAppBillingService` AIDL that code bound to the
store itself makes (`getSkuDetails`, `getBuyIntent`, `getBuyIntentToReplaceSkus`, `getPurchases`, `consumePurchase`,
`getPurchaseHistory`).

### Subscriptions over time

A subscription follows the app's clock (`clock`, `--clock`), so a test can move months ahead:

- **Renewal.** At the end of its period it renews: first through the offer's phases, then at the plan's own period.
  The purchase keeps its order ID, token and purchase time, and the app is not told (as on a device, it sees it at its
  next query). A month added to January 31 ends February 28, and later months stay on the 28th.
- **Cancel.** A cancelled subscription is owned with `isAutoRenewing()` false until its period ends, then it is gone.
- **Pause.** A scheduled pause starts when the period ends. A paused subscription is left out of `queryPurchasesAsync`
  unless the query includes suspended ones, and then it says `isSuspended()`. It resumes by itself when the pause ends,
  or earlier when resumed; its billing then starts over from that day.
- **Prepaid plans** don't renew: `isAutoRenewing()` is false and they end at their date. Buying a prepaid plan of the
  product again tops it up: a new purchase (new token, order ID and time, not acknowledged) whose period adds to the time
  left. Once per period: no second top-up until the added time begins (`ITEM_ALREADY_OWNED`). They have no management
  actions, pause, or declined payments. A pending top-up (`gms billing next pending`, with `enablePrepaidPlans`) keeps the
  old purchase, with `getPendingPurchaseUpdate()`, until `gms billing complete`.
- **Installment plans** renew each month. Cancelling takes effect at the end of the commitment: until then it is charged
  and served, with `isAutoRenewing()` false, and can be restored. A plan change to another kind of plan of the same
  subscription is refused.
- **Declined payments.** `gms billing payment TOKEN grace` declines the renewal now: the app still sees the
  subscription for the grace period. Then it is on account hold (left out like a paused one) until 60 days after the
  decline, when it expires. `hold` puts it on account hold at once. `ok` (or "Update payment method" in a dialog) pays:
  in the grace period the billing date stays, on account hold it moves to today. A subscription on account hold may be
  bought again, which replaces it.

`launchSubscriptionManagementActionFlow` shows a dialog for `CANCEL`, `RESTORE`, `PAUSE`, `RESUME`, `FIX_PAYMENT`,
`CONFIRM_PRICE_CHANGE` and `CONFIRM_PRICE_STEP_UP`, and `Purchase.getAvailableSubscriptionManagementActions()` lists
those the subscription has now. Done, the flow answers
OK and the purchases listener gets the purchase as it is now (none for one that is gone). Closed without the change, it
answers `USER_CANCELED`. An action the subscription no longer has says it is not available, then answers
`USER_CANCELED` and gives the listener the purchase. Without a product ID the library refuses the flow below billing API
30, and apksim answers 29 as the devices did.

### Price changes

`gms billing price ID PRICE` changes what new purchases pay (`ID/PLAN` for one of several base plans); the price is kept
in the data slot. Subscribers keep their price (Play's legacy cohort) unless you add `opt-in` or `opt-out`, which moves
them, as ending the cohort does in Play Console:

- A **decrease** applies with their next renewal.
- An **opt-in increase** applies with their first renewal 37 days or more after the change, once they accept it
  (`CONFIRM_PRICE_CHANGE`, the in-app message or the subscription center). Not accepted by then, the subscription is
  cancelled and expires.
- An **opt-out increase** applies with their first renewal 30 days or more after, without consent.
- Offer phases keep their prices, an installment commitment keeps its price until it ends, and only the latest change
  applies (back to the current price drops it).

**Price step-up (South Korea).** With the billing country `KR`, moving from an offer's price to a higher one needs consent
(`CONFIRM_PRICE_STEP_UP`, the message or the subscription center), offered in the 30 days before; without it the
subscription ends there. apksim's purchase screen does not ask for it at signup.

### The subscription center

A link to `https://play.google.com/store/account/subscriptions`, opened with `ACTION_VIEW` (with the Play Store's
package or none), shows apksim's subscription screen instead of a browser: the app's subscriptions, or with
`?sku=…&package=…` that one. You can cancel one, resubscribe, resume a paused one, or accept a new price. The app is paused while the
screen is up and resumed after, so one that queries its purchases in `onResume` sees the change.

### Declined subscription payments

While a payment is declined, or a price increase waits to be accepted, `showInAppMessages` brings up a dialog. "Update
payment method" or "Accept new price" answers `SUBSCRIPTION_STATUS_UPDATED` with the purchase token; "Not now" or Back answers `NO_ACTION_NEEDED`.
apksim shows it at every call, where the Play Store limits how often it does.

### Alternative billing and external offers

An app is in none of these programs until you say so, and their calls then answer as they did on devices for an app not
enrolled: `BILLING_UNAVAILABLE`, `ERROR` for billing choice's availability, and for the information dialogs a screen that
ends in `USER_CANCELED` (alternative billing, billing choice) or `ERROR` (external offers). `isFeatureSupported` says OK
for them either way, as on a device: the library answers it from the store's API version alone. The dialogs and the choice
below wait for someone to press a button, as on a device.

| `PROGRAM` of `gms billing enroll` | Simulated once enrolled |
|---|---|
| `alternative-billing-only` | `isAlternativeBillingOnlyAvailableAsync`, the reporting details, and the information dialog (until accepted once) |
| `user-choice-billing` | A client built with `enableUserChoiceBilling` asks "Google Play" or "Alternative billing" at each purchase; the second calls your `UserChoiceBillingListener` |
| `external-offer` | `isExternalOfferAvailableAsync`, the reporting details and information dialog, and the `EXTERNAL_OFFER` billing program |
| `external-content-link` | The `EXTERNAL_CONTENT_LINK` billing program |
| `external-payments` | The `EXTERNAL_PAYMENTS` billing program: a purchase with `developerBillingOptionParams` asks "Google Play" or "Alternative billing"; the second calls your `DeveloperProvidedBillingListener` |
| `billing-choice` | The `BILLING_CHOICE` program with Google Play's choice screen: as above, `getBillingChoiceInfoAsync` and `showBillingProgramInformationDialog` |
| `billing-choice-developer-screen` | The same program where your app draws the choice screen: a purchase shows no choice of its own |

For the billing programs that is `isBillingProgramAvailableAsync`, `createBillingProgramReportingDetailsAsync` and
`launchExternalLink`, whose dialog apksim shows. It opens no browser: a link a device would open is logged. The
enrollment is kept in the data slot until `--fresh`. An external transaction token is `apksim-external.` and a number,
which Google's Play Developer API does not know.

### Signed purchases

Without `--billing-key` the purchase signature is empty, so an app that checks it (`Security.verifyPurchase`) rejects
every purchase. To test that path, make a key pair of your own and give apksim the private half:

```bash
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out billing-test.pem
openssl pkey -in billing-test.pem -pubout -outform DER | openssl base64 -A   # the public key, base64 X.509
apksim --play-services sim --billing products.json --billing-key billing-test.pem app.apk
```

The second command prints the public key in the form of Play Console's licence key. Build your app's **debug** variant
with it, and leave your release variant on the real one, for example:

```kotlin
// build.gradle.kts
android {
  buildFeatures { buildConfig = true }
  buildTypes {
    debug { buildConfigField("String", "BILLING_PUBLIC_KEY", "\"MIIBIjANBgkqh...\"") }
    release { buildConfigField("String", "BILLING_PUBLIC_KEY", "\"(Play Console's licence key)\"") }
  }
}
```

apksim then signs each purchase's `originalJson` with SHA1withRSA, as Play does. Use a key made for testing, never one
that signs anything real:

- **Where to keep it.** On a Mac the sandbox does not let an instance read `~/Documents`, `~/Desktop`, `~/.config`,
  `~/.ssh` and other private folders (also `~/.aws`, `~/.gnupg`, and the Keychains, Cookies, Google and Firefox folders
  of `~/Library`). apksim refuses a key kept there: move it to another folder.
- **The app can read it.** The app runs in apksim's process, so it can learn the path and read the file.
- **What keeps it.** apksim only reads the file and writes the key nowhere. Recordings and a test bundle's `repro.sh`
  hold neither the key nor its path, so give `--billing-key` to `apksim replay` again if the replayed app checks
  signatures, and add it to `repro.sh`. The path alone can show elsewhere: in a failed test's `failure.txt` (when the
  key does not load), in a native crash report (`hs_err_pid*.log` holds the command line), in what
  `scripts/pr-evidence.py` writes about the options it was given, and in `ps` while apksim runs.

**Nothing here is Play's signature.** An app or server that verifies with your Play Console licence key rejects the
purchase, with or without `--billing-key`, and the Google Play Developer API does not know its token. A real payment,
purchase or refund cannot be tested here.

**Values compared with devices** (two devices with an unpublished test app enrolled in nothing): the billing API version
29 and `isBillingSupported`'s answers, every `FeatureType` (the unpublished ones too), the alternative billing and
external offer calls and `isBillingProgramAvailableAsync` of an app not enrolled, billing choice's information dialog,
`acknowledgePurchase` and `consumeAsync` of an unknown token (`DEVELOPER_ERROR`), no in-app message without a declined
payment, and a product the store does not have (`ERROR`; the app being unpublished, a published app's missing product may
be answered differently). The devices answered Play Billing 4.1.0's `queryPurchaseHistoryAsync` with `ERROR` (6) for the
unpublished app; apksim answers OK and the history, and `ERROR` after `gms billing published off`.

**Not compared with a device:** `launchExternalLink`, `createBillingProgramReportingDetailsAsync` and billing choice's
other calls of an app not enrolled, everything of an enrolled app, offers and their eligibility, declined payments and their
message, the lifecycle of a subscription and its management actions, price changes, prepaid and installment plans, the
subscription center, purchases of several products, and the other calls of the old libraries.

**Not simulated:** the replacement mode of a subscription change (every change applies at once and its period starts
then, so keeping the renewal date or `DEFERRED` behaves differently), the refund of a purchase not acknowledged within
three days, gift codes and multi-quantity
subscriptions (the library has no published call for either), developer-side calls of the Google Play Developer API
(revocation, deferral), and real-time developer notifications.

## Play Integrity

`IntegrityManager.requestIntegrityToken` (classic) and `StandardIntegrityManager` (`prepareIntegrityToken`, then
`request`) answer, with no setup: no cloud project is contacted, and any cloud project number is taken.

**No real verdict can be passed or tested.** The token is `apksim-test.` followed by base64url JSON in the clear: nothing
is signed or encrypted, and your server's call to Google's `decodeIntegrityToken` always fails on it. To test what your
server does with a verdict, have its test build read this JSON instead. Never accept such a token in production: anyone
can write one. The app gets the token as it would a real one and may send it on to its real server or to an SDK such as
Firebase App Check, where it is rejected.

The JSON has the shape of the payload Google decodes a token to. With nothing set it is:

```json
{"requestDetails": {"requestPackageName": "com.example.app", "nonce": "…", "timestampMillis": "1767225600000"},
 "appIntegrity": {"appRecognitionVerdict": "PLAY_RECOGNIZED", "packageName": "com.example.app",
                  "versionCode": "42", "certificateSha256Digest": ["…"]},
 "deviceIntegrity": {"deviceRecognitionVerdict": ["MEETS_DEVICE_INTEGRITY"]},
 "accountDetails": {"appLicensingVerdict": "LICENSED"}}
```

A classic request's token has `nonce`, in base64url with padding. Whether a real payload pads it has not been compared, so
have your server compare the nonce's decoded bytes, not the string. A standard request's token has `requestHash` instead,
left out when the app set none. `appIntegrity`'s package, version code and certificate digest (SHA-256, base64url without padding)
are those of the APK you run; as Google documents, all three are left out only with `UNEVALUATED`.

| Command | Does |
|---|---|
| `gms integrity` | Shows the verdicts, what is opted in, the next answers and the last request |
| `gms integrity verdict NAME=VALUE …` | Sets verdicts; one left out keeps what it was |
| `gms integrity optin NAME=on\|off …` | Puts an optional verdict in the tokens, or takes it out (`all` for every one) |
| `gms integrity next error CODE` | Fails the next request with this `IntegrityErrorCode` or `StandardIntegrityErrorCode` (`-3`, `-8`, `-100`…) |
| `gms integrity next dialog RESULT` | Ends the next dialog without showing it: `successful`, `cancelled`, `failed` or `unavailable` |
| `gms integrity next ok` | Takes both `next` answers back |
| `gms integrity expire` | Expires the standard token providers prepared so far |

| Verdict | Values | Default |
|---|---|---|
| `device` | `none`, or labels with commas: `MEETS_BASIC_INTEGRITY`, `MEETS_DEVICE_INTEGRITY`, `MEETS_STRONG_INTEGRITY`, `MEETS_VIRTUAL_INTEGRITY` | `MEETS_DEVICE_INTEGRITY` |
| `app` | `PLAY_RECOGNIZED`, `UNRECOGNIZED_VERSION`, `UNEVALUATED` | `PLAY_RECOGNIZED` |
| `licensing` | `LICENSED`, `UNLICENSED`, `UNEVALUATED` | `LICENSED` |
| `sdk` (`deviceAttributes.sdkVersion`) | a number, `current` (the running app's `SDK_INT`), `none` (not evaluated: `{}`) | `current` |
| `recent` (`recentDeviceActivity`) | `LEVEL_1` to `LEVEL_4`, `UNEVALUATED` | `LEVEL_1` |
| `recall` (`deviceRecall`) | the three bits, as `101`; `none` (not available) | `000` |
| `access` (`appAccessRiskVerdict`) | `none` (not evaluated: `{}`), or `appsDetected` values with commas: `KNOWN_INSTALLED`, `UNKNOWN_CAPTURING`, … | `KNOWN_INSTALLED` |
| `protect` (`playProtectVerdict`) | `NO_ISSUES`, `NO_DATA`, `POSSIBLE_RISK`, `MEDIUM_RISK`, `HIGH_RISK`, `UNEVALUATED` | `NO_ISSUES` |
| `location` (`locationSpoofingRiskVerdict`) | `none` (left out), or values with commas: `LOW_`, `MEDIUM_` or `HIGH_RISK_` + `DEVICE` or `NETWORK` | `LOW_RISK_DEVICE,LOW_RISK_NETWORK` |
| `account` (`accountActivity.activityLevel`) | `UNEVALUATED`, `UNUSUAL`, `UNKNOWN`, `TYPICAL_BASIC`, `TYPICAL_STRONG` | `TYPICAL_BASIC` |

A recall bit's write date is the month (UTC, on the app's clock) in which `recall` last set it.

**Optional verdicts** are off at first, as in Play Console, and a token has none of them until opted in:

| `optin` name | Adds |
|---|---|
| `labels` | `MEETS_BASIC_INTEGRITY` and `MEETS_STRONG_INTEGRITY` to the device's labels |
| `attributes` | `deviceIntegrity.deviceAttributes` |
| `recent` | `deviceIntegrity.recentDeviceActivity` |
| `recall` | `deviceIntegrity.deviceRecall` |
| `access` | `environmentDetails.appAccessRiskVerdict` |
| `protect` | `environmentDetails.playProtectVerdict` |
| `location` | `environmentDetails.locationSpoofingRiskVerdict` |
| `account` | `accountDetails.accountActivity` (Google restricts who gets it) |
| `testing` | `testingDetails` (`{"isTestingResponse": true}`, as Play Console's test responses have) |

A standard request with `setVerdictOptOut` for app access risk gets `appAccessRiskVerdict: {}`.

**Rules between verdicts.** A token follows the ones Google documents, whatever you set; `sdk` is the device's version
they go by (the running app's with `current` or `none`):

- From Android 13 (`sdk` 33), `MEETS_STRONG_INTEGRITY` requires `MEETS_DEVICE_INTEGRITY`, which is added with it.
- From Android 13, an app that is not `LICENSED` gets no `BASIC` or `STRONG` label.
- App access risk requires Android 6: below, `appAccessRiskVerdict` is `{}`.
- With `app=UNEVALUATED`, `appIntegrity` has the verdict alone.

Other combinations are given as set. Google's documentation says some verdicts *can* be unevaluated (an untrusted
device, an unrecognized version) without saying when they are, so apksim leaves those to you.

**Remediation dialogs** (`showDialog`, on a token or on a remediable exception) show a stand-in dialog on your screen,
with the dialog's name and three buttons: **Get license**, **Close all** or **Fix** (`DIALOG_SUCCESSFUL`), **Cancel**
(`DIALOG_CANCELLED`, as is the back key) and **Fail** (`DIALOG_FAILED`). `tap-text` presses them. `next dialog` picks the
result beforehand. A successful dialog changes the verdicts, as Google's remediation guide describes:

| Dialog | After success |
|---|---|
| `GET_LICENSED` | `licensing=LICENSED app=PLAY_RECOGNIZED` |
| `CLOSE_UNKNOWN_ACCESS_RISK` | no `UNKNOWN_CAPTURING` or `UNKNOWN_CONTROLLING` in `access` (`UNKNOWN_INSTALLED` stays) |
| `CLOSE_ALL_ACCESS_RISK` | the same for `KNOWN_` and `UNKNOWN_` |
| `GET_INTEGRITY` | as `GET_LICENSED`, and the device meets `DEVICE` |
| `GET_STRONG_INTEGRITY` | as `GET_INTEGRITY`, the device also meets `STRONG`, and `protect=NO_ISSUES` |

The next classic request has the new verdicts. Google's guide says to prepare a standard token provider again for a fresh
verdict, so one prepared before the dialog keeps the old ones (not compared with a device): call `prepareIntegrityToken`
again. (`gms integrity verdict` changes every provider's.) As in the library, a token or exception shows one dialog, and
only `-3`, `-6` and `-15` (`next error`) are remediable, for the two `GET_…INTEGRITY` dialogs.

`next error` answers one request: a classic one, a prepare or a standard one, whichever comes first. So to fail a standard
`request`, give it after the prepare. It takes either API's code and does not check which one the request belongs to, so
give one the next request's API defines: `-17` is `CLIENT_TRANSIENT_ERROR` in `IntegrityErrorCode` (classic) but
`REQUEST_HASH_TOO_LONG` in `StandardIntegrityErrorCode`, `-4`, `-10`, `-11` and `-13` are classic only, and `-18` and
`-19` standard only.

A classic nonce is 16 to 500 bytes, counted after base64 decoding (`-10` below, `-11` above), and a request hash at most
500 bytes of UTF-8 (`-17`), both as two Android 16 phones answered. The library's own error messages say "less than 500".

A standard token provider expires 24 hours after its prepare, on the app's clock (`clock`, `--clock`), or with `expire`:
its requests then fail with `INTEGRITY_TOKEN_PROVIDER_INVALID` (`-19`). Google publishes no lifetime, so the 24 hours are
apksim's. Everything `gms integrity` sets lasts until the app quits (not only restarts itself).

A request the app makes as it starts, before your command arrives, gets the defaults: no launch option or saved option
sets a verdict. Set it, then `restart`, which starts the activities again and keeps what you set (`Application.onCreate`
does not run again). An instrumented test runs `apksim gms …` before it starts the activity.

## Advertising ID

`AdvertisingIdClient.getAdvertisingIdInfo` (`play-services-ads-identifier`) gives an ID that stays for the data slot:
`--fresh` or a new slot gives another. An instrumented test run has the same one every time.

| Command | Does |
|---|---|
| `gms adsid` | Shows the ID, the setting and what the app gets |
| `gms adsid reset` | A new ID, as resetting it in the device's settings does |
| `gms adsid limit on`, `limit off` | Limits ad tracking: the app gets `00000000-0000-0000-0000-000000000000` and `isLimitAdTrackingEnabled()` is true |

An app that targets Android 13 or later without the `com.google.android.gms.permission.AD_ID` permission also gets
zeros, as on a device (the library's manifest declares it for you unless you remove it).

`androidx.ads.identifier` asks for a separate "AndroidX provider". The two phones compared offer none, and so does
apksim by default: `isAdvertisingIdProviderAvailable` is false and `getAdvertisingIdInfo` fails with
`AdvertisingIdNotAvailableException`. `gms adsid provider on` gives the device one, which answers the same ID and limit
setting, to try the code your app has for a device that has one; `provider off` takes it away. It is kept in the data
slot.

## Analytics

Firebase Analytics keeps working without Play services on a device, by uploading from the app itself; with the stand-in
it hands what it collects to Play services' measurement service, as on a phone, and apksim keeps it. **Nothing is sent
to Google.** (The library may still make requests of its own, such as fetching its configuration, as any traffic of
your app.) Without `--play-services sim` nothing changes: the library finds no Play services.

| Command | Does |
|---|---|
| `gms analytics` | Whether collection is on, the consent state (`ad_storage`, `analytics_storage`, `ad_user_data`, `ad_personalization`: `granted`, `denied` or `unset`), the app instance ID, the user ID, the user properties and how many events there are |
| `gms analytics events [N]` | The newest N events (20) as one line of JSON, with their parameters, items included, under DebugView's names |
| `gms analytics clear` | Forgets the events |

Each event and change is also printed as it arrives, with its values (`[apksim] gms: analytics: …`). The events (the
newest 1,000), the properties and the instance ID are kept in the data slot; an instrumented test keeps none. A flight
recording takes the instance ID and consent only, not the events or user properties. `resetAnalyticsData()` removes the
user ID, properties and default event parameters and gives a new instance ID. Default event parameters are added to the
events that follow. The library collects events on its own threads, so `gms analytics` may lag a call by a moment.

**Not compared with a device:** all of it. In particular Play services there also decides what to upload and when,
applies conditional user properties and server settings, and builds DebugView; apksim does none of that.

## SafetyNet

Google has turned attestation and reCAPTCHA down, and for those two the stand-in answers as a device does now, not as
SafetyNet once did.

| `SafetyNetClient` | Answer |
|---|---|
| `attest` | `ApiException` 7 (`NETWORK_ERROR`), as Google announced for the shutdown of January 2025 |
| `verifyWithRecaptcha` | `ApiException` 7: the service shut down in 2025; which code a device gives has not been compared |
| `isVerifyAppsEnabled`, `enableVerifyApps` | Enabled; with `gms safetynet verifyapps off`, not enabled (no consent dialog is shown) |
| `listHarmfulApps` | No apps, or the ones you add; `ApiException` 12005 with Verify Apps off |
| `initSafeBrowsing` | Succeeds |
| `shutdownSafeBrowsing` | Nothing comes back, as on a device: the library never completes its `Task` |
| `lookupUri` | `ApiException` 12001 (`SAFE_BROWSING_MISSING_API_KEY`) without a key in the call or the manifest, 12009 (`SAFE_BROWSING_API_NOT_INITIALIZED`) without `initSafeBrowsing`, else 12002 (`SAFE_BROWSING_API_NOT_AVAILABLE`). Google has not turned Safe Browsing down: a device looks the address up, but nothing here reaches Google, so the lookup fails |

| Command | Does |
|---|---|
| `gms safetynet` | Shows the settings and the last request |
| `gms safetynet verifyapps on`, `off` | Whether Verify Apps is on (it is until you say otherwise) |
| `gms safetynet harmful add PACKAGE CATEGORY` | Adds an app `listHarmfulApps` reports, with a `VerifyAppsConstants` category (1 to 21) |
| `gms safetynet harmful clear` | Removes them |

To move off SafetyNet, see [Play Integrity](#play-integrity).

## Wear OS watch

With the switch on, the Wearable API is there, as on a phone that has no watch: `getConnectedNodes` is empty,
`getLocalNode` is the phone, data items the app puts are stored, and a message has nobody to go to
(`TARGET_NODE_NOT_CONNECTED`). `gms wear` connects a virtual watch and plays its side:

```bash
python3 scripts/drive.py 7400 'gms wear connect Pixel Watch' 'gms wear capability add watch_app' \
  'gms wear message /ping hello' 'gms wear put /steps {"steps":1200}' 'gms wear messages'
```

| Command | What the watch does |
|---|---|
| `gms wear` | Shows the watch, both nodes' capabilities, the number of data items, listeners and open channels |
| `gms wear connect [NAME]`, `disconnect` | Comes into range, or leaves (its capabilities and channels with it) |
| `gms wear capability add\|remove NAME` | Advertises a capability |
| `gms wear message PATH [TEXT]` | Sends a message (`MessageClient`); `hex:…` in place of the text sends those bytes |
| `gms wear request PATH [TEXT]` | Sends a request (`sendRequest`); the app's answer appears in `gms wear messages` |
| `gms wear put PATH JSON\|TEXT` | Puts a data item of its own: a JSON object becomes a `DataMap`, anything else is the item's bytes |
| `gms wear delete PATH`, `data [PATH]` | Deletes the items of a path, whoever put them, or prints them as JSON |
| `gms wear asset PATH KEY FILE` | Writes an item's asset to a file |
| `gms wear messages [clear]` | What the app sent the watch, oldest first (the last 100) |
| `gms wear channel open PATH` | Opens a channel (`ChannelClient`); it prints the channel's id, such as `ch1` |
| `gms wear channel send ID TEXT`, `end ID`, `close ID [CODE]` | Sends bytes, ends its stream, or closes the channel with the app's error code |
| `gms wear channel list` | Every channel, what the app wrote to it and how it closed |

In `put`'s JSON a number is an `int`, or a `double` with a decimal point; `true`, strings, nested objects (`DataMap`) and
arrays of strings, ints, objects or `null` (`ArrayList`) map as they read. A flight recording keeps the bytes of an
`$assetFile`, not its path. The other types are written as
`{"$long": 5}`, `{"$float": 1.5}`, `{"$byte": -1}`, `{"$bytes": "0102"}`, `{"$strings": [..]}`, `{"$longs": [..]}`,
`{"$floats": [..]}`, and an asset as `{"$asset": "text"}`, `{"$assetHex": "…"}` or `{"$assetFile": "/path"}`. The
command line's words are joined with one space: write `\u0020` for another inside a JSON string.

The app sees what a device's apps do: the listeners it added with `addListener`, `addRpcService` and
`registerChannelCallback`, and the services of its manifest whose intent filters match
(`com.google.android.gms.wearable.MESSAGE_RECEIVED` and the others, with `wear://` paths), which are started for the
event. The capabilities the watch sees are the app's `android_wear_capabilities` (`res/values/wear.xml`) and those it
added. A request takes one answer: an added `RpcService` for the path, else a service's `onRequest`. The watch
answers none of the app's requests (`UNSUPPORTED_BY_TARGET`). Data items, the added capabilities and the phone's node id
are kept in the data slot; the watch is disconnected again at the next launch, and listeners and channels end with the
process. Each instrumented test starts with no watch and no items.

On a watch (`--device watch`), the same commands play the phone: the virtual node is the other end, whichever it is.
Two instances are not connected to each other. None of this was compared with a device (there was no watch), so it
follows the library's contract and Google's documentation.

## Tests, browser sessions and recordings

- **Determinism.** Apart from `--fcm real` and `--google-account oauth`, the account's ID follows from its email, access
  tokens and server auth codes from what was asked, and order IDs and purchase tokens from the order of purchases. A
  passkey's `assetlinks.json` is read from the site, so its answer is what the site says (or what a recording replays). A
  local token stays the same only while the install does, and the advertising ID while the data slot does: `--fresh` or a
  new data slot gives another, as it does the Wear node ids. Passkeys are new keys each time one is registered. Times follow the app's clock, which is
  the computer's unless `--clock` sets it.
- **Instrumented tests** (`--instrument`) take the same options, and a test can run `gms` commands through
  `UiAutomation.executeShellCommand("apksim gms …")`. Every test starts with an empty stand-in. Sign-in and purchases
  give their results as in a running instance: the app's `onActivityResult`, `ActivityResultLauncher` or purchases
  listener gets them once the test lets the main thread run (Espresso, `ActivityScenario`, a sleep or a latch). A
  result the test hands the app itself for the `GoogleSignIn` screen would come on top of the stand-in's: say
  `gms signin next wait` first, or stub the screen with Espresso Intents. Stubs do not catch the Play Store's purchase
  screen, on a device either: it is started from an `IntentSender`, which never reaches `Instrumentation`. To replace a
  purchase, stub the start of the Billing Library's `ProxyBillingActivity`. The stand-in's dialogs are windows of the app: a test presses their
  buttons as it presses the app's.
- **`apksim serve` and `apksim beam`** accept `--play-services`, `--google-account`, `--fcm` and `--billing` as an app's
  launch options (a catalog line, a URL add or a beam start), not `--billing-key`, with three differences from the
  command line:
  - `--google-account` takes an email or `none`, not `oauth`: the browser would open on the server's computer.
  - `--fcm` takes `off` or `local`. `real` is refused: every session has its own data slot, so each one would register
    another device with Google and keep a connection to its push servers.
  - `--billing` takes the JSON itself, never a file, since a path would name a file on the server. It is one line of at
    most 16,384 characters. A catalog line is split at spaces, so write it there without any (`\u0020` stands for one
    inside a title). A product that cannot be sold is refused as the app is added.

  A session's own tab may send `gms` commands over its socket and is answered `r gms: …`: `gms`, `gms fcm`,
  `gms fcm mode off|local`, `gms fcm forget-device`, and the `gms signin …`, `gms billing …`, `gms integrity …`,
  `gms activity …`, `gms sleep …`, `gms location …`, `gms adsid …`, `gms analytics …`, `gms safetynet …`,
  `gms wear …` and `gms availability …` commands above. `gms fcm mode real`, `connect` and `disconnect` are refused, as
  are `gms wear asset` and a `gms wear put` that reads a file (`$assetFile`, or a backslash in its JSON), a view-only
  link sends nothing, and a session on a
  real device has no stand-in. A tab cannot send `location`, so it cannot turn location off.

  A tab can also send `push …` (answered `r push: …`), with or without the stand-in, so `--fcm local` can be tried there
  in full. A view-only link sends nothing, and a session on a real device refuses it.

  The page of a session with the stand-in on has a **Play services** panel for these commands: the account and the next
  sign-in, the products (adding and removing them), the next purchase, completing and refunding purchases, the token, push messages,
  the Integrity verdict and the activity
  (docs/serve.md "Play services panel").
- **MCP** sessions accept `--play-services`, `--google-account`, `--fcm` and `--billing`, narrowed as for serve (an
  email or `none`, not `oauth`; `off` or `local`; the products as JSON, never a file), not `--billing-key`, and run
  `gms` commands with the `device` tool (`gms fcm mode local`, `gms billing product add …`, `gms wear message …`; not
  `gms wear asset`, nor a put that reads a file).
- **Replays** restore the options: a recording made with `--play-services sim` keeps it, the `--fcm` mode,
  `--google-account` and the products of `--billing` (their content, not the file's path), and `apksim replay` launches
  with them. `--google-account oauth` is not restored: a replay asks Google for nothing. An option you give to `replay`
  wins over the recorded one; [saved options](saved-options.md) do not change these. The account's email is in the
  recording, so use a made-up one. `--fcm real` is replayed as `--fcm local`, with
  a line saying so, and the app then sees the current Play services version rather than the older one `--fcm real`
  reports; with `--live-network` it is not restored, so add `--fcm real` if you mean to register with Google
  again (the recording does not carry the registration). `--billing-key` is not recorded: give it to `replay` again if
  the app checks signatures. Purchases, products added with `gms billing product add`, programs enrolled with
  `gms billing enroll`, the billing country and prices of `gms billing country` and `price`, and the account chosen with
  `gms signin account` are in the data slot, which the recording carries (a recorded `--google-account` wins over that
  account). So is what the [advertising ID](#advertising-id) is made from, a random seed and the number of resets: the
  replay's app gets the recorded ID, and whoever has the recording can work out the IDs the app had. Use `--fresh` or
  another data slot afterwards to part the two. So is what Play services held in memory at the point the replay starts,
  as an app's restart keeps it: `gms activity routes`, a `gms signin next`, `gms signin consent`, `gms billing next` or `gms location next` not
  used yet, the security key connected, the `gms integrity` verdict, opt-ins, next error and next dialog, what
  `gms safetynet` set, the `gms activity`, `gms availability`, a removal or replacement of one of `--billing`'s products,
  the connected virtual watch with its capabilities and what it received,
  and the geofences (with the side of each the app was last told), `PendingIntent` location updates, activity
  recognition and sleep requests and mock mode the app had set up. What an option you give `replay` says goes over these.
  Not restored: listeners and callbacks, which the app registers again as after a restart, open Wear channels (a `gms
  wear channel send` to one opened before the replay's start fails), the simulated location itself
  (give `replay` a `--location`; later `location` commands are replayed), and a registration whose intent holds a
  `Binder` or another `PendingIntent` in its extras. Google's location library tells Play services to leave mock mode
  only if it turned it on in the same process, so in a replay `setMockMode(false)` does nothing to a restored mock mode
  until the app has called `setMockMode(true)` again.
- **Analytics** events and user properties (the user ID among them) are not in a recording, only the app instance ID
  and consent. The `PendingIntent`s of the app's registrations are, with their extras.
- **Saved passwords and passkeys** are not in a recording. A replay that reads one saved before the recording's start
  finds no credential. A `gms signin password add` in a recording keeps the ID, not the password.

## Google's own Play services (`--play-services real`)

A separate, experimental mode: instead of a stand-in, Google's own APKs run in apksim as apps, from a set you take off
your own device. Nothing here is simulated, so what they do reaches Google: check-in registers this simulator as a new
Android device, and a sign-in signs your account in on it. So far Google Play services starts, checks in and gets a GSF
ID, and shows Google's sign-in screen, where the address and password are accepted. A sign-in completes and stays across restarts.
With `scripts/gms-real-run.py GAPPS APP.apk`, which runs the Services Framework, Play services, the Play Store and your
app each in an instance of its own, headless, `BillingClient` connects to the real Play Store, and `queryPurchases` and
`queryProductDetails` are answered by Google. A PendingIntent now reaches another app, which the Play Store's purchase
sheet needs, but **the real purchase sheet has not been tried**: that takes an app with a product in a Play Console and
a license tester, and a developer account can make a product only with a Payments merchant account. Some apps refuse to
run on apksim because of their own integrity checks.

What did not work when last tried (2026-12-25): Google refused one sign-in attempt on a newly registered device with
"This browser or app may not be secure" (an earlier build's sign-in had passed); a Play Integrity request ends in error
-100 with no token; and a Google Map loads and accepts its key but draws no tiles: Play services gives the legacy
renderer, which needs OpenGL ES 1 (internals/play-services-real.md "Open").

Take the APKs off your device (`adb shell pm path PACKAGE` lists each package's files; `adb pull` them into a folder
named for the package): `com.google.android.gms`, `com.google.android.gsf` and `com.android.vending`. Never commit or
share them. Then, once:

```bash
scripts/gms-real-setup.py   # the org.apache.http.legacy library a device has (AOSP's, from Maven Central)
```

Run it again when a launch says the library is missing: an apksim update that changes how it is made changes its file
name.

and start Play services (a window; `--headless` works for the checks):

```bash
apksim --play-services real --no-activity --control 7400 \
  --peer gapps/com.google.android.gsf/GoogleServicesFramework.apk gapps/com.google.android.gms
```

`gms id` (over the control channel) prints the GSF ID once check-in has succeeded, a few seconds after start. An
uncertified device's account sign-in needs that ID registered at <https://www.google.com/android/uncertified>. `gms
signin` opens Google's sign-in screen, where you type your own password. The registration is for this data slot: keep
it (`--fresh` starts a new device, which needs its own ID and registration).

What real mode keeps (the registered device and the signed-in account) is outside the checkout, in
`~/Library/Application Support/apksim/cache` (Linux: `~/.local/state/apksim/cache`). Keep it: `--fresh` or deleting it
registers a new device with Google. Accounts are stored in `real-accounts.json` there, readable by you only; it holds
the account's tokens, so treat it as a password. Through `AccountManager`,
only Google's own apps reach a Google account's password and tokens, as on a device. That is no sandbox: an app runs as
you and could open the file itself, so run only apps you trust with your account beside Google's. `--instrument` is not
allowed in this mode.

Play services, the Play Store and the Services Framework are never recorded here (`--rec`, the `rec` command,
`--network record`): a recording is a file you hand to others, and theirs would hold the device's registration and your
session. Your app's own instance can be recorded; check what it kept of your account before you share that.

## When to use a device

Keep a real device, or an emulator with Google Play, for anything whose answer has to come from Google: a purchase,
Play Integrity, or a map (or run the map with `--engine droidsim`). For a sign-in your production server verifies, you
can try [`--google-account oauth`](#a-real-google-sign-in).

