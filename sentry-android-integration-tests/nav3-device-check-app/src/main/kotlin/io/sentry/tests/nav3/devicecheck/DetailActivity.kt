package io.sentry.tests.nav3.devicecheck

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

/**
 * The golden scenarios' `DetailActivity`.
 *
 * An Activity with a nav effect that covers the one beneath. The nav effect is a manual one, or an
 * auto one if the Activity was started with [autoInstrumentedIntent].
 */
class DetailActivity : ComponentActivity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    val isAutoInstrumented = intent.getBooleanExtra(EXTRA_IS_AUTO_INSTRUMENTED, false)
    setContent {
      Column(Modifier.safeDrawingPadding()) {
        if (isAutoInstrumented) {
          InstrumentedNavDisplay(remember { mutableStateListOf("Detail") })
        } else {
          ObservedNavDisplay("Detail")
        }
      }
    }
  }

  companion object {
    private const val EXTRA_IS_AUTO_INSTRUMENTED = "is-auto-instrumented"

    fun autoInstrumentedIntent(context: Context): Intent =
      Intent(context, DetailActivity::class.java).putExtra(EXTRA_IS_AUTO_INSTRUMENTED, true)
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
