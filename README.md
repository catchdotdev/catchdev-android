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

The repo is private during early development, so the SDK is published to **GitHub Packages**.
Add the repo (with a GitHub token that has `read:packages`) and the dependency:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven {
            url = uri("https://maven.pkg.github.com/catchdotdev/catchdev-android")
            credentials {
                username = providers.gradleProperty("gpr.user").orNull ?: System.getenv("GITHUB_ACTOR")
                password = providers.gradleProperty("gpr.token").orNull ?: System.getenv("GITHUB_TOKEN")
            }
        }
    }
}
```

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("dev.catch:catchdev-android:0.1.0")
}
```

> Once the repo is public, the SDK will also be on **Maven Central** (`dev.catch:catchdev-android`)
> with no repository/token setup required.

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

## API

```kotlin
CatchDev.start(context, apiKey)                 // + optional endpoint for self-hosted/local
CatchDev.setUser(id, email)                     // attach an end-user identity
CatchDev.setMetadata(mapOf("screen" to "Cart")) // custom key/values
CatchDev.setEnvironment("production")           // tag the environment
CatchDev.isShakeToReportEnabled = false         // disable the shake trigger

// The areas offered by the reporter's "Area" picker. Defaults to
// CatchDev.DEFAULT_AREAS (Login / Payments / Performance / Other). The picker is a
// scrolling wheel, so a long list is fine. Area stays optional — the wheel has a
// "None" row. Set an empty list to hide the Area field entirely.
CatchDev.areas = listOf("Checkout", "Search", "Profile", "Notifications")
CatchDev.isDebugLoggingEnabled = true           // logcat diagnostics (tag: CatchDev)
CatchDev.setOnFeedbackSentListener { ok, id, error -> }  // delivery callback
CatchDev.presentReporter()                      // open the reporter manually
```

## How it works

`start` installs an app-wide shake detector (an accelerometer listener registered via
`Application.ActivityLifecycleCallbacks`, which also tracks the foreground Activity). On a
shake it captures the current window with **PixelCopy**, opens a self-contained
`ReporterActivity`, and on **Send** flattens the annotation onto the screenshot and uploads
everything as `multipart/form-data` to:

```
POST <endpoint>/api/v1/feedback/report
Header: x-access-token: <apiKey>
Fields: message, screenshot (file), email?, userId?, appVersion, appBuild, osVersion,
        device, platform=android, environment?, locale, sdk, sdkVersion, meta (JSON), time
```

## Privacy (Google Play Data Safety)

CatchDev collects the feedback text, a screenshot of the current screen, and basic device
info (model, OS version, SDK version, locale) **only when the user initiates a report**
(shake or `presentReporter()`). It is sent over HTTPS to your catch.dev endpoint. A report is
held in the app's **private internal storage** (`noBackupFilesDir/catchdev/outbox`) from the
moment the user taps Send until the backend acknowledges it — that's what makes an offline
report survive — and is deleted immediately on delivery. It is deliberately rooted in
`noBackupFilesDir`, so an undelivered report is **never** copied off the device by Android Auto
Backup or Device-to-Device transfer; you need no `android:fullBackupContent` /
`dataExtractionRules` exclusion of your own. In **Play Console → Data safety**, declare
*User-generated content* (and *Device or other IDs* if you set a user id). Secure
(`FLAG_SECURE`) screens are skipped.

## Offline support

Send never fails because the device is offline. The report and its attachments are written to
disk **before** any network call, so tapping Send while offline shows "Saved — we'll send it
when you're back online". The SDK then delivers it when connectivity returns, when your app
next comes to the foreground, or on the next `CatchDev.start()`. Reports carry a
client-generated idempotency key, so a retry can't create a duplicate.

The queue is capped at 50 reports / 50 MB, evicting the oldest first — except that a lone
report is never evicted for being over the byte budget (one big recording is kept, not lost).
A report the backend permanently rejects (a 4xx that isn't 407/408/425/429) is dropped; an
individual *attachment* the backend refuses is dropped on its own, and the report is still
delivered without it. `OnFeedbackSentListener` fires only on **actual delivery**, not when a
report is queued.

## Permissions

The library manifest declares two permissions, both merged into your app automatically:

| Permission | Why |
|---|---|
| `INTERNET` | send reports to the catch.dev API |
| `ACCESS_NETWORK_STATE` | detect that the network is back, to flush reports queued offline |

## Platform support

| Platform | Status |
|---|---|
| Android / Wear (API 24+) | ✅ |
| Offline queue (durable, survives app kill) | ✅ |
| Native crash capture | ⏳ planned |

## Development

```bash
./gradlew :catchdev:testDebugUnitTest    # JVM + Robolectric unit tests
./gradlew :catchdev:connectedCheck       # Espresso instrumented tests (needs an emulator/device)
./gradlew assembleDebug                  # build the library + example app
```

See `example/` for a runnable sample app. CI runs the unit + instrumented tests on every push.

### Running the example app

Open this directory (the Gradle root) in Android Studio and run the auto-generated **example**
configuration, then tap *Send feedback manually*. Or from a shell:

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

## License

MIT — see [LICENSE](LICENSE).
