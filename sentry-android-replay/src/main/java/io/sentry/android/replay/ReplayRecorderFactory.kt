package io.sentry.android.replay

import org.jetbrains.annotations.ApiStatus

/**
 * Creates the [Recorder] that captures session replay frames in place of the replay's own one.
 * Meant for Hybrid SDKs that capture frames themselves.
 */
@ApiStatus.Internal
public fun interface ReplayRecorderFactory {
  /**
   * @param frames takes the frames the returned recorder captures
   * @return the recorder session replay starts, pauses, resumes and stops
   */
  public fun create(frames: ReplayFrameReceiver): Recorder
}

/** Takes session replay frames that a [Recorder] captured as raw pixels. */
@ApiStatus.Internal
public interface ReplayFrameReceiver {
  /**
   * Takes one frame. The receiver owns [pixels] from then on: the caller must not change the array
   * after the call. The frame must be [ScreenshotRecorderConfig.recordingWidth] x
   * [ScreenshotRecorderConfig.recordingHeight] of the config the recorder got last in
   * [Recorder.onConfigurationChanged], or it is cropped or padded in the video.
   *
   * @param pixels [width] * [height] * 4 bytes, in RGBA order, top row first. Alpha is ignored.
   * @param width the frame's width in pixels
   * @param height the frame's height in pixels
   */
  public fun onFrame(pixels: ByteArray, width: Int, height: Int)
}
