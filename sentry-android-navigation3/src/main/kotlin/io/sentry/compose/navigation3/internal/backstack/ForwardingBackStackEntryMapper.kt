package io.sentry.compose.navigation3.internal.backstack

import androidx.compose.runtime.snapshots.Snapshot
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.internal.contract.UnknownEntryReason

/**
 * A Compose-compatible wrapper around [BackStackEntryMapper] that generates [SentryBackStackEntry]s
 * by forwarding the request to the host app mapper in effect at the time [map] is called.
 *
 * Dynamically determining the current mapper lets us separate two concerns:
 *
 * 1. the lifetime of a consumer that tracks navigation state over time (e.g., [BackStackObserver]);
 *    and
 * 2. the lifetime of the mapper used to generate `SentryBackStackEntry`s.
 *
 * Without that separation, a long-lived consumer would have to choose between holding stale mapping
 * logic or recreating its own state whenever the mapper changed.
 *
 * **UnknownEntryReason forwarding**
 *
 * This mapper also forwards [UnknownEntryReason]s explaining why the [currentMapper] returns `null`
 * for any of its entries. See [MappingResult.Absent].
 */
internal class ForwardingBackStackEntryMapper<T : Any>(
  private val builtInUnknownEntryReason: (backStackEntry: Any) -> UnknownEntryReason? =
    BuiltInBackStackEntryMappers::unknownEntryReason,
  private val currentMapper: () -> BackStackEntryMapper<T>,
) {

  /**
   * Maps [backStackEntry] using [currentMapper]. Returns [MappingResult.Present] if that mapper
   * returns a [SentryBackStackEntry], or [MappingResult.Absent] if it returns `null`.
   *
   * Re-throws any exception thrown by `currentMapper`.
   */
  fun map(backStackEntry: T): MappingResult {
    val entry = Snapshot.withoutReadObservation { currentMapper().map(backStackEntry) }
    if (entry != null) {
      return MappingResult.Present(entry)
    }

    return MappingResult.Absent(
      // A null value returned by the host app may originate from a built-in mapper the host app
      // delegates to. If so, builtInUnknownEntryReason() will provide us with an
      // UnknownEntryReason; otherwise, we report UNMAPPED because we know the null return value
      // came directly from the host app's custom mapper.
      reason = builtInUnknownEntryReason(backStackEntry) ?: UnknownEntryReason.UNMAPPED,
    )
  }
}

internal sealed interface MappingResult {

  /** A [BackStackEntryMapper] returned [entry]. */
  class Present(val entry: SentryBackStackEntry) : MappingResult

  /**
   * A [BackStackEntryMapper] returned `null` for a given entry. The provided [reason] explains why
   * a mapping wasn't available.
   *
   * **Note:** Built-in mappers' `UnknownEntryReason`s are recorded by entry type. If a custom
   * mapper returns `null` for an entry without calling a built-in mapper, but a built-in mapper was
   * previously unable to map the same type, [reason] will reflect the built-in mapper's explanation
   * for that type.
   */
  class Absent(val reason: UnknownEntryReason) : MappingResult
}
