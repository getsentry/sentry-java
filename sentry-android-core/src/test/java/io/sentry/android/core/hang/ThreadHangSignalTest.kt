package io.sentry.android.core.hang

import com.google.common.truth.Truth.assertThat
import io.sentry.IDebugManager
import io.sentry.android.core.hang.HangSignal.Change.Type.CANCELED
import io.sentry.android.core.hang.HangSignal.Change.Type.IDLE
import io.sentry.android.core.hang.HangSignal.Change.Type.SUSPICIOUS
import io.sentry.time.TestMonotonicTicker
import java.util.concurrent.TimeUnit.HOURS
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.NANOSECONDS
import kotlin.test.BeforeTest
import kotlin.test.Test

class ThreadHangSignalTest {

  private class FakePoster : ThreadPoster {
    val calls = mutableListOf<String>()
    var pending: Runnable? = null

    override fun post(runnable: Runnable) {
      calls.add("post")
      pending = runnable
    }

    override fun remove(runnable: Runnable) {
      calls.add("remove")
      if (pending === runnable) {
        pending = null
      }
    }

    fun runProbe() {
      pending?.run()
      pending = null
    }
  }

  private lateinit var ticker: TestMonotonicTicker
  private lateinit var poster: FakePoster
  private var debuggerConnected = false
  private lateinit var signal: ThreadHangSignal

  /** The type and the since time of each change that a check returned. */
  private val changes = mutableListOf<Pair<HangSignal.Change.Type, Long>>()

  private val nowMs: Long
    get() = NANOSECONDS.toMillis(ticker.tickNanos())

  @BeforeTest
  fun setUp() {
    ticker = TestMonotonicTicker(HOURS.toNanos(30))
    poster = FakePoster()
    signal = createSignal(HangManager.DEFAULT_SUSPICIOUS_THRESHOLD_MS)
    signal.start(nowMs)
  }

  private fun createSignal(suspiciousThresholdMs: Long) =
    ThreadHangSignal(ticker, IDebugManager { debuggerConnected }, poster, suspiciousThresholdMs)

  private fun advance(ms: Long) {
    ticker.advance(ms, MILLISECONDS)
  }

  private fun advanceAndCheck(ms: Long) {
    advance(ms)
    signal.check(nowMs)?.let { changes.add(it.type to it.sinceMs) }
  }

  @Test
  fun `delay above 300ms returns suspicious since the last probe run`() {
    val start = nowMs
    advanceAndCheck(66)
    poster.runProbe()
    val probeRun = nowMs
    advanceAndCheck(HangManager.DEFAULT_SUSPICIOUS_THRESHOLD_MS + 1)

    assertThat(changes).containsExactly(SUSPICIOUS to probeRun)
    assertThat(probeRun).isEqualTo(start + 66)
  }

  @Test
  fun `a thread blocked from the start is detected also with a negative clock`() {
    signal.stop()
    ticker = TestMonotonicTicker(-HOURS.toNanos(30))
    signal = createSignal(HangManager.DEFAULT_SUSPICIOUS_THRESHOLD_MS)
    val start = nowMs
    signal.start(start)

    advanceAndCheck(HangManager.DEFAULT_SUSPICIOUS_THRESHOLD_MS + 1)

    assertThat(changes).containsExactly(SUSPICIOUS to start)
  }

  @Test
  fun `suspicious threshold comes from the constructor`() {
    signal.stop()
    signal = createSignal(1_000)
    signal.start(nowMs)

    advanceAndCheck(1_000)
    assertThat(changes).isEmpty()

    advanceAndCheck(1)
    assertThat(changes.map { it.first }).containsExactly(SUSPICIOUS)
  }

  @Test
  fun `probe run after suspicious returns idle since the probe run`() {
    advanceAndCheck(400)
    advance(500)
    poster.runProbe()
    val probeRun = nowMs
    advanceAndCheck(66)

    assertThat(changes.map { it.first }).containsExactly(SUSPICIOUS, IDLE).inOrder()
    assertThat(changes.last().second).isEqualTo(probeRun)
  }

  @Test
  fun `suspicious is not returned again until idle`() {
    advanceAndCheck(400)
    advanceAndCheck(66)
    advanceAndCheck(66)

    assertThat(changes).hasSize(1)
  }

  @Test
  fun `delay below 300ms returns nothing`() {
    advanceAndCheck(66)
    poster.runProbe()
    advanceAndCheck(HangManager.DEFAULT_SUSPICIOUS_THRESHOLD_MS)

    assertThat(changes).isEmpty()
  }

  @Test
  fun `start resets probe time after a long stop`() {
    signal.stop()
    advance(10_000)
    signal.start(nowMs)
    advanceAndCheck(66)

    assertThat(changes).isEmpty()
  }

  @Test
  fun `a restart after a stop while suspicious does not return idle`() {
    advanceAndCheck(400)
    signal.stop()
    signal.start(nowMs)

    poster.runProbe()
    advanceAndCheck(66)

    assertThat(changes.map { it.first }).containsExactly(SUSPICIOUS)
  }

  @Test
  fun `stop removes the pending probe`() {
    advanceAndCheck(66)

    signal.stop()

    assertThat(poster.pending).isNull()
  }

  @Test
  fun `close removes the pending probe`() {
    advanceAndCheck(66)

    signal.close()

    assertThat(poster.pending).isNull()
  }

  @Test
  fun `debugger connected while suspicious cancels`() {
    advanceAndCheck(400)
    debuggerConnected = true
    advanceAndCheck(66)

    assertThat(changes.map { it.first }).containsExactly(SUSPICIOUS, CANCELED).inOrder()
  }

  @Test
  fun `debugger connected returns nothing`() {
    debuggerConnected = true
    advanceAndCheck(5_000)
    advanceAndCheck(5_000)

    assertThat(changes).isEmpty()
  }

  @Test
  fun `time at a breakpoint does not count after the debugger detaches`() {
    debuggerConnected = true
    advanceAndCheck(5_000)
    debuggerConnected = false
    advanceAndCheck(66)

    assertThat(changes).isEmpty()
  }

  @Test
  fun `each check removes the pending probe before posting`() {
    advanceAndCheck(66)
    advanceAndCheck(66)

    assertThat(poster.calls).containsExactly("remove", "post", "remove", "post").inOrder()
  }
}
