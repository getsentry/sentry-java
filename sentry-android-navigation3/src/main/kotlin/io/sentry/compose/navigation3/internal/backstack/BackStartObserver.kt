package io.sentry.compose.navigation3.internal.backstack

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.navigationevent.NavigationEventTransitionState
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Reports to [tracker] when a back navigation starts and settles, as seen by the
 * `NavigationEventDispatcher` that `NavDisplay` handles back navigations with.
 *
 * Only observes the dispatcher's transition state, so it doesn't handle (or intercept) back
 * navigations itself. Every back navigation passes through
 * [InProgress][NavigationEventTransitionState.InProgress] before it completes, including an instant
 * press of the back button.
 *
 * Call only if [isNavigationEventAvailable].
 */
@Composable
internal fun <T : Any> ObserveBackStarts(tracker: BackStartTracker<T>, backStack: State<List<T>>) {
  val dispatcher = LocalNavigationEventDispatcherOwner.current?.navigationEventDispatcher ?: return

  LaunchedEffect(dispatcher, tracker) {
    // Unconfined, so that a back start is recorded when the dispatcher reports it (on the main
    // thread), rather than when a later frame gets to it.
    withContext(Dispatchers.Unconfined) {
      var isInProgress = false
      dispatcher.transitionState.collect { state ->
        val isBackInProgress =
          state is NavigationEventTransitionState.InProgress &&
            state.direction != NavigationEventTransitionState.TRANSITIONING_FORWARD
        if (isBackInProgress && !isInProgress) {
          tracker.onBackStarted(backStack.value.toList())
        } else if (!isBackInProgress && isInProgress) {
          tracker.onBackSettled()
        }
        isInProgress = isBackInProgress
      }
    }
  }
}
