package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.SentryLevel
import io.sentry.SentryOptions

/**
 * The debug log of the nav root selection policy's decisions: what [NavRootSelector] made of each
 * event, and what [NavRootPublisher] changed in the scope because of it.
 *
 * Its lines are a contract. The golden tests compare them line by line with the transcripts in
 * `src/test/resources/nav-root-publisher-goldens`, and the device check compares a device's lines
 * with the same transcripts (see the package's `TESTING.md`). So it only takes lines that follow
 * this policy.
 *
 * **What to note: the policy's decisions, and nothing else**
 *
 * 1. **An event line for each [NavEvent] the selector handles,** including one that changes
 *    nothing, so the log shows what the policy made of every event. Only [NavRootSelector] notes
 *    these, as `<event>; selected: <nav root, or no nav root> in <Activity, or no Activity>`.
 * 2. **An indented change line for each change the publisher makes to the scope** (`unpublish`,
 *    `publish`, or `retry`), under the event line that caused it, in the order it makes them. Only
 *    [NavRootPublisher] notes these. It notes each one just before the call, so the line is there
 *    even if the call throws, and notes what it asked for, not what came of it.
 *
 * **What not to note**
 * - **Warnings, errors, and misuse.** Log those through [SentryOptions.getLogger] at their level.
 * - **Nav data,** i.e., screen names, routes, route arguments, and nav contexts. They can hold user
 *   data, and this log ends up in logcat, which ends up in bug reports. Name nav roots and
 *   Activities only by class name and number, e.g., `HomeActivity#1`.
 * - **What the nav state does with a call,** e.g., whether a nav transaction started or was
 *   dropped.
 * - **Anything that can differ between two runs of the same scenario,** e.g., timestamps,
 *   durations, hash codes, thread names, or object identities. A scenario must note the same lines
 *   on the JVM and on a device.
 *
 * **How to note**
 * - **Build the line in [note]'s `line`,** so that nothing is built while the line isn't kept.
 *   Implementations must call it only to keep its result.
 * - **Note one line per call,** never several in one string.
 * - **Treat a change to the lines as a change in behavior.** Regenerate the transcripts with
 *   `-Pnav3.updateGoldens`, review their diff, and check that a new line appears on a device too.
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
