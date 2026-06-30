package dev.catchdev

import java.util.UUID

/**
 * A per-process ("session") identifier, minted once on first access and stable for the
 * life of the app. Attached to every report as the `catchdev.sessionId` diagnostic so
 * multiple reports from one app run can be correlated. Format `ses_<16 hex>`.
 */
internal object SessionInfo {
    val sessionId: String by lazy {
        "ses_" + UUID.randomUUID().toString().replace("-", "").lowercase().substring(0, 16)
    }
}
