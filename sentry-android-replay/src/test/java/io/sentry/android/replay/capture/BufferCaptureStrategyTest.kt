package io.sentry.android.replay.capture

import android.graphics.Bitmap
import android.view.MotionEvent
import com.google.common.truth.Truth.assertThat
import io.sentry.DataCategory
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
import io.sentry.time.TestMonotonicTicker
import io.sentry.transport.CurrentDateProvider
import io.sentry.transport.ICurrentDateProvider
import io.sentry.transport.RateLimiter
import java.io.File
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

    val ticker = TestMonotonicTicker()

    fun getSut(
      dateProvider: ICurrentDateProvider = CurrentDateProvider.getInstance(),
      replayCacheDir: File? = null,
    ): BufferCaptureStrategy {
      replayCacheDir?.let { whenever(replayCache.replayCacheDir).thenReturn(it) }
      return BufferCaptureStrategy(
        options,
        scopes,
        dateProvider,
        ticker,
        mock {
          whenever(it.submit(any<Runnable>())).doAnswer { invocation ->
            (invocation.arguments[0] as Runnable).run()
            null
          }
        },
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
    val strategy = fixture.getSut(dateProvider = { now })
    strategy.start()

    strategy.onScreenshotRecorded(mock<Bitmap>()) { frameTimestamp ->
      assertEquals(now, frameTimestamp)
    }
  }

  @Test
  fun `onScreenshotRecorded rotates screenshots when out of buffer bounds`() {
    val now = System.currentTimeMillis() + (fixture.options.sessionReplay.errorReplayDuration * 5)
    val strategy = fixture.getSut(dateProvider = { now })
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

    strategy.captureReplay(true) {}

    val converted = strategy.convert()
    assertTrue(converted is BufferCaptureStrategy)
  }

  @Test
  fun `convert stays in buffer mode when rate-limited`() {
    val rateLimiter = mock<RateLimiter> { on { isActiveForCategory(any()) }.thenReturn(true) }
    whenever(fixture.scopes.rateLimiter).thenReturn(rateLimiter)
    val strategy = fixture.getSut()
    strategy.start()

    strategy.captureReplay(false) {}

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
    val strategy = fixture.getSut(dateProvider = { now })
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
    val strategy = fixture.getSut(dateProvider = { now })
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

    strategy.captureReplay(false) {}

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

    strategy.captureReplay(false) {}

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

    strategy.captureReplay(false) {}

    assertTrue(fixture.discardedEvents().none { it.category == DataCategory.Replay.category })
  }

  @Test
  fun `captureReplay captures buffered segments`() {
    var called = false
    val strategy = fixture.getSut()
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)

    strategy.pause()

    strategy.captureReplay(false) { called = true }

    // buffered + current = 2
    verify(fixture.scopes, times(2)).captureReplay(any(), any())
    assertTrue(called)
  }

  @Test
  fun `captureReplay sets new segment timestamp to new strategy after successful creation`() {
    val strategy = fixture.getSut()
    strategy.start()
    strategy.onConfigurationChanged(fixture.recorderConfig)

    val oldTimestamp = strategy.segmentTimestamp
    whenever(fixture.replayCache.firstFrameTimestamp()).thenReturn(oldTimestamp!!.time)

    strategy.captureReplay(false) { newTimestamp ->
      assertEquals(oldTimestamp!!.time + VIDEO_DURATION, newTimestamp.time)
    }

    verify(fixture.scopes).captureReplay(any(), any())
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
    var now = 1_000L
    val strategy = fixture.getSut(dateProvider = { now }, replayCacheDir = replayCacheDir)
    strategy.start(0, replayId)
    strategy.onConfigurationChanged(fixture.recorderConfig)

    var firstFrameTimestamp = now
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

    // Buffer segment 0 on pause (end = 6_000)
    strategy.pause()

    // Buffer segment 1 on configuration change (end = 15_000); currentSegment becomes 2
    now = 10_000L
    firstFrameTimestamp = now
    strategy.onConfigurationChanged(fixture.recorderConfig)

    // Expire segment 0 (bufferLimit = 40_000 - 30_000 = 10_000 > 6_000);
    // segment 1 is renumbered to 0 and currentSegment drops back to 1
    now = 40_000L
    firstFrameTimestamp = now
    strategy.onScreenshotRecorded {}

    // Error triggers captureReplay: current segment encodes at segmentId 1
    now = 41_000L
    strategy.captureReplay(false) {}

    assertFalse(createdVideos[0].exists())
    assertEquals(2, capturedReplays.size)
    assertEquals(0, capturedReplays[0].segmentId)
    assertEquals(1, capturedReplays[1].segmentId)
    assertNotEquals(capturedReplays[0].videoFile, capturedReplays[1].videoFile)
    assertEquals("video-1", capturedReplays[0].videoFile!!.readText())
    assertEquals("video-2", capturedReplays[1].videoFile!!.readText())
  }
}
