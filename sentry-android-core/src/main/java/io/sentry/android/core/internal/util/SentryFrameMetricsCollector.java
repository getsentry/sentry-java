package io.sentry.android.core.internal.util;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.Choreographer;
import android.view.FrameMetrics;
import android.view.Window;
import androidx.annotation.RequiresApi;
import io.sentry.ILogger;
import io.sentry.ISentryLifecycleToken;
import io.sentry.SentryLevel;
import io.sentry.SentryOptions;
import io.sentry.SentryUUID;
import io.sentry.android.core.BuildInfoProvider;
import io.sentry.android.core.ContextUtils;
import io.sentry.android.core.SentryFramesDelayResult;
import io.sentry.util.AutoClosableReentrantLock;
import io.sentry.util.Objects;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.VisibleForTesting;

@ApiStatus.Internal
public final class SentryFrameMetricsCollector implements Application.ActivityLifecycleCallbacks {
  private static final long oneSecondInNanos = TimeUnit.SECONDS.toNanos(1);
  private static final long frozenFrameThresholdNanos = TimeUnit.MILLISECONDS.toNanos(700);
  private static final int MAX_FRAMES_COUNT = 3600;
  private static final long MAX_FRAME_AGE_NANOS = 5L * 60 * 1_000_000_000L; // 5 minutes

  private final @NotNull BuildInfoProvider buildInfoProvider;
  private final @NotNull Set<Window> trackedWindows = new CopyOnWriteArraySet<>();

  private final @NotNull ILogger logger;
  private volatile @Nullable Handler handler;
  private volatile boolean handlerThreadStarted = false;
  private final @NotNull AutoClosableReentrantLock handlerLock = new AutoClosableReentrantLock();
  // volatile: read from the HandlerThread in onHandlerReady while set on the main thread
  private volatile @Nullable WeakReference<Window> currentWindow;
  private final @NotNull Map<String, FrameMetricsCollectorListener> listenerMap =
      new ConcurrentHashMap<>();
  private boolean isAvailable = false;
  private final WindowFrameMetricsManager windowFrameMetricsManager;

  private @Nullable Window.OnFrameMetricsAvailableListener frameMetricsAvailableListener;
  private volatile @Nullable Choreographer choreographer;
  private volatile @Nullable Field choreographerLastFrameTimeField;
  private long lastFrameStartNanos = 0;
  private long lastFrameEndNanos = 0;

  // Leaf lock guarding delayedFrames only; never held across SDK or listener calls.
  private final @NotNull AutoClosableReentrantLock delayedFramesLock =
      new AutoClosableReentrantLock();
  // Frame buffer for getFramesDelay queries, sorted monotonically by frame end time.
  private final @NotNull DelayedFramesBuffer delayedFrames = new DelayedFramesBuffer();

  @SuppressLint("NewApi")
  public SentryFrameMetricsCollector(
      final @NotNull Context context,
      final @NotNull SentryOptions options,
      final @NotNull BuildInfoProvider buildInfoProvider) {
    this(context, options, buildInfoProvider, new WindowFrameMetricsManager() {});
  }

  @SuppressLint("NewApi")
  public SentryFrameMetricsCollector(
      final @NotNull Context context,
      final @NotNull ILogger logger,
      final @NotNull BuildInfoProvider buildInfoProvider) {
    this(context, logger, buildInfoProvider, new WindowFrameMetricsManager() {});
  }

  @SuppressLint({"NewApi", "DiscouragedPrivateApi"})
  public SentryFrameMetricsCollector(
      final @NotNull Context context,
      final @NotNull SentryOptions options,
      final @NotNull BuildInfoProvider buildInfoProvider,
      final @NotNull WindowFrameMetricsManager windowFrameMetricsManager) {
    this(context, options.getLogger(), buildInfoProvider, windowFrameMetricsManager);
  }

  @SuppressWarnings("deprecation")
  @SuppressLint({"NewApi", "PrivateApi", "DiscouragedPrivateApi"})
  public SentryFrameMetricsCollector(
      final @NotNull Context context,
      final @NotNull ILogger logger,
      final @NotNull BuildInfoProvider buildInfoProvider,
      final @NotNull WindowFrameMetricsManager windowFrameMetricsManager) {
    final @NotNull Context appContext =
        Objects.requireNonNull(
            ContextUtils.getApplicationContext(context), "The context is required");
    this.logger = Objects.requireNonNull(logger, "Logger is required");
    this.buildInfoProvider =
        Objects.requireNonNull(buildInfoProvider, "BuildInfoProvider is required");
    this.windowFrameMetricsManager =
        Objects.requireNonNull(windowFrameMetricsManager, "WindowFrameMetricsManager is required");

    // registerActivityLifecycleCallbacks is only available if Context is an AppContext
    if (!(appContext instanceof Application)) {
      return;
    }
    // FrameMetrics api is only available since sdk version N
    if (buildInfoProvider.getSdkInfoVersion() < Build.VERSION_CODES.N) {
      return;
    }
    isAvailable = true;

    // The frame metrics HandlerThread is started by prepare() or the first startCollection() call,
    // and never waited on: see ensureHandlerThreadStarted().

    // We have to register the lifecycle callback, even if no profile is started, otherwise when we
    // start a profile, we wouldn't have the current activity and couldn't get the frameMetrics.
    ((Application) appContext).registerActivityLifecycleCallbacks(this);

    // Most considerations regarding timestamps of frames are inspired from JankStats library:
    // https://cs.android.com/androidx/platform/frameworks/support/+/androidx-main:metrics/metrics-performance/src/main/java/androidx/metrics/performance/JankStatsApi24Impl.kt

    // The Choreographer instance should be initialized asynchronously on the main thread to avoid
    // reflection during SDK init.
    new Handler(Looper.getMainLooper())
        .post(
            () -> {
              try {
                choreographer = Choreographer.getInstance();
              } catch (Throwable e) {
                logger.log(
                    SentryLevel.ERROR,
                    "Error retrieving Choreographer instance. Slow and frozen frames will not be reported.",
                    e);
              }

              // Let's get the last frame timestamp from the choreographer private field
              try {
                choreographerLastFrameTimeField =
                    Choreographer.class.getDeclaredField("mLastFrameTimeNanos");
                choreographerLastFrameTimeField.setAccessible(true);
              } catch (NoSuchFieldException e) {
                logger.log(
                    SentryLevel.ERROR,
                    "Unable to get the frame timestamp from the choreographer: ",
                    e);
              }
            });

    frameMetricsAvailableListener =
        (window, frameMetrics, dropCountSinceLastInvocation) -> {
          final long now = System.nanoTime();
          final float refreshRate =
              buildInfoProvider.getSdkInfoVersion() >= Build.VERSION_CODES.R
                  ? window.getContext().getDisplay().getRefreshRate()
                  : window.getWindowManager().getDefaultDisplay().getRefreshRate();

          final long expectedFrameDuration = (long) (oneSecondInNanos / refreshRate);

          final long cpuDuration = getFrameCpuDuration(frameMetrics);

          // if totalDurationNanos is smaller than expectedFrameTimeNanos,
          // it means that the frame was drawn within it's time budget, thus 0 delay
          final long delayNanos = Math.max(0, cpuDuration - expectedFrameDuration);

          long startTime = getFrameStartTimestamp(frameMetrics);
          // If we couldn't get the timestamp through FrameMetrics or reflection, we use the current
          // time.
          if (startTime < 0) {
            startTime = now - cpuDuration;
          }
          // Let's "adjust" the start time of a frame to be after the end of the previous frame
          startTime = Math.max(startTime, lastFrameEndNanos);
          // Let's avoid emitting duplicates (start time equals to last start time)
          if (startTime == lastFrameStartNanos) {
            return;
          }
          lastFrameStartNanos = startTime;
          lastFrameEndNanos = startTime + cpuDuration;

          // Most frames take just a few nanoseconds longer than the optimal calculated
          // duration.
          // Therefore we subtract one, because otherwise almost all frames would be slow.
          final boolean isSlow =
              isSlow(cpuDuration, (long) ((float) oneSecondInNanos / (refreshRate - 1.0f)));
          final boolean isFrozen = isSlow && isFrozen(cpuDuration);

          final long frameStartTime = startTime;

          // store frames with delay for getFramesDelay queries
          if (delayNanos > 0) {
            final long cutoff = lastFrameEndNanos - MAX_FRAME_AGE_NANOS;
            try (final @NotNull ISentryLifecycleToken ignored = delayedFramesLock.acquire()) {
              delayedFrames.pruneAndAdd(frameStartTime, lastFrameEndNanos, delayNanos, cutoff);
            }
          }

          for (FrameMetricsCollectorListener l : listenerMap.values()) {
            l.onFrameMetricCollected(
                startTime,
                lastFrameEndNanos,
                cpuDuration,
                delayNanos,
                isSlow,
                isFrozen,
                refreshRate);
          }
        };
  }

  public static boolean isFrozen(long frameDuration) {
    return frameDuration > frozenFrameThresholdNanos;
  }

  public static boolean isSlow(long frameDuration, final long expectedFrameDuration) {
    return frameDuration > expectedFrameDuration;
  }

  /**
   * Return the frame start timestamp. On API 26+, this value is read directly from {@link
   * FrameMetrics}; older APIs use the reflected Choreographer timestamp.
   */
  @SuppressLint("NewApi")
  private long getFrameStartTimestamp(final @NotNull FrameMetrics frameMetrics) {

    if (buildInfoProvider.getSdkInfoVersion() >= Build.VERSION_CODES.O) {
      return frameMetrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP);
    }

    return getLastKnownFrameStartTimeNanos();
  }

  /**
   * Return time spent on the main thread (cpu) for frame creation. It doesn't consider time spent
   * on the render thread (gpu).
   */
  @RequiresApi(api = Build.VERSION_CODES.N)
  private long getFrameCpuDuration(final @NotNull FrameMetrics frameMetrics) {
    // Inspired by JankStats
    // https://cs.android.com/androidx/platform/frameworks/support/+/androidx-main:metrics/metrics-performance/src/main/java/androidx/metrics/performance/JankStatsApi24Impl.kt;l=74-79;drc=1de6215c6bd9e887e3d94556e9ac55cfb7b8c797
    return frameMetrics.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION)
        + frameMetrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION)
        + frameMetrics.getMetric(FrameMetrics.ANIMATION_DURATION)
        + frameMetrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)
        + frameMetrics.getMetric(FrameMetrics.DRAW_DURATION)
        + frameMetrics.getMetric(FrameMetrics.SYNC_DURATION);
  }

  // addOnFrameMetricsAvailableListener internally calls Activity.getWindow().getDecorView(),
  //  which cannot be called before setContentView. That's why we call it in onActivityStarted()
  @Override
  public void onActivityCreated(@NotNull Activity activity, @Nullable Bundle savedInstanceState) {}

  @Override
  public void onActivityStarted(@NotNull Activity activity) {
    setCurrentWindow(activity.getWindow());
  }

  @Override
  public void onActivityResumed(@NotNull Activity activity) {}

  @Override
  public void onActivityPaused(@NotNull Activity activity) {}

  @Override
  @SuppressWarnings("ReferenceEquality")
  public void onActivityStopped(@NotNull Activity activity) {
    stopTrackingWindow(activity.getWindow());
    if (currentWindow != null && currentWindow.get() == activity.getWindow()) {
      currentWindow = null;
    }
  }

  @Override
  public void onActivitySaveInstanceState(@NotNull Activity activity, @NotNull Bundle outState) {}

  @Override
  public void onActivityDestroyed(@NotNull Activity activity) {}

  public @Nullable String startCollection(final @NotNull FrameMetricsCollectorListener listener) {
    if (!isAvailable) {
      return null;
    }
    ensureHandlerThreadStarted();
    final String uid = SentryUUID.generateSentryId();
    listenerMap.put(uid, listener);
    trackCurrentWindow();
    return uid;
  }

  /**
   * Starts the background HandlerThread ahead of the first {@link #startCollection} call, so its
   * looper is ready by the time the first frame is drawn. Does not block.
   */
  public void prepare() {
    if (isAvailable) {
      ensureHandlerThreadStarted();
    }
  }

  /**
   * Starts the background HandlerThread used to receive frame metrics without waiting for it: the
   * handler is created on the new thread in {@link HandlerThread#onLooperPrepared()}. Calling
   * {@link HandlerThread#getLooper()} here would block the caller (the main thread) until the new
   * thread is scheduled, which takes hundreds of ms on a busy device.
   */
  private void ensureHandlerThreadStarted() {
    if (handlerThreadStarted) {
      return;
    }
    try (final @NotNull ISentryLifecycleToken ignored = handlerLock.acquire()) {
      if (handlerThreadStarted) {
        return;
      }
      handlerThreadStarted = true;
      final HandlerThread handlerThread =
          new HandlerThread("io.sentry.android.core.internal.util.SentryFrameMetricsCollector") {
            @Override
            protected void onLooperPrepared() {
              onHandlerReady(new Handler(getLooper()));
            }
          };
      handlerThread.setUncaughtExceptionHandler(
          (thread, e) -> logger.log(SentryLevel.ERROR, "Error during frames measurements.", e));
      handlerThread.start();
    }
  }

  @VisibleForTesting
  void onHandlerReady(final @NotNull Handler handler) {
    this.handler = handler;
    // startCollection() or an activity start may have happened before the handler existed, in
    // which case trackCurrentWindow() skipped attaching the listener
    trackCurrentWindow();
  }

  public void stopCollection(final @Nullable String listenerId) {
    if (!isAvailable) {
      return;
    }
    if (listenerId != null) {
      listenerMap.remove(listenerId);
    }
    // read the volatile field once: onActivityStopped may null it concurrently
    final @Nullable WeakReference<Window> windowRef = currentWindow;
    final @Nullable Window window = windowRef != null ? windowRef.get() : null;
    if (window != null && listenerMap.isEmpty()) {
      stopTrackingWindow(window);
    }
  }

  @SuppressLint("NewApi")
  private void stopTrackingWindow(final @NotNull Window window) {
    new Handler(Looper.getMainLooper())
        .post(
            () -> {
              try {
                // Re-check if we should still remove the listener for this window
                // in case trackCurrentWindow was called in the meantime
                if (trackedWindows.remove(window)) {
                  windowFrameMetricsManager.removeOnFrameMetricsAvailableListener(
                      window, frameMetricsAvailableListener);
                }
              } catch (Throwable e) {
                logger.log(SentryLevel.ERROR, "Failed to remove frameMetricsAvailableListener", e);
              }
            });
  }

  @SuppressWarnings("ReferenceEquality")
  private void setCurrentWindow(final @NotNull Window window) {
    if (currentWindow != null && currentWindow.get() == window) {
      return;
    }
    currentWindow = new WeakReference<>(window);
    trackCurrentWindow();
  }

  @SuppressLint("NewApi")
  private void trackCurrentWindow() {
    // read the volatile field once: onActivityStopped may null it concurrently
    final @Nullable WeakReference<Window> windowRef = currentWindow;
    final @Nullable Window window = windowRef != null ? windowRef.get() : null;
    if (window == null || !isAvailable) {
      return;
    }

    if (listenerMap.isEmpty()) {
      return;
    }

    if (handler != null) {
      // Ensure the addOnFrameMetricsAvailableListener is called on the main thread
      new Handler(Looper.getMainLooper())
          .post(
              () -> {
                if (trackedWindows.add(window)) {
                  try {
                    windowFrameMetricsManager.addOnFrameMetricsAvailableListener(
                        window, frameMetricsAvailableListener, handler);
                  } catch (Throwable e) {
                    logger.log(SentryLevel.ERROR, "Failed to add frameMetricsAvailableListener", e);
                  }
                }
              });
    }
  }

  /** Returns the last known time a frame was started, according to the Choreographer. */
  public long getLastKnownFrameStartTimeNanos() {
    // Let's read the choreographer private field to get start timestamp of the frame, which
    // uses System.nanoTime() under the hood
    if (choreographer != null && choreographerLastFrameTimeField != null) {
      try {
        Long choreographerFrameStartTime =
            (Long) choreographerLastFrameTimeField.get(choreographer);
        if (choreographerFrameStartTime != null) {
          return choreographerFrameStartTime;
        }
      } catch (IllegalAccessException ignored) {
        // The frame start time is unknown then, same as when the field is missing.
      }
    }
    return -1;
  }

  /**
   * Queries the frame delay for a given time range.
   *
   * <p>This is useful for external consumers (e.g. React Native SDK) that need to query frame delay
   * for an arbitrary time range without registering their own frame listener.
   *
   * @param startSystemNanos start of the time range in {@link System#nanoTime()} units
   * @param endSystemNanos end of the time range in {@link System#nanoTime()} units
   * @return a {@link SentryFramesDelayResult} with the delay in seconds and the number of frames
   *     contributing to delay, or a result with delaySeconds=-1 if incalculable
   */
  public @NotNull SentryFramesDelayResult getFramesDelay(
      final long startSystemNanos, final long endSystemNanos) {
    if (!isAvailable) {
      return new SentryFramesDelayResult(-1, 0);
    }

    if (endSystemNanos <= startSystemNanos) {
      return new SentryFramesDelayResult(-1, 0);
    }

    try (final @NotNull ISentryLifecycleToken ignored = delayedFramesLock.acquire()) {
      return delayedFrames.getFramesDelay(startSystemNanos, endSystemNanos);
    }
  }

  /**
   * Ring buffer of delayed frames ordered monotonically by {@code endNanos}. All access must be
   * guarded by {@link #delayedFramesLock}.
   */
  private static final class DelayedFramesBuffer {
    private static final int INITIAL_CAPACITY = 64;
    private static final long[] EMPTY = new long[0];

    private long[] startNanos = EMPTY;
    private long[] endNanos = EMPTY;
    private long[] delayNanos = EMPTY;
    private int head = 0;
    private int size = 0;

    void pruneAndAdd(
        final long frameStartNanos,
        final long frameEndNanos,
        final long frameDelayNanos,
        final long cutoffNanos) {
      final int cap = endNanos.length;
      while (size > 0 && endNanos[head] <= cutoffNanos) {
        if (++head == cap) {
          head = 0;
        }
        size--;
      }
      if (size >= MAX_FRAMES_COUNT) {
        return;
      }
      if (size == cap) {
        grow();
      }
      final int newCap = endNanos.length;
      int tail = head + size;
      if (tail >= newCap) {
        tail -= newCap;
      }
      startNanos[tail] = frameStartNanos;
      endNanos[tail] = frameEndNanos;
      delayNanos[tail] = frameDelayNanos;
      size++;
    }

    private void grow() {
      final int oldCap = endNanos.length;
      final int newCap = oldCap == 0 ? INITIAL_CAPACITY : Math.min(oldCap * 2, MAX_FRAMES_COUNT);
      final long[] newStart = new long[newCap];
      final long[] newEnd = new long[newCap];
      final long[] newDelay = new long[newCap];
      if (size > 0) {
        final int firstPart = Math.min(size, oldCap - head);
        System.arraycopy(startNanos, head, newStart, 0, firstPart);
        System.arraycopy(endNanos, head, newEnd, 0, firstPart);
        System.arraycopy(delayNanos, head, newDelay, 0, firstPart);
        final int secondPart = size - firstPart;
        if (secondPart > 0) {
          System.arraycopy(startNanos, 0, newStart, firstPart, secondPart);
          System.arraycopy(endNanos, 0, newEnd, firstPart, secondPart);
          System.arraycopy(delayNanos, 0, newDelay, firstPart, secondPart);
        }
      }
      startNanos = newStart;
      endNanos = newEnd;
      delayNanos = newDelay;
      head = 0;
    }

    @NotNull
    SentryFramesDelayResult getFramesDelay(final long startSystemNanos, final long endSystemNanos) {
      if (size == 0) {
        return new SentryFramesDelayResult(0.0, 0);
      }

      final int cap = endNanos.length;
      // Binary search for the first frame with endNanos > startSystemNanos
      int lo = 0;
      int hi = size;
      while (lo < hi) {
        final int mid = (lo + hi) >>> 1;
        int idx = head + mid;
        if (idx >= cap) {
          idx -= cap;
        }
        if (endNanos[idx] <= startSystemNanos) {
          lo = mid + 1;
        } else {
          hi = mid;
        }
      }

      long totalDelayNanos = 0;
      int delayFrameCount = 0;

      for (int i = lo; i < size; i++) {
        int idx = head + i;
        if (idx >= cap) {
          idx -= cap;
        }
        if (startNanos[idx] >= endSystemNanos) {
          break;
        }

        final long frameEnd = endNanos[idx];
        // The delay portion of a frame is at the end: [frameEnd - delay, frameEnd]
        final long delayStart = frameEnd - delayNanos[idx];

        // Intersect the delay interval with the query range
        final long overlapStart = Math.max(delayStart, startSystemNanos);
        final long overlapEnd = Math.min(frameEnd, endSystemNanos);

        if (overlapEnd > overlapStart) {
          totalDelayNanos += (overlapEnd - overlapStart);
          delayFrameCount++;
        }
      }

      final double delaySeconds = totalDelayNanos / 1e9d;
      return new SentryFramesDelayResult(delaySeconds, delayFrameCount);
    }
  }

  @ApiStatus.Internal
  public interface FrameMetricsCollectorListener {
    /**
     * Called when a frame is collected.
     *
     * @param frameStartNanos Start timestamp of a frame in nanoseconds relative to
     *     System.nanotime().
     * @param frameEndNanos End timestamp of a frame in nanoseconds relative to System.nanotime().
     * @param durationNanos Duration in nanoseconds of the time spent from the cpu on the main
     *     thread to create the frame.
     * @param delayNanos the frame delay, in nanoseconds.
     * @param isSlow True if the frame is considered slow, rendering taking longer than the
     *     refresh-rate based budget, false otherwise.
     * @param isFrozen True if the frame is considered frozen, rendering taking longer than 700ms,
     *     false otherwise.
     * @param refreshRate the last known refresh rate when the frame was rendered.
     */
    void onFrameMetricCollected(
        final long frameStartNanos,
        final long frameEndNanos,
        final long durationNanos,
        final long delayNanos,
        final boolean isSlow,
        final boolean isFrozen,
        final float refreshRate);
  }

  @ApiStatus.Internal
  public interface WindowFrameMetricsManager {
    @RequiresApi(api = Build.VERSION_CODES.N)
    default void addOnFrameMetricsAvailableListener(
        final @NotNull Window window,
        final @Nullable Window.OnFrameMetricsAvailableListener frameMetricsAvailableListener,
        final @Nullable Handler handler) {
      if (frameMetricsAvailableListener == null) {
        return;
      }
      window.addOnFrameMetricsAvailableListener(frameMetricsAvailableListener, handler);
    }

    @RequiresApi(api = Build.VERSION_CODES.N)
    default void removeOnFrameMetricsAvailableListener(
        final @NotNull Window window,
        final @Nullable Window.OnFrameMetricsAvailableListener frameMetricsAvailableListener) {
      if (frameMetricsAvailableListener == null) {
        return;
      }
      window.removeOnFrameMetricsAvailableListener(frameMetricsAvailableListener);
    }
  }
}
