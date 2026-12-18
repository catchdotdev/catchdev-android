# CatchDev — Android SDK

Shake-to-report **user feedback** for Android apps, by [catch.dev](https://catch.dev).

Your users shake their device → a screen appears with a screenshot of what they're
looking at → they annotate it and add a note → it lands in your catch.dev dashboard under
**App → Feedback**.

- 📸 Automatic screenshot capture on shake (PixelCopy)
- ✏️ On-image annotation (custom drawing view)
- 💬 A short message + optional user identity
- 🪶 Dependency-light — Kotlin + Android **Views** (no Jetpack Compose forced on you), zero
  third-party HTTP library
- 🧩 Kotlin & Java

> **Scope:** v1 is **user feedback only** — it is *not* a crash reporter. Android 7 (API 24)+.

## Installation

The SDK is on **Maven Central**. Android projects include `mavenCentral()` in their
repositories by default, so the dependency is the only line to add:

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("dev.catch:catchdev-android:0.2.8")
}
```

The library is `dev.catch:catchdev-android` and its package is `dev.catchdev`: import
`dev.catchdev.CatchDev`. What each version changed is in [CHANGELOG.md](CHANGELOG.md).

## Quick start

Get your **App access key** from the catch.dev dashboard (**App → API Keys**), then start
the SDK once at launch (ideally in your `Application`).

**Kotlin**

```kotlin
import dev.catchdev.CatchDev

class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CatchDev.start(this, "ck_your_key")
    }
}
```

**Java**

```java
import dev.catchdev.CatchDev;

CatchDev.start(this, "ck_your_key");
```

That's it — shake the device to open the reporter. (On an emulator, use **Extended
controls → Virtual sensors**, or call `CatchDev.presentReporter()` from a button.)

### Endpoint

`start` takes an optional endpoint, for a self-hosted or local backend:

```kotlin
CatchDev.start(this, "ck_your_key", "https://feedback.example.com")
```

It must be an `https://` URL. Plain `http://` is accepted only for a backend on your own
machine: `localhost`, `127.0.0.1`, `[::1]`, and `10.0.2.2`, the emulator's name for the machine
it runs on. (Android itself blocks cleartext traffic by default, so a debug build also needs a
network security config that permits it for that host. On a physical device, run
`adb reverse tcp:4000 tcp:4000` and use `http://localhost:4000`.)

Any other endpoint is refused: `start` logs an error (logcat tag `CatchDev`), the SDK stays
stopped, and nothing is sent. Leave the endpoint out, or pass null or a blank string, for the
default.

## API

```kotlin
CatchDev.start(context, apiKey)                 // + optional https endpoint for self-hosted/local
CatchDev.setUser(id)                            // who is using the app: your own id for them
CatchDev.setUser(id, email)                     // the same, with an address to answer
CatchDev.reset()                                // on sign-out: forget the user, delete queued reports
CatchDev.setScreen("Cart")                      // name the screen that is showing: see Screen names
CatchDev.traceparent()                          // a traceparent header for your own requests: see Traces
CatchDev.setMetadata(mapOf("plan" to "pro"))    // custom key/values
CatchDev.setEnvironment("production")           // tag the environment
CatchDev.isShakeToReportEnabled = false         // disable the shake trigger
CatchDev.isShakeHintEnabled = false             // no "Shake to Report" hint: see The shake hint
CatchDev.shakeHintIntervalDays = 30             // show the hint at most once in 30 days (default 7)

// The areas offered by the reporter's "Area" picker. Defaults to
// CatchDev.DEFAULT_AREAS (Login / Payments / Performance / Other). The picker is a
// scrolling wheel, so a long list is fine. Area stays optional — the wheel has a
// "None" row. Set an empty list to hide the Area field entirely.
CatchDev.areas = listOf("Checkout", "Search", "Profile", "Notifications")
CatchDev.isAutomaticBreadcrumbsEnabled = false  // record only the screens you name
CatchDev.isNetworkCaptureEnabled = true         // include failed requests you record
CatchDev.reporterAppearance = ReporterAppearance.DARK  // the reporter follows the app's dark mode; this sets it
CatchDev.isDebugLoggingEnabled = true           // logcat diagnostics (tag: CatchDev)
CatchDev.setOnFeedbackSentListener { ok, id, error -> }  // delivery callback: set it before start
CatchDev.presentReporter()                      // open the reporter manually
```

The full options reference, including a failed-request recorder for OkHttp:
[catch.dev/docs/android](https://catch.dev/docs/android#_4-options).

## The shake hint

People don't know that they can shake your app. So the SDK tells them: a small pill with a little
phone beside the words **Shake** and **Report** slides into the bottom corner of the screen about a
second after a screen of your app resumes, when the hint is due. The phone shakes, a report sheet
comes up on its screen, and after 4.7 seconds in all the pill slides out. It is on by default, and
needs no code.

**It is a notice, not a button.** For those few seconds it is drawn over the bottom end corner
of your screen (bottom right; bottom left in a right-to-left language), 16 dp in from the side and
12 dp above the navigation bar, the keyboard, or a bottom bar of yours (a `BottomNavigationView`, a
`BottomAppBar` or a toolbar at the bottom; a bar drawn by Compose is not seen), but it takes no touch: a tap there reaches your view
under it, such as a bottom bar's last tab, and opens nothing. It never takes the focus, so a
keyboard's Tab and a D-pad pass it by. If that corner holds something people need to see the
moment a screen opens, make the hint rarer or turn it off:

```kotlin
CatchDev.isShakeHintEnabled = false     // never show it
CatchDev.shakeHintIntervalDays = 30     // at most once in 30 days; the default is 7
```

- **How often.** At most once in `shakeHintIntervalDays` days, counted on the device from the last
  time it showed. `0` shows it at every launch of the app: once per process, and not again when
  the app comes back to the front. A negative value is `0`.
- **How it looks.** A pill 92 by 36 dp at every font size, dark on a light screen and light on a
  dark one, as [`reporterAppearance`](#api) says. Turn it off for every install at once in the
  catch.dev dashboard, under your app's **Settings**. (Versions before 0.2.7 also used a corner
  radius and colours set there. This version draws its own look, and ignores them.) With
  animations turned off on the device (Settings, Accessibility, Remove animations), nothing moves:
  the pill fades in and out.
- **When it shows.** The SDK looks each time one of your activities resumes, a second after it.
  It does not show while the activity's window lacks the focus, as it does while a dialog is over
  it (one you show in `onResume` for consent or a rating, say), or the notification shade is
  pulled down: it comes a second after the window has the focus again.
- **When it counts as shown.** Once it has been in place for a second with its window focused, or
  when the reporter was opened while it showed. A hint that its screen took away sooner (a splash
  screen that moves on, a turn of the phone), or that a dialog came over, comes up again on the
  next screen or once the dialog is gone, at most three times in one run of the app.
- **Its words.** Two string resources are drawn, `catchdev_shake_hint_shake` ("Shake") over
  `catchdev_shake_hint_report` ("Report"), and a screen reader says `catchdev_shake_hint` ("Shake
  to report"). To change them, or to translate them, give strings of the same names in your app's
  resources, such as `<string name="catchdev_shake_hint_report">Help</string>` in
  `res/values/strings.xml` and in each `values-<language>` folder you have. An app that translated
  `catchdev_shake_hint` before 0.2.7 adds the two new strings too, or the pill is drawn in English. Each drawn word has
  45 dp, and a longer one is drawn narrower to fit: keep each to one short word.
- **What it fetches.** The SDK reads those settings with one small request
  (`GET <endpoint>/api/v1/feedback/config`) when your app comes to the foreground, and keeps the
  answer on the device. Once it has an answer it asks again a day later at the earliest. After a
  request that failed it does not ask again for an hour in the same run of the app, or for as long
  as the answer's `Retry-After` says, up to a day; a new launch of the app may ask again. Turning
  the phone asks nothing. The hint shows only once the settings have been fetched: on a first
  launch with no network there is no hint.
- **When it stays away.** With `isShakeHintEnabled` or `isShakeToReportEnabled` off, and on a
  device with no accelerometer, which can't be shaken (nothing is fetched in any of these cases);
  when the dashboard says off; while the reporter is open; and on an activity shown as a dialog
  (a floating window).
- **In your own UI tests.** The hint is a view in your activity's window, so a screenshot test
  sees it, and a test that counts the views in a corner finds it (taps go through it). Espresso
  finds it with `withId(dev.catchdev.R.id.catchdev_shake_hint)`. It is left out of what a screen
  reader explores, so a test that reads the accessibility tree (UI Automator, `UiAutomation`)
  finds it only when it asks for every view (`FLAG_INCLUDE_NOT_IMPORTANT_VIEWS`). Set
  `CatchDev.isShakeHintEnabled = false` in your tests' setup, or in the `Application` your tests
  run with.
- **If it fails.** Nothing the hint does can stop your app: whatever goes wrong while it is built
  or shown ends with no hint.
- **How long.** 4.7 seconds in all, about three of them at rest, or longer at rest when the person
  has asked Android for more time under Accessibility, **Time to take action** (Android 10 and
  later).
- **Where it is.** In the window of the activity in front, clear of the system bars, the cutout
  and the keyboard. It takes no touches and no focus, and it is never in a report's screenshot. A
  screen reader says "Shake to report" once as it appears, and finds nothing there to focus or
  double-tap.
- Call `start` in your `Application`, or in your first activity's `onCreate`. Started later than
  that, with a screen already showing, the SDK does not know that screen: it asks for the
  settings, and can show the hint, from the next screen that opens or the next time the app comes
  back to the foreground.

## Screen names

A report says which screen it was sent from, and which screens the user visited before it. The SDK
calls a screen by its activity: the activity's title, or its class name when the title is the app's
name.

If your app shows several screens in one activity, as apps built with Jetpack Compose or fragments
do, tell the SDK which one is showing. Otherwise every report comes from the same activity.

```kotlin
CatchDev.setScreen("Cart")
```

A name stays until you give another. Call `setScreen` each time the screen changes, from the code
that decides what shows. A call in each screen as it appears isn't always enough: when a screen
closes, the one below it may not make its call again, and reports keep the closed one's name.

### Compose with Navigation

One effect names every screen in the `NavHost`. Add it where you create the controller:

```kotlin
val navController = rememberNavController()
val entry by navController.currentBackStackEntryAsState()
LifecycleResumeEffect(entry) {
    entry?.let { CatchDev.setScreen(it.destination.route) }
    onPauseOrDispose { }
}
```

The `route` is the pattern you declared, without its values: `profile/{userId}`. For a type-safe
route it starts with the class and its package: `com.example.shop.Profile/{userId}`. Pass
`it.destination.route?.substringAfterLast('.')` to leave the package out.

If a destination shows several screens of its own (a `NavHost`, tabs or a pager), add an effect for
them too, and leave the destination out of the outer one:

```kotlin
entry?.takeIf { it.destination.route != "main" }?.let { CatchDev.setScreen(it.destination.route) }
```

A screen your app shows in place of the `NavHost`, such as a login screen, needs the effect below.

### Compose without Navigation

Use the same effect with the name of the screen your app shows:

```kotlin
LifecycleResumeEffect(screen) {
    CatchDev.setScreen(screen)
    onPauseOrDispose { }
}
```

`screen` is a name that follows your app's own state: the selected tab, say, or a pager's
`settledPage`. With Navigation 3, choose a name for the key on top, `backStack.lastOrNull()`. Don't
send its `toString()`, which contains the key's values.

`LifecycleResumeEffect` is in `androidx.lifecycle.compose`, which comes with Compose UI 1.7. With an
older one, add `androidx.lifecycle:lifecycle-runtime-compose`: 2.7.0, or 2.8.3 or later. The versions
between can crash there.

### Fragments with Navigation

Listen to the controller while your activity is resumed:

```kotlin
private val navController
    get() = (supportFragmentManager.findFragmentById(R.id.nav_host) as NavHostFragment).navController

private val nameTheScreen = NavController.OnDestinationChangedListener { _, destination, _ ->
    CatchDev.setScreen(destination.label?.toString())
}

override fun onResume() {
    super.onResume()
    navController.addOnDestinationChangedListener(nameTheScreen)
}

override fun onPause() {
    navController.removeOnDestinationChangedListener(nameTheScreen)
    super.onPause()
}
```

The `label` is the `android:label` in your graph, without the values of its arguments, and in the
user's language if you translate it. If your code changes a destination's label, the changed one is
sent: pass a name of your own there. A destination without a label goes by the activity.

### Fragments without Navigation

If your app always replaces its fragments, or pages them with ViewPager2, name each one in its
`onResume`, after `super.onResume()`.

If it adds fragments over each other, or hides and shows them, the one that comes back isn't resumed
again. Call `setScreen` where you switch them, and in an `OnBackStackChangedListener` if Back
switches them too.

### What a name does

- It belongs to the activity in front, and stays until you give another: while the user goes
  elsewhere and comes back, when the device is rotated, and after `reset()`.
- A new name adds the screen to the trail. Giving the name it already has doesn't.
- `null` or a blank name goes back to the activity's own.
- In an activity's `onCreate`, call `setScreen` after `super.onCreate()`.
- It is cut to 200 characters. Don't put personal data in it.

A dialog keeps the name of the screen below it. That suits a confirmation or a menu. A dialog
that is a page of its own (a login sheet, a search page, a bottom sheet with a form) is what the
report is about, so name it when it shows and name the screen below again when it closes:

```kotlin
class LoginSheet : BottomSheetDialogFragment() {
    override fun onStart() {
        super.onStart()
        CatchDev.setScreen("Log in")
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        CatchDev.setScreen("Home") // the screen that shows again
    }
}
```

The SDK still records activities by itself, so in such an app the trail can start with
`MainActivity`, which shows before the first of its screens does. Set
`CatchDev.isAutomaticBreadcrumbsEnabled = false` to record only the screens you name.

## Traces

Each screen the user visits has a trace: a random id in the format of
[W3C Trace Context](https://www.w3.org/TR/trace-context/), which OpenTelemetry uses. A report
carries the trace of the screen it was sent from. Send the same trace with your app's requests to
your servers, and Catch's dashboard links the report to the errors your servers had while that
screen showed.

`CatchDev.traceparent()` returns the value of a `traceparent` header,
`00-<trace id>-<span id>-01`. Call it for each request to your own servers. With OkHttp, add it in
an interceptor:

```kotlin
val client = OkHttpClient.Builder()
    .addInterceptor { chain ->
        val request = chain.request()
        // Your servers only: not a CDN, an analytics service or a payment provider.
        val traced = if (request.url.host == "api.example.com") {
            request.newBuilder().header("traceparent", CatchDev.traceparent()).build()
        } else {
            request
        }
        chain.proceed(traced)
    }
    .build()
```

With `HttpURLConnection`, set it before you connect:

```kotlin
connection.setRequestProperty("traceparent", CatchDev.traceparent())
```

On your server, Catch's server SDKs or OpenTelemetry read the header, and report the server's
errors in the same trace.

- A new trace starts when the trail of screens records a visit: another screen, or a new name
  given with `setScreen`. The first screen after `start` or `reset()` starts its trace earlier, as
  the next bullet says. `reset()` starts one too. The trail is empty after `reset()` and when
  Android starts the app's process again, so the next screen that shows is a new visit, even the
  same screen coming back from the background. Otherwise, coming back from the background, a
  rotation and the reporter start none. With `isAutomaticBreadcrumbsEnabled = false`, only the
  screens you name start a trace: until you name the first, your app's screens share the trace
  that `start` or `reset()` began.
- The trail records a visit when its activity is resumed. So the requests an activity makes before
  that, in `onCreate` and `onStart`, carry the trace of the screen before it. A report's trail
  carries that screen's trace too, so Catch still links the report to your server's errors from
  those requests. The first screen after `start` or `reset()` has no screen before it: its trace
  starts as its activity is made, in `super.onCreate()`, or at your first call to `start` when it
  comes after that, and its visit keeps it. So the requests of its `onCreate` and `onStart` carry its own
  trace, and what your app did before it, such as work in a process that Android started for a
  push message, is in another trace.
- A report carries the trace the reporter was opened in. A reporter that is open when you call
  `reset()` sends its report with no trace. So does a reporter that Android makes again after the
  app's process ended in the background: a `reset()` in that process can't be known. One that
  Android makes again in the same process, with Don't keep activities on or after a configuration
  change it doesn't handle itself, keeps its trace.
- Each call has a new span id, in the trace of the screen that is showing. While your app is in
  the background, it is the trace of the screen that showed last.
- `CatchDev.traceparent(sampled = false)` (in Java, `CatchDev.traceparent(false)`) ends in `00`
  instead of `01`. A server that follows its caller's choice, as OpenTelemetry's default sampler
  does, then records nothing of that request.
- Add it to requests to your own servers only. A trace id names no user and no device, but it
  links the requests made from one screen.
- Call it from any thread, before `start` too, and in your app's unit tests on the JVM, without
  Robolectric. It sends nothing and stores nothing.

## How it works

`start` installs an app-wide shake detector (an accelerometer listener registered via
`Application.ActivityLifecycleCallbacks`, which also tracks the foreground Activity). On a
shake it captures the current window with **PixelCopy** (on Android 7, by drawing the view
hierarchy), draws the app's other windows over it (dialogs, bottom sheets, menus and other
pop-ups, each where it is on the screen), and opens a self-contained `ReporterActivity`. When the "Shake to Report" hint was
showing and the app was too busy to draw its window again within half a second, the screenshot is
drawn from the app's views instead, as on Android 7: it lacks what only the GPU draws (a video, a
map, a `SurfaceView`). A video
or a map inside a dialog comes out blank; [CHANGELOG.md](CHANGELOG.md) has the other limits. If no screenshot can be taken (a secure screen, a secure
dialog over any screen, or a capture that fails), the reporter says so where the screenshot would
be. The reporter is dark when the screen it opens over is, the app's own night mode included
(`AppCompatDelegate.setDefaultNightMode`); `CatchDev.reporterAppearance` fixes it for an app
that draws its own dark theme. Back, or Close, with something typed asks before it discards it. Markup is
drawn into the screenshot when the user taps Done on the annotation screen.

On **Send** the report and its attachments are first saved on the device (see
[Offline support](#offline-support)). Each attachment, the screenshot included, is then uploaded
on its own, straight to storage, and the report is posted last, naming the attachments it carries:

```
1. For each attachment:
   POST <endpoint>/api/v1/feedback/upload-url     → { uploadUrl, key }
   Header: x-access-token: <apiKey>
   Body (JSON): kind, contentType, size, filename?

   PUT <uploadUrl>                                  the bytes; a presigned URL, so no access key

2. POST <endpoint>/api/v1/feedback/report          multipart/form-data
   Header: x-access-token: <apiKey>
   Fields: message, type, severity?, area?, attachments? (JSON: each upload's key, kind,
           contentType, size, filename?, annotated?), screenName?, traceId?, email?, userId?,
           appVersion?, appBuild?, osVersion?, device?, platform=android, environment?, locale?,
           timezone?, sdk, sdkVersion, time, reportId,
           meta (JSON: your metadata, the breadcrumbs with their trace ids, the session id,
           failed requests)
```

Catch keeps `meta` only while it is under 16 KB, and the breadcrumbs and failed requests can take
about 13 KB of it. Keep what you pass to `setMetadata` under 3 KB: above that, a report can arrive
without its metadata, breadcrumbs and failed requests.

A retry mints fresh upload URLs for whatever hasn't uploaded yet and posts the report again
under the same `reportId`.

The one request the SDK makes without a report is for [the shake hint](#the-shake-hint)'s
settings: once a day after an answer, and after a failure not again for an hour in the same run
of the app.

```
GET <endpoint>/api/v1/feedback/config
Header: x-access-token: <apiKey>
Header: User-Agent: catchdev-android/<SDK version>
Header: X-CatchDev-Internal: 1
→ { "shakeHint": { "enabled": true, "cornerRadius": 14, "backgroundColor": null, "textColor": null } }
   (only "enabled" is used: the rest is for versions before 0.2.7)
```

## Privacy (Google Play Data Safety)

CatchDev collects the feedback text, a screenshot of the current screen, and basic device
info (model, OS version, SDK version, locale) **only when the user initiates a report**
(shake or `presentReporter()`).

Apart from reports, the SDK asks your endpoint for [the shake hint](#the-shake-hint)'s settings
while the hint is on: once a day after an answer, and after a failure not again for an hour in the
same run of the app. The headers the SDK sets on that request are these three, and it has no
body: `x-access-token` (your access key), `User-Agent: catchdev-android/<version>` (the SDK's
version), and `X-CatchDev-Internal: 1` (a constant on every request of the SDK's, by which its
failed-request recorder leaves the SDK's own calls out). Android's HTTP client adds `Host`,
`Connection` and `Accept-Encoding`. None of it names the user, the device model, the
Android version or the install. As with any request, the server sees the IP address it comes
from. Turn the hint off and it is not made.

**In transit.** The report is sent over HTTPS to your catch.dev endpoint, and each attachment
over HTTPS to the upload URL that endpoint hands out. The SDK enforces this: `start` refuses an
endpoint that isn't `https://`, an upload URL that isn't `https://` is not used, and a redirect
is never followed, so the access key and the report reach only the host you configured. The one
exception is for local development: plain `http://` to `localhost`, `127.0.0.1`, `[::1]` or
`10.0.2.2` (see [Endpoint](#endpoint)).

**On the device.** A report is held in the app's **private internal storage**
(`noBackupFilesDir/catchdev/outbox`) from the moment the user taps Send until the backend
acknowledges it — that's what makes an offline report survive. It stays there until it is
delivered, and no longer than the limits under [Offline support](#offline-support) allow;
`CatchDev.reset()` deletes it at once. A file the user attaches waits in
`noBackupFilesDir/catchdev/staging` while the reporter is open. If the app is killed with the
reporter open, it is deleted by `reset`, or by the first `start` a day later: sooner could take
the files of a reporter open in another of your app's processes. Both folders are deliberately
rooted in `noBackupFilesDir`, so an undelivered report is **never** copied off the device by
Android Auto Backup or Device-to-Device transfer; you need no `android:fullBackupContent` /
`dataExtractionRules` exclusion of your own. The SDK never writes your access key to storage:
each queued report carries only a SHA-256 hash of it. The shake hint keeps one small file beside
them, `noBackupFilesDir/catchdev/shake-hint.json`: the last settings fetched, when they were
fetched, the endpoint and a SHA-256 hash of the access key they were fetched for, and when the
hint last counted as shown. A request that failed is remembered in memory only, for that run of
the app. None of it is about the user, and `reset()` leaves it.

In **Play Console → Data safety**, declare what a report can carry. Each type is collected only
when a user chooses to send a report, so you can mark it optional. catch.dev processes reports on
your behalf as a service provider, which Google doesn't count as sharing.

| Data type in Play Console | What the SDK sends |
|---|---|
| App activity → Other user-generated content | The feedback text, and the screenshot sent with it |
| App activity → App interactions | The screens visited before the report |
| App info and performance → Diagnostics | Device model, OS and app version, locale, and any failed requests you record |
| Photos and videos → Photos and Videos, and Files and docs | Images, videos and other files the user attaches |
| Personal info → User IDs | The id you pass to `setUser` |
| Personal info → Email address | An email you pass to `setUser`, or the contact field if you turn it on |

Declare whatever you put in `setMetadata` as well. The SDK creates no device or advertising
identifier: its session id is random, and new each time the app starts and after `reset()`. Its
trace ids are random too, new for each screen the user visits and after `reset()`, and kept on the
device only in a report that waits to be sent and in the saved state of a reporter left open.

Secure (`FLAG_SECURE`) screens are skipped. Failed requests you record
with `recordFailedRequest` are cut down to method, `scheme://host/path` and status: the query
string, the fragment, credentials in the URL and path parameters are dropped.

## Signing out and switching accounts

A queued report belongs to the access key and endpoint it was written under. If your app calls
`CatchDev.start` again with another key or endpoint — a second account, another environment —
reports still queued from before are **not** sent with the new one. They wait until the SDK is
started with their own key and endpoint again, and are dropped once they are 30 days old.
Rotating the access key in a new build works the same way: reports queued under the old key
are never sent with the new one, so they wait until they expire.

When a user signs out, call `reset`:

```kotlin
CatchDev.reset()
```

It deletes every report still queued on the device, attachments included: they are not sent,
and the listener is not called for them. Files a closed reporter left staged go too. It also
clears the identity set with `setUser` / `setUserEmail`, the custom metadata, the breadcrumb
trail and the failed requests you recorded, and starts a new session id and a new
[trace](#traces), so reports and requests from before and after can't be linked by them. A reporter
that is open sends its report with no trace. The screen that is showing keeps the name you gave it.
The SDK stays started with the same key, endpoint, environment and options, so set any app-wide
metadata again afterwards. A report whose upload is already under way may still arrive. If you
call `reset` before `start`, the queue is deleted when `start` is next called.

## Offline support

Send never fails because the device is offline. The report and its attachments are written to
disk **before** any network call, so tapping Send while offline shows "Saved — we'll send it
when you're back online". The SDK then delivers it when connectivity returns, when your app
next comes to the foreground, or on the next `CatchDev.start()` — always with the key and to
the endpoint it was written under (see
[Signing out and switching accounts](#signing-out-and-switching-accounts)). Reports carry a
client-generated idempotency key, so a retry can't create a duplicate.

While a report is on its way the reporter shows "Sending report…". As soon as the report is
saved on the device, that screen offers **Close** (Back works too) and the delivery carries on
without it. Every request has a connect and a read timeout, and an upload that makes no
progress for a minute is abandoned and retried later.

The queue is capped at 50 reports / 50 MB, evicting the oldest first — except that a lone
report is never evicted for being over the byte budget (one big attachment is kept, not lost).
A report the backend permanently rejects (a 4xx that isn't 407/408/425/429) is dropped. So is
a report that is still undelivered 30 days after it was written.

The backend answers `429` with a `retry-after` when a key, or one network address within it (an
IPv6 /64; devices behind one NAT share it), sends too many reports or asks for too many upload
URLs. The SDK then sends nothing to that endpoint under that key until the time has passed: a
delivery under way stops before its next request, and a report sent meanwhile is saved and goes
out on the first launch, reconnect or return to the foreground after it. A report that can't be
saved (no room on disk) is refused as that 429, and Send can be tapped again. The wait outlasts
a relaunch and `reset()`, lasts an hour at most whatever the header says, and only a 429 sets it.

A report carries at most 10 attachments, the automatic screenshot included — the backend keeps
no more. The reporter stops offering to add more at that point ("Up to 10 attachments"). It
also refuses an empty file, which the backend won't take, and says so ("That file is empty.").

Attachments are retried, never silently dropped. If an attachment fails to upload, the report
still goes out, so its text reaches your dashboard right away (unless the backend asked for a
wait, above). The SDK keeps the attachment and retries it on the same triggers, re-sending the
report under the same idempotency key. Retries back off: the next one waits 1 minute after a
failed attempt, doubling each time up to 6 hours. It gives up only after 5 attempts that reached
the backend **and** once the report is at least 7 days old, and it logs a warning (tag
`CatchDev`) for each attachment it gives up on. An empty attachment queued by an SDK before
0.2.1 is left out at once, with a warning: the backend can't take it.

`OnFeedbackSentListener` fires once per report, with its final outcome — never while the report
is queued or its attachments are still uploading:

| Callback | Meaning |
|---|---|
| `onResult(true, id, null)` | The report and every attachment were delivered. |
| `onResult(false, id, error)` with a `CatchDevAttachmentsNotDelivered` | The report was delivered, but the SDK gave up on `missingCount` of its attachments. If the queue evicted it, `underlyingError` is a `CatchDevOutboxFull`; if it turned 30 days old first, a `CatchDevReportExpired`. |
| `onResult(false, null, error)` with a `CatchDevOutboxFull` | The queue was full, so the report was evicted before it was ever delivered. |
| `onResult(false, null, error)` with a `CatchDevReportExpired` | The report was still undelivered 30 days after it was written, so it was dropped. |
| `onResult(false, null, error)` | The report was rejected (`CatchDevError.Server`) or could not be sent. |

## Permissions

The library manifest declares two permissions, both merged into your app automatically:

| Permission | Why |
|---|---|
| `INTERNET` | send reports to the catch.dev API, and read the shake hint's settings |
| `ACCESS_NETWORK_STATE` | detect that the network is back, to flush reports queued offline |

## Platform support

| Platform | Status |
|---|---|
| Android / Wear (API 24+) | ✅ |
| Apps that target Android 16 (API 36), with predictive back and edge to edge | ✅ |
| Offline queue (durable, survives app kill) | ✅ |
| Native crash capture | ⏳ planned |

## Development

```bash
./gradlew :catchdev:testDebugUnitTest    # JVM + Robolectric unit tests
./gradlew :catchdev:connectedCheck       # Espresso instrumented tests (needs an emulator/device)
./gradlew assembleDebug                  # build the library + example app
```

`example/` is CafeFinder, a runnable sample app: cafés near you, and the ones you keep. It starts
the SDK in its `Application`. Its screens share one activity, so it names each of them with
`CatchDev.setScreen`; Directions is an activity of its own and goes by its class name. Its tests
(`example/src/androidTest`) send reports from it. CI runs the unit and instrumented tests on pull
requests and on every push to main, on Android 7.0, 11, 15 and 16 (API 24, 30, 35 and 36).

### Running the example app

Open this directory (the Gradle root) in Android Studio and run the auto-generated **example**
configuration, then tap *Send feedback*. Or from a shell:

```bash
./gradlew :example:installDebug
adb shell am start -n dev.catchdev.example/.MainActivity
```

To land **straight in the reporter** — handy when iterating on the modal itself — pass
`--ez openReporter true`. In Android Studio put it in the run configuration's *Launch Flags*
field (Run → Edit Configurations → example → Launch Flags):

```bash
adb shell am start -n dev.catchdev.example/.MainActivity --ez openReporter true
```

## Releasing

Bumping the version is the decision to release. Set `VERSION` in
`catchdev/src/main/java/dev/catchdev/SdkInfo.kt` and the install line under
[Installation](#installation) to the new version, in one change, and merge it to `main`. Once
CI passes on it, the [Release workflow](.github/workflows/release.yml) publishes that version to
Maven Central, waits until Maven Central serves it, and tags the commit it was built from. A
push that leaves the version alone releases nothing.

- A new version must be the next patch, minor or major (after 0.2.8: 0.2.9, 0.3.0 or 1.0.0), so
  a typo can't be published for good. A jump on purpose is a run by hand:
  `gh workflow run release.yml --ref main -f dry_run=false -f allow_version_jump=true`
- Don't tag a version by hand: the workflow takes a version with a tag as released. If one was
  tagged before it was released, delete that tag and re-run the release.
- A dry run says what a run would do, and uploads and tags nothing:
  `gh workflow run release.yml --ref <branch>`
- A failed run can be re-run: it checks what is already done first.

## License

Apache-2.0 — see [LICENSE](LICENSE).
