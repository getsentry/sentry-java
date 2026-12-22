package io.sentry.android.replay

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Bitmap.CompressFormat.JPEG
import android.graphics.Bitmap.Config.ARGB_8888
import android.graphics.Color
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import io.sentry.Breadcrumb
import io.sentry.DateUtils
import io.sentry.Hint
import io.sentry.IConnectionStatusProvider.ConnectionStatus.CONNECTED
import io.sentry.IConnectionStatusProvider.ConnectionStatus.DISCONNECTED
import io.sentry.IScopes
import io.sentry.ISentryExecutorService
import io.sentry.Scope
import io.sentry.ScopeCallback
import io.sentry.SentryEvent
import io.sentry.SentryIntegrationPackageStorage
import io.sentry.SentryOptions
import io.sentry.SentryReplayEvent.ReplayType
import io.sentry.SentryReplayOptions
import io.sentry.TypeCheckHint
import io.sentry.android.replay.ReplayCache.Companion.ONGOING_SEGMENT
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_BIT_RATE
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_ENVIRONMENT
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_FRAME_RATE
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_HEIGHT
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_ID
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_RELEASE
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_REPLAY_RECORDING
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_REPLAY_TYPE
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_SDK_NAME
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_SDK_VERSION
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_TIMESTAMP
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_WIDTH
import io.sentry.android.replay.capture.BufferCaptureStrategy
import io.sentry.android.replay.capture.CaptureStrategy
import io.sentry.android.replay.capture.SessionCaptureStrategy
import io.sentry.android.replay.capture.SessionCaptureStrategyTest.Fixture.Companion.VIDEO_DURATION
import io.sentry.android.replay.gestures.GestureRecorder
import io.sentry.android.replay.util.MainLooperHandler
import io.sentry.android.replay.util.ReplayShadowMediaCodec
import io.sentry.cache.PersistingOptionsObserver
import io.sentry.cache.PersistingScopeObserver
import io.sentry.internal.InternalServices
import io.sentry.protocol.SdkVersion
import io.sentry.protocol.SentryException
import io.sentry.protocol.SentryId
import io.sentry.rrweb.RRWebBreadcrumbEvent
import io.sentry.rrweb.RRWebInteractionEvent
import io.sentry.rrweb.RRWebInteractionEvent.InteractionType
import io.sentry.rrweb.RRWebMetaEvent
import io.sentry.rrweb.RRWebVideoEvent
import io.sentry.time.EpochClock
import io.sentry.time.SystemEpochClock
import io.sentry.time.TestMonotonicTicker
import io.sentry.time.Timestamp
import io.sentry.transport.ICurrentDateProvider
import io.sentry.transport.RateLimiter
import io.sentry.util.thread.IThreadChecker
import io.sentry.vendor.tape.QueueFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.awaitility.kotlin.await
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.check
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.reset
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric.buildActivity
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [30], shadows = [ReplayShadowMediaCodec::class])
class ReplayIntegrationTest {
  @get:Rule val tmpDir = TemporaryFolder()

  internal class Fixture {
    val options =
      SentryOptions().apply {
        threadChecker =
          mock<IThreadChecker> {
            on { isMainThread }.thenAnswer { Looper.myLooper() == Looper.getMainLooper() }
          }
        setReplayController(
          mock { on { breadcrumbConverter }.thenReturn(DefaultReplayBreadcrumbConverter()) },
        )
        executorService = mock {
          doAnswer { (it.arguments[0] as Runnable).run() }.whenever(mock).submit(any<Runnable>())
        }
      }
    val scope = Scope(options)
    val rateLimiter = mock<RateLimiter>()
    val scopes =
      mock<IScopes> {
        doAnswer { ((it.arguments[0]) as ScopeCallback).run(scope) }
          .whenever(mock)
          .configureScope(any<ScopeCallback>())
        on { rateLimiter }.thenReturn(rateLimiter)
      }

    val replayCache =
      mock<ReplayCache> {
        on { frames }
          .thenReturn(mutableListOf(ReplayFrame(File("1720693523997.jpg"), 1720693523997)))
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

    fun getSut(
      context: Context,
      sessionSampleRate: Double = 1.0,
      onErrorSampleRate: Double = 1.0,
      isRateLimited: Boolean = false,
      recorderProvider: (() -> Recorder)? = null,
      replayCaptureStrategyProvider: ((isFullSession: Boolean) -> CaptureStrategy)? = null,
      gestureRecorderProvider: (() -> GestureRecorder)? = null,
      epochClock: EpochClock? = null,
      mainLooperHandler: MainLooperHandler = mock {
        doAnswer {
            (it.arguments[0] as Runnable).run()
            true
          }
          .whenever(mock)
          .post(any())
      },
    ): ReplayIntegration {
      options.run {
        sessionReplay.onErrorSampleRate = onErrorSampleRate
        sessionReplay.sessionSampleRate = sessionSampleRate
      }
      if (isRateLimited) {
        whenever(rateLimiter.isActiveForCategory(any())).thenReturn(true)
      }
      return ReplayIntegration(
        context,
        epochClock,
        recorderProvider,
        replayCacheProvider = { _ -> replayCache },
        replayCaptureStrategyProvider = replayCaptureStrategyProvider,
        mainLooperHandler = mainLooperHandler,
        gestureRecorderProvider = gestureRecorderProvider,
      )
    }
  }

  private val fixture = Fixture()
  private lateinit var context: Context

  @BeforeTest
  fun `set up`() {
    context = ApplicationProvider.getApplicationContext()
    SentryIntegrationPackageStorage.getInstance().clearStorage()
  }

  @Test
  @Config(sdk = [24])
  fun `when API is below 26, does not register`() {
    val replay = fixture.getSut(context)

    replay.register(fixture.scopes, fixture.options)

    assertFalse(replay.isEnabled.get())
  }

  @Test
  fun `when no sample rate is set, still registers`() {
    val replay = fixture.getSut(context, 0.0, 0.0)

    replay.register(fixture.scopes, fixture.options)

    assertTrue(replay.isEnabled.get())
  }

  @Test
  fun `registers the integration`() {
    var recorderCreated = false
    val replay =
      fixture.getSut(
        context,
        recorderProvider = {
          recorderCreated = true
          mock()
        },
      )

    replay.register(fixture.scopes, fixture.options)

    assertTrue(replay.isEnabled.get())
    assertTrue(recorderCreated)
    assertTrue(SentryIntegrationPackageStorage.getInstance().integrations.contains("Replay"))
  }

  @Test
  fun `when disabled start does nothing`() {
    val captureStrategy = mock<CaptureStrategy>()
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.start()

    verify(captureStrategy, never()).start(any(), any(), anyOrNull())
  }

  @Test
  fun `foreground before register does nothing`() {
    val replay = fixture.getSut(context)

    replay.onAppForegrounded(true)

    assertThat(replay.isRecording).isFalse()
  }

  @Test
  fun `foreground queued before register starts replay after register`() {
    val replay = fixture.getSut(context, mainLooperHandler = MainLooperHandler())

    replay.onAppForegrounded(true)
    replay.register(fixture.scopes, fixture.options)
    shadowOf(Looper.getMainLooper()).idle()

    assertThat(replay.isRecording).isTrue()
  }

  @Test
  fun `reads the wall clock from the internal services without a date provider`() {
    var clockReads = 0
    val epochClock = EpochClock {
      clockReads++
      Timestamp.ofEpochNanos(1_000_000_000L)
    }
    val services =
      InternalServices.builder()
        .epochClock(epochClock)
        .monotonicTicker(fixture.options.monotonicTicker)
        .executorService(mock())
        .buildForTest()
    val replay = fixture.getSut(context)

    replay.register(fixture.scopes, fixture.options, services)
    replay.start()

    assertTrue(replay.isRecording)
    assertNotEquals(SentryId.EMPTY_ID, fixture.scope.replayId)
    assertTrue(clockReads > 0)
  }

  @Test
  @Suppress("DEPRECATION")
  fun `reads the wall clock from the date provider passed to the deprecated constructor`() {
    var providerReads = 0
    val dateProvider = ICurrentDateProvider {
      providerReads++
      1_000L
    }
    val replay =
      ReplayIntegration(
        context,
        dateProvider,
        recorderProvider = { mock<Recorder>() },
        replayCacheProvider = { _ -> fixture.replayCache },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    shadowOf(Looper.getMainLooper()).idle()

    assertTrue(replay.isRecording)
    assertTrue(providerReads > 0)
  }

  @Test
  fun `start sets isRecording to true`() {
    val captureStrategy = mock<CaptureStrategy>()
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.register(fixture.scopes, fixture.options)
    replay.start()

    assertTrue(replay.isRecording)
  }

  @Test
  fun `start is deferred when called on main`() {
    val captureStrategy = mock<CaptureStrategy>()
    val replay =
      fixture.getSut(
        context,
        replayCaptureStrategyProvider = { captureStrategy },
        mainLooperHandler = MainLooperHandler(),
      )
    replay.register(fixture.scopes, fixture.options)

    replay.start()

    assertThat(replay.isRecording).isFalse()
    verify(captureStrategy, never()).start(any(), any(), anyOrNull())
    shadowOf(Looper.getMainLooper()).idle()
    assertThat(replay.isRecording).isTrue()
  }

  @Test
  fun `starting two times does nothing`() {
    val captureStrategy = mock<CaptureStrategy>()
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.start()

    verify(captureStrategy, times(1))
      .start(eq(0), argThat { this != SentryId.EMPTY_ID }, anyOrNull())
  }

  @Test
  fun `automatic start does not start replay when session is not sampled`() {
    val captureStrategy = mock<CaptureStrategy>()
    val replay =
      fixture.getSut(
        context,
        onErrorSampleRate = 0.0,
        sessionSampleRate = 0.0,
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.onAppForegrounded(true)

    verify(captureStrategy, never())
      .start(eq(0), argThat { this != SentryId.EMPTY_ID }, anyOrNull())
  }

  @Test
  fun `automatic start still starts replay when errorsSampleRate is set`() {
    val captureStrategy = mock<CaptureStrategy>()
    val replay =
      fixture.getSut(
        context,
        sessionSampleRate = 0.0,
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.onAppForegrounded(true)

    verify(captureStrategy, times(1))
      .start(eq(0), argThat { this != SentryId.EMPTY_ID }, anyOrNull())
  }

  @Test
  fun `manual start forces session mode without sample rates`() {
    val captureStrategy = mock<CaptureStrategy>()
    var isFullSession: Boolean? = null
    val replay =
      fixture.getSut(
        context,
        sessionSampleRate = 0.0,
        onErrorSampleRate = 0.0,
        replayCaptureStrategyProvider = {
          isFullSession = it
          captureStrategy
        },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()

    assertThat(replay.isRecording).isTrue()
    assertThat(isFullSession).isTrue()
  }

  @Test
  fun `manual startBuffering forces buffer mode without sample rates`() {
    val captureStrategy = mock<CaptureStrategy>()
    var isFullSession: Boolean? = null
    val replay =
      fixture.getSut(
        context,
        sessionSampleRate = 0.0,
        onErrorSampleRate = 0.0,
        replayCaptureStrategyProvider = {
          isFullSession = it
          captureStrategy
        },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.startBuffering()

    assertThat(replay.isRecording).isTrue()
    assertThat(isFullSession).isFalse()
  }

  @Test
  fun `calls recorder start`() {
    val recorder = mock<Recorder>()
    val replay = fixture.getSut(context, recorderProvider = { recorder })

    replay.register(fixture.scopes, fixture.options)
    replay.start()

    verify(recorder).start()
  }

  @Test
  fun `resume does not resume when not recording`() {
    val captureStrategy = mock<CaptureStrategy>()
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.register(fixture.scopes, fixture.options)
    replay.resume()

    verify(captureStrategy, never()).resume()
  }

  @Test
  fun `resume resumes capture strategy and recorder`() {
    val captureStrategy = mock<CaptureStrategy>()
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.pause()
    replay.resume()

    verify(captureStrategy).resume()
    verify(recorder).resume()
  }

  @Test
  fun `manual pause is not cleared when app returns to foreground`() {
    val captureStrategy = mock<CaptureStrategy>()
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.pause()
    replay.start()
    replay.onAppForegrounded(false)

    verify(captureStrategy, never()).resume()

    replay.resume()
    verify(captureStrategy).resume()
  }

  @Test
  fun `app foreground resumes an automatic background pause`() {
    val captureStrategy = mock<CaptureStrategy>()
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.onAppBackgrounded()
    replay.onAppForegrounded(false)

    verify(captureStrategy).resume()
  }

  @Test
  fun `new app session replaces an automatically paused replay`() {
    val firstStrategy = mock<CaptureStrategy>()
    val secondStrategy = mock<CaptureStrategy>()
    val strategies = ArrayDeque(listOf(firstStrategy, secondStrategy))
    val replay =
      fixture.getSut(
        context,
        replayCaptureStrategyProvider = { strategies.removeFirst() },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.onAppForegrounded(true)
    replay.onAppBackgrounded()
    replay.onAppForegrounded(true)

    verify(firstStrategy).stop()
    verify(firstStrategy, never()).resume()
    verify(secondStrategy).start(any(), any(), anyOrNull())
  }

  @Test
  fun `new app session replaces a manually paused replay and stays paused`() {
    val firstStrategy = mock<CaptureStrategy>()
    val secondStrategy = mock<CaptureStrategy>()
    val strategies = ArrayDeque(listOf(firstStrategy, secondStrategy))
    val replay =
      fixture.getSut(
        context,
        replayCaptureStrategyProvider = { strategies.removeFirst() },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.onAppForegrounded(true)
    replay.pause()
    replay.onAppForegrounded(true)

    verify(firstStrategy).pause()
    verify(firstStrategy).stop()
    verify(secondStrategy).start(any(), any(), anyOrNull())
    verify(secondStrategy).pause()
    verify(secondStrategy, never()).resume()

    replay.resume()
    verify(secondStrategy).resume()
  }

  @Test
  fun `new app session stays paused after the previous app session ends`() {
    val firstStrategy = mock<CaptureStrategy>()
    val secondStrategy = mock<CaptureStrategy>()
    val strategies = ArrayDeque(listOf(firstStrategy, secondStrategy))
    val replay =
      fixture.getSut(
        context,
        replayCaptureStrategyProvider = { strategies.removeFirst() },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.onAppForegrounded(true)
    replay.pause()
    replay.onAppSessionEnded()
    replay.onAppForegrounded(true)

    verify(firstStrategy).stop()
    verify(secondStrategy).start(any(), any(), anyOrNull())
    verify(secondStrategy).pause()
    verify(secondStrategy, never()).resume()
  }

  @Test
  fun `captureReplay does nothing when not recording`() {
    val captureStrategy = mock<CaptureStrategy>()
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.register(fixture.scopes, fixture.options)

    val event = SentryEvent().apply { exceptions = listOf(SentryException()) }
    replay.captureReplay(event.isCrashed)

    verify(captureStrategy, never()).captureReplay(any(), any())
  }

  @Test
  fun `captureReplay does nothing when currentReplayId is not set`() {
    val captureStrategy =
      mock<CaptureStrategy> { whenever(mock.currentReplayId).thenReturn(SentryId.EMPTY_ID) }
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.register(fixture.scopes, fixture.options)
    replay.start()

    val event = SentryEvent().apply { exceptions = listOf(SentryException()) }
    replay.captureReplay(event.isCrashed)

    verify(captureStrategy, never()).captureReplay(any(), any())
  }

  @Test
  fun `captureReplay calls and converts strategy`() {
    val captureStrategy =
      mock<CaptureStrategy> { whenever(mock.currentReplayId).thenReturn(SentryId()) }
    whenever(captureStrategy.convert()).thenReturn(captureStrategy)
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.register(fixture.scopes, fixture.options)
    replay.start()

    val id = SentryId()
    val event = SentryEvent().apply { exceptions = listOf(SentryException()) }
    event.eventId = id
    val hint = Hint()
    replay.captureReplay(event.isCrashed)

    verify(captureStrategy).captureReplay(eq(false), any())
    verify(captureStrategy).convert()
  }

  @Test
  fun `flush captures a manual buffer without error sampling`() {
    val replayId = SentryId()
    val captureStrategy = mock<BufferCaptureStrategy>()
    whenever(captureStrategy.currentReplayId).thenReturn(replayId)
    whenever(captureStrategy.convert()).thenReturn(captureStrategy)
    val replay =
      fixture.getSut(
        context,
        sessionSampleRate = 0.0,
        onErrorSampleRate = 0.0,
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.startBuffering()
    replay.flush()

    verify(captureStrategy).flush(any())
    verify(captureStrategy).convert()
  }

  @Test
  fun `flush captures the current session segment`() {
    val captureStrategy = mock<SessionCaptureStrategy>()
    whenever(captureStrategy.convert()).thenReturn(captureStrategy)
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.flush()

    verify(captureStrategy).flush(any())
  }

  @Test
  fun `flush starts a session when replay is stopped`() {
    val captureStrategy = mock<CaptureStrategy>()
    var isFullSession: Boolean? = null
    val replay =
      fixture.getSut(
        context,
        sessionSampleRate = 0.0,
        onErrorSampleRate = 0.0,
        replayCaptureStrategyProvider = {
          isFullSession = it
          captureStrategy
        },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.flush()

    assertThat(replay.isRecording).isTrue()
    assertThat(isFullSession).isTrue()
  }

  @Test
  fun `captureReplay returns replay id and sets scope before queued capture`() {
    val replayId = SentryId()
    val captureStrategy = mock<BufferCaptureStrategy>()
    whenever(captureStrategy.currentReplayId).thenReturn(replayId)
    whenever(captureStrategy.convert()).thenReturn(captureStrategy)
    val replay =
      fixture.getSut(
        context,
        sessionSampleRate = 0.0,
        replayCaptureStrategyProvider = { captureStrategy },
        mainLooperHandler = MainLooperHandler(),
      )
    replay.register(fixture.scopes, fixture.options)
    replay.start()
    shadowOf(Looper.getMainLooper()).idle()

    val returnedReplayId = replay.captureReplay(false)

    assertThat(returnedReplayId).isEqualTo(replayId)
    assertThat(fixture.scope.replayId).isEqualTo(replayId)
    verify(captureStrategy, never()).captureReplay(any(), any())
    shadowOf(Looper.getMainLooper()).idle()
    verify(captureStrategy).captureReplay(eq(false), any())
  }

  @Test
  fun `terminating capture marks strategy synchronously without conversion`() {
    val replayId = SentryId()
    val captureStrategy = mock<BufferCaptureStrategy>()
    whenever(captureStrategy.currentReplayId).thenReturn(replayId)
    val replay =
      fixture.getSut(
        context,
        sessionSampleRate = 0.0,
        replayCaptureStrategyProvider = { captureStrategy },
        mainLooperHandler = MainLooperHandler(),
      )
    replay.register(fixture.scopes, fixture.options)
    replay.start()
    shadowOf(Looper.getMainLooper()).idle()

    assertThat(replay.captureReplay(true)).isEqualTo(replayId)

    verify(captureStrategy).captureReplay(eq(true), any())
    verify(captureStrategy, never()).convert()
  }

  @Test
  fun `captureReplay returns empty id when error replay is not sampled`() {
    val captureStrategy = mock<BufferCaptureStrategy>()
    whenever(captureStrategy.currentReplayId).thenReturn(SentryId())
    val replay =
      fixture.getSut(
        context,
        sessionSampleRate = 0.0,
        onErrorSampleRate = 0.0,
        replayCaptureStrategyProvider = { captureStrategy },
      )
    replay.register(fixture.scopes, fixture.options)
    replay.start()

    assertThat(replay.captureReplay(false)).isEqualTo(SentryId.EMPTY_ID)
    verify(captureStrategy, never()).captureReplay(any(), any())
  }

  @Test
  fun `capture queued after stop cannot resurrect replay`() {
    val replayId = SentryId()
    val captureStrategy = mock<BufferCaptureStrategy>()
    whenever(captureStrategy.currentReplayId).thenReturn(replayId)
    val replay =
      fixture.getSut(
        context,
        sessionSampleRate = 0.0,
        replayCaptureStrategyProvider = { captureStrategy },
        mainLooperHandler = MainLooperHandler(),
      )
    replay.register(fixture.scopes, fixture.options)
    replay.start()
    shadowOf(Looper.getMainLooper()).idle()

    replay.stop()
    assertThat(replay.captureReplay(false)).isEqualTo(replayId)
    shadowOf(Looper.getMainLooper()).idle()

    assertThat(replay.isRecording).isFalse()
    assertThat(replay.replayId).isEqualTo(SentryId.EMPTY_ID)
    assertThat(fixture.scope.replayId).isEqualTo(SentryId.EMPTY_ID)
    verify(captureStrategy, never()).captureReplay(any(), any())
  }

  @Test
  fun `stale capture callback cannot mutate restarted replay`() {
    val oldReplayId = SentryId()
    val newReplayId = SentryId()
    var onSegmentSent: ((Int, Date?) -> Unit)? = null
    val oldStrategy = mock<BufferCaptureStrategy>()
    whenever(oldStrategy.currentReplayId).thenReturn(oldReplayId)
    whenever(oldStrategy.convert()).thenReturn(oldStrategy)
    doAnswer {
        @Suppress("UNCHECKED_CAST")
        onSegmentSent = it.arguments[1] as (Int, Date?) -> Unit
      }
      .whenever(oldStrategy)
      .captureReplay(any(), any())
    val newStrategy = mock<CaptureStrategy>()
    whenever(newStrategy.currentReplayId).thenReturn(newReplayId)
    var starts = 0
    val replay =
      fixture.getSut(
        context,
        sessionSampleRate = 0.0,
        replayCaptureStrategyProvider = { if (starts++ == 0) oldStrategy else newStrategy },
        mainLooperHandler = MainLooperHandler(),
      )
    replay.register(fixture.scopes, fixture.options)
    replay.start()
    shadowOf(Looper.getMainLooper()).idle()
    replay.captureReplay(false)
    shadowOf(Looper.getMainLooper()).idle()

    replay.stop()
    replay.start()
    shadowOf(Looper.getMainLooper()).idle()
    onSegmentSent?.invoke(0, Date())
    shadowOf(Looper.getMainLooper()).idle()

    assertThat(replay.replayId).isEqualTo(newReplayId)
    // Verify setters directly: onSegmentSent assigns currentSegment without reading the getter.
    verify(newStrategy, never()).currentSegment = any()
    verify(newStrategy, never()).segmentTimestamp = any()
    verify(newStrategy, never()).isFlushed = any()
  }

  @Test
  fun `flush followed by immediate stop advances the converted strategy segment`() {
    val replayId = SentryId()
    var onSegmentSent: ((Int, Date?) -> Unit)? = null
    val bufferStrategy = mock<BufferCaptureStrategy>()
    whenever(bufferStrategy.currentReplayId).thenReturn(replayId)
    doAnswer {
        @Suppress("UNCHECKED_CAST")
        onSegmentSent = it.arguments[0] as (Int, Date?) -> Unit
      }
      .whenever(bufferStrategy)
      .flush(any())
    val sessionStrategy = mock<SessionCaptureStrategy>()
    whenever(sessionStrategy.currentReplayId).thenReturn(replayId)
    whenever(bufferStrategy.convert()).thenReturn(sessionStrategy)
    val replay =
      fixture.getSut(
        context,
        sessionSampleRate = 0.0,
        onErrorSampleRate = 0.0,
        replayCaptureStrategyProvider = { bufferStrategy },
        mainLooperHandler = MainLooperHandler(),
      )
    replay.register(fixture.scopes, fixture.options)
    replay.startBuffering()
    shadowOf(Looper.getMainLooper()).idle()

    replay.flush()
    replay.stop()
    shadowOf(Looper.getMainLooper()).idle()
    verify(sessionStrategy).stop()

    // the flushed segment completes on the replay executor after stop ran on the main thread,
    // but before the stop segment of the converted strategy is created
    val timestamp = Date()
    onSegmentSent!!.invoke(2, timestamp)

    verify(sessionStrategy).currentSegment = 3
    verify(sessionStrategy).segmentTimestamp = timestamp
    verify(sessionStrategy).isFlushed = true
  }

  @Test
  fun `pause does nothing when not recording`() {
    val captureStrategy = mock<CaptureStrategy>()
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.register(fixture.scopes, fixture.options)
    replay.pause()

    verify(captureStrategy, never()).pause()
  }

  @Test
  fun `pause calls strategy and recorder`() {
    val captureStrategy = mock<CaptureStrategy>()
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.pause()

    verify(captureStrategy).pause()
    verify(recorder).pause()
  }

  @Test
  fun `stop does nothing when not recording`() {
    val captureStrategy = mock<CaptureStrategy>()
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.stop()

    verify(captureStrategy, never()).stop()
    verify(recorder, never()).stop()
  }

  @Test
  fun `stop calls stop for recorders and strategy and sets recording to false`() {
    val captureStrategy = mock<CaptureStrategy>()
    val recorder = mock<Recorder>()
    val gestureRecorder = mock<GestureRecorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
        gestureRecorderProvider = { gestureRecorder },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.stop()

    verify(captureStrategy).stop()
    verify(recorder).stop()
    verify(gestureRecorder).stop()
    assertFalse(replay.isRecording)
  }

  @Test
  fun `close cleans up resources`() {
    val recorder = mock<Recorder>()
    val captureStrategy = mock<CaptureStrategy>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
      )
    replay.register(fixture.scopes, fixture.options)
    replay.start()

    replay.close()

    verify(recorder).stop()
    verify(recorder).close()
    verify(captureStrategy).stop()
    assertFalse(replay.isRecording())
  }

  @Test
  fun `background lifecycle calls run on main thread in order`() {
    val calls = mutableListOf<String>()
    val captureStrategy =
      mock<CaptureStrategy> {
        doAnswer { calls += "start" }.whenever(mock).start(any(), any(), anyOrNull())
        doAnswer { calls += "pause" }.whenever(mock).pause()
        doAnswer { calls += "resume" }.whenever(mock).resume()
        doAnswer { calls += "stop" }.whenever(mock).stop()
      }
    val replay =
      fixture.getSut(
        context,
        replayCaptureStrategyProvider = { captureStrategy },
        mainLooperHandler = MainLooperHandler(),
      )
    replay.register(fixture.scopes, fixture.options)

    Thread { replay.start() }
      .apply {
        start()
        join()
      }
    replay.pause()
    replay.resume()
    replay.stop()

    assertThat(calls).isEmpty()
    shadowOf(Looper.getMainLooper()).idle()
    assertThat(calls).containsExactly("start", "pause", "resume", "stop").inOrder()
  }

  @Test
  fun `background close waits for main thread teardown`() {
    fixture.options.shutdownTimeoutMillis = TimeUnit.SECONDS.toMillis(30)
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        mainLooperHandler = MainLooperHandler(),
      )
    replay.register(fixture.scopes, fixture.options)
    replay.start()

    val closeThread = Thread { replay.close() }.apply { start() }
    await.until { closeThread.state == Thread.State.TIMED_WAITING }

    verify(recorder, never()).close()
    shadowOf(Looper.getMainLooper()).idle()
    closeThread.join(TimeUnit.SECONDS.toMillis(2))

    assertThat(closeThread.isAlive).isFalse()
    verify(recorder).close()
  }

  @Test
  fun `background close timeout leaves cleanup queued on main thread`() {
    fixture.options.shutdownTimeoutMillis = 1
    val recorder = mock<Recorder>()
    val captureStrategy = mock<CaptureStrategy>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
        mainLooperHandler = MainLooperHandler(),
      )
    replay.register(fixture.scopes, fixture.options)
    replay.start()
    shadowOf(Looper.getMainLooper()).idle()
    val replayExecutor = replay.replayExecutor

    val closeThread = Thread { replay.close() }.apply { start() }
    closeThread.join(TimeUnit.SECONDS.toMillis(2))

    assertThat(closeThread.isAlive).isFalse()
    assertThat(replayExecutor.isShutdown).isFalse()
    verify(recorder, never()).close()

    shadowOf(Looper.getMainLooper()).idle()

    verify(recorder).close()
    assertThat(replayExecutor.isShutdown).isTrue()
  }

  @Test
  fun `main thread close does not wait for replay executor`() {
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { mock() })
    replay.register(fixture.scopes, fixture.options)
    replay.start()

    val running = CountDownLatch(1)
    val release = CountDownLatch(1)
    val finished = CountDownLatch(1)
    replay.replayExecutor.submit {
      running.countDown()
      try {
        release.await()
      } finally {
        finished.countDown()
      }
    }
    assertThat(running.await(10, TimeUnit.SECONDS)).isTrue()

    try {
      replay.close()
      assertThat(finished.count).isEqualTo(1L)
    } finally {
      release.countDown()
    }
    assertThat(finished.await(10, TimeUnit.SECONDS)).isTrue()
  }

  @Test
  fun `onConfigurationChanged does nothing when not recording`() {
    val captureStrategy = mock<CaptureStrategy>()
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.onConfigurationChanged(mock())

    verify(captureStrategy, never()).onConfigurationChanged(any())
    verify(recorder, never()).stop()
  }

  @Test
  fun `onConfigurationChanged stops and restarts recorder with a new recorder config`() {
    val recorderConfig = mock<ScreenshotRecorderConfig>()
    val captureStrategy = mock<CaptureStrategy>()
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.onConfigurationChanged(recorderConfig)

    verify(captureStrategy).onConfigurationChanged(eq(recorderConfig))
    verify(recorder, times(1)).start()
  }

  @Test
  fun `register finalizes the previous replay on the services' executor`() {
    val executor = mock<ISentryExecutorService>()
    val services =
      InternalServices.builder()
        .executorService(executor)
        .epochClock(SystemEpochClock.getInstance())
        .monotonicTicker(fixture.options.monotonicTicker)
        .buildForTest()
    val replay = fixture.getSut(context)

    replay.register(fixture.scopes, fixture.options, services)

    verify(executor).submit(any<Runnable>())
  }

  @Test
  fun `register finalizes previous replay`() {
    val oldReplayId = SentryId()

    fixture.options.cacheDirPath = tmpDir.newFolder().absolutePath
    fixture.options.addScopeObserver(PersistingScopeObserver(fixture.options))
    val oldReplay = File(fixture.options.cacheDirPath, "replay_$oldReplayId").also { it.mkdirs() }
    val screenshot = File(oldReplay, "1720693523997.jpg").also { it.createNewFile() }
    screenshot.outputStream().use {
      Bitmap.createBitmap(1, 1, ARGB_8888).compress(JPEG, 80, it)
      it.flush()
    }
    val scopeCache =
      File(fixture.options.cacheDirPath, PersistingScopeObserver.SCOPE_CACHE).also { it.mkdirs() }
    File(scopeCache, PersistingScopeObserver.REPLAY_FILENAME).also {
      it.createNewFile()
      it.writeText("\"$oldReplayId\"")
    }
    val breadcrumbsFile = File(scopeCache, PersistingScopeObserver.BREADCRUMBS_FILENAME)
    val queueFile = QueueFile.Builder(breadcrumbsFile).build()
    val baos = ByteArrayOutputStream()
    fixture.options.serializer.serialize(
      Breadcrumb(DateUtils.getDateTime("2024-07-11T10:25:23.454Z")).apply {
        category = "navigation"
        type = "navigation"
        setData("from", "from")
        setData("to", "to")
      },
      baos.writer(),
    )
    queueFile.add(baos.toByteArray())
    File(oldReplay, ONGOING_SEGMENT).also {
      it.writeText(
        """
                $SEGMENT_KEY_HEIGHT=912
                $SEGMENT_KEY_WIDTH=416
                $SEGMENT_KEY_FRAME_RATE=1
                $SEGMENT_KEY_BIT_RATE=75000
                $SEGMENT_KEY_ID=1
                $SEGMENT_KEY_TIMESTAMP=2024-07-11T10:25:21.454Z
                $SEGMENT_KEY_REPLAY_TYPE=SESSION
                $SEGMENT_KEY_REPLAY_RECORDING={}[{"type":3,"timestamp":1720693523997,"data":{"source":2,"type":7,"id":0,"x":314.2979431152344,"y":625.44140625,"pointerType":2,"pointerId":0}},{"type":3,"timestamp":1720693524774,"data":{"source":2,"type":9,"id":0,"x":322.00390625,"y":424.4384765625,"pointerType":2,"pointerId":0}}]
                """
          .trimIndent(),
      )
    }

    val replay = fixture.getSut(context)
    replay.register(fixture.scopes, fixture.options)

    assertTrue(oldReplay.exists()) // should not be deleted until the video is packed into envelope
    verify(fixture.scopes)
      .captureReplay(
        check {
          assertEquals(oldReplayId, it.replayId)
          assertEquals(ReplayType.SESSION, it.replayType)
          assertEquals("0.mp4", it.videoFile?.name)
        },
        check {
          val metaEvents = it.replayRecording?.payload?.filterIsInstance<RRWebMetaEvent>()
          assertEquals(912, metaEvents?.first()?.height)
          assertEquals(416, metaEvents?.first()?.width) // clamped to power of 16

          val videoEvents = it.replayRecording?.payload?.filterIsInstance<RRWebVideoEvent>()
          assertEquals(912, videoEvents?.first()?.height)
          assertEquals(416, videoEvents?.first()?.width) // clamped to power of 16
          assertEquals(5000, videoEvents?.first()?.durationMs)
          assertEquals(5, videoEvents?.first()?.frameCount)
          assertEquals(1, videoEvents?.first()?.frameRate)
          assertEquals(1, videoEvents?.first()?.segmentId)

          val breadcrumbEvents =
            it.replayRecording?.payload?.filterIsInstance<RRWebBreadcrumbEvent>()
          assertEquals("navigation", breadcrumbEvents?.first()?.category)
          assertEquals("to", breadcrumbEvents?.first()?.data?.get("to"))

          val interactionEvents =
            it.replayRecording?.payload?.filterIsInstance<RRWebInteractionEvent>()
          assertEquals(InteractionType.TouchStart, interactionEvents?.first()?.interactionType)
          assertEquals(314.29794f, interactionEvents?.first()?.x)
          assertEquals(625.4414f, interactionEvents?.first()?.y)

          assertEquals(InteractionType.TouchEnd, interactionEvents?.last()?.interactionType)
          assertEquals(322.0039f, interactionEvents?.last()?.x)
          assertEquals(424.43848f, interactionEvents?.last()?.y)
        },
      )
  }

  @Test
  fun `register backfills previous replay recorded by an older sdk from persisted options`() {
    val oldReplayId = SentryId()
    writePreviousReplay(oldReplayId)
    PersistingOptionsObserver(fixture.options).apply {
      setRelease("io.sentry.sample@1.0.0+1")
      setEnvironment("previous-env")
      setDist("1")
    }
    // current run options differ and must not be used for the previous replay
    fixture.options.release = "io.sentry.sample@2.0.0+2"
    fixture.options.environment = "current-env"
    fixture.options.dist = "2"

    val replay = fixture.getSut(context)
    replay.register(fixture.scopes, fixture.options)

    verify(fixture.scopes)
      .captureReplay(
        check {
          assertThat(it.replayId).isEqualTo(oldReplayId)
          assertThat(it.release).isEqualTo("io.sentry.sample@1.0.0+1")
          assertThat(it.environment).isEqualTo("previous-env")
          assertThat(it.dist).isEqualTo("1")
        },
        any(),
      )
  }

  @Test
  fun `register backfills previous replay with the metadata stored with the replay`() {
    val oldReplayId = SentryId()
    writePreviousReplay(
      oldReplayId,
      mapOf(
        SEGMENT_KEY_RELEASE to "io.sentry.sample@1.0.0+1",
        SEGMENT_KEY_ENVIRONMENT to "recording-env",
        SEGMENT_KEY_SDK_NAME to "sentry.javascript.react-native",
        SEGMENT_KEY_SDK_VERSION to "7.0.0",
      ),
    )
    // neither the persisted options nor the current ones may be mixed in
    PersistingOptionsObserver(fixture.options).apply {
      setRelease("io.sentry.sample@0.9.0+0")
      setEnvironment("persisted-env")
      setDist("0")
    }
    fixture.options.release = "io.sentry.sample@2.0.0+2"
    fixture.options.sessionReplay.sdkVersion = SdkVersion("sentry.javascript.react-native", "7.1.0")

    val replay = fixture.getSut(context)
    replay.register(fixture.scopes, fixture.options)

    verify(fixture.scopes)
      .captureReplay(
        check {
          assertThat(it.replayId).isEqualTo(oldReplayId)
          assertThat(it.release).isEqualTo("io.sentry.sample@1.0.0+1")
          assertThat(it.environment).isEqualTo("recording-env")
          assertThat(it.dist).isNull()
          assertThat(it.sdk?.name).isEqualTo("sentry.javascript.react-native")
          assertThat(it.sdk?.version).isEqualTo("7.0.0")
        },
        any(),
      )
  }

  @Test
  fun `register falls back to current replay sdk when the previous replay did not store it`() {
    val oldReplayId = SentryId()
    writePreviousReplay(oldReplayId)
    fixture.options.sessionReplay.sdkVersion = SdkVersion("sentry.javascript.react-native", "7.1.0")

    val replay = fixture.getSut(context)
    replay.register(fixture.scopes, fixture.options)

    verify(fixture.scopes)
      .captureReplay(
        check {
          assertThat(it.replayId).isEqualTo(oldReplayId)
          assertThat(it.sdk?.name).isEqualTo("sentry.javascript.react-native")
          assertThat(it.sdk?.version).isEqualTo("7.1.0")
          assertThat(it.release).isNull()
          assertThat(it.environment).isNull()
        },
        any(),
      )
  }

  private fun writePreviousReplay(
    replayId: SentryId,
    extraSegmentValues: Map<String, String> = emptyMap(),
  ) {
    fixture.options.cacheDirPath = tmpDir.newFolder().absolutePath
    fixture.options.addScopeObserver(PersistingScopeObserver(fixture.options))
    val oldReplay = File(fixture.options.cacheDirPath, "replay_$replayId").also { it.mkdirs() }
    File(oldReplay, "1720693523997.jpg").outputStream().use {
      Bitmap.createBitmap(1, 1, ARGB_8888).compress(JPEG, 80, it)
      it.flush()
    }
    val scopeCache =
      File(fixture.options.cacheDirPath, PersistingScopeObserver.SCOPE_CACHE).also { it.mkdirs() }
    File(scopeCache, PersistingScopeObserver.REPLAY_FILENAME).writeText("\"$replayId\"")
    val segmentValues =
      mutableListOf(
        "$SEGMENT_KEY_HEIGHT=912",
        "$SEGMENT_KEY_WIDTH=416",
        "$SEGMENT_KEY_FRAME_RATE=1",
        "$SEGMENT_KEY_BIT_RATE=75000",
        "$SEGMENT_KEY_ID=0",
        "$SEGMENT_KEY_TIMESTAMP=2024-07-11T10:25:21.454Z",
        "$SEGMENT_KEY_REPLAY_TYPE=BUFFER",
      )
    extraSegmentValues.forEach { (key, value) -> segmentValues += "$key=$value" }
    File(oldReplay, ONGOING_SEGMENT).writeText(segmentValues.joinToString("\n"))
  }

  @Test
  fun `register cleans up old replays`() {
    val replayId = SentryId()

    fixture.options.cacheDirPath = tmpDir.newFolder().absolutePath
    val evenOlderReplay =
      File(fixture.options.cacheDirPath, "replay_${SentryId()}").also { it.mkdirs() }
    val scopeCache =
      File(fixture.options.cacheDirPath, PersistingScopeObserver.SCOPE_CACHE).also { it.mkdirs() }

    val captureStrategy = mock<CaptureStrategy> { on { currentReplayId }.thenReturn(replayId) }
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })
    replay.register(fixture.scopes, fixture.options)

    assertTrue(scopeCache.exists())
    assertFalse(evenOlderReplay.exists())
  }

  @Test
  fun `delayed startup cleanup keeps replays recorded by this process`() {
    val replayId = SentryId()
    fixture.options.cacheDirPath = tmpDir.newFolder().absolutePath
    val olderReplay =
      File(fixture.options.cacheDirPath, "replay_${SentryId()}").also { it.mkdirs() }
    // hold back the startup work, like a busy executor does
    val deferredTasks = mutableListOf<Runnable>()
    fixture.options.executorService = mock {
      doAnswer { deferredTasks += it.arguments[0] as Runnable }
        .whenever(mock)
        .submit(any<Runnable>())
    }

    val captureStrategy = mock<CaptureStrategy> { on { currentReplayId }.thenReturn(replayId) }
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })
    replay.register(fixture.scopes, fixture.options)
    replay.startBuffering()
    // a flushed segment video that is still waiting for the transport
    val stoppedReplay =
      File(fixture.options.cacheDirPath, "replay_$replayId").also {
        it.mkdirs()
        File(it, "0.mp4").writeBytes(byteArrayOf(1, 2, 3))
      }
    replay.stop()

    deferredTasks.forEach { it.run() }

    assertTrue(File(stoppedReplay, "0.mp4").exists())
    assertFalse(olderReplay.exists())
  }

  @Test
  fun `second SDK init keeps replays recorded by the first one`() {
    val firstReplayId = SentryId()
    fixture.options.cacheDirPath = tmpDir.newFolder().absolutePath
    val firstStrategy = mock<CaptureStrategy> { on { currentReplayId }.thenReturn(firstReplayId) }
    val first = fixture.getSut(context, replayCaptureStrategyProvider = { firstStrategy })
    first.register(fixture.scopes, fixture.options)
    first.startBuffering()
    val firstReplay =
      File(fixture.options.cacheDirPath, "replay_$firstReplayId").also {
        it.mkdirs()
        File(it, "0.mp4").writeBytes(byteArrayOf(1, 2, 3))
      }
    first.stop()
    first.close()

    // a new Sentry.init registers a new integration, which runs the startup cleanup again
    val secondStrategy = mock<CaptureStrategy> { on { currentReplayId }.thenReturn(SentryId()) }
    val second = fixture.getSut(context, replayCaptureStrategyProvider = { secondStrategy })
    second.register(fixture.scopes, fixture.options)

    assertTrue(File(firstReplay, "0.mp4").exists())
  }

  @Test
  fun `delayed startup task does not finalize a replay recorded by this process`() {
    val replayId = SentryId()
    fixture.options.cacheDirPath = tmpDir.newFolder().absolutePath
    fixture.options.addScopeObserver(PersistingScopeObserver(fixture.options))
    val deferredTasks = mutableListOf<Runnable>()
    fixture.options.executorService = mock {
      doAnswer { deferredTasks += it.arguments[0] as Runnable }
        .whenever(mock)
        .submit(any<Runnable>())
    }

    val captureStrategy = mock<CaptureStrategy> { on { currentReplayId }.thenReturn(replayId) }
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })
    replay.register(fixture.scopes, fixture.options)
    replay.startBuffering()
    val currentReplay =
      File(fixture.options.cacheDirPath, "replay_$replayId").also {
        it.mkdirs()
        File(it, "0.mp4").writeBytes(byteArrayOf(1, 2, 3))
      }
    // the scope observer persisted this replay's id after a flush, before the startup task ran
    File(fixture.options.cacheDirPath, PersistingScopeObserver.SCOPE_CACHE).also {
      it.mkdirs()
      File(it, PersistingScopeObserver.REPLAY_FILENAME).writeText("\"$replayId\"")
    }

    deferredTasks.forEach { it.run() }

    assertTrue(File(currentReplay, "0.mp4").exists())
    verify(fixture.scopes, never()).captureReplay(any(), any())
  }

  @Test
  fun `onScreenshotRecorded supplies screen from scope to replay cache`() {
    val captureStrategy =
      mock<CaptureStrategy> {
        doAnswer {
            ((it.arguments[1] as ReplayCache.(frameTimestamp: Long) -> Unit)).invoke(
              fixture.replayCache,
              1720693523997,
            )
          }
          .whenever(mock)
          .onScreenshotRecorded(anyOrNull<Bitmap>(), any())
      }
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    fixture.scopes.configureScope { it.screen = "MainActivity" }
    replay.register(fixture.scopes, fixture.options)
    replay.start()

    replay.onScreenshotRecorded(mock<Bitmap>())

    verify(fixture.replayCache).addFrame(any<Bitmap>(), any(), eq("MainActivity"))
  }

  @Test
  fun `onScreenshotRecorded pauses replay when offline for sessions`() {
    val captureStrategy = getSessionCaptureStrategy(fixture.options)
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.onScreenshotRecorded(mock<Bitmap>())

    replay.onConnectionStatusChanged(DISCONNECTED)
    verify(recorder).pause()
  }

  @Test
  fun `onScreenshotRecorded pauses replay when rate-limited for sessions`() {
    val captureStrategy = getSessionCaptureStrategy(fixture.options)
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
        isRateLimited = true,
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.onScreenshotRecorded(mock<Bitmap>())

    verify(recorder).pause()
  }

  @Test
  fun `onConnectionStatusChanged pauses replay when offline for sessions`() {
    val captureStrategy = getSessionCaptureStrategy(fixture.options)
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.onConnectionStatusChanged(DISCONNECTED)

    verify(recorder).pause()
  }

  @Test
  fun `onConnectionStatusChanged resumes replay when back-online for sessions`() {
    val captureStrategy = getSessionCaptureStrategy(fixture.options)
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.onConnectionStatusChanged(DISCONNECTED)
    replay.onConnectionStatusChanged(CONNECTED)

    verify(recorder).resume()
  }

  @Test
  fun `onRateLimitChanged pauses replay when rate-limited for sessions`() {
    val captureStrategy = getSessionCaptureStrategy(fixture.options)
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
        isRateLimited = true,
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.onRateLimitChanged(fixture.rateLimiter)

    verify(recorder).pause()
  }

  @Test
  fun `onRateLimitChanged resumes replay when rate-limit lifted for sessions`() {
    val captureStrategy = getSessionCaptureStrategy(fixture.options)
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
        isRateLimited = true,
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()

    replay.onRateLimitChanged(fixture.rateLimiter)
    whenever(fixture.rateLimiter.isActiveForCategory(any())).thenReturn(false)
    replay.onRateLimitChanged(fixture.rateLimiter)

    verify(recorder).resume()
  }

  @Test
  fun `continues recording after converting to session strategy without extra config change`() {
    // Force buffer mode at start, but enable onError sample so captureReplay triggers
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { isFullSession ->
          // Always start with buffer strategy regardless of sampling
          BufferCaptureStrategy(
            fixture.options,
            fixture.scopes,
            SystemEpochClock.getInstance(),
            fixture.options.monotonicTicker,
            // run tasks synchronously in tests
            mock {
              whenever(mock.submit(any<Runnable>())).doAnswer {
                (it.arguments[0] as Runnable).run()
                null
              }
            },
            mock {
              whenever(mock.submit(any<Runnable>())).doAnswer {
                (it.arguments[0] as Runnable).run()
                null
              }
            },
          ) { _ ->
            fixture.replayCache
          }
        },
      )

    fixture.options.sessionReplay.sessionSampleRate = 0.0 // ensure buffer mode initially
    fixture.options.sessionReplay.onErrorSampleRate = 1.0
    fixture.options.cacheDirPath = tmpDir.newFolder().absolutePath

    replay.register(fixture.scopes, fixture.options)
    replay.start()

    val config = ScreenshotRecorderConfig(100, 200, 1f, 1f, 1, 20_000)
    replay.onConfigurationChanged(config)

    // Trigger convert() via captureReplay
    replay.captureReplay(false)

    // Now, without invoking another config change, record a frame
    // Reset interactions to assert only post-convert capture
    reset(fixture.scopes)
    replay.onScreenshotRecorded(mock())

    // Should capture a session segment after conversion without additional config changes
    verify(fixture.scopes).captureReplay(any(), any())
  }

  private fun createQueuedBufferReplay(
    nowProvider: () -> Long,
    ticker: TestMonotonicTicker,
    holdQueue: () -> Boolean,
    queuedTasks: ArrayDeque<Runnable>,
    capturedSegmentIds: MutableList<Int>,
  ): ReplayIntegration {
    whenever(fixture.replayCache.firstFrameTimestamp()).thenAnswer {
      nowProvider() - VIDEO_DURATION
    }
    val replayExecutor =
      mock<java.util.concurrent.ScheduledExecutorService> {
        whenever(mock.submit(any<Runnable>())).doAnswer { invocation ->
          val task = invocation.arguments[0] as Runnable
          if (holdQueue()) queuedTasks.addLast(task) else task.run()
          null
        }
      }
    val persistingExecutor =
      mock<java.util.concurrent.ScheduledExecutorService> {
        whenever(mock.submit(any<Runnable>())).doAnswer { invocation ->
          (invocation.arguments[0] as Runnable).run()
          null
        }
      }
    doAnswer { invocation ->
        capturedSegmentIds += (invocation.arguments[0] as io.sentry.SentryReplayEvent).segmentId
        SentryId()
      }
      .whenever(fixture.scopes)
      .captureReplay(any(), any())

    val epochClock = EpochClock {
      Timestamp.ofEpochNanos(TimeUnit.MILLISECONDS.toNanos(nowProvider()))
    }
    fixture.options.cacheDirPath = tmpDir.newFolder().absolutePath
    return fixture.getSut(
      context,
      sessionSampleRate = 0.0,
      onErrorSampleRate = 1.0,
      epochClock = epochClock,
      recorderProvider = { mock() },
      replayCaptureStrategyProvider = {
        BufferCaptureStrategy(
          fixture.options,
          fixture.scopes,
          epochClock,
          ticker,
          replayExecutor,
          persistingExecutor,
        ) { _ ->
          fixture.replayCache
        }
      },
    )
  }

  @Test
  fun `queued configuration change before captureReplay does not repeat session segment id`() {
    var now = 1_720_693_524_000L
    val ticker = TestMonotonicTicker()
    var holdQueue = false
    val queuedTasks = ArrayDeque<Runnable>()
    val capturedSegmentIds = mutableListOf<Int>()
    val replay =
      createQueuedBufferReplay({ now }, ticker, { holdQueue }, queuedTasks, capturedSegmentIds)

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    val config = ScreenshotRecorderConfig(100, 200, 1f, 1f, 1, 20_000)
    replay.onConfigurationChanged(config)

    holdQueue = true
    replay.onConfigurationChanged(config.copy(recordingWidth = 200, recordingHeight = 100))
    replay.captureReplay(false)

    holdQueue = false
    while (queuedTasks.isNotEmpty()) {
      queuedTasks.removeFirst().run()
    }

    now += fixture.options.sessionReplay.sessionSegmentDuration
    ticker.advance(fixture.options.sessionReplay.sessionSegmentDuration, TimeUnit.MILLISECONDS)
    replay.onScreenshotRecorded(mock())

    assertThat(capturedSegmentIds).containsExactly(0, 1, 2).inOrder()
  }

  @Test
  fun `queued frame rotating out a buffered segment before captureReplay does not skip a session segment id`() {
    var now = 1_720_693_524_000L
    val ticker = TestMonotonicTicker()
    var holdQueue = false
    val queuedTasks = ArrayDeque<Runnable>()
    val capturedSegmentIds = mutableListOf<Int>()
    val replay =
      createQueuedBufferReplay({ now }, ticker, { holdQueue }, queuedTasks, capturedSegmentIds)

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    val config = ScreenshotRecorderConfig(100, 200, 1f, 1f, 1, 20_000)
    replay.onConfigurationChanged(config)

    // Buffer two segments: segment 0 ends at now, segment 1 ends 20s later
    replay.pause()
    replay.resume()
    now += 20_000L
    ticker.advance(20_000L, TimeUnit.MILLISECONDS)
    replay.onConfigurationChanged(config.copy(recordingWidth = 200, recordingHeight = 100))

    // Move past errorReplayDuration for segment 0 only, then queue add_frame ahead of captureReplay
    now += 15_000L
    ticker.advance(15_000L, TimeUnit.MILLISECONDS)
    holdQueue = true
    replay.onScreenshotRecorded(mock())
    replay.captureReplay(false)

    holdQueue = false
    while (queuedTasks.isNotEmpty()) {
      queuedTasks.removeFirst().run()
    }

    now += fixture.options.sessionReplay.sessionSegmentDuration
    ticker.advance(fixture.options.sessionReplay.sessionSegmentDuration, TimeUnit.MILLISECONDS)
    replay.onScreenshotRecorded(mock())

    assertThat(capturedSegmentIds).containsExactly(0, 1, 2).inOrder()
  }

  @Test
  fun `queued pause before captureReplay advances session segment id even when current segment fails`() {
    var now = 1_720_693_524_000L
    val ticker = TestMonotonicTicker()
    var holdQueue = false
    val queuedTasks = ArrayDeque<Runnable>()
    val capturedSegmentIds = mutableListOf<Int>()
    var createCalls = 0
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
      .thenAnswer {
        // Call 1 (pause) and call 3 (session) succeed; call 2 (capture_replay current segment)
        // fails
        if (++createCalls == 2) null else GeneratedVideo(File("0.mp4"), 5, VIDEO_DURATION)
      }
    val replay =
      createQueuedBufferReplay({ now }, ticker, { holdQueue }, queuedTasks, capturedSegmentIds)

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.onConfigurationChanged(ScreenshotRecorderConfig(100, 200, 1f, 1f, 1, 20_000))

    holdQueue = true
    replay.pause()
    replay.captureReplay(false)

    holdQueue = false
    while (queuedTasks.isNotEmpty()) {
      queuedTasks.removeFirst().run()
    }

    now += fixture.options.sessionReplay.sessionSegmentDuration
    ticker.advance(fixture.options.sessionReplay.sessionSegmentDuration, TimeUnit.MILLISECONDS)
    replay.onScreenshotRecorded(mock())

    assertThat(capturedSegmentIds).containsExactly(0, 1).inOrder()
  }

  @Test
  fun `buffered-only captureReplay keeps converted segmentTimestamp after idle gap`() {
    var now = 1_720_693_524_000L
    val ticker = TestMonotonicTicker()
    val queuedTasks = ArrayDeque<Runnable>()
    val capturedSegmentIds = mutableListOf<Int>()
    var createCalls = 0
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
      .thenAnswer {
        if (++createCalls == 2) null else GeneratedVideo(File("0.mp4"), 5, VIDEO_DURATION)
      }
    val replay =
      createQueuedBufferReplay({ now }, ticker, { false }, queuedTasks, capturedSegmentIds)

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    val config = ScreenshotRecorderConfig(100, 200, 1f, 1f, 1, 20_000)
    replay.onConfigurationChanged(config)
    replay.onConfigurationChanged(config.copy(recordingWidth = 200, recordingHeight = 100))

    now += 20_000L
    ticker.advance(20_000L, TimeUnit.MILLISECONDS)
    replay.captureReplay(false)

    // 1s after conversion is still inside the first session segment; rewinding segmentTimestamp to
    // the buffered segment would emit a premature catch-up segment here.
    now += 1_000L
    ticker.advance(1_000L, TimeUnit.MILLISECONDS)
    replay.onScreenshotRecorded(mock())
    assertThat(capturedSegmentIds).containsExactly(0)

    val remaining = fixture.options.sessionReplay.sessionSegmentDuration - 1_000L
    now += remaining
    ticker.advance(remaining, TimeUnit.MILLISECONDS)
    replay.onScreenshotRecorded(mock())
    assertThat(capturedSegmentIds).containsExactly(0, 1).inOrder()
  }

  @Test
  fun `buffered-only captureReplay keeps converted segmentTimestamp across backward wall-clock jump`() {
    val initialNow = 1_720_693_524_000L
    var now = initialNow
    val ticker = TestMonotonicTicker()
    val queuedTasks = ArrayDeque<Runnable>()
    val capturedSegmentIds = mutableListOf<Int>()
    var createCalls = 0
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
      .thenAnswer {
        if (++createCalls == 2) null else GeneratedVideo(File("0.mp4"), 5, VIDEO_DURATION)
      }
    val replay =
      createQueuedBufferReplay({ now }, ticker, { false }, queuedTasks, capturedSegmentIds)
    // Pre-jump frame stays on the old timeline until followJump buffers it.
    whenever(fixture.replayCache.firstFrameTimestamp()).thenReturn(initialNow - VIDEO_DURATION)

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.onConfigurationChanged(ScreenshotRecorderConfig(100, 200, 1f, 1f, 1, 20_000))

    now -= 600_000L
    replay.onScreenshotRecorded(mock())
    replay.captureReplay(false)

    now += fixture.options.sessionReplay.sessionSegmentDuration
    ticker.advance(fixture.options.sessionReplay.sessionSegmentDuration, TimeUnit.MILLISECONDS)
    replay.onScreenshotRecorded(mock())

    assertThat(capturedSegmentIds).containsExactly(0, 1).inOrder()
  }

  @Test
  fun `closed replay cannot be started`() {
    val replay = fixture.getSut(context)
    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.close()

    replay.start()

    assertFalse(replay.isRecording)
  }

  @Test
  fun `if recording is paused in configChanges re-pauses it again`() {
    val recorderConfig = mock<ScreenshotRecorderConfig>()
    val captureStrategy = mock<CaptureStrategy>()
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.pause()
    replay.onConfigurationChanged(recorderConfig)

    verify(captureStrategy).onConfigurationChanged(eq(recorderConfig))
    verify(recorder, times(1)).start()
    verify(recorder, times(2)).pause()
  }

  @Test
  fun `onTouchEvent does nothing when not started or resumed`() {
    val captureStrategy = mock<CaptureStrategy>()
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.pause()
    replay.onTouchEvent(mock())

    verify(captureStrategy, never()).onTouchEvent(any())
  }

  @Test
  fun `pauseTouchTracking drops touches but keeps recording screenshots`() {
    val captureStrategy = mock<CaptureStrategy>()
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.pauseTouchTracking()
    replay.onTouchEvent(mock())

    verify(captureStrategy, never()).onTouchEvent(any())
    verify(recorder, never()).pause()
    verify(captureStrategy, never()).pause()
    assertTrue(replay.isRecording)

    replay.resumeTouchTracking()
    replay.onTouchEvent(mock())

    verify(captureStrategy).onTouchEvent(any())
  }

  @Test
  fun `resume does not resume paused touch tracking`() {
    val captureStrategy = mock<CaptureStrategy>()
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.pauseTouchTracking()
    replay.pause()
    replay.resume()
    replay.onTouchEvent(mock())

    verify(captureStrategy, never()).onTouchEvent(any())
  }

  @Test
  fun `resumeTouchTracking does not record touches while replay is paused`() {
    val captureStrategy = mock<CaptureStrategy>()
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.pauseTouchTracking()
    replay.pause()
    replay.resumeTouchTracking()
    replay.onTouchEvent(mock())

    verify(captureStrategy, never()).onTouchEvent(any())

    replay.resume()
    replay.onTouchEvent(mock())

    verify(captureStrategy).onTouchEvent(any())
  }

  @Test
  fun `paused touch tracking stays paused for new replays`() {
    val firstStrategy = mock<CaptureStrategy>()
    val secondStrategy = mock<CaptureStrategy>()
    val thirdStrategy = mock<CaptureStrategy>()
    val strategies = ArrayDeque(listOf(firstStrategy, secondStrategy, thirdStrategy))
    val replay =
      fixture.getSut(context, replayCaptureStrategyProvider = { strategies.removeFirst() })

    replay.register(fixture.scopes, fixture.options)
    // called before any replay is started
    replay.pauseTouchTracking()
    replay.onAppForegrounded(true)
    replay.onTouchEvent(mock())
    replay.onAppForegrounded(true)
    replay.onTouchEvent(mock())
    replay.stop()
    replay.start()
    replay.onTouchEvent(mock())

    verify(firstStrategy, never()).onTouchEvent(any())
    verify(secondStrategy, never()).onTouchEvent(any())
    verify(thirdStrategy, never()).onTouchEvent(any())
  }

  @Test
  fun `when paused manually onConnectionStatusChanged does not resume`() {
    val captureStrategy = getSessionCaptureStrategy(fixture.options)
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.onConnectionStatusChanged(DISCONNECTED)
    replay.pause()
    replay.onConnectionStatusChanged(CONNECTED)

    verify(recorder, never()).resume()
  }

  @Test
  fun `when paused manually onRateLimitChanged does not resume`() {
    val captureStrategy = getSessionCaptureStrategy(fixture.options)
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
        isRateLimited = true,
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()

    replay.onRateLimitChanged(fixture.rateLimiter)
    replay.pause()
    whenever(fixture.rateLimiter.isActiveForCategory(any())).thenReturn(false)
    replay.onRateLimitChanged(fixture.rateLimiter)

    verify(recorder, never()).resume()
  }

  @Test
  fun `when rate limit is active manual resume does nothing`() {
    val captureStrategy = getSessionCaptureStrategy(fixture.options)
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
        isRateLimited = true,
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()

    replay.pause()
    replay.resume()

    verify(recorder, never()).resume()
  }

  @Test
  fun `when no connection manual resume does nothing`() {
    val captureStrategy = getSessionCaptureStrategy(fixture.options)
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.onConnectionStatusChanged(DISCONNECTED)
    replay.start()

    replay.pause()
    replay.resume()

    verify(recorder, never()).resume()
  }

  @Test
  fun `when already paused does not pause again`() {
    val captureStrategy = getSessionCaptureStrategy(fixture.options)
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()

    replay.pause()
    replay.pause()

    verify(recorder).pause()
  }

  @Test
  fun `when already resumed does not resume again`() {
    val captureStrategy = getSessionCaptureStrategy(fixture.options)
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(
        context,
        recorderProvider = { recorder },
        replayCaptureStrategyProvider = { captureStrategy },
      )

    replay.register(fixture.scopes, fixture.options)
    replay.start()

    replay.pause()
    replay.resume()

    replay.resume()

    verify(recorder).resume()
  }

  @Test
  fun `debug masking is disabled by default`() {
    val replay = fixture.getSut(context)
    assertFalse(replay.isDebugMaskingOverlayEnabled)
  }

  @Test
  fun `debug masking can be enabled and disabled`() {
    val replay = fixture.getSut(context)
    replay.enableDebugMaskingOverlay()
    assertTrue(replay.isDebugMaskingOverlayEnabled)

    replay.disableDebugMaskingOverlay()
    assertFalse(replay.isDebugMaskingOverlayEnabled)
  }

  @Test
  fun `snapshot observer is invoked with bitmap and metadata`() {
    var callbackInvoked = false
    var receivedTimestamp = 0L
    var receivedScreen: String? = null
    var receivedBitmap: Bitmap? = null

    val captureStrategy =
      mock<CaptureStrategy> {
        doAnswer {
            ((it.arguments[1] as ReplayCache.(frameTimestamp: Long) -> Unit)).invoke(
              fixture.replayCache,
              1720693523997,
            )
          }
          .whenever(mock)
          .onScreenshotRecorded(anyOrNull<Bitmap>(), any())
      }
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    fixture.scopes.configureScope { it.screen = "MainActivity" }
    replay.register(fixture.scopes, fixture.options)
    replay.start()

    fixture.options.sessionReplay.frameObserver =
      SentryReplayOptions.ReplayFrameObserver { hint, frameTimestamp, screenName ->
        callbackInvoked = true
        receivedTimestamp = frameTimestamp
        receivedScreen = screenName
        receivedBitmap = hint.getAs(TypeCheckHint.REPLAY_FRAME_BITMAP, Bitmap::class.java)
      }

    val copyBitmap = mock<Bitmap>()
    val sourceBitmap =
      mock<Bitmap> {
        on { config } doReturn ARGB_8888
        on { copy(any(), any()) } doReturn copyBitmap
      }
    replay.onScreenshotRecorded(sourceBitmap)

    assertTrue(callbackInvoked)
    assertEquals(1720693523997, receivedTimestamp)
    assertEquals("MainActivity", receivedScreen)
    assertEquals(copyBitmap, receivedBitmap)
  }

  @Test
  fun `snapshot observer exception does not prevent frame storage`() {
    val captureStrategy =
      mock<CaptureStrategy> {
        doAnswer {
            ((it.arguments[1] as ReplayCache.(frameTimestamp: Long) -> Unit)).invoke(
              fixture.replayCache,
              1720693523997,
            )
          }
          .whenever(mock)
          .onScreenshotRecorded(anyOrNull<Bitmap>(), any())
      }
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.register(fixture.scopes, fixture.options)
    replay.start()

    fixture.options.sessionReplay.frameObserver =
      SentryReplayOptions.ReplayFrameObserver { _, _, _ ->
        throw RuntimeException("test")
      }

    val sourceBitmap =
      mock<Bitmap> {
        on { config } doReturn ARGB_8888
        on { copy(any(), any()) } doReturn mock<Bitmap>()
      }
    replay.onScreenshotRecorded(sourceBitmap)

    verify(fixture.replayCache).addFrame(any<Bitmap>(), any(), anyOrNull())
  }

  @Test
  fun `snapshot observer is not invoked when null`() {
    val captureStrategy =
      mock<CaptureStrategy> {
        doAnswer {
            ((it.arguments[1] as ReplayCache.(frameTimestamp: Long) -> Unit)).invoke(
              fixture.replayCache,
              1720693523997,
            )
          }
          .whenever(mock)
          .onScreenshotRecorded(anyOrNull<Bitmap>(), any())
      }
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.register(fixture.scopes, fixture.options)
    replay.start()

    replay.onScreenshotRecorded(mock<Bitmap>())

    verify(fixture.replayCache).addFrame(any<Bitmap>(), any(), anyOrNull())
  }

  @Test
  fun `registerTraceId does nothing when replay is not started`() {
    val replay = fixture.getSut(context)

    replay.register(fixture.scopes, fixture.options)
    // Don't call start()

    // Should not throw
    replay.registerTraceId(SentryId())
  }

  @Test
  fun `registerTraceId forwards to capture strategy when recording`() {
    var traceIdRegistered: SentryId? = null
    val captureStrategy =
      mock<CaptureStrategy> {
        on { currentReplayId }.thenReturn(SentryId())
        doAnswer { traceIdRegistered = it.arguments[0] as SentryId }
          .whenever(mock)
          .registerTraceId(any())
      }
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })

    replay.register(fixture.scopes, fixture.options)
    replay.start()

    val traceId = SentryId()
    replay.registerTraceId(traceId)

    assertEquals(traceId, traceIdRegistered)
  }

  @Test
  fun `close shuts down replay executors`() {
    fixture.options.cacheDirPath = tmpDir.newFolder().absolutePath

    val replay = fixture.getSut(context)
    replay.register(fixture.scopes, fixture.options)
    replay.start()
    replay.stop()
    replay.close()

    assertTrue(replay.replayExecutor.isShutdown)
    assertTrue(replay.persistingExecutor.isShutdown)
  }

  @Test
  fun `records with the recorder set with setRecorder`() {
    val recorder = mock<Recorder>()
    val replay = fixture.getSut(context)
    replay.setRecorder(recorder)

    replay.register(fixture.scopes, fixture.options)
    replay.start()

    verify(recorder).start()
  }

  @Test
  fun `setRecorder after register keeps the registered recorder`() {
    val registered = mock<Recorder>()
    val late = mock<Recorder>()
    val replay = fixture.getSut(context)
    replay.setRecorder(registered)
    replay.register(fixture.scopes, fixture.options)

    replay.setRecorder(late)
    replay.start()

    verify(registered).start()
    verify(late, never()).start()
  }

  @Test
  fun `sizes the recorder set with setRecorder from the app's window on each start`() {
    val recorder = mock<Recorder>()
    val replay =
      fixture.getSut(context, replayCaptureStrategyProvider = { mock<CaptureStrategy>() })
    replay.setRecorder(recorder)
    replay.register(fixture.scopes, fixture.options)
    val root = buildActivity(Activity::class.java).setup().get().window.decorView
    val config =
      ScreenshotRecorderConfig.fromSize(
        context,
        fixture.options.sessionReplay,
        root.width,
        root.height,
      )

    replay.start()
    replay.rootViewsSpy.listeners.forEach { it.onRootViewsChanged(root, true) }
    replay.stop()
    replay.start()
    replay.rootViewsSpy.listeners.forEach { it.onRootViewsChanged(root, true) }

    verify(recorder, times(2)).onConfigurationChanged(config)
  }

  @Test
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun `pixel frames are stored as frames of their size`() {
    val frames = mutableListOf<Bitmap>()
    whenever(fixture.replayCache.addFrame(any<Bitmap>(), any(), anyOrNull())).doAnswer {
      val bitmap = it.arguments[0] as Bitmap
      frames += bitmap.copy(bitmap.config!!, false)
    }
    val captureStrategy =
      mock<CaptureStrategy> {
        doAnswer {
            ((it.arguments[1] as ReplayCache.(frameTimestamp: Long) -> Unit)).invoke(
              fixture.replayCache,
              1720693523997,
            )
          }
          .whenever(mock)
          .onScreenshotRecorded(anyOrNull<Bitmap>(), any())
      }
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })
    fixture.scopes.configureScope { it.screen = "MainActivity" }
    replay.register(fixture.scopes, fixture.options)
    replay.start()

    // Red and blue equal in both colours: Robolectric's native bitmaps use the host's byte order.
    val green = byteArrayOf(0, -1, 0, -1)
    val white = byteArrayOf(-1, -1, -1, -1)
    val callback: ScreenshotRecorderCallback = replay
    callback.onScreenshotRecorded(green + white, 2, 1)
    callback.onScreenshotRecorded(white + green, 1, 2)

    verify(fixture.replayCache, times(2))
      .addFrame(any<Bitmap>(), eq(1720693523997), eq("MainActivity"))
    assertThat(frames.map { it.width to it.height }).containsExactly(2 to 1, 1 to 2).inOrder()
    assertThat(frames[0].getPixel(0, 0)).isEqualTo(Color.GREEN)
    assertThat(frames[0].getPixel(1, 0)).isEqualTo(Color.WHITE)
    assertThat(frames[1].getPixel(0, 0)).isEqualTo(Color.WHITE)
    assertThat(frames[1].getPixel(0, 1)).isEqualTo(Color.GREEN)
  }

  @Test
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun `pixel frames of the same size reuse one bitmap`() {
    val stored = mutableListOf<Bitmap>()
    val copies = mutableListOf<Bitmap>()
    whenever(fixture.replayCache.addFrame(any<Bitmap>(), any(), anyOrNull())).doAnswer {
      val bitmap = it.arguments[0] as Bitmap
      stored += bitmap
      copies += bitmap.copy(bitmap.config!!, false)
    }
    val captureStrategy =
      mock<CaptureStrategy> {
        doAnswer {
            ((it.arguments[1] as ReplayCache.(frameTimestamp: Long) -> Unit)).invoke(
              fixture.replayCache,
              1720693523997,
            )
          }
          .whenever(mock)
          .onScreenshotRecorded(anyOrNull<Bitmap>(), any())
      }
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })
    replay.register(fixture.scopes, fixture.options)
    replay.start()

    val green = byteArrayOf(0, -1, 0, -1)
    val white = byteArrayOf(-1, -1, -1, -1)
    replay.onScreenshotRecorded(green + white, 2, 1)
    replay.onScreenshotRecorded(white + green, 2, 1)

    assertThat(stored).hasSize(2)
    assertThat(stored[1]).isSameInstanceAs(stored[0])
    assertThat(stored[1].isRecycled).isFalse()
    assertThat(copies[0].getPixel(0, 0)).isEqualTo(Color.GREEN)
    assertThat(copies[1].getPixel(0, 0)).isEqualTo(Color.WHITE)
    assertThat(copies[1].getPixel(1, 0)).isEqualTo(Color.GREEN)
  }

  @Test
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun `stop releases the pixel frames' bitmap after the queued frames`() {
    val stored = mutableListOf<Bitmap>()
    whenever(fixture.replayCache.addFrame(any<Bitmap>(), any(), anyOrNull())).doAnswer {
      stored += it.arguments[0] as Bitmap
    }
    lateinit var replay: ReplayIntegration
    val captureStrategy =
      mock<CaptureStrategy> {
        doAnswer {
            val store = it.arguments[1] as ReplayCache.(frameTimestamp: Long) -> Unit
            replay.replayExecutor.submit { store(fixture.replayCache, 1720693523997) }
          }
          .whenever(mock)
          .onScreenshotRecorded(anyOrNull<Bitmap>(), any())
      }
    replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })
    replay.register(fixture.scopes, fixture.options)
    replay.start()
    val executorHeld = CountDownLatch(1)
    replay.replayExecutor.submit { executorHeld.await(10, TimeUnit.SECONDS) }
    replay.onScreenshotRecorded(ByteArray(8), 2, 1)

    replay.stop()
    executorHeld.countDown()
    replay.replayExecutor.submit {}!!.get(10, TimeUnit.SECONDS)

    assertThat(stored).hasSize(1)
    assertThat(stored[0].isRecycled).isTrue()
  }

  @Test
  fun `pixel frames are dropped while stopped or paused, or of the wrong size`() {
    val captureStrategy = mock<CaptureStrategy>()
    val replay = fixture.getSut(context, replayCaptureStrategyProvider = { captureStrategy })
    replay.register(fixture.scopes, fixture.options)

    replay.onScreenshotRecorded(ByteArray(8), 2, 1)
    replay.start()
    replay.onScreenshotRecorded(ByteArray(4), 2, 1)
    replay.onScreenshotRecorded(ByteArray(0), 0, 0)
    replay.pause()
    replay.onScreenshotRecorded(ByteArray(8), 2, 1)

    verify(captureStrategy, never()).onScreenshotRecorded(anyOrNull<Bitmap>(), any())
  }

  private fun getSessionCaptureStrategy(options: SentryOptions): SessionCaptureStrategy =
    SessionCaptureStrategy(
      options,
      null,
      SystemEpochClock.getInstance(),
      options.monotonicTicker,
      executor =
        mock {
          whenever(mock.submit(any<Runnable>())).doAnswer {
            (it.arguments[0] as Runnable).run()
            null
          }
        },
      persistingExecutor =
        mock {
          whenever(mock.submit(any<Runnable>())).doAnswer {
            (it.arguments[0] as Runnable).run()
            null
          }
        },
    )
}
