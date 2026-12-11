package io.sentry.internal;

import io.sentry.HybridSdkApi;
import io.sentry.IAppStartExtender;
import io.sentry.IDistributionApi;
import io.sentry.ILogger;
import io.sentry.ISentryExecutorService;
import io.sentry.ISerializer;
import io.sentry.JsonSerializer;
import io.sentry.NoOpAppStartExtender;
import io.sentry.NoOpDistributionApi;
import io.sentry.SentryExecutorService;
import io.sentry.SentryFeedbackOptions;
import io.sentry.SentryLevel;
import io.sentry.SentryOptions;
import io.sentry.cache.EnvelopeCache;
import io.sentry.cache.IEnvelopeCache;
import io.sentry.time.EpochClock;
import io.sentry.time.JavaMonotonicTicker;
import io.sentry.time.MonotonicTicker;
import io.sentry.time.SystemEpochClock;
import io.sentry.transport.NoOpEnvelopeCache;
import io.sentry.util.LazyEvaluator;
import io.sentry.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.TestOnly;

/**
 * The SDK's internal services, built once per {@code Sentry.init}.
 *
 * <p>{@link SentryOptions} used to hold these alongside the customer's configuration. Moving them
 * here lets 9.0 remove them from the public options, so customers only see what they configure.
 * More internal services move here over time.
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
  private final @NotNull EpochClock epochClock;
  private final @NotNull MonotonicTicker monotonicTicker;
  private final @Nullable IAppStartExtender appStartExtender;
  private final @Nullable IDistributionApi distributionController;
  private final @Nullable SentryFeedbackOptions.IFormHandler feedbackFormHandler;

  private InternalServices(final @NotNull Builder builder) {
    this.serializer = builder.serializer;
    this.executorService = builder.executorService;
    this.envelopeDiskCache = builder.envelopeDiskCache;
    this.epochClock = Objects.requireNonNull(builder.epochClock, "epochClock is required");
    this.monotonicTicker =
        Objects.requireNonNull(builder.monotonicTicker, "monotonicTicker is required");
    this.appStartExtender = builder.appStartExtender;
    this.distributionController = builder.distributionController;
    this.feedbackFormHandler = builder.feedbackFormHandler;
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

  /** The wall clock, for stamping an instant that will be serialized. */
  public @NotNull EpochClock getEpochClock() {
    return epochClock;
  }

  /** The ticker for measuring elapsed time, such as debounce windows and ANR thresholds. */
  public @NotNull MonotonicTicker getMonotonicTicker() {
    return monotonicTicker;
  }

  public @NotNull IAppStartExtender getAppStartExtender() {
    return require(appStartExtender, "appStartExtender");
  }

  public @NotNull IDistributionApi getDistributionController() {
    return require(distributionController, "distributionController");
  }

  public @NotNull SentryFeedbackOptions.IFormHandler getFeedbackFormHandler() {
    return require(feedbackFormHandler, "feedbackFormHandler");
  }

  // Unlike getExecutorService(), works for the services buildForTest() leaves without an executor.
  // The same instance matters, not an equal one.
  @SuppressWarnings("ReferenceEquality")
  boolean holdsExecutorService(final @NotNull ISentryExecutorService executorService) {
    return this.executorService == executorService;
  }

  /**
   * Shuts down the internal services that hold resources. On restart the executor finishes its
   * queued work first, because the previous init may still have tasks on it.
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

  /**
   * The internal services a hybrid SDK may set while it configures the options.
   *
   * <p>The executor isn't one of them. On Android the SDK already uses it before the hybrid SDK's
   * callback runs, so an executor set there would replace one that is never closed. Until 9.0,
   * hybrid SDKs set their executor through {@code SentryOptions.setExecutorService}.
   */
  @HybridSdkApi
  public interface HybridSdkServices {
    @NotNull
    HybridSdkServices envelopeDiskCache(@NotNull IEnvelopeCache envelopeDiskCache);
  }

  public static final class Builder implements HybridSdkServices {
    private @Nullable ISerializer serializer;
    private @Nullable ISentryExecutorService executorService;
    private @Nullable IEnvelopeCache envelopeDiskCache;
    private @Nullable EpochClock epochClock;
    private @Nullable MonotonicTicker monotonicTicker;
    private @Nullable IAppStartExtender appStartExtender;
    private @Nullable IDistributionApi distributionController;
    private @Nullable SentryFeedbackOptions.IFormHandler feedbackFormHandler;

    private Builder() {}

    /**
     * Defers creating the serializer, which is expensive, until something first uses it.
     *
     * <p>Package-private because the serializer stays on {@link SentryOptions} until 9.0: {@link
     * LegacyOptionsBridge} always shares the options' one, so a serializer set from outside would
     * be dropped.
     */
    @NotNull
    Builder lazySerializer(final @NotNull LazyEvaluator.Evaluator<ISerializer> serializer) {
      this.serializer = new LazySerializer(serializer);
      return this;
    }

    public @NotNull Builder executorService(final @NotNull ISentryExecutorService executorService) {
      this.executorService = executorService;
      return this;
    }

    @Override
    public @NotNull Builder envelopeDiskCache(final @NotNull IEnvelopeCache envelopeDiskCache) {
      this.envelopeDiskCache = envelopeDiskCache;
      return this;
    }

    public @NotNull Builder epochClock(final @NotNull EpochClock epochClock) {
      this.epochClock = epochClock;
      return this;
    }

    public @NotNull Builder monotonicTicker(final @NotNull MonotonicTicker monotonicTicker) {
      this.monotonicTicker = monotonicTicker;
      return this;
    }

    public @NotNull Builder appStartExtender(final @NotNull IAppStartExtender appStartExtender) {
      this.appStartExtender = appStartExtender;
      return this;
    }

    public @NotNull Builder distributionController(
        final @NotNull IDistributionApi distributionController) {
      this.distributionController = distributionController;
      return this;
    }

    public @NotNull Builder feedbackFormHandler(
        final @NotNull SentryFeedbackOptions.IFormHandler feedbackFormHandler) {
      this.feedbackFormHandler = feedbackFormHandler;
      return this;
    }

    public boolean hasEnvelopeDiskCache() {
      return envelopeDiskCache != null;
    }

    public boolean hasExecutorService() {
      return executorService != null;
    }

    public boolean hasEpochClock() {
      return epochClock != null;
    }

    public boolean hasMonotonicTicker() {
      return monotonicTicker != null;
    }

    public boolean hasAppStartExtender() {
      return appStartExtender != null;
    }

    public boolean hasFeedbackFormHandler() {
      return feedbackFormHandler != null;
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
      setDefaultClocks();
      if (appStartExtender == null) {
        appStartExtender = NoOpAppStartExtender.getInstance();
      }
      if (distributionController == null) {
        distributionController = NoOpDistributionApi.getInstance();
      }
      if (feedbackFormHandler == null) {
        feedbackFormHandler =
            (associatedEventId, configurator) ->
                options
                    .getLogger()
                    .log(SentryLevel.WARNING, "showForm() can only be called in Android.");
      }
      return new InternalServices(this);
    }

    /**
     * Leaves unset internal services other than the clocks unset, so a test that reads one it
     * didn't set fails instead of silently getting a default.
     */
    @TestOnly
    public @NotNull InternalServices buildForTest() {
      setDefaultClocks();
      return new InternalServices(this);
    }

    // Unlike the other services, the clocks default even in buildForTest(): they hold no resources,
    // and a test that doesn't control time is fine with the real clocks.
    private void setDefaultClocks() {
      if (epochClock == null) {
        epochClock = SystemEpochClock.getInstance();
      }
      if (monotonicTicker == null) {
        monotonicTicker = JavaMonotonicTicker.getInstance();
      }
    }
  }
}
