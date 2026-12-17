package io.sentry.compose.navigation3.internal.lifecycle

import androidx.lifecycle.Lifecycle
import io.sentry.IScopes

/**
 * An event that influences which nav root should be able to publish its data to the globally shared
 * `IScope`. Includes lifecycle callbacks by the host app's Activities or [nav roots][NavRootInfo],
 * back stack updates, etc.
 *
 * Events are sent by [NavEventSource].
 *
 * Each event's [toString] is the event's text in the [NavRootDecisionLog].
 */
internal sealed interface NavEvent {

  class ActivityCreated(val activity: TrackedActivity) : NavEvent {
    override fun toString(): String = "$activity created"
  }

  class ActivityResumed(val activity: TrackedActivity) : NavEvent {
    override fun toString(): String = "$activity resumed"
  }

  class ActivityPaused(val activity: TrackedActivity) : NavEvent {
    override fun toString(): String = "$activity paused"
  }

  /** Event sent before [activity]'s Fragments are destroyed, and before [ActivityDestroyed]. */
  class ActivityDestroying(val activity: TrackedActivity) : NavEvent {
    override fun toString(): String = "$activity destroying"
  }

  /**
   * Event sent after [activity] is destroyed, once `ActivityLifecycleIntegration` has removed the
   * Activity's `ui.load` transaction from the scope.
   */
  class ActivityDestroyed(val activity: TrackedActivity) : NavEvent {
    override fun toString(): String = "$activity destroyed"
  }

  /**
   * Event sent when [root] is [registered][NavEventSource.register]. The event contains the
   * [navState] to publish to [scopes] while [root] is selected.
   *
   * If [NavEventSource] hasn't reported [root]'s Activity before, because the Activity is unknown
   * or its callbacks came before [NavActivityWatcher] started watching, [newActivityState] will be
   * the Activity's state when [root] is registered in place of the Activity events that weren't
   * sent. Otherwise, [newActivityState] will be `null`.
   */
  class RootAdded(
    val root: TrackedNavRoot,
    /** [root]'s lifecycle state when [root] is registered. */
    val rootState: Lifecycle.State,
    /**
     * The lifecycle state of [root]'s Activity if this event first reports the Activity, or else
     * `null`.
     *
     * If the Activity's lifecycle state can't be read, because the Activity is unknown or isn't a
     * `LifecycleOwner`, will be [Lifecycle.State.CREATED].
     */
    val newActivityState: Lifecycle.State?,
    val navState: IStagedNavState,
    val scopes: IScopes,
  ) : NavEvent {
    override fun toString(): String = "$root registered ($rootState, in ${root.activity})"
  }

  /**
   * Event sent instead of [RootAdded] if [NavEventSource.register] refuses the nav root because its
   * lifecycle is already destroyed. The nav root is never registered.
   */
  class RootRefused(
    /**
     * The refused nav root's name. Unlike a [TrackedNavRoot]'s name, it has no registration number
     * because the nav root is never registered.
     */
    val name: String,
  ) : NavEvent {
    override fun toString(): String = "$name not registered (its lifecycle is already destroyed)"
  }

  class RootResumed(val root: TrackedNavRoot) : NavEvent {
    override fun toString(): String = "$root resumed"
  }

  class RootPaused(
    val root: TrackedNavRoot,
    /**
     * Whether [root]'s Activity was paused when [root] paused.
     *
     * [hasActivityPaused] may be `true` before the Activity's [ActivityPaused] event has been sent,
     * and will always be `true` if the Activity is unknown.
     */
    val hasActivityPaused: Boolean,
  ) : NavEvent {
    override fun toString(): String = "$root paused"
  }

  /** Event sent when [root] is created, started, or stopped. */
  class RootLifecycleChanged(
    val root: TrackedNavRoot,
    /** The lifecycle event [root] received: `ON_CREATE`, `ON_START`, or `ON_STOP`. */
    val lifecycleEvent: Lifecycle.Event,
  ) : NavEvent {
    override fun toString(): String =
      when (lifecycleEvent) {
        Lifecycle.Event.ON_CREATE -> "$root created"
        Lifecycle.Event.ON_START -> "$root started"
        Lifecycle.Event.ON_STOP -> "$root stopped"
        else -> "$root received $lifecycleEvent"
      }
  }

  /** Event sent before [root] applies a back stack update. */
  class BackStackUpdated(val root: TrackedNavRoot) : NavEvent {
    override fun toString(): String = "$root updates its back stack"
  }

  class RootRemoved(
    val root: TrackedNavRoot,
    /** Whether [root]'s Activity is unknown. */
    val isActivityUnknown: Boolean,
  ) : NavEvent {
    override fun toString(): String = "$root left"
  }
}
