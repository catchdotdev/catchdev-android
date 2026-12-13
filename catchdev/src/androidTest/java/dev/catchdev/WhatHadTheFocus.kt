package dev.catchdev

import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.AssumptionViolatedException
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * For tests that tap and type on a slow emulator, where a dialog of the system's ("... isn't
 * responding", of any app on the device) can take the focus from the app. Every test after it
 * then fails with nothing in its own message to say why.
 *
 * Before a test, the system is asked to close its dialogs, as the shell may on every Android.
 * And a test that fails says which window had the focus.
 */
class WhatHadTheFocus : TestRule {
    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() {
            runCatching { shell("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS") }
            try {
                base.evaluate()
            } catch (failure: AssumptionViolatedException) {
                throw failure
            } catch (failure: Throwable) {
                throw AssertionError("${failure.message}\n[the window in focus when this failed: ${windowInFocus()}]", failure)
            }
        }
    }

    private fun windowInFocus(): String = try {
        shell("dumpsys window").lineSequence()
            .filter { "mCurrentFocus" in it || "mFocusedApp" in it }
            .joinToString("; ") { it.trim() }
    } catch (error: Throwable) {
        "unknown (${error.javaClass.simpleName})"
    }

    private fun shell(command: String): String {
        val out = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(out).bufferedReader().use { it.readText() }
    }
}
