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
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import io.sentry.util.ExceptionUtils
import java.lang.ref.WeakReference

/**
 * Manages a lease in order to determine which [NavScopes] instance can bind nav transactions and
 * publish nav data to a shared [IScope].
 *
 * The lease has two levels:
 * 1. [Nav roots][NavRootInfo] are the lease candidates ([RootCandidate]), one per root lifecycle.
 *    Each candidate observes its nav root's lifecycle until it's disposed.
 * 2. `NavScopes` instances [join] their nav root as ranked [contributors][Contributor]. The active
 *    contributor, the best-ranked one, speaks for the nav root: it publishes the root's nav state
 *    while the root holds the lease. The others are shadowed and only stage their nav state.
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
 * This class is ***not*** thread-safe. All callers should confine their access to the same thread,
 * which must also be the thread [scheduler] runs its actions on.
 */
@Suppress("TooManyFunctions")
internal class NavLeaseCoordinator(
  /** Records each event this coordinator handles and the lease decisions it makes. */
  private val tracer: NavLeaseTracer = LoggerNavLeaseTracer,
  /**
   * The API level whose Activity callbacks to rely on. Only tests pass one other than the device's.
   */
  apiLevel: Int = Build.VERSION.SDK_INT,
  /** Runs the reelection of a nav root's active contributor after a contributor leaves. */
  private val scheduler: NavReelectScheduler = MainHandlerNavReelectScheduler(),
) {

  /** A list of all possible leaseholders. */
  private val candidates = mutableListOf<RootCandidate>()

  /** The actual leaseholder. */
  private var leaseHolder: RootCandidate? = null

  /** The last candidate to publish nav state, even if it no longer holds the lease. */
  private var lastPublisher: RootCandidate? = null

  /** How many candidates have registered under each name, to number them in traces. */
  private val registrationsByName = mutableMapOf<String, Int>()

  /**
   * Counter that lets us order candidates by when this coordinator most recently observed them in
   * resumed state.
   */
  private var resumeOrder: Long = 0

  /** Counter that ranks contributors of the same kind by when they joined. */
  private var joinOrder: Long = 0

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
   * Joins [publisher] to the [nav root][rootInfo] as a contributor of [kind] until disposal or
   * lifecycle destruction, registering the nav root as a lease candidate if it isn't one yet.
   *
   * A nav root that's already registered keeps its state, including the `NavRootInfo` it was
   * registered with. The new contributor becomes active if it outranks the active one.
   *
   * Returns `null` if the lifecycle is already destroyed.
   */
  fun join(
    scopes: IScopes,
    rootInfo: NavRootInfo,
    kind: ContributorKind,
    publisher: INavContributorPublisher,
  ): NavLeaseRegistration? {
    val lifecycle = rootInfo.lifecycle
    val lifecycleState = lifecycle.currentState

    if (lifecycleState == Lifecycle.State.DESTROYED) {
      val name = rootInfo.name ?: "NavRoot"
      trace(scopes.options) { "nav root $name not registered (its lifecycle is already destroyed)" }
      return null
    }

    val existingRoot =
      candidates.firstOrNull { it.lifecycle === lifecycle }?.also { it.checkActivity(rootInfo) }
    val root = existingRoot ?: registerRoot(scopes, rootInfo, lifecycleState)

    val contributor = Contributor(root, kind, ++joinOrder, publisher, scopes)
    root.contributors += contributor
    if (existingRoot != null) {
      root.trace { "${root.label} joined by ${kind.traceName}" }
    }
    reelect(root)
    val active = root.active
    if (existingRoot != null && active != null && active !== contributor) {
      root.trace {
        "  ${root.label} keeps its ${active.kind.traceName} active (${active.outranks(contributor)})"
      }
    }
    return contributor
  }

  /** Registers a [nav root][rootInfo] as a lease candidate until it's disposed. */
  private fun registerRoot(
    scopes: IScopes,
    rootInfo: NavRootInfo,
    lifecycleState: Lifecycle.State,
  ): RootCandidate {
    rootInfo.activity?.application?.let { activityWatcher.watch(it) }

    val initialResumeOrder = if (lifecycleState == Lifecycle.State.RESUMED) ++resumeOrder else 0
    val name = rootInfo.name ?: "NavRoot"
    val number = (registrationsByName[name] ?: 0) + 1
    registrationsByName[name] = number
    val candidate =
      RootCandidate(rootInfo, "$name#$number", lifecycleState, initialResumeOrder, scopes)
    candidate.trace {
      val host = rootInfo.activity?.debugName ?: "an unknown Activity"
      "${candidate.label} registered ($lifecycleState, in $host)"
    }

    // Only list the candidate once addObserver() succeeds, so a failure can't leave behind a
    // candidate that never observes its nav root's lifecycle.
    rootInfo.lifecycle.addObserver(candidate)
    candidates += candidate
    return candidate
  }

  /**
   * Makes the best-ranked contributor of [root] its active one. If [root]'s nav state is published,
   * demotes the previously active contributor and publishes the new one's state.
   *
   * Does nothing if the best-ranked contributor is already active, so repeated calls are harmless.
   */
  private fun reelect(root: RootCandidate) {
    val next = root.contributors.minWithOrNull(contributorRanking) ?: return
    val previous = root.active
    if (next === previous) {
      return
    }

    root.active = next
    if (previous != null) {
      root.trace {
        "  ${root.label} switches from its ${previous.kind.traceName} to its " +
          "${next.kind.traceName} (${next.outranks(previous)})"
      }
    } else if (root.hasHadActiveContributor) {
      root.trace {
        "  ${root.label} elects its ${next.kind.traceName} (its active effect left, and " +
          "${next.outranksOthers(root)})"
      }
    }
    root.hasHadActiveContributor = true

    if (previous == null) {
      // The nav root had no active contributor, so its contributors held their breadcrumbs rather
      // than dropping them. Only the elected one records what it held.
      root.contributors.forEach { it.publisher.onElectionDecided(isElected = it === next) }
    }

    // Separate configureScope() callbacks so that the scopes handle a failure of each on its own: a
    // failed demotion mustn't keep the new contributor from publishing.
    try {
      // Demote even if the nav root's state isn't published (e.g., another nav root covers it):
      // the previous contributor's unpublished transaction is still running, and no later cleanup
      // reaches a shadowed contributor. Demotion only clears scope state this contributor still
      // owns, so it leaves another nav root's published state alone.
      if (previous != null && !previous.isDetached) {
        root.trace {
          "  demote ${root.label}'s ${previous.kind.traceName}, which finishes its nav transaction"
        }
        root.scopes.configureScope { previous.publisher.demoteFrom(it) }
      }
    } finally {
      if (lastPublisher === root) {
        root.trace { "  publish ${root.label}'s ${next.kind.traceName}" }
        root.scopes.configureScope { next.publisher.publishTo(it) }
      }
    }
    if (lastPublisher !== root && !root.hasHandledFirstUpdate && next.hasSeenBackStackUpdate) {
      // The new contributor's earlier update only staged its nav state while it was shadowed.
      next.forwardBackStackUpdate()
    }
  }

  /**
   * Posts a reelection of [root]'s active contributor to [scheduler], which does nothing if [root]
   * has been disposed by the time it runs. Posts at most one at a time per root.
   */
  private fun postReelect(root: RootCandidate) {
    if (root.isReelectPosted) {
      return
    }
    root.isReelectPosted = true
    scheduler.post {
      root.isReelectPosted = false
      if (!root.isDisposed) {
        reelect(root)
      }
    }
  }

  /**
   * Gives [candidate] one chance to acquire the lease on its first back-stack update, and no-ops
   * otherwise.
   */
  private fun onBackStackUpdate(candidate: RootCandidate, scope: IScope) {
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
      else -> transferLeaseTo(candidate, scope)
    }
  }

  /**
   * Hands the lease to [next], which is resumed, or releases it if [scope] is unavailable. Traces
   * that [next] is resumed as the reason.
   */
  private fun handOffLease(next: RootCandidate, scope: IScope?) {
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
    candidate: RootCandidate?,
    scope: IScope,
    from: RootCandidate? = leaseHolder,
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
        previous.unpublishFrom(scope)
      }
      candidate.trace { "  publish ${candidate.label}" }
      candidate.publishTo(scope)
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
      holder.unpublishFrom(scope)
    }
  }

  /** Traces the line [line] builds, with this candidate's scopes' options. */
  private fun RootCandidate.trace(line: () -> String) {
    trace(scopes.options, line)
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
  private val RootCandidate.hostName: String
    get() = hostActivity?.debugName ?: "its host Activity"

  /** This candidate's label, or `none` given `null`. */
  private val RootCandidate?.label: String
    get() = this?.name ?: "none"

  /**
   * The eligible candidate most recently observed to be in a resumed state, other than [excluding].
   *
   * Only candidates whose current state is at least [minimumState] are considered. Candidates
   * hosted by [excludingHostedBy] are skipped.
   */
  private fun mostRecentlyResumedCandidate(
    excluding: RootCandidate? = null,
    minimumState: Lifecycle.State = Lifecycle.State.STARTED,
    excludingHostedBy: Activity? = null,
  ): RootCandidate? =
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
   * Gives [candidate] the lease if its back stack has had an initial update and [scope] is
   * available.
   */
  private fun resumeCandidate(candidate: RootCandidate, scope: IScope?) {
    // A null scope (e.g., the SDK is disabled) still records the lifecycle transition so that the
    // candidate remains eligible for fallback once the scope becomes available.
    candidate.resume(++resumeOrder)
    candidate.trace { "${candidate.label} resumed" }

    when {
      // A leaseholder resuming keeps the lease without a decision, so it isn't traced.
      leaseHolder === candidate -> Unit
      !candidate.canReceiveLease ->
        candidate.trace {
          "  no lease for ${candidate.label} (it hasn't applied its first back stack update)"
        }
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
  private fun pauseCandidate(candidate: RootCandidate, scope: IScope?) {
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
  private fun stopCandidate(candidate: RootCandidate, scope: IScope?) {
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
  private fun unregisterCandidate(candidate: RootCandidate, scope: IScope?) {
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
      candidate.unpublishFrom(scope)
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
   * [can receive the lease][RootCandidate.canReceiveLease].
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
        holder.retryTransactionPublication(scope)
      } else {
        holder.trace { "  ${holder.label} doesn't retry its nav transaction (no scope)" }
      }
    }
  }

  /**
   * A [nav root][rootInfo] eligible to hold the lease managed by [NavLeaseCoordinator].
   *
   * Publishes the nav state of its [active] contributor, and does nothing while it has none.
   *
   * [Disposed][dispose] upon the nav root's destruction or when its last contributor leaves.
   */
  private inner class RootCandidate(
    rootInfo: NavRootInfo,
    /** This candidate's name in traces, unique within the coordinator. */
    val name: String,
    initialState: Lifecycle.State,
    initialResumeOrder: Long,
    /** The scopes of the contributor that registered this nav root. */
    val scopes: IScopes,
  ) : INavStatePublisher, LifecycleEventObserver {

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

    /**
     * Whether this candidate has handled its first back-stack update, i.e., the first one an active
     * contributor forwarded.
     */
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

    val lifecycle: Lifecycle = rootInfo.lifecycle

    /** The contributors that joined this nav root and haven't left, in join order. */
    val contributors = mutableListOf<Contributor>()

    /**
     * The contributor that speaks for this nav root, or `null` while a reelection is posted after
     * the active one left.
     */
    var active: Contributor? = null

    /** Whether any contributor has been active, so that later reelections are logged. */
    var hasHadActiveContributor = false

    /** Whether a reelection is posted and hasn't run yet. */
    var isReelectPosted = false

    var isDisposed = false
      private set

    /** Whether this candidate has stopped since registration. */
    var wasStopped: Boolean = false
      private set

    private var hasLoggedActivityMismatch = false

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

    override fun publishTo(scope: IScope) {
      active?.publisher?.publishTo(scope)
    }

    override fun retryTransactionPublication(scope: IScope) {
      active?.publisher?.retryTransactionPublication(scope)
    }

    override fun unpublishFrom(scope: IScope) {
      active?.publisher?.unpublishFrom(scope)
    }

    override fun onUnregistered(scope: IScope?) {
      active?.publisher?.onUnregistered(scope)
    }

    /** Disposes of this candidate once its last contributor leaves the composition. */
    fun dispose() {
      dispose(reason = "left the composition")
    }

    /**
     * Unregisters this candidate, tracing [reason] as why, then detaches its contributors. Only the
     * active contributor's publisher is told it was unregistered. Repeated calls do nothing.
     */
    fun dispose(reason: String) {
      if (isDisposed) {
        return
      }
      isDisposed = true
      trace { "$name $reason" }
      lifecycle.removeObserver(this)
      contributors.forEach { it.isDetached = true }
      contributors.clear()

      try {
        withScopeOrNull { scope ->
          try {
            unregisterCandidate(this, scope)
          } finally {
            onUnregistered(scope)
          }
        }
      } finally {
        // Kept until now so that unregistering unpublishes the active contributor's nav state.
        active = null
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

    /**
     * Logs once if a joining contributor describes this nav root with a different host Activity
     * than the contributor that registered it. The first contributor's stays in use.
     */
    fun checkActivity(rootInfo: NavRootInfo) {
      if (hasLoggedActivityMismatch || rootInfo.activity === hostActivity) {
        return
      }
      hasLoggedActivityMismatch = true
      scopes.options.logger.log(
        SentryLevel.DEBUG,
        "A Nav3 effect joined a nav root hosted by %s with a different Activity, %s; ignoring it.",
        hostActivity?.javaClass?.name,
        rootInfo.activity?.javaClass?.name,
      )
    }
  }

  /**
   * A `NavScopes` instance's membership of its nav [root], ranked by [kind], then by [joinOrder].
   *
   * Only the [active][RootCandidate.active] contributor forwards back-stack updates to its root and
   * can hold the lease. The others are shadowed.
   */
  private inner class Contributor(
    val root: RootCandidate,
    val kind: ContributorKind,
    val joinOrder: Long,
    val publisher: INavContributorPublisher,
    private val scopes: IScopes,
  ) : NavLeaseRegistration {

    /** Whether this contributor left its root, or its root was disposed. */
    var isDetached = false

    /** Whether this contributor has had a back-stack update, active or not. */
    var hasSeenBackStackUpdate = false
      private set

    override val hasLease: Boolean
      get() = !isDetached && root.active === this && leaseHolder === root

    override val isShadowed: Boolean
      get() = root.active !== this

    override val isAwaitingReelection: Boolean
      get() = !isDetached && root.active == null

    override fun onBackStackUpdate() {
      if (isDetached) {
        return
      }
      hasSeenBackStackUpdate = true
      // A shadowed contributor mustn't spend its root's first-update chance.
      if (root.active === this) {
        forwardBackStackUpdate()
      }
    }

    /** Gives the root its chance to acquire the lease on its first back-stack update. */
    fun forwardBackStackUpdate() {
      var callbackInvoked = false
      scopes.configureScope { scope ->
        callbackInvoked = true
        this@NavLeaseCoordinator.onBackStackUpdate(root, scope)
      }
      if (!callbackInvoked && !root.hasHandledFirstUpdate) {
        root.trace {
          "${root.name} applied a back stack update without a scope (doesn't count as its first)"
        }
      }
    }

    override fun dispose() {
      if (isDetached) {
        return
      }

      val wasActive = root.active === this
      if (wasActive && root.contributors.size == 1) {
        root.dispose()
        return
      }

      val wasPublished = wasActive && lastPublisher === root
      root.trace {
        "${root.label}'s ${kind.traceName} left the composition" +
          if (wasActive) "" else " (it wasn't active)"
      }
      isDetached = true
      root.contributors.remove(this)
      if (wasActive) {
        root.active = null
      }

      try {
        root.withScopeOrNull { scope ->
          try {
            if (scope != null && wasPublished) {
              root.trace { "  unpublish ${root.label}'s ${kind.traceName}" }
              publisher.unpublishFrom(scope)
            }
          } finally {
            publisher.onUnregistered(scope)
          }
        }
      } finally {
        // Reelection is deferred so that a contributor leaving along with this one (e.g., an
        // effect in its subcomposition) never becomes active.
        if (root.contributors.isEmpty()) {
          root.dispose()
        } else {
          postReelect(root)
        }
      }
    }
  }

  /** Ranks contributors best first: [MANUAL][ContributorKind.MANUAL] first, then by join order. */
  private val contributorRanking = compareBy<Contributor>({ it.kind }, { it.joinOrder })

  /** Why this contributor ranks above [other], for traces. */
  private fun Contributor.outranks(other: Contributor): String =
    if (kind != other.kind) MANUAL_OUTRANKS_AUTO else "it joined first"

  /** Why this contributor ranks above the other contributors of [root], for traces. */
  private fun Contributor.outranksOthers(root: RootCandidate): String {
    val others = root.contributors.filter { it !== this }
    return when {
      others.isEmpty() -> "it's the only one left"
      others.all { it.kind != kind } -> MANUAL_OUTRANKS_AUTO
      else -> "it joined first"
    }
  }

  /** How traces name an effect of this kind. */
  private val ContributorKind.traceName: String
    get() =
      when (this) {
        ContributorKind.MANUAL -> "manual effect"
        ContributorKind.AUTO -> "auto-instrumented effect"
      }
}

/** Why a manual effect speaks for its nav root over an auto-instrumented one, for traces. */
private const val MANUAL_OUTRANKS_AUTO = "a manual effect outranks an auto-instrumented one"

/**
 * The [NavLeaseCoordinator] shared by every `SentryNavEffect` and auto-instrumented `NavDisplay` in
 * the process.
 *
 * **Lifetime**
 *
 * The default coordinator lives as long as the process, since lease state follows nav root
 * lifecycles rather than the SDK's. Closing and re-initializing the SDK doesn't require a reset
 * because:
 *
 * - `SentryNavEffect` resolves the current scopes on every call;
 *
 * - while the SDK is closed, bookkeeping continues without a scope; and
 *
 * - unpublishing compares by reference, so values published to an earlier scope don't affect the
 *   current one.
 *
 * Limitation: A nav transaction that's still running when the SDK is closed and re-initialized can
 * be bound to the new scope the next time it's published, although its client has been closed.
 * Spans then attach to it, and are lost, until it times out or the next navigation finishes it.
 */
internal val defaultNavLeaseCoordinator: NavLeaseCoordinator = NavLeaseCoordinator()

/**
 * A contributor's membership of its nav root's lease candidacy with a [NavLeaseCoordinator],
 * starting from [NavLeaseCoordinator.join] and continuing until it's [disposed][dispose] or its
 * lifecycle is destroyed.
 */
internal interface NavLeaseRegistration {

  /** Whether the contributor's nav root holds the nav lease and the contributor speaks for it. */
  val hasLease: Boolean

  /** Whether another contributor speaks for the nav root, or none does for the moment. */
  val isShadowed: Boolean

  /**
   * Whether no contributor speaks for the nav root because the active one left and the reelection
   * of its successor hasn't run yet. The contributor is also [shadowed][isShadowed] meanwhile.
   */
  val isAwaitingReelection: Boolean

  /**
   * Gives the nav root a chance to acquire the lease before its first back-stack update, if the
   * contributor speaks for it.
   */
  fun onBackStackUpdate()

  /**
   * Leaves the nav root, unpublishing the contributor's nav state, and unregisters the nav root if
   * it was the last contributor. Calls [INavStatePublisher.onUnregistered] even if cleanup throws.
   * Repeated calls do nothing.
   */
  fun dispose()
}

/** Publishes nav state to the shared [IScope]. */
internal interface INavStatePublisher {

  /** Publishes the staged nav state to [scope]. */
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

/** Publishes a nav root contributor's nav state to the shared [IScope]. */
internal interface INavContributorPublisher : INavStatePublisher {

  /**
   * Finishes and unbinds the published nav transaction, keeping its request so that a later
   * [publishTo] starts a new one, and removes the published nav data from [scope].
   */
  fun demoteFrom(scope: IScope)

  /**
   * Called when a nav root that had no active contributor elects one, with whether this contributor
   * was [elected][isElected]. Breadcrumbs held while
   * [awaiting reelection][NavLeaseRegistration.isAwaitingReelection] should be recorded if it was,
   * and discarded otherwise.
   */
  fun onElectionDecided(isElected: Boolean)
}
