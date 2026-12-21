package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Lifecycle.Event.ON_CREATE
import androidx.lifecycle.Lifecycle.Event.ON_DESTROY
import androidx.lifecycle.Lifecycle.Event.ON_PAUSE
import androidx.lifecycle.Lifecycle.Event.ON_RESUME
import androidx.lifecycle.Lifecycle.Event.ON_START
import androidx.lifecycle.Lifecycle.Event.ON_STOP
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import io.sentry.IScope
import io.sentry.IScopes
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * Converts signals from host app Activities, [nav roots][NavRootInfo], and `SentryNavEffect` into
 * [NavEvent]s.
 *
 * Those events can be used to designate a single nav root as currently "selected". The selected
 * root is the only root authorized to publish its nav data to the Android SDK's globally shared
 * [IScope]. All other roots must stage their data until they're selected.
 *
 * Note: This class also manages the nav state publishing pipeline described below. Doing so here
 * lets us avoid some callback boilerplate. Change that going forward as needed.
 *
 * **The nav state publishing system**
 *
 * Each `SentryNavEffect` writes to its own [NavScopes] instance as if it were the only
 * `SentryNavEffect` in the host app's process. In reality, however, a host app might have multiple
 * `SentryNavEffects` active at the same time.
 *
 * `NavScopes` is responsible for ensuring that simultaneously active `SentryNavEffect`s don't
 * interfere with one another. The nav state publishing system implements the actual coordinating
 * logic, including the rules for deciding which effect can publish and when.
 *
 * Here are the moving parts:
 * ```text
 *  Activity callbacks      Nav root's            SentryNavEffect
 *   (every Activity)        lifecycle            (via NavScopes)
 *           │                   │                       │
 *           ▼                   │ ON_RESUME,            │ register(),
 * ┌────────────────────┐        │ ON_PAUSE,             │ onBackStackUpdate(),
 * │ NavActivityWatcher │        │ ON_DESTROY,           │ dispose()
 * │                    │        │ etc.                  │
 * │  hides API level   │        │                       │
 * │    differences     │        │                       │
 * └─────────┬──────────┘        │                       │
 *           └───────────────────┼───────────────────────┘
 *                               │
 *                           raw signal
 *                               │
 *                               ▼
 *               ┌──────────────────────────────┐
 *               │        NavEventSource        │
 *               │                              │
 *               │ turns Android's signals into │
 *               │       plain NavEvents        │
 *               └───────────────┬──────────────┘
 *                               │
 *                           NavEvent
 *                               │
 *                               ▼
 *               ┌──────────────────────────────┐
 *               │       NavRootSelector        │
 *               │                              │
 *               │    interprets events and     │
 *               │    derives selectedRoot      │─ logs events ───┐
 *               └───────────────┬──────────────┘                 │
 *                               │                                ▼
 *                      NavEvent + selectedRoot        ┌────────────────────┐
 *                               │                     │ NavRootDecisionLog │
 *                               ▼                     └────────────────────┘
 *               ┌──────────────────────────────┐                 ▲
 *               │       NavRootPublisher       │                 │
 *               │                              │                 │
 *               │   unpublishes old selected   │─ logs updates ──┘
 *               │   root state and publishes   │
 *               │   new selected root state    │
 *               └───────────────┬──────────────┘
 *                               │
 *                               ▼
 *                         shared IScope
 * ```
 *
 * See the package README for details about the selection policy and its rationale.
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. All callers must confine their access to the same thread.
 */
internal class NavEventSource(
  private val decisionLog: NavRootDecisionLog = DefaultNavRootDecisionLog(),
  /** The API level that decides which Activity lifecycle callbacks we should expect. */
  @VisibleForTesting apiLevel: Int = Build.VERSION.SDK_INT,
) {

  private val selector = NavRootSelector(decisionLog)

  private val publisher = NavRootPublisher(decisionLog)

  private val activities = WeakHashMap<Activity, TrackedActivity>()

  private val activityWatcher =
    NavActivityWatcher(
      onActivityCreated = { send(NavEvent.ActivityCreated(it.asTrackedActivity())) },
      onActivityResumed = { send(NavEvent.ActivityResumed(it.asTrackedActivity())) },
      // Activities missing from `activities` are unknown to the selector, so they can't be
      // selected, and their pause or destruction is skipped.
      onActivityPaused = { activity ->
        activities[activity]?.let { send(NavEvent.ActivityPaused(it)) }
      },
      onActivityDestroying = { activity ->
        activities[activity]?.let { send(NavEvent.ActivityDestroying(it)) }
      },
      // An Activity not in [activities] can still have a `ui.load` transaction that blocked a nav
      // transaction, so its destruction is always reported.
      onActivityDestroyed = { activity ->
        val trackedActivity = activities.remove(activity) ?: activity.newTrackedActivity()
        send(NavEvent.ActivityDestroyed(trackedActivity))
      },
      apiLevel = apiLevel,
    )

  /**
   * The number of nav roots that have been registered so far under each nav root name.
   *
   * [register] uses it to number each nav root, e.g., `HomeActivity#2`, so that the [decisionLog]
   * can distinguish nav roots with the same name, such as a recreated Activity.
   */
  private val registrationsByName = mutableMapOf<String, Int>()

  /**
   * Registers a [nav root][rootInfo] with the nav state publishing system until the returned
   * registration is [disposed][NavRootRegistration.dispose]. The nav root's [navState] will be
   * published whenever the nav root is selected and the registration remains active.
   *
   * Returns `null` if the nav root's lifecycle has already been destroyed.
   */
  fun register(
    scopes: IScopes,
    rootInfo: NavRootInfo,
    navState: IStagedNavState,
  ): NavRootRegistration? {
    val lifecycle = rootInfo.lifecycle
    val activity = rootInfo.activity
    // An unknown Activity's lifecycle comes entirely from the nav root's lifecycle, so the nav root
    // counts as its Activity.
    val isActivity = activity == null || (activity as? LifecycleOwner)?.lifecycle === lifecycle
    val name =
      rootInfo.name
        ?: when {
          isActivity -> "NavRoot"
          rootInfo.isInDialogWindow -> "Dialog"
          else -> "Fragment"
        }

    if (lifecycle.currentState == Lifecycle.State.DESTROYED) {
      send(NavEvent.RootRefused(name))
      return null
    }

    activity?.application?.let { activityWatcher.watch(it) }

    val number = (registrationsByName[name] ?: 0) + 1
    registrationsByName[name] = number
    val isActivityNew = activity == null || activity !in activities

    val root =
      TrackedNavRoot(
        name = { "$name#$number" },
        activity =
          activity?.asTrackedActivity()
            ?: TrackedActivity { "the unknown Activity of $name#$number" },
        isActivity = isActivity,
        isInDialogWindow = rootInfo.isInDialogWindow,
      )

    // Only report the nav root once addObserver() succeeds, so that if addObserver() throws the
    // selector and publisher aren't left with a nav root whose lifecycle won't be observed.
    val registration = LifecycleNavRootRegistration(root, lifecycle, activity)
    lifecycle.addObserver(registration)
    registration.isObserving = true

    val state = lifecycle.currentState

    send(
      NavEvent.RootAdded(
        root = root,
        rootState = state,
        newActivityState =
          if (isActivityNew) {
            (activity as? LifecycleOwner)?.lifecycle?.currentState ?: Lifecycle.State.CREATED
          } else {
            null
          },
        navState = navState,
        scopes = scopes,
      ),
    )

    return registration
  }

  /** Passes [event] to the [selector], then passes it to the [publisher] with the selection. */
  private fun send(event: NavEvent) = publisher.handle(event, selectedRoot = selector.handle(event))

  private fun Activity.asTrackedActivity(): TrackedActivity =
    activities.getOrPut(this) { newTrackedActivity() }

  private fun Activity.newTrackedActivity(): TrackedActivity {
    // We capture the class, not the Activity. A TrackedActivity is a value in the weakly keyed
    // activities map, and a value that referenced its key would keep the Activity alive.
    val activityClass = javaClass
    return TrackedActivity { activityClass.debugName }
  }

  /** Reports [root]'s lifecycle events until this registration is [disposed][dispose]. */
  private inner class LifecycleNavRootRegistration(
    private val root: TrackedNavRoot,
    private val lifecycle: Lifecycle,
    activity: Activity?,
  ) : NavRootRegistration, LifecycleEventObserver {

    /**
     * Set once `addObserver()` returns. A lifecycle in the middle of a dispatch replays its earlier
     * events after that, so this doesn't mean that the replay is over.
     */
    var isObserving = false

    private val isActivityUnknown = activity == null

    /** Weak, as this registration may outlive the Activity if disposing it fails. */
    private val activityLifecycleOwner = WeakReference(activity as? LifecycleOwner)

    private var isDisposed = false

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
      // Events that addObserver() replays before it returns are ignored because register() reports
      // the lifecycle's state itself. If handling one of them published and publishing threw,
      // register() would throw before returning the registration, so its caller couldn't dispose
      // the registration.
      if (!isObserving || isDisposed) {
        return
      }
      when (event) {
        ON_RESUME -> send(NavEvent.RootResumed(root))
        ON_PAUSE -> send(NavEvent.RootPaused(root, hasActivityPaused()))
        ON_DESTROY -> dispose()
        ON_CREATE,
        ON_START,
        ON_STOP -> send(NavEvent.RootLifecycleChanged(root, event))
        else -> Unit
      }
    }

    /**
     * Whether [root]'s Activity paused along with [root].
     *
     * **Return value by case**
     *
     * The value can't come from the Activity's own pause callback, which is missing or arrives too
     * late in some cases:
     *
     * - If the Activity is unknown, it has no pause callback, and the value will be `true`.
     *
     * - Otherwise, the value will be `true` if the Activity's lifecycle state is no longer
     *   `RESUMED` when [root] pauses. If [root]'s lifecycle is nested in the Activity's, e.g., if
     *   [root] is in a Nav2 destination, this is true before the Activity's pause callback has been
     *   called.
     *
     * - If the Activity isn't a `LifecycleOwner`, or is no longer referenced, the value will be
     *   `false`.
     */
    private fun hasActivityPaused(): Boolean {
      val state = activityLifecycleOwner.get()?.lifecycle?.currentState
      return isActivityUnknown || (state != null && state != Lifecycle.State.RESUMED)
    }

    override fun onBackStackUpdate() {
      if (!isDisposed) {
        send(NavEvent.BackStackUpdated(root))
      }
    }

    override fun dispose() {
      if (isDisposed) {
        return
      }
      isDisposed = true
      lifecycle.removeObserver(this)
      send(NavEvent.RootRemoved(root, isActivityUnknown))
    }
  }
}

/**
 * A nav root's registration with [NavEventSource], from [NavEventSource.register] until it's
 * [disposed][dispose] or the nav root's lifecycle is destroyed.
 */
internal interface NavRootRegistration {

  /**
   * Must be called before each back stack update.
   *
   * The nav root's nav state can be published only after the first call.
   */
  fun onBackStackUpdate()

  /**
   * Unregisters the nav root and unpublishes its nav state.
   *
   * Calls [IStagedNavState.onUnregistered] even if unpublishing throws. Repeated calls do nothing.
   */
  fun dispose()
}
