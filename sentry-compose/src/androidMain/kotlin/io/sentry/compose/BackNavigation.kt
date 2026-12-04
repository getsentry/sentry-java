package io.sentry.compose

import androidx.compose.runtime.Composable
import androidx.navigationevent.NavigationEventTransitionState
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner

/**
 * Whether a back navigation (e.g., a predictive back gesture, or a press of the back button) is in
 * progress, as reported by the `NavigationEventDispatcher` of the composition.
 *
 * A navigation library that shows the destination of a back navigation before the back completes
 * (e.g., behind a predictive back gesture) composes it while this is `true`.
 *
 * Call only if [isNavigationEventAvailable].
 */
@Composable
internal fun isBackNavigationInProgress(): Boolean {
  val dispatcher =
    LocalNavigationEventDispatcherOwner.current?.navigationEventDispatcher ?: return false
  val state = dispatcher.transitionState.value
  return state is NavigationEventTransitionState.InProgress &&
    state.direction != NavigationEventTransitionState.TRANSITIONING_FORWARD
}
