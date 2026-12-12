package dev.catchdev

import android.app.Application

/**
 * The app every unit test runs in (`robolectric.properties`). It turns the "Shake to Report" hint
 * off before each test, as a host app would that doesn't want it.
 *
 * With the hint on, the SDK asks the backend for the hint's config when an activity starts. Most
 * tests here queue the answers of a backend one by one, for the report they send, and that request
 * would take the first of them. So the hint is off unless a test is about it: [ShakeHintTest]
 * turns it on. `CatchDev` is one object for the whole test JVM, which is why this is set again
 * for each test and not once.
 */
class UnitTestApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CatchDev.isShakeHintEnabled = false
    }
}
