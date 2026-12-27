package io.sentry.tests.nav3.devicecheck

import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.ui.NavDisplay
import io.sentry.compose.navigation3.SentryNavEffect
import io.sentry.compose.navigation3.internal.sagp.SentryNavAutoInstrumentation

/**
 * Up to two auto-instrumented `NavDisplay`s, each with its own back stack, and a `SentryNavEffect`
 * for the first one's back stack. Starts with [initial], and has a [ControlButton] for each way to
 * change that, and one that shows another auto-instrumented `NavDisplay` in a Compose `Dialog`.
 *
 * The entries of the first back stack are named after [firstName].
 */
@Composable
internal fun SeveralNavEffects(initial: NavEffects, firstName: String = "First") {
  val firstBackStack = remember { mutableStateListOf("$firstName 1") }
  val secondBackStack = remember { mutableStateListOf("Second 1") }
  var callsSentryNavEffect by remember { mutableStateOf(initial.callsSentryNavEffect) }
  var showsFirst by remember { mutableStateOf(true) }
  var showsSecond by remember { mutableStateOf(initial.showsSecondNavDisplay) }
  var showsDialog by remember { mutableStateOf(false) }

  Column {
    ControlButton("Navigate first") { firstBackStack.add("$firstName ${firstBackStack.size + 1}") }
    ControlButton("Navigate second") { secondBackStack.add("Second ${secondBackStack.size + 1}") }
    ControlButton("Toggle SentryNavEffect") { callsSentryNavEffect = !callsSentryNavEffect }
    ControlButton("Show second") { showsSecond = true }
    ControlButton("Remove first") { showsFirst = false }
    ControlButton("Remove both") {
      showsFirst = false
      showsSecond = false
    }
    ControlButton("Show Dialog") { showsDialog = true }

    if (callsSentryNavEffect && !initial.callsSentryNavEffectLast) {
      SentryNavEffect(firstBackStack, DestinationName)
    }
    if (showsFirst) {
      InstrumentedNavDisplay(firstBackStack)
    }
    if (callsSentryNavEffect && initial.callsSentryNavEffectLast) {
      SentryNavEffect(firstBackStack, DestinationName)
    }
    if (showsSecond) {
      InstrumentedNavDisplay(secondBackStack)
    }
  }
  if (showsDialog) {
    Dialog(onDismissRequest = { showsDialog = false }) {
      val backStack = remember { mutableStateListOf("Picker") }
      Column {
        ControlButton("Navigate Dialog") { backStack.add("Picked") }
        ControlButton("Close Dialog") { showsDialog = false }
        InstrumentedNavDisplay(backStack)
      }
    }
  }
}

/**
 * A `NavDisplay` with an auto nav effect, i.e., the one that the Sentry Android Gradle Plugin adds.
 *
 * The app isn't built with the plugin, so this calls the plugin's entry point itself. The plugin
 * makes the same call from inside `NavDisplay(backStack = ...)`.
 */
@Composable
internal fun InstrumentedNavDisplay(backStack: MutableList<String>) {
  NavDisplay(
    entries =
      SentryNavAutoInstrumentation.rememberSentryDecoratedNavEntries(backStack) { destination ->
        NavEntry(destination) { BasicText(destination, Modifier.padding(16.dp)) }
      },
    onBack = { backStack.removeLastOrNull() },
  )
}

/** The nav effects of a [SeveralNavEffects], named by [extraValue] in the [EXTRA] intent extra. */
internal enum class NavEffects(
  private val extraValue: String,
  val callsSentryNavEffect: Boolean = false,
  /** Whether the `SentryNavEffect` is called after the first `NavDisplay` rather than before it. */
  val callsSentryNavEffectLast: Boolean = false,
  val showsSecondNavDisplay: Boolean = false,
) {
  AUTO("auto"),
  TWO_AUTO("two-auto", showsSecondNavDisplay = true),
  MANUAL_THEN_AUTO("manual-then-auto", callsSentryNavEffect = true),
  AUTO_THEN_MANUAL(
    "auto-then-manual",
    callsSentryNavEffect = true,
    callsSentryNavEffectLast = true,
  ),
  MANUAL_THEN_TWO_AUTO(
    "manual-then-two-auto",
    callsSentryNavEffect = true,
    showsSecondNavDisplay = true,
  );

  companion object {
    const val EXTRA = "nav-effects"

    fun of(intent: Intent): NavEffects {
      val value = intent.getStringExtra(EXTRA) ?: return AUTO
      return entries.firstOrNull { it.extraValue == value } ?: error("Unknown $EXTRA: $value")
    }
  }
}
