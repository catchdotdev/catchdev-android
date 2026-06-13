# CatchDev — Android SDK

The Android (Kotlin/Java) SDK for [catch.dev](https://catch.dev). Maven coordinates
**`dev.catch:catchdev-android`**, package/namespace **`dev.catchdev`**, entry class
**`dev.catchdev.CatchDev`**.

**Repo**: `github.com/catchdotdev/catchdev-android` (private). Mirrored into the catch.dev
monorepo (`catchdotdev/catchdev`) as a git submodule at `submodules/android/`. The
**iOS twin** is `catchdev-apple` (`submodules/apple/`) — keep the two feature-aligned.

> **Scope (v1): user feedback only — NOT a crash reporter.** Shake → screenshot →
> annotate → message → POST to `/api/v1/feedback/report`. Native crash capture and offline
> queueing are deferred.

## Philosophy

Mirror the monorepo's "simple, boring, battle-tested" rule: **Views, not Compose**;
**`HttpURLConnection`, not OkHttp/Retrofit**; one ~40-line shake detector instead of a
library; minimal dependencies (only `androidx.core` in `main`). Don't add a dependency or a
framework without a concrete reason.

## Targets

Kotlin, **minSdk 24** (PixelCopy), compileSdk/targetSdk 35, JDK 17, AGP 8.7 / Gradle 8.11.
Versions are pinned in `gradle/libs.versions.toml`.

## Build & test

```bash
./gradlew assembleDebug                   # build library + example
./gradlew :catchdev:testDebugUnitTest     # JVM + Robolectric unit tests
./gradlew :catchdev:connectedCheck        # Espresso instrumented tests (emulator/device)
./gradlew :catchdev:lint                  # Android Lint (non-blocking)
```

From the monorepo root: `bun run test:android` / `bun run test:android:ui` (after
`bun run android:init`). Needs a JDK 17 + the Android SDK (Android Studio).

## Layout

```
catchdev/                               # the library module (com.android.library)
  src/main/java/dev/catchdev/
    CatchDev.kt          # @JvmStatic facade + thread-safe state + lifecycle/current-activity tracking
    Configuration.kt     # apiKey, endpoint, CatchDevError (NotStarted/Server/Transport)
    ShakeDetector.kt     # SensorManager accelerometer (threshold + debounce)
    ScreenshotCapturer.kt# PixelCopy of the foreground window
    DrawingView.kt       # freehand annotation (Path/Canvas) — XML-inflated
    ReporterActivity.kt  # self-contained Activity: screenshot + DrawingView + EditText + Send/Cancel
    FeedbackClient.kt    # HttpURLConnection multipart upload (background), 1 retry; buildBody() is unit-tested
    MultipartFormData.kt # multipart body builder
    DeviceContext.kt     # Build.*, packageInfo, Locale
    FeedbackReport.kt    # payload model
    SdkInfo.kt           # name "catchdev-android", version
  src/main/res/...       # reporter layout, strings, translucent platform theme
  src/main/AndroidManifest.xml  # INTERNET permission + ReporterActivity (exported=false)
  consumer-rules.pro
  src/test/...           # JUnit + Robolectric unit tests
  src/androidTest/...    # Espresso instrumented tests + cleartext manifest (MockWebServer)
example/                 # sample app
```

## Public API (mirrors iOS; `@JvmStatic` for Java)

`CatchDev.start(context, apiKey[, endpoint])`, `setUser`, `setMetadata`, `setEnvironment`,
`isShakeToReportEnabled`, `isDebugLoggingEnabled`, `setOnFeedbackSentListener`,
`presentReporter()`. Default endpoint `https://api.catch.dev`.

## Wire contract (must match the backend — shared with iOS)

`POST <endpoint>/api/v1/feedback/report` multipart, header `x-access-token`. Fields:
`message`, `screenshot` (JPEG file), `email?`, `userId?`, `appVersion`, `appBuild`,
`osVersion` (`Build.VERSION.RELEASE`), `device` (`Build.MANUFACTURER Build.MODEL`),
`platform` (`android`), `locale`, `sdk` (`catchdev-android`), `sdkVersion`, `meta` (JSON),
`time` (ISO 8601), `reportId` (client-generated UUID idempotency key, stable across the
transport retry; the server dedupes per project and replays return the original id).
Response `200 { id, screenshot? }` — `screenshot` reports the upload outcome (`stored`,
`rejected_too_large`, `rejected_type`, `upload_failed`) when one was sent.
The backend route + dashboard live in the monorepo and are
platform-agnostic — no server changes are needed for Android.

## Conventions & gotchas (IMPORTANT)

- **Keep `main` dependency-light.** Only `androidx.core` in `main`. The reporter is plain
  Views on a platform Material theme so we force no AppCompat/Compose/Material-Components.
- **Main thread for UI / PixelCopy.** Capture runs on the main `Handler`; the reporter is
  its own Activity. `presentReporter()` is safe from any thread (capture + launch happen
  off the lifecycle callback / via the tracked Activity).
- **Shake is lifecycle-scoped.** The accelerometer listener is registered on
  `onActivityResumed` and unregistered on `onActivityPaused` (battery). The same callbacks
  track the foreground Activity used for capture + launching the reporter.
- **Screenshot handoff** to `ReporterActivity` goes through an in-SDK holder
  (`consumePendingScreenshot`), NOT an Intent extra — a full-screen Bitmap would blow the
  Binder transaction limit.
- **Double-present latch** (`presenting`) is cleared in `onActivityDestroyed(ReporterActivity)`.
- **Java interop**: every public member is `@JvmStatic`/`@JvmOverloads`; the delivery
  callback is a Java-friendly `OnFeedbackSentListener` (not Kotlin `Result`).
- **Add `R.id`/`contentDescription` to any new reporter control** — the Espresso tests find
  views by id.
- **Instrumented tests** use **MockWebServer** (cleartext allowed via the androidTest
  manifest), not a URL stub. **Unit tests** use Robolectric for anything touching
  `org.json`/`Build`/`Context`; pure-JVM otherwise.
- **Version sync**: bump `SdkInfo.VERSION`, the git tag, and (the release uses
  `CATCHDEV_VERSION` from the tag) together. No CI guard yet.
- **`org.json` in unit tests**: only available under Robolectric — keep `org.json`-using
  tests `@RunWith(RobolectricTestRunner)`.

## Distribution

Built-in `maven-publish` → **GitHub Packages** (`./gradlew :catchdev:publish...GitHubPackages...`,
driven by `release.yml` on a semver tag). **Maven Central** (Sonatype Central Portal,
likely via the vanniktech plugin + GPG signing) is added at **public launch**. `ktlint`/
`detekt` are intentionally not wired up yet (add once runnable locally).

## Deferred / not done

Native crash capture, offline persistence/queue, Maven Central publishing (until public),
ktlint/detekt, a version-sync CI guard.
