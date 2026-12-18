package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.SentryLevel
import io.sentry.SentryOptions

/**
 * Logs the decisions of the nav root selection policy, viz., each event that [NavRootSelector]
 * handles, with the nav root selected after it, and each change that [NavRootPublisher] makes to
 * the scope as a result.
 *
 * The logs produced can be used both for debugging purposes and for regression tests.
 *
 * The recorded `line`s are also the expected output of this package's regression tests (aka,
 * "golden tests"). Each golden test runs a scenario, such as an Activity opening over another, and
 * compares the lines recorded during the test with a transcript stored in
 * `src/test/resources/nav-root-publisher-goldens`. A device check, described in the package's
 * `TESTING.md`, compares the lines a device logs during the same flow with the same transcripts.
 * Every `line` must therefore follow the rules below.
 *
 * **Permitted writers**
 *
 * Only [NavRootSelector] and [NavRootPublisher] may write `line`s. Other classes, including
 * [NavRootEvents], which passes their lines to the decision log, must not write lines of their own.
 *
 * **Permitted lines**
 *
 * The log may only contain two kinds of `line`:
 *
 * 1. Event lines. [NavRootSelector] must write one for every [NavEvent] it handles, including
 *    events that don't change the selection, in the format `<event>; selected: <nav root, or no nav
 *    root> in <Activity, or no Activity>`.
 *
 * 2. Change lines. [NavRootPublisher] must write one indented line for each `unpublish`, `publish`,
 *    or `retry` call it makes on a nav root's nav state, below the event line that caused it, in
 *    call order. It must write the line before making the call, so that the line is recorded even
 *    if the call throws. The line must describe the request, not its outcome.
 *
 * **Prohibited content**
 *
 * The log must not contain:
 * - Warnings, errors, and reports of misuse. Log these through [SentryOptions.getLogger] at the
 *   appropriate level.
 * - Nav data: screen names, routes, route arguments, and nav contexts. These can contain user data,
 *   and the log is written to logcat, which is often attached to bug reports. Identify nav roots
 *   and Activities only by class name and registration number, e.g., `HomeActivity#1`.
 * - The outcome of a call on a nav root's nav state, e.g., whether a nav transaction was started or
 *   dropped.
 * - Values that can vary between runs of the same scenario, such as timestamps, durations, hash
 *   codes, thread names, and object identities. A scenario must produce identical lines on the JVM
 *   and on a device.
 *
 * **Requirements**
 * - Callers must build each line inside the `line` lambda passed to [note]. Implementations must
 *   invoke `line` only if they keep its result, so that no line is built while it would be
 *   discarded.
 * - Each call must record exactly one line.
 * - A change to the recorded lines must be treated as a change in behavior. Regenerate the
 *   transcripts with `-Pnav3.updateGoldens`, review the diff, and confirm that any new line also
 *   appears on a device.
 */
internal fun interface NavRootDecisionLog {

  fun note(options: SentryOptions, line: () -> String)
}

/** Message template of the lines [LoggerNavRootDecisionLog] logs. */
internal const val NAV_ROOT_DECISION_MESSAGE: String = "Nav3 root: %s"

/**
 * Logs each line through [SentryOptions.getLogger] at [SentryLevel.DEBUG], formatted with
 * [NAV_ROOT_DECISION_MESSAGE], so the policy's decisions are in logcat whenever the SDK's `debug`
 * option is on.
 */
internal object LoggerNavRootDecisionLog : NavRootDecisionLog {

  override fun note(options: SentryOptions, line: () -> String) {
    val logger = options.logger
    if (logger.isEnabled(SentryLevel.DEBUG)) {
      logger.log(SentryLevel.DEBUG, NAV_ROOT_DECISION_MESSAGE, line())
    }
  }
}

/**
 * A short name for the receiver's class, for debug output: its simple name, or its full name if
 * it's anonymous.
 */
internal val Any.debugName: String
  get() = javaClass.simpleName.ifEmpty { javaClass.name }
