package io.sentry.android.core.hang;

import io.sentry.IDebugManager;
import io.sentry.time.MonotonicTicker;
import java.util.concurrent.TimeUnit;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Reports {@link HangSignal.Change.Type#SUSPICIOUS} when a probe posted to the watched thread did
 * not run for more than the suspicious threshold, and {@link HangSignal.Change.Type#IDLE} when it
 * ran. The watched thread is the thread that the {@link ThreadPoster} posts to.
 *
 * <p>Only the probe runs on the watched thread. Everything else runs on the thread that calls
 * {@link #check(long)}, which posts the probe again each time.
 *
 * <p>A hang starts at the last run of the probe. The watched thread can block at any time up to one
 * check after that run, so the duration of a hang can be up to one polling interval too long.
 */
@ApiStatus.Internal
public final class ThreadHangSignal implements HangSignal {

  private final @NotNull IDebugManager debugManager;
  private final @NotNull ThreadPoster poster;
  private final long suspiciousThresholdMs;

  // The origin of the ticker is arbitrary, so 0 cannot mean "never ran".
  private volatile long probeRunMs = Long.MIN_VALUE;

  private final @NotNull Runnable probe;

  private long probeFloorMs;
  private boolean suspicious;
  private long suspiciousSinceMs;

  /**
   * Creates a signal that watches the thread of the poster.
   *
   * @param ticker the ticker of the probe times; it must be the one of the {@code nowMs} values
   *     that this signal gets
   */
  public ThreadHangSignal(
      final @NotNull MonotonicTicker ticker,
      final @NotNull IDebugManager debugManager,
      final @NotNull ThreadPoster poster,
      final long suspiciousThresholdMs) {
    this.debugManager = debugManager;
    this.poster = poster;
    this.suspiciousThresholdMs = suspiciousThresholdMs;
    this.probe = () -> probeRunMs = TimeUnit.NANOSECONDS.toMillis(ticker.tickNanos());
  }

  @Override
  public void start(final long nowMs) {
    suspicious = false;
    // The probe may not have run since the last stop, so its time would read as a hang.
    probeFloorMs = nowMs;
  }

  @Override
  public void stop() {
    poster.remove(probe);
    suspicious = false;
  }

  @Override
  public void close() {
    stop();
  }

  @Override
  public @Nullable Change check(final long nowMs) {
    final @Nullable Change change = detectChange(nowMs);
    poster.remove(probe);
    poster.post(probe);
    return change;
  }

  private @Nullable Change detectChange(final long nowMs) {
    // A breakpoint is not a hang.
    if (debugManager.isDebuggerConnected()) {
      probeFloorMs = nowMs;
      if (suspicious) {
        suspicious = false;
        return Change.canceled();
      }
      return null;
    }

    final long lastProbeMs = Math.max(probeRunMs, probeFloorMs);
    if (suspicious) {
      if (lastProbeMs > suspiciousSinceMs) {
        suspicious = false;
        return Change.idle(lastProbeMs);
      }
    } else if (nowMs - lastProbeMs > suspiciousThresholdMs) {
      suspicious = true;
      suspiciousSinceMs = lastProbeMs;
      return Change.suspicious(lastProbeMs);
    }
    return null;
  }
}
