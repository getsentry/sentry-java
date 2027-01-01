package io.sentry.android.core;

import org.jetbrains.annotations.ApiStatus;

@ApiStatus.Internal
final class SentryFrameMetrics {

  private int slowFrameCount;
  private int frozenFrameCount;

  private long slowFrameDelayNanos;
  private long frozenFrameDelayNanos;

  private long totalDurationNanos;

  public void addFrame(
      final long durationNanos,
      final long delayNanos,
      final boolean isSlow,
      final boolean isFrozen) {
    totalDurationNanos += durationNanos;
    if (isFrozen) {
      frozenFrameDelayNanos += delayNanos;
      frozenFrameCount += 1;
    } else if (isSlow) {
      slowFrameDelayNanos += delayNanos;
      slowFrameCount += 1;
    }
  }

  public int getSlowFrameCount() {
    return slowFrameCount;
  }

  public int getFrozenFrameCount() {
    return frozenFrameCount;
  }

  public long getSlowFrameDelayNanos() {
    return slowFrameDelayNanos;
  }

  public long getFrozenFrameDelayNanos() {
    return frozenFrameDelayNanos;
  }

  /** Returns the sum of the slow and frozen frames. */
  public int getSlowFrozenFrameCount() {
    return slowFrameCount + frozenFrameCount;
  }

  public long getTotalDurationNanos() {
    return totalDurationNanos;
  }
}
