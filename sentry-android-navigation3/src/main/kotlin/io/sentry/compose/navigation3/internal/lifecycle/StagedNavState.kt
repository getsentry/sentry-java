package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.IScope
import io.sentry.IScopes
import io.sentry.PropagationContext

/**
 * A nav root's nav state: staged while the nav root isn't published, and written through to the
 * shared [IScope] while it is.
 *
 * [NavRootPublisher] says which through the [IStagedNavState] methods. The nav root's
 * `SentryNavEffect` writes through the others, by way of [NavScopes].
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. All callers should confine their access to the same thread.
 */
@Suppress("TooManyFunctions")
internal class StagedNavState(
  scopes: IScopes,
  /** Called when the nav root is unregistered, e.g., because its lifecycle was destroyed. */
  private val onUnregistered: () -> Unit,
) : IStagedNavState {

  private val data = StagedNavData()
  private val transaction = StagedNavTransaction(scopes, scopes.options.monotonicTicker)

  /** Whether this nav state is in the shared [IScope], as the publisher last said. */
  var isPublished = false
    private set

  override fun publishTo(scope: IScope) {
    // Set first, so that it holds even if a scope observer throws while publishing.
    isPublished = true
    // Publishing the data first ensures a staged transaction is sampled against the rotated
    // propagation context when it starts.
    data.publishTo(scope)
    transaction.publishTo(scope)
  }

  override fun retryTransactionPublication(scope: IScope) {
    transaction.retryPublishIfBlocked(scope)
  }

  override fun unpublishFrom(scope: IScope) {
    isPublished = false
    transaction.unpublishFrom(scope)
    data.clearPublishedStateFrom(scope)
  }

  override fun onUnregistered(scope: IScope?) {
    onUnregistered()
    isPublished = false

    if (scope != null) {
      transaction.finish(scope)
    } else {
      // Without a scope (e.g., the SDK is disabled), the transaction can't be sent and will time
      // out anyway. Not finishing it immediately lets us ensure the error-handling policy from
      // IScopes.configureScope covers all SDK work.
      transaction.forget()
    }
  }

  /** The screen in [scope] while published, or else the staged one. */
  fun screen(scope: IScope): String? = if (isPublished) scope.screen else data.screen

  fun setScreen(scope: IScope, value: String?) {
    data.stageScreen(value)
    if (isPublished) {
      data.publishScreen(scope)
    }
  }

  fun setNavigationContext(scope: IScope, value: Any?) {
    data.stageNavigationContext(value)
    if (isPublished) {
      data.publishNavigationContext(scope)
    }
  }

  fun rotatePropagationContext(scope: IScope) {
    if (isPublished) {
      scope.withPropagationContext { scope.propagationContext = PropagationContext() }
    } else {
      data.deferPropagationContextRotation()
    }
  }

  fun updateNavTransactionRequest(request: NavTransactionRequest) {
    transaction.updateRequest(request)
  }

  /**
   * Starts and binds a nav transaction if published, or defers it until it is (see
   * [StagedNavTransaction]). Callers must [finish][finishNavTransaction] the previous nav
   * transaction first.
   *
   * **Deferred transactions may mis-parent spans generated before publication**
   *
   * A deferred transaction starts when the nav root is published, which may be later than when its
   * destination starts doing work (e.g., ViewPager2 can precompose offscreen pages, or an Activity
   * that navigates from a result callback before it resumes). Spans created in the meantime attach
   * to whichever transaction is bound to the scope at that time, usually the published nav root's.
   */
  fun startNavTransaction(scope: IScope, request: NavTransactionRequest) {
    transaction.stage(request)
    if (isPublished) {
      // Don't retry b/c ui.load retry is only for returns to a nav root, not for navigation within
      // it.
      transaction.publishTo(scope, canRetry = false)
    } else {
      data.deferPropagationContextRotation()
    }
  }

  fun finishNavTransaction(scope: IScope) {
    transaction.finish(scope)
  }

  /** Drops the nav transaction without finishing it, e.g., when the effect is disposed. */
  fun forgetNavTransaction() {
    transaction.forget()
  }
}
