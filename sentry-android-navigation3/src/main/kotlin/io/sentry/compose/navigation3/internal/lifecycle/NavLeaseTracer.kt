package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.SentryLevel
import io.sentry.SentryOptions

/**
 * Receives a line of text for each event a [NavLeaseCoordinator] receives, followed by indented
 * lines for what it did in response: each change of leaseholder and each call to a nav root's
 * [INavStatePublisher]. Lines describe inputs and outputs only, not the reasons for a decision.
 *
 * Must be cheap when it doesn't record: [line] should be called only to record its result.
 */
internal fun interface NavLeaseTracer {

  fun trace(options: SentryOptions, line: () -> String)
}

/** Message template of the lines [LoggerNavLeaseTracer] logs. */
internal const val NAV_LEASE_TRACE_MESSAGE: String = "Nav3 lease: %s"

/**
 * Logs each line through [SentryOptions.getLogger] at [SentryLevel.DEBUG], formatted with
 * [NAV_LEASE_TRACE_MESSAGE], so the coordinator's events, lease changes, and publisher calls are
 * visible when the SDK's debug logging is on.
 */
internal object LoggerNavLeaseTracer : NavLeaseTracer {

  override fun trace(options: SentryOptions, line: () -> String) {
    val logger = options.logger
    if (logger.isEnabled(SentryLevel.DEBUG)) {
      logger.log(SentryLevel.DEBUG, NAV_LEASE_TRACE_MESSAGE, line())
    }
  }
}

/**
 * A short name for the receiver's class, for debug output: its simple name, or its full name if
 * it's anonymous.
 */
internal val Any.debugName: String
  get() = javaClass.simpleName.ifEmpty { javaClass.name }

/**
 * A name for the receiver in debug output that tells it apart from other instances of its class:
 * its [debugName] and identity hash code, e.g., `MainActivity@1a2b3c`.
 */
internal val Any.traceName: String
  get() = "$debugName@${Integer.toHexString(System.identityHashCode(this))}"
