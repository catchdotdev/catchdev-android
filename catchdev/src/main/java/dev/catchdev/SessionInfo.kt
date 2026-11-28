package dev.catchdev

import java.util.UUID

/**
 * A per-process ("session") identifier, minted on first access and kept for the life of the
 * app, until [CatchDev.reset] starts a new one. Attached to every report as the
 * `catchdev.sessionId` diagnostic so multiple reports from one app run can be correlated.
 * Format `ses_<16 hex>`.
 */
internal object SessionInfo {
    @Volatile
    var sessionId: String = mint()
        private set

    /**
     * Start a new session. [CatchDev.reset] calls it at sign-out: reports sent before and after
     * must not share an id that links them to one person.
     */
    fun rotate() {
        sessionId = mint()
    }

    private fun mint(): String = "ses_" + UUID.randomUUID().toString().replace("-", "").lowercase().substring(0, 16)
}
