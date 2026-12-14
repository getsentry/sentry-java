package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Lifecycle.Event.ON_DESTROY
import androidx.lifecycle.Lifecycle.Event.ON_PAUSE
import androidx.lifecycle.Lifecycle.Event.ON_RESUME
import androidx.lifecycle.Lifecycle.Event.ON_START
import androidx.lifecycle.Lifecycle.Event.ON_STOP
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import io.sentry.IScope
import io.sentry.IScopes
import io.sentry.SentryOptions
import io.sentry.util.ExceptionUtils
import java.lang.ref.WeakReference

/**
 * Manages a lease in order to determine which [NavScopes] instance can bind nav transactions and
 * publish nav data to a shared [IScope].
 *
 * `NavScopes` instances register as [candidates][Candidate] for lease ownership via [register],
 * each on behalf of its [nav root][NavRootInfo]. Each candidate observes its nav root's lifecycle
 * until it's disposed.
 *
 * See the package README for the lease policy this class enforces.
 *
 * **Exception policy**
 *
 * Methods in this class with an `IScope` parameter can throw arbitrary exceptions, which propagate
 * to the caller. For instance, `IScope` can throw arbitrary exceptions when scope mutators notify
 * registered observers – including the host app – in an unguarded loop, or when starting a nav
 * transaction triggers the host app's callbacks.
 *
 * Each method updates its own bookkeeping so that the coordinator remains usable if the exception
 * is caught by the caller.
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. All callers should confine their access to the same thread.
 */
@Suppress("TooManyFunctions")
internal class NavLeaseCoordinator(
  /** Records each event this coordinator handles and the lease decisions it makes. */
  private val tracer: NavLeaseTracer = LoggerNavLeaseTracer,
  /**
   * The API level whose Activity callbacks to rely on. Only tests pass one other than the device's.
   */
  apiLevel: Int = Build.VERSION.SDK_INT,
) {

  /** A list of all possible leaseholders. */
  private val candidates = mutableListOf<Candidate>()

  /** The actual leaseholder. */
  private var leaseHolder: Candidate? = null

  /** The last candidate to publish nav state, even if it no longer holds the lease. */
  private var lastPublisher: Candidate? = null

  /**
   * Counter that lets us order candidates by when this coordinator most recently observed them in
   * resumed state.
   */
  private var resumeOrder: Long = 0

  /** How many candidates have registered under each name, to number them in traces. */
  private val registrationsByName = mutableMapOf<String, Int>()

  /**
   * Reports the host application's Activities to this coordinator so that it can detect whether a
   * leaseholder is covered by a non-candidate root, and retry a nav transaction blocked by a closed
   * Activity's `ui.load` transaction.
   */
  private val activityWatcher =
    NavActivityWatcher(
      onActivityCreatedOrResumed = ::onActivityCreatedOrResumed,
      onActivityDestroyed = ::onAnyActivityDestroyed,
      apiLevel = apiLevel,
    )

  /**
   * Registers a [nav root][rootInfo] as a lease candidate until disposal or lifecycle destruction.
   *
   * Returns `null` if the lifecycle is already destroyed.
   */
  fun register(
    scopes: IScopes,
    rootInfo: NavRootInfo,
    publisher: INavStatePublisher,
  ): NavLeaseRegistration? {
    val lifecycle = rootInfo.lifecycle
    val lifecycleState = lifecycle.currentState
    val name = rootInfo.name ?: "NavRoot"

    if (lifecycleState == Lifecycle.State.DESTROYED) {
      trace(scopes.options) { "nav root $name not registered (its lifecycle is already destroyed)" }
      return null
    }

    rootInfo.activity?.application?.let { activityWatcher.watch(it) }

    val initialResumeOrder = if (lifecycleState == Lifecycle.State.RESUMED) ++resumeOrder else 0
    val number = (registrationsByName[name] ?: 0) + 1
    registrationsByName[name] = number
    val candidate =
      Candidate(rootInfo, "$name#$number", lifecycleState, initialResumeOrder, publisher, scopes)
    candidate.trace {
      val host = rootInfo.activity?.debugName ?: "an unknown Activity"
      "${candidate.name} registered ($lifecycleState, in $host)"
    }

    // Only list the candidate once addObserver() succeeds, so a failure can't leave behind a
    // candidate that never observes its nav root's lifecycle.
    lifecycle.addObserver(candidate)
    candidates += candidate
    return candidate
  }

  /**
   * Gives [candidate] one chance to acquire the lease on its first back-stack update, and no-ops
   * otherwise.
   */
  private fun onBackStackUpdate(candidate: Candidate, scope: IScope) {
    if (candidate.hasHandledFirstUpdate) {
      return
    }

    candidate.hasHandledFirstUpdate = true
    candidate.trace { "${candidate.name} applied its first back stack update" }
    apply(decideOnFirstBackStackUpdate(candidate, scope))
  }

  /**
   * Records that [candidate] resumed.
   *
   * Gives [candidate] the lease if its back stack has had an initial update and [scope] is
   * available.
   */
  private fun resumeCandidate(candidate: Candidate, scope: IScope?) {
    // A null scope (e.g., the SDK is disabled) still records the lifecycle transition so that the
    // candidate remains eligible for fallback once the scope becomes available.
    candidate.resume(++resumeOrder)
    candidate.trace { "${candidate.name} resumed" }
    apply(decideOnResume(candidate, scope))
  }

  /**
   * Records that [candidate] paused.
   *
   * If [candidate] holds the lease when it pauses, hands it to another resumed nav root (e.g., a
   * Fragment whose dialog is being dismissed), unless that nav root shares [candidate]'s pausing
   * host Activity. If none exists, withdraws it when the host Activity remains resumed; otherwise
   * the paused nav root keeps the lease.
   */
  private fun pauseCandidate(candidate: Candidate, scope: IScope?) {
    candidate.pause()
    candidate.trace { "${candidate.name} paused" }
    apply(decideOnPause(candidate, scope))
  }

  /**
   * Records that [candidate] stopped.
   *
   * If [candidate] holds the lease when it stops, hands it to another resumed nav root or keeps it
   * so a lone nav root can record navigation while the app is backgrounded.
   */
  private fun stopCandidate(candidate: Candidate, scope: IScope?) {
    candidate.stop()
    candidate.trace { "${candidate.name} stopped" }
    apply(decideOnStop(candidate, scope))
  }

  /**
   * Removes [candidate], unpublishes its state if needed, and hands off its lease to the latest
   * eligible candidate. Without [scope], releases the lease without unpublishing.
   */
  private fun unregisterCandidate(candidate: Candidate, scope: IScope?) {
    val wasLastPublisher = lastPublisher === candidate
    val wasLeaseHolder = leaseHolder === candidate

    // Remove candidate before any scope calls to ensure it's released even if cleanup or handoff
    // throws.
    candidates.remove(candidate)

    if (wasLastPublisher) {
      lastPublisher = null
    }
    if (wasLeaseHolder) {
      leaseHolder = null
    }

    if (wasLastPublisher) {
      unpublish(candidate, scope)
    }
    if (wasLeaseHolder) {
      apply(decideSuccessor(candidate, scope))
    }
  }

  /** Withdraws the lease when [activity] appears to cover a non-resumed nav root. */
  private fun onActivityCreatedOrResumed(
    activity: Activity,
    event: NavActivityWatcher.ActivityEvent,
  ) {
    // Assume the created or resumed `activity` is covering the current leaseholder if i) the
    // leaseholder itself isn't resumed, ii) `activity` isn't the leaseholder's host Activity, and
    // iii) `activity` isn't itself a nav root (see [isActivityNavRoot]). (i) checks the
    // leaseholder's own state rather than its host Activity's, as they differ for Fragment nav
    // roots: a Fragment leaseholder that isn't resumed isn't what the user is interacting with,
    // even if its host Activity is resumed.
    val holder = leaseHolder ?: return
    val hostActivity = holder.hostActivity ?: return
    if (hostActivity === activity || holder.state == Lifecycle.State.RESUMED) {
      return
    }

    holder.trace { "${activity.debugName} ${event.description}" }
    if (isActivityNavRoot(activity)) {
      apply(Decision.Keep(holder, NavLeaseReason.Keep.ActivityHostsNavRoot(activity)))
    } else {
      holder.withScopeOrNull { scope ->
        apply(Decision.Withdraw(holder, NavLeaseReason.Withdrawal.Covered(activity), scope))
      }
    }
  }

  /**
   * After [activity] is destroyed, asks the leaseholder to retry publication if an Activity's
   * `ui.load` blocked it. The publisher decides whether the blocker has left and retry is allowed.
   */
  private fun onAnyActivityDestroyed(activity: Activity) {
    val holder = leaseHolder ?: return
    holder.trace { "${activity.debugName} destroyed" }
    if (holder.hostActivity === activity) {
      apply(Decision.SkipRetry(holder, NavLeaseReason.SkipRetry.HostDestroyed(activity)))
      return
    }

    holder.withScopeOrNull { scope ->
      apply(
        if (scope != null) {
          Decision.Retry(holder, scope)
        } else {
          Decision.SkipRetry(holder, NavLeaseReason.SkipRetry.NoScope)
        },
      )
    }
  }

  private fun decideOnFirstBackStackUpdate(candidate: Candidate, scope: IScope): Decision {
    val holder = leaseHolder
    val host = candidate.hostActivity
    val isResumed = candidate.state == Lifecycle.State.RESUMED

    // A nav root that isn't resumed while either the leaseholder or its own host Activity is
    // resumed isn't the one the user is interacting with (e.g., a preloaded ViewPager2 page next to
    // the current page, which may be a page without a SentryNavEffect and so never a leaseholder).
    // Instead, it acquires the lease when it resumes.
    return when {
      !candidate.canAcquireLeaseOnFirstUpdate ->
        Decision.Decline(
          candidate,
          NavLeaseReason.Decline.LeftResumedSinceRegistration(stopped = candidate.wasStopped),
        )
      !isResumed && holder != null && holder.state == Lifecycle.State.RESUMED ->
        Decision.Decline(candidate, NavLeaseReason.Decline.BesideResumedLeaseholder(holder.name))
      !isResumed && host != null && candidate.isHostActivityResumed ->
        Decision.Decline(candidate, NavLeaseReason.Decline.BesideResumedHost(host))
      else -> Decision.Transfer(from = holder, to = candidate, reason = null, scope)
    }
  }

  private fun decideOnResume(candidate: Candidate, scope: IScope?): Decision? =
    when {
      // A leaseholder resuming keeps the lease without a decision, so it isn't traced.
      leaseHolder === candidate -> null
      !candidate.canReceiveLease ->
        Decision.Decline(candidate, NavLeaseReason.Decline.NoFirstBackStackUpdate)
      scope == null ->
        Decision.Decline(candidate, NavLeaseReason.Decline.NoScope(holder = leaseHolder?.name))
      else -> Decision.Transfer(from = leaseHolder, to = candidate, reason = null, scope)
    }

  private fun decideOnPause(candidate: Candidate, scope: IScope?): Decision? {
    // A paused leaseholder may still be the topmost visible nav root (e.g., beneath a translucent
    // window or picture-in-picture mode), and any other paused nav root is beneath it. A displaced
    // nav root will acquire the lease again when it resumes.
    if (leaseHolder !== candidate) {
      return null
    }

    // An Activity pauses before its Fragments, so when the host Activity is pausing, its other nav
    // roots are still resumed but about to pause too. Handing them the lease would publish their
    // nav state, and start a nav transaction, just as the app is backgrounded or covered.
    val host = candidate.hostActivity
    val next =
      mostRecentlyResumedCandidate(
        excluding = candidate,
        minimumState = Lifecycle.State.RESUMED,
        excludingHostedBy = host.takeIf { candidate.isHostActivityPaused },
      )
    return when {
      next != null -> decideHandOff(candidate, next, scope)
      host != null && candidate.isHostActivityResumed ->
        Decision.Withdraw(
          candidate,
          NavLeaseReason.Withdrawal.PausedWhileHostResumed(host),
          scope,
        )
      else -> {
        val pausedHost = host?.takeIf {
          candidate.isHostActivityPaused && !candidate.isActivityNavRoot(it)
        }
        Decision.Keep(candidate, NavLeaseReason.Keep.NoOtherResumed(pausedHost))
      }
    }
  }

  private fun decideOnStop(candidate: Candidate, scope: IScope?): Decision? {
    // A paused nav root doesn't get the lease. When the leaseholder stops before it, the app is
    // typically going to the background (e.g., a translucent leaseholder stops before the nav root
    // beneath it), and that nav root isn't what the user last saw. A paused nav root that comes
    // back to the foreground will acquire the lease when it resumes.
    if (leaseHolder !== candidate) {
      return null
    }

    val next = mostRecentlyResumedCandidate(minimumState = Lifecycle.State.RESUMED)
    return if (next != null) {
      decideHandOff(candidate, next, scope)
    } else {
      Decision.Keep(candidate, NavLeaseReason.Keep.NoOtherResumed())
    }
  }

  /** Hands the lease from [holder] to [next], which is resumed, or releases it without [scope]. */
  private fun decideHandOff(holder: Candidate, next: Candidate, scope: IScope?): Decision =
    if (scope != null) {
      Decision.Transfer(from = holder, to = next, NavLeaseReason.Transfer.Resumed, scope)
    } else {
      Decision.Release(holder, NavLeaseReason.Release.NoScope)
    }

  /**
   * Hands the lease of [departed], which is no longer a candidate, to the nav root that resumed
   * most recently. Without [scope], releases it, and the departed candidate's nav state stays
   * published.
   */
  private fun decideSuccessor(departed: Candidate, scope: IScope?): Decision {
    if (scope == null) {
      return Decision.Release(departed, NavLeaseReason.Release.NoScope)
    }
    val next =
      mostRecentlyResumedCandidate()
        ?: return Decision.Release(departed, NavLeaseReason.Release.NoSuccessor)
    return Decision.Transfer(
      from = departed,
      to = next,
      NavLeaseReason.Transfer.ResumedMostRecently,
      scope,
    )
  }

  /**
   * The eligible candidate most recently observed to be in a resumed state, other than [excluding].
   *
   * Only candidates whose current state is at least [minimumState] are considered. Candidates
   * hosted by [excludingHostedBy] are skipped.
   */
  private fun mostRecentlyResumedCandidate(
    excluding: Candidate? = null,
    minimumState: Lifecycle.State = Lifecycle.State.STARTED,
    excludingHostedBy: Activity? = null,
  ): Candidate? =
    candidates
      .filter {
        it !== excluding &&
          (excludingHostedBy == null || it.hostActivity !== excludingHostedBy) &&
          it.canReceiveLease &&
          it.state.isAtLeast(minimumState) &&
          it.resumeOrder > 0
      }
      .maxByOrNull { it.resumeOrder }

  /**
   * Whether [activity] owns a candidate's nav root that
   * [can receive the lease][Candidate.canReceiveLease].
   *
   * A returning Activity root takes the lease on resume and should not trigger withdrawal first.
   */
  private fun isActivityNavRoot(activity: Activity): Boolean = candidates.any {
    it.canReceiveLease && it.isActivityNavRoot(activity)
  }

  /**
   * What the coordinator does about the lease in response to an event, and why.
   *
   * The `decide` functions choose a decision from the coordinator's state without changing it, and
   * [apply] carries it out and traces it. A decision that needs a scope holds the one it was
   * decided with, so one that can't be carried out without a scope can't be made without one.
   */
  private sealed class Decision {

    /** Moves the lease from [from] to [to] and publishes [to]'s nav state. */
    class Transfer(
      val from: Candidate?,
      val to: Candidate,
      /** Why [to] takes the lease, or `null` when it takes it for itself, e.g., on resuming. */
      val reason: NavLeaseReason.Transfer?,
      val scope: IScope,
    ) : Decision()

    /** Takes the lease from [from] without unpublishing its nav state. */
    class Release(val from: Candidate, val reason: NavLeaseReason.Release) : Decision()

    /** Takes the lease from [from] and unpublishes its nav state, which needs [scope]. */
    class Withdraw(
      val from: Candidate,
      val reason: NavLeaseReason.Withdrawal,
      val scope: IScope?,
    ) : Decision()

    /** Leaves the lease with [holder]. */
    class Keep(val holder: Candidate, val reason: NavLeaseReason.Keep) : Decision()

    /** Leaves the lease where it is, rather than giving it to [candidate]. */
    class Decline(val candidate: Candidate, val reason: NavLeaseReason.Decline) : Decision()

    /** Lets [holder] retry a nav transaction that a destroyed Activity's `ui.load` blocked. */
    class Retry(val holder: Candidate, val scope: IScope) : Decision()

    /** Doesn't let [holder] retry its nav transaction. */
    class SkipRetry(val holder: Candidate, val reason: NavLeaseReason.SkipRetry) : Decision()
  }

  /**
   * Carries out [decision] and traces it, so each lease change is traced with the reason it was
   * made. Does nothing given `null`, which a `decide` function returns when an event leaves the
   * lease alone with nothing to explain, e.g., when the leaseholder resumes, or a nav root without
   * the lease pauses.
   */
  private fun apply(decision: Decision?) {
    when (decision) {
      null -> Unit
      is Decision.Transfer -> transferLease(decision)
      is Decision.Release -> {
        val from = decision.from
        from.trace { "  lease: ${from.name} → none (${decision.reason.describe(from.name)})" }
        leaseHolder = null
      }
      is Decision.Withdraw -> withdrawLease(decision)
      is Decision.Keep -> {
        val holder = decision.holder
        holder.trace { "  lease kept: ${holder.name} (${decision.reason.describe(holder.name)})" }
      }
      is Decision.Decline -> {
        val candidate = decision.candidate
        candidate.trace {
          "  no lease for ${candidate.name} (${decision.reason.describe(candidate.name)})"
        }
      }
      is Decision.Retry -> {
        val holder = decision.holder
        holder.trace {
          "  ${holder.name} may retry its nav transaction, in case a ui.load blocked it"
        }
        holder.publisher.retryTransactionPublication(decision.scope)
      }
      is Decision.SkipRetry -> {
        val holder = decision.holder
        holder.trace {
          "  ${holder.name} doesn't retry its nav transaction " +
            "(${decision.reason.describe(holder.name)})"
        }
      }
    }
  }

  private fun transferLease(transfer: Decision.Transfer) {
    val to = transfer.to
    val previous = lastPublisher
    to.trace {
      val reason = transfer.reason?.let { " (${it.describe(to.name)})" }.orEmpty()
      "  lease: ${transfer.from?.name ?: "none"} → ${to.name}$reason"
    }
    leaseHolder = to
    // Record the candidate as the last publisher before calling into the scope: it owns the scope's
    // nav state from the moment it takes the lease. If unpublishing the previous nav root's state
    // then throws, the next handoff still unpublishes the candidate's state rather than never
    // unpublishing it.
    lastPublisher = to
    if (previous != null && previous !== to) {
      unpublish(previous, transfer.scope)
    }
    to.trace { "  publish ${to.name}" }
    to.publisher.publishTo(transfer.scope)
  }

  /**
   * Takes the lease from the withdrawal's nav root and unpublishes its nav state, which the nav
   * root keeps staged to publish again if it takes the lease back. Without a scope, its nav state
   * stays published.
   */
  private fun withdrawLease(withdrawal: Decision.Withdraw) {
    val from = withdrawal.from
    leaseHolder = null
    from.trace { "  lease: ${from.name} → none (${withdrawal.reason.describe(from.name)})" }
    if (lastPublisher === from) {
      // Clear the last publisher before calling into the scope (see the class's exception policy).
      if (withdrawal.scope != null) {
        lastPublisher = null
      }
      unpublish(from, withdrawal.scope)
    }
  }

  /** Unpublishes [candidate]'s nav state from [scope], or traces that it stays without one. */
  private fun unpublish(candidate: Candidate, scope: IScope?) {
    if (scope == null) {
      candidate.trace {
        "  unpublish skipped: ${candidate.name} (no scope, so its nav state stays published)"
      }
    } else {
      candidate.trace { "  unpublish ${candidate.name}" }
      candidate.publisher.unpublishFrom(scope)
    }
  }

  /** Traces the line [line] builds, with this candidate's scopes' options. */
  private fun Candidate.trace(line: () -> String) {
    trace(options, line)
  }

  /**
   * Traces the line [line] builds, with [options].
   *
   * Ignores what tracing throws: the trace calls the host app's logger, and a decision traced
   * halfway through, e.g., between taking the lease and publishing, must still complete.
   */
  @Suppress("TooGenericExceptionCaught")
  private fun trace(options: SentryOptions, line: () -> String) {
    try {
      tracer.trace(options, line)
    } catch (t: Throwable) {
      ExceptionUtils.rethrowIfFatal(t)
    }
  }

  /**
   * A [nav root][rootInfo] eligible to hold the lease managed by [NavLeaseCoordinator].
   *
   * [Disposed][dispose] upon the nav root's destruction.
   */
  private inner class Candidate(
    rootInfo: NavRootInfo,
    /** This candidate's name in traces, unique within the coordinator. */
    val name: String,
    initialState: Lifecycle.State,
    initialResumeOrder: Long,
    val publisher: INavStatePublisher,
    private val scopes: IScopes,
  ) : NavLeaseRegistration, LifecycleEventObserver {

    /** The options of the scopes this candidate registered with. */
    val options: SentryOptions
      get() = scopes.options

    // Held weakly because candidates live in a process-wide coordinator: if disposal fails before
    // the candidate is removed, it must not keep its destroyed host Activity alive.
    private val hostActivityRef: WeakReference<Activity>? = rootInfo.activity?.let(::WeakReference)

    /** The Activity hosting this nav root, or `null` if it's unknown or has been collected. */
    val hostActivity: Activity?
      get() = hostActivityRef?.get()

    /** Whether the host Activity is resumed; false when its lifecycle is unavailable. */
    val isHostActivityResumed: Boolean
      get() = hostActivityState == Lifecycle.State.RESUMED

    /** Whether the host Activity isn't resumed; false when its lifecycle is unavailable. */
    val isHostActivityPaused: Boolean
      get() = hostActivityState.let { it != null && it != Lifecycle.State.RESUMED }

    private val hostActivityState: Lifecycle.State?
      get() = (hostActivity as? LifecycleOwner)?.lifecycle?.currentState

    /** Most recent resume order; zero until this candidate first resumes. */
    var resumeOrder: Long = initialResumeOrder
      private set

    /** The candidate's last observed lifecycle state. */
    var state: Lifecycle.State = initialState
      private set

    /** Whether this candidate has handled its first back-stack update. */
    var hasHandledFirstUpdate: Boolean = false

    /**
     * Whether the first back-stack update may take the lease: the nav root is resumed or has not
     * yet resumed or stopped since registration.
     */
    val canAcquireLeaseOnFirstUpdate: Boolean
      get() = state == Lifecycle.State.RESUMED || (resumeOrder == 0L && !wasStopped)

    /**
     * Whether this candidate can acquire the lease on a lifecycle change, i.e., when it resumes or
     * as a fallback.
     *
     * False until its first back stack update is handled, as it has no nav state to publish before
     * then.
     */
    val canReceiveLease: Boolean
      get() = hasHandledFirstUpdate

    override val hasLease: Boolean
      get() = leaseHolder === this

    private val lifecycle: Lifecycle = rootInfo.lifecycle

    /** Whether this candidate has stopped since registration. */
    var wasStopped: Boolean = false
      private set

    private var isDisposed = false

    fun start() {
      // Attaching to an already-resumed lifecycle replays ON_START before ON_RESUME, so only move
      // up from CREATED.
      if (!state.isAtLeast(Lifecycle.State.STARTED)) {
        state = Lifecycle.State.STARTED
      }
    }

    fun resume(order: Long) {
      resumeOrder = order
      state = Lifecycle.State.RESUMED
    }

    fun pause() {
      state = Lifecycle.State.STARTED
    }

    fun stop() {
      state = Lifecycle.State.CREATED
      wasStopped = true
    }

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
      when (event) {
        ON_START -> {
          start()
          trace { "$name started" }
        }
        ON_RESUME -> withScopeOrNull { resumeCandidate(this, it) }
        ON_PAUSE -> withScopeOrNull { pauseCandidate(this, it) }
        ON_STOP -> withScopeOrNull { stopCandidate(this, it) }
        ON_DESTROY -> dispose(reason = "destroyed")
        else -> Unit
      }
    }

    override fun onBackStackUpdate() {
      if (isDisposed) {
        return
      }
      withScopeOrNull { scope ->
        if (scope != null) {
          this@NavLeaseCoordinator.onBackStackUpdate(this, scope)
        } else if (!hasHandledFirstUpdate) {
          trace { "$name applied a back stack update without a scope (doesn't count as its first)" }
        }
      }
    }

    override fun dispose() {
      dispose(reason = "left the composition")
    }

    /** Unregisters this candidate, tracing [reason] as why. Repeated calls do nothing. */
    private fun dispose(reason: String) {
      if (isDisposed) {
        return
      }
      isDisposed = true
      trace { "$name $reason" }
      lifecycle.removeObserver(this)

      withScopeOrNull { scope ->
        try {
          unregisterCandidate(this, scope)
        } finally {
          publisher.onUnregistered(scope)
        }
      }
    }

    /**
     * Runs [block] with the scope, or with `null` if [IScopes.configureScope] skips its callback.
     * Does not rerun a callback that throws.
     */
    fun withScopeOrNull(block: (IScope?) -> Unit) {
      var callbackInvoked = false
      scopes.configureScope { scope ->
        callbackInvoked = true
        block(scope)
      }

      if (!callbackInvoked) {
        block(null)
      }
    }

    /** Whether [activity] itself owns this nav root, rather than a Fragment it hosts. */
    fun isActivityNavRoot(activity: Activity): Boolean =
      hostActivity === activity && (activity as? LifecycleOwner)?.lifecycle === lifecycle
  }
}

/**
 * A candidate's registration with a [NavLeaseCoordinator], starting from
 * [NavLeaseCoordinator.register] and continuing until it's [disposed][dispose] or its lifecycle is
 * destroyed.
 */
internal interface NavLeaseRegistration {

  /** Whether the candidate holds the nav lease. */
  val hasLease: Boolean

  /** Gives the candidate a chance to acquire the lease before its first back-stack update. */
  fun onBackStackUpdate()

  /**
   * Unregisters the candidate, releases its lease, and unpublishes its nav state. Calls
   * [INavStatePublisher.onUnregistered] even if cleanup throws. Repeated calls do nothing.
   */
  fun dispose()
}

/** Publishes a [NavLeaseCoordinator.Candidate]'s nav state to the shared [IScope]. */
internal interface INavStatePublisher {

  /** Publishes the candidate's staged nav state to [scope]. */
  fun publishTo(scope: IScope)

  /**
   * Retries a nav transaction blocked by an Activity's `ui.load`, subject to
   * [StagedNavTransaction.retryPublishIfBlocked]. Leaves other published nav state alone.
   */
  fun retryTransactionPublication(scope: IScope)

  /** Removes published nav state from [scope], retaining it for a later lease acquisition. */
  fun unpublishFrom(scope: IScope)

  /** Called after unregistering, with the affected [scope] or `null` if none was available. */
  fun onUnregistered(scope: IScope?)
}
