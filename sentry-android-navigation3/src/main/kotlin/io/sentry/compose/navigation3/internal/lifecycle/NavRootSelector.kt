package io.sentry.compose.navigation3.internal.lifecycle

import androidx.lifecycle.Lifecycle

/**
 * Interprets the [NavEvent]s reported by [NavEventTranslator] into facts about the host app's
 * Activities and nav roots. It derives the [selectedRoot] from those facts, i.e., the nav root
 * eligible to publish its data to the globally shared `IScope` (roughly, the nav root the user is
 * currently on).
 *
 * [handle] records what each event says, in any order Android produces, then logs the event with
 * the resulting selection in the [NavRootDecisionLog] and passes both on to [next]. The methods
 * that record events only store facts and make no decisions, so [selectedRoot] is the only place
 * where the policy is applied.
 */
@Suppress("TooManyFunctions")
internal class NavRootSelector(
  /** Logs a line in the [NavRootDecisionLog]. */
  private val log: (line: () -> String) -> Unit,
  /** Receives each event once it's recorded, with the nav root selected after it. */
  private val next: (event: NavEvent, selectedRoot: NavRoot?) -> Unit,
) {

  /**
   * The resumed Activities, the one the user was last seen to move to last: it resumed, or they
   * arrived at a nav root in it. Usually at most one, but several in, e.g., split screen.
   */
  private val resumedActivities = mutableListOf<NavActivity>()

  /** How many times the user has arrived at a nav root, to order their arrivals. */
  private var arrivals = 0L

  /**
   * The Activity the user is taken to be in, whether or not it has a nav root. `null` from when
   * it's destroyed until another one is created or resumed.
   */
  var selectedActivity: NavActivity? = null
    private set

  // TODO ADAM: Make the algorithm for selecting the current root more obvious / apparent.

  /**
   * The nav root the user is on, or `null` if they're on content without one.
   *
   * It's in [selectedActivity]. If that one has no nav root to show, it's in another Activity
   * that's still resumed beside it, e.g., in split screen, since the user may still be on that one.
   */
  val selectedRoot: NavRoot?
    get() =
      resumedActivities.asReversed().firstNotNullOfOrNull { it.selectedRoot }
        ?: selectedActivity?.selectedRoot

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
      is NavEvent.ActivityResumed -> selectActivity(event.activity)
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
      selectedActivity = activity
    }
  }

  /** A paused Activity stays selected unless another is resumed, e.g., in split screen. */
  private fun recordActivityPaused(activity: NavActivity) {
    resumedActivities -= activity
    selectedActivity = resumedActivities.lastOrNull() ?: selectedActivity
  }

  private fun recordActivityDestroyed(activity: NavActivity) {
    resumedActivities -= activity
    if (selectedActivity === activity) {
      selectedActivity = resumedActivities.lastOrNull()
    }
  }

  private fun recordRootAdded(event: NavEvent.RootAdded) {
    val root = event.root
    event.newActivityState?.let { state ->
      recordActivityCreated(root.activity)
      if (state.isAtLeast(Lifecycle.State.RESUMED)) {
        selectActivity(root.activity)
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
      selectActivity(root.activity)
    }
    root.isResumed = true
    arriveAt(root)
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
      arriveAt(root)
    }
  }

  private fun recordRootRemoved(root: NavRoot, isActivityUnknown: Boolean) {
    root.activity.roots -= root
    if (isActivityUnknown) {
      recordActivityDestroyed(root.activity)
    }
  }

  private fun isResumed(activity: NavActivity): Boolean = activity in resumedActivities

  private fun arriveAt(root: NavRoot) {
    if (root.arrival == null) {
      root.arrival = ++arrivals
      if (isResumed(root.activity)) {
        selectActivity(root.activity)
      }
    }
  }

  private fun selectActivity(resumedActivity: NavActivity) {
    resumedActivities -= resumedActivity
    resumedActivities += resumedActivity
    selectedActivity = resumedActivity
  }
}

/** An Activity as [NavRootSelector] sees it. */
internal class NavActivity(private val name: String) {

  val roots = mutableListOf<NavRoot>()

  /**
   * The nav root the user arrived at last in this Activity, where one in a dialog window outranks
   * the others. `null` if they're on content without a nav root.
   */
  val selectedRoot: NavRoot?
    get() =
      roots
        .filter { it.isReady && it.arrival != null }
        .maxWithOrNull(compareBy({ it.isInDialogWindow }, { it.arrival }))

  override fun toString(): String = name
}

// TODO ADAM: Don't love this name.
/** A nav root as [NavRootSelector] sees it. See [NavRootInfo] for what a nav root is. */
internal class NavRoot(
  private val name: String,
  val activity: NavActivity,
  /** Whether the nav root is its Activity, rather than a Fragment the Activity hosts. */
  val isActivity: Boolean = false,
  val isInDialogWindow: Boolean = false,
) {

  var isResumed: Boolean = false

  /** Whether the nav root has nav state to publish, i.e., has had a back stack update. */
  var isReady: Boolean = false

  /**
   * When the user arrived at this nav root, relative to others, or `null` if they haven't yet or
   * have since moved to other content in the same Activity.
   */
  var arrival: Long? = null

  override fun toString(): String = name
}
