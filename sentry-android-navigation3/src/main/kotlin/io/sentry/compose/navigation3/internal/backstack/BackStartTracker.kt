package io.sentry.compose.navigation3.internal.backstack

import io.sentry.ILogger
import io.sentry.SentryDate
import io.sentry.SentryDateProvider
import io.sentry.time.Deadline
import io.sentry.time.MonotonicTicker
import io.sentry.util.LoadClass
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit

/**
 * How long after a back gesture or press settles its pop can still be matched to it. Covers the
 * frame or two before the popped back stack is composed and observed.
 */
internal const val BACK_SETTLE_WINDOW_MILLIS: Long = 1_000

/**
 * Whether `androidx.navigationevent`, through which [ObserveBackStarts] learns about back
 * navigations, is available. Nav3's `NavDisplay` depends on it, but `SentryNavEffect` can be used
 * with other displays, and the SDK doesn't depend on it.
 *
 * Kept apart from [ObserveBackStarts], so that checking it doesn't load a class that refers to
 * `androidx.navigationevent`.
 */
internal val isNavigationEventAvailable: Boolean by lazy {
  LoadClass()
    .isClassAvailable(
      "androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner",
      null as ILogger?,
    )
}

/**
 * Remembers when the most recent back navigation started, so that the transaction of the
 * destination it pops to can start then rather than when the back stack changes.
 *
 * **Why the start time matters**
 *
 * Nav3 composes the destination of a back navigation as soon as the back starts, so that it can
 * show it behind a predictive back gesture. It only pops the back stack once the back completes,
 * which can be hundreds of milliseconds later for a held back button, or seconds later for a slow
 * gesture. The destination's composition spans are therefore recorded before its nav transaction
 * would otherwise start.
 *
 * **Matching a back stack change to a back navigation**
 *
 * A back stack change is attributed to the most recent back navigation only if the new top entry
 * was below the top entry when the back started, i.e., if the change is a pop. It also has to
 * arrive while the back navigation is in progress or within [BACK_SETTLE_WINDOW_MILLIS] after it
 * settles. A back navigation handled by something other than this back stack (e.g., a Fragment pop)
 * doesn't change it, so it's never matched and simply expires.
 *
 * Entries are held weakly, so that a back navigation that's never matched doesn't retain them.
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. Confine it to the main thread.
 */
internal class BackStartTracker<T : Any>(
  private val dateProvider: () -> SentryDateProvider,
  private val ticker: () -> MonotonicTicker,
) {

  private var backStart: BackStart<T>? = null

  /** Records that a back navigation started while [backStack] was current. */
  fun onBackStarted(backStack: List<T>) {
    val top = backStack.lastOrNull() ?: return
    backStart =
      BackStart(
        timestamp = dateProvider().now(),
        top = WeakReference(top),
        entriesBelowTop = backStack.dropLast(1).map { WeakReference(it) },
      )
  }

  /** Records that the most recent back navigation completed or was cancelled. */
  fun onBackSettled() {
    backStart?.let {
      it.matchableUntil = Deadline.after(ticker(), BACK_SETTLE_WINDOW_MILLIS, TimeUnit.MILLISECONDS)
    }
  }

  /**
   * Returns when the back navigation that popped to [backStack]'s top started, or `null` if the
   * change to [backStack] isn't such a pop.
   *
   * A changed top ends the match for the most recent back navigation either way, so each back
   * navigation is matched at most once.
   */
  fun consumeStartOfPopTo(backStack: List<T>): SentryDate? {
    val start = backStart ?: return null
    val newTop = backStack.lastOrNull()
    if (newTop != null && newTop === start.top.get()) {
      // The back navigation hasn't changed the top (yet).
      return null
    }
    backStart = null

    if (newTop == null || start.matchableUntil?.hasPassed() == true) {
      return null
    }
    return start.timestamp.takeIf { start.entriesBelowTop.any { it.get() === newTop } }
  }

  private class BackStart<T : Any>(
    val timestamp: SentryDate,
    val top: WeakReference<T>,
    val entriesBelowTop: List<WeakReference<T>>,
  ) {
    /** Set once the back navigation settles. Until then, the back navigation can be matched. */
    var matchableUntil: Deadline? = null
  }
}
