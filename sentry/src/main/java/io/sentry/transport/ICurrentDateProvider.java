package io.sentry.transport;

import io.sentry.HybridSdkApi;
import org.jetbrains.annotations.ApiStatus;

/** Date Provider to make the Transport unit testable */
@HybridSdkApi
@ApiStatus.Internal
public interface ICurrentDateProvider {

  /**
   * Returns the current time in millis
   *
   * @return the time in millis
   * @deprecated use {@link io.sentry.time.Stopwatch} or {@link io.sentry.time.Deadline} for an
   *     interval, or {@code options.getEpochClock()} for an instant.
   */
  @Deprecated
  long getCurrentTimeMillis();
}
