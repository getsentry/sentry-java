package io.sentry.compose.navigation3.internal.lifecycle

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.Lifecycle

/**
 * Responsible for choosing the current [selectedRoot] based on the [NavEvent]s it receives from
 * [NavEventSource].
 */
@Suppress("TooManyFunctions")
internal class NavRootSelector(
  /** The decision log in which to log event lines. */
  private val decisionLog: NavRootDecisionLog,
) {

  /**
   * The nav root eligible to publish its data to the Android SDK's globally shared `IScope`
   * (roughly, the nav root the user is currently on).
   *
   * `null` while the user is on content without a ready nav root, e.g., in an Activity with no
   * `SentryNavEffect`, on a screen whose `SentryNavEffect` hasn't sent its first back stack update,
   * or before any Activity has been [selected][selectedActivity].
   */
  val selectedRoot: TrackedNavRoot?
    get() = activitiesTheUserMayBeIn().firstNotNullOfOrNull { it.selectedRoot }

  /**
   * The Activity the user is taken to be in, whether that Activity has a nav root or not.
   *
   * `null` until an Activity is created or resumed. Also `null` after the selected Activity is
   * destroyed, if no other Activity is resumed then, until another Activity is created or resumed.
   */
  @VisibleForTesting
  val selectedActivity: TrackedActivity?
    get() = activitiesTheUserMayBeIn().firstOrNull()

  /**
   * The Activity the user was last in, which is [selectedActivity] while no Activity is resumed.
   *
   * While an Activity is resumed, this field is ignored and may be out of date.
   */
  private var lastActivity: TrackedActivity? = null

  /**
   * Activities reported by incoming [NavEvent]s that are currently resumed (as far as the events
   * show).
   *
   * Ordered based on when each Activity last resumed (or the nav root in it), with the last entry
   * being the Activity that resumed most recently.
   */
  private val resumedActivities = mutableListOf<TrackedActivity>()

  /** The number of times the user has arrived at a nav root. */
  private var arrivals = 0L

  /**
   * Records [event], logs its event line, and returns the [selectedRoot] after the event, which may
   * be the same as after the previous event.
   */
  fun handle(event: NavEvent): TrackedNavRoot? {
    record(event)
    val selected = selectedRoot
    decisionLog.log {
      val activity = selected?.activity ?: selectedActivity
      "$event; selected: ${selected ?: "no nav root"} in ${activity ?: "no Activity"}"
    }
    return selected
  }

  private fun record(event: NavEvent) {
    when (event) {
      is NavEvent.ActivityCreated -> recordActivityCreated(event.activity)
      is NavEvent.ActivityResumed -> recordMovedTo(event.activity)
      is NavEvent.ActivityPaused -> recordActivityPaused(event.activity)
      is NavEvent.ActivityDestroying -> recordActivityDestroyed(event.activity)
      is NavEvent.RootAdded -> recordRootAdded(event)
      is NavEvent.RootResumed -> recordRootResumed(event.root)
      is NavEvent.RootPaused -> recordRootPaused(event.root, event.hasActivityPaused)
      is NavEvent.BackStackUpdated -> recordBackStackUpdated(event.root)
      is NavEvent.RootRemoved -> recordRootRemoved(event.root)
      // ActivityDestroying already recorded the destruction. The destroyed Activity's `ui.load`
      // transaction may have blocked a nav transaction, which concerns only the publisher.
      is NavEvent.ActivityDestroyed -> Unit
      is NavEvent.RootRefused -> Unit
      is NavEvent.RootLifecycleChanged -> Unit
    }
  }

  private fun recordActivityCreated(activity: TrackedActivity) {
    if (resumedActivities.isEmpty()) {
      lastActivity = activity
    }
  }

  /** A paused Activity stays selected unless another is resumed, e.g., in split screen. */
  private fun recordActivityPaused(activity: TrackedActivity) {
    lastActivity = selectedActivity
    resumedActivities -= activity
  }

  private fun recordActivityDestroyed(activity: TrackedActivity) {
    if (selectedActivity === activity || lastActivity === activity) {
      lastActivity = null
    }
    resumedActivities -= activity
  }

  private fun recordRootAdded(event: NavEvent.RootAdded) {
    val root = event.root
    event.newActivityState?.let { state ->
      recordActivityCreated(root.activity)
      if (state.isAtLeast(Lifecycle.State.RESUMED)) {
        recordMovedTo(root.activity)
      }
    }
    root.activity.roots += root
    if (event.rootState == Lifecycle.State.RESUMED) {
      recordRootResumed(root)
    }
  }

  private fun recordRootResumed(root: TrackedNavRoot) {
    // A nav root resumes only after its Activity has resumed. If the Activity isn't resumed here,
    // its resume callback is missing: the Activity is unknown, or it resumed just before watching
    // started.
    if (!isResumed(root.activity)) {
      recordMovedTo(root.activity)
    }
    root.isResumed = true
    recordArrival(root)
  }

  private fun recordRootPaused(root: TrackedNavRoot, hasActivityPaused: Boolean) {
    if (hasActivityPaused) {
      recordActivityPaused(root.activity)
    }
    root.isResumed = false
    // A nav root that pauses along with its Activity is still the one the user was last on there.
    if (!root.isActivity && isResumed(root.activity)) {
      root.arrival = null
    }
  }

  /** Marks [root] ready on its first back stack update, from which it has nav state to publish. */
  private fun recordBackStackUpdated(root: TrackedNavRoot) {
    if (root.isReady) {
      return
    }
    root.isReady = true
    // Beside content the user is already on, a nav root that isn't resumed is, e.g., a preloaded
    // ViewPager2 page, which they arrive at when it resumes.
    if (root.isResumed || !isResumed(root.activity)) {
      recordArrival(root)
    }
  }

  private fun recordRootRemoved(root: TrackedNavRoot) {
    root.activity.roots -= root
    if (root.isActivityUnknown) {
      recordActivityDestroyed(root.activity)
    }
  }

  private fun isResumed(activity: TrackedActivity): Boolean = activity in resumedActivities

  /** Records that the user arrived at [root], unless they're already on it. */
  private fun recordArrival(root: TrackedNavRoot) {
    if (root.arrival == null) {
      root.arrival = ++arrivals
      if (isResumed(root.activity)) {
        recordMovedTo(root.activity)
      }
    }
  }

  /** Records that the user moved to [resumedActivity], which makes it the last resumed Activity. */
  private fun recordMovedTo(resumedActivity: TrackedActivity) {
    resumedActivities -= resumedActivity
    resumedActivities += resumedActivity
  }

  /** The Activities in which to look for the [selectedRoot], in priority order. */
  private fun activitiesTheUserMayBeIn(): List<TrackedActivity> =
    // Prioritize the resumed Activities with the most recently resumed first. If none is resumed,
    // return the lastActivity if non-null.
    resumedActivities.asReversed().ifEmpty { listOfNotNull(lastActivity) }
}

/**
 * An Activity as [NavRootSelector] sees it.
 *
 * Only [NavRootSelector] may write [roots].
 */
internal class TrackedActivity(
  /**
   * Builds the Activity's name in the [NavRootDecisionLog], e.g., HomeActivity. Called only when a
   * line is logged.
   */
  private val name: () -> String,
) {

  val roots = mutableListOf<TrackedNavRoot>()

  /**
   * Of this Activity's [current][TrackedNavRoot.isCurrent] nav roots, the one the user arrived at
   * most recently, preferring nav roots in a dialog window.
   *
   * `null` if this Activity has no current nav root.
   */
  val selectedRoot: TrackedNavRoot?
    get() =
      roots
        .filter { it.isCurrent }
        .maxWithOrNull(compareBy({ it.isInDialogWindow }, { it.arrival }))

  override fun toString(): String = name()
}

/**
 * A [nav root][NavRootInfo] as [NavRootSelector] sees it.
 *
 * Only [NavRootSelector] may write [isResumed], [isReady], and [arrival].
 */
internal class TrackedNavRoot(
  /**
   * Builds the nav root's name in the [NavRootDecisionLog], e.g., HomeFragment#2. Called only when
   * a line is logged.
   */
  private val name: () -> String,
  /**
   * The Activity that displays the nav root's content, or, if the nav root is an Activity, the nav
   * root itself.
   *
   * If that Activity is unknown, a stand-in that only this nav root belongs to.
   */
  val activity: TrackedActivity,
  /** Whether the nav root is its Activity, rather than a Fragment the Activity hosts. */
  val isActivity: Boolean = false,
  /**
   * Whether the nav root's content is in a window of its own above its Activity's window, as a
   * `DialogFragment`'s content is.
   */
  val isInDialogWindow: Boolean = false,
  /**
   * Whether the nav root's Activity is unknown. If it is, [activity] will be a stand-in that only
   * this nav root belongs to, and the nav root's lifecycle stands in for the Activity's.
   */
  val isActivityUnknown: Boolean = false,
) {

  var isResumed: Boolean = false

  /**
   * Whether the nav root has nav state to publish, i.e., has had at least one back stack update.
   */
  var isReady: Boolean = false

  /**
   * When the user arrived at this nav root, relative to others, or `null` if they haven't yet or
   * have since moved to other content in the same Activity.
   */
  var arrival: Long? = null

  /**
   * Whether the user is on this nav root, or was on it when its Activity paused, and it has nav
   * state to publish. Only a current nav root may be its Activity's
   * [selected root][TrackedActivity.selectedRoot].
   */
  val isCurrent: Boolean
    get() = isReady && arrival != null

  override fun toString(): String = name()
}
