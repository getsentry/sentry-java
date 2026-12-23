package io.sentry.compose.navigation3.internal.lifecycle

import androidx.lifecycle.Lifecycle
import io.sentry.Breadcrumb
import io.sentry.Hint
import io.sentry.IScope
import io.sentry.IScopes
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import io.sentry.compose.navigation3.internal.contract.NAVIGATION_CONTEXT_KEY

/**
 * An [INavScopes] implementation that lets us coordinate updates to navigation state across
 * multiple `SentryNavEffect`s. (Also supports the trivial scenario where only a single
 * `SentryNavEffect` exists.)
 *
 * Needed because all `SentryNavEffect`s mutate a single [IScope] instance by default and will
 * clobber or interleave one another's updates unless properly managed:
 * ```
 * Nav root (Activity or Fragment)
 *       ↓ owns / calls
 *  SentryNavEffect
 *       ↓
 *   CoordinatedBackStackObserver (wrapper)
 *     ├── BackStackObserver   — computes nav data and requests nav transactions
 *     └── NavScopes           — controls if nav data + txns reach the real scope
 *               ↓
 *        NavLeaseCoordinator — arbitrates ownership across all observers
 *               ↓
 *          shared IScope
 * ```
 *
 * **Only leaseholders start nav transactions or publish nav data**
 *
 * This class works by only allowing `NavScopes` instances holding a lease to start nav transactions
 * and publish their navigation data to the shared `IScope`. (The lease policy is implemented by
 * [NavLeaseCoordinator].)
 *
 * `NavScopes` instances without a lease write to their own [stagedNavState], which lets them
 * preserve their latest updates without overwriting another instance's transaction or published
 * data. When an instance acquires the lease, it writes its staged transaction and data to the
 * shared `IScope` (subject to any publishing conditions, e.g., staged transactions are dropped if
 * another transaction is already bound to the shared `IScope`).
 *
 * **Usage**
 *
 * 1. Create a `NavScopes` instance per `SentryNavEffect`.
 *
 * 2. Pass the same [NavLeaseCoordinator] instance to all `NavScopes` whose effects must be
 *    coordinated (i.e., that target the same `IScope`).
 *
 * 3. Call [attach] with the effect's [owner][NavEffectOwner] before the first back stack update.
 *
 * 4. Call [onBackStackUpdate] before applying each back stack update.
 *
 * 5. Call [dispose] when the effect leaves the composition.
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. Lifecycle callbacks and method invocations should be
 * confined to the same thread.
 */
internal class NavScopes(
  private val delegate: IScopes,
  private val coordinator: NavLeaseCoordinator,
) : INavScopes {

  override val options: SentryOptions
    get() = delegate.options

  private var attachedLifecycle: Lifecycle? = null

  /** This instance's registration with the [coordinator], while it's attached. */
  private var registration: NavLeaseRegistration? = null

  private val stagedNavState =
    StagedNavState(
      delegate,
      hasLease = { registration?.hasLease == true },
      detachFromOwner = ::detach,
    )

  /**
   * Registers this [NavScopes] instance with the [lifecycle][NavEffectOwner.lifecycle] of the nav
   * effect's [owner].
   *
   * No-ops if the caller tries to attach more than once or if that lifecycle has already been
   * destroyed.
   */
  fun attach(owner: NavEffectOwner) {
    val currentLifecycle = attachedLifecycle
    val incomingLifecycle = owner.lifecycle

    if (currentLifecycle != null) {
      if (currentLifecycle !== incomingLifecycle) {
        delegate.options.logger.log(
          SentryLevel.WARNING,
          "NavScopes is already attached to a different lifecycle; ignoring the new lifecycle.",
        )
      }

      // No-op if already attached to a lifecycle instance (whether the same or a different one).
      return
    }

    if (incomingLifecycle.currentState == Lifecycle.State.DESTROYED) {
      return
    }

    attachedLifecycle = incomingLifecycle
    registration = coordinator.register(delegate, owner, stagedNavState)
  }

  /**
   * Announces that a back stack update is about to be applied, so this instance can acquire the nav
   * lease if it's eligible.
   *
   * Must be called before each update.
   */
  fun onBackStackUpdate() {
    registration?.onBackStackUpdate()
  }

  override fun configureScope(callback: (INavScope) -> Unit) {
    delegate.configureScope { scope -> callback(NavScope(scope)) }
  }

  override fun addBreadcrumb(breadcrumb: Breadcrumb, hint: Hint) {
    delegate.addBreadcrumb(breadcrumb, hint)
  }

  /**
   * Releases the lease (if held), unpublishes this instance's nav state, and finishes its nav
   * transaction.
   */
  fun dispose() {
    registration?.dispose()
    stagedNavState.forgetNavTransaction()
    detach()
  }

  private fun detach() {
    attachedLifecycle = null
    registration = null
  }

  /**
   * An [INavScope] that passes each read and write to [stagedNavState], which stages a write or
   * makes it in [delegate], depending on whether this instance holds the nav lease.
   */
  private inner class NavScope(private val delegate: IScope) : INavScope {

    override var screen: String?
      get() = stagedNavState.screen(delegate)
      set(value) = stagedNavState.setScreen(delegate, value)

    override fun setNavigationContext(value: Any?) =
      stagedNavState.setNavigationContext(delegate, value)

    override fun rotatePropagationContext() = stagedNavState.rotatePropagationContext(delegate)

    override fun updateNavTransactionRequest(request: NavTransactionRequest) =
      stagedNavState.updateNavTransactionRequest(request)

    /** See [StagedNavState.startNavTransaction]. */
    override fun startNavTransaction(request: NavTransactionRequest) =
      stagedNavState.startNavTransaction(delegate, request)

    override fun finishNavTransaction() = stagedNavState.finishNavTransaction(delegate)
  }
}

/**
 * The subset of the [IScopes] interface used to record nav state.
 *
 * Protects against accidental misuse of what would otherwise be a partially-implemented `IScopes`
 * interface. New operations against the underlying `IScopes` instance must be added here.
 * Operations not directly delegable to `IScopes` should ***not*** be added.
 */
internal sealed interface INavScopes {

  val options: SentryOptions

  /**
   * Runs [callback] with the current [INavScope].
   *
   * No-ops if the SDK doesn't provide a scope (e.g., the SDK is disabled).
   */
  fun configureScope(callback: (INavScope) -> Unit)

  fun addBreadcrumb(breadcrumb: Breadcrumb, hint: Hint)
}

/**
 * The scope operations used to record nav data and nav transactions.
 *
 * Protects against accidental misuse of what would otherwise be a partially-implemented `IScope`
 * interface. New operations against the underlying `IScope` instance must be added here. Operations
 * not directly delegable to `IScope` should ***not*** be added. The exception is the nav
 * transaction lifecycle ([startNavTransaction] and [finishNavTransaction]), which depends on the
 * nav lease and so has no `IScope` equivalent.
 */
internal sealed interface INavScope {

  var screen: String?

  /**
   * Sets or, given `null`, clears the value stored under [NAVIGATION_CONTEXT_KEY].
   *
   * Implementations should clear via [IScope.setContexts] rather than [IScope.removeContexts], as
   * the latter doesn't notify scope observers and therefore doesn't persist the removal to disk.
   */
  fun setNavigationContext(value: Any?)

  /** Replaces the scope's propagation context with a new one. */
  fun rotatePropagationContext()

  /**
   * Replaces the request kept from the most recent [startNavTransaction] with [request] (e.g., to
   * reflect a back stack whose entries below the top changed), so that transactions started for the
   * same destination later are started from it. A transaction that has already started keeps what
   * it was started with.
   *
   * Does nothing if no request is kept, i.e., none was made since the last [finishNavTransaction].
   */
  fun updateNavTransactionRequest(request: NavTransactionRequest)

  /**
   * Starts a nav transaction for [request] and binds it to the scope, unless another unfinished
   * transaction is already bound to it, in which case none is started.
   *
   * (Note: Callers must first [finish][finishNavTransaction] the nav transaction most recently
   * requested, if any. Otherwise, with the nav lease, it blocks the new one while it's bound;
   * without the lease, it's replaced without being finished.)
   *
   * The start may be deferred until the nav lease is acquired, in which case whether another
   * transaction blocks it is decided then (see [StagedNavTransaction.publishTo]). Either way, the
   * request is kept until the next [finishNavTransaction], so that a new transaction can be started
   * from it if the user returns to the nav root after this one finished.
   */
  fun startNavTransaction(request: NavTransactionRequest)

  /**
   * Finishes the nav transaction most recently requested via [startNavTransaction] and unbinds it
   * from the shared [IScope].
   *
   * Alternatively, discards the most recently requested transaction if it's still deferred.
   */
  fun finishNavTransaction()
}
