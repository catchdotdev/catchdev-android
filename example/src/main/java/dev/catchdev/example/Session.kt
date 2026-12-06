package dev.catchdev.example

import android.content.Context
import dev.catchdev.CatchDev

/** Who is signed in. CafeFinder keeps it on the device, as an app keeps its session. */
internal object Session {
    fun member(context: Context): String? = prefs(context).getString(MEMBER, null)

    fun signIn(context: Context, member: String) {
        prefs(context).edit().putString(MEMBER, member).apply()
        identify()
    }

    fun signOut(context: Context) {
        prefs(context).edit().remove(MEMBER).apply()
        // Forgets who she was, and deletes the reports of hers that still wait on the device.
        CatchDev.reset()
    }

    /** Who sends each report from now on: the app's own id for her, and her email. */
    fun identify() = CatchDev.setUser("member-1042", "ana@example.test")

    private fun prefs(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // The tests (src/androidTest) clear this file before each test, by its name.
    private const val FILE = "session"
    private const val MEMBER = "member"
}
