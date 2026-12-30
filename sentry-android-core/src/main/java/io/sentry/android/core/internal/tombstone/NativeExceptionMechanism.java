package io.sentry.android.core.internal.tombstone;

import androidx.annotation.NonNull;
import io.sentry.HybridSdkApi;

/** Mechanism types for native crashes. */
public enum NativeExceptionMechanism {
  @HybridSdkApi
  TOMBSTONE("Tombstone"),
  SIGNAL_HANDLER("signalhandler"),
  TOMBSTONE_MERGED("TombstoneMerged");

  private final @NonNull String value;

  NativeExceptionMechanism(@NonNull final String value) {
    this.value = value;
  }

  @NonNull
  public String getValue() {
    return value;
  }
}
