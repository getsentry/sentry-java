package io.sentry.cache;

import static io.sentry.SentryLevel.DEBUG;
import static io.sentry.SentryLevel.ERROR;
import static io.sentry.SentryLevel.INFO;
import static io.sentry.SentryLevel.WARNING;
import static java.lang.String.format;

import com.jakewharton.nopen.annotation.Open;
import io.sentry.DateUtils;
import io.sentry.Hint;
import io.sentry.IScopes;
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
import java.util.concurrent.atomic.AtomicReference;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@Open
@ApiStatus.Internal
public class EnvelopeCache extends CacheStrategy implements IEnvelopeCache {

  /** File suffix added to all serialized envelopes files. */
  public static final String SUFFIX_ENVELOPE_FILE = ".envelope";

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
      final @Nullable Session endedSession = readSessionFromEnvelope(envelope);
      deleteCurrentSessionFile(
          currentSessionFile, endedSession != null ? endedSession.getSessionId() : null);
    }

    if (HintUtils.hasType(hint, AbnormalExit.class)
        || HintUtils.hasType(hint, NativeCrashExit.class)) {
      tryEndPreviousSession(hint);
    }

    if (HintUtils.hasType(hint, SessionStart.class)) {
      try (final @NotNull ISentryLifecycleToken ignored = sessionLock.acquire()) {
        final @Nullable Session startingSession = readSessionFromEnvelope(envelope);
        if (!isAlreadyPersisted(startingSession)) {
          movePreviousSession(currentSessionFile, previousSessionFile);
          if (startingSession != null) {
            writeSessionToDisk(currentSessionFile, startingSession);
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

    final File envelopeFile = getEnvelopeFile(envelope);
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
      final String timestamp = DateUtils.getTimestamp(DateUtils.getCurrentDateTime());
      outputStream.write(timestamp.getBytes(UTF_8));
      outputStream.flush();
    } catch (Throwable e) {
      options.getLogger().log(ERROR, "Error writing the crash marker file to the disk", e);
    }
  }

  private @Nullable Session readSessionFromEnvelope(final @NotNull SentryEnvelope envelope) {
    // a SessionStart or SessionEnd envelope has a single session item, but a crash envelope
    // (UncaughtExceptionHint, which is a SessionEnd) has the event first and the session after it
    for (final SentryEnvelopeItem item : envelope.getItems()) {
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
      }
    }
    options.getLogger().log(INFO, "Current envelope has no session item.");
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
    try (final OutputStream outputStream = new FileOutputStream(file);
        final Writer writer = new BufferedWriter(new OutputStreamWriter(outputStream, UTF_8))) {
      options
          .getLogger()
          .log(DEBUG, "Overwriting session to offline storage: %s", session.getSessionId());

      serializer.getValue().serialize(session, writer);
    } catch (Throwable e) {
      options
          .getLogger()
          .log(ERROR, e, "Error writing Session to offline storage: %s", session.getSessionId());
      return false;
    }
    return true;
  }

  @ApiStatus.Internal
  public void persistCurrentSession(final @NotNull Session session) {
    try (final @NotNull ISentryLifecycleToken ignored = sessionLock.acquire()) {
      final String directoryPath = directory.getOrCreate().getAbsolutePath();
      final File currentSessionFile = getCurrentSessionFile(directoryPath);
      final @Nullable String sessionId = session.getSessionId();
      // This can run before the init-time move, while the file still holds the last run's
      // session. Move that session first instead of overwriting it. Once the previous session is
      // handled, any other session in the file is an earlier one of this process, and moving it
      // would leave a stale previous session file for the next launch to send again. The file is
      // only read in that startup window, and only when we did not write this session to it last.
      boolean moveFailed = false;
      if (previousSessionLatch.getCount() > 0
          && (sessionId == null || !sessionId.equals(lastPersistedSessionId))) {
        final @Nullable String fileSessionId = readSessionId(currentSessionFile);
        if (fileSessionId != null && !fileSessionId.equals(sessionId)) {
          moveFailed =
              !moveCurrentToPreviousSession(
                  currentSessionFile, getPreviousSessionFile(directoryPath));
        }
      }
      // If the move failed, this still writes: a rename that fails keeps failing, and the next
      // SessionStart would write over the last run's session anyway.
      final boolean written = writeSessionToDisk(currentSessionFile, session);
      // After a failed write, delete the file so a later move does not put it over the last run's
      // session. If the move failed, the file is the last run's session: it is intact if the write
      // failed to open it (a read-only file, for example), so it stays for a later move to retry.
      // If the write opened it before it failed, it is truncated and lost either way; a later move
      // then turns it into a previous session file that PreviousSessionFinalizer cannot parse and
      // deletes.
      if (!written && !moveFailed && !currentSessionFile.delete()) {
        options
            .getLogger()
            .log(WARNING, "Unable to delete the current session file after a failed write.");
      }
      lastPersistedSessionId = written ? sessionId : null;
    }
  }

  /**
   * Deletes the current session file for a session that ended, unless the file holds a different
   * session.
   *
   * @param endedSessionId the id of the session that ended, or null to delete the file anyway
   */
  @ApiStatus.Internal
  public void deleteCurrentSessionFile(final @Nullable String endedSessionId) {
    deleteCurrentSessionFile(
        getCurrentSessionFile(directory.getFile().getAbsolutePath()), endedSessionId);
  }

  /**
   * The end of a session is stored on the transport thread, but a hybrid {@link
   * #persistCurrentSession(Session)} writes on the caller's thread. So the file can already hold
   * the next session, or, before the init-time move, the last run's session. Then it must stay.
   */
  private void deleteCurrentSessionFile(
      final @NotNull File currentSessionFile, final @Nullable String endedSessionId) {
    try (final @NotNull ISentryLifecycleToken ignored = sessionLock.acquire()) {
      if (endedSessionId != null) {
        final @Nullable String fileSessionId = readSessionId(currentSessionFile);
        if (fileSessionId != null && !fileSessionId.equals(endedSessionId)) {
          options
              .getLogger()
              .log(DEBUG, "Current session file holds another session, not deleting it.");
          return;
        }
      }
      lastPersistedSessionId = null;
      if (!currentSessionFile.delete()) {
        options.getLogger().log(WARNING, "Current envelope doesn't exist.");
      }
    }
  }

  @Override
  public void discard(final @NotNull SentryEnvelope envelope) {
    Objects.requireNonNull(envelope, "Envelope is required.");

    final File envelopeFile = getEnvelopeFile(envelope);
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
   * @return the file
   */
  private @NotNull File getEnvelopeFile(final @NotNull SentryEnvelope envelope) {
    try (final @NotNull ISentryLifecycleToken ignored = cacheLock.acquire()) {
      final @NotNull String fileName;
      if (fileNameMap.containsKey(envelope)) {
        fileName = fileNameMap.get(envelope);
      } else {
        fileName = SentryUUID.generateSentryId() + SUFFIX_ENVELOPE_FILE;
        fileNameMap.put(envelope, fileName);
      }

      return new File(directory.getFile(), fileName);
    }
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

  public void movePreviousSession(
      final @NotNull File currentSessionFile, final @NotNull File previousSessionFile) {
    moveCurrentToPreviousSession(currentSessionFile, previousSessionFile);
  }

  /**
   * The init-time move of the last run's session to the previous session file. It runs on an
   * executor, so a hybrid {@link #persistCurrentSession(Session)} or a {@link SessionStart} can
   * write the live session to the current session file first. Then the file holds the scopes'
   * session, and it is not moved.
   */
  @ApiStatus.Internal
  public void movePreviousSession(
      final @NotNull File currentSessionFile,
      final @NotNull File previousSessionFile,
      final @NotNull IScopes scopes) {
    try (final @NotNull ISentryLifecycleToken ignored = sessionLock.acquire()) {
      // Read the live session under this lock, so the file cannot get a newer session between the
      // two reads. If the scopes have no session yet, the file cannot hold a live one.
      final @Nullable String liveSessionId = liveSessionId(scopes);
      if (liveSessionId != null && liveSessionId.equals(readSessionId(currentSessionFile))) {
        options.getLogger().log(DEBUG, "Current session file holds the live session, not moving.");
        return;
      }
      moveCurrentToPreviousSession(currentSessionFile, previousSessionFile);
    }
  }

  /**
   * Runs under {@link #sessionLock}, so it must stay lock-free: {@link
   * #persistCurrentSession(Session)} holds a scope's session lock and then takes {@link
   * #sessionLock}. {@code configureScope} only runs the callback, and {@code getSession()} reads a
   * volatile field; {@code withSession} would take the scope's session lock and could deadlock.
   */
  private static @Nullable String liveSessionId(final @NotNull IScopes scopes) {
    final @NotNull AtomicReference<String> sessionId = new AtomicReference<>();
    scopes.configureScope(scope -> {
      final @Nullable Session session = scope.getSession();
      sessionId.set(session != null ? session.getSessionId() : null);
    });
    return sessionId.get();
  }

  /** The session id in the file, or null if the file is missing or holds no valid session. */
  private @Nullable String readSessionId(final @NotNull File sessionFile) {
    try (final Reader reader =
        new BufferedReader(new InputStreamReader(new FileInputStream(sessionFile), UTF_8))) {
      final @Nullable Session session = serializer.getValue().deserialize(reader, Session.class);
      return session != null ? session.getSessionId() : null;
    } catch (FileNotFoundException e) {
      // no file is a normal case, so open it directly instead of checking exists() first
      return null;
    } catch (IOException e) {
      options.getLogger().log(DEBUG, e, "Unable to read the session file: %s", sessionFile);
      return null;
    }
  }

  /**
   * @return whether the current session file is out of the way: moved, or not there at all
   */
  private boolean moveCurrentToPreviousSession(
      final @NotNull File currentSessionFile, final @NotNull File previousSessionFile) {
    try (final @NotNull ISentryLifecycleToken ignored = sessionLock.acquire()) {
      if (!currentSessionFile.exists()) {
        return true;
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
        final boolean renamed = currentSessionFile.renameTo(previousSessionFile);
        if (!renamed) {
          options.getLogger().log(WARNING, "Unable to move current session to previous session.");
        }
        return renamed;
      } catch (Throwable e) {
        options
            .getLogger()
            .log(SentryLevel.ERROR, "Error moving current session to previous session.", e);
        return false;
      }
    }
  }
}
