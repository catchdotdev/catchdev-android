package dev.catchdev

import android.os.Bundle

/**
 * The trace a reporter was opened in ([CatchDev.traceparent]), which goes with its report, and
 * when it was taken: in which process, after how many of that process's resets.
 *
 * - [CatchDev.reset] takes it away ([CatchDev.stillHolds]): a report sent after a sign-out must
 *   not be linked to the requests of the user before.
 * - The reporter keeps it in its saved state. The reporter that Android makes again in the same
 *   process sends it too, unless there was a reset since. One that Android makes again in a new
 *   process sends no trace: a reset in the process that ended can't be known.
 */
internal class ReporterTrace(
    val traceId: String,
    /** The process it was taken in. A saved state can come from one that has ended, whose trace never goes. */
    val process: String,
    /** How many times [CatchDev.reset] had run in that process by then. */
    val resets: Int,
) {
    fun saveTo(state: Bundle) {
        state.putString(TRACE_ID, traceId)
        state.putString(PROCESS, process)
        state.putInt(RESETS, resets)
    }

    companion object {
        private const val TRACE_ID = "dev.catchdev.reporter.traceId"
        private const val PROCESS = "dev.catchdev.reporter.traceProcess"
        private const val RESETS = "dev.catchdev.reporter.traceResets"

        /** The trace a reporter saved, or null when it saved none. */
        fun from(state: Bundle): ReporterTrace? {
            val traceId = state.getString(TRACE_ID) ?: return null
            val process = state.getString(PROCESS) ?: return null
            return ReporterTrace(traceId, process, state.getInt(RESETS))
        }
    }
}
