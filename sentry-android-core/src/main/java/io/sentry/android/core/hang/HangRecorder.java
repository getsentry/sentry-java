package io.sentry.android.core.hang;

import io.sentry.ILogger;
import io.sentry.SentryLevel;
import io.sentry.time.AnchoredClock;
import io.sentry.time.Deadline;
import io.sentry.time.Timestamp;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Records one hang: asks the listeners what they need, samples the collectors into the record, and
 * writes the samples to the stores.
 *
 * <p>The hang manager has one recorder for each open hang, so it can tell that a hang is open. If
 * no listener asks for a record, the recorder samples nothing and gives no record.
 */
final class HangRecorder {

  private final @NotNull List<HangCollectorSetup<?>> collectors;
  private final @NotNull List<HangRecordingListener> listeners;
  private final @NotNull ILogger logger;
  private final @NotNull AnchoredClock clock;
  private final long startTimeMs;
  private final @NotNull Deadline samplingDeadline;
  private final @NotNull HangRecord.Builder record;
  private boolean persist;

  private HangRecorder(
      final @NotNull List<HangCollectorSetup<?>> collectors,
      final @NotNull List<HangRecordingListener> listeners,
      final @NotNull ILogger logger,
      final @NotNull AnchoredClock clock,
      final long startTimeMs,
      final long startTimestampMs,
      final @NotNull Deadline samplingDeadline,
      final boolean persist) {
    this.collectors = collectors;
    this.listeners = listeners;
    this.logger = logger;
    this.clock = clock;
    this.startTimeMs = startTimeMs;
    this.samplingDeadline = samplingDeadline;
    this.record = new HangRecord.Builder().setStartTimestampMs(startTimestampMs);
    this.persist = persist;
  }

  /**
   * Asks each listener what it needs from this hang, and clears the stores if one asks to persist.
   *
   * @param clock the clock of the sample times, anchored one time for this hang
   * @param startTimeMs the start of the hang, as a monotonic time in milliseconds
   * @param startTimestampMs the start of the hang, as Unix time in milliseconds
   * @param samplingDeadline when the sampling of this hang stops; the hang itself can last longer
   * @return the recorder of this hang, which samples nothing if no listener asks for a record
   */
  static @NotNull HangRecorder start(
      final @NotNull Collection<HangRecordingListener> subscriptions,
      final @NotNull List<HangCollectorSetup<?>> collectors,
      final @NotNull AnchoredClock clock,
      final long startTimeMs,
      final long startTimestampMs,
      final @NotNull Deadline samplingDeadline,
      final @NotNull ILogger logger) {
    boolean persist = false;
    final @NotNull List<HangRecordingListener> listeners = new ArrayList<>();
    for (final @NotNull HangRecordingListener listener : subscriptions) {
      final @Nullable HangRecordingRequest request = listener.onHangStarted();
      if (request != null && request.shouldRecord()) {
        listeners.add(listener);
        if (request.shouldPersist()) {
          persist = true;
        }
      }
    }
    final @NotNull HangRecorder recorder =
        new HangRecorder(
            collectors,
            listeners,
            logger,
            clock,
            startTimeMs,
            startTimestampMs,
            samplingDeadline,
            persist);
    if (persist) {
      recorder.clearStores();
    }
    return recorder;
  }

  /** Whether a listener asked for the record of this hang. */
  boolean isRecording() {
    return !listeners.isEmpty();
  }

  /**
   * Samples each collector one time, until the sampling deadline has passed. A store error stops
   * the persistence of this hang.
   */
  void sample() {
    // Stop sampling at the deadline instead of rotating out samples: the early ones show how the
    // hang began.
    if (!isRecording() || samplingDeadline.hasPassed()) {
      return;
    }
    final @NotNull Timestamp now = clock.now();
    for (final @NotNull HangCollectorSetup<?> setup : collectors) {
      try {
        sample(setup, now, record, persist);
      } catch (IOException e) {
        stopPersisting(e);
      }
    }
  }

  /** The listeners that asked for the record of this hang. */
  @NotNull
  List<HangRecordingListener> getListeners() {
    return listeners;
  }

  /** Builds the record of this hang. */
  @NotNull
  HangRecord end(final long endTimeMs) {
    return record.setDurationMs(endTimeMs - startTimeMs).build();
  }

  private void clearStores() {
    for (final @NotNull HangCollectorSetup<?> setup : collectors) {
      final @Nullable HangSampleStore<?> store = setup.store;
      if (store == null) {
        continue;
      }
      try {
        store.clear();
      } catch (IOException e) {
        stopPersisting(e);
        return;
      }
    }
  }

  private static <T> void sample(
      final @NotNull HangCollectorSetup<T> setup,
      final @NotNull Timestamp now,
      final @NotNull HangRecord.Builder record,
      final boolean persist)
      throws IOException {
    final @Nullable T sample = setup.collector.sample(now);
    if (sample == null) {
      return;
    }
    setup.writer.write(sample, record);
    if (persist && setup.store != null) {
      setup.store.add(sample);
    }
  }

  private void stopPersisting(final @NotNull IOException e) {
    persist = false;
    logger.log(SentryLevel.WARNING, "Failed to write to a hang sample store", e);
  }
}
