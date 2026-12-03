package io.sentry.compose

import com.google.common.truth.Truth.assertThat
import io.sentry.ISpan
import io.sentry.SentryLongDate
import io.sentry.time.AnchoredClock
import io.sentry.time.Timestamp
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class ComposeSpanRecorderTest {

  private val clock = AnchoredClock.create({ Timestamp.ofEpochNanos(100) }, { 0 })
  private val start = SentryLongDate(100)
  private val owner = mock<ISpan>()

  @Test
  fun `attachment publishes buffered measurements to the owner in start order`() {
    val recorder = ComposeSpanRecorder(clock)
    val measurements = mutableListOf<Pair<String, ISpan>>()
    recorder.record(SentryLongDate(120)) { measurements.add("inner" to it) }
    recorder.record(SentryLongDate(110)) { measurements.add("outer" to it) }
    assertThat(measurements).isEmpty()

    recorder.attach(owner)
    recorder.record(SentryLongDate(130)) { measurements.add("draw" to it) }

    assertThat(measurements)
      .containsExactly("outer" to owner, "inner" to owner, "draw" to owner)
      .inOrder()
  }

  @Test
  fun `discarding a preview prevents its measurements from reaching a later owner`() {
    val recorder = ComposeSpanRecorder(clock)
    val measurements = mutableListOf<ISpan>()
    recorder.record(start) { measurements.add(it) }

    recorder.discard()
    recorder.attach(owner)
    recorder.record(start) { measurements.add(it) }

    assertThat(recorder.acceptsMeasurements).isFalse()
    assertThat(measurements).isEmpty()
  }

  @Test
  fun `a finished owner stops receiving measurements`() {
    val recorder = ComposeSpanRecorder(clock)
    val measurements = mutableListOf<ISpan>()
    recorder.attach(owner)
    whenever(owner.isFinished).thenReturn(true)

    recorder.record(start) { measurements.add(it) }

    assertThat(recorder.acceptsMeasurements).isFalse()
    assertThat(measurements).isEmpty()
  }
}
