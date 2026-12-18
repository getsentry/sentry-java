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
import io.sentry.util.ExceptionUtils
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * Converts signals from host app Activities, [nav roots][NavRootInfo], and `SentryNavEffect` into
 * [NavEvent]s.
 *
 * Those events can be used to designate a single nav root as "selected", and to update which root
 * is selected as new events arrive. The selected root is the only root authorized to publish its
 * nav data to the Android SDK's globally shared [IScope].
 *
 * **The nav state publishing subsystem**
 *
 * Each `SentryNavEffect` writes to its own [NavScopes] instance as if it were the only
 * `SentryNavEffect` in the host app's process. In reality, however, a host app might have multiple
 * `SentryNavEffects` active at the same time.
 *
 * `NavScopes` is responsible for ensuring that simultaneously active `SentryNavEffect`s don't
 * interfere with one another by allowing at most one effect to publish to the globally shared
 * `IScope` at a time. The nav publishing subsystem implements the actual coordinating logic,
 * including the rules for deciding which effect can publish and when.
 *
 * Here are the moving parts:
 * ```text
 *  Activity callbacks      Nav root's            SentryNavEffect
 *   (every Activity)        lifecycle            (via NavScopes)
 *           │                   │                       │
 *           ▼                   │ ON_RESUME,            │ register(),
 * ┌────────────────────┐        │ ON_PAUSE,             │ onBackStackUpdate(),
 * │ NavActivityWatcher │        │ ON_DESTROY            │ dispose()
 * │                    │        │                       │
 * │  hides API level   │        │                       │
 * │    differences     │        │                       │
 * └─────────┬──────────┘        │                       │
 *           └───────────────────┼───────────────────────┘
 *                               │
 *                           raw signal
 *                               │
 *                               ▼
 *               ┌──────────────────────────────┐
 *               │        NavRootEvents         │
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
 *               │   unpublishes the old nav    │─ logs updates ──┘
 *               │  root's state and publishes  │
 *               │   the new nav root's state   │
 *               └───────────────┬──────────────┘
 *                               │
 *                               ▼
 *                         shared IScope
 * ```
 *
 * See the package README for details about the selection policy and its rationales.
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. All callers should confine their access to the same thread.
 */
internal class NavRootEvents(
  private val decisionLog: NavRootDecisionLog = DefaultNavRootDecisionLog,
  /** The API level that decides which Activity lifecycle callbacks we should expect. */
  @VisibleForTesting apiLevel: Int = Build.VERSION.SDK_INT,
) {

  private val selector = NavRootSelector(::log, NavRootPublisher(::log)::handle)

  /** Weak, as `NavRootEvents` outlives the Activities. */
  private val activities = WeakHashMap<Activity, NavActivity>()

  private val activityWatcher =
    NavActivityWatcher(
      onActivityCreated = { selector.handle(NavEvent.ActivityCreated(it.asNavActivity())) },
      onActivityResumed = { selector.handle(NavEvent.ActivityResumed(it.asNavActivity())) },
      // An Activity not in [activities] opened before the watcher started watching, and isn't
      // selected, so its pause or destruction changes nothing.
      onActivityPaused = { activity ->
        activities[activity]?.let { selector.handle(NavEvent.ActivityPaused(it)) }
      },
      onActivityDestroying = { activity ->
        activities[activity]?.let { selector.handle(NavEvent.ActivityDestroying(it)) }
      },
      // An Activity not in [activities] can still have a `ui.load` transaction that blocked a nav
      // transaction, so its destruction is always reported.
      onActivityDestroyed = { activity ->
        val navActivity = activities.remove(activity) ?: NavActivity(activity.debugName)
        selector.handle(NavEvent.ActivityDestroyed(navActivity))
      },
      apiLevel = apiLevel,
    )

  /**
   * The number of nav roots that have been registered so far under each nav root name.
   *
   * [register] uses it to number each nav root, e.g., `HomeActivity#2`, so that the [decisionLog]
   * can tell apart nav roots with the same name, such as a recreated Activity's.
   */
  private val registrationsByName = mutableMapOf<String, Int>()

  /**
   * The [IScopes] whose options [decisionLog] uses. We retain a reference so we can continue to log
   * even when no nav root is registered.
   */
  private var decisionLogScopes: IScopes? = null

  /**
   * Registers the nav root [rootInfo] describes until it's disposed or its lifecycle is destroyed,
   * with the [navState] to publish while the user is on it.
   *
   * Publishes nothing itself, so that publishing can't throw before the caller has the registration
   * to dispose. The nav root can first be published when it reports its first back stack update.
   *
   * Returns `null` if the lifecycle is already destroyed.
   */
  fun register(
    scopes: IScopes,
    rootInfo: NavRootInfo,
    navState: IStagedNavState,
  ): NavRootRegistration? {
    val lifecycle = rootInfo.lifecycle
    val activity = rootInfo.activity
    val name = rootInfo.name ?: "NavRoot"
    decisionLogScopes = scopes

    if (lifecycle.currentState == Lifecycle.State.DESTROYED) {
      selector.handle(NavEvent.RootRefused(name))
      return null
    }

    activity?.application?.let { activityWatcher.watch(it) }

    val number = (registrationsByName[name] ?: 0) + 1
    registrationsByName[name] = number
    val isActivityNew = activity == null || activity !in activities

    val root =
      NavRoot(
        name = "$name#$number",
        activity =
          activity?.asNavActivity() ?: NavActivity("the unknown Activity of $name#$number"),
        // Without a known Activity, the nav root's own lifecycle stands in for its Activity's.
        isActivity = activity == null || (activity as? LifecycleOwner)?.lifecycle === lifecycle,
        isInDialogWindow = rootInfo.isInDialogWindow,
      )

    // Only report the nav root once addObserver() succeeds, so that if addObserver() throws, the
    // selector and publisher aren't left with a nav root whose lifecycle is never observed.
    val registration = Registration(root, activity, lifecycle)
    lifecycle.addObserver(registration)
    registration.isObserving = true

    val state = lifecycle.currentState

    selector.handle(
      NavEvent.RootAdded(
        root = root,
        state = state.name,
        newActivityState =
          when {
            !isActivityNew -> null
            (activity as? LifecycleOwner)?.lifecycle?.currentState == Lifecycle.State.RESUMED ->
              NavEvent.NewActivityState.RESUMED
            else -> NavEvent.NewActivityState.CREATED
          },
        isRootResumed = state == Lifecycle.State.RESUMED,
        navState = navState,
        scopes = scopes,
      ),
    )

    return registration
  }

  private fun Activity.asNavActivity(): NavActivity =
    activities.getOrPut(this) { NavActivity(debugName) }

  /**
   * Logs the line [line] builds in the [decisionLog], with the options of the scopes last
   * registered with.
   *
   * Ignores what logging throws: the log calls the host app's logger, which must not keep nav state
   * from being published.
   */
  @Suppress("TooGenericExceptionCaught")
  private fun log(line: () -> String) {
    val scopes = decisionLogScopes ?: return
    try {
      decisionLog.log(scopes.options, line)
    } catch (t: Throwable) {
      ExceptionUtils.rethrowIfFatal(t)
    }
  }

  /** Reports the lifecycle of [root] until it's disposed. */
  private inner class Registration(
    private val root: NavRoot,
    activity: Activity?,
    private val lifecycle: Lifecycle,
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
      // Events that addObserver() replays before it returns are ignored, because register() reports
      // the lifecycle's state itself. If handling one of them published and publishing threw,
      // register() would throw before returning the registration, so its caller couldn't dispose
      // the registration.
      if (!isObserving || isDisposed) {
        return
      }
      when (event) {
        ON_RESUME -> selector.handle(NavEvent.RootResumed(root))
        ON_PAUSE -> selector.handle(NavEvent.RootPaused(root, hasActivityPaused()))
        ON_DESTROY -> dispose()
        ON_CREATE -> selector.handle(NavEvent.RootLifecycleChanged(root, "created"))
        ON_START -> selector.handle(NavEvent.RootLifecycleChanged(root, "started"))
        ON_STOP -> selector.handle(NavEvent.RootLifecycleChanged(root, "stopped"))
        else -> Unit
      }
    }

    /**
     * Whether the Activity paused along with this nav root. Its own callback is missing if it's
     * unknown, and comes later than this nav root's if their lifecycles are linked, e.g., if the
     * nav root is in a Nav2 destination.
     */
    private fun hasActivityPaused(): Boolean {
      val state = activityLifecycleOwner.get()?.lifecycle?.currentState
      return isActivityUnknown || (state != null && state != Lifecycle.State.RESUMED)
    }

    override fun onBackStackUpdate() {
      if (!isDisposed) {
        selector.handle(NavEvent.BackStackUpdated(root))
      }
    }

    override fun dispose() {
      if (isDisposed) {
        return
      }
      isDisposed = true
      lifecycle.removeObserver(this)
      selector.handle(NavEvent.RootRemoved(root, isActivityUnknown))
    }
  }
}

/**
 * A nav root's registration with [NavRootEvents], from [NavRootEvents.register] until it's
 * [disposed][dispose] or the nav root's lifecycle is destroyed.
 */
internal interface NavRootRegistration {

  /** Must be called before each back stack update. The first one gives the nav root nav state. */
  fun onBackStackUpdate()

  /**
   * Unregisters the nav root and unpublishes its nav state. Calls [IStagedNavState.onUnregistered]
   * even if unpublishing throws. Repeated calls do nothing.
   */
  fun dispose()
}
