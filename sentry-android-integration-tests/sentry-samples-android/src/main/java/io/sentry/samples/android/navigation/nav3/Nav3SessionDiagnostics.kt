package io.sentry.samples.android.navigation.nav3

import io.sentry.ILogger
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import io.sentry.android.core.SentryAndroidOptions
import io.sentry.samples.android.navigation.common.NavigationSampleConfig

/** Something during a session that explains why a transaction is missing. */
internal enum class SessionNoteKind(val reason: String) {
  NAV_TRANSACTION_BLOCKED(
    "Nav3 didn't start it: another transaction was bound to the scope (SDK log)",
  ),
  INTERACTION_TRANSACTION_BLOCKED(
    "the SDK didn't start it: another transaction was bound to the scope (SDK log)",
  ),
  IDLE_TRANSACTION_DROPPED("the SDK dropped it: an idle transaction with no child spans (SDK log)"),
  UI_LOAD_CANCELLED_BY_SAMPLE(
    "the sample cancelled it: the setup screen's Activity ui.load toggle is off",
  ),
  TRANSACTION_DISCARDED("the SDK probably discarded it"),
}

/**
 * A [SessionNoteKind] that happened at [epochMillis]. [subject] is what it names: a route, view id,
 * transaction name, or Activity name, or a discard reason for
 * [TRANSACTION_DISCARDED][SessionNoteKind.TRANSACTION_DISCARDED].
 */
// Not a data class: two identical notes must stay distinct when they're matched to events.
internal class SessionNote(val epochMillis: Long, val kind: SessionNoteKind, val subject: String)

/**
 * A decision of the SDK's Nav3 lease coordinator, from its trace: the [event] it handled at
 * [epochMillis], and the [outcomes] it decided, e.g., which nav root holds the lease.
 */
// Not a data class: two identical decisions must stay distinct in the timeline.
internal class LeaseDecision(
  val epochMillis: Long,
  val event: String,
  val outcomes: List<String>,
) {
  fun withOutcome(outcome: String) = LeaseDecision(epochMillis, event, outcomes + outcome)
}

/** The SDK and sample settings a session was launched with. */
internal class SessionConfig(
  val tracingEnabled: Boolean,
  val activityTracing: Boolean,
  val userInteractionTracing: Boolean,
  val navigationTransactions: Boolean,
  val activityUiLoadToggle: Boolean,
  val debugLogging: Boolean,
  val clientReports: Boolean,
) {
  fun describe(): String =
    listOf(
        "tracing" to tracingEnabled,
        "Activity tracing" to activityTracing,
        "Activity ui.load toggle" to activityUiLoadToggle,
        "navigation transactions" to navigationTransactions,
        "user interaction transactions" to userInteractionTracing,
        "SDK debug log" to debugLogging,
        "client reports" to clientReports,
      )
      .joinToString(" · ") { (name, enabled) -> "$name ${if (enabled) "on" else "off"}" }

  companion object {
    fun from(options: SentryOptions, configuration: NavigationSampleConfig) =
      SessionConfig(
        tracingEnabled = options.isTracingEnabled,
        activityTracing =
          (options as? SentryAndroidOptions)?.isEnableAutoActivityLifecycleTracing ?: false,
        userInteractionTracing = options.isEnableUserInteractionTracing,
        navigationTransactions = configuration.enableNavigationTransactions,
        activityUiLoadToggle = configuration.enableActivityUiLoadTransaction,
        debugLogging = options.isDebug,
        clientReports = options.isSendClientReports,
      )
  }
}

/**
 * Passes every SDK log message on to [delegate], and records the ones that explain a missing
 * transaction.
 *
 * The SDK's logger is called on any thread, possibly while the SDK holds a lock, so this only
 * records the message and never calls back into the SDK.
 */
internal class SessionNoteLogger(private val delegate: ILogger) : ILogger {

  override fun log(level: SentryLevel, message: String, vararg args: Any?) {
    recordNote(message, args)
    delegate.log(level, message, *args)
  }

  override fun log(level: SentryLevel, message: String, throwable: Throwable?) {
    delegate.log(level, message, throwable)
  }

  override fun log(
    level: SentryLevel,
    throwable: Throwable?,
    message: String,
    vararg args: Any?,
  ) {
    recordNote(message, args)
    delegate.log(level, throwable, message, *args)
  }

  override fun isEnabled(level: SentryLevel?): Boolean = delegate.isEnabled(level)

  private fun recordNote(message: String, args: Array<out Any?>) {
    if (message == NAV_LEASE_TRACE_MESSAGE) {
      args.firstOrNull()?.let { NavigationSessionLog.recordLeaseTrace(it.toString()) }
      return
    }
    // Matched on the SDK's message templates. If one changes, the reason becomes "unknown".
    val kind =
      when (message) {
        NAV_TRANSACTION_BLOCKED_MESSAGE -> SessionNoteKind.NAV_TRANSACTION_BLOCKED
        INTERACTION_TRANSACTION_BLOCKED_MESSAGE -> SessionNoteKind.INTERACTION_TRANSACTION_BLOCKED
        IDLE_TRANSACTION_DROPPED_MESSAGE -> SessionNoteKind.IDLE_TRANSACTION_DROPPED
        else -> return
      }
    val subject = args.firstOrNull()?.toString() ?: return
    NavigationSessionLog.recordNote(kind, subject)
  }
}

/** The template of the lines the SDK's Nav3 lease coordinator traces at DEBUG level. */
private const val NAV_LEASE_TRACE_MESSAGE = "Nav3 lease: %s"
private const val NAV_TRANSACTION_BLOCKED_MESSAGE =
  "Nav3 transaction for route %s is blocked by another active transaction."
private const val INTERACTION_TRANSACTION_BLOCKED_MESSAGE =
  "Transaction won't be created for view with id: %s since there's already a transaction " +
    "bound to the Scope."
private const val IDLE_TRANSACTION_DROPPED_MESSAGE =
  "Dropping idle transaction %s because it has no child spans"
