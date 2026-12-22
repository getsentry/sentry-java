package io.sentry.android.ndk.outproc;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;
import io.sentry.DateUtils;
import io.sentry.ILogger;
import io.sentry.ISentryExecutorService;
import io.sentry.SentryEnvelope;
import io.sentry.SentryEnvelopeItem;
import io.sentry.SentryEvent;
import io.sentry.SentryItemType;
import io.sentry.SentryLevel;
import io.sentry.android.core.AndroidLogger;
import io.sentry.android.core.SentryAndroidOptions;
import io.sentry.android.core.TombstoneIntegration;
import io.sentry.android.core.cache.AndroidEnvelopeCache;
import io.sentry.android.core.internal.tombstone.TombstoneParser;
import io.sentry.internal.LegacyOptionsBridge;
import io.sentry.ndk.SentryNdk.CrashDaemon;
import io.sentry.time.Deadline;
import io.sentry.util.ExceptionUtils;
import io.sentry.util.FileUtils;
import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.VisibleForTesting;

@ApiStatus.Internal
public final class SentryNdkCrashService extends Service {

  private static final @NotNull String BINDER_DESCRIPTOR = "io.sentry.android.ndk.CrashService";
  private static final int TRANSACTION_CONFIGURE = IBinder.FIRST_CALL_TRANSACTION;

  private static final @NotNull String MERGED_SUFFIX = ".merged";
  private static final long POLL_INTERVAL_MILLIS = 250;
  private static final long MATCH_TOLERANCE_MILLIS = 30000;
  private static final long CONNECT_TIMEOUT_MILLIS = 10000;

  private final @NotNull IBinder binder =
      new Binder() {
        @Override
        protected boolean onTransact(
            final int code,
            final @NotNull Parcel data,
            final @Nullable Parcel reply,
            final int flags)
            throws RemoteException {
          if (code != TRANSACTION_CONFIGURE) {
            return super.onTransact(code, data, reply, flags);
          }

          data.enforceInterface(BINDER_DESCRIPTOR);
          final @Nullable String nativeDatabasePath = data.readString();
          final @Nullable String nativeLibraryDir = data.readString();
          final int appPid = data.readInt();
          final long appTid = data.readLong();
          final boolean tombstoneEnabled = data.readInt() == 1;
          final boolean debug = data.readInt() == 1;
          final long shutdownTimeoutMillis = data.readLong();
          final @Nullable ArrayList<String> includes = data.createStringArrayList();
          final @Nullable ArrayList<String> excludes = data.createStringArrayList();
          final @Nullable ParcelFileDescriptor notifyRead = data.readFileDescriptor();
          final @Nullable ParcelFileDescriptor readyWrite = data.readFileDescriptor();
          final @Nullable ParcelFileDescriptor messageRead = data.readFileDescriptor();
          final @Nullable ParcelFileDescriptor shm = data.readFileDescriptor();

          final boolean configured =
              configureDaemon(
                  nativeDatabasePath,
                  nativeLibraryDir,
                  shm,
                  appPid,
                  appTid,
                  tombstoneEnabled,
                  debug,
                  shutdownTimeoutMillis,
                  includes,
                  excludes,
                  notifyRead,
                  readyWrite,
                  messageRead);
          if (reply != null) {
            reply.writeNoException();
            reply.writeInt(configured ? 1 : 0);
          }
          return true;
        }
      };

  static @Nullable Connection start(
      final @NotNull Context context, final @NotNull SentryAndroidOptions options) {
    // fail before binding, the crash daemon can't attach without the native libraries
    io.sentry.ndk.SentryNdk.loadNativeLibraries();

    final @Nullable String outboxPath = options.getOutboxPath();
    if (outboxPath == null) {
      options
          .getLogger()
          .log(SentryLevel.DEBUG, "Outbox path is null, not starting NDK crash service.");
      return null;
    }

    final @Nullable File cacheDir = new File(outboxPath).getParentFile();
    if (cacheDir == null) {
      options
          .getLogger()
          .log(SentryLevel.DEBUG, "Cache dir is null, not starting NDK crash service.");
      return null;
    }

    final File nativeDatabaseDir = new File(cacheDir, ".sentry-native");
    if (!nativeDatabaseDir.exists() && !nativeDatabaseDir.mkdirs()) {
      options.getLogger().log(SentryLevel.DEBUG, "Failed to create NDK database directory.");
      return null;
    }

    final int shmFd = io.sentry.ndk.SentryNdk.createCrashShm(nativeDatabaseDir.getPath());
    if (shmFd < 0) {
      options.getLogger().log(SentryLevel.DEBUG, "Failed to create NDK crash shared memory.");
      return null;
    }

    final ParcelFileDescriptor shm = ParcelFileDescriptor.adoptFd(shmFd);
    ParcelFileDescriptor notifyRead = null;
    ParcelFileDescriptor notifyWrite = null;
    ParcelFileDescriptor readyRead = null;
    ParcelFileDescriptor readyWrite = null;
    ParcelFileDescriptor messageWrite = null;
    ParcelFileDescriptor messageRead = null;
    @Nullable ServiceEnds ends = null;
    try {
      final ParcelFileDescriptor[] notifyPipe = ParcelFileDescriptor.createPipe();
      final ParcelFileDescriptor[] readyPipe = ParcelFileDescriptor.createPipe();
      notifyRead = notifyPipe[0];
      notifyWrite = notifyPipe[1];
      readyRead = readyPipe[0];
      readyWrite = readyPipe[1];
      final ParcelFileDescriptor[] messageSocket = ParcelFileDescriptor.createSocketPair();
      messageWrite = messageSocket[0];
      messageRead = messageSocket[1];
      ends = new ServiceEnds(shm.dup(), notifyRead, readyWrite, messageRead);
      notifyRead = null;
      readyWrite = null;
      messageRead = null;

      final Intent intent = new Intent(context, SentryNdkCrashService.class);
      final @Nullable Connection connection =
          configureService(
              context,
              intent,
              options.getLogger(),
              LegacyOptionsBridge.timerExecutorOf(options),
              nativeDatabaseDir.getPath(),
              context.getApplicationInfo().nativeLibraryDir,
              Process.myPid(),
              Process.myTid(),
              options.isTombstoneEnabled() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
              options.isDebug(),
              options.getShutdownTimeoutMillis(),
              new ArrayList<>(options.getInAppIncludes()),
              new ArrayList<>(options.getInAppExcludes()),
              ends);
      ends = null;
      if (connection == null) {
        options.getLogger().log(SentryLevel.DEBUG, "NDK crash service did not bind.");
        return null;
      }

      // the daemon attaches once the service connects
      io.sentry.ndk.SentryNdk.initCrashDaemon(
          shm.detachFd(), notifyWrite.detachFd(), readyRead.detachFd(), messageWrite.detachFd());
      return connection;
    } catch (IOException | SecurityException e) {
      options.getLogger().log(SentryLevel.DEBUG, e, "Failed to start NDK crash service.");
      return null;
    } finally {
      if (ends != null) {
        ends.close();
      }
      closeQuietly(shm);
      closeQuietly(notifyRead);
      closeQuietly(notifyWrite);
      closeQuietly(readyRead);
      closeQuietly(readyWrite);
      closeQuietly(messageWrite);
      closeQuietly(messageRead);
    }
  }

  @Override
  public @Nullable IBinder onBind(final @NotNull Intent intent) {
    return binder;
  }

  private static void closeQuietly(final @Nullable Closeable closeable) {
    if (closeable != null) {
      try {
        closeable.close();
      } catch (IOException ignored) {
        // ignored
      }
    }
  }

  private static @Nullable Connection configureService(
      final @NotNull Context context,
      final @NotNull Intent intent,
      final @NotNull ILogger logger,
      final @NotNull ISentryExecutorService executorService,
      final @NotNull String nativeDatabasePath,
      final @Nullable String nativeLibraryDir,
      final int appPid,
      final long appTid,
      final boolean tombstoneEnabled,
      final boolean debug,
      final long shutdownTimeoutMillis,
      final @NotNull ArrayList<String> includes,
      final @NotNull ArrayList<String> excludes,
      final @NotNull ServiceEnds ends) {
    // a foreground app raises the service process only to visible without BIND_IMPORTANT
    final int flags = Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT;

    final Connection connection =
        new Connection() {
          private volatile boolean configured;

          @Override
          public void onServiceConnected(
              final @NotNull ComponentName name, final @NotNull IBinder service) {
            if (!ends.take()) {
              // a restarted or late service process has no daemon for this app
              if (reattach(
                  service,
                  logger,
                  nativeDatabasePath,
                  nativeLibraryDir,
                  appPid,
                  appTid,
                  tombstoneEnabled,
                  debug,
                  shutdownTimeoutMillis,
                  includes,
                  excludes)) {
                configured = true;
              }
              return;
            }
            configured =
                transactConfigure(
                    service,
                    nativeDatabasePath,
                    nativeLibraryDir,
                    ends.shm,
                    appPid,
                    appTid,
                    tombstoneEnabled,
                    debug,
                    shutdownTimeoutMillis,
                    includes,
                    excludes,
                    ends.notifyRead,
                    ends.readyWrite,
                    ends.messageRead);
            ends.close();
            if (!configured) {
              logger.log(SentryLevel.ERROR, "NDK crash service did not configure.");
            }
          }

          @Override
          public void onServiceDisconnected(final @NotNull ComponentName name) {
            logger.log(SentryLevel.ERROR, "NDK crash service disconnected.");
          }

          @Override
          public void onBindingDied(final @NotNull ComponentName name) {
            logger.log(SentryLevel.ERROR, "NDK crash service binding died.");
            // a dead binding does not reconnect, it must be bound again
            if (configured) {
              context.unbindService(this);
              bind(context, intent, flags, this);
            }
          }

          @Override
          public void close() {
            if (ends.take()) {
              ends.close();
            }
          }
        };

    boolean bound = false;
    try {
      bound = bind(context, intent, flags, connection);
    } finally {
      if (!bound) {
        ends.close();
      }
    }
    if (!bound) {
      return null;
    }
    try {
      executorService.schedule(
          () -> {
            if (ends.take()) {
              // without a reader, native sends and the crash handler fail at once
              ends.close();
              logger.log(SentryLevel.ERROR, "NDK crash service did not connect in time.");
            }
          },
          CONNECT_TIMEOUT_MILLIS);
    } catch (RejectedExecutionException e) {
      logger.log(SentryLevel.DEBUG, e, "Failed to schedule the NDK crash service timeout.");
    }
    // stay bound, so the service process keeps the app's importance and is not frozen
    return connection;
  }

  private static boolean bind(
      final @NotNull Context context,
      final @NotNull Intent intent,
      final int flags,
      final @NotNull ServiceConnection connection) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      // deliver callbacks on the binder thread instead of the main thread
      return context.bindService(intent, flags, Runnable::run, connection);
    }
    return context.bindService(intent, connection, flags);
  }

  private static boolean reattach(
      final @NotNull IBinder service,
      final @NotNull ILogger logger,
      final @NotNull String nativeDatabasePath,
      final @Nullable String nativeLibraryDir,
      final int appPid,
      final long appTid,
      final boolean tombstoneEnabled,
      final boolean debug,
      final long shutdownTimeoutMillis,
      final @NotNull ArrayList<String> includes,
      final @NotNull ArrayList<String> excludes) {
    final int shmFd = io.sentry.ndk.SentryNdk.dupCrashShmFd();
    if (shmFd < 0) {
      logger.log(SentryLevel.ERROR, "NDK crash service restarted, but the app can't reattach.");
      return false;
    }

    final ParcelFileDescriptor shm = ParcelFileDescriptor.adoptFd(shmFd);
    ParcelFileDescriptor notifyRead = null;
    ParcelFileDescriptor notifyWrite = null;
    ParcelFileDescriptor readyRead = null;
    ParcelFileDescriptor readyWrite = null;
    ParcelFileDescriptor messageWrite = null;
    ParcelFileDescriptor messageRead = null;
    try {
      final ParcelFileDescriptor[] notifyPipe = ParcelFileDescriptor.createPipe();
      final ParcelFileDescriptor[] readyPipe = ParcelFileDescriptor.createPipe();
      notifyRead = notifyPipe[0];
      notifyWrite = notifyPipe[1];
      readyRead = readyPipe[0];
      readyWrite = readyPipe[1];
      final ParcelFileDescriptor[] messageSocket = ParcelFileDescriptor.createSocketPair();
      messageWrite = messageSocket[0];
      messageRead = messageSocket[1];

      final boolean reattached =
          transactConfigure(
                  service,
                  nativeDatabasePath,
                  nativeLibraryDir,
                  shm,
                  appPid,
                  appTid,
                  tombstoneEnabled,
                  debug,
                  shutdownTimeoutMillis,
                  includes,
                  excludes,
                  notifyRead,
                  readyWrite,
                  messageRead)
              && io.sentry.ndk.SentryNdk.reattachCrashDaemon(
                  notifyWrite.detachFd(), readyRead.detachFd(), messageWrite.detachFd());
      if (reattached) {
        logger.log(SentryLevel.WARNING, "NDK crash service restarted, reattached the app.");
      } else {
        logger.log(SentryLevel.ERROR, "NDK crash service restarted, failed to reattach the app.");
      }
      return reattached;
    } catch (IOException | SecurityException e) {
      logger.log(SentryLevel.ERROR, e, "Failed to reattach to the NDK crash service.");
      return false;
    } finally {
      closeQuietly(shm);
      closeQuietly(notifyRead);
      closeQuietly(notifyWrite);
      closeQuietly(readyRead);
      closeQuietly(readyWrite);
      closeQuietly(messageWrite);
      closeQuietly(messageRead);
    }
  }

  private static boolean transactConfigure(
      final @NotNull IBinder service,
      final @NotNull String nativeDatabasePath,
      final @Nullable String nativeLibraryDir,
      final @NotNull ParcelFileDescriptor shm,
      final int appPid,
      final long appTid,
      final boolean tombstoneEnabled,
      final boolean debug,
      final long shutdownTimeoutMillis,
      final @NotNull ArrayList<String> includes,
      final @NotNull ArrayList<String> excludes,
      final @NotNull ParcelFileDescriptor notifyRead,
      final @NotNull ParcelFileDescriptor readyWrite,
      final @NotNull ParcelFileDescriptor messageRead) {
    final Parcel data = Parcel.obtain();
    final Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(BINDER_DESCRIPTOR);
      data.writeString(nativeDatabasePath);
      data.writeString(nativeLibraryDir);
      data.writeInt(appPid);
      data.writeLong(appTid);
      data.writeInt(tombstoneEnabled ? 1 : 0);
      data.writeInt(debug ? 1 : 0);
      data.writeLong(shutdownTimeoutMillis);
      data.writeStringList(includes);
      data.writeStringList(excludes);
      data.writeFileDescriptor(notifyRead.getFileDescriptor());
      data.writeFileDescriptor(readyWrite.getFileDescriptor());
      data.writeFileDescriptor(messageRead.getFileDescriptor());
      data.writeFileDescriptor(shm.getFileDescriptor());
      if (!service.transact(TRANSACTION_CONFIGURE, data, reply, 0)) {
        return false;
      }
      reply.readException();
      return reply.readInt() == 1;
    } catch (RemoteException | RuntimeException ignored) {
      // readException() rethrows whatever the service process threw, the NDK integration then
      // doesn't start
      return false;
    } finally {
      data.recycle();
      reply.recycle();
    }
  }

  @VisibleForTesting
  boolean configureDaemon(
      final @Nullable String nativeDatabasePath,
      final @Nullable String nativeLibraryDir,
      final @Nullable ParcelFileDescriptor shm,
      final int appPid,
      final long appTid,
      final boolean tombstoneEnabled,
      final boolean debug,
      final long shutdownTimeoutMillis,
      final @Nullable ArrayList<String> includes,
      final @Nullable ArrayList<String> excludes,
      final @Nullable ParcelFileDescriptor notifyRead,
      final @Nullable ParcelFileDescriptor readyWrite,
      final @Nullable ParcelFileDescriptor messageRead) {
    if (nativeDatabasePath == null
        || shm == null
        || notifyRead == null
        || readyWrite == null
        || messageRead == null
        || appPid < 0) {
      closeQuietly(shm);
      closeQuietly(notifyRead);
      closeQuietly(readyWrite);
      closeQuietly(messageRead);
      return false;
    }

    final DaemonConfig config =
        new DaemonConfig(
            nativeLibraryDir,
            shm.detachFd(),
            notifyRead.detachFd(),
            readyWrite.detachFd(),
            messageRead.detachFd(),
            appPid,
            appTid,
            shutdownTimeoutMillis,
            includes != null ? includes : new ArrayList<>(),
            excludes != null ? excludes : new ArrayList<>(),
            tombstoneEnabled,
            debug);
    // a relaunched app configures while the previous daemon may still be finishing
    new Thread(() -> runDaemonWorker(config), "SentryNdkCrashService").start();
    return true;
  }

  private void runDaemonWorker(final @NotNull DaemonConfig config) {
    final SentryAndroidOptions options = new SentryAndroidOptions();
    options.setLogger(new AndroidLogger("SentryNdkCrash"));
    options.setDebug(config.debug);

    try {
      if (config.notifyReadFd < 0 || config.readyWriteFd < 0 || config.messageReadFd < 0) {
        return;
      }

      // keeps going after onDestroy, a crashed app's binding goes away mid-crash
      try (final @Nullable CrashDaemon daemon =
              io.sentry.ndk.SentryNdk.runCrashDaemon(
                  config.appPid,
                  config.appTid,
                  config.notifyReadFd,
                  config.readyWriteFd,
                  config.messageReadFd,
                  config.shmFd)) {
        if (daemon == null) {
          return;
        }
        final @Nullable String envelopePath = daemon.getEnvelopePath();
        if (envelopePath == null) {
          return;
        }

        final File envelope = new File(envelopePath);
        final @Nullable MergedEnvelope mergedEnvelope =
            config.tombstoneEnabled ? waitForMergedEnvelope(options, envelope, config) : null;
        if (mergedEnvelope != null) {
          // native keeps the envelope for the next launch until it is sent
          try {
            writeLastTombstoneMarkers(
                AndroidEnvelopeCache.getExitMarkersDir(this),
                envelope,
                mergedEnvelope.tombstoneTimestamp);
          } catch (IOException e) {
            options.getLogger().log(SentryLevel.DEBUG, e, "Failed to write the tombstone marker.");
          }
        }
        final @Nullable File mergedFile = mergedEnvelope != null ? mergedEnvelope.file : null;
        if (mergedFile == null && config.tombstoneEnabled) {
          options
              .getLogger()
              .log(SentryLevel.DEBUG, "Sending NDK crash without tombstone enrichment.");
        }

        final CrashDaemon.SendResult result =
            daemon.sendEnvelope(
                mergedFile != null ? mergedFile.getPath() : envelope.getPath(),
                config.shutdownTimeoutMillis);
        if (result == CrashDaemon.SendResult.FAILED) {
          options.getLogger().log(SentryLevel.DEBUG, "Failed to send NDK crash envelope.");
        }
      }
    } catch (InterruptedException e) {
      options.getLogger().log(SentryLevel.DEBUG, e, "Error running NDK crash service.");
    }
  }

  @SuppressLint("NewApi")
  private @Nullable MergedEnvelope waitForMergedEnvelope(
      final @NotNull SentryAndroidOptions options,
      final @NotNull File envelope,
      final @NotNull DaemonConfig config)
      throws InterruptedException {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
      return null;
    }

    final @Nullable NativeEnvelope nativeEnvelope = readNativeEnvelope(options, envelope);
    final @Nullable Date nativeTimestamp =
        nativeEnvelope != null ? nativeEnvelope.event.getTimestamp() : null;
    if (nativeTimestamp == null) {
      return null;
    }

    // the app exits once its tombstone is written, a later exit would not match
    final @NotNull Deadline deadline =
        Deadline.after(options.getMonotonicTicker(), MATCH_TOLERANCE_MILLIS, TimeUnit.MILLISECONDS);
    while (true) {
      final @Nullable ApplicationExitInfo exitInfo =
          findMatchingExitInfo(options, nativeTimestamp, config.appPid);
      if (exitInfo != null) {
        if (exitInfo.getReason() != ApplicationExitInfo.REASON_CRASH_NATIVE) {
          return null;
        }
        try {
          final @Nullable MergedEnvelope mergedEnvelope =
              processEnvelope(options, envelope, nativeEnvelope, exitInfo, config);
          if (mergedEnvelope != null) {
            return mergedEnvelope;
          }
        } catch (Exception e) {
          // the tombstone comes from the system and parsing it can throw anything, the crash is
          // then sent without it
          ExceptionUtils.rethrowIfFatal(e);
          options.getLogger().log(SentryLevel.DEBUG, e, "Failed to merge NDK tombstone envelope.");
          return new MergedEnvelope(null, exitInfo.getTimestamp());
        }
      }

      final long remainingMillis = deadline.remaining(TimeUnit.MILLISECONDS);
      if (remainingMillis <= 0) {
        return exitInfo != null ? new MergedEnvelope(null, exitInfo.getTimestamp()) : null;
      }
      Thread.sleep(Math.min(POLL_INTERVAL_MILLIS, remainingMillis));
    }
  }

  @SuppressLint("NewApi")
  private @Nullable MergedEnvelope processEnvelope(
      final @NotNull SentryAndroidOptions options,
      final @NotNull File file,
      final @NotNull NativeEnvelope nativeEnvelope,
      final @NotNull ApplicationExitInfo exitInfo,
      final @NotNull DaemonConfig config)
      throws Exception {
    try (final @Nullable InputStream tombstoneInputStream = exitInfo.getTraceInputStream()) {
      if (tombstoneInputStream == null) {
        return null;
      }

      final SentryEvent tombstoneEvent;
      try (final TombstoneParser parser =
          new TombstoneParser(
              tombstoneInputStream,
              config.inAppIncludes,
              config.inAppExcludes,
              config.nativeLibraryDir)) {
        tombstoneEvent = parser.parse();
      }
      tombstoneEvent.setTimestamp(DateUtils.getDateTime(exitInfo.getTimestamp()));

      TombstoneIntegration.TombstonePolicy.mergeNativeCrashes(nativeEnvelope.event, tombstoneEvent);
      final File mergedEnvelope = writeMergedEnvelope(options, file, nativeEnvelope);
      return new MergedEnvelope(mergedEnvelope, exitInfo.getTimestamp());
    }
  }

  @VisibleForTesting
  @SuppressLint("NewApi")
  @Nullable
  ApplicationExitInfo findMatchingExitInfo(
      final @NotNull SentryAndroidOptions options,
      final @NotNull Date nativeTimestamp,
      final int pid) {
    final @Nullable ActivityManager activityManager =
        (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
    if (activityManager == null) {
      return null;
    }

    final List<ApplicationExitInfo> exitInfos =
        activityManager.getHistoricalProcessExitReasons(null, 0, 10);
    ApplicationExitInfo bestMatch = null;
    long bestDiff = Long.MAX_VALUE;
    for (ApplicationExitInfo exitInfo : exitInfos) {
      if (exitInfo.getPid() != pid) {
        continue;
      }
      final long diff = Math.abs(exitInfo.getTimestamp() - nativeTimestamp.getTime());
      if (diff < bestDiff) {
        bestDiff = diff;
        bestMatch = exitInfo;
      }
    }

    if (bestMatch != null && bestDiff <= MATCH_TOLERANCE_MILLIS) {
      options
          .getLogger()
          .log(SentryLevel.DEBUG, "Matched NDK tombstone with diff %d ms.", bestDiff);
      return bestMatch;
    }
    return null;
  }

  private @Nullable NativeEnvelope readNativeEnvelope(
      final @NotNull SentryAndroidOptions options, final @NotNull File file) {
    try (final InputStream stream = new BufferedInputStream(new FileInputStream(file))) {
      final @Nullable SentryEnvelope envelope = options.getEnvelopeReader().read(stream);
      if (envelope == null) {
        return null;
      }
      for (SentryEnvelopeItem item : envelope.getItems()) {
        if (item.getHeader().getType() != SentryItemType.Event) {
          continue;
        }
        final @Nullable SentryEvent event = item.getEvent(options.getSerializer());
        if (event != null && "native".equals(event.getPlatform())) {
          return new NativeEnvelope(envelope, event);
        }
      }
    } catch (Exception e) {
      // getEvent() throws Exception, the crash is then sent without tombstone enrichment
      ExceptionUtils.rethrowIfFatal(e);
      options.getLogger().log(SentryLevel.DEBUG, e, "Failed to read NDK envelope.");
    }
    return null;
  }

  private @NotNull File writeMergedEnvelope(
      final @NotNull SentryAndroidOptions options,
      final @NotNull File sourceFile,
      final @NotNull NativeEnvelope nativeEnvelope)
      throws Exception {
    final List<SentryEnvelopeItem> items = new ArrayList<>();
    items.add(SentryEnvelopeItem.fromEvent(options.getSerializer(), nativeEnvelope.event));
    for (SentryEnvelopeItem item : nativeEnvelope.envelope.getItems()) {
      if (item.getHeader().getType() != SentryItemType.Event) {
        items.add(item);
      }
    }

    final SentryEnvelope mergedEnvelope =
        new SentryEnvelope(nativeEnvelope.envelope.getHeader(), items);
    final File mergedFile = new File(sourceFile.getPath() + MERGED_SUFFIX);
    final File tmpFile = new File(mergedFile.getPath() + ".tmp");
    try (final OutputStream outputStream = new FileOutputStream(tmpFile)) {
      options.getSerializer().serialize(mergedEnvelope, outputStream);
    }
    if (!tmpFile.renameTo(mergedFile)) {
      throw new IllegalStateException("Failed to publish merged envelope");
    }
    options.getLogger().log(SentryLevel.DEBUG, "Wrote merged NDK tombstone envelope.");
    return mergedFile;
  }

  // workers for concurrent crashes must not move the marker back
  private static synchronized void writeLastTombstoneMarkers(
      final @NotNull File exitMarkersDir, final @NotNull File envelopeFile, final long timestamp)
      throws IOException {
    if (!FileUtils.createDirectory(exitMarkersDir)) {
      throw new IOException("Failed to create " + exitMarkersDir.getPath());
    }
    writeLastTombstoneMarker(
        new File(exitMarkersDir, AndroidEnvelopeCache.LAST_TOMBSTONE_REPORT), timestamp);

    // SDK versions before 9.0.0 read the marker from the cache dir, so a downgrade must not report
    // this tombstone again
    final @Nullable File runDir = envelopeFile.getParentFile();
    final @Nullable File nativeDir = runDir != null ? runDir.getParentFile() : null;
    final @Nullable File cacheDir = nativeDir != null ? nativeDir.getParentFile() : null;
    if (cacheDir != null) {
      writeLastTombstoneMarker(
          new File(cacheDir, AndroidEnvelopeCache.LAST_TOMBSTONE_REPORT), timestamp);
    }
  }

  private static void writeLastTombstoneMarker(final @NotNull File marker, final long timestamp)
      throws IOException {
    final @Nullable String lastTimestamp = FileUtils.readText(marker);
    try {
      if (lastTimestamp != null && Long.parseLong(lastTimestamp.trim()) >= timestamp) {
        return;
      }
    } catch (NumberFormatException ignored) {
      // overwrite an invalid marker
    }
    try (final OutputStream outputStream = new FileOutputStream(marker)) {
      outputStream.write(String.valueOf(timestamp).getBytes("UTF-8"));
    }
  }

  private static final class NativeEnvelope {
    private final @NotNull SentryEnvelope envelope;
    private final @NotNull SentryEvent event;

    private NativeEnvelope(
        final @NotNull SentryEnvelope envelope, final @NotNull SentryEvent event) {
      this.envelope = envelope;
      this.event = event;
    }
  }

  private static final class MergedEnvelope {
    // null when the matched tombstone did not merge, the native event still reports its crash
    private final @Nullable File file;
    private final long tombstoneTimestamp;

    private MergedEnvelope(final @Nullable File file, final long tombstoneTimestamp) {
      this.file = file;
      this.tombstoneTimestamp = tombstoneTimestamp;
    }
  }

  private static final class DaemonConfig {
    private final @Nullable String nativeLibraryDir;
    private final int shmFd;
    private final int notifyReadFd;
    private final int readyWriteFd;
    private final int messageReadFd;
    private final int appPid;
    private final long appTid;
    private final long shutdownTimeoutMillis;
    private final @NotNull List<String> inAppIncludes;
    private final @NotNull List<String> inAppExcludes;
    private final boolean tombstoneEnabled;
    private final boolean debug;

    private DaemonConfig(
        final @Nullable String nativeLibraryDir,
        final int shmFd,
        final int notifyReadFd,
        final int readyWriteFd,
        final int messageReadFd,
        final int appPid,
        final long appTid,
        final long shutdownTimeoutMillis,
        final @NotNull List<String> inAppIncludes,
        final @NotNull List<String> inAppExcludes,
        final boolean tombstoneEnabled,
        final boolean debug) {
      this.nativeLibraryDir = nativeLibraryDir;
      this.shmFd = shmFd;
      this.notifyReadFd = notifyReadFd;
      this.readyWriteFd = readyWriteFd;
      this.messageReadFd = messageReadFd;
      this.appPid = appPid;
      this.appTid = appTid;
      this.shutdownTimeoutMillis = shutdownTimeoutMillis;
      this.inAppIncludes = inAppIncludes;
      this.inAppExcludes = inAppExcludes;
      this.tombstoneEnabled = tombstoneEnabled;
      this.debug = debug;
    }
  }

  // closes the service's ends of the crash IPC unless a connection took them
  abstract static class Connection implements ServiceConnection, Closeable {
    @Override
    public abstract void close();
  }

  // the service's ends of the crash IPC, handed over on the first connection or closed
  private static final class ServiceEnds {
    private final @NotNull AtomicBoolean taken = new AtomicBoolean();
    private final @NotNull ParcelFileDescriptor shm;
    private final @NotNull ParcelFileDescriptor notifyRead;
    private final @NotNull ParcelFileDescriptor readyWrite;
    private final @NotNull ParcelFileDescriptor messageRead;

    private ServiceEnds(
        final @NotNull ParcelFileDescriptor shm,
        final @NotNull ParcelFileDescriptor notifyRead,
        final @NotNull ParcelFileDescriptor readyWrite,
        final @NotNull ParcelFileDescriptor messageRead) {
      this.shm = shm;
      this.notifyRead = notifyRead;
      this.readyWrite = readyWrite;
      this.messageRead = messageRead;
    }

    private boolean take() {
      return taken.compareAndSet(false, true);
    }

    private void close() {
      closeQuietly(shm);
      closeQuietly(notifyRead);
      closeQuietly(readyWrite);
      closeQuietly(messageRead);
    }
  }
}
