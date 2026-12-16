package io.sentry.android.core.hang;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * A source that tells whether a watched thread is {@link Change.Type#SUSPICIOUS} or {@link
 * Change.Type#IDLE}. The hang manager polls it on each tick and calls it only on one thread.
 *
 * <p>All times are monotonic times in milliseconds with an arbitrary origin, the same as the {@code
 * nowMs} of each call.
 */
@ApiStatus.Internal
public interface HangSignal {

  /** Starts watching, when the app enters the foreground. */
  void start(long nowMs);

  /** Stops watching, when the app leaves the foreground. */
  void stop();

  /** Called once, when the signal is no longer needed. The signal is not used after this. */
  void close();

  /**
   * Called on each tick while started. Must be fast, it delays the tick.
   *
   * @return the change since the last check, or null if nothing changed
   */
  @Nullable
  Change check(long nowMs);

  /** A change of the watched thread. Immutable. */
  @ApiStatus.Internal
  final class Change {

    @ApiStatus.Internal
    public enum Type {
      /** The watched thread may hang. */
      SUSPICIOUS,
      /** The watched thread runs again. */
      IDLE,
      /**
       * The current {@link #SUSPICIOUS} state is not valid anymore and ended without a recovery.
       */
      CANCELED
    }

    private static final @NotNull Change CANCELED = new Change(Type.CANCELED, 0);

    private final @NotNull Type type;
    private final long sinceMs;

    private Change(final @NotNull Type type, final long sinceMs) {
      this.type = type;
      this.sinceMs = sinceMs;
    }

    /**
     * The watched thread may hang.
     *
     * @param sinceMs when the watched thread became suspicious; a signal can detect it late
     */
    public static @NotNull Change suspicious(final long sinceMs) {
      return new Change(Type.SUSPICIOUS, sinceMs);
    }

    /**
     * The watched thread runs again.
     *
     * @param sinceMs when the watched thread ran again; a signal can detect it late
     */
    public static @NotNull Change idle(final long sinceMs) {
      return new Change(Type.IDLE, sinceMs);
    }

    /** The current suspicious state ended without a recovery, see {@link Type#CANCELED}. */
    public static @NotNull Change canceled() {
      return CANCELED;
    }

    public @NotNull Type getType() {
      return type;
    }

    /** When the watched thread entered the new state. Not used for {@link Type#CANCELED}. */
    public long getSinceMs() {
      return sinceMs;
    }
  }
}
