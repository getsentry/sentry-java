package io.sentry.android.core

import io.sentry.CompositePerformanceCollector
import io.sentry.DateUtils
import io.sentry.PerformanceCollectionData
import io.sentry.android.core.internal.time.AndroidMonotonicTicker
import io.sentry.android.core.internal.util.SentryFrameMetricsCollector
import io.sentry.profilemeasurements.ProfileMeasurement
import io.sentry.time.SystemEpochClock
import io.sentry.time.TestMonotonicTicker
import io.sentry.time.Timestamp
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeUnit.HOURS
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class ChunkMeasurementCollectorTest {

  /**
   * Drives [PerfettoContinuousProfiler.ChunkMeasurementCollector] through two full `start ->
   * collect -> stop` cycles to assert that the metrics collected are correct.
   */
  @Test
  fun `each start-stop cycle returns its own independent measurements`() {
    val frameMetricsCollector: SentryFrameMetricsCollector = mock()
    val performanceCollector: CompositePerformanceCollector = mock()
    val collector = systemClockCollector(frameMetricsCollector)
    val listenerCaptor = argumentCaptor<SentryFrameMetricsCollector.FrameMetricsCollectorListener>()

    // Return distinct performance data for each stop() call.
    whenever(performanceCollector.stop(any<String>()))
      .thenReturn(
        // Cycle 1: 2 samples, both with cpu + heap, only first with native.
        listOf(
          perfData(nanos = 100L, cpu = 10.0, heap = 1_000L, native = 500L),
          perfData(nanos = 200L, cpu = 20.0, heap = 2_000L, native = null),
        ),
        // Cycle 2: 3 samples, all with heap, only some with cpu/native.
        listOf(
          perfData(nanos = 1_000L, cpu = 30.0, heap = 3_000L, native = null),
          perfData(nanos = 1_100L, cpu = null, heap = 4_000L, native = 800L),
          perfData(nanos = 1_200L, cpu = 50.0, heap = 5_000L, native = 900L),
        ),
      )

    // --- Cycle 1 ---
    collector.start(performanceCollector, "chunk-1")
    verify(frameMetricsCollector).startCollection(listenerCaptor.capture())
    // frameEndNanos comes from System.nanoTime(), so it must be based on the current reading for
    // the resulting chunk-relative timestamp to be non-negative.
    var frameEnd = futureFrameEndNanos()
    // onFrameMetricCollected(frameStart, frameEnd, duration, delay, isSlow, isFrozen, refreshRate)
    listenerCaptor.lastValue.apply {
      onFrameMetricCollected(0L, frameEnd, 100L, 0L, true, false, 60.0f) // slow
      onFrameMetricCollected(0L, frameEnd, 800L, 0L, false, true, 60.0f) // frozen
      onFrameMetricCollected(0L, frameEnd, 50L, 0L, false, false, 90.0f) // refresh change
    }
    val chunk1 = collector.stop()

    // --- Cycle 2 ---
    collector.start(performanceCollector, "chunk-2")
    verify(frameMetricsCollector, times(2)).startCollection(listenerCaptor.capture())
    frameEnd = futureFrameEndNanos()
    listenerCaptor.lastValue.apply {
      onFrameMetricCollected(0L, frameEnd, 150L, 0L, true, false, 60.0f) // slow
      onFrameMetricCollected(0L, frameEnd, 200L, 0L, true, false, 60.0f) // slow
      onFrameMetricCollected(0L, frameEnd, 900L, 0L, false, true, 60.0f) // frozen
    }
    val chunk2 = collector.stop()

    // Cycle 1: 1 slow, 1 frozen; refresh rate goes 0 -> 60 -> 90 (2 changes recorded);
    // 2 cpu samples, 2 heap samples, 1 native sample.
    assertChunkCounts(chunk1, slow = 1, frozen = 1, refreshRate = 2, cpu = 2, heap = 2, native = 1)
    // Cycle 2: 2 slow, 1 frozen; refresh rate goes 0 -> 60 (1 change recorded);
    // 2 cpu samples (one was null), 3 heap samples, 2 native samples.
    assertChunkCounts(chunk2, slow = 2, frozen = 1, refreshRate = 1, cpu = 2, heap = 3, native = 2)
  }

  @Test
  fun `frames ending before the chunk started are dropped`() {
    val frameMetricsCollector: SentryFrameMetricsCollector = mock()
    val collector = systemClockCollector(frameMetricsCollector)
    val listenerCaptor = argumentCaptor<SentryFrameMetricsCollector.FrameMetricsCollectorListener>()

    collector.start(null, "chunk-1")
    verify(frameMetricsCollector).startCollection(listenerCaptor.capture())

    val staleFrameEnd = System.nanoTime() - TimeUnit.HOURS.toNanos(1)
    listenerCaptor.lastValue.apply {
      onFrameMetricCollected(0L, staleFrameEnd, 100L, 0L, true, false, 60.0f)
      onFrameMetricCollected(0L, staleFrameEnd, 800L, 0L, false, true, 60.0f)
      onFrameMetricCollected(0L, futureFrameEndNanos(), 150L, 0L, true, false, 60.0f)
    }

    val measurements = collector.stop()

    assertChunkCounts(
      measurements,
      slow = 1,
      frozen = 0,
      refreshRate = 1,
      cpu = 0,
      heap = 0,
      native = 0,
    )
  }

  @Test
  fun `performance samples keep their place when the clock changes during the chunk`() {
    val ticker = TestMonotonicTicker(SECONDS.toNanos(5_000))
    var wallNanos = SECONDS.toNanos(1_700_000_000)
    val performanceCollector: CompositePerformanceCollector = mock()
    val collector =
      PerfettoContinuousProfiler.ChunkMeasurementCollector(
        mock(),
        { Timestamp.ofEpochNanos(wallNanos) },
        ticker,
      )
    collector.start(performanceCollector, "chunk")
    val chunkStartTick = ticker.tickNanos()
    wallNanos -= HOURS.toNanos(1)
    whenever(performanceCollector.stop(any<String>()))
      .thenReturn(
        listOf(
          PerformanceCollectionData(chunkStartTick + SECONDS.toNanos(1)).apply {
            usedHeapMemory = 1
          },
          PerformanceCollectionData(chunkStartTick + SECONDS.toNanos(3)).apply {
            usedHeapMemory = 2
          },
        ),
      )

    val values = collector.stop()[ProfileMeasurement.ID_MEMORY_FOOTPRINT]!!.values

    assertEquals(listOf("1000000000", "3000000000"), values.map { it.relativeStartNs })
    assertEquals(
      listOf(
        DateUtils.nanosToSeconds(SECONDS.toNanos(1_700_000_001)),
        DateUtils.nanosToSeconds(SECONDS.toNanos(1_700_000_003)),
      ),
      values.map { it.timestamp },
    )
  }

  @Test
  fun `frames keep their place when the clock changes during the chunk`() {
    val ticker = TestMonotonicTicker(SECONDS.toNanos(5_000))
    var wallNanos = SECONDS.toNanos(1_700_000_000)
    val frameMetricsCollector: SentryFrameMetricsCollector = mock()
    val collector =
      PerfettoContinuousProfiler.ChunkMeasurementCollector(
        frameMetricsCollector,
        { Timestamp.ofEpochNanos(wallNanos) },
        ticker,
      )
    val listenerCaptor = argumentCaptor<SentryFrameMetricsCollector.FrameMetricsCollectorListener>()
    collector.start(null, "chunk")
    verify(frameMetricsCollector).startCollection(listenerCaptor.capture())
    wallNanos -= HOURS.toNanos(1)
    ticker.advance(3, SECONDS)

    // A frame that just ended, 3s into the chunk.
    listenerCaptor.firstValue.onFrameMetricCollected(
      0L,
      System.nanoTime(),
      100L,
      0L,
      true,
      false,
      60.0f,
    )

    val frame = collector.stop()[ProfileMeasurement.ID_SLOW_FRAME_RENDERS]!!.values.single()
    assertEquals(DateUtils.nanosToSeconds(SECONDS.toNanos(1_700_000_003)), frame.timestamp, 0.001)
  }

  private fun systemClockCollector(frameMetricsCollector: SentryFrameMetricsCollector) =
    PerfettoContinuousProfiler.ChunkMeasurementCollector(
      frameMetricsCollector,
      SystemEpochClock.getInstance(),
      AndroidMonotonicTicker.getInstance(),
    )

  /**
   * A frameEndNanos far enough ahead of the collector's own `System.nanoTime()` reading that the
   * chunk-relative timestamp stays positive regardless of test execution timing.
   */
  private fun futureFrameEndNanos() = System.nanoTime() + TimeUnit.MINUTES.toNanos(1)

  /** A null measurement is left unset, as it would be by a collector that did not report it. */
  private fun perfData(nanos: Long, cpu: Double?, heap: Long?, native: Long?) =
    PerformanceCollectionData(nanos).apply {
      cpu?.let { cpuUsagePercentage = it }
      heap?.let { usedHeapMemory = it }
      native?.let { usedNativeMemory = it }
    }

  private fun assertChunkCounts(
    measurements: Map<String, ProfileMeasurement>,
    slow: Int,
    frozen: Int,
    refreshRate: Int,
    cpu: Int,
    heap: Int,
    native: Int,
  ) {
    assertEquals(slow, measurements[ProfileMeasurement.ID_SLOW_FRAME_RENDERS]?.values?.size ?: 0)
    assertEquals(
      frozen,
      measurements[ProfileMeasurement.ID_FROZEN_FRAME_RENDERS]?.values?.size ?: 0,
    )
    assertEquals(
      refreshRate,
      measurements[ProfileMeasurement.ID_SCREEN_FRAME_RATES]?.values?.size ?: 0,
    )
    assertEquals(cpu, measurements[ProfileMeasurement.ID_CPU_USAGE]?.values?.size ?: 0)
    assertEquals(heap, measurements[ProfileMeasurement.ID_MEMORY_FOOTPRINT]?.values?.size ?: 0)
    assertEquals(
      native,
      measurements[ProfileMeasurement.ID_MEMORY_NATIVE_FOOTPRINT]?.values?.size ?: 0,
    )
  }
}
