package io.sentry.compose.navigation3

import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.NavigationEventHandler
import androidx.navigationevent.NavigationEventInfo

/**
 * A [NavigationEventDispatcherOwner] whose dispatcher handles back and forward navigations that a
 * test sends through [input], as `NavDisplay`'s dispatcher handles those of the system.
 */
internal class TestNavigationEventDispatcherOwner : NavigationEventDispatcherOwner {

  override val navigationEventDispatcher: NavigationEventDispatcher = NavigationEventDispatcher()

  val input: DirectNavigationEventInput = DirectNavigationEventInput()

  init {
    navigationEventDispatcher.addHandler(
      object : NavigationEventHandler<NavigationEventInfo>(NavigationEventInfo.None, true, true) {
        override fun onBackCompleted() = Unit

        override fun onForwardCompleted() = Unit
      },
    )
    navigationEventDispatcher.addInput(input)
  }
}
