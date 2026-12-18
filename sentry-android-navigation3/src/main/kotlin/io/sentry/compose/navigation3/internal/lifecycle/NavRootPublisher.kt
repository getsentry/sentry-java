package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.IScope
import io.sentry.IScopes

// TODO ADAM: /write-tests pass (remove redundancies, add needed coverage, reconcile test names,
//  variable names, etc. to final SUT names and terminology).

/**
 * Publishes the nav state of the [selected nav root][NavRootSelector.selectedRoot] to the Android
 * SDK's globally shared [IScope], and unpublishes stale state. (Referred to as "reconciliation".)
 *
 * The publisher is the last link in our nav state publishing system. Its [handle] method is called
 * by the upstream component, [NavRootSelector], which passes along events as they arrive, plus the
 * nav root selected in response to each event. (The selected root may or may not change across a
 * given sequence of events.)
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. All callers must confine their access to the same thread.
 */
internal class NavRootPublisher(
  /** Logs the produced string with the [NavRootDecisionLog]. */
  private val log: (line: () -> String) -> Unit,
) {

  /**
   * The currently [registered][NavEventSource.register] nav roots, each with the nav state to be
   * published while the root is selected.
   */
  private val registeredNavRoots = mutableListOf<RegisteredNavRoot>()

  /** The nav root whose nav state is currently published on the globally shared [IScope]. */
  private var published: RegisteredNavRoot? = null

  /**
   * Called by [NavRootSelector] when it receives a new `event`.
   *
   * Includes the `selectedRoot` chosen based on that `event` (possibly unchanged from the previous
   * invocation).
   */
  fun handle(event: NavEvent, selectedRoot: TrackedNavRoot?) {
    when (event) {
      // Roots are added via NavEventSource.register(), so we're careful not to update the
      // shared IScope here. If updating the scope threw, register() would re-throw the exception
      // before returning a registration, preventing the caller from disposing the registration and
      // (wrongly) keeping it eligible for re-publishing. (Deferring reconciliation is safe because
      // we can simply wait for the next reconciling event.)
      is NavEvent.RootAdded ->
        registeredNavRoots += RegisteredNavRoot(event.root, event.navState, event.scopes)

      is NavEvent.RootRemoved ->
        try {
          publish(selectedRoot)
        } finally {
          // Remove from registeredNavRoots even if publishing throws so that onUnregistered() is
          // still called on the disposed nav root's state.
          remove(event.root)
        }

      // ActivityDestroying already recorded the destruction, so there's nothing to reconcile. By
      // the time this event is sent, ActivityLifecycleIntegration will have removed the
      // Activity's ui.load transaction from the scope, so the nav transaction it may have
      // blocked can now be bound.
      is NavEvent.ActivityDestroyed -> retryNavTransactionAfter(event.activity)

      is NavEvent.RootRefused -> Unit

      else -> publish(selectedRoot)
    }
  }

  /**
   * Publishes the [selectedRoot]'s nav state and unpublishes the previously published state, if
   * they differ.
   *
   * No-ops if there's no scope, e.g., because `Sentry.close()` has been called. [published] then
   * remains unchanged. The next event that has a scope will trigger reconciliation.
   */
  private fun publish(selectedRoot: TrackedNavRoot?) {
    val next = registeredNavRoots.firstOrNull { it.root === selectedRoot }
    val previous = published
    if (next === previous) {
      return
    }

    // Unpublishes and publishes in separate configureScope calls, each of which catches any
    // exception thrown by the host app's scope observers. Separating the calls lets us ensure the
    // next root's nav state will remain publishable even if the current root's state throws while
    // being unpublished.
    val hasScope =
      (next ?: previous)?.withScope { scope ->
        // Record the reconciliation before calling into the scope. If unpublishing then throws, the
        // next reconciliation still unpublishes the next nav root's state, rather than never
        // unpublishing it.
        published = next
        previous?.let {
          logChange { "unpublish ${it.root}" }
          it.navState.unpublishFrom(scope)
        }
      } == true
    if (hasScope) {
      next?.withScope { scope ->
        logChange { "publish ${next.root}" }
        next.navState.publishTo(scope)
      }
    }
  }

  /**
   * Retries the published nav root's nav transaction if the destroyed [activity]'s `ui.load`
   * transaction may have blocked it.
   *
   * The published nav root's staged nav state decides whether a retry is needed.
   */
  private fun retryNavTransactionAfter(activity: TrackedActivity) {
    val published = published ?: return
    if (published.root.activity !== activity) {
      published.withScope { scope ->
        logChange {
          "retry the nav transaction of ${published.root} if the ui.load of $activity blocked it"
        }
        published.navState.retryTransactionPublication(scope)
      }
    }
  }

  /**
   * Removes [root] from the [registeredNavRoots].
   *
   * Calls [IStagedNavState.onUnregistered] on the root's nav state, passing `null` if there's no
   * scope.
   */
  private fun remove(root: TrackedNavRoot) {
    val entry = registeredNavRoots.firstOrNull { it.root === root } ?: return
    registeredNavRoots -= entry
    if (published === entry) {
      published = null
    }
    if (!entry.withScope { scope -> entry.navState.onUnregistered(scope) }) {
      entry.navState.onUnregistered(null)
    }
  }

  /** Logs a change line, which describes a call made on a nav root's nav state. */
  private fun logChange(line: () -> String) = log { CHANGE_LINE_PREFIX + line() }

  private class RegisteredNavRoot(
    val root: TrackedNavRoot,
    val navState: IStagedNavState,
    val scopes: IScopes,
  ) {

    /** Runs [block] with the scope and returns `true`. Returns `false` if there's no scope. */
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

  /** Removes published nav state from [scope], retaining it to be published again later. */
  fun unpublishFrom(scope: IScope)

  /** Called after unregistering. Passes the affected [scope] or `null` if none was available. */
  fun onUnregistered(scope: IScope?)
}
