package io.sentry.compose.navigation3.internal.backstack

import io.sentry.compose.navigation3.SentryNavOptions

/**
 * The entries of a back stack at a given moment, and the mapper and options to record them with.
 */
internal class BackStackSnapshot<T : Any>(
  /** The entries, with the top of the back stack last. The list must not change afterwards. */
  val entries: List<T>,
  val entryMapper: ForwardingBackStackEntryMapper<T>,
  val options: SentryNavOptions,
)
