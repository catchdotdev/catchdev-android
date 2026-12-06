package dev.catchdev.example

import android.app.Activity
import android.os.Bundle
import dev.catchdev.CatchDev

/**
 * Directions to a café, an activity of its own. It names no screen, so a report calls it by its
 * class, DirectionsActivity: its title is only the app's label. An app with an activity for each
 * screen needs no `CatchDev.setScreen`.
 */
class DirectionsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cafe = CAFES.firstOrNull { it.id == intent.getStringExtra(EXTRA_CAFE) } ?: CAFES.first()

        val column = column()
        column.addView(button("Send feedback") { CatchDev.presentReporter() })
        column.addView(text("To ${cafe.name}", isTitle = true))
        column.addView(text("Head for ${cafe.area}. It is 6 minutes on foot."))
        column.addView(button("Back to ${cafe.name}") { finish() })
        show(column)
    }

    companion object {
        const val EXTRA_CAFE = "cafe"
    }
}
