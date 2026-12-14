package io.sentry.android.core.hang;

import io.sentry.ISentryExecutorService;
import io.sentry.ISentryLifecycleToken;
import io.sentry.SentryLevel;
import io.sentry.SentryOptions;
import io.sentry.android.core.AppState;
import io.sentry.android.core.AppStateProvider;
import io.sentry.time.AnchoredClock;
import io.sentry.time.Deadline;
import io.sentry.time.EpochClock;
import io.sentry.time.MonotonicTicker;
import io.sentry.util.AutoClosableReentrantLock;
import io.sentry.util.ExceptionUtils;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Checks its {@link HangSignal} on each tick, starts a {@link HangRecorder} when the signal reports
 * {@link HangSignal.Change.Type#SUSPICIOUS}, lets it sample the {@link HangDataCollector}s in the
 * same and the later ticks, and gives its {@link HangRecord} to the subscribers that asked for it
 * when the hang ends: when the signal reports {@link HangSignal.Change.Type#IDLE} or the app goes
 * to the background. A hang that never ends, for example because the process is killed, gives no
 * record. A {@link HangSignal.Change.Type#CANCELED} hang gives no record either.
 *
 * <p>Only the first {@code maxRecordingTimeMs} of a hang are sampled. The hang stays open after
 * that, and its record has the full duration.
 *
 * <p>Each subscriber says in {@link HangRecordingListener#onHangStarted()} what it needs from the
 * hang. If no subscriber needs a record, the hang is not recorded and the collectors are not
 * called. If a subscriber asks for it, the values also go to the {@link HangSampleStore}s from the
 * start of the hang, so the fatal ANR path can read them after a process kill.
 *
 * <p>Runs on its own thread, {@code SentryHangManager}, which starts at the first subscription and
 * stops at the last {@link #unsubscribe(HangRecordingListener)}. The manager is then closed, and
 * later calls do nothing. All calls from other threads are moved to that thread, so the recording
 * state needs no lock. The manager calls its signal, its collectors and its stores only on that
 * thread.
 *
 * <p>Needs a monotonic ticker that does not advance during device sleep, so a device suspend does
 * not read as a hang.
 *
 * <p>A freeze of the whole process, for example a paused emulator or a sleeping host, still
 * advances that ticker. The manager thread, a background thread that ticks every polling interval,
 * stops during the freeze too. So an unexpected gap between two ticks on the manager thread means
 * that the process was frozen: the manager drops the open hang and the signal measures again from
 * the end of the freeze. A real hang blocks only the watched thread, not the manager thread. If it
 * lasts past the freeze, the signal reports it again, with the duration from the end of the freeze.
 */
@ApiStatus.Internal
public final class HangManager {

  public static final long DEFAULT_POLLING_INTERVAL_MS = 66;

  /** How long a hang is sampled at most. The hang itself can last longer. */
  public static final long DEFAULT_MAX_RECORDING_TIME_MS = 8_000;

  public static final long DEFAULT_SUSPICIOUS_THRESHOLD_MS = 300;

  /**
   * An unexpected gap of at least this long between two ticks on the manager thread means that the
   * process was frozen. That background thread ticks every polling interval, even while the watched
   * thread hangs, so only a freeze of the whole process stops it this long.
   *
   * <p>Above the suspicious threshold, so that a manager thread that is only starved on a busy
   * device drops fewer real hangs. Below the default non-fatal ANR threshold of 700 ms, so that
   * every freeze long enough to be reported with the default options is detected. A shorter freeze
   * reads as a hang that ends right after the freeze, too short to be reported.
   */
  private static final long PROCESS_FREEZE_THRESHOLD_MS = 500;

  /**
   * Creates the executor of the manager thread. It must run one task at a time on one thread, in
   * the order they were queued.
   */
  @ApiStatus.Internal
  public interface ExecutorFactory {
    @NotNull
    ScheduledExecutorService create();
  }

  public static final @NotNull ExecutorFactory DEFAULT_EXECUTOR_FACTORY =
      () ->
          Executors.newSingleThreadScheduledExecutor(runnable -> {
            final @NotNull Thread thread = new Thread(runnable, "SentryHangManager");
            thread.setDaemon(true);
            return thread;
          });

  private final @NotNull SentryOptions options;
  private final @NotNull ISentryExecutorService sdkExecutor;
  private final @NotNull AppStateProvider appStateProvider;
  private final @NotNull MonotonicTicker ticker;
  private final @NotNull EpochClock epochClock;
  private final long pollingIntervalMs;
  private final long maxRecordingTimeMs;
  private final @NotNull ExecutorFactory executorFactory;
  private final @NotNull HangSignal signal;
  private final @NotNull List<HangCollectorSetup<?>> collectors;

  private final @NotNull AutoClosableReentrantLock lock = new AutoClosableReentrantLock();

  private volatile @Nullable ScheduledExecutorService executor;

  private volatile boolean closed;

  private final @NotNull Set<HangRecordingListener> subscriptions = new LinkedHashSet<>();
  private boolean signalStarted;
  private @Nullable Future<?> tickFuture;

  /** The next tick on the manager thread runs before this, unless the process was frozen. */
  private @NotNull Deadline nextTickDeadline;

  private @Nullable HangRecorder activeRecorder;

  private final @NotNull AppState.AppStateListener appStateListener =
      new AppState.AppStateListener() {
        @Override
        public void onForeground() {
          postOnManagerThread(HangManager.this::startSignal, false);
        }

        @Override
        public void onBackground() {
          postOnManagerThread(() -> stopSignal(true), false);
        }
      };

  /**
   * Creates a manager that starts no thread before the first {@link
   * #subscribe(HangRecordingListener)}.
   */
  public HangManager(
      final @NotNull SentryOptions options,
      final @NotNull ISentryExecutorService sdkExecutor,
      final @NotNull AppStateProvider appStateProvider,
      final @NotNull MonotonicTicker ticker,
      final @NotNull EpochClock epochClock,
      final long pollingIntervalMs,
      final long maxRecordingTimeMs,
      final @NotNull ExecutorFactory executorFactory,
      final @NotNull HangSignal signal,
      final @NotNull List<HangCollectorSetup<?>> collectors) {
    this.options = options;
    this.sdkExecutor = sdkExecutor;
    this.appStateProvider = appStateProvider;
    this.ticker = ticker;
    this.epochClock = epochClock;
    this.pollingIntervalMs = pollingIntervalMs;
    this.maxRecordingTimeMs = maxRecordingTimeMs;
    this.executorFactory = executorFactory;
    this.signal = signal;
    this.collectors = Collections.unmodifiableList(new ArrayList<>(collectors));
    this.nextTickDeadline = Deadline.passed(ticker);
  }

  /**
   * Starts the manager thread at the first call, and the signal when the app is in the foreground.
   * The manager calls {@link HangRecordingListener#onHangStarted()} on the manager thread and
   * {@link HangRecordingListener#onHangRecorded(HangRecord)} on the SDK executor. A listener gets
   * the record of a hang only if it asked for a record when the hang started. Does nothing after
   * the last {@link #unsubscribe(HangRecordingListener)}.
   */
  public void subscribe(final @NotNull HangRecordingListener listener) {
    postOnManagerThread(
        () -> {
          if (subscriptions.add(listener) && subscriptions.size() == 1) {
            appStateProvider.addAppStateListener(appStateListener);
          }
        },
        true);
  }

  /**
   * The last unsubscribe closes the manager: it stops the signal and the tick, drops an open hang
   * record without delivering it, closes the signal and the stores, and stops the manager thread.
   * Later calls do nothing. Otherwise the listener still gets the record of an open hang that it
   * asked for.
   */
  public void unsubscribe(final @NotNull HangRecordingListener listener) {
    postOnManagerThread(
        () -> {
          if (subscriptions.remove(listener) && subscriptions.isEmpty()) {
            closeOnManagerThread();
          }
        },
        false);
  }

  private void postOnManagerThread(final @NotNull Runnable task, final boolean startManagerThread) {
    try (final @NotNull ISentryLifecycleToken ignored = lock.acquire()) {
      if (closed) {
        return;
      }
      @Nullable ScheduledExecutorService current = executor;
      if (current == null) {
        if (!startManagerThread) {
          return;
        }
        current = executorFactory.create();
        executor = current;
      }
      current.execute(() -> {
        // A task queued before the last unsubscribe ran must not open the manager again.
        if (closed) {
          return;
        }
        try {
          task.run();
        } catch (Throwable t) {
          // ScheduledThreadPoolExecutor keeps a task's exception in its future, so nobody would
          // see it. Only this task is lost, the next tasks still run.
          ExceptionUtils.rethrowIfFatal(t);
          options.getLogger().log(SentryLevel.ERROR, "HangManager task failed", t);
        }
      });
    }
  }

  private void closeOnManagerThread() {
    final @Nullable ScheduledExecutorService self;
    try (final @NotNull ISentryLifecycleToken ignored = lock.acquire()) {
      closed = true;
      self = executor;
    }
    try {
      try {
        appStateProvider.removeAppStateListener(appStateListener);
        stopSignal(false);
      } finally {
        closeSignalAndStores();
      }
    } finally {
      if (self != null) {
        self.shutdown();
      }
    }
  }

  private void closeSignalAndStores() {
    try {
      signal.close();
    } finally {
      for (final @NotNull HangCollectorSetup<?> setup : collectors) {
        final @Nullable HangSampleStore<?> store = setup.store;
        if (store != null) {
          try {
            store.close();
          } catch (IOException e) {
            options.getLogger().log(SentryLevel.WARNING, "Failed to close a hang sample store", e);
          }
        }
      }
    }
  }

  private void startSignal() {
    final @Nullable ScheduledExecutorService self = executor;
    if (self == null || subscriptions.isEmpty() || signalStarted) {
      return;
    }
    // Started first, so a signal that fails to start is not checked and is started again at the
    // next foreground.
    signal.start(nowMs());
    signalStarted = true;
    nextTickDeadline = processFreezeDeadline();
    tickFuture =
        self.scheduleWithFixedDelay(this::tick, 0, pollingIntervalMs, TimeUnit.MILLISECONDS);
  }

  private void stopSignal(final boolean endIntervalWithRecord) {
    if (!signalStarted) {
      return;
    }
    signalStarted = false;
    final @Nullable Future<?> future = tickFuture;
    if (future != null) {
      future.cancel(false);
      tickFuture = null;
    }
    try {
      signal.stop();
    } finally {
      if (endIntervalWithRecord) {
        endRecord(nowMs());
      } else {
        cancelRecord();
      }
    }
  }

  private void tick() {
    try {
      final long nowMs = nowMs();
      final boolean processWasFrozen = nextTickDeadline.hasPassed();
      nextTickDeadline = processFreezeDeadline();
      if (processWasFrozen) {
        restartAfterProcessFreeze(nowMs);
        return;
      }
      final @Nullable HangSignal.Change change = signal.check(nowMs);
      if (change != null) {
        handleSignalChange(change, nowMs);
      }
      final @Nullable HangRecorder recorder = activeRecorder;
      if (recorder != null) {
        recorder.sample();
      }
    } catch (Throwable t) {
      // scheduleWithFixedDelay stops all later ticks after an exception.
      ExceptionUtils.rethrowIfFatal(t);
      options.getLogger().log(SentryLevel.ERROR, "HangManager tick failed", t);
    }
  }

  private @NotNull Deadline processFreezeDeadline() {
    return Deadline.after(ticker, PROCESS_FREEZE_THRESHOLD_MS, TimeUnit.MILLISECONDS);
  }

  /**
   * The manager thread did not run during the gap either, so the whole process was frozen. The
   * watched thread could not run in that time, so the gap is not a hang of that thread.
   */
  private void restartAfterProcessFreeze(final long nowMs) {
    options
        .getLogger()
        .log(
            SentryLevel.DEBUG,
            "The hang manager thread did not tick for at least %d ms, so the process was frozen."
                + " Hang detection starts again.",
            PROCESS_FREEZE_THRESHOLD_MS);
    cancelRecord();
    try {
      signal.stop();
    } finally {
      signal.start(nowMs);
    }
  }

  private void handleSignalChange(final @NotNull HangSignal.Change change, final long nowMs) {
    switch (change.getType()) {
      case SUSPICIOUS:
        if (activeRecorder == null) {
          startRecord(change.getSinceMs(), nowMs);
        }
        break;
      case IDLE:
        endRecord(change.getSinceMs());
        break;
      case CANCELED:
        cancelRecord();
        break;
    }
  }

  private void startRecord(final long sinceMs, final long nowMs) {
    // One wall-clock reading for each hang, so a clock change during the hang does not move its
    // samples.
    final @NotNull AnchoredClock clock = AnchoredClock.create(epochClock, ticker);
    final long nowTimestampMs = TimeUnit.NANOSECONDS.toMillis(clock.startTime().epochNanos());
    final long hangDurationMs = nowMs - sinceMs;
    final @NotNull Deadline samplingDeadline =
        Deadline.after(ticker, maxRecordingTimeMs - hangDurationMs, TimeUnit.MILLISECONDS);
    activeRecorder =
        HangRecorder.start(
            subscriptions,
            collectors,
            clock,
            sinceMs,
            nowTimestampMs - hangDurationMs,
            samplingDeadline,
            options.getLogger());
  }

  private void cancelRecord() {
    activeRecorder = null;
  }

  private void endRecord(final long endTimeMs) {
    final @Nullable HangRecorder recorder = activeRecorder;
    if (recorder == null) {
      return;
    }
    activeRecorder = null;
    if (!recorder.isRecording()) {
      return;
    }
    final @NotNull HangRecord record = recorder.end(endTimeMs);
    final @NotNull List<HangRecordingListener> listeners = recorder.getListeners();
    try {
      final @NotNull Future<?> delivery =
          sdkExecutor.submit(() -> {
            for (final @NotNull HangRecordingListener listener : listeners) {
              listener.onHangRecorded(record);
            }
          });
      // The SDK executor returns a canceled future instead of throwing when its queue is full.
      if (delivery.isCancelled()) {
        options
            .getLogger()
            .log(SentryLevel.WARNING, "Dropped a hang record, the SDK executor queue is full");
      }
    } catch (RejectedExecutionException e) {
      options.getLogger().log(SentryLevel.WARNING, "Dropped a hang record, executor is closed", e);
    }
  }

  private long nowMs() {
    return TimeUnit.NANOSECONDS.toMillis(ticker.tickNanos());
  }
}
