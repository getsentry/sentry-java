package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.IScopes

/** Decides which of several nav roots has its nav state in the scope they share. */
internal interface INavCoordinator {

  /**
   * Registers a [nav root][rootInfo] until it's disposed or its lifecycle is destroyed.
   *
   * Returns `null` if the lifecycle is already destroyed.
   */
  fun register(
    scopes: IScopes,
    rootInfo: NavRootInfo,
    publisher: INavStatePublisher,
  ): NavLeaseRegistration?
}
