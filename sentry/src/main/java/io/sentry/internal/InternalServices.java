package io.sentry.internal;

import io.sentry.ILogger;
import io.sentry.ISentryExecutorService;
import io.sentry.SentryExecutorService;
import io.sentry.SentryLevel;
import io.sentry.SentryOptions;
import io.sentry.time.EpochClock;
import io.sentry.time.JavaMonotonicTicker;
import io.sentry.time.MonotonicTicker;
import io.sentry.time.SystemEpochClock;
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

  private final @Nullable ISentryExecutorService executorService;
  private final @Nullable ISentryExecutorService timerExecutorService;
  private final @NotNull EpochClock epochClock;
  private final @NotNull MonotonicTicker monotonicTicker;

  private InternalServices(final @NotNull Builder builder) {
    this.executorService = builder.executorService;
    this.timerExecutorService = builder.timerExecutorService;
    this.epochClock = Objects.requireNonNull(builder.epochClock, "epochClock is required");
    this.monotonicTicker =
        Objects.requireNonNull(builder.monotonicTicker, "monotonicTicker is required");
  }

  public static @NotNull Builder builder() {
    return new Builder();
  }

  /**
   * The internal services of the current {@code Sentry.init}. SDK code gets its internal services
   * passed in instead.
   */
  public static @Nullable InternalServices getCurrent() {
    return current;
  }

  public static void setCurrent(final @Nullable InternalServices services) {
    current = services;
  }

  public @NotNull ISentryExecutorService getExecutorService() {
    return require(executorService, "executorService");
  }

  /** The executor that schedules timeouts, such as a transaction's idle and deadline timeouts. */
  public @NotNull ISentryExecutorService getTimerExecutorService() {
    return require(timerExecutorService, "timerExecutorService");
  }

  /** The wall clock, for stamping an instant that will be serialized. */
  public @NotNull EpochClock getEpochClock() {
    return epochClock;
  }

  /** The ticker for measuring elapsed time, such as debounce windows and ANR thresholds. */
  public @NotNull MonotonicTicker getMonotonicTicker() {
    return monotonicTicker;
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
   *
   * <p>On restart the timer executor keeps running, so the idle and deadline timeouts of
   * transactions started before the restart still fire and finish them. It stops by itself once
   * idle.
   */
  @SuppressWarnings("FutureReturnValueIgnored")
  public void close(
      final boolean isRestarting, final long shutdownTimeoutMillis, final @NotNull ILogger logger) {
    if (timerExecutorService != null && !isRestarting) {
      timerExecutorService.close(shutdownTimeoutMillis);
    }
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
    private @Nullable ISentryExecutorService executorService;
    private @Nullable ISentryExecutorService timerExecutorService;
    private @Nullable EpochClock epochClock;
    private @Nullable MonotonicTicker monotonicTicker;

    private Builder() {}

    public @NotNull Builder executorService(final @NotNull ISentryExecutorService executorService) {
      this.executorService = executorService;
      return this;
    }

    public @NotNull Builder timerExecutorService(
        final @NotNull ISentryExecutorService timerExecutorService) {
      this.timerExecutorService = timerExecutorService;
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

    public boolean hasExecutorService() {
      return executorService != null;
    }

    public boolean hasTimerExecutorService() {
      return timerExecutorService != null;
    }

    public boolean hasEpochClock() {
      return epochClock != null;
    }

    public boolean hasMonotonicTicker() {
      return monotonicTicker != null;
    }

    /** Creates the default for every internal service that wasn't set. */
    public @NotNull InternalServices build(final @NotNull SentryOptions options) {
      if (executorService == null) {
        executorService = new SentryExecutorService(options);
      }
      if (timerExecutorService == null) {
        timerExecutorService = SentryExecutorService.createTimerExecutor(options);
      }
      setDefaultClocks();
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
