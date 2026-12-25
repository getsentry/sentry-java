package io.sentry.compose.navigation3.internal

import androidx.lifecycle.Lifecycle
import io.sentry.compose.navigation3.internal.backstack.BackStackSnapshot
import io.sentry.compose.navigation3.internal.lifecycle.DefaultNavDecisionLog
import io.sentry.compose.navigation3.internal.lifecycle.NavDecisionLog
import io.sentry.compose.navigation3.internal.lifecycle.NavStatePipeline

/**
 * A facility for ignoring all but one [NavEffect] per
 * [NavEffectOwner][io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner].
 *
 * **The big picture: Managing access to the globally shared `IScope`**
 *
 * The Android SDK writes nav data to a globally shared `IScope` instance. To avoid overwriting or
 * misattributing nav state, only one nav effect may write to that `IScope` at a time. We use a
 * two-tiered system to ensure as much:
 *
 * - *Tier 1*: Filter out all but one candidate nav effect per Activity or Fragment. (The nav
 *   effects that are kept are called the "filtered set".)
 *
 * - *Tier 2*: Select a single nav effect from the filtered set, based (roughly) on which nav effect
 *   owner is currently in a resumed state. Publish the nav state of the selected effect to the
 *   shared `IScope`.
 *
 * This class is in charge of (1); the [nav state pipeline][NavStatePipeline] handles (2).
 *
 * **Defining the filtered set**
 *
 * To construct the filtered set, we choose [manual][NavEffectCandidate.Manual] nav effects over
 * [auto][NavEffectCandidate.Auto] effects, and newer nav effects over older effects of the same
 * kind. The set is updated whenever a nav effect enters or leaves the composition, meaning an
 * effect that is originally filtered out may join the set at a later time.
 *
 * Most owners will only have a single nav effect. Those that have multiples usually do so for one
 * of the following reasons:
 *
 * 1. the host app manually invokes a single `SentryNavEffect` per owner but also uses Nav3
 *    auto-instrumentation via the Sentry Android Gradle Plugin;
 *
 * 2. the host app switches between separate `NavDisplay` <> `SentryNavEffect` pairs in the same
 *    owner (e.g., from a login flow to the main flow) and animates the change, so that both effects
 *    are briefly in the composition; or
 *
 * 3. the host app has several `NavDisplay` <> `SentryNavEffect` pairs in the same owner permanently
 *    (e.g., side by side).
 *
 * Our preferences follow from the first two reasons. In (1), both effects observe the same back
 * stack, so ignoring the auto one loses nothing, and keeping the manual one respects the mapper and
 * options that the host app chose. In (2), the newer effect belongs to the content that's replacing
 * the older effect's, so it's the one for the screen that the user is moving to.
 *
 * Our public docs call out (3) as unsupported, so we ignore it here.
 *
 * This class doesn't merge the back stacks of several nav effects, but instead chooses one and
 * ignores the others. In particular, it prefers [manual][NavEffectCandidate.Manual] effects to
 * [auto][NavEffectCandidate.Auto] ones, and newer effects to older ones of the same kind.
 *
 * An owner usually has several nav effects for one of two reasons, neither of which warrants
 * merging. If a manual and an auto nav effect observe the same back stack, the manual one has the
 * host app's own mapper and options. If one nav effect's content is replacing another's, e.g., in a
 * `Crossfade`, the user is already on the newer one's screen.
 *
 * **Why an Activity or Fragment can have several nav effects**
 *
 * There are two kinds of nav effect:
 *
 * - manual nav effects, which are the `SentryNavEffect`s that the host app calls; and
 *
 * - auto nav effects, which the Sentry Android Gradle Plugin adds to `NavDisplay`s.
 *
 * An app that uses the plugin and also calls `SentryNavEffect` has both kinds for one `NavDisplay`.
 * If both were recorded, each navigation would produce two breadcrumbs and two nav transactions.
 *
 * The content of a Compose `Dialog` is an exception: a manual nav effect there records alongside a
 * nav effect in the content beneath, because the two are for different screens.
 *
 * **Where this class fits**
 *
 * Two components decide what's written to the shared `IScope`:
 * ```text
 *   Multiple nav effects in one owning Activity or Fragment
 *
 *   manual nav effect    auto nav effect    auto nav effect
 *          │                   │                  │
 *          │                   │                  │
 *          └───────────────────┼──────────────────┘
 *                              │ NavEffectCandidate, BackStackSnapshots
 *                              ▼
 *                     NavEffectFilter                Which nav effect records
 *                              │                     for an Activity or Fragment?
 *                              │ the chosen candidate's
 *                              │ BackStackSnapshots
 *                              ▼
 *                CoordinatedBackStackObserver
 *                (one for each RecordingKey)
 *                              │
 *                              ▼
 *                      NavStatePipeline              Which Activity or Fragment
 *                              │                     is the user on?
 *                              ▼
 *                        shared IScope
 * ```
 *
 * See [candidatesToRecord] for the rules by which this class chooses a candidate.
 *
 * **Handovers**
 *
 * The choice is made again whenever a candidate connects or disconnects. If a different candidate
 * is chosen for the same [RecordingKey], the observer stays, and continues from the new candidate's
 * latest snapshot. If the top of the back stack is the same entry as before, the current screen
 * isn't recorded again: its screen name, breadcrumb, and nav transaction stay as they are, even if
 * the new candidate's mapper would name the entry differently.
 *
 * **Usage**
 *
 * All nav effects that write to the same `IScope` must use the same instance.
 *
 * 1. When a nav effect enters the composition, call [connect] with a candidate that describes it.
 *
 * 2. Pass each update of its back stack to [NavEffectConnection.onBackStackChanged].
 *
 * 3. When the nav effect leaves the composition, call [NavEffectConnection.dispose].
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. All callers must confine their access to the main thread.
 */
internal class NavEffectFilter(
  private val pipeline: NavStatePipeline,
  /**
   * Logs the choices that the [NavStatePipeline] can't see.
   *
   * This class must write one "filter line" when a candidate connects but isn't chosen, and one
   * when a recording is handed over. It must not write a line for the only candidate of an Activity
   * or Fragment.
   *
   * See [NavDecisionLog] for the rules that every line must follow.
   */
  private val decisionLog: NavDecisionLog = DefaultNavDecisionLog(),
) {

  /** The connections that haven't been disposed, in the order in which they were made. */
  private val connections = mutableListOf<Connection>()

  private val recordings = mutableMapOf<RecordingKey, Recording>()

  /**
   * Connects [candidate], which may be chosen or passed over from now on, until the returned
   * connection is disposed.
   */
  fun connect(candidate: NavEffectCandidate): NavEffectConnection {
    val connection = Connection(candidate)
    connections += connection
    updateRecordings()

    if (!connection.isRecorded) {
      decisionLog.log { "${candidate.owner.name}: ignoring ${candidate.logLabel} nav effect" }
    }
    return connection
  }

  /** Makes the [recordings] match the candidates that [candidatesToRecord] chooses. */
  private fun updateRecordings() {
    val chosenCandidates = candidatesToRecord(connections.map { it.candidate })
    val chosenConnections = connections.filter { it.candidate in chosenCandidates }

    stopRecordingsExcept(chosenConnections.map { it.candidate.recordingKey }.toSet())
    chosenConnections.forEach(::recordFrom)
  }

  private fun stopRecordingsExcept(keys: Set<RecordingKey>) {
    (recordings.keys - keys).forEach { recordings.remove(it)?.observer?.dispose() }
  }

  private fun recordFrom(connection: Connection) {
    val recording = recordings[connection.candidate.recordingKey]
    when {
      recording == null -> startRecording(connection)
      recording.source !== connection -> handOver(recording, connection)
    }
  }

  private fun startRecording(connection: Connection) {
    val candidate = connection.candidate
    val observer = CoordinatedBackStackObserver(candidate.scopes, pipeline)
    recordings[candidate.recordingKey] = Recording(observer, connection)
    observer.attach(candidate.owner, candidate.isInDialogWindow)
    recordLatestSnapshot(connection, observer)
  }

  private fun handOver(recording: Recording, connection: Connection) {
    val candidate = connection.candidate
    val previousLabel = recording.source.candidate.logLabel
    val newLabel = candidate.logLabel
    decisionLog.log {
      "${candidate.owner.name}: switching from $previousLabel nav effect to $newLabel nav effect"
    }

    recording.source = connection
    recordLatestSnapshot(connection, recording.observer)
  }

  private fun recordLatestSnapshot(
    connection: Connection,
    observer: CoordinatedBackStackObserver,
  ) {
    // While an owner is being destroyed, its candidates disconnect one by one. Those that remain
    // are about to leave too, so the user isn't on their screens.
    if (connection.candidate.owner.lifecycle.currentState != Lifecycle.State.DESTROYED) {
      connection.latestSnapshot?.let(observer::onBackStackChanged)
    }
  }

  private inner class Connection(val candidate: NavEffectCandidate) : NavEffectConnection {

    /** Kept while the candidate isn't recorded too, so that a handover can continue from it. */
    var latestSnapshot: BackStackSnapshot<*>? = null
      private set

    val isRecorded: Boolean
      get() = recording != null

    private val recording: Recording?
      get() = recordings[candidate.recordingKey]?.takeIf { it.source === this }

    override fun onBackStackChanged(snapshot: BackStackSnapshot<*>) {
      latestSnapshot = snapshot
      recording?.observer?.onBackStackChanged(snapshot)
    }

    override fun dispose() {
      if (connections.remove(this)) {
        updateRecordings()
      }
    }
  }

  /** An [observer], and the connection whose snapshots it's receiving. */
  private class Recording(val observer: CoordinatedBackStackObserver, var source: Connection)
}

/** The word for this candidate's kind in the filter lines. */
private val NavEffectCandidate.logLabel: String
  get() =
    when (this) {
      is NavEffectCandidate.Manual -> "manual"
      is NavEffectCandidate.Auto -> "auto"
    }

/** A nav effect's connection to a [NavEffectFilter], until it's [disposed][dispose]. */
internal interface NavEffectConnection {

  /**
   * Reports a change to the back stack, or to the options that apply to it.
   *
   * Callers must not report the same state twice in a row, as doing so may duplicate Sentry data.
   */
  fun onBackStackChanged(snapshot: BackStackSnapshot<*>)

  /** Disconnects the nav effect. Repeated calls no-op. */
  fun dispose()
}

/**
 * The [NavEffectFilter] shared by default by all nav effects.
 *
 * **Lifetime**
 *
 * The default instance and its [NavStatePipeline] live as long as the process, since they follow
 * nav effect lifecycles rather than the SDK's. Closing and re-initializing the SDK doesn't require
 * a reset because:
 *
 * - nav effects resolve the current scopes on every call;
 *
 * - while the SDK is closed, [NavStatePipeline] keeps tracking Activities and nav effects, but
 *   publishes nothing, since there's no scope; and
 *
 * - unpublishing compares by reference, so values published to an earlier scope don't affect the
 *   current one.
 *
 * Not resetting has two limitations:
 *
 * - The new scope has no screen name or navigation context until the published nav effect navigates
 *   or another nav effect is published, because [NavStatePipeline] doesn't detect the new scope.
 *
 * - A nav transaction that's still running when the SDK is closed and re-initialized can be bound
 *   to the new scope the next time it's published, although its client has been closed. Spans then
 *   attach to it, and are lost, until it times out or the next navigation finishes it.
 */
internal val defaultNavEffectFilter: NavEffectFilter = NavEffectFilter(NavStatePipeline())
