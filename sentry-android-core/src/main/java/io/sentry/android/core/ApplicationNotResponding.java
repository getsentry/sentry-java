package io.sentry.android.core;

import io.sentry.HybridSdkApi;
import io.sentry.util.Objects;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Represents an Android application-not-responding condition and carries a snapshot of the
 * unresponsive thread's stack trace when available.
 */
@HybridSdkApi
@ApiStatus.Internal
public final class ApplicationNotResponding extends RuntimeException {
  private static final long serialVersionUID = 252541144579117016L;

  // temp fix for JDK 21: Never serialized.
  @SuppressWarnings("serial")
  private final @Nullable Thread thread;

  public ApplicationNotResponding(final @Nullable String message) {
    super(message);
    this.thread = null;
  }

  ApplicationNotResponding(final @Nullable String message, final @NotNull Thread thread) {
    super(message);
    this.thread = Objects.requireNonNull(thread, "Thread must be provided.");
    setStackTrace(this.thread.getStackTrace());
  }

  public @Nullable Thread getThread() {
    return thread;
  }
}
