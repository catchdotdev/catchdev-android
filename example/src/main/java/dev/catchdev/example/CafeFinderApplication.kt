package dev.catchdev.example

import android.app.Application
import dev.catchdev.CatchDev

/**
 * CafeFinder starts the SDK as soon as its process starts, before any screen. Android may bring
 * the app back on any of its activities, Directions too, after it stopped the app for memory, and
 * every one of them must be able to send.
 */
class CafeFinderApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Paste your App access key from the catch.dev dashboard (App → API Keys).
        // For a local backend, pass an endpoint:
        //   CatchDev.start(this, "ck_...", "http://10.0.2.2:4000")  // 10.0.2.2 = host from the emulator
        CatchDev.start(this, "ck_replace_me")
        CatchDev.setEnvironment("development")
        // The SDK keeps who is signed in only while the app runs, so an app that opens signed in
        // tells it again.
        if (Session.member(this) != null) Session.identify()
    }
}
