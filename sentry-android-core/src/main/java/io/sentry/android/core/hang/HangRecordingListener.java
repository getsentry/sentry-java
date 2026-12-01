package io.sentry.android.core.hang;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@ApiStatus.Internal
public interface HangRecordingListener {

  /**
   * A hang started. Must be fast, no IO.
   *
   * @return what this listener needs from the recording of this hang, or null for nothing
   */
  @Nullable
  // TODO ADAM: Thoughts about passing the request when the listener is registered, or do we need dynamic configuration? Fwiw, the former is the API shape I would expect, viz, register a listen when you want to be updated (plus possibly a config informing the hang recorder what info you're interested in), and then unregister when you're no longer interested.
  HangRecordingRequest onHangStarted();

  /**
   * The record of a hang for which this listener asked for a record in {@link #onHangStarted()}.
   *
   * <p>The listener gets the record also if it unsubscribed during the hang or before the delivery.
   * Only the last {@link HangManager#unsubscribe(HangRecordingListener)} drops an open hang without
   * a record.
   */
  // TODO ADAM: Thoughts about having the caller of `HangManager.subscribe()` decide whether or not to persist the HangRecord? That'd let us get rid of the notion of a HangRecordingRequest altogether (as subscription itself could signal interest in receiving a record).
  void onHangRecorded(@NotNull HangRecord record);
}
