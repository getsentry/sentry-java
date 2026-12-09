package io.sentry.android.core;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

/**
 * A main-thread hang that recovered, reported as a non-fatal ANR. It is never thrown: it only
 * carries the culprit stack of the main thread, and its class name is the type of the exception in
 * the Sentry event.
 */
@ApiStatus.Internal
public final class NonFatalAnr extends Exception {
  private static final long serialVersionUID = 6328573285930716548L;

  public NonFatalAnr(final @NotNull String message, final @NotNull StackTraceElement[] stack) {
    super(message);
    setStackTrace(stack);
  }
}
