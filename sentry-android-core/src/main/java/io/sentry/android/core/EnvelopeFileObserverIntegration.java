package io.sentry.android.core;

import static io.sentry.util.IntegrationUtils.addIntegrationToSdkVersion;

import io.sentry.ILogger;
import io.sentry.IScopes;
import io.sentry.ISentryExecutorService;
import io.sentry.ISentryLifecycleToken;
import io.sentry.ISerializer;
import io.sentry.NoOpSentryExecutorService;
import io.sentry.OutboxSender;
import io.sentry.SentryLevel;
import io.sentry.SentryOptions;
import io.sentry.internal.InternalIntegration;
import io.sentry.internal.InternalServices;
import io.sentry.internal.LegacyOptionsBridge;
import io.sentry.util.AutoClosableReentrantLock;
import io.sentry.util.ExceptionUtils;
import io.sentry.util.FileUtils;
import io.sentry.util.Objects;
import java.io.Closeable;
import java.io.File;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.TestOnly;

/** Watches the envelope dir. and send them (events) over. */
public abstract class EnvelopeFileObserverIntegration implements InternalIntegration, Closeable {

  private volatile @NotNull ISentryExecutorService executorService =
      NoOpSentryExecutorService.getInstance();
  private @Nullable EnvelopeFileObserver observer;
  private @Nullable ILogger logger;
  private boolean isClosed = false;
  protected final @NotNull AutoClosableReentrantLock startLock = new AutoClosableReentrantLock();

  public static @NotNull EnvelopeFileObserverIntegration getOutboxFileObserver() {
    return new OutboxEnvelopeFileObserverIntegration();
  }

  /**
   * @deprecated the SDK registers this integration with its internal services; registering it
   *     without them will stop working in 9.0.
   */
  @Deprecated
  @Override
  public final void register(final @NotNull IScopes scopes, final @NotNull SentryOptions options) {
    register(scopes, options, LegacyOptionsBridge.servicesOf(options));
  }

  @Override
  @SuppressWarnings("FutureReturnValueIgnored")
  public final void register(
      final @NotNull IScopes scopes,
      final @NotNull SentryOptions options,
      final @NotNull InternalServices services) {
    this.executorService = services.getExecutorService();
    Objects.requireNonNull(scopes, "Scopes are required");
    Objects.requireNonNull(options, "SentryOptions is required");

    logger = options.getLogger();

    final String path = getPath(options);
    if (path == null) {
      logger.log(
          SentryLevel.WARNING,
          "Null given as a path to EnvelopeFileObserverIntegration. Nothing will be registered.");
    } else {
      logger.log(
          SentryLevel.DEBUG, "Registering EnvelopeFileObserverIntegration for path: %s", path);

      try {
        executorService.submit(() -> {
          try (final @NotNull ISentryLifecycleToken ignored = startLock.acquire()) {
            if (!isClosed) {
              startOutboxSender(scopes, options, services.getSerializer(), path);
            }
          }
        });
      } catch (Throwable e) {
        logger.log(
            SentryLevel.DEBUG,
            "Failed to start EnvelopeFileObserverIntegration on executor thread.",
            e);
      }
    }
  }

  private void startOutboxSender(
      final @NotNull IScopes scopes,
      final @NotNull SentryOptions options,
      final @NotNull ISerializer serializer,
      final @NotNull String path) {
    // Create the outbox dir here (on the executor) so the observer can watch it for envelopes
    // written by hybrid SDKs, instead of blocking Sentry.init on the mkdirs.
    if (!FileUtils.createDirectory(new File(path))) {
      options.getLogger().log(SentryLevel.ERROR, "Failed to create outbox dir %s", path);
    }

    final OutboxSender outboxSender =
        new OutboxSender(
            scopes,
            options.getEnvelopeReader(),
            serializer,
            options.getLogger(),
            options.getFlushTimeoutMillis(),
            options.getMaxQueueSize());

    observer =
        new EnvelopeFileObserver(
            path, outboxSender, options.getLogger(), options.getFlushTimeoutMillis());
    try {
      observer.startWatching();
      options.getLogger().log(SentryLevel.DEBUG, "EnvelopeFileObserverIntegration installed.");
      addIntegrationToSdkVersion("EnvelopeFileObserver");
    } catch (Throwable e) {
      // startWatching() sets up inotify through native code, which can throw e.g.
      // NoSuchFileException or NullPointerException, so we can't know what it throws. Envelopes
      // written to the outbox, e.g. by the NDK, are not picked up while the process runs.
      ExceptionUtils.rethrowIfFatal(e);
      options
          .getLogger()
          .log(SentryLevel.ERROR, "Failed to initialize EnvelopeFileObserverIntegration.", e);
    }
  }

  @Override
  public void close() {
    try (final @NotNull ISentryLifecycleToken ignored = startLock.acquire()) {
      isClosed = true;
    }
    if (observer != null) {
      observer.stopWatching();

      if (logger != null) {
        logger.log(SentryLevel.DEBUG, "EnvelopeFileObserverIntegration removed.");
      }
    }
  }

  @TestOnly
  abstract @Nullable String getPath(final @NotNull SentryOptions options);

  private static final class OutboxEnvelopeFileObserverIntegration
      extends EnvelopeFileObserverIntegration {

    @Override
    protected @Nullable String getPath(final @NotNull SentryOptions options) {
      return options.getOutboxPath();
    }
  }
}
