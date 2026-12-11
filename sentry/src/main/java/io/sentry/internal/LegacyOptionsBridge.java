package io.sentry.internal;

import io.sentry.IAppStartExtender;
import io.sentry.IDistributionApi;
import io.sentry.ISentryExecutorService;
import io.sentry.NoOpDistributionApi;
import io.sentry.NoOpSentryExecutorService;
import io.sentry.SentryExecutorService;
import io.sentry.SentryFeedbackOptions;
import io.sentry.SentryOptions;
import io.sentry.cache.IEnvelopeCache;
import io.sentry.transport.NoOpEnvelopeCache;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Keeps the internal-service accessors on {@link SentryOptions} working until 9.0 removes them.
 * Once the SDK reads its internal services from {@link InternalServices}, this is the only SDK code
 * that may call them; delete it together with them.
 */
@ApiStatus.Internal
@SuppressWarnings("deprecation")
public final class LegacyOptionsBridge {

  private LegacyOptionsBridge() {}

  /**
   * Builds the internal services, letting an internal service set through a {@link SentryOptions}
   * setter win over the platform's, as it did before InternalServices existed. Then copies the
   * result back so code that still reads the getters sees the same instances.
   */
  public static @NotNull InternalServices buildServices(
      final @NotNull InternalServices.Builder builder, final @NotNull SentryOptions options) {
    // Shares the options' lazy serializer, so the expensive JsonSerializer is created only once.
    builder.lazySerializer(() -> options.getSerializer());

    if (!builder.hasExecutorService()) {
      builder.executorService(executorOrNew(options));
    }

    final @NotNull IEnvelopeCache envelopeDiskCache = options.getEnvelopeDiskCache();
    if (!(envelopeDiskCache instanceof NoOpEnvelopeCache)) {
      builder.envelopeDiskCache(envelopeDiskCache);
    }

    // The clocks have no setters, but options subclasses, mostly in tests, override the getters.
    if (!builder.hasEpochClock()) {
      builder.epochClock(options.getEpochClock());
    }
    if (!builder.hasMonotonicTicker()) {
      builder.monotonicTicker(options.getMonotonicTicker());
    }

    // The platform's wins: it used to overwrite the options' after the customer configured them.
    if (!builder.hasAppStartExtender()) {
      builder.appStartExtender(options.getAppStartExtender());
    }

    // The platform's wins, even though the customer's configuration used to run after the platform
    // set it: the options' default can't be told apart from one the customer set.
    if (!builder.hasFeedbackFormHandler()) {
      builder.feedbackFormHandler(options.getFeedbackOptions().getFormHandler());
    }

    final @NotNull IDistributionApi distributionController = options.getDistributionController();
    if (!(distributionController instanceof NoOpDistributionApi)) {
      builder.distributionController(distributionController);
    }

    final @NotNull InternalServices services = builder.build(options);
    options.setExecutorService(services.getExecutorService());
    options.setEnvelopeDiskCache(services.getEnvelopeDiskCache());
    options.setAppStartExtender(services.getAppStartExtender());
    options.setDistributionController(services.getDistributionController());
    options.getFeedbackOptions().setFormHandler(services.getFeedbackFormHandler());
    return services;
  }

  /**
   * The executor a platform's init should hand out: the one already on {@code options}, unless
   * there is none or a previous init that reused this options object closed it or is closing it.
   *
   * <p>Call it before {@link InternalServices#setCurrent} for the new init: it recognizes the
   * previous init's executor through the current services.
   */
  public static @NotNull ISentryExecutorService executorOrNew(
      final @NotNull SentryOptions options) {
    final @NotNull ISentryExecutorService executorService = options.getExecutorService();
    // isPreviousInitExecutor before isClosed: while the queued shutdown waits for the executor to
    // terminate, isClosed blocks for up to the shutdown timeout.
    if (executorService instanceof NoOpSentryExecutorService
        || isPreviousInitExecutor(executorService)
        || executorService.isClosed()) {
      return new SentryExecutorService(options);
    }
    return executorService;
  }

  /**
   * A re-init closes the previous init's executor by queuing the shutdown behind its pending work,
   * so it may not report closed yet when the new init picks an executor.
   */
  private static boolean isPreviousInitExecutor(
      final @NotNull ISentryExecutorService executorService) {
    final @Nullable InternalServices previous = InternalServices.getCurrent();
    return previous != null && previous.holdsExecutorService(executorService);
  }

  /**
   * The executor for code that can't have it injected on 8.x, such as a public constructor that
   * only takes {@link SentryOptions}. Each caller needs a replacement in 9.0.
   */
  public static @NotNull ISentryExecutorService executorOf(final @NotNull SentryOptions options) {
    return options.getExecutorService();
  }

  /**
   * The app start extender for the static {@code Sentry} API, which can't have it injected on 8.x.
   * Each caller needs a replacement in 9.0.
   */
  public static @NotNull IAppStartExtender appStartExtenderOf(
      final @NotNull SentryOptions options) {
    return options.getAppStartExtender();
  }

  /**
   * The distribution API for the static {@code Sentry} API, which can't have it injected on 8.x.
   * Each caller needs a replacement in 9.0.
   */
  public static @NotNull IDistributionApi distributionControllerOf(
      final @NotNull SentryOptions options) {
    return options.getDistributionController();
  }

  /**
   * The feedback form handler for the feedback API, which can't have it injected on 8.x. Each
   * caller needs a replacement in 9.0.
   */
  public static @NotNull SentryFeedbackOptions.IFormHandler feedbackFormHandlerOf(
      final @NotNull SentryOptions options) {
    return options.getFeedbackOptions().getFormHandler();
  }

  /**
   * The internal services already on {@code options}, for an {@link InternalIntegration} registered
   * without them and for a {@code Scopes} built through its public constructor. It creates nothing.
   */
  public static @NotNull InternalServices servicesOf(final @NotNull SentryOptions options) {
    return InternalServices.builder()
        .lazySerializer(() -> options.getSerializer())
        .executorService(options.getExecutorService())
        .envelopeDiskCache(options.getEnvelopeDiskCache())
        .epochClock(options.getEpochClock())
        .monotonicTicker(options.getMonotonicTicker())
        .appStartExtender(options.getAppStartExtender())
        .distributionController(options.getDistributionController())
        .feedbackFormHandler(options.getFeedbackOptions().getFormHandler())
        .build(options);
  }
}
