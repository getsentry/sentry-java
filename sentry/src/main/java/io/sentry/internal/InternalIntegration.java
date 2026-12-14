package io.sentry.internal;

import io.sentry.IScopes;
import io.sentry.Integration;
import io.sentry.SentryOptions;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

/**
 * An SDK integration that needs the SDK's internal services. Customers create integrations before
 * {@code Sentry.init}, so they can't be constructor-injected; {@code Sentry.init} hands them over
 * here instead.
 */
@ApiStatus.Internal
public interface InternalIntegration extends Integration {

  void register(
      @NotNull IScopes scopes, @NotNull SentryOptions options, @NotNull InternalServices services);
}
