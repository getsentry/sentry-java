package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.IScopes

/**
 * An event that influences which nav root should be able to publish its data to the globally shared
 * `IScope`. Includes lifecycle events of the host app's Activities or [nav roots][NavRootInfo],
 * back stack updates, etc.
 *
 * Events are produced by [NavRootEvents].
 *
 * Each event's [toString] must be the event's text in the [NavRootDecisionLog].
 */
internal sealed interface NavEvent {

  /** The lifecycle state of a nav root's Activity when [NavRootEvents] first reports it. */
  enum class NewActivityState {
    CREATED,
    RESUMED,
  }

  class ActivityCreated(val activity: NavActivity) : NavEvent {
    override fun toString(): String = "$activity created"
  }

  class ActivityResumed(val activity: NavActivity) : NavEvent {
    override fun toString(): String = "$activity resumed"
  }

  class ActivityPaused(val activity: NavActivity) : NavEvent {
    override fun toString(): String = "$activity paused"
  }

  /** Event sent before [activity]'s Fragments are destroyed, and before [ActivityDestroyed]. */
  class ActivityDestroying(val activity: NavActivity) : NavEvent {
    override fun toString(): String = "$activity destroying"
  }

  /**
   * Event sent after [activity] is destroyed, once `ActivityLifecycleIntegration` has removed the
   * Activity's `ui.load` transaction from the scope.
   */
  class ActivityDestroyed(val activity: NavActivity) : NavEvent {
    override fun toString(): String = "$activity destroyed"
  }

  /**
   * Event sent when [root] is [registered][NavRootEvents.register]. The event contains the
   * [navState] to publish to [scopes] while [root] is selected.
   *
   * If [NavRootEvents] hasn't reported [root]'s Activity before, because the Activity is unknown or
   * its callbacks came before [NavActivityWatcher] started watching, [newActivityState] will be the
   * Activity's state when [root] is registered in place of the Activity events that weren't sent.
   * Otherwise, [newActivityState] will be `null`.
   */
  class RootAdded(
    val root: NavRoot,
    /** The name of the nav root's lifecycle state. Used by the [NavRootDecisionLog]. */
    val state: String,
    /** The state of [root]'s Activity if this event first reports it, or else `null`. */
    val newActivityState: NewActivityState?,
    val isRootResumed: Boolean,
    val navState: IStagedNavState,
    val scopes: IScopes,
  ) : NavEvent {
    override fun toString(): String = "$root registered ($state, in ${root.activity})"
  }

  /**
   * Event sent instead of [RootAdded] when [NavRootEvents.register] refuses a nav root because its
   * lifecycle is already destroyed. The nav root is never registered.
   */
  class RootRefused(
    /**
     * The refused nav root's name. Unlike a [NavRoot]'s name, it has no registration number,
     * because the nav root is never registered.
     */
    val name: String,
  ) : NavEvent {
    override fun toString(): String = "$name not registered (its lifecycle is already destroyed)"
  }

  /**
   * Event sent when [root] resumes. If [root]'s Activity isn't resumed yet, e.g., because its own
   * resume callback is missing, the selector also treats the Activity as resumed.
   */
  class RootResumed(val root: NavRoot) : NavEvent {
    override fun toString(): String = "$root resumed"
  }

  class RootPaused(
    val root: NavRoot,
    /**
     * Whether [root]'s Activity was paused when [root] paused, whether or not the Activity's own
     * pause callback has been reported.
     */
    val hasActivityPaused: Boolean,
  ) : NavEvent {
    override fun toString(): String = "$root paused"
  }

  /**
   * Event sent when [root] is created, started, or stopped. The selector records nothing for it,
   * but the publisher reconciles, which makes any switch the publisher skipped while there was no
   * scope.
   */
  class RootLifecycleChanged(val root: NavRoot, private val change: String) : NavEvent {
    override fun toString(): String = "$root $change"
  }

  /**
   * Event sent before [root] applies a back stack update. From its first one, [root] has nav state
   * to publish, so the selector may select it.
   */
  class BackStackUpdated(val root: NavRoot) : NavEvent {
    override fun toString(): String = "$root updates its back stack"
  }

  class RootRemoved(
    val root: NavRoot,
    /**
     * Whether [root]'s Activity is unknown. If so, the selector treats the Activity as destroyed
     * along with [root].
     */
    val isActivityUnknown: Boolean,
  ) : NavEvent {
    override fun toString(): String = "$root left"
  }
}
