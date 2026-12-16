package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.SentryLevel
import io.sentry.SentryOptions

/**
 * Receives a line of text for each event a [NavForegroundCoordinator] handles, which names the nav
 * root the user is on after it, followed by indented lines for what it changed in the scope, if
 * anything.
 *
 * Must be cheap when it doesn't record: [line] should be called only to record its result.
 */
internal fun interface NavForegroundTracer {

  fun trace(options: SentryOptions, line: () -> String)
}

/** Message template of the lines [LoggerNavForegroundTracer] logs. */
internal const val NAV_FOREGROUND_TRACE_MESSAGE: String = "Nav3 foreground: %s"

/**
 * Logs each line through [SentryOptions.getLogger] at [SentryLevel.DEBUG], formatted with
 * [NAV_FOREGROUND_TRACE_MESSAGE], so the coordinator's decisions are visible when the SDK's debug
 * logging is on.
 */
internal object LoggerNavForegroundTracer : NavForegroundTracer {

  override fun trace(options: SentryOptions, line: () -> String) {
    val logger = options.logger
    if (logger.isEnabled(SentryLevel.DEBUG)) {
      logger.log(SentryLevel.DEBUG, NAV_FOREGROUND_TRACE_MESSAGE, line())
    }
  }
}

/**
 * A short name for the receiver's class, for debug output: its simple name, or its full name if
 * it's anonymous.
 */
internal val Any.debugName: String
  get() = javaClass.simpleName.ifEmpty { javaClass.name }
