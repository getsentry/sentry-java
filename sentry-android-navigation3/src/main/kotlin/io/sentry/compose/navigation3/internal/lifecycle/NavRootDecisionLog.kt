package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.ScopesAdapter
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import io.sentry.util.ExceptionUtils

/**
 * Logs the decisions of our nav root selection and publishing policies, viz., each event that
 * [NavRootSelector] handles, the nav root it selects, and the changes [NavRootPublisher] makes to
 * the globally shared `IScope` as the selected nav root is updated.
 *
 * No-ops unless [the SDK's debug option][SentryOptions.isDebug] is enabled.
 *
 * **Used for debugging and golden tests**
 *
 * The logs produced can be used by developers for debugging purposes. Internally, we also use them
 * for a set of "golden transcript" regression tests, which track logged `line`s.
 *
 * Each golden test runs a scenario, such as an Activity opening over another, and compares the
 * `line`s recorded during the test with an expected transcript stored in
 * `src/test/resources/nav-state-publishing-golden-transcripts`. A device check compares the lines a
 * device logs during the same flow with the same transcripts. See this package's `TESTING.md` file
 * for more details.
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
 * - Ensure no work is done if the SDK's debug option is disabled, e.g., build each log message
 *   inside the `line` lambda passed to [log] rather than outside it.
 *
 * - Implementations of [log] must not throw. The selector and the publisher log lines while they
 *   handle an event, and an exception would stop the publisher from publishing nav state.
 *
 * **Permitted writers**
 *
 * Only [NavRootSelector] and [NavRootPublisher] may write `line`s. Other classes, including
 * [NavEventSource], which gives them the decision log, must not write lines of their own.
 *
 * **Permitted lines**
 *
 * The decision log may only contain two kinds of `line`:
 *
 * 1. *Event lines*: [NavRootSelector] must write one for every [NavEvent] it handles, including
 *    events that don't change the selection. Otherwise, different sequences of events could produce
 *    the same transcript, and a golden test couldn't show that the policy handled an event
 *    differently until a nav root was published differently because of it. The format must be
 *    `<event>; selected: <nav root, or no nav root> in <Activity, or no Activity>`.
 *
 * 2. *Change lines*: [NavRootPublisher] must write one line, beginning with [CHANGE_LINE_PREFIX],
 *    for each `unpublish`, `publish`, or `retry` call it makes on a nav root's nav state, below the
 *    event line that caused it, in call order. It must write the line before making the call, so
 *    that the line is recorded even if the call throws. The line must describe the request, not its
 *    outcome.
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
 *   roots and Activities only by class name and registration number, e.g., `HomeActivity#1`.
 *
 * - The outcome of a call on a nav root's nav state, e.g., whether a nav transaction was started or
 *   dropped.
 *
 * - Values that can vary between runs of the same scenario, such as timestamps, durations, hash
 *   codes, thread names, and object identities. A scenario must produce identical lines on the JVM
 *   and on a device.
 */
internal fun interface NavRootDecisionLog {

  fun log(line: () -> String)
}

/** Message template of the lines logged by the [NavRootDecisionLog]. */
internal const val NAV_ROOT_DECISION_MESSAGE: String = "Nav3 root: %s"

/** The prefix of every change line, marking it as a change line rather than an event line. */
internal const val CHANGE_LINE_PREFIX: String = "  "

/**
 * Logs each line at DEBUG level with the logger of the SDK's options, and ignores what that logger
 * throws.
 */
internal class DefaultNavRootDecisionLog(
  /**
   * Returns the SDK's current options.
   *
   * Called for each line to ensure the most recent options are used (e.g., after re-invoking
   * `Sentry.init`).
   */
  private val options: () -> SentryOptions = { ScopesAdapter.getInstance().options },
) : NavRootDecisionLog {

  @Suppress("TooGenericExceptionCaught")
  override fun log(line: () -> String) {
    try {
      val logger = options().logger
      if (logger.isEnabled(SentryLevel.DEBUG)) {
        logger.log(SentryLevel.DEBUG, NAV_ROOT_DECISION_MESSAGE, line())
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
