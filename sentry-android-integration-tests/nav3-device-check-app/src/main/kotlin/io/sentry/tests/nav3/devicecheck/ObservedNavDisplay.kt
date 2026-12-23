package io.sentry.tests.nav3.devicecheck

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.ui.NavDisplay
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.SentryNavEffect

/**
 * A Navigation 3 back stack that starts at [firstDestination], the `SentryNavEffect` that observes
 * the back stack, and the `NavDisplay` that shows it. Calling this gives the Activity or Fragment
 * whose content calls it a nav effect.
 *
 * If [navigatesTo] isn't `null`, a [ControlButton] above the `NavDisplay` pushes that destination.
 */
@Composable
internal fun ObservedNavDisplay(firstDestination: String, navigatesTo: String? = null) {
  val backStack = remember { mutableStateListOf(firstDestination) }

  SentryNavEffect(backStack, DestinationName)

  Column {
    if (navigatesTo != null) {
      ControlButton("Navigate to $navigatesTo") { backStack.add(navigatesTo) }
    }
    NavDisplay(backStack = backStack, onBack = { backStack.removeLastOrNull() }) { destination ->
      NavEntry(destination) { BasicText(destination, Modifier.padding(16.dp)) }
    }
  }
}

/**
 * A button that the device check script taps to take one of a scenario's steps. The script finds
 * the button by [label].
 */
@Composable
internal fun ControlButton(label: String, onClick: () -> Unit) {
  BasicText(label, Modifier.clickable(onClick = onClick).padding(16.dp))
}

/** Names each destination after its back stack entry, which is the destination's name. */
internal val DestinationName = BackStackEntryMapper<String> { SentryBackStackEntry(it) }
