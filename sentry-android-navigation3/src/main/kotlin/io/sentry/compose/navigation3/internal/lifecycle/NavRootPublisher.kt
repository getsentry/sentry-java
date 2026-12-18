package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.IScope
import io.sentry.IScopes

/**
 * Makes the Android SDK's globally shared [IScope] hold the nav state of the
 * [selected nav root][NavRootSelector.selectedRoot], and only that one's.
 *
 * The publisher is the last link in the chain that starts at [NavRootEvents]: each [NavEvent] is
 * handed to the publisher by [NavRootSelector], with the nav root selected after the event. For
 * most events, the publisher reconciles: if the selected nav root isn't the published one, the
 * publisher unpublishes the published nav root's nav state and publishes the selected one's. Four
 * events are handled differently:
 * - [NavEvent.RootAdded] gives the publisher the added nav root's nav state. Nothing is published
 *   in response, so that registering can't call into the scope before the caller of
 *   [NavRootEvents.register] has the registration to dispose.
 * - [NavEvent.RootRemoved]: the publisher reconciles, then lets go of the removed nav root's nav
 *   state, even if reconciling throws.
 * - [NavEvent.ActivityDestroyed]: the publisher retries the published nav root's nav transaction,
 *   which the destroyed Activity's `ui.load` transaction may have blocked.
 * - [NavEvent.RootRefused] is ignored.
 *
 * If there's no scope, e.g., because the SDK is closed, the publisher skips the switch. The next
 * event that has a scope makes the skipped switch, because the publisher compares the selection
 * with the published nav root, not with the previous selection.
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. All callers must confine their access to the same thread.
 */
internal class NavRootPublisher(
  /** Logs a line in the [NavRootDecisionLog]. */
  private val log: (line: () -> String) -> Unit,
) {

  /** The registered nav roots, each with the nav state to publish while it's selected. */
  private val entries = mutableListOf<Entry>()

  /** The nav root selected after the last event. */
  private var selected: NavRoot? = null

  /** The entry whose nav state is in the globally shared [IScope]. */
  private var published: Entry? = null

  fun handle(event: NavEvent, selectedRoot: NavRoot?) {
    selected = selectedRoot
    when (event) {
      is NavEvent.RootAdded -> entries += Entry(event.root, event.navState, event.scopes)
      is NavEvent.RootRemoved ->
        try {
          publishSelectedRoot()
        } finally {
          remove(event.root)
        }
      is NavEvent.ActivityDestroyed -> retryNavTransactionAfter(event.activity)
      is NavEvent.RootRefused -> Unit
      else -> publishSelectedRoot()
    }
  }

  /**
   * Unpublishes the published nav root's nav state and publishes the selected one's, if they
   * differ. Does nothing if there's no scope; the next event that has a scope makes the switch.
   */
  private fun publishSelectedRoot() {
    val selected = selected
    val next = entries.firstOrNull { it.root === selected }
    val previous = published
    if (next === previous) {
      return
    }

    // Unpublishes and publishes in separate configureScope calls, each of which catches what the
    // host app's scope observers throw, so a failure to unpublish can't keep the next nav root's
    // nav state out of the scope.
    val hasScope =
      (next ?: previous)?.withScope { scope ->
        // Record the switch before calling into the scope. If unpublishing then throws, the next
        // switch still unpublishes the next nav root's state, rather than never unpublishing it.
        published = next
        previous?.let {
          log { "  unpublish ${it.root}" }
          it.navState.unpublishFrom(scope)
        }
      } == true
    if (hasScope) {
      next?.withScope { scope ->
        log { "  publish ${next.root}" }
        next.navState.publishTo(scope)
      }
    }
  }

  /**
   * Retries the published nav root's nav transaction, in case the `ui.load` transaction of
   * [activity], which was destroyed, blocked it. Its staged nav state decides whether to.
   */
  private fun retryNavTransactionAfter(activity: NavActivity) {
    val published = published ?: return
    if (published.root.activity !== activity) {
      published.withScope { scope ->
        log {
          "  retry the nav transaction of ${published.root} if the ui.load of $activity blocked it"
        }
        published.navState.retryTransactionPublication(scope)
      }
    }
  }

  /**
   * Removes [root]'s entry and calls [IStagedNavState.onUnregistered] on its nav state, passing
   * `null` if there's no scope.
   */
  private fun remove(root: NavRoot) {
    val entry = entries.firstOrNull { it.root === root } ?: return
    entries -= entry
    if (published === entry) {
      published = null
    }
    if (!entry.withScope { scope -> entry.navState.onUnregistered(scope) }) {
      entry.navState.onUnregistered(null)
    }
  }

  private class Entry(val root: NavRoot, val navState: IStagedNavState, val scopes: IScopes) {

    /** Runs [block] with the scope and returns `true`, or returns `false` if there's no scope. */
    fun withScope(block: (IScope) -> Unit): Boolean {
      var hasScope = false
      scopes.configureScope { scope ->
        hasScope = true
        block(scope)
      }
      return hasScope
    }
  }
}

/**
 * A nav root's staged nav state, which can be published to the [IScope] it shares with other nav
 * roots.
 *
 * It's published from a call to [publishTo] until the next call to [unpublishFrom] or
 * [onUnregistered].
 */
internal interface IStagedNavState {

  /** Publishes the nav root's staged nav state to [scope]. */
  fun publishTo(scope: IScope)

  /**
   * Retries a nav transaction blocked by an Activity's `ui.load`, subject to
   * [StagedNavTransaction.retryPublishIfBlocked]. Leaves other published nav state alone.
   */
  fun retryTransactionPublication(scope: IScope)

  /** Removes published nav state from [scope], keeping it to be published again later. */
  fun unpublishFrom(scope: IScope)

  /** Called after unregistering, with the affected [scope] or `null` if none was available. */
  fun onUnregistered(scope: IScope?)
}
