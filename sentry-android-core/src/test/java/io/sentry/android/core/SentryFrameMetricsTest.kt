package io.sentry.android.core

import kotlin.test.Test
import kotlin.test.assertEquals

class SentryFrameMetricsTest {
  @Test
  fun addSlowFrame() {
    val frameMetrics = SentryFrameMetrics()
    frameMetrics.addFrame(116, 100, true, false)
    assertEquals(1, frameMetrics.slowFrameCount)
    assertEquals(100, frameMetrics.slowFrameDelayNanos)

    frameMetrics.addFrame(116, 100, true, false)
    assertEquals(2, frameMetrics.slowFrameCount)
    assertEquals(200, frameMetrics.slowFrameDelayNanos)
  }

  @Test
  fun addFrozenFrame() {
    val frameMetrics = SentryFrameMetrics()
    frameMetrics.addFrame(1016, 1000, true, true)
    assertEquals(1, frameMetrics.frozenFrameCount)
    assertEquals(1000, frameMetrics.frozenFrameDelayNanos)

    frameMetrics.addFrame(1016, 1000, true, true)
    assertEquals(2, frameMetrics.frozenFrameCount)
    assertEquals(2000, frameMetrics.frozenFrameDelayNanos)
  }

  @Test
  fun totalFrameCount() {
    val frameMetrics = SentryFrameMetrics()
    // Normal frames are ignored
    frameMetrics.addFrame(10, 0, false, false)
    // Slow and frozen frames are considered
    frameMetrics.addFrame(116, 100, true, false)
    frameMetrics.addFrame(1016, 1000, true, true)
    assertEquals(2, frameMetrics.slowFrozenFrameCount)
  }
}
