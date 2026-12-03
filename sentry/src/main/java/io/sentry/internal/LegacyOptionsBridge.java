package io.sentry.internal;

import io.sentry.ISentryExecutorService;
import io.sentry.NoOpSentryExecutorService;
import io.sentry.SentryExecutorService;
import io.sentry.SentryOptions;
import io.sentry.cache.IEnvelopeCache;
import io.sentry.transport.NoOpEnvelopeCache;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

/**
 * Keeps the internal-service accessors on {@link SentryOptions} working until 9.0 removes them.
 * Once the SDK reads its internal services from {@link SentryRuntime}, this is the only SDK code
 * that may call them; delete it together with them.
 */
@ApiStatus.Internal
public final class LegacyOptionsBridge {

  private LegacyOptionsBridge() {}

  /**
   * Builds the runtime, letting an internal service set through a {@link SentryOptions} setter win
   * over the platform's, as it did before the runtime existed. Then copies the result back so code
   * that still reads the getters sees the same instances.
   */
  public static @NotNull SentryRuntime buildRuntime(
      final @NotNull SentryRuntime.Builder builder, final @NotNull SentryOptions options) {
    // Shares the options' lazy serializer, so the expensive JsonSerializer is created only once.
    builder.lazySerializer(() -> options.getSerializer());

    if (!builder.hasExecutorService()) {
      builder.executorService(executorOrNew(options));
    }

    final @NotNull IEnvelopeCache envelopeDiskCache = options.getEnvelopeDiskCache();
    if (!(envelopeDiskCache instanceof NoOpEnvelopeCache)) {
      builder.envelopeDiskCache(envelopeDiskCache);
    }

    final @NotNull SentryRuntime runtime = builder.build(options);
    options.setExecutorService(runtime.getExecutorService());
    options.setEnvelopeDiskCache(runtime.getEnvelopeDiskCache());
    return runtime;
  }

  /**
   * The executor a platform's init should hand out: the one already on {@code options}, unless
   * there is none or a previous init that reused this options object closed it.
   */
  public static @NotNull ISentryExecutorService executorOrNew(
      final @NotNull SentryOptions options) {
    final @NotNull ISentryExecutorService executorService = options.getExecutorService();
    if (executorService instanceof NoOpSentryExecutorService || executorService.isClosed()) {
      return new SentryExecutorService(options);
    }
    return executorService;
  }

  /**
   * The executor for code that can't have it injected on 8.x, such as a public constructor that
   * only takes {@link SentryOptions}. Each caller needs a replacement in 9.0.
   */
  public static @NotNull ISentryExecutorService executorOf(final @NotNull SentryOptions options) {
    return options.getExecutorService();
  }

  /**
   * A runtime over the internal services already on {@code options}, for an {@link
   * InternalIntegration} registered without one. It creates nothing.
   */
  public static @NotNull SentryRuntime runtimeOf(final @NotNull SentryOptions options) {
    return SentryRuntime.builder()
        .lazySerializer(() -> options.getSerializer())
        .executorService(options.getExecutorService())
        .envelopeDiskCache(options.getEnvelopeDiskCache())
        .build(options);
  }
}
