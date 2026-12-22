package io.sentry.android.replay.capture

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.graphics.Bitmap
import io.sentry.DataCategory.All
import io.sentry.DataCategory.Replay
import io.sentry.DateUtils
import io.sentry.IScopes
import io.sentry.SentryLevel.DEBUG
import io.sentry.SentryLevel.ERROR
import io.sentry.SentryLevel.INFO
import io.sentry.SentryOptions
import io.sentry.SentryReplayEvent.ReplayType.BUFFER
import io.sentry.android.replay.ReplayCache
import io.sentry.android.replay.ScreenshotRecorderConfig
import io.sentry.android.replay.capture.CaptureStrategy.Companion.rotateEvents
import io.sentry.android.replay.capture.CaptureStrategy.ReplaySegment
import io.sentry.android.replay.util.ReplayRunnable
import io.sentry.clientreport.DiscardReason.RATELIMIT_BACKOFF
import io.sentry.protocol.SentryId
import io.sentry.time.Deadline
import io.sentry.time.EpochClock
import io.sentry.time.MonotonicTicker
import java.io.File
import java.util.Date
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit.MILLISECONDS

/**
 * Records a rolling `errorReplayDuration` window: segments are encoded but held in memory, and
 * frames and segments older than the window are dropped on every screenshot. Used when the session
 * is not sampled by `sessionSampleRate` but `onErrorSampleRate` is set.
 *
 * Nothing is sent until [captureReplay] flushes the buffer for an error — sampled per error against
 * `onErrorSampleRate`, unlike session mode which samples once at start. After a successful flush
 * [convert] hands over to a [SessionCaptureStrategy] so the rest of the session is recorded live.
 *
 * Since nothing is in flight, `ReplayIntegration` deliberately keeps this strategy recording while
 * rate-limited, so the buffer stays warm for when the limit expires.
 */
@SuppressLint("UseRequiresApi")
@TargetApi(26)
internal class BufferCaptureStrategy
@Suppress("LongParameterList")
constructor(
  private val options: SentryOptions,
  private val scopes: IScopes?,
  private val epochClock: EpochClock,
  private val ticker: MonotonicTicker,
  executor: ScheduledExecutorService,
  persistingExecutor: ScheduledExecutorService,
  replayCacheProvider: ((replayId: SentryId) -> ReplayCache)? = null,
) :
  BaseCaptureStrategy(
    options,
    scopes,
    epochClock,
    ticker,
    executor,
    persistingExecutor,
    replayCacheProvider = replayCacheProvider,
  ) {
  // TODO: capture envelopes for buffered segments instead, but don't send them until buffer is
  // triggered
  private val bufferedSegments = mutableListOf<BufferedSegment>()

  internal companion object {
    private const val TAG = "BufferCaptureStrategy"
    private const val ENVELOPE_PROCESSING_DELAY: Long = 100L
  }

  override fun pause() {
    createCurrentSegment("pause") { segment -> buffer(segment) }
    super.pause()
  }

  override fun stop() {
    val replayCacheDir = cache?.replayCacheDir
    replayExecutor.submit(
      ReplayRunnable("$TAG.stop") {
        ReplayCache.deleteExceptSegmentVideos(replayCacheDir)
        currentSegment = -1
      },
    )
    super.stop()
  }

  override fun captureReplay(isTerminating: Boolean, onSegmentSent: (Int, Date?) -> Unit) {
    if (isTerminating) {
      this.isTerminating.set(true)
      // avoid capturing replay, because the video will be malformed
      options.logger.log(
        DEBUG,
        "Not capturing replay for crashed event, will be captured on next launch",
      )
      return
    }

    if (isReplayRateLimited()) {
      // the segment envelopes would be dropped by the transport anyway, so don't waste resources
      // encoding videos that will only be discarded
      options.logger.log(INFO, "Replay is rate-limited, not capturing for event")
      // one lost event per flush, not per segment: the transport would have counted the current
      // segment plus every buffered one, but a flush only ever loses a single replay from the
      // user's perspective. Under-reporting here is preferable to making replay look like it
      // dropped data it never held.
      options.clientReportRecorder.recordLostEvent(RATELIMIT_BACKOFF, Replay)
      return
    }

    createCurrentSegment("capture_replay") { segment ->
      val lastBufferedSegment = bufferedSegments.capture()

      if (segment is ReplaySegment.Created) {
        segment.capture(scopes)
        // pass the sent segment id so the converted strategy advances from what was actually sent
        // rather than a snapshot taken before queued buffer tasks updated currentSegment
        onSegmentSent(segment.replay.segmentId, segment.replay.timestamp)
      } else if (lastBufferedSegment != null) {
        // Keep the converted strategy's current timeline timestamp instead of rewinding to an
        // older or pre-jump buffered segment's end time.
        onSegmentSent(lastBufferedSegment.replay.segmentId, null)
      }
    }
  }

  override fun flush(onSegmentSent: (Int, Date?) -> Unit) = captureReplay(false, onSegmentSent)

  override fun onScreenshotRecorded(
    bitmap: Bitmap?,
    store: ReplayCache.(frameTimestamp: Long) -> Unit,
  ) {
    // have to do it before submitting, otherwise if the queue is busy, the timestamp won't be
    // reflecting the exact time of when it was captured
    val currentConfig = recorderConfig
    val frame = stampFrame()
    // a later frame may move the clock onto a new timeline before this task runs
    val bufferLimit = frame.timestamp - options.sessionReplay.errorReplayDuration
    replayExecutor.submit(
      ReplayRunnable("$TAG.add_frame") {
        // first, so this frame isn't buffered or dropped with the old timeline's
        frame.jump?.let { followJump(it, currentConfig) }
        cache?.store(frame.timestamp)

        screenAtStart = cache?.rotate(bufferLimit)
        // here, not as touches arrive, so a touch stamped on a new timeline can't rotate out the
        // touches of the old one before its frames are buffered
        rotateEvents(currentEvents, bufferLimit)
        bufferedSegments.discardWhere { it.expiry.hasPassed() }
      },
    )
  }

  /**
   * Keeps what was buffered before the jump, as a segment of its own, so an error soon after still
   * sends it. Unless the clock jumped forward by more than the session duration: such a replay
   * would span hours or years, and session mode stops at the same jump.
   */
  private fun followJump(jump: TimelineJump, currentConfig: ScreenshotRecorderConfig?) {
    if (jump.newTimelineStart - jump.oldTimelineEnd > options.sessionReplay.sessionDuration) {
      bufferedSegments.discardWhere { true }
    } else {
      bufferOldTimeline(jump.oldTimelineEnd, currentConfig)
    }
    dropOldTimeline(jump)
  }

  private fun bufferOldTimeline(oldTimelineEnd: Long, currentConfig: ScreenshotRecorderConfig?) {
    val firstFrameTimestamp = cache?.firstFrameTimestamp()
    if (isTerminating.get() || currentConfig == null || firstFrameTimestamp == null) {
      return
    }
    val segment =
      createSegmentInternal(
        oldTimelineEnd - firstFrameTimestamp,
        DateUtils.getDateTime(firstFrameTimestamp),
        currentReplayId,
        currentSegment,
        currentConfig.recordingHeight,
        currentConfig.recordingWidth,
        currentConfig.frameRate,
        currentConfig.bitRate,
      )
    buffer(segment)
  }

  /** Called on the replay executor, while the segment's end is on [executorTimeline]. */
  private fun buffer(segment: ReplaySegment) {
    if (segment is ReplaySegment.Created) {
      // the end is on a timeline a later jump can leave, so the segment ages on the ticker
      val age = executorTimeline.nowMillis() - segment.replay.timestamp.time
      val expiry =
        Deadline.after(ticker, options.sessionReplay.errorReplayDuration - age, MILLISECONDS)
      bufferedSegments += BufferedSegment(segment, expiry)
      currentSegment++
    }
  }

  override fun onConfigurationChanged(recorderConfig: ScreenshotRecorderConfig) {
    createCurrentSegment("configuration_changed") { segment -> buffer(segment) }
    super.onConfigurationChanged(recorderConfig)
  }

  override fun convert(): CaptureStrategy {
    if (isTerminating.get()) {
      options.logger.log(
        DEBUG,
        "Not converting to session mode, because the process is about to terminate",
      )
      return this
    }
    if (isReplayRateLimited()) {
      // captureReplay skipped the flush, so there is nothing to continue in session mode. Staying
      // in buffer mode keeps the rolling buffer warm, so the next error after the rate limit
      // expires can send a complete replay starting at segment 0.
      options.logger.log(DEBUG, "Not converting to session mode, because replay is rate-limited")
      return this
    }
    // we hand over replayExecutor and persistingExecutor to the new strategy to preserve order of
    // execution, and the timeline, which the segments about to be flushed are on
    val captureStrategy =
      SessionCaptureStrategy(
        options,
        scopes,
        epochClock,
        ticker,
        replayExecutor,
        persistingExecutor,
        replayCacheProvider,
        continuedTimeline = clock.timeline,
      )
    captureStrategy.recorderConfig = recorderConfig
    // Start at 0; captureReplay's onSegmentSent sets the exact next ID from the last sent segment
    // on replayExecutor before any session segment runs, and 0 is right if nothing ends up sent.
    captureStrategy.start(
      segmentId = 0,
      replayId = currentReplayId,
      replayType = BUFFER,
    )
    return captureStrategy
  }

  private fun isReplayRateLimited(): Boolean =
    scopes?.rateLimiter?.let {
      it.isActiveForCategory(All) || it.isActiveForCategory(Replay)
    } == true

  private fun deleteFile(file: File?) {
    if (file == null) {
      return
    }
    try {
      if (!file.delete()) {
        options.logger.log(ERROR, "Failed to delete replay segment: %s", file.absolutePath)
      }
    } catch (e: Throwable) {
      options.logger.log(ERROR, e, "Failed to delete replay segment: %s", file.absolutePath)
    }
  }

  private fun MutableList<BufferedSegment>.capture(): ReplaySegment.Created? {
    var lastCaptured: ReplaySegment.Created? = null
    var bufferedSegment = removeFirstOrNull()
    while (bufferedSegment != null) {
      bufferedSegment.segment.capture(scopes)
      lastCaptured = bufferedSegment.segment
      bufferedSegment = removeFirstOrNull()
      // a short delay between processing envelopes to avoid bursting our server and hitting
      // another rate limit https://develop.sentry.dev/sdk/features/#additional-capabilities
      // InterruptedException will be handled by the outer try-catch
      Thread.sleep(ENVELOPE_PROCESSING_DELAY)
    }
    return lastCaptured
  }

  private fun MutableList<BufferedSegment>.discardWhere(predicate: (BufferedSegment) -> Boolean) {
    // TODO: can be a single while-loop
    var removed = false
    removeAll {
      if (predicate(it)) {
        currentSegment--
        deleteFile(it.segment.replay.videoFile)
        removed = true
        return@removeAll true
      }
      return@removeAll false
    }
    if (removed) {
      // shift segmentIds after rotating buffered segments
      forEachIndexed { index, buffered -> buffered.segment.setSegmentId(index) }
    }
  }

  /**
   * A segment held for the next error. It can be that it is half-way older than the buffer, but it
   * is only dropped at [expiry], when its end is.
   */
  private class BufferedSegment(val segment: ReplaySegment.Created, val expiry: Deadline)

  private fun createCurrentSegment(taskName: String, onSegmentCreated: (ReplaySegment) -> Unit) {
    val currentConfig = recorderConfig
    if (currentConfig == null) {
      options.logger.log(
        DEBUG,
        "Recorder config is not set, not creating segment for task: $taskName",
      )
      return
    }
    val errorReplayDuration = options.sessionReplay.errorReplayDuration
    val requestTime = RequestTime()
    val replayId = currentReplayId

    replayExecutor.submit(
      ReplayRunnable("$TAG.$taskName") {
        // read here, behind queued frames, on the timeline of the frames this task finds
        val now = requestTime.millis()
        val currentSegmentTimestamp =
          cache?.firstFrameTimestamp()?.let {
            // in buffer mode we have to set the timestamp of the first frame as the actual start
            DateUtils.getDateTime(it)
          } ?: DateUtils.getDateTime(now - errorReplayDuration)
        val duration = now - currentSegmentTimestamp.time
        val segment =
          createSegmentInternal(
            duration,
            currentSegmentTimestamp,
            replayId,
            currentSegment,
            currentConfig.recordingHeight,
            currentConfig.recordingWidth,
            currentConfig.frameRate,
            currentConfig.bitRate,
          )
        onSegmentCreated(segment)
      },
    )
  }
}
