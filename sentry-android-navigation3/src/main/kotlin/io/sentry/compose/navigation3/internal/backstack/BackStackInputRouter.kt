package io.sentry.compose.navigation3.internal.backstack

import androidx.lifecycle.Lifecycle
import io.sentry.compose.navigation3.internal.lifecycle.DefaultNavDecisionLog
import io.sentry.compose.navigation3.internal.lifecycle.NavDecisionLog
import io.sentry.compose.navigation3.internal.lifecycle.NavStatePipeline

/**
 * Ensures that each Activity or Fragment records the back stack of at most one of its nav effects.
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
 *  manual nav effect    auto nav effect    auto nav effect
 *          │                   │                  │
 *          └───────────────────┼──────────────────┘
 *                              │ BackStackInput, BackStackSnapshots
 *                              ▼
 *                    BackStackInputRouter            Which nav effect records
 *                              │                     for an Activity or Fragment?
 *                              │ the chosen input's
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
 * See [inputsToRecord] for the rules by which this class chooses an input.
 *
 * **Handovers**
 *
 * The choice is made again whenever an input connects or disconnects. If a different input is
 * chosen for the same [RecordingKey], the observer stays, and continues from the new input's latest
 * snapshot. If the top of the back stack is the same entry as before, the current screen isn't
 * recorded again: its screen name, breadcrumb, and nav transaction stay as they are, even if the
 * new input's mapper would name the entry differently.
 *
 * **Usage**
 *
 * All nav effects that write to the same `IScope` must use the same instance.
 *
 * 1. When a nav effect enters the composition, call [connect] with its input.
 *
 * 2. Pass each update of its back stack to [BackStackConnection.onBackStackChanged].
 *
 * 3. When the nav effect leaves the composition, call [BackStackConnection.dispose].
 *
 * If a nav effect must start over while it's in the composition, call
 * [BackStackConnection.dispose], then [BackStackConnection.reconnect] rather than [connect].
 * Otherwise, the nav effect would count as the newest one.
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. All callers must confine their access to the main thread.
 */
internal class BackStackInputRouter(
  private val pipeline: NavStatePipeline,
  /**
   * Logs the choices that the [NavStatePipeline] can't see.
   *
   * This class must write one "input line" when an input connects but isn't chosen, and one when a
   * recording is handed over. It must not write a line for the only input of an Activity or
   * Fragment.
   *
   * See [NavDecisionLog] for the rules that every line must follow.
   */
  private val decisionLog: NavDecisionLog = DefaultNavDecisionLog(),
) {

  /** The connections that haven't been disposed, sorted by [Connection.place]. */
  private val connections = mutableListOf<Connection>()

  private var nextPlace = 0

  private val recordings = mutableMapOf<RecordingKey, Recording>()

  /**
   * Connects [input], which may be chosen or passed over from now on, until the returned connection
   * is disposed.
   */
  fun connect(input: BackStackInput): BackStackConnection = connect(input, place = nextPlace++)

  private fun connect(input: BackStackInput, place: Int): BackStackConnection {
    val connection = Connection(input, place)
    connections += connection
    connections.sortBy { it.place }
    route()

    if (!connection.isRecorded) {
      decisionLog.log { "${input.owner.name}: ignoring ${input.kind} nav effect" }
    }
    return connection
  }

  /** Makes the [recordings] match the inputs that [inputsToRecord] chooses. */
  private fun route() {
    val chosenInputs = inputsToRecord(connections.map { it.input })
    val chosenConnections = connections.filter { it.input in chosenInputs }

    stopRecordingsExcept(chosenConnections.map { it.input.recordingKey }.toSet())
    chosenConnections.forEach(::recordFrom)
  }

  private fun stopRecordingsExcept(keys: Set<RecordingKey>) {
    (recordings.keys - keys).forEach { recordings.remove(it)?.observer?.dispose() }
  }

  private fun recordFrom(connection: Connection) {
    val recording = recordings[connection.input.recordingKey]
    when {
      recording == null -> startRecording(connection)
      recording.source !== connection -> handOver(recording, connection)
    }
  }

  private fun startRecording(connection: Connection) {
    val input = connection.input
    val observer = CoordinatedBackStackObserver(input.scopes, pipeline)
    recordings[input.recordingKey] = Recording(observer, connection)
    observer.attach(input.owner)
    recordLatestSnapshot(connection, observer)
  }

  private fun handOver(recording: Recording, connection: Connection) {
    val input = connection.input
    val previousKind = recording.source.input.kind
    decisionLog.log {
      "${input.owner.name}: switching from $previousKind nav effect to ${input.kind} nav effect"
    }

    recording.source = connection
    recordLatestSnapshot(connection, recording.observer)
  }

  private fun recordLatestSnapshot(
    connection: Connection,
    observer: CoordinatedBackStackObserver,
  ) {
    // While an owner is being destroyed, its inputs disconnect one by one. The ones that remain are
    // about to leave too, so the user isn't on their screens.
    if (connection.input.owner.lifecycle.currentState != Lifecycle.State.DESTROYED) {
      connection.latestSnapshot?.let(observer::onBackStackChanged)
    }
  }

  private inner class Connection(val input: BackStackInput, val place: Int) : BackStackConnection {

    /** Kept while the input isn't recorded too, so that a handover can continue from it. */
    var latestSnapshot: BackStackSnapshot<*>? = null
      private set

    val isRecorded: Boolean
      get() = recording != null

    private val recording: Recording?
      get() = recordings[input.recordingKey]?.takeIf { it.source === this }

    override fun onBackStackChanged(snapshot: BackStackSnapshot<*>) {
      latestSnapshot = snapshot
      recording?.observer?.onBackStackChanged(snapshot)
    }

    override fun dispose() {
      if (connections.remove(this)) {
        route()
      }
    }

    override fun reconnect(input: BackStackInput): BackStackConnection {
      dispose()
      return connect(input, place)
    }
  }

  /** An [observer], and the connection whose snapshots it's receiving. */
  private class Recording(val observer: CoordinatedBackStackObserver, var source: Connection)
}

/** A [BackStackInput]'s connection to a [BackStackInputRouter], until it's [disposed][dispose]. */
internal interface BackStackConnection {

  /**
   * Reports the back stack's new state.
   *
   * Callers must not report the same state twice in a row, as doing so may duplicate Sentry data.
   */
  fun onBackStackChanged(snapshot: BackStackSnapshot<*>)

  /** Disconnects the input. Repeated calls no-op. */
  fun dispose()

  /**
   * Replaces this connection with a new one for [input], and disposes this one if it hasn't been
   * disposed.
   *
   * The new connection takes this one's place in the order that decides which input is the newest.
   * It starts without a snapshot, so the caller must report the back stack's state to it.
   */
  fun reconnect(input: BackStackInput): BackStackConnection
}

/**
 * The [BackStackInputRouter] shared by default by all nav effects.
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
internal val defaultBackStackInputRouter: BackStackInputRouter =
  BackStackInputRouter(NavStatePipeline())
