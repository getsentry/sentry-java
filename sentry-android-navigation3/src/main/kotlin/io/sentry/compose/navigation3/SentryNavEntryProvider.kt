package io.sentry.compose.navigation3

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.navigation3.runtime.NavEntry
import androidx.navigationevent.NavigationEventTransitionState
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import io.sentry.ScopesAdapter
import io.sentry.SentryOptions
import io.sentry.compose.ComposeSpanRecorder
import io.sentry.compose.LocalComposeSpanRecorder
import io.sentry.compose.navigation3.internal.backstack.BackStackKey
import io.sentry.compose.navigation3.internal.backstack.defaultNavLeaseCoordinator
import io.sentry.time.AnchoredClock
import java.util.IdentityHashMap
import kotlinx.coroutines.flow.collectLatest
import org.jetbrains.annotations.ApiStatus

/**
 * Observes [backStack] for Sentry and wraps [entryProvider] so that `SentryTraced` measures each
 * destination under its navigation transaction. Pass the returned provider to the `NavDisplay` that
 * uses this stack. Use this in place of a separate [SentryNavEffect] for the same display.
 *
 * Measurements from a predictive back preview are attached when the destination becomes the top
 * entry. A cancelled preview is discarded. Spans created through the scope, such as via
 * `Sentry.getSpan()`, still follow the committed destination.
 */
@ApiStatus.Experimental
@Composable
public fun <T : Any> rememberSentryNavEntryProvider(
  backStack: List<T>,
  backStackEntryMapper: BackStackEntryMapper<T>,
  options: SentryNavOptions = SentryNavOptions(),
  entryProvider: (T) -> NavEntry<T>,
): (T) -> NavEntry<T> {
  val scopes = ScopesAdapter.getInstance()
  val previews = remember { IdentityHashMap<T, ComposeSpanRecorder>() }
  val top = backStack.lastOrNull()
  val current =
    remember(BackStackKey(listOfNotNull(top)), options) {
      previews[top]?.takeIf { it.acceptsMeasurements } ?: newRecorder(scopes.options)
    }
  val latestStack = rememberUpdatedState(backStack)
  val latestTop = rememberUpdatedState(Visit(top, current))

  SentryNavEffect(
    backStack = backStack,
    backStackEntryMapper = backStackEntryMapper,
    options = options,
    scopes = scopes,
    coordinator = defaultNavLeaseCoordinator,
    entryTrace = current,
  )
  DisposableEffect(current) {
    if (previews[top] === current) previews.remove(top)
    onDispose { current.discard() }
  }

  return remember(entryProvider) {
    { key ->
      val entry = entryProvider(key)
      NavEntry(navEntry = entry) {
        TraceEntry(key, entry, latestTop, latestStack, previews)
      }
    }
  }
}

@Composable
private fun <T : Any> TraceEntry(
  key: T,
  entry: NavEntry<T>,
  latestTop: State<Visit<T>>,
  latestStack: State<List<T>>,
  previews: IdentityHashMap<T, ComposeSpanRecorder>,
) {
  val visit = latestTop.value
  val scopes = ScopesAdapter.getInstance()
  val transitions =
    LocalNavigationEventDispatcherOwner.current?.navigationEventDispatcher?.transitionState
  val preview = remember {
    val transition = transitions?.value as? NavigationEventTransitionState.InProgress
    if (
      visit.key !== key &&
        transition?.direction == NavigationEventTransitionState.TRANSITIONING_BACK
    ) {
      newRecorder(scopes.options)
    } else {
      null
    }
  }
  if (preview != null) {
    DisposableEffect(preview) {
      previews[key] = preview
      onDispose {
        if (previews[key] === preview) previews.remove(key)
        if (latestTop.value.recorder !== preview) preview.discard()
      }
    }
    LaunchedEffect(preview, transitions) {
      var gestureEnded = false
      transitions?.collectLatest { transition ->
        if (transition is NavigationEventTransitionState.Idle) {
          gestureEnded = true
          // Completion can publish a replacement list on the next composition.
          withFrameNanos {}
          withFrameNanos {}
        }
        if (gestureEnded && latestStack.value.lastOrNull() !== key) {
          if (previews[key] === preview) previews.remove(key)
          preview.discard()
        }
      }
    }
  }
  val recorder =
    if (visit.key === key) visit.recorder
    else
      preview
        ?: remember {
          newRecorder(scopes.options).apply { discard() }
        }
  CompositionLocalProvider(LocalComposeSpanRecorder provides recorder) {
    entry.Content()
  }
}

private data class Visit<T>(val key: T?, val recorder: ComposeSpanRecorder)

private fun newRecorder(options: SentryOptions): ComposeSpanRecorder =
  ComposeSpanRecorder(AnchoredClock.create(options.epochClock, options.monotonicTicker))
