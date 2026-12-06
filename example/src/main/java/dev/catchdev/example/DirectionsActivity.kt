package dev.catchdev.example

import android.app.Activity
import android.os.Bundle
import dev.catchdev.CatchDev

/**
 * Directions to a café, an activity of its own. The SDK calls a screen by its activity's title
 * unless the app names it. This title says where to ("To Kiln Coffee"), so the app names the screen.
 */
class DirectionsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cafe = CAFES.firstOrNull { it.id == intent.getStringExtra(EXTRA_CAFE) } ?: CAFES.first()
        title = "To ${cafe.name}"
        // After super.onCreate(), as the SDK asks of an activity that names itself.
        CatchDev.setScreen("Directions")

        val column = column()
        column.addView(button("Send feedback") { CatchDev.presentReporter() })
        column.addView(text("To ${cafe.name}", isTitle = true))
        column.addView(text("Head for ${cafe.area}. It is 6 minutes on foot."))
        column.addView(button("Back to ${cafe.name}") { finish() })
        setContentView(scrolling(column))
    }

    companion object {
        const val EXTRA_CAFE = "cafe"
    }
}
