package io.sentry.tests.nav3.devicecheck

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

/**
 * The golden scenarios' `DetailActivity`.
 *
 * An Activity with a nav effect that covers the one beneath.
 */
class DetailActivity : ComponentActivity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    setContent { Column(Modifier.safeDrawingPadding()) { ObservedNavDisplay("Detail") } }
  }
}

/**
 * The golden scenarios' `TranslucentDetailActivity`.
 *
 * It has a nav effect and a see-through window, which is provided by the manifest. A button removes
 * the nav effect from the composition while the Activity stays open.
 */
class TranslucentDetailActivity : ComponentActivity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    setContent {
      var showsObservedNavDisplay by remember { mutableStateOf(true) }

      Column(Modifier.safeDrawingPadding()) {
        ControlButton("Remove nav effect") { showsObservedNavDisplay = false }
        if (showsObservedNavDisplay) {
          ObservedNavDisplay("Detail")
        }
      }
    }
  }
}
