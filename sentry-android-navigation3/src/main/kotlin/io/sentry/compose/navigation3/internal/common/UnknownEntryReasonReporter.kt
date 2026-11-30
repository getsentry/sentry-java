package io.sentry.compose.navigation3.internal.common

import io.sentry.compose.navigation3.internal.contract.UnknownEntryReason

/**
 * A side channel for built-in `BackStackEntryMapper`s to report [UnknownEntryReason]s for
 * "/unknown" entries.
 *
 * Needed because mappers report failures only by returning `null`, and the
 * `BackStackEntryMapper.map()`'s return type is a public API.
 *
 * **Custom `BackStackEntryMapper`s inherit reasons from any built-in mappers they delegate to**
 *
 * Built-in mappers [report] reasons before returning `null`. The converter [collect]s the last
 * reason reported while the app's mapper runs, and records the reason only if the app's mapper
 * returns `null`. As a result, a custom mapper that returns `null` after any built-in mapper
 * returned `null` will record the built-in mapper's reason.
 *
 * Reasons are maintained per thread, so the converter collects only reasons reported on its own
 * thread, where it runs the host app's mapper. If a custom mapper calls a built-in mapper on
 * another thread, the reason will be lost and the entry will record `unmapped`.
 */
internal object UnknownEntryReasonReporter {

  private val reports = ThreadLocal<UnknownEntryReason?>()

  /** Reports why the built-in mapper that's about to return `null` can't name its entry. */
  fun report(reason: UnknownEntryReason) {
    reports.set(reason)
  }

  /**
   * Runs [map] and returns its result with the last reason reported while it ran, or `null` if none
   * was. Clears the report before and after, even if [map] throws, so a reason can't carry over to
   * another entry.
   */
  fun <R> collect(map: () -> R): Collected<R> {
    reports.remove()
    try {
      val result = map()
      return Collected(result, reports.get())
    } finally {
      reports.remove()
    }
  }

  /** What [collect] returns: the mapper's [result] and the [reason] reported while it ran. */
  data class Collected<out R>(val result: R, val reason: UnknownEntryReason?)
}
