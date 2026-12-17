package io.sentry.android.core.cache;

import static io.sentry.SentryLevel.DEBUG;
import static io.sentry.SentryLevel.ERROR;

import android.content.Context;
import io.sentry.Hint;
import io.sentry.SentryEnvelope;
import io.sentry.SentryLevel;
import io.sentry.SentryOptions;
import io.sentry.UncaughtExceptionHandlerIntegration;
import io.sentry.android.core.AnrV2Integration;
import io.sentry.android.core.MemoryLimiterIntegration;
import io.sentry.android.core.SentryAndroidOptions;
import io.sentry.android.core.TombstoneIntegration;
import io.sentry.android.core.performance.AppStartMetrics;
import io.sentry.cache.EnvelopeCache;
import io.sentry.time.Stopwatch;
import io.sentry.util.FileUtils;
import io.sentry.util.HintUtils;
import io.sentry.util.Objects;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.TestOnly;

@ApiStatus.Internal
public final class AndroidEnvelopeCache extends EnvelopeCache {

  public static final String LAST_ANR_REPORT = "last_anr_report";
  public static final String LAST_TOMBSTONE_REPORT = "last_tombstone_report";
  public static final String LAST_MEMORY_LIMITER_REPORT = "last_memory_limiter_report";

  /**
   * A crash within this time after SDK init counts as a startup crash: the next {@code Sentry.init}
   * blocks until it is sent, up to a timeout.
   */
  public static final long STARTUP_CRASH_DURATION_THRESHOLD_MILLIS = 2000;

  public AndroidEnvelopeCache(final @NotNull SentryAndroidOptions options) {
    super(
        options,
        Objects.requireNonNull(options.getCacheDirPath(), "cacheDirPath must not be null"),
        options.getMaxCacheItems());
  }

  @Override
  public boolean storeEnvelope(@NotNull SentryEnvelope envelope, @NotNull Hint hint) {
    final boolean didStore = super.storeEnvelope(envelope, hint);

    final SentryAndroidOptions options = (SentryAndroidOptions) this.options;
    final @Nullable Stopwatch sdkInitStopwatch =
        AppStartMetrics.getInstance().getSdkInitStopwatch();

    if (HintUtils.hasType(hint, UncaughtExceptionHandlerIntegration.UncaughtExceptionHint.class)
        && sdkInitStopwatch != null) {
      final long timeSinceSdkInit = sdkInitStopwatch.elapsed(TimeUnit.MILLISECONDS);
      if (timeSinceSdkInit <= STARTUP_CRASH_DURATION_THRESHOLD_MILLIS) {
        options
            .getLogger()
            .log(
                DEBUG,
                "Startup Crash detected %d milliseconds after SDK init. Writing a startup crash marker file to disk.",
                timeSinceSdkInit);
        writeStartupCrashMarkerFile(getEnvelopeFile(envelope).getName());
      }
    }

    for (TimestampMarkerHandler<?> handler : TIMESTAMP_MARKER_HANDLERS) {
      handler.handle(hint, options);
    }

    return didStore;
  }

  @TestOnly
  public @NotNull File getDirectory() {
    return directory.getFile();
  }

  /**
   * Writes the startup crash marker, which names the cached crash envelope so the next app start
   * can send it ahead of the rest of the cache.
   */
  private void writeStartupCrashMarkerFile(final @NotNull String envelopeFileName) {
    // we use outbox path always, as it's the one that will also contain markers if hybrid sdks
    // decide to write it, which will trigger the blocking init
    final String outboxPath = options.getOutboxPath();
    if (outboxPath == null) {
      options
          .getLogger()
          .log(DEBUG, "Outbox path is null, the startup crash marker file will not be written");
      return;
    }
    // The outbox dir is no longer created during Sentry.init, so create it here in case the native
    // SDK (which normally creates it) is disabled.
    final File outboxDir = new File(outboxPath);
    if (!FileUtils.createDirectory(outboxDir)) {
      options.getLogger().log(ERROR, "Failed to create outbox dir %s", outboxPath);
      return;
    }
    final File crashMarkerFile = new File(outboxDir, STARTUP_CRASH_MARKER_FILE);
    try (final OutputStream outputStream = new FileOutputStream(crashMarkerFile)) {
      outputStream.write(envelopeFileName.getBytes(UTF_8));
    } catch (Throwable e) {
      options.getLogger().log(ERROR, "Error writing the startup crash marker file to the disk", e);
    }
  }

  /**
   * Reads and deletes the startup crash marker.
   *
   * @return the marker, {@link StartupCrashMarker#NONE} if there is none
   */
  public static @NotNull StartupCrashMarker readStartupCrashMarker(
      final @NotNull SentryOptions options) {
    final String outboxPath = options.getOutboxPath();
    if (outboxPath == null) {
      options
          .getLogger()
          .log(DEBUG, "Outbox path is null, the startup crash marker file does not exist");
      return StartupCrashMarker.NONE;
    }

    final File crashMarkerFile = new File(outboxPath, STARTUP_CRASH_MARKER_FILE);
    try {
      if (!crashMarkerFile.exists()) {
        return StartupCrashMarker.NONE;
      }
      @Nullable String content = null;
      try {
        content = FileUtils.readText(crashMarkerFile);
      } catch (IOException e) {
        options.getLogger().log(ERROR, "Error reading the startup crash marker file", e);
      }
      if (!crashMarkerFile.delete()) {
        options
            .getLogger()
            .log(
                ERROR,
                "Failed to delete the startup crash marker file. %s.",
                crashMarkerFile.getAbsolutePath());
      }
      // older SDK versions, and possibly hybrid SDKs, write an empty marker
      final @Nullable String envelopeFileName = content == null ? null : content.trim();
      return new StartupCrashMarker(
          envelopeFileName == null || envelopeFileName.isEmpty() ? null : envelopeFileName);
    } catch (Throwable e) {
      options
          .getLogger()
          .log(ERROR, "Error reading/deleting the startup crash marker file on the disk", e);
    }
    return StartupCrashMarker.NONE;
  }

  /** The startup crash marker of the previous app run, read once on app start. */
  @ApiStatus.Internal
  public static final class StartupCrashMarker {
    public static final @NotNull StartupCrashMarker NONE = new StartupCrashMarker(false, null);

    private final boolean exists;
    private final @Nullable String envelopeFileName;

    /**
     * @param envelopeFileName the file name of the crash envelope in the cache dir, or null if the
     *     marker doesn't name one
     */
    public StartupCrashMarker(final @Nullable String envelopeFileName) {
      this(true, envelopeFileName);
    }

    private StartupCrashMarker(final boolean exists, final @Nullable String envelopeFileName) {
      this.exists = exists;
      this.envelopeFileName = envelopeFileName;
    }

    public boolean exists() {
      return exists;
    }

    public @Nullable String getEnvelopeFileName() {
      return envelopeFileName;
    }
  }

  /**
   * Returns the directory of the last reported markers. Unlike the cache dir, it survives the app's
   * cache being cleared, which would otherwise report the latest exits again. It is not backed up,
   * because Android's exit history doesn't move to another device either.
   */
  public static @NotNull File getExitMarkersDir(final @NotNull Context context) {
    return new File(context.getNoBackupFilesDir(), "sentry");
  }

  private static @Nullable Long lastReportedMarker(
      final @NotNull SentryAndroidOptions options,
      final @NotNull String reportFilename,
      final @NotNull String markerLabel) {
    final @Nullable String exitMarkersDirPath = options.getExitMarkersDirPath();
    final @Nullable Long timestamp =
        exitMarkersDirPath == null
            ? null
            : readMarker(options, new File(exitMarkersDirPath, reportFilename), markerLabel);
    // SDK versions before 9.0.0 kept the markers in the cache dir, so an upgrade must not report
    // the exits they marked again
    final @Nullable String cacheDirPath = options.getCacheDirPath();
    final @Nullable Long legacyTimestamp =
        cacheDirPath == null
            ? null
            : readMarker(options, new File(cacheDirPath, reportFilename), markerLabel);
    if (timestamp == null || legacyTimestamp == null) {
      return timestamp != null ? timestamp : legacyTimestamp;
    }
    return Math.max(timestamp, legacyTimestamp);
  }

  private static @Nullable Long readMarker(
      final @NotNull SentryOptions options,
      final @NotNull File marker,
      final @NotNull String markerLabel) {
    try {
      final @Nullable String content = FileUtils.readText(marker);
      return content == null || content.equals("null") ? null : Long.parseLong(content.trim());
    } catch (IOException | NumberFormatException e) {
      options.getLogger().log(ERROR, "Error reading last " + markerLabel + " marker", e);
      return null;
    }
  }

  private static void writeLastReportedMarker(
      final @NotNull SentryAndroidOptions options,
      final @Nullable Long timestamp,
      @NotNull String reportFilename,
      @NotNull String markerCategory) {
    final @Nullable File exitMarkersDir = createExitMarkersDir(options);
    if (exitMarkersDir == null) {
      options.getLogger().log(DEBUG, "The " + markerCategory + " marker will not be written");
    } else {
      writeMarker(options, new File(exitMarkersDir, reportFilename), timestamp, markerCategory);
    }

    // SDK versions before 9.0.0 read the markers from the cache dir, so a downgrade must not report
    // these exits again
    final @Nullable String cacheDirPath = options.getCacheDirPath();
    if (cacheDirPath != null) {
      writeMarker(options, new File(cacheDirPath, reportFilename), timestamp, markerCategory);
    }
  }

  private static void writeMarker(
      final @NotNull SentryOptions options,
      final @NotNull File marker,
      final @Nullable Long timestamp,
      final @NotNull String markerCategory) {
    try (final OutputStream outputStream = new FileOutputStream(marker)) {
      outputStream.write(String.valueOf(timestamp).getBytes(UTF_8));
      outputStream.flush();
    } catch (Throwable e) {
      options
          .getLogger()
          .log(ERROR, "Error writing the " + markerCategory + " marker to the disk", e);
    }
  }

  private static @Nullable File createExitMarkersDir(final @NotNull SentryAndroidOptions options) {
    final @Nullable String exitMarkersDirPath = options.getExitMarkersDirPath();
    if (exitMarkersDirPath == null) {
      options.getLogger().log(DEBUG, "Exit markers dir path is null");
      return null;
    }
    final File exitMarkersDir = new File(exitMarkersDirPath);
    if (!FileUtils.createDirectory(exitMarkersDir)) {
      options.getLogger().log(ERROR, "Failed to create exit markers dir %s", exitMarkersDirPath);
      return null;
    }
    return exitMarkersDir;
  }

  public static @Nullable Long lastReportedAnr(final @NotNull SentryAndroidOptions options) {
    return lastReportedMarker(options, LAST_ANR_REPORT, LAST_ANR_MARKER_LABEL);
  }

  public static @Nullable Long lastReportedTombstone(final @NotNull SentryAndroidOptions options) {
    return lastReportedMarker(options, LAST_TOMBSTONE_REPORT, LAST_TOMBSTONE_MARKER_LABEL);
  }

  public static @Nullable Long lastReportedMemoryLimiter(
      final @NotNull SentryAndroidOptions options) {
    return lastReportedMarker(
        options, LAST_MEMORY_LIMITER_REPORT, LAST_MEMORY_LIMITER_MARKER_LABEL);
  }

  public static void markAnrReported(
      final @NotNull SentryAndroidOptions options, final long timestamp) {
    writeLastReportedMarker(options, timestamp, LAST_ANR_REPORT, LAST_ANR_MARKER_LABEL);
  }

  public static void markTombstoneReported(
      final @NotNull SentryAndroidOptions options, final long timestamp) {
    writeLastReportedMarker(options, timestamp, LAST_TOMBSTONE_REPORT, LAST_TOMBSTONE_MARKER_LABEL);
  }

  public static void markMemoryLimiterReported(
      final @NotNull SentryAndroidOptions options, final long timestamp) {
    writeLastReportedMarker(
        options, timestamp, LAST_MEMORY_LIMITER_REPORT, LAST_MEMORY_LIMITER_MARKER_LABEL);
  }

  private static final class TimestampMarkerHandler<T> {
    interface TimestampExtractor<T> {
      @NotNull
      Long extract(T value);
    }

    private final @NotNull Class<T> type;
    private final @NotNull String label;
    private final @NotNull String reportFilename;
    private final @NotNull TimestampExtractor<T> timestampProvider;

    TimestampMarkerHandler(
        final @NotNull Class<T> type,
        final @NotNull String label,
        final @NotNull String reportFilename,
        final @NotNull TimestampExtractor<T> timestampProvider) {
      this.type = type;
      this.label = label;
      this.reportFilename = reportFilename;
      this.timestampProvider = timestampProvider;
    }

    void handle(final @NotNull Hint hint, final @NotNull SentryAndroidOptions options) {
      HintUtils.runIfHasType(
          hint,
          type,
          typedHint -> {
            final @NotNull Long timestamp = timestampProvider.extract(typedHint);
            options
                .getLogger()
                .log(
                    SentryLevel.DEBUG,
                    "Writing last reported %s marker with timestamp %d",
                    label,
                    timestamp);
            writeLastReportedMarker(options, timestamp, reportFilename, label);
          });
    }
  }

  public static final String LAST_TOMBSTONE_MARKER_LABEL = "Tombstone";
  public static final String LAST_ANR_MARKER_LABEL = "ANR";
  public static final String LAST_MEMORY_LIMITER_MARKER_LABEL = "MemoryLimiter";
  private static final List<TimestampMarkerHandler<?>> TIMESTAMP_MARKER_HANDLERS =
      Arrays.asList(
          new TimestampMarkerHandler<>(
              AnrV2Integration.AnrV2Hint.class,
              LAST_ANR_MARKER_LABEL,
              LAST_ANR_REPORT,
              anrV2Hint -> anrV2Hint.timestamp()),
          new TimestampMarkerHandler<>(
              TombstoneIntegration.TombstoneHint.class,
              LAST_TOMBSTONE_MARKER_LABEL,
              LAST_TOMBSTONE_REPORT,
              tombstoneHint -> tombstoneHint.timestamp()),
          new TimestampMarkerHandler<>(
              MemoryLimiterIntegration.MemoryLimiterHint.class,
              LAST_MEMORY_LIMITER_MARKER_LABEL,
              LAST_MEMORY_LIMITER_REPORT,
              memoryLimiterHint -> memoryLimiterHint.timestamp()));
}
