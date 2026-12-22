package io.sentry.tests.nav3.devicecheck

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.Modifier

/**
 * The golden scenarios' `SettingsActivity`.
 *
 * An Activity without a nav effect.
 */
class SettingsActivity : ComponentActivity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    setContent {
      Column(Modifier.safeDrawingPadding()) {
        ControlButton("Open HomeActivity") {
          startActivity(Intent(this@SettingsActivity, HomeActivity::class.java))
        }
      }
    }
  }
}
