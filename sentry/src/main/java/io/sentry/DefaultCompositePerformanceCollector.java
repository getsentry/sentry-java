package io.sentry;

import io.sentry.internal.LegacyOptionsBridge;
import io.sentry.time.Deadline;
import io.sentry.util.AutoClosableReentrantLock;
import io.sentry.util.Objects;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@ApiStatus.Internal
public final class DefaultCompositePerformanceCollector implements CompositePerformanceCollector {
  private static final long TRANSACTION_COLLECTION_INTERVAL_MILLIS = 100;
  private static final long TRANSACTION_COLLECTION_TIMEOUT_MILLIS = 30000;
  private final @NotNull AutoClosableReentrantLock timerLock = new AutoClosableReentrantLock();
  private volatile @Nullable Future<?> collectFuture = null;

  /**
   * Incremented on close() so an in-flight setup or collect run doesn't schedule the next collect
   * after its chain was cancelled. Guarded by timerLock.
   */
  private long generation = 0;

  private final @NotNull Map<String, CompositeData> compositeDataMap = new ConcurrentHashMap<>();
  private final @NotNull List<IPerformanceSnapshotCollector> snapshotCollectors;
  private final @NotNull List<IPerformanceContinuousCollector> continuousCollectors;
  private final boolean hasNoCollectors;

  private final @NotNull SentryOptions options;
  private final @Nullable ISentryExecutorService timerExecutorService;
  private final @NotNull AtomicBoolean isStarted = new AtomicBoolean(false);

  // TODO [v9]: Remove this constructor and require the timer executor, so null no longer means
  //  "read it from the options" (JAVA-886).
  public DefaultCompositePerformanceCollector(final @NotNull SentryOptions options) {
    this(options, null);
  }

  public DefaultCompositePerformanceCollector(
      final @NotNull SentryOptions options,
      final @Nullable ISentryExecutorService timerExecutorService) {
    this.options = Objects.requireNonNull(options, "The options object is required.");
    this.timerExecutorService = timerExecutorService;
    this.snapshotCollectors = new ArrayList<>();
    this.continuousCollectors = new ArrayList<>();

    final @NotNull List<IPerformanceCollector> performanceCollectors =
        options.getPerformanceCollectors();
    for (IPerformanceCollector performanceCollector : performanceCollectors) {
      if (performanceCollector instanceof IPerformanceSnapshotCollector) {
        snapshotCollectors.add((IPerformanceSnapshotCollector) performanceCollector);
      }
      if (performanceCollector instanceof IPerformanceContinuousCollector) {
        continuousCollectors.add((IPerformanceContinuousCollector) performanceCollector);
      }
    }

    hasNoCollectors = snapshotCollectors.isEmpty() && continuousCollectors.isEmpty();
  }

  @Override
  @SuppressWarnings("FutureReturnValueIgnored")
  public void start(final @NotNull ITransaction transaction) {
    if (hasNoCollectors) {
      options
          .getLogger()
          .log(
              SentryLevel.INFO,
              "No collector found. Performance stats will not be captured during transactions.");
      return;
    }

    for (final @NotNull IPerformanceContinuousCollector collector : continuousCollectors) {
      collector.onSpanStarted(transaction);
    }

    final @NotNull String id = transaction.getEventId().toString();
    if (!compositeDataMap.containsKey(id)) {
      compositeDataMap.put(id, new CompositeData(transaction));
    }
    start(id);
  }

  @Override
  public void start(final @NotNull String id) {
    if (hasNoCollectors) {
      options
          .getLogger()
          .log(
              SentryLevel.INFO,
              "No collector found. Performance stats will not be captured during transactions.");
      return;
    }

    if (!compositeDataMap.containsKey(id)) {
      // Transactions are added in start(ITransaction). If we are here, it means we don't come from
      // a transaction
      compositeDataMap.put(id, new CompositeData(null));
    }
    if (!isStarted.getAndSet(true)) {
      try (final @NotNull ISentryLifecycleToken ignored = timerLock.acquire()) {
        final long currentGeneration = generation;
        collectFuture =
            timerExecutorService().schedule(() -> setupAndScheduleCollect(currentGeneration), 0L);
      } catch (RejectedExecutionException e) {
        options
            .getLogger()
            .log(SentryLevel.WARNING, "Failed to schedule performance collection.", e);
      }
    }
  }

  private void setupAndScheduleCollect(final long scheduledGeneration) {
    for (IPerformanceSnapshotCollector collector : snapshotCollectors) {
      collector.setup();
    }
    // The first collect() is scheduled only after setup() ran, not alongside it: if the shared
    // timer thread was busy, both would be due at once and run back to back, leaving collectors
    // that average over the time since the previous call, like AndroidCpuCollector, no interval.
    scheduleCollect(scheduledGeneration);
  }

  private void collectAndReschedule(final long scheduledGeneration) {
    final @NotNull PerformanceCollectionData tempData =
        new PerformanceCollectionData(options.getMonotonicTicker().tickNanos());

    // Enrich tempData using collectors
    for (IPerformanceSnapshotCollector collector : snapshotCollectors) {
      collector.collect(tempData);
    }

    // Add the enriched tempData to all transactions/profiles/objects that collect data.
    // Then Check if that object timed out.
    final @NotNull List<ITransaction> timedOutTransactions = new ArrayList<>();
    for (CompositeData data : compositeDataMap.values()) {
      if (data.addDataAndCheckTimeout(tempData)) {
        // timed out
        if (data.transaction != null) {
          timedOutTransactions.add(data.transaction);
        }
      }
    }
    // Stop timed out transactions outside compositeDataMap loop, as stop() modifies the map
    for (final @NotNull ITransaction t : timedOutTransactions) {
      stop(t);
    }

    scheduleCollect(scheduledGeneration);
  }

  private void scheduleCollect(final long scheduledGeneration) {
    try (final @NotNull ISentryLifecycleToken ignored = timerLock.acquire()) {
      // close() may have run since this chain was scheduled, even from the calling run by stopping
      // a timed out transaction; only continue if the chain is still the current one
      if (scheduledGeneration == generation) {
        collectFuture =
            timerExecutorService()
                .schedule(
                    () -> collectAndReschedule(scheduledGeneration),
                    TRANSACTION_COLLECTION_INTERVAL_MILLIS);
      }
    } catch (RejectedExecutionException e) {
      options.getLogger().log(SentryLevel.WARNING, "Failed to schedule performance collection.", e);
    }
  }

  private @NotNull ISentryExecutorService timerExecutorService() {
    // Without one injected, it's read when used: a collector created in the options callback
    // exists before Sentry.init creates the timer executor.
    return timerExecutorService != null
        ? timerExecutorService
        : LegacyOptionsBridge.timerExecutorOf(options);
  }

  @Override
  public void onSpanStarted(@NotNull ISpan span) {
    for (final @NotNull IPerformanceContinuousCollector collector : continuousCollectors) {
      collector.onSpanStarted(span);
    }
  }

  @Override
  public void onSpanFinished(@NotNull ISpan span) {
    for (final @NotNull IPerformanceContinuousCollector collector : continuousCollectors) {
      collector.onSpanFinished(span);
    }
  }

  @Override
  public @Nullable List<PerformanceCollectionData> stop(final @NotNull ITransaction transaction) {
    options
        .getLogger()
        .log(
            SentryLevel.DEBUG,
            "stop collecting performance info for transactions %s (%s)",
            transaction.getName(),
            transaction.getSpanContext().getTraceId());

    for (final @NotNull IPerformanceContinuousCollector collector : continuousCollectors) {
      collector.onSpanFinished(transaction);
    }

    return stop(transaction.getEventId().toString());
  }

  @Override
  public @Nullable List<PerformanceCollectionData> stop(final @NotNull String id) {
    final @Nullable CompositeData data = compositeDataMap.remove(id);
    options.getLogger().log(SentryLevel.DEBUG, "stop collecting performance info for %s", id);

    // close if there are no more running requests
    if (compositeDataMap.isEmpty()) {
      close();
    }
    return data != null ? data.dataList : null;
  }

  @Override
  public void close() {
    options
        .getLogger()
        .log(SentryLevel.DEBUG, "stop collecting all performance info for transactions");

    compositeDataMap.clear();
    for (final @NotNull IPerformanceContinuousCollector collector : continuousCollectors) {
      collector.clear();
    }
    if (isStarted.getAndSet(false)) {
      try (final @NotNull ISentryLifecycleToken ignored = timerLock.acquire()) {
        generation++;
        if (collectFuture != null) {
          collectFuture.cancel(false);
          collectFuture = null;
        }
      }
    }
  }

  private class CompositeData {
    private final @NotNull List<PerformanceCollectionData> dataList;
    private final @Nullable ITransaction transaction;
    private final @NotNull Deadline timeout;

    private CompositeData(final @Nullable ITransaction transaction) {
      this.dataList = new ArrayList<>();
      this.transaction = transaction;
      this.timeout =
          Deadline.after(
              options.getMonotonicTicker(),
              TRANSACTION_COLLECTION_TIMEOUT_MILLIS,
              TimeUnit.MILLISECONDS);
    }

    /**
     * Adds the data to the internal list of PerformanceCollectionData. Then it checks if data
     * collection timed out (for transactions only).
     *
     * @return true if data collection timed out (for transactions only).
     */
    boolean addDataAndCheckTimeout(final @NotNull PerformanceCollectionData data) {
      // stop() hands dataList out while this timer thread may still be writing to it, so consumers
      // synchronize on the list while iterating. We must hold the same monitor here.
      synchronized (dataList) {
        dataList.add(data);
      }
      return transaction != null && timeout.hasPassed();
    }
  }
}
