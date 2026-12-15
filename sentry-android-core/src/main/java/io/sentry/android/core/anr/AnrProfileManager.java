package io.sentry.android.core.anr;

import static io.sentry.SentryLevel.ERROR;

import io.sentry.ILogger;
import io.sentry.SentryOptions;
import io.sentry.android.core.hang.HangManager;
import io.sentry.util.Objects;
import io.sentry.vendor.tape.ObjectQueue;
import io.sentry.vendor.tape.QueueFile;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@ApiStatus.Internal
public final class AnrProfileManager implements AutoCloseable {

  /**
   * Enough for all samples of one hang. A hang is sampled for at most {@link
   * HangManager#DEFAULT_MAX_RECORDING_TIME_MS} from its start, its first sample comes after more
   * than {@link HangManager#DEFAULT_SUSPICIOUS_THRESHOLD_MS}, and the ticks are at least {@link
   * HangManager#DEFAULT_POLLING_INTERVAL_MS} apart, so a hang has at most 117 samples. The hang
   * manager does not stop at this count; a full file drops its oldest entry.
   */
  public static final int MAX_NUM_STACKTRACES = 120;

  @NotNull private final ObjectQueue<AnrStackTrace> queue;

  public AnrProfileManager(final @NotNull SentryOptions options) {
    this(
        options,
        new File(
            Objects.requireNonNull(options.getCacheDirPath(), "cacheDirPath is required"),
            "anr_profile"));
  }

  public AnrProfileManager(final @NotNull SentryOptions options, final @NotNull File file) {
    final @NotNull ILogger logger = options.getLogger();

    @Nullable QueueFile queueFile = null;
    try {
      try {
        queueFile = new QueueFile.Builder(file).size(MAX_NUM_STACKTRACES).build();
      } catch (IOException e) {
        // if file is corrupted we simply delete it and try to create it again
        if (!file.delete()) {
          throw new IOException("Could not delete file");
        }
        queueFile = new QueueFile.Builder(file).size(MAX_NUM_STACKTRACES).build();
      }
    } catch (IOException e) {
      logger.log(ERROR, "Failed to create stacktrace queue", e);
    }

    if (queueFile == null) {
      queue = ObjectQueue.createEmpty();
    } else {
      queue =
          ObjectQueue.create(
              queueFile,
              new ObjectQueue.Converter<AnrStackTrace>() {
                @Override
                public @Nullable AnrStackTrace from(final byte[] source) throws IOException {
                  // no need to close the streams since they are backed by byte arrays and don't
                  // hold any resources
                  final @NotNull ByteArrayInputStream bis = new ByteArrayInputStream(source);
                  final @NotNull DataInputStream dis = new DataInputStream(bis);
                  return AnrStackTrace.deserialize(dis);
                }

                @Override
                public void toStream(
                    final @NotNull AnrStackTrace value, final @NotNull OutputStream sink)
                    throws IOException {
                  try (final @NotNull DataOutputStream dos = new DataOutputStream(sink)) {
                    value.serialize(dos);
                    dos.flush();
                    sink.flush();
                  }
                }
              });
    }
  }

  public void clear() throws IOException {
    queue.clear();
  }

  public void add(AnrStackTrace trace) throws IOException {
    queue.add(trace);
  }

  @NotNull
  public AnrProfile load() throws IOException {
    return new AnrProfile(queue.asList());
  }

  @Override
  public void close() throws IOException {
    queue.close();
  }
}
