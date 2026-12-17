package io.sentry.compose.navigation3.internal.lifecycle

/**
 * Facts about the host app's Activities and nav roots, and the policy that selects the nav root the
 * user is on from them: [selectedRoot].
 *
 * The `on…` methods only record facts. They can be called in any order Android produces, and none
 * of them decides anything, so [selectedRoot] is the only place to look for the policy.
 */
@Suppress("TooManyFunctions")
internal class NavRootSelector {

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

  fun onActivityCreated(activity: NavActivity) {
    if (resumedActivities.isEmpty()) {
      selectedActivity = activity
    }
  }

  fun onActivityResumed(activity: NavActivity) {
    selectActivity(activity)
  }

  /** A paused Activity stays selected unless another is resumed, e.g., in split screen. */
  fun onActivityPaused(activity: NavActivity) {
    resumedActivities -= activity
    selectedActivity = resumedActivities.lastOrNull() ?: selectedActivity
  }

  fun onActivityDestroyed(activity: NavActivity) {
    resumedActivities -= activity
    if (selectedActivity === activity) {
      selectedActivity = resumedActivities.lastOrNull()
    }
  }

  fun isResumed(activity: NavActivity): Boolean = activity in resumedActivities

  fun onRootAdded(root: NavRoot) {
    root.activity.roots += root
  }

  /** Records that [root] has nav state to publish. */
  fun onRootReady(root: NavRoot) {
    root.isReady = true
    // Beside content the user is already on, a nav root that isn't resumed is, e.g., a preloaded
    // ViewPager2 page, which they arrive at when it resumes.
    if (root.isResumed || !isResumed(root.activity)) {
      arriveAt(root)
    }
  }

  fun onRootResumed(root: NavRoot) {
    root.isResumed = true
    arriveAt(root)
  }

  fun onRootPaused(root: NavRoot) {
    root.isResumed = false
    // A nav root that pauses along with its Activity is still the one the user was last on there.
    if (!root.isActivity && isResumed(root.activity)) {
      root.arrival = null
    }
  }

  fun onRootRemoved(root: NavRoot) {
    root.activity.roots -= root
  }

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
