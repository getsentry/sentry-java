package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.IScope
import io.sentry.IScopes
import io.sentry.ITransaction
import io.sentry.PropagationContext
import io.sentry.SentryLevel
import io.sentry.SpanStatus
import io.sentry.compose.navigation3.internal.contract.NAVIGATION_CONTEXT_KEY
import io.sentry.time.Deadline
import io.sentry.time.MonotonicTicker
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit

/**
 * A `SentryNavEffect`'s nav state. It's staged until the effect is selected to write its data to
 * the Android SDK's globally shared [IScope].
 *
 * [NavLeaseCoordinator] calls the [IStagedNavState] methods to publish and unpublish the staged
 * data. `SentryNavEffect` calls the other methods via [NavScopes] to read and write the effect's
 * nav data.
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. All callers must confine their access to the same thread.
 */
@Suppress("TooManyFunctions")
internal class StagedNavState(
  scopes: IScopes,
  /**
   * Returns whether the nav effect holds the nav lease, which then decides [isPublished], or `null`
   * to let the publisher's calls decide it.
   *
   * Needed only by [NavLeaseCoordinator], and must be removed along with it: without a scope, the
   * coordinator can take the lease from a nav effect whose nav state is still published.
   */
  private val hasLease: (() -> Boolean)? = null,
  /**
   * Detaches the nav effect from its owner. Called when the nav effect is unregistered, e.g.,
   * because its lifecycle was destroyed.
   */
  private val detachFromOwner: () -> Unit,
) : IStagedNavState {

  private val data = StagedNavData()
  private val transaction = StagedNavTransaction(scopes, scopes.options.monotonicTicker)

  /**
   * Whether this nav state is in the shared [IScope], according to the publisher's last call to
   * [publishTo], [unpublishFrom], or [onUnregistered]. If [hasLease] isn't `null`, it decides
   * instead.
   */
  var isPublished = false
    get() = hasLease?.invoke() ?: field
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
    detachFromOwner()
    isPublished = false

    if (scope != null) {
      transaction.finish(scope)
    } else {
      // Without a scope (e.g., if the SDK is disabled), the transaction can't be sent and will time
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
   * Starts and binds a nav transaction if this nav state is published, or defers the transaction
   * until this nav state is published (see [StagedNavTransaction]). Callers must
   * [finish][finishNavTransaction] the previous nav transaction first.
   *
   * **Deferred transactions may mis-parent spans generated before publication**
   *
   * A deferred transaction starts when the nav effect is published, which may be later than when
   * its destination starts doing work (e.g., ViewPager2 can precompose offscreen pages, or an
   * Activity that navigates from a result callback before it resumes). Spans created in the
   * meantime attach to whichever transaction is bound to the scope at that time, usually the
   * published nav effect's.
   */
  fun startNavTransaction(scope: IScope, request: NavTransactionRequest) {
    transaction.stage(request)
    if (isPublished) {
      // Don't retry b/c ui.load retry is only for returns to a nav effect, not for navigation
      // within it.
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

/**
 * The origin of the `ui.load` transactions `ActivityLifecycleIntegration` starts for Activities.
 *
 * Mirrors `ActivityLifecycleIntegration.TRACE_ORIGIN`, which isn't public.
 */
internal const val ACTIVITY_UI_LOAD_ORIGIN: String = "auto.ui.activity"

/**
 * Maximum time to retry a nav transaction if an Activity’s `ui.load` transaction blocks its
 * publication.
 *
 * Android usually destroys a closed Activity once the returned-to Activity goes idle, removing its
 * `ui.load` transaction from the shared [IScope]. A busy main thread can delay destruction past
 * this window; in that case, the return gets no nav transaction until the next navigation.
 */
internal const val UI_LOAD_RETRY_WINDOW_SECONDS: Long = 10

/**
 * Holds a nav transaction staged for publication to a shared [IScope].
 *
 * A [staged][stage] request starts a transaction when it's next [published][publishTo], which
 * happens right away if the caller's nav effect is published. An [unpublished][unpublishFrom]
 * transaction keeps running and can be rebound. [finish] forgets both the transaction and its
 * request.
 *
 * If a transaction ends on its own, cannot start, or is discarded, its request remains available to
 * start a new transaction when the nav effect returns.
 *
 * **Sampling**
 *
 * Sampled and unsampled transactions behave alike while running. Returning to a nav effect reuses
 * its unfinished transaction and sampling decision; starting a new transaction on return makes a
 * new sampling decision.
 *
 * **Precedence**
 *
 * Navigation doesn't displace an unfinished transaction already bound to the shared `IScope`. This
 * includes `ui.load`, `ui.action`, and host-app transactions. Changing their relative priority
 * requires an SDK-wide policy; this class only retries briefly after a closed Activity's `ui.load`
 * releases the slot (see [retryPublishIfBlocked]).
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. Apply the thread safety policy from [NavScopes].
 */
@Suppress("TooManyFunctions")
internal class StagedNavTransaction(
  private val scopes: IScopes,
  private val ticker: MonotonicTicker,
) {

  /**
   * The request most recently passed to [stage], whatever became of its transaction. Cleared when
   * the nav transaction is [finished][finish] or [forgotten][forget], i.e., when the destination it
   * describes is left.
   *
   * While there's a request but no [transaction], a transaction is started from the request when
   * it's next [published][publishTo]: it's staged, or was discarded or blocked from starting.
   */
  private var request: NavTransactionRequest? = null

  /** The transaction most recently started for [request], unless it has been forgotten since. */
  private var transaction: ITransaction? = null

  /**
   * The most recent [publication][publishTo], if an Activity `ui.load` transaction kept it from
   * binding a nav transaction. Cleared when the publication is retried, and when the nav
   * transaction is next published, unpublished, finished, or forgotten.
   *
   * See [retryPublishIfBlocked].
   */
  private var blockedPublication: BlockedPublication? = null

  /**
   * Stages [request], so that the next [publishTo] starts a transaction for it.
   *
   * Call [finish] first: staging replaces the current transaction without finishing it.
   */
  fun stage(request: NavTransactionRequest) {
    this.request = request
    transaction = null
  }

  /**
   * Updates the saved request for a future start without changing a running transaction.
   *
   * No-ops if no request has been [staged][stage].
   */
  fun updateRequest(request: NavTransactionRequest) {
    if (this.request == null) {
      return
    }
    this.request = request
  }

  /**
   * Publishes the staged transaction by binding it to [scope], or starts a transaction from the
   * staged request if needed. An occupied scope slot leaves the transaction unbound and the request
   * available for later publication.
   *
   * If [canRetry] is true and an Activity's `ui.load` transaction occupies the scope slot, the
   * publication can be retried once the `ui.load` transaction leaves the scope (see
   * [retryPublishIfBlocked]).
   */
  fun publishTo(scope: IScope, canRetry: Boolean = true) {
    blockedPublication = null
    val request = request ?: return
    val started = transaction

    if (started != null && !started.isFinished) {
      if (scope.isFreeFor(request.name, started)) {
        bind(scope, started)
      } else if (canRetry) {
        blockedPublication = scope.blockedPublicationFor(started)
      }
      return
    }

    transaction = null
    started?.let { unbind(scope, it) }
    // A start declined by the scopes (i.e., a no-op transaction) leaves the slot free, so it isn't
    // retried.
    if (startAndBind(scope, request) == null && canRetry) {
      blockedPublication = scope.blockedPublicationFor(transaction = null)
    }
  }

  /**
   * Retries publication to [scope] after the blocking Activity `ui.load` leaves its slot. Retries
   * only within [UI_LOAD_RETRY_WINDOW_SECONDS] of the blocked attempt, and never arms another
   * retry. Other blockers do not qualify.
   */
  fun retryPublishIfBlocked(scope: IScope) {
    val blocked = blockedPublication ?: return
    if (blocked.retryDeadline.hasPassed()) {
      blockedPublication = null
      return
    }
    val uiLoad = blocked.uiLoad.get()
    if (uiLoad != null && !uiLoad.isFinished && scope.transaction === uiLoad) {
      // The ui.load transaction still holds the slot; wait for it to leave.
      return
    }

    publishTo(scope, canRetry = false)
  }

  /** Unbinds the transaction from [scope] without finishing it, allowing later publication. */
  fun unpublishFrom(scope: IScope) {
    blockedPublication = null
    transaction?.let { unbind(scope, it) }
  }

  /**
   * Finishes and unbinds the transaction from [scope], or discards it if staged. Uses its current
   * status, or [OK][SpanStatus.OK] if unset. Forgets the request in either case.
   */
  fun finish(scope: IScope) {
    request = null
    blockedPublication = null
    val transaction = transaction ?: return
    // Forget the transaction before unbinding it: unbinding notifies the host app's scope
    // observers, which can throw, and a transaction left behind would be bound again later.
    this.transaction = null
    if (!transaction.isFinished) {
      transaction.finish(transaction.status ?: SpanStatus.OK)
    }
    unbind(scope, transaction)
  }

  /** Forgets the transaction and request without finishing or unbinding a started transaction. */
  fun forget() {
    request = null
    transaction = null
    blockedPublication = null
  }

  /** Whether the slot is empty, holds a finished transaction, or already holds [transaction]. */
  private fun canHold(current: ITransaction?, transaction: ITransaction?): Boolean =
    current == null || current.isFinished || current === transaction

  /**
   * Starts and binds a transaction based on the provided [request] if [scope]'s slot is free.
   *
   * Returns `null` if the slot is occupied or [scopes] declines the start.
   */
  private fun startAndBind(scope: IScope, request: NavTransactionRequest): ITransaction? {
    if (!scope.isFreeFor(request.name, transaction = null)) {
      return null
    }
    val transaction = request.start(scopes, publishingScope = scope) ?: return null

    // Record the transaction before binding it: binding notifies the host app's scope observers,
    // which can throw, and an unrecorded transaction might never be finished.
    this.transaction = transaction

    bind(scope, transaction)
    return transaction
  }

  /** Binds [transaction] if [scope]'s slot is empty, finished, or already holds it. */
  private fun bind(scope: IScope, transaction: ITransaction) {
    scope.withTransaction { current ->
      if (current !== transaction && canHold(current, transaction)) {
        scope.transaction = transaction
      }
    }
  }

  /** Unbinds [transaction] from [scope] if it's the bound transaction. */
  private fun unbind(scope: IScope, transaction: ITransaction) {
    scope.withTransaction { current ->
      if (current === transaction) {
        scope.clearTransaction()
      }
    }
  }

  /**
   * Checks whether this scope can hold [transaction] (or a new one if `null`), logging a blocker.
   */
  private fun IScope.isFreeFor(name: String, transaction: ITransaction?): Boolean {
    if (canHold(current = this.transaction, transaction)) {
      return true
    }

    scopes.options.logger.log(
      SentryLevel.DEBUG,
      "Nav3 transaction for route %s is blocked by another active transaction.",
      name,
    )
    return false
  }

  /**
   * Returns a blocker only when this scope holds an Activity `ui.load` instead of [transaction].
   * Pass `null` to check whether it blocks a new transaction.
   */
  private fun IScope.blockedPublicationFor(transaction: ITransaction?): BlockedPublication? {
    val current = this.transaction ?: return null
    if (canHold(current, transaction) || current.spanContext.origin != ACTIVITY_UI_LOAD_ORIGIN) {
      return null
    }
    return BlockedPublication(
      uiLoad = WeakReference(current),
      retryDeadline = Deadline.after(ticker, UI_LOAD_RETRY_WINDOW_SECONDS, TimeUnit.SECONDS),
    )
  }

  /**
   * A nav publication blocked by [uiLoad], which may be retried until [retryDeadline].
   *
   * The `ui.load` transaction is held weakly, as it's only compared with the scope's transaction.
   * (A collected transaction can't be bound to the scope anymore.)
   */
  private class BlockedPublication(
    val uiLoad: WeakReference<ITransaction>,
    val retryDeadline: Deadline,
  )
}

/**
 * Holds nav data (i.e., the screen name and nav context) staged for publication to a shared
 * [IScope].
 *
 * Only state that occupies a single slot in the shared `IScope` is staged. Nav events (i.e.,
 * breadcrumbs) are excluded as they only append to the scope and are recorded immediately,
 * irrespective of whether the nav effect is published.
 *
 * Propagation context isn't staged either, since an earlier propagation context mustn't overwrite
 * the scope's current one. Instead, a rotation requested while unpublished, or implied by a nav
 * transaction that couldn't be started then, is [deferred][deferPropagationContextRotation] and
 * performed once when it's published. As a result, any destination reached in the meantime still
 * gets a fresh trace.
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. Apply the thread safety policy from [NavScopes].
 */
internal class StagedNavData {

  /** The staged screen name, published or not. */
  var screen: String? = null
    private set

  private var navigationContext: Any? = null

  private var hasNavigationContextUpdate = false
  private var hasScreenUpdate = false

  /** Whether a propagation context rotation was requested while this instance was unpublished. */
  private var hasDeferredPropagationContextRotation = false

  // These may differ from the staged values after background updates. We keep the exact published
  // references so cleanup preserves host replacements, including structurally equal replacements.
  private var publishedNavigationContext: Any? = null
  private var publishedScreen: String? = null

  /** Stages [screen] for publication, replacing any previously staged screen. */
  fun stageScreen(screen: String?) {
    this.screen = screen
    hasScreenUpdate = true
  }

  /** Stages [value] as the nav context for publication, replacing any previously staged value. */
  fun stageNavigationContext(value: Any?) {
    navigationContext = value
    hasNavigationContextUpdate = true
  }

  /** Requests a propagation context rotation for when this instance next [publishes][publishTo]. */
  fun deferPropagationContextRotation() {
    hasDeferredPropagationContextRotation = true
  }

  /**
   * Publishes the staged screen and nav context, and performs any deferred propagation context
   * rotation.
   *
   * Only staged values are published, so values the host app or other integrations set (e.g., a
   * screen name while screen tracking is off) survive.
   */
  fun publishTo(realScope: IScope) {
    if (hasScreenUpdate) {
      publishScreen(realScope)
    }
    if (hasNavigationContextUpdate) {
      publishNavigationContext(realScope)
    }
    if (hasDeferredPropagationContextRotation) {
      realScope.withPropagationContext { realScope.propagationContext = PropagationContext() }
      hasDeferredPropagationContextRotation = false
    }
  }

  /** Publishes the staged screen to [realScope]. */
  fun publishScreen(realScope: IScope) {
    publishedScreen = screen
    realScope.screen = screen
  }

  /** Publishes the staged nav context to [realScope]. */
  fun publishNavigationContext(realScope: IScope) {
    publishedNavigationContext = navigationContext
    realScope.setContexts(NAVIGATION_CONTEXT_KEY, navigationContext)
  }

  /**
   * Clears the screen and nav context this instance published, unless something else has replaced
   * them in [realScope] since.
   */
  @Suppress("AvoidReferentialEquality")
  fun clearPublishedStateFrom(realScope: IScope) {
    // Identity tracks the screen we published; equal but distinct host replacements must survive.
    if (publishedScreen != null && realScope.screen === publishedScreen) {
      realScope.screen = null
    }
    if (
      publishedNavigationContext != null &&
        realScope.contexts[NAVIGATION_CONTEXT_KEY] === publishedNavigationContext
    ) {
      // Use setContexts so scope observers also receive the removal.
      realScope.setContexts(NAVIGATION_CONTEXT_KEY, null as Any?)
    }
    publishedScreen = null
    publishedNavigationContext = null
  }
}
