package io.sentry.compose.navigation3.internal.lifecycle

/**
 * How a `SentryNavEffect` came to observe its back stack, which ranks it among the other
 * contributors of its nav root (see [NavLeaseCoordinator]).
 */
internal enum class ContributorKind {
  /** Called by the host app. Outranks [AUTO]. */
  MANUAL,

  /** Added by the Sentry Android Gradle Plugin's Navigation 3 auto-instrumentation. */
  AUTO,
}
