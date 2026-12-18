package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.IScopes

/**
 * Something that happened to the host app's Activities or nav roots, as [NavRootEvents] reports it
 * to [NavRootSelector], which passes it on to [NavRootPublisher].
 *
 * Each recipient ignores the events it has no use for. Its [toString] is the event's text in the
 * [NavRootDecisionLog].
 */
internal sealed interface NavEvent {

  /** How far a nav root's Activity has come when the selector first hears of it. */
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

  /** Comes before the Activity's Fragments are destroyed, and before [ActivityDestroyed]. */
  class ActivityDestroying(val activity: NavActivity) : NavEvent {
    override fun toString(): String = "$activity destroying"
  }

  /** Comes once the Activity is destroyed, after its `ui.load` transaction can have finished. */
  class ActivityDestroyed(val activity: NavActivity) : NavEvent {
    override fun toString(): String = "$activity destroyed"
  }

  /**
   * [root] was registered, with the [navState] to publish to [scopes] while it's selected.
   *
   * Also reports what the selector can't have heard about [root]'s Activity yet, if this is the
   * first it hears of it, as it is for an unknown Activity or one whose callbacks came before
   * watching started.
   */
  class RootAdded(
    val root: NavRoot,
    /** The name of the nav root's lifecycle state, for the [NavRootDecisionLog]. */
    val state: String,
    /** The state of [root]'s Activity if the selector hasn't heard of it yet, or else `null`. */
    val newActivityState: NewActivityState?,
    val isRootResumed: Boolean,
    val navState: IStagedNavState,
    val scopes: IScopes,
  ) : NavEvent {
    override fun toString(): String = "$root registered ($state, in ${root.activity})"
  }

  /**
   * Comes instead of [RootAdded] for a nav root whose lifecycle is already destroyed, which is
   * never registered.
   */
  class RootRefused(
    /** The nav root's name. It has no number, as it never becomes a [NavRoot]. */
    val name: String,
  ) : NavEvent {
    override fun toString(): String = "$name not registered (its lifecycle is already destroyed)"
  }

  /** Also stands in for the resume of [root]'s Activity, if that callback is missing. */
  class RootResumed(val root: NavRoot) : NavEvent {
    override fun toString(): String = "$root resumed"
  }

  class RootPaused(
    val root: NavRoot,
    /** Whether [root]'s Activity paused along with it, whether or not its own callback came. */
    val hasActivityPaused: Boolean,
  ) : NavEvent {
    override fun toString(): String = "$root paused"
  }

  /**
   * [root] was created, started, or stopped. Changes no facts, but gives the publisher a chance to
   * make a switch it skipped without a scope.
   */
  class RootLifecycleChanged(val root: NavRoot, private val change: String) : NavEvent {
    override fun toString(): String = "$root $change"
  }

  /** Comes before [root] applies a back stack update. The first one gives it nav state. */
  class BackStackUpdated(val root: NavRoot) : NavEvent {
    override fun toString(): String = "$root updates its back stack"
  }

  class RootRemoved(
    val root: NavRoot,
    /** Whether [root]'s Activity is unknown, and so goes with it. */
    val isActivityUnknown: Boolean,
  ) : NavEvent {
    override fun toString(): String = "$root left"
  }
}
