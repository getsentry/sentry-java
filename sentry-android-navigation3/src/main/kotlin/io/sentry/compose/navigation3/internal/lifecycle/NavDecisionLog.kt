package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.ScopesAdapter
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import io.sentry.util.ExceptionUtils

/**
 * Logs the decisions of our nav effect selection and publishing policies.
 *
 * In particular, we log:
 *
 * - which nav effect records, if several belong to the same Activity or Fragment;
 * - each event that [NavEffectSelector] handles;
 * - the nav effect the selector chooses; and
 * - the changes [NavStatePublisher] makes to the globally shared `IScope` as the selected nav
 *   effect is updated.
 *
 * No-ops unless [the SDK's debug option][SentryOptions.isDebug] is enabled.
 *
 * **Used for debugging and golden tests**
 *
 * The logs produced can be used by developers for debugging purposes. Internally, we also use them
 * for a set of "golden transcript" regression tests, which track logged `line`s. See this package's
 * `TESTING.md` file for more details.
 *
 * To keep those tests working properly, and to prevent the debug logs from becoming garbled over
 * time, `line` generation must follow the rules below.
 *
 * **Requirements**
 *
 * - The string the `line` lambda returns must be a single line, without line breaks. To log several
 *   lines, call [log] once for each.
 *
 * - A change to an existing `line` must be treated as a change in behavior. Follow the process in
 *   "Changing the decision log's lines" in this package's `TESTING.md`.
 *
 * - Build each line inside the `line` lambda passed to [log], so that no line is built while the
 *   SDK's debug option is disabled.
 *
 * - Implementations of [log] must not throw. The selector and the publisher log lines while they
 *   handle an event, and an exception would stop the publisher from publishing nav state.
 *
 * **Permitted writers**
 *
 * Only [NavEffectSelector], [NavStatePublisher], and `BackStackInputRouter` may write `line`s.
 * [NavEffectSelector] may only write "event lines", [NavStatePublisher] may only write "change
 * lines", and `BackStackInputRouter` may only write "input lines". The KDoc of each class defines
 * its kind of line and states the rules for it.
 *
 * **Prohibited content**
 *
 * The decision log must not contain:
 *
 * - Warnings, errors, and reports of misuse. Log these through [SentryOptions.getLogger] at the
 *   appropriate level.
 *
 * - Nav data (screen names, routes, route arguments, and nav contexts). These can contain user
 *   data, and the log is written to logcat, which is often attached to bug reports. Identify nav
 *   effects, their owners, and Activities only by class name and number, e.g., `HomeActivity#1
 *   effect`. Input lines identify owners by class name alone, because the owners aren't numbered
 *   until they're registered with the [NavStatePipeline].
 *
 * - The outcome of a call on a nav effect's nav state, e.g., whether a nav transaction was started
 *   or dropped.
 *
 * - Values that can vary between runs of the same scenario, such as timestamps, durations, hash
 *   codes, thread names, and object identities. A scenario must produce identical lines on the JVM
 *   and on a device.
 */
internal fun interface NavDecisionLog {

  fun log(line: () -> String)
}

/** Message template of the lines logged by the [NavDecisionLog]. */
internal const val NAV_DECISION_MESSAGE: String = "Nav3 effect: %s"

/** The prefix of every change line, marking it as a change line rather than an event line. */
internal const val CHANGE_LINE_PREFIX: String = "  "

/**
 * The prefix of the name of every stand-in for an unknown Activity. The
 * [name of the nav effect's owner][TrackedNavEffect.ownerName] must follow it, e.g., `the unknown
 * Activity of ListFragment#1`.
 */
internal const val UNKNOWN_ACTIVITY_PREFIX: String = "the unknown Activity of "

/**
 * Logs each line at DEBUG level with the logger of the SDK's options, and ignores what that logger
 * throws.
 */
internal class DefaultNavDecisionLog(
  /**
   * Returns the SDK's current options.
   *
   * Called for each line to ensure the most recent options are used (e.g., after re-invoking
   * `Sentry.init`).
   */
  private val options: () -> SentryOptions = { ScopesAdapter.getInstance().options },
) : NavDecisionLog {

  @Suppress("TooGenericExceptionCaught")
  override fun log(line: () -> String) {
    try {
      val logger = options().logger
      if (logger.isEnabled(SentryLevel.DEBUG)) {
        logger.log(SentryLevel.DEBUG, NAV_DECISION_MESSAGE, line())
      }
    } catch (t: Throwable) {
      // The logger may be the host app's, and a failure in it mustn't stop nav state from being
      // published.
      ExceptionUtils.rethrowIfFatal(t)
    }
  }
}

/**
 * A short name for the receiver's class, for debug output: its simple name, or its full name if
 * it's anonymous.
 */
internal val Any.debugName: String
  get() = javaClass.debugName

/**
 * A short name for the class, for debug output: its simple name, or its full name if it's
 * anonymous.
 */
internal val Class<*>.debugName: String
  get() = simpleName.ifEmpty { name }
