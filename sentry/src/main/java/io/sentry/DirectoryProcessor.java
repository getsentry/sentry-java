package io.sentry;

import static io.sentry.SentryLevel.ERROR;

import io.sentry.hints.Cached;
import io.sentry.hints.Enqueable;
import io.sentry.hints.Flushable;
import io.sentry.hints.Retryable;
import io.sentry.hints.SubmissionResult;
import io.sentry.transport.RateLimiter;
import io.sentry.util.ExceptionUtils;
import io.sentry.util.HintUtils;
import io.sentry.vendor.commons.collections.CircularFifoQueue;
import io.sentry.vendor.commons.collections.SynchronizedQueue;
import java.io.File;
import java.util.Arrays;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

abstract class DirectoryProcessor {

  private static final long ENVELOPE_PROCESSING_DELAY = 100L;
  private final @NotNull IScopes scopes;
  private final @NotNull ILogger logger;
  private final long flushTimeoutMillis;
  private final Queue<String> processedEnvelopes;
  private final @Nullable Runnable onPriorityFilesProcessed;

  DirectoryProcessor(
      final @NotNull IScopes scopes,
      final @NotNull ILogger logger,
      final long flushTimeoutMillis,
      final int maxQueueSize) {
    this(scopes, logger, flushTimeoutMillis, maxQueueSize, null);
  }

  DirectoryProcessor(
      final @NotNull IScopes scopes,
      final @NotNull ILogger logger,
      final long flushTimeoutMillis,
      final int maxQueueSize,
      final @Nullable Runnable onPriorityFilesProcessed) {
    this.scopes = scopes;
    this.logger = logger;
    this.flushTimeoutMillis = flushTimeoutMillis;
    this.processedEnvelopes =
        SynchronizedQueue.synchronizedQueue(new CircularFifoQueue<>(maxQueueSize));
    this.onPriorityFilesProcessed = onPriorityFilesProcessed;
  }

  public void processDirectory(final @NotNull File directory) {
    boolean priorityCallbackInvoked = false;
    try {
      logger.log(SentryLevel.DEBUG, "Processing dir. %s", directory.getAbsolutePath());

      final File[] filteredListFiles = directory.listFiles((d, name) -> isRelevantFileName(name));
      if (filteredListFiles == null) {
        logger.log(
            SentryLevel.ERROR,
            "Cache dir %s is null or is not a directory.",
            directory.getAbsolutePath());
        return;
      }

      final int priorityCount = partitionPriorityFiles(filteredListFiles);
      if (priorityCount == 0) {
        invokePriorityCallback();
        priorityCallbackInvoked = true;
      }

      logger.log(
          SentryLevel.DEBUG,
          "Processing %d items from cache dir %s",
          filteredListFiles.length,
          directory.getAbsolutePath());

      for (int i = 0; i < filteredListFiles.length; i++) {
        if (i == priorityCount && !priorityCallbackInvoked) {
          invokePriorityCallback();
          priorityCallbackInvoked = true;
        }

        final File file = filteredListFiles[i];
        // it ignores .sentry-native database folder and new ones that might come up
        if (!file.isFile()) {
          logger.log(SentryLevel.DEBUG, "File %s is not a File.", file.getAbsolutePath());
          continue;
        }

        final String filePath = file.getAbsolutePath();
        // if envelope has already been submitted into the transport queue, we don't process it
        // again
        if (processedEnvelopes.contains(filePath)) {
          logger.log(
              SentryLevel.DEBUG,
              "File '%s' has already been processed so it will not be processed again.",
              filePath);
          continue;
        }

        // in case there's rate limiting active, skip processing
        final @Nullable RateLimiter rateLimiter = scopes.getRateLimiter();
        if (rateLimiter != null && rateLimiter.isActiveForCategory(DataCategory.All)) {
          logger.log(SentryLevel.INFO, "DirectoryProcessor, rate limiting active.");
          return;
        }

        logger.log(SentryLevel.DEBUG, "Processing file: %s", filePath);

        final SendCachedEnvelopeHint cachedHint =
            new SendCachedEnvelopeHint(flushTimeoutMillis, logger, filePath, processedEnvelopes);

        final Hint hint = HintUtils.createWithTypeCheckHint(cachedHint);
        processFile(file, hint);

        if (i < priorityCount && !priorityCallbackInvoked) {
          invokePriorityCallback();
          priorityCallbackInvoked = true;
        }

        // a short delay between processing envelopes to avoid bursting our server and hitting
        // another rate limit https://develop.sentry.dev/sdk/features/#additional-capabilities
        // InterruptedException will be handled by the outer try-catch
        Thread.sleep(ENVELOPE_PROCESSING_DELAY);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      logger.log(
          SentryLevel.INFO,
          e,
          "Thread interrupted during processing '%s'",
          directory.getAbsolutePath());
    } catch (Throwable e) {
      // Processing a file deserializes data written by an earlier launch, another process or a
      // hybrid SDK and captures it, so we can't know what it throws. The remaining files are left
      // for the next run.
      ExceptionUtils.rethrowIfFatal(e);
      logger.log(SentryLevel.ERROR, e, "Failed processing '%s'", directory.getAbsolutePath());
    } finally {
      if (!priorityCallbackInvoked) {
        invokePriorityCallback();
      }
    }
  }

  private int partitionPriorityFiles(final @NotNull File[] files) {
    int priorityCount = 0;
    for (int i = 0; i < files.length; i++) {
      if (isPriorityFileName(files[i].getName())) {
        if (i != priorityCount) {
          final File tmp = files[priorityCount];
          files[priorityCount] = files[i];
          files[i] = tmp;
        }
        priorityCount++;
      }
    }
    if (priorityCount > 1) {
      // Send the newest priority file first when multiple offline crashes are queued so the
      // latest startup crash has the best chance to finish within the startup flush timeout.
      Arrays.sort(
          files, 0, priorityCount, (f1, f2) -> Long.compare(f2.lastModified(), f1.lastModified()));
    }
    return priorityCount;
  }

  private void invokePriorityCallback() {
    if (onPriorityFilesProcessed != null) {
      onPriorityFilesProcessed.run();
    }
  }

  protected boolean isPriorityFileName(final @Nullable String fileName) {
    return false;
  }

  protected abstract void processFile(final @NotNull File file, final @NotNull Hint hint);

  protected abstract boolean isRelevantFileName(String fileName);

  private static final class SendCachedEnvelopeHint
      implements Cached, Retryable, SubmissionResult, Flushable, Enqueable {
    boolean retry = false;
    boolean succeeded = false;

    private final CountDownLatch latch;
    private final long flushTimeoutMillis;
    private final @NotNull ILogger logger;
    private final @NotNull String filePath;
    private final @NotNull Queue<String> processedEnvelopes;

    SendCachedEnvelopeHint(
        final long flushTimeoutMillis,
        final @NotNull ILogger logger,
        final @NotNull String filePath,
        final @NotNull Queue<String> processedEnvelopes) {
      this.flushTimeoutMillis = flushTimeoutMillis;
      this.filePath = filePath;
      this.processedEnvelopes = processedEnvelopes;
      this.latch = new CountDownLatch(1);
      this.logger = logger;
    }

    @Override
    public boolean isRetry() {
      return retry;
    }

    @Override
    public void setRetry(boolean retry) {
      this.retry = retry;
    }

    @Override
    public boolean waitFlush() {
      try {
        return latch.await(flushTimeoutMillis, TimeUnit.MILLISECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        logger.log(ERROR, "Exception while awaiting on lock.", e);
      }
      return false;
    }

    @Override
    public void setResult(boolean succeeded) {
      this.succeeded = succeeded;
      latch.countDown();
    }

    @Override
    public boolean isSuccess() {
      return succeeded;
    }

    @Override
    public void markEnqueued() {
      processedEnvelopes.add(filePath);
    }
  }
}
