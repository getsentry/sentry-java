package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.SentryLevel
import io.sentry.SentryOptions

/**
 * Logs the decisions of our nav root selection and publishing policies, viz., each event that
 * [NavRootSelector] handles, the nav root it selects, and the changes [NavRootPublisher] makes to
 * the globally shared `IScope` as the selected nav root is updated.
 *
 * No-ops unless [the SDK's debug option][SentryOptions.isDebug] is enabled.
 *
 * **Useful for debugging and "golden transcript" regression tests**
 *
 * The logs produced can be used by developers for debugging purposes. Internally, we also use them
 * for a set of "golden transcript" regression tests, which track logged `line`s.
 *
 * Each golden test runs a scenario, such as an Activity opening over another, and compares the
 * `line`s recorded during the test with a transcript stored in
 * `src/test/resources/nav-root-publisher-goldens`. A device check compares the lines a device logs
 * during the same flow with the same transcripts. See this package's `TESTING.md` file for more
 * details.
 *
 * To keep those tests working properly, and to prevent the debug logs from becoming garbled over
 * time, `line` generation must follow the rules below.
 *
 * **Permitted writers**
 *
 * Only [NavRootSelector] and [NavRootPublisher] may write `line`s. Other classes, including
 * [NavRootEvents], which passes their lines to the decision log, must not write lines of their own.
 *
 * **Permitted lines**
 *
 * The decision log may only contain two kinds of `line`:
 *
 * 1. *Event lines*: [NavRootSelector] must write one for every [NavEvent] it handles, including
 *    events that don't change the selection. The format must be `<event>; selected: <nav root, or no nav
 *    root> in <Activity, or no Activity>`.
 *
 * 2. *Change lines*: [NavRootPublisher] must write one indented line for each `unpublish`, `publish`,
 *    or `retry` call it makes on a nav root's nav state, below the event line that caused it, in
 *    call order. It must write the line before making the call, so that the line is recorded even
 *    if the call throws. The line must describe the request, not its outcome.
 *
 * **Prohibited content**
 *
 * The decision log must not contain:
 *
 * - Warnings, errors, and reports of misuse. Log these through [SentryOptions.getLogger] at the
 *   appropriate level.
 *
 * - Nav data (screen names, routes, route arguments, and nav contexts). These can contain user data,
 *   and the log is written to logcat, which is often attached to bug reports. Identify nav roots
 *   and Activities only by class name and registration number, e.g., `HomeActivity#1`.
 *
 * - The outcome of a call on a nav root's nav state, e.g., whether a nav transaction was started or
 *   dropped.
 *
 * - Values that can vary between runs of the same scenario, such as timestamps, durations, hash
 *   codes, thread names, and object identities. A scenario must produce identical lines on the JVM
 *   and on a device.
 *
 * **Requirements**
 *
 * - Callers must build each line inside the `line` lambda passed to [note]. Implementations must
 *   invoke `line` only if they keep its result, so that no line is built while it would be
 *   discarded.
 *
 * - Each call must record exactly one line.
 * 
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
