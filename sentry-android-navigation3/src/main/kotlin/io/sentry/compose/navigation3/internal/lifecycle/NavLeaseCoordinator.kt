package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.Looper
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
  /**
   * Runs an action on the main thread once the current main-thread message, e.g., the frame that
   * composes a nav root, has finished, and before any other pending message.
   */
  private val postToMainThread: (() -> Unit) -> Unit = { action ->
    // Ahead of the coroutines the frame's LaunchedEffects dispatched, which are already queued:
    // behind them, the work they start would join the nav transaction of the nav root beneath a
    // dialog, including the dialog's own work.
    Handler(Looper.getMainLooper()).postAtFrontOfQueue(action)
  },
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
      val window = if (rootInfo.isInDialogWindow) "a dialog window of " else ""
      "${candidate.label} registered ($lifecycleState, in $window$host)"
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
    candidate.trace { "${candidate.label} applied its first back stack update" }

    val holder = leaseHolder

    // A nav root that isn't resumed while either the leaseholder or its own host Activity is
    // resumed isn't the one the user is interacting with (e.g., a preloaded ViewPager2 page next to
    // the current page, which may be a page without a SentryNavEffect and so never a leaseholder).
    // Instead, it acquires the lease when it resumes.
    val isBesideResumedContent =
      candidate.state != Lifecycle.State.RESUMED &&
        (holder?.state == Lifecycle.State.RESUMED || candidate.isHostActivityResumed)

    // When a dialog and the content beneath it start together (e.g., the dialog is shown at launch
    // or restored after a configuration change), the dialog's window can compose first. So the
    // order of first updates doesn't say which one is on top. The nav root beneath still takes the
    // lease for the rest of this frame, so the spans its first screen starts as it composes join
    // its own nav transaction, then hands it back to the dialog's nav root.
    val dialogAbove = resumedDialogLeaseholderAbove(candidate)

    when {
      !candidate.canAcquireLeaseOnFirstUpdate ->
        candidate.trace {
          val since = if (candidate.wasStopped) "stopped" else "paused"
          "  no lease for ${candidate.label} (it isn't resumed, and it has $since since it registered)"
        }
      isBesideResumedContent ->
        candidate.trace {
          val resumed =
            if (holder?.state == Lifecycle.State.RESUMED) {
              "the leaseholder, ${holder.label}, is"
            } else {
              "${candidate.hostName} is"
            }
          "  no lease for ${candidate.label} (it isn't resumed, while $resumed; it takes the " +
            "lease when it resumes)"
        }
      dialogAbove != null -> {
        transferLeaseTo(
          candidate,
          scope,
          reason =
            "until this frame ends, as ${dialogAbove.label} is in a dialog window above " +
              candidate.label,
        )
        postToMainThread { handBackAfterFrame(candidate, dialogAbove) }
      }
      else -> transferLeaseTo(candidate, scope)
    }
  }

  /**
   * Hands the lease back from [beneath] to [dialog], whose dialog window is above it, once the
   * frame in which [beneath] took it on its first back stack update has ended. Does nothing if the
   * lease has moved on, or if [dialog] left or paused in the meantime.
   */
  private fun handBackAfterFrame(beneath: Candidate, dialog: Candidate) {
    beneath.trace { "the frame of ${beneath.label}'s first back stack update ended" }
    when {
      leaseHolder !== beneath ->
        beneath.trace {
          "  no handback to ${dialog.label} (${beneath.label} no longer holds the lease)"
        }
      dialog !in candidates -> beneath.trace { "  no handback to ${dialog.label} (it left)" }
      dialog.state != Lifecycle.State.RESUMED ->
        beneath.trace { "  no handback to ${dialog.label} (it isn't resumed)" }
      else ->
        beneath.withScopeOrNull { scope ->
          if (scope == null) {
            beneath.trace { "  no handback to ${dialog.label} (no scope to publish to)" }
          } else {
            transferLeaseTo(
              dialog,
              scope,
              reason = "${dialog.label} is in a dialog window above ${beneath.label}",
            )
          }
        }
    }
  }

  /**
   * The leaseholder, if it's resumed in a dialog window above [candidate].
   *
   * A dialog doesn't pause the content beneath it, so that content resuming or applying its first
   * back stack update doesn't mean the user has moved to it. It gets the lease when the dialog's
   * nav root pauses or leaves.
   */
  private fun resumedDialogLeaseholderAbove(candidate: Candidate): Candidate? =
    leaseHolder?.takeIf {
      it.state == Lifecycle.State.RESUMED && candidate.isBeneath(it)
    }

  /** Traces that [candidate] gets no lease because [dialog] is above it. */
  private fun traceNoLeaseBeneath(candidate: Candidate, dialog: Candidate) = candidate.trace {
    "  no lease for ${candidate.label} (the leaseholder, ${dialog.label}, is in a dialog " +
      "window above it; it takes the lease when ${dialog.label} pauses or leaves)"
  }

  /**
   * Hands the lease to [next], which is resumed, or releases it if [scope] is unavailable. Traces
   * that [next] is resumed as the reason.
   */
  private fun handOffLease(next: Candidate, scope: IScope?) {
    if (scope != null) {
      transferLeaseTo(next, scope, reason = "${next.label} is resumed")
    } else {
      leaseHolder?.trace { "  lease: ${leaseHolder.label} → none (no scope to hand it off)" }
      leaseHolder = null
    }
  }

  /**
   * Hands the lease to [candidate], or releases it given `null`. Traces the handoff as coming from
   * [from], which defaults to the current leaseholder, for [reason], which is left out when
   * [candidate] takes the lease for itself (e.g., on its first back stack update).
   */
  private fun transferLeaseTo(
    candidate: Candidate?,
    scope: IScope,
    from: Candidate? = leaseHolder,
    reason: String? = null,
  ) {
    if (leaseHolder === candidate) {
      return
    }

    val previous = lastPublisher
    (candidate ?: from)?.trace {
      "  lease: ${from.label} → ${candidate.label}" + reason?.let { " ($it)" }.orEmpty()
    }
    leaseHolder = candidate
    if (candidate != null) {
      // Record the candidate as the last publisher before calling into the scope: it owns the
      // scope's nav state from the moment it takes the lease. If unpublishing the previous nav
      // root's state then throws, the next handoff still unpublishes the candidate's state rather
      // than never unpublishing it.
      lastPublisher = candidate
      if (previous != null && previous !== candidate) {
        candidate.trace { "  unpublish ${previous.label}" }
        previous.publisher.unpublishFrom(scope)
      }
      candidate.trace { "  publish ${candidate.label}" }
      candidate.publisher.publishTo(scope)
    }
  }

  /**
   * Releases the lease without handing it off and unpublishes its nav state from [scope]. The
   * candidate retains staged state for a later return. Without a scope, state remains published.
   *
   * Traces [withdrawalReason].
   */
  private fun withdrawLease(scope: IScope?, withdrawalReason: String) {
    val holder = leaseHolder ?: return

    leaseHolder = null
    holder.trace { "  lease: ${holder.label} → none ($withdrawalReason)" }
    if (scope == null) {
      holder.trace {
        "  unpublish skipped: ${holder.label} (no scope, so its nav state stays published)"
      }
    } else if (lastPublisher === holder) {
      // Clear the last publisher before calling into the scope (see the class's exception policy).
      lastPublisher = null
      holder.trace { "  unpublish ${holder.label}" }
      holder.publisher.unpublishFrom(scope)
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

  /** The name of this candidate's host Activity in traces. */
  private val Candidate.hostName: String
    get() = hostActivity?.debugName ?: "its host Activity"

  /** This candidate's label, or `none` given `null`. */
  private val Candidate?.label: String
    get() = this?.name ?: "none"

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
   * Records that [candidate] resumed.
   *
   * Gives [candidate] the lease if its back stack has had an initial update, no resumed leaseholder
   * is in a dialog window above it, and [scope] is available.
   */
  private fun resumeCandidate(candidate: Candidate, scope: IScope?) {
    // A null scope (e.g., the SDK is disabled) still records the lifecycle transition so that the
    // candidate remains eligible for fallback once the scope becomes available.
    candidate.resume(++resumeOrder)
    candidate.trace { "${candidate.label} resumed" }

    val dialogAbove = resumedDialogLeaseholderAbove(candidate)
    when {
      // A leaseholder resuming keeps the lease without a decision, so it isn't traced.
      leaseHolder === candidate -> Unit
      !candidate.canReceiveLease ->
        candidate.trace {
          "  no lease for ${candidate.label} (it hasn't applied its first back stack update)"
        }
      dialogAbove != null -> traceNoLeaseBeneath(candidate, dialogAbove)
      scope == null ->
        candidate.trace {
          val holder = leaseHolder?.let { "; ${it.label} keeps the lease" }.orEmpty()
          "  no lease for ${candidate.label} (no scope to publish to$holder)"
        }
      else -> transferLeaseTo(candidate, scope)
    }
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
    candidate.trace { "${candidate.label} paused" }

    // A paused leaseholder may still be the topmost visible nav root (e.g., beneath a translucent
    // window or picture-in-picture mode), and any other paused nav root is beneath it. A displaced
    // nav root will acquire the lease again when it resumes.
    if (leaseHolder === candidate) {
      // An Activity pauses before its Fragments, so when the host Activity is pausing, its other
      // nav roots are still resumed but about to pause too. Handing them the lease would publish
      // their nav state, and start a nav transaction, just as the app is backgrounded or covered.
      val next =
        mostRecentlyResumedCandidate(
          excluding = candidate,
          minimumState = Lifecycle.State.RESUMED,
          excludingHostedBy = candidate.hostActivity.takeIf { candidate.isHostActivityPaused },
        )
      when {
        next != null -> handOffLease(next, scope)
        candidate.isHostActivityResumed ->
          withdrawLease(
            scope,
            withdrawalReason =
              "${candidate.label} paused while ${candidate.hostName} stays resumed",
          )
        else ->
          candidate.trace {
            val host =
              if (candidate.isHostActivityPaused && !candidate.isOwnHostActivity) {
                ", and ${candidate.hostName} paused"
              } else {
                ""
              }
            "  lease kept: ${candidate.label} (no other nav root is resumed$host)"
          }
      }
    }
  }

  /**
   * Records that [candidate] stopped.
   *
   * If [candidate] holds the lease when it stops, hands it to another resumed nav root or keeps it
   * so a lone nav root can record navigation while the app is backgrounded.
   */
  private fun stopCandidate(candidate: Candidate, scope: IScope?) {
    candidate.stop()
    candidate.trace { "${candidate.label} stopped" }

    // A paused nav root doesn't get the lease. When the leaseholder stops before it, the app is
    // typically going to the background (e.g., a translucent leaseholder stops before the nav root
    // beneath it), and that nav root isn't what the user last saw. A paused nav root that comes
    // back to the foreground will acquire the lease when it resumes.
    if (leaseHolder === candidate) {
      val next = mostRecentlyResumedCandidate(minimumState = Lifecycle.State.RESUMED)
      if (next != null) {
        handOffLease(next, scope)
      } else {
        candidate.trace { "  lease kept: ${candidate.label} (no other nav root is resumed)" }
      }
    }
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

    // A null scope (e.g., the SDK is disabled) still removes the candidate, but its published nav
    // state is left in place and the lease is released rather than handed off.
    if (scope == null) {
      if (wasLeaseHolder) {
        candidate.trace { "  lease: ${candidate.label} → none (no scope to hand it off)" }
      }
      if (wasLastPublisher) {
        candidate.trace {
          "  unpublish skipped: ${candidate.label} (no scope, so its nav state stays published)"
        }
      }
      return
    }

    if (wasLastPublisher) {
      candidate.trace { "  unpublish ${candidate.label}" }
      candidate.publisher.unpublishFrom(scope)
    }
    if (wasLeaseHolder) {
      val next = mostRecentlyResumedCandidate()
      if (next != null) {
        transferLeaseTo(
          next,
          scope,
          from = candidate,
          reason = "${next.label} is the nav root that resumed most recently",
        )
      } else {
        candidate.trace { "  lease: ${candidate.label} → none (no other nav root can take it)" }
      }
    }
  }

  /**
   * Whether [activity] owns a candidate's nav root that
   * [can receive the lease][Candidate.canReceiveLease].
   *
   * A returning Activity root takes the lease on resume and should not trigger withdrawal first.
   */
  private fun isActivityNavRoot(activity: Activity): Boolean = candidates.any {
    it.canReceiveLease && it.isActivityNavRoot(activity)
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
      holder.trace {
        "  lease kept: ${holder.label} (${activity.debugName} hosts a nav root, which takes the " +
          "lease when it resumes)"
      }
    } else {
      holder.withScopeOrNull { scope ->
        withdrawLease(
          scope,
          withdrawalReason =
            "${holder.label} isn't resumed, and ${activity.debugName} is taken to cover it",
        )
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
      holder.trace {
        "  ${holder.label} doesn't retry its nav transaction (${activity.debugName} hosts it)"
      }
      return
    }

    holder.withScopeOrNull { scope ->
      if (scope != null) {
        holder.trace {
          "  ${holder.label} may retry its nav transaction, in case a ui.load blocked it"
        }
        holder.publisher.retryTransactionPublication(scope)
      } else {
        holder.trace { "  ${holder.label} doesn't retry its nav transaction (no scope)" }
      }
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

    /** Whether this nav root's content is in a dialog window above its host Activity's window. */
    val isInDialogWindow: Boolean = rootInfo.isInDialogWindow

    /**
     * Whether this nav root is in its host Activity's own window, beneath [other]'s dialog window
     * in the same Activity.
     */
    fun isBeneath(other: Candidate): Boolean {
      val host = hostActivity ?: return false
      return !isInDialogWindow && other.isInDialogWindow && other.hostActivity === host
    }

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

    /** Whether this nav root is its host Activity itself, rather than a Fragment it hosts. */
    val isOwnHostActivity: Boolean
      get() = hostActivity?.let(::isActivityNavRoot) == true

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
