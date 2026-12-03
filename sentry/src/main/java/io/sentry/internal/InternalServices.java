package io.sentry.internal;

import io.sentry.ILogger;
import io.sentry.ISentryExecutorService;
import io.sentry.ISerializer;
import io.sentry.JsonSerializer;
import io.sentry.SentryExecutorService;
import io.sentry.SentryLevel;
import io.sentry.SentryOptions;
import io.sentry.cache.EnvelopeCache;
import io.sentry.cache.IEnvelopeCache;
import io.sentry.transport.NoOpEnvelopeCache;
import io.sentry.util.LazyEvaluator;
import java.util.concurrent.RejectedExecutionException;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.TestOnly;

/**
 * The SDK's internal services, built once per {@code Sentry.init}. Customers configure {@link
 * SentryOptions}; the SDK owns this.
 *
 * <p>Components take the internal services they use as constructor parameters instead of this whole
 * object. Only the places that wire components together read from it.
 */
@ApiStatus.Internal
public final class InternalServices {

  private static volatile @Nullable InternalServices current;

  private final @Nullable ISerializer serializer;
  private final @Nullable ISentryExecutorService executorService;
  private final @Nullable IEnvelopeCache envelopeDiskCache;

  private InternalServices(final @NotNull Builder builder) {
    this.serializer = builder.serializer;
    this.executorService = builder.executorService;
    this.envelopeDiskCache = builder.envelopeDiskCache;
  }

  public static @NotNull Builder builder() {
    return new Builder();
  }

  /**
   * The internal services of the current {@code Sentry.init}, for hybrid SDKs that call in from
   * outside and have no other way to reach them. SDK code gets its internal services passed in
   * instead.
   */
  public static @Nullable InternalServices getCurrent() {
    return current;
  }

  public static void setCurrent(final @Nullable InternalServices services) {
    current = services;
  }

  public @NotNull ISerializer getSerializer() {
    return require(serializer, "serializer");
  }

  public @NotNull ISentryExecutorService getExecutorService() {
    return require(executorService, "executorService");
  }

  public @NotNull IEnvelopeCache getEnvelopeDiskCache() {
    return require(envelopeDiskCache, "envelopeDiskCache");
  }

  /**
   * Shuts down the internal services that hold resources. On restart the executor finishes its queued work first,
   * because the previous init may still have tasks on it.
   */
  @SuppressWarnings("FutureReturnValueIgnored")
  public void close(
      final boolean isRestarting, final long shutdownTimeoutMillis, final @NotNull ILogger logger) {
    if (executorService == null) {
      return;
    }
    if (isRestarting) {
      try {
        executorService.submit(() -> executorService.close(shutdownTimeoutMillis));
      } catch (RejectedExecutionException e) {
        logger.log(
            SentryLevel.WARNING,
            "Failed to submit executor service shutdown task during restart. Shutting down synchronously.",
            e);
        executorService.close(shutdownTimeoutMillis);
      }
    } else {
      executorService.close(shutdownTimeoutMillis);
    }
  }

  private static <T> @NotNull T require(final @Nullable T value, final @NotNull String name) {
    if (value == null) {
      // Only buildForTest() leaves internal services unset.
      throw new IllegalStateException(name + " was not set on this test's InternalServices");
    }
    return value;
  }

  public static final class Builder {
    private @Nullable ISerializer serializer;
    private @Nullable ISentryExecutorService executorService;
    private @Nullable IEnvelopeCache envelopeDiskCache;

    private Builder() {}

    public @NotNull Builder serializer(final @NotNull ISerializer serializer) {
      this.serializer = serializer;
      return this;
    }

    /** Defers creating the serializer, which is expensive, until something first uses it. */
    public @NotNull Builder lazySerializer(
        final @NotNull LazyEvaluator.Evaluator<ISerializer> serializer) {
      this.serializer = new LazySerializer(serializer);
      return this;
    }

    /**
     * For the platform's init only. On Android, an executor set here from a hybrid SDK's callback
     * would replace one the SDK has already started using, and that one would never be closed.
     * Until 9.0, hybrid SDKs set their executor through {@code SentryOptions.setExecutorService}.
     */
    public @NotNull Builder executorService(final @NotNull ISentryExecutorService executorService) {
      this.executorService = executorService;
      return this;
    }

    public @NotNull Builder envelopeDiskCache(final @NotNull IEnvelopeCache envelopeDiskCache) {
      this.envelopeDiskCache = envelopeDiskCache;
      return this;
    }

    public boolean hasExecutorService() {
      return executorService != null;
    }

    /** Creates the default for every internal service that wasn't set. */
    public @NotNull InternalServices build(final @NotNull SentryOptions options) {
      if (serializer == null) {
        lazySerializer(() -> new JsonSerializer(options));
      }
      if (executorService == null) {
        executorService = new SentryExecutorService(options);
      }
      if (envelopeDiskCache == null) {
        envelopeDiskCache =
            options.getCacheDirPath() != null
                ? EnvelopeCache.create(options)
                : NoOpEnvelopeCache.getInstance();
      }
      return new InternalServices(this);
    }

    /**
     * Leaves unset internal services unset, so a test that reads one it didn't set fails instead of
     * silently getting a default.
     */
    @TestOnly
    public @NotNull InternalServices buildForTest() {
      return new InternalServices(this);
    }
  }
}
