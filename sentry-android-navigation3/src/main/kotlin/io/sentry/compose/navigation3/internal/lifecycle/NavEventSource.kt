package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Lifecycle.Event.ON_CREATE
import androidx.lifecycle.Lifecycle.Event.ON_DESTROY
import androidx.lifecycle.Lifecycle.Event.ON_PAUSE
import androidx.lifecycle.Lifecycle.Event.ON_RESUME
import androidx.lifecycle.Lifecycle.Event.ON_START
import androidx.lifecycle.Lifecycle.Event.ON_STOP
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import io.sentry.IScopes
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * Converts signals into [NavEvent]s that can be processed by the [NavStatePipeline].
 *
 * Signals come from host app Activity callbacks, `SentryNavEffect` updates, and the lifecycles of
 * [nav effect owners][NavEffectOwner]. The set of signals we listen to depends on the requirements
 * of the pipeline – specifically, the inputs it needs in order to decide which `SentryNavEffect`
 * should be allowed to publish its state to the shared `IScope`. See the [NavEffectSelector] for
 * the exact policy.
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. All of its signals must arrive on the same thread, and it
 * must call `onEvent` on that thread. In practice, that means access must be confined to the main
 * thread.
 */
internal class NavEventSource(
  /**
   * Called for each [NavEvent] this source produces.
   *
   * Events are produced synchronously in the same order as their signals arrive.
   */
  private val onEvent: (NavEvent) -> Unit,
  /** The API level that decides which Activity lifecycle callbacks we should expect. */
  apiLevel: Int = Build.VERSION.SDK_INT,
) {

  private val activities = WeakHashMap<Activity, TrackedActivity>()

  private val activityWatcher =
    NavActivityWatcher(
      onActivityCreated = { onEvent(NavEvent.ActivityCreated(it.asTrackedActivity())) },
      onActivityResumed = { onEvent(NavEvent.ActivityResumed(it.asTrackedActivity())) },
      // An Activity missing from `activities` has never been reported, so its pause or destruction
      // isn't reported either.
      onActivityPaused = { activity ->
        activities[activity]?.let { onEvent(NavEvent.ActivityPaused(it)) }
      },
      onActivityDestroying = { activity ->
        activities[activity]?.let { onEvent(NavEvent.ActivityDestroying(it)) }
      },
      // An Activity not in [activities] can still have a `ui.load` transaction that blocked a nav
      // transaction, so its destruction is always reported.
      onActivityDestroyed = { activity ->
        val trackedActivity = activities.remove(activity) ?: activity.newTrackedActivity()
        onEvent(NavEvent.ActivityDestroyed(trackedActivity))
      },
      apiLevel = apiLevel,
    )

  /**
   * The [owners][NavEffectOwner] of the nav effects passed to [register] so far, by owner
   * lifecycle.
   */
  private val owners = WeakHashMap<Lifecycle, NumberedOwner>()

  /**
   * The name of each Activity numbered so far, e.g., `HomeActivity#2`.
   *
   * An Activity keeps its name even if it isn't in [activities], i.e., before any event has
   * reported it and after its destruction.
   */
  private val activityNames = WeakHashMap<Activity, String>()

  /**
   * The number of Activities and other nav effect owners numbered so far under each name.
   *
   * The numbers let the [NavDecisionLog] distinguish instances with the same name, such as an
   * Activity before it's been recreated vs after. An Activity and an owner that isn't an Activity
   * share one count if they have the same name, so that no two instances get the same numbered
   * name.
   */
  private val instanceCountByName = mutableMapOf<String, Int>()

  /**
   * Registers the [owner]'s `SentryNavEffect` so that it can be tracked by the [NavStatePipeline].
   *
   * Registration emits an initial [NavEvent.EffectRegistered] with the provided [navState] and
   * [scopes]. Subsequent events for the effect are emitted until the returned registration is
   * [disposed][NavEffectRegistration.dispose] or the owner's [lifecycle][NavEffectOwner.lifecycle]
   * is destroyed.
   *
   * [isInDialogWindow] must be whether the nav effect is in a window of its own, above the window
   * of the owner's [host Activity][NavEffectOwner.hostActivity].
   *
   * If the owner's lifecycle has already been destroyed, registration emits a single
   * [NavEvent.EffectRefused] and returns `null`.
   */
  fun register(
    scopes: IScopes,
    owner: NavEffectOwner,
    navState: IStagedNavState,
    isInDialogWindow: Boolean = false,
  ): NavEffectRegistration? {
    val lifecycle = owner.lifecycle
    val activity = owner.hostActivity
    val numberedOwner = owners.getOrPut(lifecycle) { owner.toNumberedOwner() }

    if (lifecycle.currentState == Lifecycle.State.DESTROYED) {
      onEvent(NavEvent.EffectRefused(numberedOwner.name))
      return null
    }

    val isActivityNew = activity == null || activity !in activities
    val trackedActivity =
      when {
        activity == null -> TrackedActivity("$UNKNOWN_ACTIVITY_PREFIX${numberedOwner.name}")
        else -> activities[activity] ?: activity.newTrackedActivity()
      }
    val effect =
      TrackedNavEffect(
        ownerName = numberedOwner.name,
        activity = trackedActivity,
        isInDialogWindow = isInDialogWindow,
        numberInOwner = numberedOwner.effectCount + 1,
      )

    // addObserver() may throw. Record and report the nav effect only once addObserver() has
    // returned, so that a failed registration doesn't count the nav effect or its Activity as
    // reported, and sends no event for a nav effect whose lifecycle won't be observed.
    val registration = LifecycleNavEffectRegistration(effect, lifecycle, activity)
    lifecycle.addObserver(registration)
    registration.isObserving = true

    numberedOwner.effectCount++

    if (activity != null) {
      activities[activity] = trackedActivity
      activity.application?.let { activityWatcher.watch(it) }
    }
    val state = lifecycle.currentState

    onEvent(
      NavEvent.EffectRegistered(
        effect = effect,
        lifecycleState = state,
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

  private fun Activity.asTrackedActivity(): TrackedActivity =
    activities.getOrPut(this) { newTrackedActivity() }

  private fun Activity.newTrackedActivity(): TrackedActivity = TrackedActivity(numberedName())

  private fun Activity.numberedName(): String =
    activityNames.getOrPut(this) { nextNumberedName(javaClass.debugName) }

  /** An owner that is its host Activity gets that Activity's numbered name. */
  private fun NavEffectOwner.toNumberedOwner(): NumberedOwner {
    val activity = hostActivity?.takeIf { isHostActivity }
    return NumberedOwner(activity?.numberedName() ?: nextNumberedName(name))
  }

  private fun nextNumberedName(name: String): String {
    val number = (instanceCountByName[name] ?: 0) + 1
    instanceCountByName[name] = number
    return "$name#$number"
  }

  /** A [NavEffectOwner] whose `SentryNavEffect` has been passed to [register]. */
  private class NumberedOwner(
    /**
     * The owner's name in the [NavDecisionLog].
     *
     * For instance, `HomeActivity#2` for the second `HomeActivity` numbered by this source (e.g.,
     * because `HomeActivity` was destroyed and recreated).
     */
    val name: String,
  ) {
    /** The number of the owner's nav effects that have been registered so far. */
    var effectCount = 0
  }

  /**
   * A [NavEffectRegistration] that reports the provided [effect]'s lifecycle events until this
   * registration is [disposed][dispose].
   */
  private inner class LifecycleNavEffectRegistration(
    private val effect: TrackedNavEffect,
    private val lifecycle: Lifecycle,
    activity: Activity?,
  ) : NavEffectRegistration, LifecycleEventObserver {

    /**
     * Set once `addObserver()` returns. A lifecycle in the middle of a dispatch replays its earlier
     * events after that, so this doesn't mean that the replay is over.
     */
    var isObserving = false

    /**
     * Whether [effect]'s host Activity is unknown. If it is, [effect]'s lifecycle stands in for the
     * Activity's: this registration reports the Activity's pause and destruction itself.
     */
    private val isActivityUnknown = activity == null

    // Weak, as this registration may outlive the Activity if disposing it fails.
    private val activityLifecycleOwner = WeakReference(activity as? LifecycleOwner)

    private var isDisposed = false

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
      // Events that addObserver() replays before it returns are ignored because register() reports
      // the lifecycle's state itself.
      if (!isObserving || isDisposed) {
        return
      }
      when (event) {
        ON_CREATE,
        ON_START,
        ON_STOP -> onEvent(NavEvent.EffectLifecycleChanged(effect, event))
        ON_RESUME -> onEvent(NavEvent.EffectLifecycleResumed(effect))
        ON_PAUSE -> onEvent(NavEvent.EffectLifecyclePaused(effect, hasActivityPaused()))
        ON_DESTROY -> dispose()
        else -> Unit
      }
    }

    /**
     * Whether [effect]'s host Activity paused along with [effect].
     *
     * **Return value by case**
     *
     * The value can't come from the host Activity's own pause callback, which is missing or arrives
     * too late in some cases:
     *
     * - If the host Activity is unknown, it has no pause callback, and the value will be `true`.
     *
     * - Otherwise, the value will be `true` if the host Activity's lifecycle state is no longer
     *   `RESUMED` when [effect] pauses. If [effect]'s lifecycle is nested in the Activity's, e.g.,
     *   because the host app has set a `LifecycleOwner` of its own on a View in the Activity, this
     *   is true before the Activity's pause callback has been called.
     *
     * - If the host Activity isn't a `LifecycleOwner`, or is no longer referenced, the value will
     *   be `false`.
     */
    private fun hasActivityPaused(): Boolean {
      val state = activityLifecycleOwner.get()?.lifecycle?.currentState
      return isActivityUnknown || (state != null && state != Lifecycle.State.RESUMED)
    }

    override fun onBackStackUpdate() {
      if (!isDisposed) {
        onEvent(NavEvent.BackStackUpdated(effect))
      }
    }

    override fun dispose() {
      if (isDisposed) {
        return
      }
      isDisposed = true
      lifecycle.removeObserver(this)
      // An unknown host Activity has no callback to report its destruction. Its stand-in belongs
      // only to this nav effect, so the stand-in's destruction is reported when the nav effect is
      // unregistered.
      try {
        if (isActivityUnknown) {
          onEvent(NavEvent.ActivityDestroying(effect.activity))
        }
      } finally {
        // Sent even if onEvent() throws above, or the pipeline would leak the nav effect.
        onEvent(NavEvent.EffectUnregistered(effect))
      }
    }
  }
}

/**
 * A `SentryNavEffect`'s registration, from the call that registered the nav effect until the
 * registration is [disposed][dispose] or the [lifecycle][NavEffectOwner.lifecycle] of the nav
 * effect's owner is destroyed.
 */
internal interface NavEffectRegistration {

  /**
   * Reports a back stack update of the nav effect. Must be called before each back stack update.
   */
  fun onBackStackUpdate()

  /** Unregisters the nav effect. Repeated calls no-op. */
  fun dispose()
}
