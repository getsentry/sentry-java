package io.sentry.cache;

import static io.sentry.SentryLevel.DEBUG;
import static io.sentry.SentryLevel.ERROR;
import static io.sentry.SentryLevel.INFO;
import static io.sentry.SentryLevel.WARNING;
import static java.lang.String.format;

import com.jakewharton.nopen.annotation.Open;
import io.sentry.DateUtils;
import io.sentry.Hint;
import io.sentry.HybridSdkApi;
import io.sentry.ISentryLifecycleToken;
import io.sentry.SentryCrashLastRunState;
import io.sentry.SentryEnvelope;
import io.sentry.SentryEnvelopeItem;
import io.sentry.SentryItemType;
import io.sentry.SentryLevel;
import io.sentry.SentryOptions;
import io.sentry.SentryUUID;
import io.sentry.Session;
import io.sentry.UncaughtExceptionHandlerIntegration;
import io.sentry.hints.AbnormalExit;
import io.sentry.hints.NativeCrashExit;
import io.sentry.hints.SessionEnd;
import io.sentry.hints.SessionStart;
import io.sentry.transport.NoOpEnvelopeCache;
import io.sentry.util.AutoClosableReentrantLock;
import io.sentry.util.HintUtils;
import io.sentry.util.Objects;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@HybridSdkApi
@Open
@ApiStatus.Internal
public class EnvelopeCache extends CacheStrategy implements IEnvelopeCache {

  /** File suffix added to all serialized envelopes files. */
  public static final String SUFFIX_ENVELOPE_FILE = ".envelope";

  /** File prefix added to cached crash envelopes so they are sent ahead of regular envelopes. */
  public static final String PREFIX_CRASH_ENVELOPE_FILE = "crash-";

  public static final String PREFIX_CURRENT_SESSION_FILE = "session";

  public static final String PREFIX_PREVIOUS_SESSION_FILE = "previous_session";
  static final String SUFFIX_SESSION_FILE = ".json";
  public static final String CRASH_MARKER_FILE = "last_crash";
  public static final String NATIVE_CRASH_MARKER_FILE = ".sentry-native/" + CRASH_MARKER_FILE;

  public static final String STARTUP_CRASH_MARKER_FILE = "startup_crash";

  private final CountDownLatch previousSessionLatch;

  private final @NotNull Map<SentryEnvelope, String> fileNameMap = new WeakHashMap<>();
  protected final @NotNull AutoClosableReentrantLock cacheLock = new AutoClosableReentrantLock();
  protected final @NotNull AutoClosableReentrantLock sessionLock = new AutoClosableReentrantLock();

  /**
   * Session id last written to the current session file by {@link #persistCurrentSession(Session)},
   * which bypasses the transport queue that every other write to that file goes through.
   */
  private @Nullable String lastPersistedSessionId;

  // Under sessionLock, the first writer can handle the last run before the init task runs.
  private boolean previousSessionHandled;

  public static @NotNull IEnvelopeCache create(final @NotNull SentryOptions options) {
    final String cacheDirPath = options.getCacheDirPath();
    final int maxCacheItems = options.getMaxCacheItems();
    if (cacheDirPath == null) {
      options.getLogger().log(WARNING, "cacheDirPath is null, returning NoOpEnvelopeCache");
      return NoOpEnvelopeCache.getInstance();
    } else {
      return new EnvelopeCache(options, cacheDirPath, maxCacheItems);
    }
  }

  public EnvelopeCache(
      final @NotNull SentryOptions options,
      final @NotNull String cacheDirPath,
      final int maxCacheItems) {
    super(options, cacheDirPath, maxCacheItems);
    previousSessionLatch = new CountDownLatch(1);
  }

  @SuppressWarnings("deprecation")
  @Override
  public void store(final @NotNull SentryEnvelope envelope, final @NotNull Hint hint) {
    storeInternal(envelope, hint);
  }

  @Override
  public boolean storeEnvelope(final @NotNull SentryEnvelope envelope, final @NotNull Hint hint) {
    return storeInternal(envelope, hint);
  }

  private boolean storeInternal(final @NotNull SentryEnvelope envelope, final @NotNull Hint hint) {
    Objects.requireNonNull(envelope, "Envelope is required.");

    // Create the cache dir lazily on the first write so Sentry.init doesn't block on the mkdirs.
    final String directoryPath = directory.getOrCreate().getAbsolutePath();

    rotateCacheIfNeeded(allEnvelopeFiles());

    final File currentSessionFile = getCurrentSessionFile(directoryPath);
    final File previousSessionFile = getPreviousSessionFile(directoryPath);

    if (HintUtils.hasType(hint, SessionEnd.class)) {
      try (final @NotNull ISentryLifecycleToken ignored = sessionLock.acquire()) {
        lastPersistedSessionId = null;
        if (!currentSessionFile.delete()) {
          options.getLogger().log(WARNING, "Current envelope doesn't exist.");
        }
      }
    }

    if (HintUtils.hasType(hint, AbnormalExit.class)
        || HintUtils.hasType(hint, NativeCrashExit.class)) {
      tryEndPreviousSession(hint);
    }

    if (HintUtils.hasType(hint, SessionStart.class)) {
      try (final @NotNull ISentryLifecycleToken ignored = sessionLock.acquire()) {
        final @Nullable Session startingSession = readSessionFromEnvelope(envelope);
        if (!isAlreadyPersisted(startingSession)) {
          rotateSession(currentSessionFile, previousSessionFile);
          if (startingSession != null && writeSessionToDisk(currentSessionFile, startingSession)) {
            previousSessionHandled = true;
          }
        }
      }

      boolean crashedLastRun = false;
      final File crashMarkerFile = new File(options.getCacheDirPath(), NATIVE_CRASH_MARKER_FILE);
      if (crashMarkerFile.exists()) {
        crashedLastRun = true;
      }

      // check java marker file if the native marker isnt there
      if (!crashedLastRun) {
        final File javaCrashMarkerFile = new File(options.getCacheDirPath(), CRASH_MARKER_FILE);
        if (javaCrashMarkerFile.exists()) {
          options
              .getLogger()
              .log(INFO, "Crash marker file exists, crashedLastRun will return true.");

          crashedLastRun = true;
          if (!javaCrashMarkerFile.delete()) {
            options
                .getLogger()
                .log(
                    ERROR,
                    "Failed to delete the crash marker file. %s.",
                    javaCrashMarkerFile.getAbsolutePath());
          }
        }
      }

      SentryCrashLastRunState.getInstance().setCrashedLastRun(crashedLastRun);

      flushPreviousSession();
    }

    // TODO: probably we need to update the current session file for session updates to because of
    // hardcrash events

    final File envelopeFile = getEnvelopeFile(envelope, hint);
    if (envelopeFile.exists()) {
      options
          .getLogger()
          .log(
              WARNING,
              "Not adding Envelope to offline storage because it already exists: %s",
              envelopeFile.getAbsolutePath());
      return true;
    } else {
      options
          .getLogger()
          .log(DEBUG, "Adding Envelope to offline storage: %s", envelopeFile.getAbsolutePath());
    }

    final boolean didWriteToDisk = writeEnvelopeToDisk(envelopeFile, envelope);

    // write file to the disk when its about to crash so crashedLastRun can be marked on restart
    if (HintUtils.hasType(hint, UncaughtExceptionHandlerIntegration.UncaughtExceptionHint.class)) {
      writeCrashMarkerFile();
    }
    return didWriteToDisk;
  }

  /**
   * Attempts to end previous session, relying on AbnormalExit hint, marks session as abnormal with
   * abnormal mechanism and takes its timestamp.
   *
   * <p>If there was no abnormal exit, the previous session will be captured by
   * PreviousSessionFinalizer.
   *
   * @param hint a hint coming with the envelope
   */
  @SuppressWarnings("JavaUtilDate")
  private void tryEndPreviousSession(final @NotNull Hint hint) {
    final Object sdkHint = HintUtils.getSentrySdkHint(hint);
    final File previousSessionFile = getPreviousSessionFile(directory.getFile().getAbsolutePath());

    if (previousSessionFile.exists()) {
      options.getLogger().log(WARNING, "Previous session is not ended, we'd need to end it.");

      try (final Reader reader =
          new BufferedReader(
              new InputStreamReader(new FileInputStream(previousSessionFile), UTF_8))) {
        final Session session = serializer.getValue().deserialize(reader, Session.class);
        if (session != null) {
          Date timestamp = null;
          if (sdkHint instanceof AbnormalExit) {
            final AbnormalExit abnormalHint = (AbnormalExit) sdkHint;
            final @Nullable Long abnormalExitTimestamp = abnormalHint.timestamp();

            if (abnormalExitTimestamp != null) {
              timestamp = DateUtils.getDateTime(abnormalExitTimestamp);
              // sanity check if the abnormal exit actually happened when the session was alive
              final Date sessionStart = session.getStarted();
              if (sessionStart == null || timestamp.before(sessionStart)) {
                options
                    .getLogger()
                    .log(
                        WARNING,
                        "Abnormal exit happened before previous session start, not ending the session.");
                return;
              }
            }

            final String abnormalMechanism = abnormalHint.mechanism();
            session.update(Session.State.Abnormal, null, true, abnormalMechanism);
          } else if (sdkHint instanceof NativeCrashExit) {
            final NativeCrashExit nativeCrashHint = (NativeCrashExit) sdkHint;
            final @NotNull Long nativeCrashExitTimestamp = nativeCrashHint.timestamp();

            timestamp = DateUtils.getDateTime(nativeCrashExitTimestamp);
            // sanity check if the native crash exit actually happened when the session was alive
            final Date sessionStart = session.getStarted();
            if (sessionStart == null || timestamp.before(sessionStart)) {
              options
                  .getLogger()
                  .log(
                      WARNING,
                      "Native crash exit happened before previous session start, not ending the session.");
              return;
            }
            session.update(Session.State.Crashed, null, true, null);
          }
          // we have to use the actual timestamp of the Abnormal or Crash Exit here to mark the
          // session as finished at the time it happened
          session.end(timestamp);
          writeSessionToDisk(previousSessionFile, session);
        }
      } catch (Throwable e) {
        options.getLogger().log(SentryLevel.ERROR, "Error processing previous session.", e);
      }
    } else {
      options.getLogger().log(DEBUG, "No previous session file to end.");
    }
  }

  private void writeCrashMarkerFile() {
    final File crashMarkerFile = new File(options.getCacheDirPath(), CRASH_MARKER_FILE);
    try (final OutputStream outputStream = new FileOutputStream(crashMarkerFile)) {
      @SuppressWarnings("deprecation")
      final String timestamp = DateUtils.getTimestamp(DateUtils.getCurrentDateTime());
      outputStream.write(timestamp.getBytes(UTF_8));
      outputStream.flush();
    } catch (Throwable e) {
      options.getLogger().log(ERROR, "Error writing the crash marker file to the disk", e);
    }
  }

  private @Nullable Session readSessionFromEnvelope(final @NotNull SentryEnvelope envelope) {
    final Iterable<SentryEnvelopeItem> items = envelope.getItems();

    // we know that an envelope with a SessionStart hint has a single item inside
    if (items.iterator().hasNext()) {
      final SentryEnvelopeItem item = items.iterator().next();

      if (SentryItemType.Session.equals(item.getHeader().getType())) {
        try (final Reader reader =
            new BufferedReader(
                new InputStreamReader(new ByteArrayInputStream(item.getData()), UTF_8))) {
          final Session session = serializer.getValue().deserialize(reader, Session.class);
          if (session == null) {
            options
                .getLogger()
                .log(
                    SentryLevel.ERROR,
                    "Item of type %s returned null by the parser.",
                    item.getHeader().getType());
          } else {
            return session;
          }
        } catch (Throwable e) {
          options.getLogger().log(ERROR, "Item failed to process.", e);
        }
      } else {
        options
            .getLogger()
            .log(
                INFO,
                "Current envelope has a different envelope type %s",
                item.getHeader().getType());
      }
    } else {
      options.getLogger().log(INFO, "Current envelope is empty.");
    }
    return null;
  }

  /**
   * Whether a {@link SessionStart} envelope refers to the session {@link
   * #persistCurrentSession(Session)} already wrote to the current session file. That copy is the
   * live session, so it is at least as advanced as this envelope. Rotating and overwriting it would
   * file a running session as the previous one and roll back any unhandled error it has recorded
   * since.
   *
   * <p>A null session id never matches, so sessions we cannot tell apart are rotated as before.
   */
  private boolean isAlreadyPersisted(final @Nullable Session startingSession) {
    if (startingSession == null) {
      return false;
    }
    final @Nullable String startingSessionId = startingSession.getSessionId();
    return startingSessionId != null && startingSessionId.equals(lastPersistedSessionId);
  }

  private boolean writeEnvelopeToDisk(
      final @NotNull File file, final @NotNull SentryEnvelope envelope) {
    if (file.exists()) {
      options
          .getLogger()
          .log(DEBUG, "Overwriting envelope to offline storage: %s", file.getAbsolutePath());
      if (!file.delete()) {
        options.getLogger().log(SentryLevel.ERROR, "Failed to delete: %s", file.getAbsolutePath());
      }
    }

    try (final OutputStream outputStream = new FileOutputStream(file)) {
      serializer.getValue().serialize(envelope, outputStream);
    } catch (Throwable e) {
      options
          .getLogger()
          .log(ERROR, e, "Error writing Envelope %s to offline storage", file.getAbsolutePath());
      return false;
    }
    return true;
  }

  private boolean writeSessionToDisk(final @NotNull File file, final @NotNull Session session) {
    boolean opened = false;
    try (final OutputStream outputStream = new FileOutputStream(file);
        final Writer writer = new BufferedWriter(new OutputStreamWriter(outputStream, UTF_8))) {
      opened = true;
      options
          .getLogger()
          .log(DEBUG, "Overwriting session to offline storage: %s", session.getSessionId());

      serializer.getValue().serialize(session, writer);
    } catch (Throwable e) {
      options
          .getLogger()
          .log(ERROR, e, "Error writing Session to offline storage: %s", session.getSessionId());
      // A delayed SessionStart must not rotate a truncated file over the recovered session.
      if (opened
          && file.getName().equals(PREFIX_CURRENT_SESSION_FILE + SUFFIX_SESSION_FILE)
          && !file.delete()) {
        options.getLogger().log(WARNING, "Unable to delete the incomplete session file.");
      }
      return false;
    }
    return true;
  }

  @ApiStatus.Internal
  public void persistCurrentSession(final @NotNull Session session) {
    try (final @NotNull ISentryLifecycleToken ignored = sessionLock.acquire()) {
      final String path = directory.getOrCreate().getAbsolutePath();
      final File current = getCurrentSessionFile(path);
      if (!previousSessionHandled) {
        rotateSession(current, getPreviousSessionFile(path));
      }
      final boolean written = writeSessionToDisk(current, session);
      lastPersistedSessionId = written ? session.getSessionId() : null;
      if (written) {
        // Even if the rename failed, the file now belongs to this run.
        previousSessionHandled = true;
      }
    }
  }

  @Override
  public void discard(final @NotNull SentryEnvelope envelope) {
    Objects.requireNonNull(envelope, "Envelope is required.");

    final File envelopeFile = getEnvelopeFile(envelope, null);
    if (envelopeFile.delete()) {
      options
          .getLogger()
          .log(DEBUG, "Discarding envelope from cache: %s", envelopeFile.getAbsolutePath());
    } else {
      options
          .getLogger()
          .log(
              DEBUG,
              "Envelope was not cached or could not be deleted: %s",
              envelopeFile.getAbsolutePath());
    }
  }

  /**
   * Returns the envelope's file path. If the envelope wasn't added to the cache beforehand, a
   * random file name is assigned.
   *
   * <p>This only computes a path and never creates the directory, so that {@link
   * #discard(SentryEnvelope)} doesn't resurrect a cache dir it is only deleting from. Writers go
   * through {@link #storeInternal}, which creates the directory up front.
   *
   * @param envelope the SentryEnvelope object
   * @param hint optional hint used to classify crash envelopes when assigning a new file name
   * @return the file
   */
  private @NotNull File getEnvelopeFile(
      final @NotNull SentryEnvelope envelope, final @Nullable Hint hint) {
    try (final @NotNull ISentryLifecycleToken ignored = cacheLock.acquire()) {
      final @NotNull String fileName;
      if (fileNameMap.containsKey(envelope)) {
        fileName = fileNameMap.get(envelope);
      } else {
        final String prefix =
            hint != null && isCrashEventEnvelope(envelope, hint) ? PREFIX_CRASH_ENVELOPE_FILE : "";
        fileName = prefix + SentryUUID.generateSentryId() + SUFFIX_ENVELOPE_FILE;
        fileNameMap.put(envelope, fileName);
      }

      return new File(directory.getFile(), fileName);
    }
  }

  /**
   * Checks whether the envelope is a crash event envelope. An uncaught exception with an active
   * transaction reuses the same {@code UncaughtExceptionHint} when force-finishing the transaction,
   * so we also check item types to avoid treating that transaction envelope as a crash event.
   */
  protected static boolean isCrashEventEnvelope(
      final @NotNull SentryEnvelope envelope, final @NotNull Hint hint) {
    if (!HintUtils.hasType(hint, UncaughtExceptionHandlerIntegration.UncaughtExceptionHint.class)) {
      return false;
    }
    for (final SentryEnvelopeItem item : envelope.getItems()) {
      if (item.getHeader() != null && SentryItemType.Event.equals(item.getHeader().getType())) {
        return true;
      }
    }
    return false;
  }

  public static @NotNull File getCurrentSessionFile(final @NotNull String cacheDirPath) {
    return new File(cacheDirPath, PREFIX_CURRENT_SESSION_FILE + SUFFIX_SESSION_FILE);
  }

  public static @NotNull File getPreviousSessionFile(final @NotNull String cacheDirPath) {
    return new File(cacheDirPath, PREFIX_PREVIOUS_SESSION_FILE + SUFFIX_SESSION_FILE);
  }

  @Override
  public @NotNull Iterator<SentryEnvelope> iterator() {
    final File[] allCachedEnvelopes = allEnvelopeFiles();

    final List<SentryEnvelope> ret = new ArrayList<>(allCachedEnvelopes.length);

    for (final File file : allCachedEnvelopes) {
      try (final InputStream is = new BufferedInputStream(new FileInputStream(file))) {

        ret.add(serializer.getValue().deserializeEnvelope(is));
      } catch (FileNotFoundException e) {
        options
            .getLogger()
            .log(
                DEBUG,
                "Envelope file '%s' disappeared while converting all cached files to envelopes.",
                file.getAbsolutePath());
      } catch (IOException e) {
        options
            .getLogger()
            .log(
                ERROR,
                format("Error while reading cached envelope from file %s", file.getAbsolutePath()),
                e);
      }
    }

    return ret.iterator();
  }

  private @NotNull File[] allEnvelopeFiles() {
    if (isDirectoryValid()) {
      // lets filter the session.json here
      final File[] files =
          directory.getFile().listFiles((__, fileName) -> fileName.endsWith(SUFFIX_ENVELOPE_FILE));
      if (files != null) {
        return files;
      }
    }
    return new File[] {};
  }

  /** Awaits until the previous session (if any) is flushed to its own file. */
  public boolean waitPreviousSessionFlush() {
    try {
      return previousSessionLatch.await(
          options.getSessionFlushTimeoutMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      options.getLogger().log(DEBUG, "Timed out waiting for previous session to flush.");
    }
    return false;
  }

  public void flushPreviousSession() {
    previousSessionLatch.countDown();
  }

  /** A new initialization can reuse this cache when the caller reuses SentryOptions. */
  @ApiStatus.Internal
  public void resetPreviousSessionMove() {
    try (final @NotNull ISentryLifecycleToken ignored = sessionLock.acquire()) {
      previousSessionHandled = false;
      lastPersistedSessionId = null;
    }
  }

  public void movePreviousSession(
      final @NotNull File currentSessionFile, final @NotNull File previousSessionFile) {
    try (final @NotNull ISentryLifecycleToken ignored = sessionLock.acquire()) {
      if (!previousSessionHandled) {
        rotateSession(currentSessionFile, previousSessionFile);
      }
    }
  }

  // Called under sessionLock. Later SessionStart envelopes still rotate different sessions.
  private void rotateSession(
      final @NotNull File currentSessionFile, final @NotNull File previousSessionFile) {
    if (!currentSessionFile.exists()) {
      previousSessionHandled = true;
      return;
    }

    if (previousSessionFile.exists()) {
      options.getLogger().log(DEBUG, "Previous session file already exists, deleting it.");
      if (!previousSessionFile.delete()) {
        options
            .getLogger()
            .log(WARNING, "Unable to delete previous session file: %s", previousSessionFile);
      }
    }

    options.getLogger().log(INFO, "Moving current session to previous session.");

    try {
      if (currentSessionFile.renameTo(previousSessionFile)) {
        previousSessionHandled = true;
      } else {
        options.getLogger().log(WARNING, "Unable to move current session to previous session.");
      }
    } catch (SecurityException e) {
      options
          .getLogger()
          .log(SentryLevel.ERROR, "Error moving current session to previous session.", e);
    }
  }
}
