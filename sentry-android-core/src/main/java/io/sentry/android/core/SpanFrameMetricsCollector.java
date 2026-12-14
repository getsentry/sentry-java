package io.sentry.android.core;

import io.sentry.DateUtils;
import io.sentry.IPerformanceContinuousCollector;
import io.sentry.ISentryLifecycleToken;
import io.sentry.ISpan;
import io.sentry.ITransaction;
import io.sentry.NoOpSpan;
import io.sentry.NoOpTransaction;
import io.sentry.SentryDate;
import io.sentry.SentryNanotimeDate;
import io.sentry.SpanDataConvention;
import io.sentry.android.core.internal.util.SentryFrameMetricsCollector;
import io.sentry.protocol.MeasurementValue;
import io.sentry.util.AutoClosableReentrantLock;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@ApiStatus.Internal
public final class SpanFrameMetricsCollector
    implements IPerformanceContinuousCollector,
        SentryFrameMetricsCollector.FrameMetricsCollectorListener {

  // 30s span duration at 120fps = 3600 frames
  // this is just an upper limit for frames.size, ensuring that the buffer does not
  // grow indefinitely in case of a long running span
  private static final int MAX_FRAMES_COUNT = 3600;
  private static final long ONE_SECOND_NANOS = TimeUnit.SECONDS.toNanos(1);
  private static final SentryNanotimeDate EMPTY_NANO_TIME = new SentryNanotimeDate(0, 0);

  private final boolean enabled;
  final @NotNull AutoClosableReentrantLock lock = new AutoClosableReentrantLock();
  private final @NotNull SentryFrameMetricsCollector frameMetricsCollector;

  private volatile @Nullable String listenerId;

  // all running spans, sorted by span start nano time
  private final @NotNull SortedSet<ISpan> runningSpans =
      new TreeSet<>(
          (o1, o2) -> {
            if (o1 == o2) {
              return 0;
            }
            int timeDiff = o1.getStartDate().compareTo(o2.getStartDate());
            if (timeDiff != 0) {
              return timeDiff;
            }
            // TreeSet uses compareTo to check for duplicates, so ensure that
            // two non-equal spans with the same start date are not considered equal
            return o1.getSpanContext()
                .getSpanId()
                .toString()
                .compareTo(o2.getSpanContext().getSpanId().toString());
          });

  // Leaf lock guarding `frames` only; never held across SDK, span, or listener calls.
  private final @NotNull AutoClosableReentrantLock framesLock = new AutoClosableReentrantLock();
  // All collected slow/frozen frames, sorted by frame end time. Guarded by `framesLock`.
  private final @NotNull FrameBuffer frames = new FrameBuffer();

  // assume 60fps until we get a value reported by the system
  private volatile long lastKnownFrameDurationNanos = 16_666_666L;

  public SpanFrameMetricsCollector(
      final @NotNull SentryAndroidOptions options,
      final @NotNull SentryFrameMetricsCollector frameMetricsCollector) {
    this.frameMetricsCollector = frameMetricsCollector;

    enabled = options.isEnablePerformanceV2() && options.isEnableFramesTracking();
    if (enabled && options.isTracingEnabled()) {
      // Start the frame metrics thread now, so it's ready before the first activity's first frame.
      frameMetricsCollector.prepare();
    }
  }

  @Override
  public void onSpanStarted(final @NotNull ISpan span) {
    if (!enabled) {
      return;
    }
    if (span instanceof NoOpSpan) {
      return;
    }
    if (span instanceof NoOpTransaction) {
      return;
    }

    try (final @NotNull ISentryLifecycleToken ignored = lock.acquire()) {
      runningSpans.add(span);

      if (listenerId == null) {
        listenerId = frameMetricsCollector.startCollection(this);
      }
    }
  }

  @Override
  public void onSpanFinished(final @NotNull ISpan span) {
    if (!enabled) {
      return;
    }

    if (span instanceof NoOpSpan) {
      return;
    }

    if (span instanceof NoOpTransaction) {
      return;
    }

    // ignore span if onSpanStarted was never called for it
    try (final @NotNull ISentryLifecycleToken ignored = lock.acquire()) {
      if (!runningSpans.contains(span)) {
        return;
      }
    }

    captureFrameMetrics(span);

    try (final @NotNull ISentryLifecycleToken ignored = lock.acquire()) {
      if (runningSpans.isEmpty()) {
        clear();
      } else {
        // otherwise only remove old/irrelevant frames
        final @NotNull ISpan oldestSpan = runningSpans.first();
        final long oldestSpanStartNanos = toNanoTime(oldestSpan.getStartDate());
        try (final @NotNull ISentryLifecycleToken ignored2 = framesLock.acquire()) {
          frames.removeBefore(oldestSpanStartNanos);
        }
      }
    }
  }

  private void captureFrameMetrics(@NotNull final ISpan span) {
    // TODO lock still required?
    try (final @NotNull ISentryLifecycleToken ignored = lock.acquire()) {
      boolean removed = runningSpans.remove(span);
      if (!removed) {
        return;
      }

      final @Nullable SentryDate spanFinishDate = span.getFinishDate();
      if (spanFinishDate == null) {
        return;
      }

      final long spanStartNanos = toNanoTime(span.getStartDate());
      final long spanEndNanos = toNanoTime(spanFinishDate);
      final long spanDurationNanos = spanEndNanos - spanStartNanos;
      if (spanDurationNanos <= 0) {
        return;
      }

      final @NotNull SentryFrameMetrics frameMetrics = new SentryFrameMetrics();

      long frameDurationNanos = lastKnownFrameDurationNanos;
      try (final @NotNull ISentryLifecycleToken ignored2 = framesLock.acquire()) {
        frameDurationNanos =
            frames.collectInto(
                spanStartNanos, spanEndNanos, spanDurationNanos, frameMetrics, frameDurationNanos);
      }

      int totalFrameCount = frameMetrics.getSlowFrozenFrameCount();

      final long nextScheduledFrameNanos = frameMetricsCollector.getLastKnownFrameStartTimeNanos();
      // nextScheduledFrameNanos might be -1 if no frames have been scheduled for drawing yet
      // e.g. can happen during early app start
      if (nextScheduledFrameNanos != -1) {
        totalFrameCount +=
            addPendingFrameDelay(
                frameMetrics, frameDurationNanos, spanEndNanos, nextScheduledFrameNanos);
        totalFrameCount +=
            interpolateFrameCount(frameMetrics, frameDurationNanos, spanDurationNanos);
      }
      final long frameDelayNanos =
          frameMetrics.getSlowFrameDelayNanos() + frameMetrics.getFrozenFrameDelayNanos();
      final double frameDelayInSeconds = frameDelayNanos / 1e9d;

      span.setData(SpanDataConvention.FRAMES_TOTAL, totalFrameCount);
      span.setData(SpanDataConvention.FRAMES_SLOW, frameMetrics.getSlowFrameCount());
      span.setData(SpanDataConvention.FRAMES_FROZEN, frameMetrics.getFrozenFrameCount());
      span.setData(SpanDataConvention.FRAMES_DELAY, frameDelayInSeconds);

      if (span instanceof ITransaction) {
        span.setMeasurement(MeasurementValue.KEY_FRAMES_TOTAL, totalFrameCount);
        span.setMeasurement(MeasurementValue.KEY_FRAMES_SLOW, frameMetrics.getSlowFrameCount());
        span.setMeasurement(MeasurementValue.KEY_FRAMES_FROZEN, frameMetrics.getFrozenFrameCount());
        span.setMeasurement(MeasurementValue.KEY_FRAMES_DELAY, frameDelayInSeconds);
      }
    }
  }

  @Override
  public void clear() {
    try (final @NotNull ISentryLifecycleToken ignored = lock.acquire()) {
      if (listenerId != null) {
        frameMetricsCollector.stopCollection(listenerId);
        listenerId = null;
      }
      try (final @NotNull ISentryLifecycleToken ignored2 = framesLock.acquire()) {
        frames.clear();
      }
      runningSpans.clear();
    }
  }

  @Override
  public void onFrameMetricCollected(
      long frameStartNanos,
      long frameEndNanos,
      long durationNanos,
      long delayNanos,
      boolean isSlow,
      boolean isFrozen,
      float refreshRate) {

    final long expectedFrameDurationNanos =
        (long) ((double) ONE_SECOND_NANOS / (double) refreshRate);
    lastKnownFrameDurationNanos = expectedFrameDurationNanos;

    if (!isSlow && !isFrozen) {
      return;
    }

    try (final @NotNull ISentryLifecycleToken ignored = framesLock.acquire()) {
      frames.add(
          frameStartNanos,
          frameEndNanos,
          durationNanos,
          delayNanos,
          isSlow,
          isFrozen,
          expectedFrameDurationNanos);
    }
  }

  private static int interpolateFrameCount(
      final @NotNull SentryFrameMetrics frameMetrics,
      final long frameDurationNanos,
      final long spanDurationNanos) {
    // if there are no content changes on Android, also no new frame metrics are provided by the
    // system
    // in order to match the span duration with the total frame count,
    // we simply interpolate the total number of frames based on the span duration
    // this way the data is more sound and we also match the output of the cocoa SDK
    final long frameMetricsDurationNanos = frameMetrics.getTotalDurationNanos();
    final long nonRenderedDuration = spanDurationNanos - frameMetricsDurationNanos;
    if (nonRenderedDuration > 0) {
      return (int) Math.ceil((double) nonRenderedDuration / frameDurationNanos);
    }
    return 0;
  }

  private static int addPendingFrameDelay(
      @NotNull final SentryFrameMetrics frameMetrics,
      final long frameDurationNanos,
      final long spanEndNanos,
      final long nextScheduledFrameNanos) {
    final long pendingDurationNanos = Math.max(0, spanEndNanos - nextScheduledFrameNanos);
    final boolean isSlow =
        SentryFrameMetricsCollector.isSlow(pendingDurationNanos, frameDurationNanos);
    if (isSlow) {
      // add a single slow/frozen frame
      final boolean isFrozen = SentryFrameMetricsCollector.isFrozen(pendingDurationNanos);
      final long pendingDelayNanos = Math.max(0, pendingDurationNanos - frameDurationNanos);
      frameMetrics.addFrame(pendingDurationNanos, pendingDelayNanos, true, isFrozen);
      return 1;
    }
    return 0;
  }

  /**
   * Because {@link SentryNanotimeDate#nanoTimestamp()} only gives you millisecond precision, but
   * diff does ¯\_(ツ)_/¯
   *
   * @param date the input date
   * @return a non-unix timestamp in nano precision, similar to {@link System#nanoTime()}.
   */
  private static long toNanoTime(final @NotNull SentryDate date) {
    // SentryNanotimeDate nanotime is based on System.nanotime(), like EMPTY_NANO_TIME,
    // thus diff will simply return the System.nanotime() value of date
    if (date instanceof SentryNanotimeDate) {
      return date.diff(EMPTY_NANO_TIME);
    }

    // e.g. SentryLongDate is unix time based - upscaled to nanos,
    // we need to project it back to System.nanotime() format
    long nowUnixInNanos = DateUtils.millisToNanos(System.currentTimeMillis());
    long shiftInNanos = nowUnixInNanos - date.nanoTimestamp();
    return System.nanoTime() - shiftInNanos;
  }

  /**
   * Ring buffer of slow/frozen frames sorted by {@code endNanos}. All access must be guarded by
   * {@link #framesLock}.
   */
  private static final class FrameBuffer {
    private static final int INITIAL_CAPACITY = 64;
    private static final @NotNull Frame[] EMPTY = new Frame[0];

    private @NotNull Frame[] buffer = EMPTY;
    private int head = 0;
    private int size = 0;

    void add(
        final long startNanos,
        final long endNanos,
        final long durationNanos,
        final long delayNanos,
        final boolean isSlow,
        final boolean isFrozen,
        final long expectedDurationNanos) {
      if (size >= MAX_FRAMES_COUNT) {
        return;
      }

      if (size > 0) {
        final int cap = buffer.length;
        int lastIdx = head + size - 1;
        if (lastIdx >= cap) {
          lastIdx -= cap;
        }
        final @Nullable Frame last = buffer[lastIdx];
        if (last != null) {
          if (endNanos == last.endNanos) {
            return;
          }
          if (endNanos < last.endNanos) {
            insertSorted(
                new Frame(
                    startNanos,
                    endNanos,
                    durationNanos,
                    delayNanos,
                    isSlow,
                    isFrozen,
                    expectedDurationNanos));
            return;
          }
        }
      }

      if (size == buffer.length) {
        grow();
      }
      final int cap = buffer.length;
      int tail = head + size;
      if (tail >= cap) {
        tail -= cap;
      }
      buffer[tail] =
          new Frame(
              startNanos,
              endNanos,
              durationNanos,
              delayNanos,
              isSlow,
              isFrozen,
              expectedDurationNanos);
      size++;
    }

    private void insertSorted(final @NotNull Frame frame) {
      final int lo = lowerBound(frame.endNanos);
      final int cap = buffer.length;
      if (lo < size) {
        int idx = head + lo;
        if (idx >= cap) {
          idx -= cap;
        }
        final @Nullable Frame existing = buffer[idx];
        if (existing != null && existing.endNanos == frame.endNanos) {
          return;
        }
      }
      if (size == cap) {
        grow();
      }
      final int newCap = buffer.length;
      for (int i = size; i > lo; i--) {
        int dst = head + i;
        if (dst >= newCap) {
          dst -= newCap;
        }
        int src = head + i - 1;
        if (src >= newCap) {
          src -= newCap;
        }
        buffer[dst] = buffer[src];
      }
      int pos = head + lo;
      if (pos >= newCap) {
        pos -= newCap;
      }
      buffer[pos] = frame;
      size++;
    }

    private void grow() {
      final int oldCap = buffer.length;
      final int newCap = oldCap == 0 ? INITIAL_CAPACITY : Math.min(oldCap * 2, MAX_FRAMES_COUNT);
      final @NotNull Frame[] newBuf = new Frame[newCap];
      if (size > 0) {
        final int firstPart = Math.min(size, oldCap - head);
        System.arraycopy(buffer, head, newBuf, 0, firstPart);
        final int secondPart = size - firstPart;
        if (secondPart > 0) {
          System.arraycopy(buffer, 0, newBuf, firstPart, secondPart);
        }
      }
      buffer = newBuf;
      head = 0;
    }

    void removeBefore(final long cutoffNanos) {
      final int cap = buffer.length;
      while (size > 0) {
        final @Nullable Frame first = buffer[head];
        if (first != null && first.endNanos >= cutoffNanos) {
          break;
        }
        buffer[head] = null;
        if (++head == cap) {
          head = 0;
        }
        size--;
      }
    }

    void clear() {
      final int cap = buffer.length;
      for (int i = 0; i < size; i++) {
        int idx = head + i;
        if (idx >= cap) {
          idx -= cap;
        }
        buffer[idx] = null;
      }
      head = 0;
      size = 0;
    }

    /** First logical index in [0, size) whose frame has {@code endNanos >= targetEndNanos}. */
    private int lowerBound(final long targetEndNanos) {
      final int cap = buffer.length;
      int lo = 0;
      int hi = size;
      while (lo < hi) {
        final int mid = (lo + hi) >>> 1;
        int idx = head + mid;
        if (idx >= cap) {
          idx -= cap;
        }
        final @Nullable Frame frame = buffer[idx];
        if (frame == null || frame.endNanos < targetEndNanos) {
          lo = mid + 1;
        } else {
          hi = mid;
        }
      }
      return lo;
    }

    long collectInto(
        final long spanStartNanos,
        final long spanEndNanos,
        final long spanDurationNanos,
        final @NotNull SentryFrameMetrics frameMetrics,
        long frameDurationNanos) {
      if (size == 0) {
        return frameDurationNanos;
      }

      final int cap = buffer.length;
      final int lo = lowerBound(spanStartNanos);

      for (int i = lo; i < size; i++) {
        int idx = head + i;
        if (idx >= cap) {
          idx -= cap;
        }
        final @Nullable Frame frame = buffer[idx];
        if (frame == null) {
          continue;
        }

        if (frame.startNanos > spanEndNanos) {
          break;
        }

        if (frame.startNanos >= spanStartNanos && frame.endNanos <= spanEndNanos) {
          // if the frame is contained within the span, add it 1:1 to the span metrics
          frameMetrics.addFrame(
              frame.durationNanos, frame.delayNanos, frame.isSlow, frame.isFrozen);
        } else if ((spanStartNanos > frame.startNanos && spanStartNanos < frame.endNanos)
            || (spanEndNanos > frame.startNanos && spanEndNanos < frame.endNanos)) {
          // span start or end are within frame
          // calculate the intersection
          final long durationBeforeSpan = Math.max(0, spanStartNanos - frame.startNanos);
          final long delayBeforeSpan =
              Math.max(0, durationBeforeSpan - frame.expectedDurationNanos);
          final long delayWithinSpan =
              Math.min(frame.delayNanos - delayBeforeSpan, spanDurationNanos);

          final long frameStart = Math.max(spanStartNanos, frame.startNanos);
          final long frameEnd = Math.min(spanEndNanos, frame.endNanos);
          final long frameDuration = frameEnd - frameStart;
          frameMetrics.addFrame(
              frameDuration,
              delayWithinSpan,
              SentryFrameMetricsCollector.isSlow(frameDuration, frame.expectedDurationNanos),
              SentryFrameMetricsCollector.isFrozen(frameDuration));
        }

        frameDurationNanos = frame.expectedDurationNanos;
      }

      return frameDurationNanos;
    }
  }

  private static final class Frame {
    private final long startNanos;
    private final long endNanos;
    private final long durationNanos;
    private final long delayNanos;
    private final boolean isSlow;
    private final boolean isFrozen;
    private final long expectedDurationNanos;

    Frame(
        final long startNanos,
        final long endNanos,
        final long durationNanos,
        final long delayNanos,
        final boolean isSlow,
        final boolean isFrozen,
        final long expectedFrameDurationNanos) {
      this.startNanos = startNanos;
      this.endNanos = endNanos;
      this.durationNanos = durationNanos;
      this.delayNanos = delayNanos;
      this.isSlow = isSlow;
      this.isFrozen = isFrozen;
      this.expectedDurationNanos = expectedFrameDurationNanos;
    }
  }
}
