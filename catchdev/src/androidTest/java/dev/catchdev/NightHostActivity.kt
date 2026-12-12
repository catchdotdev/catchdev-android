package dev.catchdev

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.View

/**
 * A screen of an app that is dark whatever the phone's setting, the way
 * `AppCompatDelegate.setDefaultNightMode(MODE_NIGHT_YES)` makes one: the activity's own
 * configuration says night, and the system's doesn't. Test APK only.
 */
class NightHostActivity : Activity() {
    override fun attachBaseContext(base: Context) {
        val night = Configuration().apply {
            uiMode = (base.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
        }
        super.attachBaseContext(base.createConfigurationContext(night))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(View(this).apply { setBackgroundColor(Color.BLACK) })
    }
}
