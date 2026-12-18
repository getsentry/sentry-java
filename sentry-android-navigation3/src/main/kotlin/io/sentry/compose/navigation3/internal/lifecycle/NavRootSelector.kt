package io.sentry.compose.navigation3.internal.lifecycle

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.Lifecycle

/**
 * Responsible for choosing the current [selectedRoot] based on the [NavEvent]s it receives from
 * [NavEventSource].
 */
@Suppress("TooManyFunctions")
internal class NavRootSelector(
  /** Logs the produced string with the [NavRootDecisionLog]. */
  private val log: (line: () -> String) -> Unit,
  /**
   * Called by this selector for every [NavEvent] it handles.
   *
   * Passes the `selectedRoot` that was chosen based on `event`. The `selectedRoot` may or may not
   * change between invocations.
   */
  private val next: (event: NavEvent, selectedRoot: NavRoot?) -> Unit,
) {

  /**
   * The nav root eligible to publish its data to the Android SDK's globally shared `IScope`
   * (roughly, the nav root the user is currently on).
   *
   * `null` while the user is on content without a ready nav root, e.g., in an Activity with no
   * `SentryNavEffect`, on a screen whose `SentryNavEffect` hasn't sent its first back stack update,
   * or before any Activity has been [selected][selectedActivity].
   */
  val selectedRoot: NavRoot?
    get() = activitiesTheUserMayBeIn().firstNotNullOfOrNull { it.selectedRoot }

  /**
   * The Activity the user is taken to be in, whether that Activity has a nav root or not.
   *
   * `null` until an Activity is created or resumed. Also `null` after the selected Activity is
   * destroyed, if no other Activity is resumed then, until another Activity is created or resumed.
   */
  @VisibleForTesting
  val selectedActivity: NavActivity?
    get() = activitiesTheUserMayBeIn().firstOrNull()

  /**
   * The Activity the user was last in, which is [selectedActivity] while no Activity is resumed.
   *
   * While an Activity is resumed, this field is ignored and may be out of date.
   */
  private var lastActivity: NavActivity? = null

  /**
   * Activities reported by incoming [NavEvent]s that are currently resumed (as far as the events
   * show).
   *
   * Ordered based on when each Activity last resumed (or the nav root in it), with the last entry
   * being the Activity that resumed most recently.
   */
  private val resumedActivities = mutableListOf<NavActivity>()

  /** How many times the user has arrived at a nav root. */
  private var arrivals = 0L

  /** Called by [NavEventSource] when it receives a new event. */
  fun handle(event: NavEvent) {
    record(event)
    val selected = selectedRoot
    log {
      val activity = selected?.activity ?: selectedActivity
      "$event; selected: ${selected ?: "no nav root"} in ${activity ?: "no Activity"}"
    }
    next(event, selected)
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
      is NavEvent.RootRemoved -> recordRootRemoved(event.root, event.isActivityUnknown)
      // ActivityDestroying already recorded the destruction. The destroyed Activity's `ui.load`
      // transaction may have blocked a nav transaction, which concerns only the publisher.
      is NavEvent.ActivityDestroyed -> Unit
      is NavEvent.RootRefused -> Unit
      is NavEvent.RootLifecycleChanged -> Unit
    }
  }

  private fun recordActivityCreated(activity: NavActivity) {
    if (resumedActivities.isEmpty()) {
      lastActivity = activity
    }
  }

  /** A paused Activity stays selected unless another is resumed, e.g., in split screen. */
  private fun recordActivityPaused(activity: NavActivity) {
    lastActivity = selectedActivity
    resumedActivities -= activity
  }

  private fun recordActivityDestroyed(activity: NavActivity) {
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

  private fun recordRootResumed(root: NavRoot) {
    // A nav root resumes only after its Activity has resumed. If the Activity isn't resumed here,
    // its resume callback is missing: the Activity is unknown, or it resumed just before watching
    // started.
    if (!isResumed(root.activity)) {
      recordMovedTo(root.activity)
    }
    root.isResumed = true
    recordArrival(root)
  }

  private fun recordRootPaused(root: NavRoot, hasActivityPaused: Boolean) {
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
  private fun recordBackStackUpdated(root: NavRoot) {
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

  private fun recordRootRemoved(root: NavRoot, isActivityUnknown: Boolean) {
    root.activity.roots -= root
    if (isActivityUnknown) {
      recordActivityDestroyed(root.activity)
    }
  }

  private fun isResumed(activity: NavActivity): Boolean = activity in resumedActivities

  /** Records that the user arrived at [root], unless they're already on it. */
  private fun recordArrival(root: NavRoot) {
    if (root.arrival == null) {
      root.arrival = ++arrivals
      if (isResumed(root.activity)) {
        recordMovedTo(root.activity)
      }
    }
  }

  /** Records that the user moved to [resumedActivity], which makes it the last resumed Activity. */
  private fun recordMovedTo(resumedActivity: NavActivity) {
    resumedActivities -= resumedActivity
    resumedActivities += resumedActivity
  }

  /** The Activities in which to look for the [selectedRoot], in priority order. */
  private fun activitiesTheUserMayBeIn(): List<NavActivity> =
    // Prioritize the resumed Activities with the most recently resumed first. If none is resumed,
    // return the lastActivity if non-null.
    resumedActivities.asReversed().ifEmpty { listOfNotNull(lastActivity) }
}

/** An Activity as [NavRootSelector] sees it. */
internal class NavActivity(private val name: String) {

  val roots = mutableListOf<NavRoot>()

  /**
   * Of this Activity's [current][NavRoot.isCurrent] nav roots, the one the user arrived at most
   * recently, preferring nav roots in a dialog window.
   *
   * `null` if this Activity has no current nav root.
   */
  val selectedRoot: NavRoot?
    get() =
      roots
        .filter { it.isCurrent }
        .maxWithOrNull(compareBy({ it.isInDialogWindow }, { it.arrival }))

  override fun toString(): String = name
}

/** A [nav root][NavRootInfo] as [NavRootSelector] sees it. */
internal class NavRoot(
  // TODO ADAM: KDoc.
  private val name: String,
  // TODO ADAM: KDoc (esp w/r/t isActivity below).
  val activity: NavActivity,
  /** Whether the nav root is its Activity, rather than a Fragment the Activity hosts. */
  val isActivity: Boolean = false,
  // TODO ADAM: KDoc.
  val isInDialogWindow: Boolean = false,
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
   * Whether the user is on this nav root within its Activity: it's ready, and they've arrived at
   * it.
   */
  val isCurrent: Boolean
    get() = isReady && arrival != null

  override fun toString(): String = name
}
