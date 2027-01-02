package io.sentry.compose.navigation3.internal.common

import io.sentry.compose.navigation3.internal.contract.UnknownEntryReason

/**
 * An entity that knows why a `BackStackEntryMapper` wasn't able to map an arbitrarily typed host
 * app back stack entry to a corresponding `SentryBackStackEntry`.
 *
 * **Why it's needed?**
 *
 * This interface lets us:
 *
 * 1. hide the notion of [UnknownEntryReason]s from our public `BackStackEntryMapper.map()` API, and
 *    at the same time
 *
 * 2. allow host app implementations of `BackStackEntryMapper.map()` to delegate to our built-in
 *    `BackStackEntryMapper`s.
 *
 * In particular, we don't want to lose the `UnknownEntryReason`s our built-in mappers produce under
 * (2), so rather than passing an `UnknownEntryReason` through the custom mapper explicitly (and
 * violating (1)), this interface lets us ask for the reason after the fact.
 *
 * **Why it works?**
 *
 * An after-the-fact approach is feasible because our built-in mappers' `UnknownEntryReason`s depend
 * only on each entry's type (e.g., the type isn't `@Serializable`), not on details specific to the
 * entry instances it was asked to map. As a result, the reason a built-in mapper gives for an entry
 * afterward will always match what it would have given during the `map()` call that returned
 * `null`.
 */
internal interface UnknownEntryReasonSource {

  /**
   * Returns an [UnknownEntryReason] explaining why a `BackStackEntryMapper` couldn't map entries of
   * [backStackEntry]'s type, or `null` if no reason is available (e.g., the mapper was able to
   * successfully map entries of the provided type or hasn't yet been asked to map entries of that
   * type).
   *
   * Note: This method only reads the result of earlier `map()` calls; it doesn't try to map the
   * [backStackEntry] itself.
   */
  fun unknownEntryReason(backStackEntry: Any): UnknownEntryReason?
}
