package dev.catchdev.example

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import dev.catchdev.CatchDev

/**
 * CafeFinder: cafés near you, and the ones you keep. The SDK's example app, and the app its tests
 * use (src/androidTest).
 *
 * Its screens are in this one activity, as in an app built with fragments or Compose, so it tells
 * the SDK which one is showing (`CatchDev.setScreen`). Directions to a café are an activity of
 * their own (DirectionsActivity).
 */
class MainActivity : Activity() {
    /** Who is signed in. A visitor looks around without an account. */
    private val member: String? get() = Session.member(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // The SDK is started in CafeFinderApplication. A key and an endpoint can also come with
        // the launch, which is how the tests (src/androidTest) and a shell point this example at
        // a backend without a rebuild:
        //   adb shell am start -n dev.catchdev.example/.MainActivity \
        //     --es apiKey <key> --es endpoint http://10.0.2.2:4000
        // Starting again switches to them. That is this example's convenience: an app of yours
        // starts once, in its Application.
        intent?.getStringExtra(EXTRA_API_KEY)?.let { CatchDev.start(this, it, intent.getStringExtra(EXTRA_ENDPOINT)) }

        showNearby()

        // Open the reporter straight away, for iterating on the modal itself without re-tapping
        // the button on every run. Set it in the Android Studio run configuration's
        // "Launch Flags" field:  --ez openReporter true
        // (or from a shell: adb shell am start -n dev.catchdev.example/.MainActivity --ez openReporter true)
        openReporterOnResume = intent?.getBooleanExtra(EXTRA_OPEN_REPORTER, false) == true
    }

    /** The first screen: the cafés near you. */
    private fun showNearby() {
        val page = page("Nearby", "Nearby")
        for (cafe in CAFES) page.addView(button(cafe.name) { showCafe(cafe) })
        if (member != null) page.addView(button("Favourites") { showFavourites() })
    }

    /** One café. Whichever it is, a report calls the screen "Cafe": a title may hold anything, a name is fixed. */
    private fun showCafe(cafe: Cafe) {
        val page = page("Cafe", cafe.name)
        page.addView(text("${cafe.area}. On the menu: ${cafe.menu.joinToString()}."))
        page.addView(
            button("Directions") {
                startActivity(Intent(this, DirectionsActivity::class.java).putExtra(DirectionsActivity.EXTRA_CAFE, cafe.id))
            },
        )
        page.addView(button("Back to Nearby") { showNearby() })
    }

    /** The cafés a member keeps. */
    private fun showFavourites() {
        val page = page("Favourites", "$member’s favourites")
        for (cafe in FAVOURITES) page.addView(button("★ ${cafe.name}") { showCafe(cafe) })
        page.addView(button("Back to Nearby") { showNearby() })
    }

    private fun showSignIn() {
        val page = page("SignIn", "Sign in to CafeFinder")
        page.addView(
            button("Continue as Ana") {
                Session.signIn(this, "Ana")
                showNearby()
            },
        )
        page.addView(button("Not now") { showNearby() })
    }

    private fun signOut() {
        Session.signOut(this)
        showNearby()
    }

    /**
     * Show a screen of the app, and tell the SDK its [name]: a bar along the top, then the screen's
     * [title]. Returns the column for the rest.
     */
    private fun page(name: String, title: String): LinearLayout {
        CatchDev.setScreen(name)
        val bar = LinearLayout(this)
        when {
            member != null -> bar.addView(button("Sign out") { signOut() })
            name != "SignIn" -> bar.addView(button("Sign in") { showSignIn() })
        }
        bar.addView(button("Send feedback") { CatchDev.presentReporter() })
        val column = column()
        column.addView(bar)
        column.addView(text(title, isTitle = true))
        show(column)
        return column
    }

    override fun onResume() {
        super.onResume()
        if (!openReporterOnResume) return
        openReporterOnResume = false
        // Must be onResume, not onCreate: presentReporter() needs a RESUMED activity (the SDK
        // tracks it via onActivityResumed) and screenshots the current window. Posted from
        // onCreate it runs before this Activity resumes, so the SDK logs "no foreground activity
        // available" and silently does nothing — which is exactly what happened on Android 16,
        // while API 34 got away with it on timing.
        window.decorView.post { CatchDev.presentReporter() }
    }

    private var openReporterOnResume = false

    private companion object {
        const val EXTRA_OPEN_REPORTER = "openReporter"
        const val EXTRA_API_KEY = "apiKey"
        const val EXTRA_ENDPOINT = "endpoint"
    }
}
