package io.sentry;

import io.sentry.cache.IEnvelopeCache;
import io.sentry.transport.AsyncHttpTransport;
import io.sentry.transport.ITransport;
import io.sentry.transport.RateLimiter;
import io.sentry.util.Objects;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/** Creates {@link AsyncHttpTransport}. */
@ApiStatus.Internal
public final class AsyncHttpTransportFactory implements ITransportFactory {

  private final @Nullable IEnvelopeCache envelopeCache;

  /**
   * @deprecated reads the envelope cache from the deprecated {@link
   *     SentryOptions#getEnvelopeDiskCache()}; it will be removed in 9.0.
   */
  @Deprecated
  public AsyncHttpTransportFactory() {
    this.envelopeCache = null;
  }

  AsyncHttpTransportFactory(final @NotNull IEnvelopeCache envelopeCache) {
    this.envelopeCache = envelopeCache;
  }

  @Override
  @SuppressWarnings("deprecation")
  public @NotNull ITransport create(
      final @NotNull SentryOptions options, final @NotNull RequestDetails requestDetails) {
    Objects.requireNonNull(options, "options is required");
    Objects.requireNonNull(requestDetails, "requestDetails is required");

    return new AsyncHttpTransport(
        options,
        envelopeCache != null ? envelopeCache : options.getEnvelopeDiskCache(),
        RateLimiter.create(options.getMonotonicTicker(), options),
        options.getTransportGate(),
        requestDetails);
  }
}
