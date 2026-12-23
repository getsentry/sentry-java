package io.sentry.android.replay.capture

import android.graphics.Bitmap
import android.view.MotionEvent
import com.google.common.truth.Truth.assertThat
import io.sentry.DataCategory
import io.sentry.Hint
import io.sentry.IScopes
import io.sentry.Scope
import io.sentry.ScopeCallback
import io.sentry.ScopeType
import io.sentry.SentryEnvelope
import io.sentry.SentryEnvelopeHeader
import io.sentry.SentryOptions
import io.sentry.SentryReplayEvent
import io.sentry.SentryReplayEvent.ReplayType
import io.sentry.android.replay.DefaultReplayBreadcrumbConverter
import io.sentry.android.replay.GeneratedVideo
import io.sentry.android.replay.ReplayCache
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_ID
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_REPLAY_ID
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_REPLAY_SCREEN_AT_START
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_REPLAY_TYPE
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_TIMESTAMP
import io.sentry.android.replay.ReplayFrame
import io.sentry.android.replay.ScreenshotRecorderConfig
import io.sentry.android.replay.capture.BufferCaptureStrategyTest.Fixture.Companion.VIDEO_DURATION
import io.sentry.clientreport.DiscardReason
import io.sentry.clientreport.DiscardedEvent
import io.sentry.protocol.SentryId
import io.sentry.rrweb.RRWebEvent
import io.sentry.rrweb.RRWebInteractionEvent
import io.sentry.rrweb.RRWebInteractionEvent.InteractionType
import io.sentry.time.EpochClock
import io.sentry.time.TestMonotonicTicker
import io.sentry.time.Timestamp
import io.sentry.transport.RateLimiter
import java.io.File
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit.DAYS
import java.util.concurrent.TimeUnit.MILLISECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.awaitility.kotlin.await
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class BufferCaptureStrategyTest {
  @get:Rule val tmpDir = TemporaryFolder()

  internal class Fixture {
    companion object {
      const val VIDEO_DURATION = 5000L
    }

    val options =
      SentryOptions().apply {
        setReplayController(
          mock { on { breadcrumbConverter }.thenReturn(DefaultReplayBreadcrumbConverter()) },
        )
      }
    val scope = Scope(options)
    val scopes =
      mock<IScopes> {
        doAnswer { (it.arguments[0] as ScopeCallback).run(scope) }
          .whenever(it)
          .configureScope(any())
        doAnswer { (it.arguments[1] as ScopeCallback).run(scope) }
          .whenever(it)
          .configureScope(anyOrNull<ScopeType>(), any())
      }
    var persistedSegment = LinkedHashMap<String, String?>()
    val replayCache =
      mock<ReplayCache> {
        on { frames }
          .thenReturn(mutableListOf(ReplayFrame(File("1720693523997.jpg"), 1720693523997)))
        on { persistSegmentValues(any(), anyOrNull()) }
          .then { persistedSegment.put(it.arguments[0].toString(), it.arguments[1]?.toString()) }
        on {
            createVideoOf(
              anyLong(),
              anyLong(),
              anyInt(),
              anyInt(),
              anyInt(),
              anyInt(),
              anyInt(),
              any(),
            )
          }
          .thenReturn(GeneratedVideo(File("0.mp4"), 5, VIDEO_DURATION))
      }
    val recorderConfig =
      ScreenshotRecorderConfig(
        recordingWidth = 1080,
        recordingHeight = 1920,
        scaleFactorX = 1f,
        scaleFactorY = 1f,
        frameRate = 1,
        bitRate = 20_000,
      )

    // client report counts are only readable by draining them onto an envelope
    fun discardedEvents(): List<DiscardedEvent> =
      options.clientReportRecorder
        .attachReportToEnvelope(SentryEnvelope(SentryEnvelopeHeader(), emptyList()))
        .items
        .firstOrNull()
        ?.getClientReport(options.serializer)
        ?.discardedEvents
        .orEmpty()

    var now = System.currentTimeMillis()
    val ticker = TestMonotonicTicker()

    /** Time passing: the wall clock and the ticker move together. */
    fun elapse(millis: Long) {
      now += millis
      ticker.advance(millis, MILLISECONDS)
    }

    /** The device clock being changed: only the wall clock moves. */
    fun jumpWallClock(millis: Long) {
      now += millis
    }

    /**
     * Makes [replayCache] keep the frame timestamps added to the returned list, so segments start
     * at the first frame and last as long as requested. Their videos are written to [videoDir].
     */
    fun storeFrames(videoDir: File? = null): MutableList<Long> {
      val frames = mutableListOf<Long>()
      whenever(replayCache.firstFrameTimestamp()).thenAnswer { frames.firstOrNull() }
      whenever(replayCache.rotate(anyLong())).thenAnswer { invocation ->
        frames.removeAll { it < invocation.getArgument<Long>(0) }
        null
      }
      whenever(
          replayCache.createVideoOf(
            anyLong(),
            anyLong(),
            anyInt(),
            anyInt(),
            anyInt(),
            anyInt(),
            anyInt(),
            any(),
          ),
        )
        .thenAnswer {
          val video = File(videoDir, "${it.arguments[2]}.mp4")
          videoDir?.let { video.writeText("video") }
          GeneratedVideo(video, 1, it.arguments[0] as Long)
        }
      return frames
    }

    private val queuedTasks = ArrayDeque<Runnable>()

    /** Runs once in the next submit, before its task is queued, like another thread getting in. */
    var beforeNextSubmit: (() -> Unit)? = null

    /** Holds submitted tasks until [runQueuedTasks], like a busy replay executor. */
    val queuedExecutor =
      mock<ScheduledExecutorService> {
        doAnswer {
            beforeNextSubmit?.also { beforeNextSubmit = null }?.invoke()
            queuedTasks += it.arguments[0] as Runnable
            null
          }
          .whenever(mock)
          .submit(any<Runnable>())
      }

    fun runQueuedTasks() {
      while (queuedTasks.isNotEmpty()) {
        queuedTasks.removeFirst().run()
      }
    }

    fun getSut(
      nowMillis: () -> Long = { now },
      replayCacheDir: File? = null,
      replayExecutor: ScheduledExecutorService = mock {
        whenever(it.submit(any<Runnable>())).doAnswer { invocation ->
          (invocation.arguments[0] as Runnable).run()
          null
        }
      },
    ): BufferCaptureStrategy {
      replayCacheDir?.let { whenever(replayCache.replayCacheDir).thenReturn(it) }
      return BufferCaptureStrategy(
        options,
        scopes,
        EpochClock { Timestamp.ofEpochNanos(MILLISECONDS.toNanos(nowMillis())) },
        ticker,
        replayExecutor,
        mock {
          whenever(it.submit(any<Runnable>())).doAnswer { invocation ->
            (invocation.arguments[0] as Runnable).run()
            null
          }
        },
      ) { _ ->
        replayCache
      }
    }

    fun mockedMotionEvent(action: Int): MotionEvent = mock {
      on { actionMasked }.thenReturn(action)
      on { getPointerId(anyInt()) }.thenReturn(0)
      on { findPointerIndex(anyInt()) }.thenReturn(0)
      on { getX(anyInt()) }.thenReturn(1f)
      on { getY(anyInt()) }.thenReturn(1f)
    }
  }

  private val fixture = Fixture()

  @Test
  fun `start does not set replayId on scope for buffered session`() {
    val strategy = fixture.getSut()
    val replayId = SentryId()

    strategy.start(0, replayId)

    assertEquals(SentryId.EMPTY_ID, fixture.scope.replayId)
    assertEquals(replayId, strategy.currentReplayId)
    assertEquals(0, strategy.currentSegment)
  }

  @Test
  fun `start persists segment values`() {
    val strategy = fixture.getSut()
    val replayId = SentryId()

    strategy.start(0, replayId)

    assertEquals("0", fixture.persistedSegment[SEGMENT_KEY_ID])
    assertEquals(replayId.toString(), fixture.persistedSegment[SEGMENT_KEY_REPLAY_ID])
    assertEquals(ReplayType.BUFFER.toString(), fixture.persistedSegment[SEGMENT_KEY_REPLAY_TYPE])
    assertTrue(fixture.persistedSegment[SEGMENT_KEY_TIMESTAMP]?.isNotEmpty() == true)
  }

  @Test
  fun `pause creates but does not capture current segment`() {
    val strategy = fixture.getSut()
    strategy.start(0, SentryId())
    strategy.onConfigurationChanged(fixture.recorderConfig)

    strategy.pause()

    await.until { strategy.currentSegment == 1 }

    verify(fixture.scopes, never()).captureReplay(any(), any())
    assertEquals(1, strategy.currentSegment)
  }

  @Test
  fun `stop clears replay cache dir`() {
    val replayId = SentryId()
    val currentReplay = File(fixture.options.cacheDirPath, "replay_$replayId").also { it.mkdirs() }

    val strategy = fixture.getSut(replayCacheDir = currentReplay)
    strategy.start(0, replayId)

    strategy.stop()

    verify(fixture.scopes, never()).captureReplay(any(), any())

    assertEquals(SentryId.EMPTY_ID, strategy.currentReplayId)
    assertEquals(-1, strategy.currentSegment)
    assertFalse(currentReplay.exists())
    verify(fixture.replayCache).close()
  }

  @Test
  fun `stop keeps the segment videos and deletes everything else`() {
    val replayId = SentryId()
    // a temporary folder, not options.cacheDirPath: the kept video would outlive the test there
    val currentReplay = tmpDir.newFolder("replay_$replayId")
    val video = File(currentReplay, "0.mp4").also { it.writeText("video") }
    val frame = File(currentReplay, "1727500000000.jpg").also { it.writeText("frame") }

    val strategy = fixture.getSut(replayCacheDir = currentReplay)
    strategy.start(0, replayId)

    strategy.stop()

    assertTrue(video.exists(), "a captured segment's video is still queued for sending")
    assertFalse(frame.exists())
  }

  @Test
  fun `onScreenshotRecorded adds screenshot to cache`() {
    val now = System.currentTimeMillis() + (fixture.options.sessionReplay.errorReplayDuration * 5)
    val strategy = fixture.getSut(nowMillis = { now })
    strategy.start()

    strategy.onScreenshotRecorded(mock<Bitmap>()) { frameTimestamp ->
      assertEquals(now, frameTimestamp)
    }
  }

  @Test
  fun `onScreenshotRecorded rotates screenshots when out of buffer bounds`() {
    val now = System.currentTimeMillis() + (fixture.options.sessionReplay.errorReplayDuration * 5)
    val strategy = fixture.getSut(nowMillis = { now })
    strategy.start()

    strategy.onScreenshotRecorded(mock<Bitmap>()) { frameTimestamp ->
      assertEquals(now, frameTimestamp)
    }
    verify(fixture.replayCache).rotate(eq(now - fixture.options.sessionReplay.errorReplayDuration))
  }

  @Test
  fun `clears the persisted screen when the last named frame leaves the buffer`() {
    val strategy = fixture.getSut()
    strategy.start()
    whenever(fixture.replayCache.rotate(any())).thenReturn("HomeActivity", null)

    strategy.onScreenshotRecorded {}
    assertThat(fixture.persistedSegment[SEGMENT_KEY_REPLAY_SCREEN_AT_START])
      .isEqualTo("HomeActivity")

    strategy.onScreenshotRecorded {}
    assertThat(fixture.persistedSegment[SEGMENT_KEY_REPLAY_SCREEN_AT_START]).isNull()
  }

  @Test
  fun `onConfigurationChanged creates new segment and updates config`() {
    val strategy = fixture.getSut()
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)

    val newConfig = fixture.recorderConfig.copy(recordingHeight = 1080, recordingWidth = 1920)
    strategy.onConfigurationChanged(newConfig)

    await.until { strategy.currentSegment == 1 }

    verify(fixture.scopes, never()).captureReplay(any(), any())
    assertEquals(1, strategy.currentSegment)
  }

  @Test
  fun `convert does nothing when process is terminating`() {
    val strategy = fixture.getSut()
    strategy.start()

    strategy.captureReplay(true) { _, _ -> }

    val converted = strategy.convert()
    assertTrue(converted is BufferCaptureStrategy)
  }

  @Test
  fun `convert stays in buffer mode when rate-limited`() {
    val rateLimiter = mock<RateLimiter> { on { isActiveForCategory(any()) }.thenReturn(true) }
    whenever(fixture.scopes.rateLimiter).thenReturn(rateLimiter)
    val strategy = fixture.getSut()
    strategy.start()

    strategy.captureReplay(false) { _, _ -> }

    val converted = strategy.convert()
    assertTrue(converted is BufferCaptureStrategy)
  }

  @Test
  fun `convert converts to session strategy and sets replayId to scope`() {
    val strategy = fixture.getSut()
    strategy.start()

    val converted = strategy.convert()
    assertTrue(converted is SessionCaptureStrategy)
    assertEquals(strategy.currentReplayId, fixture.scope.replayId)
  }

  @Test
  fun `convert persists buffer replayType when converting to session strategy`() {
    val strategy = fixture.getSut()
    strategy.start()

    val converted = strategy.convert()
    assertEquals(ReplayType.BUFFER, converted.replayType)
  }

  @Test
  fun `createCurrentSegment uses first frame timestamp when available`() {
    val now = System.currentTimeMillis()
    val strategy = fixture.getSut(nowMillis = { now })
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)

    // Stub first frame timestamp and capture the 'from' argument to createVideoOf
    whenever(fixture.replayCache.firstFrameTimestamp()).thenReturn(1234L)

    var capturedFrom: Long = -1
    whenever(
        fixture.replayCache.createVideoOf(
          anyLong(),
          anyLong(),
          anyInt(),
          anyInt(),
          anyInt(),
          anyInt(),
          anyInt(),
          any(),
        ),
      )
      .thenAnswer { invocation ->
        capturedFrom = invocation.arguments[1] as Long
        GeneratedVideo(File("0.mp4"), 5, VIDEO_DURATION)
      }

    strategy.pause()

    assertEquals(1234L, capturedFrom)
    assertEquals(1, strategy.currentSegment)
  }

  @Test
  fun `createCurrentSegment falls back to buffer start when no frames`() {
    val now = System.currentTimeMillis()
    val strategy = fixture.getSut(nowMillis = { now })
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)

    // No frames available
    whenever(fixture.replayCache.firstFrameTimestamp()).thenReturn(null)

    var capturedFrom: Long = -1
    whenever(
        fixture.replayCache.createVideoOf(
          anyLong(),
          anyLong(),
          anyInt(),
          anyInt(),
          anyInt(),
          anyInt(),
          anyInt(),
          any(),
        ),
      )
      .thenAnswer { invocation ->
        capturedFrom = invocation.arguments[1] as Long
        GeneratedVideo(File("0.mp4"), 5, VIDEO_DURATION)
      }

    strategy.pause()

    assertEquals(now - fixture.options.sessionReplay.errorReplayDuration, capturedFrom)
    assertEquals(1, strategy.currentSegment)
  }

  @Test
  fun `captureReplay does not capture segments when rate-limited`() {
    val rateLimiter = mock<RateLimiter> { on { isActiveForCategory(any()) }.thenReturn(true) }
    whenever(fixture.scopes.rateLimiter).thenReturn(rateLimiter)
    val strategy = fixture.getSut()
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)
    strategy.pause()

    strategy.captureReplay(false) { _, _ -> }

    // neither the current nor the buffered segment should be sent while rate-limited
    verify(fixture.scopes, never()).captureReplay(any(), any())
  }

  @Test
  fun `captureReplay records a lost replay event when rate-limited`() {
    val rateLimiter = mock<RateLimiter> { on { isActiveForCategory(any()) }.thenReturn(true) }
    whenever(fixture.scopes.rateLimiter).thenReturn(rateLimiter)
    val strategy = fixture.getSut()
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)
    strategy.pause()

    strategy.captureReplay(false) { _, _ -> }

    val discarded = fixture.discardedEvents()
    assertEquals(1, discarded.size)
    assertEquals(DiscardReason.RATELIMIT_BACKOFF.reason, discarded.first().reason)
    assertEquals(DataCategory.Replay.category, discarded.first().category)
  }

  @Test
  fun `captureReplay does not record a lost replay event when not rate-limited`() {
    val strategy = fixture.getSut()
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)

    strategy.captureReplay(false) { _, _ -> }

    assertTrue(fixture.discardedEvents().none { it.category == DataCategory.Replay.category })
  }

  @Test
  fun `captureReplay captures buffered segments`() {
    var sentSegmentId = -1
    val strategy = fixture.getSut()
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)

    strategy.pause()

    strategy.captureReplay(false) { segmentId, _ -> sentSegmentId = segmentId }

    // buffered + current = 2
    verify(fixture.scopes, times(2)).captureReplay(any(), any())
    assertEquals(1, sentSegmentId)
  }

  @Test
  fun `captureReplay sets new segment timestamp to new strategy after successful creation`() {
    val strategy = fixture.getSut()
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)

    val oldTimestamp = strategy.segmentTimestamp
    whenever(fixture.replayCache.firstFrameTimestamp()).thenReturn(oldTimestamp!!.time)

    strategy.captureReplay(false) { segmentId, newTimestamp ->
      assertEquals(0, segmentId)
      assertEquals(oldTimestamp.time + VIDEO_DURATION, newTimestamp?.time)
    }

    verify(fixture.scopes).captureReplay(any(), any())
  }

  @Test
  fun `captureReplay passes last buffered id and null timestamp when current segment fails`() {
    var sentSegmentId = -1
    var sentTimestamp: java.util.Date? = java.util.Date(0)
    val strategy = fixture.getSut()
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)

    strategy.pause()
    whenever(
        fixture.replayCache.createVideoOf(
          anyLong(),
          anyLong(),
          anyInt(),
          anyInt(),
          anyInt(),
          anyInt(),
          anyInt(),
          any(),
        ),
      )
      .thenReturn(null)

    strategy.captureReplay(false) { segmentId, timestamp ->
      sentSegmentId = segmentId
      sentTimestamp = timestamp
    }

    verify(fixture.scopes, times(1)).captureReplay(any(), any())
    assertEquals(0, sentSegmentId)
    assertThat(sentTimestamp).isNull()
  }

  @Test
  fun `replayId should be set and serialized first`() {
    val strategy = fixture.getSut()
    val replayId = SentryId()

    strategy.start(0, replayId)

    assertEquals(
      replayId.toString(),
      fixture.persistedSegment.values.first(),
      "The replayId must be set first, so when we clean up stale replays" +
        "the current replay cache folder is not being deleted.",
    )
  }

  @Test
  fun `buffered segment keeps its own video after earlier segment expires`() {
    val replayId = SentryId()
    val replayCacheDir = tmpDir.newFolder("replay_$replayId")
    val strategy = fixture.getSut(replayCacheDir = replayCacheDir)
    strategy.start(0, replayId)
    strategy.onConfigurationChanged(fixture.recorderConfig)

    var firstFrameTimestamp = fixture.now
    whenever(fixture.replayCache.firstFrameTimestamp()).thenAnswer { firstFrameTimestamp }

    var encodedCount = 0
    val createdVideos = mutableListOf<File>()
    whenever(
        fixture.replayCache.createVideoOf(
          anyLong(),
          anyLong(),
          anyInt(),
          anyInt(),
          anyInt(),
          anyInt(),
          anyInt(),
          any(),
        ),
      )
      .thenAnswer { invocation ->
        val videoFile = invocation.arguments[7] as File
        videoFile.writeText("video-${encodedCount++}")
        createdVideos += videoFile
        GeneratedVideo(videoFile, 5, VIDEO_DURATION)
      }

    val capturedReplays = mutableListOf<SentryReplayEvent>()
    whenever(fixture.scopes.captureReplay(any(), any())).thenAnswer { invocation ->
      capturedReplays += invocation.arguments[0] as SentryReplayEvent
      SentryId()
    }

    // Buffer segment 0 on pause
    strategy.pause()

    // Buffer segment 1 on configuration change; currentSegment becomes 2
    fixture.elapse(9_000L)
    firstFrameTimestamp = fixture.now
    strategy.onConfigurationChanged(fixture.recorderConfig)

    // Expire segment 0 (bufferLimit = now - 30_000 > segment0 end);
    // segment 1 is renumbered to 0 and currentSegment drops back to 1
    fixture.elapse(30_000L)
    firstFrameTimestamp = fixture.now
    strategy.onScreenshotRecorded {}

    // Error triggers captureReplay: current segment encodes at segmentId 1
    fixture.elapse(1_000L)
    strategy.captureReplay(false) { _, _ -> }

    assertFalse(createdVideos[0].exists())
    assertEquals(2, capturedReplays.size)
    assertEquals(0, capturedReplays[0].segmentId)
    assertEquals(1, capturedReplays[1].segmentId)
    assertNotEquals(capturedReplays[0].videoFile, capturedReplays[1].videoFile)
    assertEquals("video-1", capturedReplays[0].videoFile!!.readText())
    assertEquals("video-2", capturedReplays[1].videoFile!!.readText())
  }

  @Test
  fun `segment buffered at a wall-clock jump keeps its own video after earlier segment expires`() {
    val replayId = SentryId()
    val replayCacheDir = tmpDir.newFolder("replay_$replayId")
    val strategy = fixture.getSut(replayCacheDir = replayCacheDir)
    strategy.start(0, replayId)
    strategy.onConfigurationChanged(fixture.recorderConfig)

    val frames = mutableListOf<Long>()
    whenever(fixture.replayCache.firstFrameTimestamp()).thenAnswer { frames.firstOrNull() }
    whenever(fixture.replayCache.rotate(anyLong())).thenAnswer { invocation ->
      frames.removeAll { it < invocation.getArgument<Long>(0) }
      null
    }

    var encodedCount = 0
    val createdVideos = mutableListOf<File>()
    whenever(
        fixture.replayCache.createVideoOf(
          anyLong(),
          anyLong(),
          anyInt(),
          anyInt(),
          anyInt(),
          anyInt(),
          anyInt(),
          any(),
        ),
      )
      .thenAnswer { invocation ->
        val duration = invocation.arguments[0] as Long
        val from = invocation.arguments[1] as Long
        val videoFile = invocation.arguments[7] as File
        videoFile.writeText("video-${encodedCount++}")
        createdVideos += videoFile
        frames.removeAll { it < from + duration }
        GeneratedVideo(videoFile, 1, duration)
      }

    // Buffer segment 0 on pause (expires at t = 35s)
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    fixture.elapse(5_000L)
    strategy.pause()

    // Buffer segment 1 via bufferOldTimeline on wall-clock jump (expires at t = 40s);
    // currentSegment becomes 2
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    fixture.elapse(5_000L)
    fixture.jumpWallClock(-120_000L)
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }

    // Expire segment 0 at t = 36s; segment 1 is renumbered to 0 and currentSegment drops back to 1
    fixture.elapse(26_000L)
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }

    // Second wall-clock jump buffers via bufferOldTimeline at segmentId 1
    fixture.elapse(1_000L)
    fixture.jumpWallClock(-120_000L)
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }

    fixture.elapse(1_000L)
    strategy.captureReplay(false) { _, _ -> }

    assertThat(createdVideos[0].exists()).isFalse()
    val segments = capturedSegments(count = 3).map { it.first }
    assertThat(segments.map { it.segmentId }).containsExactly(0, 1, 2).inOrder()
    assertThat(segments.map { it.videoFile }.distinct()).hasSize(3)
    assertThat(segments.map { it.videoFile!!.readText() })
      .containsExactly("video-1", "video-2", "video-3")
      .inOrder()
  }

  /** The recording payload of every captured segment, in capture order, with its segment id. */
  private fun capturedSegments(count: Int): List<Pair<SentryReplayEvent, List<RRWebEvent>>> {
    val events = argumentCaptor<SentryReplayEvent>()
    val hints = argumentCaptor<Hint>()
    verify(fixture.scopes, times(count)).captureReplay(events.capture(), hints.capture())
    return events.allValues.zip(hints.allValues.map { it.replayRecording!!.payload!! })
  }

  @Test
  fun `a backward wall-clock jump buffers the frames before it as a segment of their own`() {
    val frames = fixture.storeFrames()
    val strategy = fixture.getSut()
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)
    val segmentStart = fixture.now
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    fixture.elapse(3_000)
    fixture.jumpWallClock(-120_000)
    val newTimelineStart = fixture.now
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    fixture.elapse(2_000)

    strategy.captureReplay(false) { _, _ -> }

    assertThat(frames).containsExactly(newTimelineStart)
    val segments = capturedSegments(count = 2).map { it.first }
    assertThat(segments.map { it.segmentId }).containsExactly(0, 1).inOrder()
    assertThat(segments.map { it.replayStartTimestamp!!.time })
      .containsExactly(segmentStart, newTimelineStart)
      .inOrder()
    assertThat(segments.map { it.timestamp!!.time - it.replayStartTimestamp!!.time })
      .containsExactly(3_000L, 2_000L)
      .inOrder()
  }

  @Test
  fun `the segment buffered at a forward wall-clock jump ages by the time that passed`() {
    val frames = fixture.storeFrames()
    val strategy = fixture.getSut()
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    fixture.elapse(3_000)
    fixture.jumpWallClock(120_000)

    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    assertThat(strategy.currentSegment).isEqualTo(1)

    fixture.elapse(fixture.options.sessionReplay.errorReplayDuration - 1)
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    assertThat(strategy.currentSegment).isEqualTo(1)

    fixture.elapse(1)
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    assertThat(strategy.currentSegment).isEqualTo(0)
  }

  @Test
  fun `touch events stay with the timeline they were stamped on`() {
    val frames = fixture.storeFrames()
    val strategy = fixture.getSut()
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)
    val segmentStart = fixture.now
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    fixture.elapse(1_000)
    strategy.onTouchEvent(fixture.mockedMotionEvent(MotionEvent.ACTION_DOWN))
    fixture.elapse(2_000)
    fixture.jumpWallClock(-120_000)
    val newTimelineStart = fixture.now
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    fixture.elapse(1_000)
    strategy.onTouchEvent(fixture.mockedMotionEvent(MotionEvent.ACTION_UP))
    fixture.elapse(1_000)

    strategy.captureReplay(false) { _, _ -> }

    val touches =
      capturedSegments(count = 2).map { (_, payload) ->
        payload.filterIsInstance<RRWebInteractionEvent>().map { it.interactionType to it.timestamp }
      }
    assertThat(touches[0]).containsExactly(InteractionType.TouchStart to segmentStart + 1_000)
    assertThat(touches[1]).containsExactly(InteractionType.TouchEnd to newTimelineStart + 1_000)
  }

  @Test
  fun `a touch stamped after a forward jump does not rotate out the touches of the old timeline`() {
    val frames = fixture.storeFrames()
    val strategy = fixture.getSut(replayExecutor = fixture.queuedExecutor)
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)
    val segmentStart = fixture.now
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    fixture.runQueuedTasks()
    fixture.elapse(1_000)
    strategy.onTouchEvent(fixture.mockedMotionEvent(MotionEvent.ACTION_DOWN))
    fixture.elapse(2_000)
    fixture.jumpWallClock(600_000)
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    // stamped on the new timeline, before the jump's frame task buffers the old one
    strategy.onTouchEvent(fixture.mockedMotionEvent(MotionEvent.ACTION_UP))
    fixture.runQueuedTasks()

    strategy.captureReplay(false) { _, _ -> }
    fixture.runQueuedTasks()

    val (_, payload) = capturedSegments(count = 2).first()
    assertThat(payload.filterIsInstance<RRWebInteractionEvent>().map { it.timestamp })
      .containsExactly(segmentStart + 1_000)
  }

  @Test
  fun `convert continues the buffer's timeline`() {
    val strategy = fixture.getSut()
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)
    val segmentStart = fixture.now
    fixture.elapse(1_000)
    // not seen by any frame yet, so the converted strategy must still notice it
    fixture.jumpWallClock(10_000)

    val converted = strategy.convert()

    assertThat(converted.segmentTimestamp!!.time).isEqualTo(segmentStart + 1_000)
    converted.onScreenshotRecorded(mock<Bitmap>()) { assertThat(it).isEqualTo(fixture.now) }
    assertThat(converted.segmentTimestamp!!.time).isEqualTo(fixture.now)
  }

  @Test
  fun `follows a forward wall-clock jump longer than the session duration`() {
    val strategy = fixture.getSut()
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)
    fixture.elapse(1_000)
    fixture.jumpWallClock(fixture.options.sessionReplay.sessionDuration * 2)

    strategy.onScreenshotRecorded(mock<Bitmap>()) { assertThat(it).isEqualTo(fixture.now) }

    verify(fixture.options.replayController, never()).stop()
  }

  @Test
  fun `a forward wall-clock jump longer than the session duration drops what was buffered before it`() {
    val videoDir = tmpDir.newFolder()
    val frames = fixture.storeFrames(videoDir)
    val strategy = fixture.getSut()
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    fixture.elapse(2_000)
    strategy.onConfigurationChanged(fixture.recorderConfig.copy(recordingWidth = 720))
    assertThat(strategy.currentSegment).isEqualTo(1)
    fixture.elapse(1_000)
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    strategy.onTouchEvent(fixture.mockedMotionEvent(MotionEvent.ACTION_DOWN))
    fixture.elapse(1_000)
    fixture.jumpWallClock(fixture.options.sessionReplay.sessionDuration * 2)
    val newTimelineStart = fixture.now

    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }

    assertThat(strategy.currentSegment).isEqualTo(0)
    assertThat(File(videoDir, "0.mp4").exists()).isFalse()
    assertThat(frames).containsExactly(newTimelineStart)
    verify(fixture.options.replayController, never()).stop()

    fixture.elapse(2_000)
    strategy.captureReplay(false) { _, _ -> }

    val (segment, payload) = capturedSegments(count = 1).single()
    assertThat(segment.segmentId).isEqualTo(0)
    assertThat(segment.replayStartTimestamp!!.time).isEqualTo(newTimelineStart)
    assertThat(payload.filterIsInstance<RRWebInteractionEvent>()).isEmpty()
  }

  @Test
  fun `a segment request made after the clock restarted, queued before the jump's frame, stays on the old timeline`() {
    val frames = fixture.storeFrames()
    val strategy = fixture.getSut(replayExecutor = fixture.queuedExecutor)
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)
    val segmentStart = fixture.now
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    fixture.runQueuedTasks()
    fixture.elapse(3_000)
    fixture.jumpWallClock(-120_000)
    // the frame restarts the clock, then a pause on another thread queues its task first
    fixture.beforeNextSubmit = { strategy.pause() }
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    fixture.elapse(500)

    fixture.runQueuedTasks()

    // up to the pause, on the timeline of the frames it found, not a negative duration from the
    // new timeline's start
    verify(fixture.replayCache)
      .createVideoOf(eq(3_000L), eq(segmentStart), eq(0), any(), any(), any(), any(), any())
  }

  @Test
  fun `a segment request made before the jump's frame task ran starts after the jump`() {
    val frames = fixture.storeFrames()
    val strategy = fixture.getSut(replayExecutor = fixture.queuedExecutor)
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)
    val segmentStart = fixture.now
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    fixture.runQueuedTasks()
    fixture.elapse(3_000)
    fixture.jumpWallClock(DAYS.toMillis(1))
    val newTimelineStart = fixture.now
    strategy.onScreenshotRecorded(mock<Bitmap>()) { frames += it }
    fixture.elapse(2_000)

    // the frame from before the jump is still the first one in the cache here
    strategy.captureReplay(false) { _, _ -> }
    fixture.runQueuedTasks()

    verify(fixture.replayCache)
      .createVideoOf(eq(2_000L), eq(newTimelineStart), eq(0), any(), any(), any(), any(), any())
    // not a video of the one frame after the jump, stretched over the day before it
    verify(fixture.replayCache, never())
      .createVideoOf(
        anyLong(),
        eq(segmentStart),
        anyInt(),
        anyInt(),
        anyInt(),
        anyInt(),
        anyInt(),
        any(),
      )
  }
}
