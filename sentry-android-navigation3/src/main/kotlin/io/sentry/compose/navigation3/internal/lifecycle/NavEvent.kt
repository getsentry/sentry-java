package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.IScopes

/**
 * Something that happened to the host app's Activities or nav roots, as [NavRootEvents] reports it
 * to [NavRootSelector], which passes it on to [NavRootPublisher].
 *
 * A recipient may ignore the events it has no use for. Each event's [toString] must be the event's
 * text in the [NavRootDecisionLog].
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

  /** Sent before [activity]'s Fragments are destroyed, and before [ActivityDestroyed]. */
  class ActivityDestroying(val activity: NavActivity) : NavEvent {
    override fun toString(): String = "$activity destroying"
  }

  /**
   * Sent after [activity] is destroyed, once `ActivityLifecycleIntegration` has removed the
   * Activity's `ui.load` transaction from the scope.
   */
  class ActivityDestroyed(val activity: NavActivity) : NavEvent {
    override fun toString(): String = "$activity destroyed"
  }

  /**
   * Sent when [root] is registered. The event carries the [navState] to publish to [scopes] while
   * [root] is selected.
   *
   * If [NavRootEvents] hasn't reported [root]'s Activity before, because the Activity is unknown or
   * its callbacks came before [NavActivityWatcher] started watching, [newActivityState] gives the
   * Activity's state.
   */
  class RootAdded(
    val root: NavRoot,
    /** The name of the nav root's lifecycle state, for the [NavRootDecisionLog]. */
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
   * Sent instead of [RootAdded] when [NavRootEvents.register] refuses a nav root because its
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
   * Sent when [root] resumes. If [root]'s Activity isn't resumed yet, e.g., because its own resume
   * callback is missing, the selector also treats the Activity as resumed.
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
   * Sent when [root] is created, started, or stopped. The selector records nothing for it, but the
   * publisher reconciles, which makes any switch the publisher skipped while there was no scope.
   */
  class RootLifecycleChanged(val root: NavRoot, private val change: String) : NavEvent {
    override fun toString(): String = "$root $change"
  }

  /**
   * Sent before [root] applies a back stack update. From its first one, [root] has nav state to
   * publish, so the selector may select it.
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
