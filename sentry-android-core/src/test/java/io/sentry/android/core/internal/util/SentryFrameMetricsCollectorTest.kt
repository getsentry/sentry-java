package io.sentry.android.core.internal.util

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.Display
import android.view.FrameMetrics
import android.view.Window
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.sentry.ILogger
import io.sentry.SentryOptions
import io.sentry.android.core.BuildInfoProvider
import io.sentry.test.getCtor
import io.sentry.test.getProperty
import io.sentry.test.injectForField
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.mockito.Mockito.spy
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Shadows

@RunWith(AndroidJUnit4::class)
class SentryFrameMetricsCollectorTest {
  private lateinit var context: Context

  private val className = "io.sentry.android.core.internal.util.SentryFrameMetricsCollector"
  private val ctorTypes =
    arrayOf(Context::class.java, SentryOptions::class.java, BuildInfoProvider::class.java)
  private val fixture = Fixture()

  private class Fixture {
    private val mockDsn = "http://key@localhost/proj"
    val buildInfo =
      mock<BuildInfoProvider> { whenever(it.sdkInfoVersion).thenReturn(Build.VERSION_CODES.N) }
    val mockLogger = mock<ILogger>()
    val options =
      spy(SentryOptions()).apply {
        dsn = mockDsn
        isDebug = true
        setLogger(mockLogger)
      }

    val activity = mock<Activity>()
    val window = mock<Window>()
    val activity2 = mock<Activity>()
    val window2 = mock<Window>()

    var addOnFrameMetricsAvailableListenerCounter = 0
    var removeOnFrameMetricsAvailableListenerCounter = 0
    val windowFrameMetricsManager =
      object : SentryFrameMetricsCollector.WindowFrameMetricsManager {
        override fun addOnFrameMetricsAvailableListener(
          window: Window,
          frameMetricsAvailableListener: Window.OnFrameMetricsAvailableListener?,
          handler: Handler?,
        ) {
          addOnFrameMetricsAvailableListenerCounter++
        }

        override fun removeOnFrameMetricsAvailableListener(
          window: Window,
          frameMetricsAvailableListener: Window.OnFrameMetricsAvailableListener?,
        ) {
          removeOnFrameMetricsAvailableListenerCounter++
        }
      }

    fun getSut(
      context: Context,
      buildInfoProvider: BuildInfoProvider = buildInfo,
      prepare: Boolean = true,
    ): SentryFrameMetricsCollector {
      whenever(activity.window).thenReturn(window)
      whenever(activity2.window).thenReturn(window2)
      addOnFrameMetricsAvailableListenerCounter = 0
      removeOnFrameMetricsAvailableListenerCounter = 0
      val collector =
        SentryFrameMetricsCollector(context, options, buildInfoProvider, windowFrameMetricsManager)
      if (prepare) {
        collector.prepare()
        if (collector.getProperty<Boolean>("handlerThreadStarted")) {
          awaitHandler(collector)
        }
      }
      return collector
    }

    // the handler is created asynchronously on the HandlerThread once its looper is prepared
    fun awaitHandler(collector: SentryFrameMetricsCollector) {
      val deadline = System.currentTimeMillis() + 5_000
      while (collector.getProperty<Handler?>("handler") == null) {
        check(System.currentTimeMillis() < deadline) { "frame metrics handler was never created" }
        Thread.sleep(1)
      }
    }
  }

  @BeforeTest
  fun `set up`() {
    context = ApplicationProvider.getApplicationContext()
  }

  @Test
  fun `when null param is provided, invalid argument is thrown`() {
    val ctor = className.getCtor(ctorTypes)

    assertFailsWith<IllegalArgumentException> {
      ctor.newInstance(arrayOf(null, mock<SentryOptions>(), mock()))
    }
    assertFailsWith<IllegalArgumentException> {
      ctor.newInstance(arrayOf(mock<Context>(), null, mock()))
    }
    assertFailsWith<IllegalArgumentException> {
      ctor.newInstance(arrayOf(mock<Context>(), mock<SentryOptions>(), null))
    }
  }

  @Test
  fun `collector works only on api 24+`() {
    val buildInfo =
      mock<BuildInfoProvider> { whenever(it.sdkInfoVersion).thenReturn(Build.VERSION_CODES.M) }
    val collector = fixture.getSut(context, buildInfo)
    val id = collector.startCollection(mock())
    assertNull(id)
  }

  @Test
  fun `collector works only if context is instance of Application`() {
    val collector = fixture.getSut(mock())
    val id = collector.startCollection(mock())
    assertNull(id)
  }

  @Test
  fun `startCollection returns an id`() {
    val collector = fixture.getSut(context)
    val id = collector.startCollection(mock())
    assertNotNull(id)
  }

  @Test
  fun `handler thread is started lazily on first startCollection`() {
    val collector = fixture.getSut(context, prepare = false)
    assertFalse(collector.getProperty<Boolean>("handlerThreadStarted"))

    collector.startCollection(mock())
    assertTrue(collector.getProperty<Boolean>("handlerThreadStarted"))
    fixture.awaitHandler(collector)
  }

  @Test
  fun `prepare starts the handler thread before startCollection`() {
    val collector = fixture.getSut(context, prepare = false)

    collector.prepare()
    assertTrue(collector.getProperty<Boolean>("handlerThreadStarted"))
    fixture.awaitHandler(collector)
  }

  @Test
  fun `listener is attached once the handler is ready if collection started before it`() {
    val collector = fixture.getSut(context, prepare = false)
    // pretend the HandlerThread is started but its looper isn't prepared yet
    collector.injectForField("handlerThreadStarted", true)

    collector.startCollection(mock())
    collector.onActivityStarted(fixture.activity)
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    assertEquals(0, fixture.addOnFrameMetricsAvailableListenerCounter)

    collector.onHandlerReady(Handler(Looper.getMainLooper()))
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    assertEquals(1, fixture.addOnFrameMetricsAvailableListenerCounter)
  }

  @Test
  fun `collector calls addOnFrameMetricsAvailableListener when an activity starts`() {
    val collector = fixture.getSut(context)

    collector.startCollection(mock())
    assertEquals(0, fixture.addOnFrameMetricsAvailableListenerCounter)
    collector.onActivityStarted(fixture.activity)
    // Execute pending main looper tasks since addOnFrameMetricsAvailableListener is posted to main
    // thread
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    assertEquals(1, fixture.addOnFrameMetricsAvailableListenerCounter)
  }

  @Test
  fun `collector calls removeOnFrameMetricsAvailableListener when an activity stops`() {
    val collector = fixture.getSut(context)

    collector.startCollection(mock())
    collector.onActivityStarted(fixture.activity)
    // Execute pending add operations
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    assertEquals(0, fixture.removeOnFrameMetricsAvailableListenerCounter)
    collector.onActivityStopped(fixture.activity)
    // Execute pending remove operations
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    assertEquals(1, fixture.removeOnFrameMetricsAvailableListenerCounter)
  }

  @Test
  fun `collector ignores activities if not started`() {
    val collector = fixture.getSut(context)

    assertEquals(0, fixture.removeOnFrameMetricsAvailableListenerCounter)
    assertEquals(0, fixture.addOnFrameMetricsAvailableListenerCounter)
    collector.onActivityStarted(fixture.activity)
    collector.onActivityStopped(fixture.activity)
    assertEquals(0, fixture.removeOnFrameMetricsAvailableListenerCounter)
    assertEquals(0, fixture.addOnFrameMetricsAvailableListenerCounter)
  }

  @Test
  fun `startCollection calls addOnFrameMetricsAvailableListener if an activity is already started`() {
    val collector = fixture.getSut(context)

    collector.onActivityStarted(fixture.activity)
    assertEquals(0, fixture.addOnFrameMetricsAvailableListenerCounter)
    collector.startCollection(mock())
    // Execute pending main looper tasks
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    assertEquals(1, fixture.addOnFrameMetricsAvailableListenerCounter)
  }

  @Test
  fun `stopCollection calls removeOnFrameMetricsAvailableListener even if an activity is still started`() {
    val collector = fixture.getSut(context)
    val id = collector.startCollection(mock())
    collector.onActivityStarted(fixture.activity)
    // Execute pending add operations
    Shadows.shadowOf(Looper.getMainLooper()).idle()

    assertEquals(0, fixture.removeOnFrameMetricsAvailableListenerCounter)
    collector.stopCollection(id)
    // Execute pending remove operations
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    assertEquals(1, fixture.removeOnFrameMetricsAvailableListenerCounter)
  }

  @Test
  fun `OnFrameMetricsAvailableListener is called once per activity`() {
    val collector = fixture.getSut(context)
    collector.startCollection(mock())

    assertEquals(0, fixture.addOnFrameMetricsAvailableListenerCounter)
    assertEquals(0, fixture.removeOnFrameMetricsAvailableListenerCounter)

    collector.onActivityStarted(fixture.activity)
    collector.onActivityStarted(fixture.activity)
    // Execute pending add operations
    Shadows.shadowOf(Looper.getMainLooper()).idle()

    collector.onActivityStopped(fixture.activity)
    collector.onActivityStopped(fixture.activity)
    // Execute pending remove operations
    Shadows.shadowOf(Looper.getMainLooper()).idle()

    assertEquals(1, fixture.addOnFrameMetricsAvailableListenerCounter)
    assertEquals(1, fixture.removeOnFrameMetricsAvailableListenerCounter)
  }

  @Test
  fun `stopCollection works only after startCollection`() {
    val collector = fixture.getSut(context)
    collector.startCollection(mock())
    collector.onActivityStarted(fixture.activity)
    collector.stopCollection("testId")
    assertEquals(0, fixture.removeOnFrameMetricsAvailableListenerCounter)
  }

  @Test
  fun `collector tracks multiple activities`() {
    val collector = fixture.getSut(context)
    collector.startCollection(mock())
    collector.onActivityStarted(fixture.activity)
    collector.onActivityStarted(fixture.activity2)
    // Execute pending add operations
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    assertEquals(2, fixture.addOnFrameMetricsAvailableListenerCounter)
    collector.onActivityStopped(fixture.activity)
    collector.onActivityStopped(fixture.activity2)
    // Execute pending remove operations
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    assertEquals(2, fixture.removeOnFrameMetricsAvailableListenerCounter)
  }

  @Test
  fun `collector tracks multiple collections`() {
    val collector = fixture.getSut(context)
    val id1 = collector.startCollection(mock())
    val id2 = collector.startCollection(mock())
    collector.onActivityStarted(fixture.activity)
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    assertEquals(1, fixture.addOnFrameMetricsAvailableListenerCounter)
    collector.stopCollection(id1)
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    assertEquals(0, fixture.removeOnFrameMetricsAvailableListenerCounter)
    collector.stopCollection(id2)
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    assertEquals(1, fixture.removeOnFrameMetricsAvailableListenerCounter)
  }

  @Test
  fun `collector removes current window only when last activity stops`() {
    val collector = fixture.getSut(context)
    val id1 = collector.startCollection(mock())
    collector.onActivityStarted(fixture.activity)
    collector.onActivityStarted(fixture.activity2)

    // Stopping collecting data doesn't clear current tracked window reference
    collector.stopCollection(id1)
    assertNotNull(collector.getProperty<WeakReference<Window>?>("currentWindow"))

    // Stopping first activity doesn't clear current tracked window reference
    collector.onActivityStopped(fixture.activity)
    assertNotNull(collector.getProperty<WeakReference<Window>?>("currentWindow"))

    // Stopping last activity clears current tracked window reference
    collector.onActivityStopped(fixture.activity2)
    assertNull(collector.getProperty<WeakReference<Window>?>("currentWindow"))
  }

  @Test
  fun `collector accesses choreographer instance and field asynchronously on main thread`() {
    val collector = fixture.getSut(context)

    val field: Any? = collector.getProperty("choreographerLastFrameTimeField")
    var choreographer: Choreographer? = collector.getProperty("choreographer")

    assertNull(choreographer)
    assertNull(field)

    // Execute all posted tasks
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    choreographer = collector.getProperty("choreographer")
    assertNotNull(choreographer)
    assertNotNull(collector.getProperty<Any?>("choreographerLastFrameTimeField"))
  }

  // Frame callbacks on API 26+ read their per-frame start timestamp directly from FrameMetrics,
  // which can make the Choreographer fallback look like it should be specific to APIs < 26.
  // But SpanFrameMetricsCollector separately calls getLastKnownFrameStartTimeNanos() on every
  // API level for pending-frame interpolation, so API 26+ still needs the Choreographer
  // fallback to be initialized.
  @Test
  fun `collector keeps choreographer fallback available on version O+`() {
    val buildInfo =
      mock<BuildInfoProvider> { whenever(it.sdkInfoVersion).thenReturn(Build.VERSION_CODES.O) }
    val collector = fixture.getSut(context, buildInfo)

    Shadows.shadowOf(Looper.getMainLooper()).idle()

    val choreographer = collector.getProperty<Choreographer>("choreographer")
    assertNotNull(collector.getProperty<Any?>("choreographerLastFrameTimeField"))

    choreographer.injectForField("mLastFrameTimeNanos", 100)

    assertEquals(100, collector.getLastKnownFrameStartTimeNanos())
  }

  @Test
  fun `collector reads frame start from choreographer field under version O`() {
    val collector = fixture.getSut(context)
    // Execute all posted tasks
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    val listener =
      collector.getProperty<Window.OnFrameMetricsAvailableListener>("frameMetricsAvailableListener")
    val choreographer = collector.getProperty<Choreographer>("choreographer")
    choreographer.injectForField("mLastFrameTimeNanos", 100)
    val frameMetrics = createMockFrameMetrics()

    var timesCalled = 0
    collector.startCollection {
      frameStartNanos,
      frameEndNanos,
      durationNanos,
      delayNanos,
      isSlow,
      isFrozen,
      refreshRate ->
      // The frame end is 100 (Choreographer.mLastFrameTimeNanos) plus frame duration
      assertEquals(100 + durationNanos, frameEndNanos)
      timesCalled++
    }
    listener.onFrameMetricsAvailable(createMockWindow(), frameMetrics, 0)
    // Assert the callback was called
    assertEquals(1, timesCalled)
  }

  @Test
  fun `collector reads frame start from frameMetrics object on version O+`() {
    val buildInfo =
      mock<BuildInfoProvider> { whenever(it.sdkInfoVersion).thenReturn(Build.VERSION_CODES.O) }
    val collector = fixture.getSut(context, buildInfo)
    val listener =
      collector.getProperty<Window.OnFrameMetricsAvailableListener>("frameMetricsAvailableListener")
    val frameMetrics = createMockFrameMetrics()
    // We don't inject the choreographer field

    var timesCalled = 0
    collector.startCollection {
      frameStartNanos,
      frameEndNanos,
      durationNanos,
      delayNanos,
      isSlow,
      isFrozen,
      refreshRate ->
      assertEquals(50 + durationNanos, frameEndNanos)
      timesCalled++
    }
    listener.onFrameMetricsAvailable(createMockWindow(), frameMetrics, 0)
    // Assert the callback was called
    assertEquals(1, timesCalled)
  }

  @Test
  fun `collector reads only cpu main thread frame duration`() {
    val buildInfo =
      mock<BuildInfoProvider> { whenever(it.sdkInfoVersion).thenReturn(Build.VERSION_CODES.O) }
    val collector = fixture.getSut(context, buildInfo)
    val listener =
      collector.getProperty<Window.OnFrameMetricsAvailableListener>("frameMetricsAvailableListener")
    // FrameMetrics with cpu time of 21 nanoseconds and TOTAL_DURATION of 60 nanoseconds
    val frameMetrics = createMockFrameMetrics()

    var timesCalled = 0
    collector.startCollection {
      frameStartNanos,
      frameEndNanos,
      durationNanos,
      delayNanos,
      isSlow,
      isFrozen,
      refreshRate ->
      assertEquals(21, durationNanos)
      timesCalled++
    }
    listener.onFrameMetricsAvailable(createMockWindow(), frameMetrics, 0)
    // Assert the callback was called
    assertEquals(1, timesCalled)
  }

  @Test
  fun `collector adjusts frames start with previous end`() {
    val buildInfo =
      mock<BuildInfoProvider> { whenever(it.sdkInfoVersion).thenReturn(Build.VERSION_CODES.O) }
    val collector = fixture.getSut(context, buildInfo)
    val listener =
      collector.getProperty<Window.OnFrameMetricsAvailableListener>("frameMetricsAvailableListener")
    val frameMetrics = createMockFrameMetrics()
    whenever(frameMetrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)).thenReturn(50)
    var previousEnd = 0L
    var timesCalled = 0
    collector.startCollection {
      frameStartNanos,
      frameEndNanos,
      durationNanos,
      delayNanos,
      isSlow,
      isFrozen,
      refreshRate ->
      // The second time the listener is called, the frame start is shifted to be equal to the
      // previous frame end
      if (timesCalled > 0) {
        assertEquals(previousEnd + durationNanos, frameEndNanos)
      }
      previousEnd = frameEndNanos
      timesCalled++
    }
    listener.onFrameMetricsAvailable(createMockWindow(), frameMetrics, 0)
    listener.onFrameMetricsAvailable(createMockWindow(), frameMetrics, 0)
    // Assert the callback was called two times
    assertEquals(2, timesCalled)
  }

  @Test
  fun `collector properly reports slow and frozen flags`() {
    val buildInfo =
      mock<BuildInfoProvider> { whenever(it.sdkInfoVersion).thenReturn(Build.VERSION_CODES.O) }
    val collector = fixture.getSut(context, buildInfo)
    val listener =
      collector.getProperty<Window.OnFrameMetricsAvailableListener>("frameMetricsAvailableListener")

    var timesCalled = 0
    var lastIsSlow = false
    var lastIsFrozen = false

    // when a frame takes less than 16ms, it's not considered slow or frozen
    collector.startCollection { _, _, _, _, isSlow, isFrozen, _ ->
      lastIsSlow = isSlow
      lastIsFrozen = isFrozen
      timesCalled++
    }
    listener.onFrameMetricsAvailable(createMockWindow(), createMockFrameMetrics(), 0)
    assertFalse(lastIsSlow)
    assertFalse(lastIsFrozen)

    // when a frame takes more than 16ms, it's considered slow but not frozen
    listener.onFrameMetricsAvailable(
      createMockWindow(),
      createMockFrameMetrics(extraCpuDurationNanos = TimeUnit.MILLISECONDS.toNanos(100)),
      0,
    )
    assertTrue(lastIsSlow)
    assertFalse(lastIsFrozen)

    // when a frame takes more than 700ms, it's considered slow and frozen
    listener.onFrameMetricsAvailable(
      createMockWindow(),
      createMockFrameMetrics(extraCpuDurationNanos = TimeUnit.MILLISECONDS.toNanos(1000)),
      0,
    )
    assertTrue(lastIsSlow)
    assertTrue(lastIsFrozen)

    // Assert the callbacks were called
    assertEquals(3, timesCalled)
  }

  @Test
  fun `collector properly reports frame delay`() {
    val buildInfo =
      mock<BuildInfoProvider> { whenever(it.sdkInfoVersion).thenReturn(Build.VERSION_CODES.O) }
    val collector = fixture.getSut(context, buildInfo)
    val listener =
      collector.getProperty<Window.OnFrameMetricsAvailableListener>("frameMetricsAvailableListener")

    var lastDelay = 0L

    // when a frame takes less than 16ms, it's not considered slow or frozen
    collector.startCollection { _, _, _, delayNanos, _, _, _ -> lastDelay = delayNanos }
    // at 60hz, when the total duration is 10ms, the delay is 0
    listener.onFrameMetricsAvailable(
      createMockWindow(),
      createMockFrameMetrics(
        unknownDelayNanos = 0,
        animationNanos = 0,
        inputHandlingNanos = 0,
        layoutMeasureNanos = 0,
        drawNanos = 0,
        syncNanos = 0,
        extraCpuDurationNanos = TimeUnit.MILLISECONDS.toNanos(16),
      ),
      0,
    )
    assertEquals(0, lastDelay)

    // at 60hz, when the total duration is 20ms, the delay is considered ~4ms
    listener.onFrameMetricsAvailable(
      createMockWindow(),
      createMockFrameMetrics(
        unknownDelayNanos = 0,
        animationNanos = 0,
        inputHandlingNanos = 0,
        layoutMeasureNanos = 0,
        drawNanos = 0,
        syncNanos = 0,
        extraCpuDurationNanos = TimeUnit.MILLISECONDS.toNanos(20),
      ),
      0,
    )
    assertEquals(
      // 20ms - 1/60 (~16.6ms) = 4ms
      TimeUnit.MILLISECONDS.toNanos(20) - (TimeUnit.SECONDS.toNanos(1) / 60.0f).toLong(),
      lastDelay,
    )

    // at 120hz, when the total duration is 20ms, the delay is considered ~8ms
    listener.onFrameMetricsAvailable(
      createMockWindow(120.0f),
      createMockFrameMetrics(
        unknownDelayNanos = 0,
        animationNanos = 0,
        inputHandlingNanos = 0,
        layoutMeasureNanos = 0,
        drawNanos = 0,
        syncNanos = 0,
        extraCpuDurationNanos = TimeUnit.MILLISECONDS.toNanos(20),
      ),
      0,
    )
    assertEquals(
      // 20ms - 1/120 (~8.33ms) = 8ms
      TimeUnit.MILLISECONDS.toNanos(20) - (TimeUnit.SECONDS.toNanos(1) / 120.0f).toLong(),
      lastDelay,
    )
  }

  @Test
  fun `collector calls addOnFrameMetricsAvailableListener on main thread`() {
    val collector = fixture.getSut(context)

    collector.startCollection(mock())
    collector.onActivityStarted(fixture.activity)

    assertEquals(0, fixture.addOnFrameMetricsAvailableListenerCounter)
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    assertEquals(1, fixture.addOnFrameMetricsAvailableListenerCounter)
  }

  @Test
  fun `collector calls removeOnFrameMetricsAvailableListener on main thread`() {
    val collector = fixture.getSut(context)
    collector.startCollection(mock())
    collector.onActivityStarted(fixture.activity)
    Shadows.shadowOf(Looper.getMainLooper()).idle()

    collector.onActivityStopped(fixture.activity)
    assertEquals(0, fixture.removeOnFrameMetricsAvailableListenerCounter)
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    assertEquals(1, fixture.removeOnFrameMetricsAvailableListenerCounter)
  }

  @Test
  fun `collector prevents race condition when stop is called immediately after start`() {
    val collector = fixture.getSut(context)

    collector.startCollection(mock())
    collector.onActivityStarted(fixture.activity)
    collector.onActivityStopped(fixture.activity)

    // Now execute all pending operations
    Shadows.shadowOf(Looper.getMainLooper()).idle()

    // as the listeners are posted to the main thread, we expect an add followed by a remove
    assertEquals(1, fixture.addOnFrameMetricsAvailableListenerCounter)
    assertEquals(1, fixture.removeOnFrameMetricsAvailableListenerCounter)
    assertEquals(0, collector.getProperty<Set<Window>>("trackedWindows").size)
  }

  @Test
  fun `getFramesDelay returns -1 when not available`() {
    val buildInfo =
      mock<BuildInfoProvider> { whenever(it.sdkInfoVersion).thenReturn(Build.VERSION_CODES.M) }
    val collector = fixture.getSut(context, buildInfo)

    val result = collector.getFramesDelay(0, TimeUnit.SECONDS.toNanos(1))
    assertEquals(-1.0, result.delaySeconds)
    assertEquals(0, result.framesContributingToDelayCount)
  }

  @Test
  fun `getFramesDelay returns -1 for invalid time range`() {
    val collector = fixture.getSut(context)

    val result = collector.getFramesDelay(2000, 1000)
    assertEquals(-1.0, result.delaySeconds)
    assertEquals(0, result.framesContributingToDelayCount)
  }

  @Test
  fun `getFramesDelay returns zero delay when no slow frames recorded`() {
    val buildInfo =
      mock<BuildInfoProvider> { whenever(it.sdkInfoVersion).thenReturn(Build.VERSION_CODES.O) }
    val collector = fixture.getSut(context, buildInfo)
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    val listener =
      collector.getProperty<Window.OnFrameMetricsAvailableListener>("frameMetricsAvailableListener")

    collector.startCollection(mock())

    // emit a fast frame (21ns cpu time — well under 16ms budget)
    listener.onFrameMetricsAvailable(createMockWindow(), createMockFrameMetrics(), 0)

    val result = collector.getFramesDelay(0, TimeUnit.SECONDS.toNanos(1))
    assertEquals(0.0, result.delaySeconds)
    assertEquals(0, result.framesContributingToDelayCount)
  }

  @Test
  fun `getFramesDelay calculates delay from slow frames`() {
    val buildInfo =
      mock<BuildInfoProvider> { whenever(it.sdkInfoVersion).thenReturn(Build.VERSION_CODES.O) }
    val collector = fixture.getSut(context, buildInfo)
    val listener =
      collector.getProperty<Window.OnFrameMetricsAvailableListener>("frameMetricsAvailableListener")

    collector.startCollection(mock())

    // emit a slow frame (~100ms extra = ~116ms total, well over 16ms budget)
    listener.onFrameMetricsAvailable(
      createMockWindow(),
      createMockFrameMetrics(
        extraCpuDurationNanos = TimeUnit.MILLISECONDS.toNanos(100),
        intendedVsyncTimestampNanos = TimeUnit.SECONDS.toNanos(1),
      ),
      0,
    )

    // emit a frozen frame (~1000ms extra = ~1016ms total, well over 700ms)
    listener.onFrameMetricsAvailable(
      createMockWindow(),
      createMockFrameMetrics(
        extraCpuDurationNanos = TimeUnit.MILLISECONDS.toNanos(1000),
        intendedVsyncTimestampNanos = TimeUnit.SECONDS.toNanos(2),
      ),
      0,
    )

    val result = collector.getFramesDelay(0, TimeUnit.SECONDS.toNanos(5))
    assertTrue(result.delaySeconds > 0)
    assertEquals(2, result.framesContributingToDelayCount)
  }

  @Test
  fun `getFramesDelay handles partial frame overlap`() {
    val buildInfo =
      mock<BuildInfoProvider> { whenever(it.sdkInfoVersion).thenReturn(Build.VERSION_CODES.O) }
    val collector = fixture.getSut(context, buildInfo)
    val listener =
      collector.getProperty<Window.OnFrameMetricsAvailableListener>("frameMetricsAvailableListener")

    collector.startCollection(mock())

    // emit a frozen frame (~1s)
    listener.onFrameMetricsAvailable(
      createMockWindow(),
      createMockFrameMetrics(extraCpuDurationNanos = TimeUnit.SECONDS.toNanos(1)),
      0,
    )

    // The frame's delay interval is roughly [~16ms, ~1000ms].
    // Query from 500ms so the range clips the delay interval in half.
    val queryStart = TimeUnit.MILLISECONDS.toNanos(500)
    val queryEnd = TimeUnit.SECONDS.toNanos(5)

    val fullResult = collector.getFramesDelay(0, queryEnd)
    val partialResult = collector.getFramesDelay(queryStart, queryEnd)

    // partial overlap should yield less delay than the full range
    assertTrue(partialResult.delaySeconds > 0)
    assertTrue(partialResult.delaySeconds < fullResult.delaySeconds)
    assertEquals(1, partialResult.framesContributingToDelayCount)
  }

  @Test
  fun `old frames are automatically pruned`() {
    val buildInfo =
      mock<BuildInfoProvider> { whenever(it.sdkInfoVersion).thenReturn(Build.VERSION_CODES.O) }
    val collector = fixture.getSut(context, buildInfo)
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    val listener =
      collector.getProperty<Window.OnFrameMetricsAvailableListener>("frameMetricsAvailableListener")

    collector.startCollection(mock())

    val t0 = TimeUnit.MINUTES.toNanos(10) // start at a realistic base time

    // emit a slow frame at t0
    val frameMetrics1 =
      createMockFrameMetrics(extraCpuDurationNanos = TimeUnit.MILLISECONDS.toNanos(100))
    whenever(frameMetrics1.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)).thenReturn(t0)
    listener.onFrameMetricsAvailable(createMockWindow(), frameMetrics1, 0)

    // verify frame exists
    val resultBefore = collector.getFramesDelay(t0, t0 + TimeUnit.SECONDS.toNanos(1))
    assertEquals(1, resultBefore.framesContributingToDelayCount)

    // emit another slow frame >5 minutes later to trigger auto-pruning
    val t1 = t0 + TimeUnit.MINUTES.toNanos(6)
    val frameMetrics2 =
      createMockFrameMetrics(extraCpuDurationNanos = TimeUnit.MILLISECONDS.toNanos(100))
    whenever(frameMetrics2.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)).thenReturn(t1)
    listener.onFrameMetricsAvailable(createMockWindow(), frameMetrics2, 0)

    // the first frame should have been pruned (>5min old)
    val resultAfter = collector.getFramesDelay(t0, t0 + TimeUnit.SECONDS.toNanos(1))
    assertEquals(0, resultAfter.framesContributingToDelayCount)
  }

  @Test
  fun `getFramesDelay handles buffer growth, wrap-around, and 3600-frame cap`() {
    val buildInfo =
      mock<BuildInfoProvider> { whenever(it.sdkInfoVersion).thenReturn(Build.VERSION_CODES.O) }
    val collector = fixture.getSut(context, buildInfo)
    val listener =
      collector.getProperty<Window.OnFrameMetricsAvailableListener>("frameMetricsAvailableListener")

    collector.startCollection(mock())

    val window = createMockWindow()
    val frameDuration = TimeUnit.MILLISECONDS.toNanos(25)
    val step = TimeUnit.MILLISECONDS.toNanos(30)
    var t = TimeUnit.MINUTES.toNanos(10)

    fun emitDelayedFrame(vsyncNanos: Long) {
      val fm =
        createMockFrameMetrics(
          extraCpuDurationNanos = frameDuration,
          intendedVsyncTimestampNanos = vsyncNanos,
        )
      listener.onFrameMetricsAvailable(window, fm, 0)
    }

    // 1. Emit 50 frames (< initial capacity 64) at t0
    val batch1Start = t
    repeat(50) {
      emitDelayedFrame(t)
      t += step
    }

    // 2. Jump > 5 minutes so all 50 frames prune (head advances to 50)
    t = batch1Start + TimeUnit.MINUTES.toNanos(6)
    val batch2Start = t
    // Emit 80 frames: wraps around capacity 64 (head=50) and triggers grow() while wrapped
    repeat(80) {
      emitDelayedFrame(t)
      t += step
    }
    val batch2End = t + frameDuration

    // Old batch1 frames must be pruned; all 80 wrapped batch2 frames must be queryable
    assertEquals(
      0,
      collector.getFramesDelay(batch1Start, batch1Start + 50 * step).framesContributingToDelayCount,
    )
    val batch2Result = collector.getFramesDelay(batch2Start, batch2End)
    assertEquals(80, batch2Result.framesContributingToDelayCount)
    assertTrue(batch2Result.delaySeconds > 0)

    // Boundary queries: strictly before, strictly after, and exact endNanos boundary
    assertEquals(0, collector.getFramesDelay(0, batch2Start).framesContributingToDelayCount)
    assertEquals(
      0,
      collector.getFramesDelay(batch2End, batch2End + step).framesContributingToDelayCount,
    )

    // 3. Emit 3,600 more frames within 5 minutes (total 3,680 attempted -> capped at 3,600)
    repeat(3600) {
      emitDelayedFrame(t)
      t += step
    }
    val cappedResult = collector.getFramesDelay(batch2Start, t + frameDuration)
    assertEquals(3600, cappedResult.framesContributingToDelayCount)

    // 4. Jump > 5 minutes so capped buffer prunes and accepts new frames again
    val batch3Start = t + TimeUnit.MINUTES.toNanos(6)
    emitDelayedFrame(batch3Start)
    val batch3Result = collector.getFramesDelay(batch3Start, batch3Start + frameDuration * 2)
    assertEquals(1, batch3Result.framesContributingToDelayCount)
  }

  private fun createMockWindow(refreshRate: Float = 60F): Window {
    val mockWindow = mock<Window>()
    val mockDisplay = mock<Display>()
    val mockWindowManager = mock<WindowManager>()
    whenever(mockWindow.windowManager).thenReturn(mockWindowManager)
    whenever(mockWindowManager.defaultDisplay).thenReturn(mockDisplay)
    whenever(mockDisplay.refreshRate).thenReturn(refreshRate)
    return mockWindow
  }

  /**
   * FrameMetrics with default cpu time of 21 nanoseconds and INTENDED_VSYNC_TIMESTAMP of 50
   * nanoseconds
   */
  private fun createMockFrameMetrics(
    unknownDelayNanos: Long = 1,
    inputHandlingNanos: Long = 2,
    animationNanos: Long = 3,
    layoutMeasureNanos: Long = 4,
    drawNanos: Long = 5,
    syncNanos: Long = 6,
    extraCpuDurationNanos: Long = 0,
    totalDurationNanos: Long = 60,
    intendedVsyncTimestampNanos: Long = 50,
  ): FrameMetrics {
    val frameMetrics = mock<FrameMetrics>()
    whenever(frameMetrics.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION))
      .thenReturn(unknownDelayNanos + extraCpuDurationNanos)
    whenever(frameMetrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION))
      .thenReturn(inputHandlingNanos)
    whenever(frameMetrics.getMetric(FrameMetrics.ANIMATION_DURATION)).thenReturn(animationNanos)
    whenever(frameMetrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION))
      .thenReturn(layoutMeasureNanos)
    whenever(frameMetrics.getMetric(FrameMetrics.DRAW_DURATION)).thenReturn(drawNanos)
    whenever(frameMetrics.getMetric(FrameMetrics.SYNC_DURATION)).thenReturn(syncNanos)
    whenever(frameMetrics.getMetric(FrameMetrics.TOTAL_DURATION)).thenReturn(totalDurationNanos)
    whenever(frameMetrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP))
      .thenReturn(intendedVsyncTimestampNanos)
    return frameMetrics
  }
}
