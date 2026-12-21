# Changelog

What each version of the SDK changed for an app that updates to it, newest first. The date beside
a version is the day it was released, in UTC. Before 1.0 a version can change the API; where one
did, its entry says how. Versions before 0.2.4 are on [catch.dev/changelog](https://catch.dev/changelog).

## 0.2.8 (2026-12-21)

### Added

- **Traces.** Each screen the user visits has a trace, in the format of W3C Trace Context, which
  OpenTelemetry uses. `CatchDev.traceparent()` returns a `traceparent` header for your app's
  requests to your servers, with a new span id on each call; `CatchDev.traceparent(false)` marks the
  request as not sampled. A new trace starts after `reset()`, and when the trail of screens records
  a visit. The first screen after `start` or `reset()` starts its trace as its activity is made
  instead, or at the first `start` when that comes later in its `onCreate`, so the requests of its
  `onCreate` and `onStart` carry it. With `isAutomaticBreadcrumbsEnabled` off, only the screens
  the app names start a trace. It works in your app's unit
  tests on the JVM too, without Robolectric.
- **A report names its trace.** It carries the trace of the screen it was written on, as the new
  `traceId` field, and each breadcrumb the trace of its visit. A report sent later from the queue
  keeps them, and one queued by an earlier version is sent without them. A reporter that is open
  when you call `reset()` sends no trace, and neither does one that Android makes again after the
  app's process ended, since a `reset()` in that process can't be known. One made again in the
  same process keeps its trace.

### Fixed

- **A reporter that Android makes again names its screen.** After the app's process ended in the
  background, with Don't keep activities on, or after a configuration change the reporter doesn't
  handle itself, its report was sent without a `screenName`.

## 0.2.7 (2026-12-16)

### Changed

- **The "Shake to Report" hint is an animated pill**, 92 by 36 dp: a little phone beside the words
  "Shake" and "Report". It slides in, the phone shakes, a report sheet comes up on its screen, and
  it slides out after 4.7 seconds in all. With animations removed on the device, it only fades in
  and out. It is dark in a light app and light in a dark one, and no longer uses the corner radius
  and colours set in the dashboard, which now only turns it on or off.
- **It keeps clear of your bottom bar.** It sits 16 dp from the side and 12 above the navigation
  bar, the keyboard, or a `BottomNavigationView`, `BottomAppBar` or toolbar at the bottom of your
  screen, so it no longer covers a bottom bar's buttons. Taps still go through it to your app. A
  screen reader says "Shake to report".
- **The hint's words are three strings.** `catchdev_shake_hint_shake` ("Shake") and
  `catchdev_shake_hint_report` ("Report") are drawn; `catchdev_shake_hint` ("Shake to report") is
  what a screen reader says. An app that gave `catchdev_shake_hint` words of its own now gives them
  to the two new strings to have them drawn.

## 0.2.6 (2026-12-14)

### Changed

- **The "Shake to Report" hint is a square tile.** The phone is above the words, which are on two
  lines, in a tile about 72 dp across, a third of the capsule's width. It grows a little with a
  large font size. Its colours, corner radius and place are as before.
- **The "Shake to Report" hint takes no taps and no focus.** It is a notice: a tap where it shows
  goes to your app's view under it (a bottom bar's last tab, say), and it no longer opens the
  reporter. A keyboard's Tab and a D-pad pass it by. A screen reader says its words once as it
  appears, and has nothing to focus or double-tap there.

### Fixed

- **A hint shown behind a dialog.** A dialog shown as a screen resumes (a consent, a rating) hid a
  hint that then counted as shown for the interval (seven days by default). The hint now waits
  until the screen's window has the focus again.
- **A long hint text was cut off.** It now wraps to two lines, and a longer one ends in an ellipsis. The text is the string resource
  `catchdev_shake_hint`, which your app can override.
- **Two processes of one app could spoil the hint's file** by writing it at the same moment. Each
  write now has a temporary file of its own.

## 0.2.5 (2026-12-13)

### Added

- **A "Shake to Report" hint.** A small capsule slides into the bottom corner of the screen about
  a second after the app comes to the front, stays about four seconds, and opens the reporter when
  tapped. It is on by default, and shows at most once in seven days.
  - `CatchDev.isShakeHintEnabled = false` turns it off. `CatchDev.shakeHintIntervalDays` sets how
    often it may show; `0` is every launch.
  - Its colours and corner radius, and a switch for every install at once, are in the catch.dev
    dashboard under the app's Settings.
  - It shows only while `isShakeToReportEnabled` is on, never in a report's screenshot, and not
    before its settings have been fetched. It stays away from activities shown as dialogs and from
    devices with no accelerometer.
  - For its four seconds it covers the bottom end corner of the screen, and a tap there opens the
    reporter. It counts as shown once it has been in place for a second.

### Changed

- **The SDK makes one request that is not a report.** While the hint is on, it reads the hint's
  settings from `GET <endpoint>/api/v1/feedback/config` when the app comes to the foreground: once
  a day after an answer, and after a failure not again for an hour in the same run of the app
  (longer when the answer's `Retry-After` says so, up to a day). The SDK sets three headers on it:
  `x-access-token` (the access key), `User-Agent: catchdev-android/<version>` and the constant
  `X-CatchDev-Internal: 1`. None names the user or the device; the server sees the IP address, as
  with any request. If your privacy notes say
  the SDK contacts catch.dev only when a user sends a report, add this, or turn the hint off.

### Fixed

- **A second reporter could open over the first.** A reporter opened and closed, then another
  asked for just under eight seconds after the first request and asked for again a moment later
  (a second shake), opened two. Each request's watchdog now speaks for that request alone.

### Upgrading

- **One more request at launch, and a new view in your screens.** With no change to your code,
  the first time your app comes to the foreground the SDK makes the request above, and the hint,
  a view in your activity's window, slides into the bottom end corner a second later. Your own UI
  and screenshot tests will see it, and a tap on that corner in a screen's first seconds opens the
  reporter. For tests, set `CatchDev.isShakeHintEnabled = false` before `CatchDev.start`: nothing
  is shown and nothing is requested.

## 0.2.4 (2026-12-12)

### Added

- `CatchDev.reporterAppearance` (`ReporterAppearance.AUTOMATIC`, `LIGHT`, `DARK`), for an app that
  draws its own dark theme without telling Android.
- `CatchDev.setUser(id)`: the id alone, with no email. `setUser(id, email)` is unchanged.

### Changed

- **The screenshot holds the app's dialogs and pop-ups.** Dialogs, bottom sheets, menus and
  other pop-ups are drawn over the activity, each where it is, over the dimming it asks for. Until
  now the screenshot was of the activity's window alone, so a report sent from a page shown as a
  dialog pictured the page under it. If your app shows something in a dialog that must not leave
  the device, give that dialog's window `FLAG_SECURE`: a secure dialog, like a secure activity,
  means no screenshot at all. A video or a map inside a dialog (a `SurfaceView` or `TextureView`)
  comes out blank, a window's shadow is left out, and its rounded corners can come out square. On
  Android 8, a dialog showing an image that Coil or Glide loaded as a hardware bitmap is left out
  of the screenshot.
- **The reporter follows the app's own dark mode.** It is dark when the screen it opens over is,
  as set with `AppCompatDelegate.setDefaultNightMode`, where it used to follow the phone's setting
  only.
- **Back, or Close, with something typed asks first** ("Discard this report?"). A typed
  description, an attached file or a drawing on the screenshot counts. With nothing typed the
  reporter closes as before.
- The reporter's dialogs are dark when the reporter is.

### Notes

- On Android 7 to 9 the app's windows are listed from a field Android doesn't publish. Android 9
  reports that read to an app that asked StrictMode for `detectNonSdkApiUsage()`; with
  `penaltyDeath()` such an app stops when the reporter opens. `detectAll()` doesn't ask for it.
- `setOnFeedbackSentListener`: set it before `start` to also hear of reports an earlier run left
  queued. `start` begins sending those at once.
