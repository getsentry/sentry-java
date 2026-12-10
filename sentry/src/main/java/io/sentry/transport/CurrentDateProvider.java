package io.sentry.transport;

import io.sentry.HybridSdkApi;
import org.jetbrains.annotations.ApiStatus;

@HybridSdkApi
@ApiStatus.Internal
public final class CurrentDateProvider implements ICurrentDateProvider {

  private static final ICurrentDateProvider instance = new CurrentDateProvider();

  /**
   * @deprecated use {@code options.getEpochClock()}.
   */
  @Deprecated
  public static ICurrentDateProvider getInstance() {
    return instance;
  }

  private CurrentDateProvider() {}

  @Override
  @SuppressWarnings("deprecation")
  public final long getCurrentTimeMillis() {
    return System.currentTimeMillis();
  }
}
