package io.sentry.android.core;

import android.annotation.SuppressLint;
import android.os.Debug;
import android.os.Process;
import io.sentry.DateUtils;
import io.sentry.HybridSdkApi;
import io.sentry.ILogger;
import io.sentry.ISentryExecutorService;
import io.sentry.ISentryLifecycleToken;
import io.sentry.PerformanceCollectionData;
import io.sentry.SentryLevel;
import io.sentry.SentryUUID;
import io.sentry.android.core.internal.time.AndroidMonotonicTicker;
import io.sentry.android.core.internal.util.SentryFrameMetricsCollector;
import io.sentry.profilemeasurements.ProfileMeasurement;
import io.sentry.profilemeasurements.ProfileMeasurementValue;
import io.sentry.time.AnchoredClock;
import io.sentry.time.EpochClock;
import io.sentry.time.MonotonicTicker;
import io.sentry.time.SystemEpochClock;
import io.sentry.util.AutoClosableReentrantLock;
import io.sentry.util.LazyEvaluator;
import io.sentry.util.Objects;
import java.io.File;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@HybridSdkApi
@ApiStatus.Internal
public final class AndroidProfiler {
  public static final class ProfileStartData {
    public final long startNanos;
    public final long startCpuMillis;
    public final @NotNull Date startTimestamp;

    public ProfileStartData(
        final long startNanos, final long startCpuMillis, final @NotNull Date startTimestamp) {
      this.startNanos = startNanos;
      this.startCpuMillis = startCpuMillis;
      this.startTimestamp = startTimestamp;
    }
  }

  @HybridSdkApi
  public static final class ProfileEndData {
    public final long endNanos;
    public final long endCpuMillis;
    public final @NotNull File traceFile;
    public final @NotNull Map<String, ProfileMeasurement> measurementsMap;
    public final boolean didTimeout;

    public ProfileEndData(
        final long endNanos,
        final long endCpuMillis,
        final boolean didTimeout,
        final @NotNull File traceFile,
        final @NotNull Map<String, ProfileMeasurement> measurementsMap) {
      this.endNanos = endNanos;
      this.traceFile = traceFile;
      this.endCpuMillis = endCpuMillis;
      this.measurementsMap = measurementsMap;
      this.didTimeout = didTimeout;
    }
  }

  /**
   * This appears to correspond to the buffer size of the data part of the file, excluding the key
   * part. Once the buffer is full, new records are ignored, but the resulting trace file will be
   * valid.
   *
   * <p>30 second traces can require a buffer of a few MB. 8MB is the default buffer size for
   * [Debug.startMethodTracingSampling], but 3 should be enough for most cases. We can adjust this
   * in the future if we notice that traces are being truncated in some applications.
   */
  private static final int BUFFER_SIZE_BYTES = 3_000_000;

  private static final int PROFILING_TIMEOUT_MILLIS = 30_000;
  private long profileStartNanos = 0;
  // Samples and frames get their timestamps from it rather than from the wall clock when they were
  // taken, so a clock change during the profile cannot move them.
  private @Nullable AnchoredClock profileClock = null;
  private final @NotNull EpochClock epochClock;
  private final @NotNull MonotonicTicker ticker;
  private final @NotNull File traceFilesDir;
  private final int intervalUs;
  private @Nullable Future<?> scheduledFinish = null;
  private @Nullable File traceFile = null;
  private @Nullable String frameMetricsCollectorId;
  private final @NotNull SentryFrameMetricsCollector frameMetricsCollector;
  private final @NotNull ArrayDeque<ProfileMeasurementValue> screenFrameRateMeasurements =
      new ArrayDeque<>();
  private final @NotNull ArrayDeque<ProfileMeasurementValue> slowFrameRenderMeasurements =
      new ArrayDeque<>();
  private final @NotNull ArrayDeque<ProfileMeasurementValue> frozenFrameRenderMeasurements =
      new ArrayDeque<>();
  private final @NotNull Map<String, ProfileMeasurement> measurementsMap = new HashMap<>();
  private final @Nullable LazyEvaluator.Evaluator<ISentryExecutorService>
      timeoutExecutorServiceSupplier;
  private final @NotNull ILogger logger;
  private volatile boolean isRunning = false;
  final @NotNull AutoClosableReentrantLock lock = new AutoClosableReentrantLock();

  /** Kept for sentry-react-native, which calls this constructor. */
  public AndroidProfiler(
      final @NotNull String tracesFilesDirPath,
      final int intervalUs,
      final @NotNull SentryFrameMetricsCollector frameMetricsCollector,
      final @Nullable LazyEvaluator.Evaluator<ISentryExecutorService>
              timeoutExecutorServiceSupplier,
      final @NotNull ILogger logger) {
    this(
        tracesFilesDirPath,
        intervalUs,
        frameMetricsCollector,
        timeoutExecutorServiceSupplier,
        logger,
        SystemEpochClock.getInstance(),
        AndroidMonotonicTicker.getInstance());
  }

  /**
   * @param ticker must be the {@link io.sentry.SentryOptions#getMonotonicTicker()} that stamps the
   *     {@link PerformanceCollectionData} passed to {@link #endAndCollect}.
   */
  public AndroidProfiler(
      final @NotNull String tracesFilesDirPath,
      final int intervalUs,
      final @NotNull SentryFrameMetricsCollector frameMetricsCollector,
      final @Nullable LazyEvaluator.Evaluator<ISentryExecutorService>
              timeoutExecutorServiceSupplier,
      final @NotNull ILogger logger,
      final @NotNull EpochClock epochClock,
      final @NotNull MonotonicTicker ticker) {
    this.traceFilesDir =
        new File(Objects.requireNonNull(tracesFilesDirPath, "TracesFilesDirPath is required"));
    this.intervalUs = intervalUs;
    this.logger = Objects.requireNonNull(logger, "Logger is required");
    // Timeout executor is nullable, as timeouts will not be there for continuous profiling
    this.timeoutExecutorServiceSupplier = timeoutExecutorServiceSupplier;
    this.frameMetricsCollector =
        Objects.requireNonNull(frameMetricsCollector, "SentryFrameMetricsCollector is required");
    this.epochClock = epochClock;
    this.ticker = ticker;
  }

  @SuppressLint("NewApi")
  public @Nullable ProfileStartData start() {
    try (final @NotNull ISentryLifecycleToken ignored = lock.acquire()) {
      // intervalUs is 0 only if there was a problem in the init
      if (intervalUs == 0) {
        logger.log(
            SentryLevel.WARNING, "Disabling profiling because intervaUs is set to %d", intervalUs);
        return null;
      }

      if (isRunning) {
        logger.log(SentryLevel.WARNING, "Profiling has already started...");
        return null;
      }

      // We create a file with a uuid name, so no need to check if it already exists
      traceFile = new File(traceFilesDir, SentryUUID.generateSentryId() + ".trace");

      measurementsMap.clear();
      screenFrameRateMeasurements.clear();
      slowFrameRenderMeasurements.clear();
      frozenFrameRenderMeasurements.clear();

      // Set before the frame listener is registered, since the listener reads both.
      profileStartNanos = ticker.tickNanos();
      final @NotNull AnchoredClock clock = AnchoredClock.create(epochClock, ticker);
      profileClock = clock;

      frameMetricsCollectorId =
          frameMetricsCollector.startCollection(
              new SentryFrameMetricsCollector.FrameMetricsCollectorListener() {
                float lastRefreshRate = 0;

                @Override
                public void onFrameMetricCollected(
                    final long frameStartNanos,
                    final long frameEndNanos,
                    final long durationNanos,
                    final long delayNanos,
                    final boolean isSlow,
                    final boolean isFrozen,
                    final float refreshRate) {
                  // profileStartNanos is read from the ticker, but frameEndNanos uses
                  // System.nanotime(), so we convert it to get the timestamp relative to
                  // profileStartNanos
                  final long frameEndTick = frameEndNanos - System.nanoTime() + ticker.tickNanos();
                  final long frameTimestampRelativeNanos = frameEndTick - profileStartNanos;
                  final long timestampNanos = clock.at(frameEndTick).epochNanos();

                  // We don't allow negative relative timestamps.
                  // So we add a check, even if this should never happen.
                  if (frameTimestampRelativeNanos < 0) {
                    return;
                  }
                  if (isFrozen) {
                    frozenFrameRenderMeasurements.addLast(
                        new ProfileMeasurementValue(
                            frameTimestampRelativeNanos, durationNanos, timestampNanos));
                  } else if (isSlow) {
                    slowFrameRenderMeasurements.addLast(
                        new ProfileMeasurementValue(
                            frameTimestampRelativeNanos, durationNanos, timestampNanos));
                  }
                  if (refreshRate != lastRefreshRate) {
                    lastRefreshRate = refreshRate;
                    screenFrameRateMeasurements.addLast(
                        new ProfileMeasurementValue(
                            frameTimestampRelativeNanos, refreshRate, timestampNanos));
                  }
                }
              });

      // We stop profiling after a timeout to avoid huge profiles to be sent
      try {
        if (timeoutExecutorServiceSupplier != null) {
          scheduledFinish =
              timeoutExecutorServiceSupplier
                  .evaluate()
                  .schedule(() -> endAndCollect(true, null), PROFILING_TIMEOUT_MILLIS);
        }
      } catch (RejectedExecutionException e) {
        logger.log(
            SentryLevel.ERROR,
            "Failed to call the executor. Profiling will not be automatically finished. Did you call Sentry.close()?",
            e);
      }

      final @NotNull Date profileStartTimestamp =
          DateUtils.getDateTime(clock.startTime().epochMillis());
      long profileStartCpuMillis = Process.getElapsedCpuTime();

      // We don't make any check on the file existence or writeable state, because we don't want to
      // make file IO in the main thread.
      // We cannot offload the work to the executorService, as if that's very busy, profiles could
      // start/stop with a lot of delay and even cause ANRs.
      try {
        // If there is any problem with the file this method will throw (but it will not throw in
        // tests)
        Debug.startMethodTracingSampling(traceFile.getPath(), BUFFER_SIZE_BYTES, intervalUs);
        isRunning = true;
        return new ProfileStartData(
            profileStartNanos, profileStartCpuMillis, profileStartTimestamp);
      } catch (Throwable e) {
        endAndCollect(false, null);
        logger.log(SentryLevel.ERROR, "Unable to start a profile: ", e);
        isRunning = false;
        return null;
      }
    }
  }

  @SuppressLint("NewApi")
  public @Nullable ProfileEndData endAndCollect(
      final boolean isTimeout,
      final @Nullable List<PerformanceCollectionData> performanceCollectionData) {
    try (final @NotNull ISentryLifecycleToken ignored = lock.acquire()) {
      if (!isRunning) {
        logger.log(SentryLevel.WARNING, "Profiler not running");
        return null;
      }

      try {
        // If there is any problem with the file this method could throw, but the start is also
        // wrapped, so this should never happen (except for tests, where this is the only method
        // that throws)
        Debug.stopMethodTracing();
      } catch (Throwable e) {
        logger.log(SentryLevel.ERROR, "Error while stopping profiling: ", e);
      } finally {
        isRunning = false;
      }
      frameMetricsCollector.stopCollection(frameMetricsCollectorId);

      long transactionEndNanos = ticker.tickNanos();
      long transactionEndCpuMillis = Process.getElapsedCpuTime();

      if (traceFile == null) {
        logger.log(SentryLevel.ERROR, "Trace file does not exists");
        return null;
      }

      if (!slowFrameRenderMeasurements.isEmpty()) {
        measurementsMap.put(
            ProfileMeasurement.ID_SLOW_FRAME_RENDERS,
            new ProfileMeasurement(
                ProfileMeasurement.UNIT_NANOSECONDS, slowFrameRenderMeasurements));
      }
      if (!frozenFrameRenderMeasurements.isEmpty()) {
        measurementsMap.put(
            ProfileMeasurement.ID_FROZEN_FRAME_RENDERS,
            new ProfileMeasurement(
                ProfileMeasurement.UNIT_NANOSECONDS, frozenFrameRenderMeasurements));
      }
      if (!screenFrameRateMeasurements.isEmpty()) {
        measurementsMap.put(
            ProfileMeasurement.ID_SCREEN_FRAME_RATES,
            new ProfileMeasurement(ProfileMeasurement.UNIT_HZ, screenFrameRateMeasurements));
      }
      putPerformanceCollectionDataInMeasurements(performanceCollectionData);

      if (scheduledFinish != null) {
        scheduledFinish.cancel(true);
        scheduledFinish = null;
      }

      return new ProfileEndData(
          transactionEndNanos, transactionEndCpuMillis, isTimeout, traceFile, measurementsMap);
    }
  }

  public void close() {
    try (final @NotNull ISentryLifecycleToken ignored = lock.acquire()) {
      // we cancel any scheduled work
      if (scheduledFinish != null) {
        scheduledFinish.cancel(true);
        scheduledFinish = null;
      }

      // stop profiling if running
      if (isRunning) {
        endAndCollect(true, null);
      }
    }
  }

  @SuppressLint("NewApi")
  private void putPerformanceCollectionDataInMeasurements(
      final @Nullable List<PerformanceCollectionData> performanceCollectionData) {

    final @Nullable AnchoredClock clock = profileClock;
    if (performanceCollectionData != null && clock != null) {
      final @NotNull ArrayDeque<ProfileMeasurementValue> memoryUsageMeasurements =
          new ArrayDeque<>(performanceCollectionData.size());
      final @NotNull ArrayDeque<ProfileMeasurementValue> nativeMemoryUsageMeasurements =
          new ArrayDeque<>(performanceCollectionData.size());
      final @NotNull ArrayDeque<ProfileMeasurementValue> cpuUsageMeasurements =
          new ArrayDeque<>(performanceCollectionData.size());

      synchronized (performanceCollectionData) {
        for (final @NotNull PerformanceCollectionData data : performanceCollectionData) {
          final long relativeStartNs = data.getTickNanos() - profileStartNanos;
          final long nanoTimestamp = clock.at(data.getTickNanos()).epochNanos();

          if (data.hasCpuUsagePercentage()) {
            cpuUsageMeasurements.add(
                new ProfileMeasurementValue(
                    relativeStartNs, data.getCpuUsagePercentage(), nanoTimestamp));
          }
          if (data.hasUsedHeapMemory()) {
            memoryUsageMeasurements.add(
                new ProfileMeasurementValue(
                    relativeStartNs, data.getUsedHeapMemory(), nanoTimestamp));
          }
          if (data.hasUsedNativeMemory()) {
            nativeMemoryUsageMeasurements.add(
                new ProfileMeasurementValue(
                    relativeStartNs, data.getUsedNativeMemory(), nanoTimestamp));
          }
        }
      }

      if (!cpuUsageMeasurements.isEmpty()) {
        measurementsMap.put(
            ProfileMeasurement.ID_CPU_USAGE,
            new ProfileMeasurement(ProfileMeasurement.UNIT_PERCENT, cpuUsageMeasurements));
      }
      if (!memoryUsageMeasurements.isEmpty()) {
        measurementsMap.put(
            ProfileMeasurement.ID_MEMORY_FOOTPRINT,
            new ProfileMeasurement(ProfileMeasurement.UNIT_BYTES, memoryUsageMeasurements));
      }
      if (!nativeMemoryUsageMeasurements.isEmpty()) {
        measurementsMap.put(
            ProfileMeasurement.ID_MEMORY_NATIVE_FOOTPRINT,
            new ProfileMeasurement(ProfileMeasurement.UNIT_BYTES, nativeMemoryUsageMeasurements));
      }
    }
  }

  boolean isRunning() {
    return isRunning;
  }
}
