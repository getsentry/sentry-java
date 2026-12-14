package io.sentry.android.core.hang

import com.google.common.truth.Truth.assertThat
import io.sentry.ILogger
import io.sentry.ISentryExecutorService
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import io.sentry.android.core.AppState
import io.sentry.android.core.AppStateProvider
import io.sentry.android.core.anr.AnrStackTrace
import io.sentry.android.core.hang.HangManager.DEFAULT_MAX_RECORDING_TIME_MS
import io.sentry.android.core.hang.HangManager.DEFAULT_POLLING_INTERVAL_MS
import io.sentry.test.DeferredExecutorService
import io.sentry.test.ImmediateExecutorService
import io.sentry.test.NonOverridableNoOpSentryExecutorService
import io.sentry.time.EpochClock
import io.sentry.time.JavaMonotonicTicker
import io.sentry.time.TestMonotonicTicker
import io.sentry.time.Timestamp
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeUnit.HOURS
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.locks.LockSupport
import kotlin.test.BeforeTest
import kotlin.test.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify

class HangManagerTest {

  private lateinit var ticker: TestMonotonicTicker
  private var unixTimeMs = 1_700_000_000_000L
  private lateinit var logger: ILogger
  private lateinit var sdkExecutor: DeferredExecutorService
  private lateinit var options: SentryOptions
  private val epochClock = EpochClock { Timestamp.ofEpochNanos(MILLISECONDS.toNanos(unixTimeMs)) }
  private lateinit var appStateProvider: FakeAppStateProvider
  private val executors = mutableListOf<FakeScheduledExecutorService>()
  private lateinit var manager: HangManager
  private lateinit var signal: FakeSignal
  private lateinit var collector: FakeCollector
  private lateinit var store: FakeStore
  private val records = mutableListOf<HangRecord>()
  private val listener = FakeListener(records)
  private val record = HangRecordingRequest(true, false)
  private val persist = HangRecordingRequest(true, true)

  private val executor: FakeScheduledExecutorService
    get() = executors.last()

  @BeforeTest
  fun setUp() {
    // A tick's origin is arbitrary, so start far from zero.
    ticker = TestMonotonicTicker(HOURS.toNanos(30))
    logger = mock()
    sdkExecutor = DeferredExecutorService()
    options = SentryOptions()
    options.setLogger(logger)
    options.isDebug = true
    appStateProvider = FakeAppStateProvider()
    collector = FakeCollector()
    store = FakeStore()
    createRecorder()
  }

  private fun createRecorder(
    collectors: List<HangCollectorSetup<*>> = listOf(setup(collector, store)),
    maxRecordingTimeMs: Long = DEFAULT_MAX_RECORDING_TIME_MS,
    executorService: ISentryExecutorService = sdkExecutor,
  ) {
    signal = FakeSignal()
    manager =
      HangManager(
        options,
        executorService,
        appStateProvider,
        ticker,
        epochClock,
        DEFAULT_POLLING_INTERVAL_MS,
        maxRecordingTimeMs,
        { FakeScheduledExecutorService().also { executors.add(it) } },
        signal,
        collectors,
      )
  }

  private fun setup(collector: FakeCollector, store: FakeStore?) =
    HangCollectorSetup(collector, writer, store)

  private fun recordedValues(): List<List<String>> {
    sdkExecutor.runAll()
    return records.map { record -> record.stackTraces.map { it.stack.single().methodName } }
  }

  private fun nowMs(): Long = TimeUnit.NANOSECONDS.toMillis(ticker.tickNanos())

  /**
   * Moves the clocks by [ms]. While the signal runs, ticks once per polling interval on the way, as
   * the manager thread does, and leaves the last tick to the test. With [mimicFreeze], moves the
   * clocks without a tick, as a freeze of the whole process does.
   */
  private fun advance(ms: Long, mimicFreeze: Boolean = false) {
    var remainingMs = ms
    while (!mimicFreeze && remainingMs > DEFAULT_POLLING_INTERVAL_MS && isTicking()) {
      ticker.advance(DEFAULT_POLLING_INTERVAL_MS, MILLISECONDS)
      unixTimeMs += DEFAULT_POLLING_INTERVAL_MS
      executor.runTick()
      remainingMs -= DEFAULT_POLLING_INTERVAL_MS
    }
    ticker.advance(remainingMs, MILLISECONDS)
    unixTimeMs += remainingMs
  }

  private fun isTicking(): Boolean =
    executors.isNotEmpty() && executor.activePeriodicTasks.isNotEmpty()

  private fun startInForeground() {
    manager.subscribe(listener)
    executor.runPending()
    appStateProvider.foreground()
    executor.runPending()
  }

  /** Lets the signal return the change at the next check, and runs that tick. */
  private fun report(change: HangSignal.Change) {
    signal.changes.add(change)
    executor.runTick()
  }

  private fun reportSuspicious(agoMs: Long = 0) =
    report(HangSignal.Change.suspicious(nowMs() - agoMs))

  private fun reportIdle(agoMs: Long = 0) = report(HangSignal.Change.idle(nowMs() - agoMs))

  private fun reportCanceled() = report(HangSignal.Change.canceled())

  private fun openHangInTick(durationMs: Long) = reportSuspicious(durationMs)

  private fun assertTaskFailuresLogged(count: Int) {
    verify(logger, times(count))
      .log(eq(SentryLevel.ERROR), eq("HangManager task failed"), any<Throwable>())
    assertThat(executor.taskFailures).isEmpty()
  }

  private fun tickEvery66Ms(count: Int) {
    repeat(count) {
      advance(DEFAULT_POLLING_INTERVAL_MS)
      executor.runTick()
    }
  }

  private fun tickPastMaxRecordingTime() {
    tickEvery66Ms((DEFAULT_MAX_RECORDING_TIME_MS / DEFAULT_POLLING_INTERVAL_MS + 2).toInt())
    sdkExecutor.runAll()
  }

  @Test
  fun `suspicious starts a record, asks the subscriber and samples in the same tick`() {
    startInForeground()

    openHangInTick(300)

    assertThat(listener.started).isEqualTo(1)
    assertThat(collector.calls).containsExactly("sample")
  }

  @Test
  fun `each subscriber is asked once at the start of a hang`() {
    val other = FakeListener()
    manager.subscribe(other)
    startInForeground()

    openHangInTick(300)
    executor.runTick()

    assertThat(listener.started).isEqualTo(1)
    assertThat(other.started).isEqualTo(1)
  }

  @Test
  fun `subscriber added during a hang is not asked and gets no record`() {
    startInForeground()
    openHangInTick(300)
    val late = FakeListener(request = persist)

    manager.subscribe(late)
    executor.runPending()
    tickEvery66Ms(15)
    reportIdle()
    sdkExecutor.runAll()

    assertThat(late.started).isEqualTo(0)
    assertThat(late.records).isEmpty()
    assertThat(store.calls).isEmpty()
  }

  @Test
  fun `ticks with a fixed delay of the tick interval`() {
    startInForeground()

    assertThat(executor.activePeriodicTasks.map { it.delayMs })
      .containsExactly(DEFAULT_POLLING_INTERVAL_MS)
  }

  @Test
  fun `foreground starts the signal with the current time`() {
    startInForeground()

    assertThat(signal.startTimesMs).containsExactly(nowMs())
  }

  @Test
  fun `check gets the time of the tick`() {
    startInForeground()
    advance(DEFAULT_POLLING_INTERVAL_MS)

    executor.runTick()

    assertThat(signal.checksMs).containsExactly(nowMs())
  }

  @Test
  fun `check runs before the collectors sample`() {
    signal.onCheck = { collector.calls.add("check") }
    startInForeground()

    openHangInTick(300)
    executor.runTick()

    assertThat(collector.calls).containsExactly("check", "sample", "check", "sample").inOrder()
  }

  @Test
  fun `check runs only while the app is in the foreground`() {
    manager.subscribe(listener)
    executor.runPending()
    executor.runTick()
    assertThat(signal.checksMs).isEmpty()

    appStateProvider.foreground()
    executor.runPending()
    executor.runTick()
    assertThat(signal.checksMs).hasSize(1)

    appStateProvider.background()
    executor.runPending()
    executor.runTick()
    assertThat(signal.checksMs).hasSize(1)
  }

  @Test
  fun `idle ends the hang and notifies listeners on sdk executor`() {
    startInForeground()
    val suspiciousSinceMs = nowMs() - 300
    val timestampAtOpenMs = unixTimeMs
    openHangInTick(300)
    advance(1_000)
    val idleSinceMs = nowMs() - 20

    reportIdle(20)

    assertThat(records).isEmpty()
    sdkExecutor.runAll()
    val record = records.single()
    assertThat(record.durationMs).isEqualTo(idleSinceMs - suspiciousSinceMs)
    assertThat(record.startTimestampMs).isEqualTo(timestampAtOpenMs - 300)
    // One sample at the start of the hang and one at each tick of the 1_000 ms.
    assertThat(recordedValues().single())
      .containsExactlyElementsIn((1..16).map { "s$it" })
      .inOrder()
  }

  @Test
  fun `samples of a hang use one wall-clock reading`() {
    startInForeground()
    val anchorMs = unixTimeMs
    openHangInTick(0)

    unixTimeMs += HOURS.toMillis(1)
    advance(DEFAULT_POLLING_INTERVAL_MS)
    executor.runTick()

    assertThat(collector.timestampsMs)
      .containsExactly(anchorMs, anchorMs + DEFAULT_POLLING_INTERVAL_MS)
      .inOrder()
  }

  @Test
  fun `each hang reads the wall clock again`() {
    startInForeground()
    openHangInTick(0)
    reportIdle()
    unixTimeMs += HOURS.toMillis(1)
    collector.timestampsMs.clear()

    openHangInTick(0)

    assertThat(collector.timestampsMs).containsExactly(unixTimeMs)
  }

  @Test
  fun `sampling stops at maxRecordingTime counted from the monotonic start of the hang`() {
    startInForeground()
    openHangInTick(300)

    advance(DEFAULT_MAX_RECORDING_TIME_MS - 300 - 1)
    val samplesBefore = collector.calls.size
    executor.runTick()
    assertThat(collector.calls).hasSize(samplesBefore + 1)

    advance(1)
    executor.runTick()
    sdkExecutor.runAll()
    assertThat(collector.calls).hasSize(samplesBefore + 1)
    assertThat(records).isEmpty()
  }

  @Test
  fun `the writer puts the non-null values of the hang into the record in order`() {
    startInForeground()
    openHangInTick(300)
    collector.returnNull = true
    executor.runTick()
    collector.returnNull = false
    executor.runTick()

    reportIdle()

    assertThat(recordedValues().single()).containsExactly("s1", "s3").inOrder()
  }

  @Test
  fun `a new hang starts with an empty record`() {
    startInForeground()
    openHangInTick(300)
    reportIdle()

    openHangInTick(300)
    reportIdle()

    assertThat(recordedValues()).containsExactly(listOf("s1"), listOf("s2")).inOrder()
  }

  @Test
  fun `collectors sample on each tick before maxRecordingTime`() {
    createRecorder(maxRecordingTimeMs = 200)
    startInForeground()
    openHangInTick(0)

    tickEvery66Ms(5)
    reportIdle()

    assertThat(collector.calls).hasSize(4)
    assertThat(recordedValues().single()).containsExactly("s1", "s2", "s3", "s4").inOrder()
  }

  @Test
  fun `a hang found late has its detection delay counted towards maxRecordingTime`() {
    createRecorder(maxRecordingTimeMs = 200)
    startInForeground()
    openHangInTick(100)

    tickEvery66Ms(5)
    reportIdle()

    assertThat(recordedValues().single()).containsExactly("s1", "s2").inOrder()
  }

  @Test
  fun `a hang past maxRecordingTime ends at idle with its full duration`() {
    startInForeground()
    val start = nowMs()
    openHangInTick(0)
    tickPastMaxRecordingTime()
    assertThat(records).isEmpty()
    advance(1_000)

    reportIdle()
    sdkExecutor.runAll()

    assertThat(records.single().durationMs).isEqualTo(nowMs() - start)
    assertThat(records.single().durationMs).isGreaterThan(DEFAULT_MAX_RECORDING_TIME_MS)
  }

  @Test
  fun `a hang past maxRecordingTime ends at background with its full duration`() {
    startInForeground()
    val start = nowMs()
    openHangInTick(0)
    tickPastMaxRecordingTime()

    appStateProvider.background()
    executor.runPending()
    sdkExecutor.runAll()

    assertThat(records.single().durationMs).isEqualTo(nowMs() - start)
  }

  @Test
  fun `the writers run in setup order on each tick`() {
    val second = FakeCollector("t")
    createRecorder(collectors = listOf(setup(collector, null), setup(second, null)))
    startInForeground()
    openHangInTick(300)
    executor.runTick()

    reportIdle()

    assertThat(recordedValues().single()).containsExactly("s1", "t1", "s2", "t2").inOrder()
  }

  @Test
  fun `values stay in memory when no subscriber asks to persist`() {
    startInForeground()
    openHangInTick(0)

    tickEvery66Ms(20)

    assertThat(store.calls).isEmpty()
  }

  @Test
  fun `persisting hang clears the store at its start and then writes each value`() {
    listener.request = persist
    startInForeground()

    openHangInTick(300)
    assertThat(store.calls).containsExactly("clear", "add s1").inOrder()

    executor.runTick()
    assertThat(store.calls).containsExactly("clear", "add s1", "add s2").inOrder()
  }

  @Test
  fun `persisting hang clears each store once`() {
    val second = FakeCollector("t")
    val secondStore = FakeStore()
    listener.request = persist
    createRecorder(collectors = listOf(setup(collector, store), setup(second, secondStore)))
    startInForeground()

    openHangInTick(300)
    tickEvery66Ms(3)

    assertThat(store.calls.count { it == "clear" }).isEqualTo(1)
    assertThat(secondStore.calls.first()).isEqualTo("clear")
    assertThat(secondStore.calls.count { it == "clear" }).isEqualTo(1)
  }

  @Test
  fun `one persisting subscriber before one that does not persist is enough`() {
    manager.subscribe(FakeListener(request = persist))
    startInForeground()

    openHangInTick(0)

    assertThat(store.calls).contains("clear")
  }

  @Test
  fun `one persisting subscriber after one that does not persist is enough`() {
    startInForeground()
    manager.subscribe(FakeListener(request = persist))
    executor.runPending()

    openHangInTick(0)

    assertThat(store.calls).contains("clear")
  }

  @Test
  fun `a hang found after maxRecordingTime is recorded without samples`() {
    listener.request = persist
    startInForeground()
    openHangInTick(DEFAULT_MAX_RECORDING_TIME_MS + 100)

    tickEvery66Ms(3)
    reportIdle()
    sdkExecutor.runAll()

    assertThat(collector.calls).isEmpty()
    assertThat(store.calls).containsExactly("clear")
    assertThat(records.single().durationMs)
      .isEqualTo(DEFAULT_MAX_RECORDING_TIME_MS + 100 + 3 * DEFAULT_POLLING_INTERVAL_MS)
  }

  @Test
  fun `collector without a store is sampled but not persisted`() {
    listener.request = persist
    createRecorder(collectors = listOf(setup(collector, null)))
    startInForeground()
    openHangInTick(0)

    tickEvery66Ms(15)
    reportIdle()

    assertThat(recordedValues().single()).hasSize(16)
  }

  @Test
  fun `each persisted hang clears the store once`() {
    listener.request = persist
    startInForeground()
    openHangInTick(0)
    tickEvery66Ms(3)
    reportIdle()
    store.calls.clear()

    openHangInTick(0)
    tickEvery66Ms(3)

    assertThat(store.calls.first()).isEqualTo("clear")
    assertThat(store.calls.count { it == "clear" }).isEqualTo(1)
  }

  @Test
  fun `the persist decision is fixed for the hang`() {
    startInForeground()
    openHangInTick(0)

    listener.request = persist
    tickEvery66Ms(15)

    assertThat(store.calls).isEmpty()
  }

  @Test
  fun `store that fails on add is not written again in this hang`() {
    listener.request = persist
    store.throwOnAdd = true
    startInForeground()
    openHangInTick(0)
    store.throwOnAdd = false

    tickEvery66Ms(5)

    assertThat(store.calls).containsExactly("clear", "add s1").inOrder()
    verify(logger, times(1))
      .log(eq(SentryLevel.WARNING), eq("Failed to write to a hang sample store"), any<Throwable>())
  }

  @Test
  fun `store that fails on add does not stop the other collectors in the same tick`() {
    val second = FakeCollector("t")
    val secondStore = FakeStore()
    listener.request = persist
    store.throwOnAdd = true
    createRecorder(collectors = listOf(setup(collector, store), setup(second, secondStore)))
    startInForeground()

    openHangInTick(0)
    reportIdle()

    assertThat(recordedValues().single()).containsExactly("s1", "t1").inOrder()
    assertThat(secondStore.calls).containsExactly("clear")
  }

  @Test
  fun `store that fails on clear is not written in this hang`() {
    listener.request = persist
    store.throwOnClear = true
    startInForeground()
    openHangInTick(0)

    tickEvery66Ms(5)
    reportIdle()

    assertThat(store.calls).containsExactly("clear")
    assertThat(recordedValues().single()).hasSize(6)
    verify(logger)
      .log(eq(SentryLevel.WARNING), eq("Failed to write to a hang sample store"), any<Throwable>())
  }

  @Test
  fun `store that failed is written again in the next hang`() {
    listener.request = persist
    store.throwOnClear = true
    startInForeground()
    openHangInTick(0)
    reportIdle()
    store.throwOnClear = false
    store.calls.clear()

    openHangInTick(0)
    tickEvery66Ms(2)

    assertThat(store.calls).containsExactly("clear", "add s2", "add s3", "add s4").inOrder()
  }

  @Test
  fun `cancel does not touch the store`() {
    listener.request = persist
    startInForeground()
    openHangInTick(0)
    tickEvery66Ms(3)
    val callsBeforeCancel = store.calls.toList()

    reportCanceled()

    assertThat(store.calls).isEqualTo(callsBeforeCancel)
  }

  @Test
  fun `background end of a persisting hang stops the store writes`() {
    listener.request = persist
    startInForeground()
    openHangInTick(0)
    tickEvery66Ms(3)
    val callsBeforeEnd = store.calls.toList()

    appStateProvider.background()
    executor.runPending()
    tickEvery66Ms(3)

    assertThat(store.calls).isEqualTo(callsBeforeEnd)
    assertThat(recordedValues().single()).hasSize(4)
  }

  @Test
  fun `last unsubscribe during a persisting hang stops the store writes`() {
    listener.request = persist
    startInForeground()
    openHangInTick(0)
    tickEvery66Ms(3)
    val callsBeforeUnsubscribe = store.calls.toList()

    manager.unsubscribe(listener)
    executor.runPending()
    tickEvery66Ms(3)

    assertThat(store.calls).isEqualTo(callsBeforeUnsubscribe + "close")
  }

  @Test
  fun `persisting hang stops the store writes at maxRecordingTime`() {
    listener.request = persist
    startInForeground()
    openHangInTick(0)
    tickPastMaxRecordingTime()
    val callsAtCut = store.calls.toList()

    tickEvery66Ms(3)
    reportIdle()
    tickEvery66Ms(3)

    assertThat(store.calls).isEqualTo(callsAtCut)
    assertThat(store.calls.count { it == "clear" }).isEqualTo(1)
  }

  @Test
  fun `hang without persist after a persisted one does not clear the store`() {
    listener.request = persist
    startInForeground()
    openHangInTick(0)
    tickEvery66Ms(3)
    reportIdle()
    listener.request = record
    store.calls.clear()

    openHangInTick(0)
    tickEvery66Ms(15)

    assertThat(store.calls).isEmpty()
  }

  @Test
  fun `subscribers that need nothing cause no sample, no store call and no record`() {
    listener.request = null
    startInForeground()
    openHangInTick(0)
    tickEvery66Ms(15)

    reportIdle()
    sdkExecutor.runAll()

    assertThat(listener.started).isEqualTo(1)
    assertThat(collector.calls).isEmpty()
    assertThat(store.calls).isEmpty()
    assertThat(records).isEmpty()
  }

  @Test
  fun `a request to persist without a record does nothing`() {
    listener.request = HangRecordingRequest(false, true)
    startInForeground()
    openHangInTick(0)
    tickEvery66Ms(15)

    reportIdle()
    sdkExecutor.runAll()

    assertThat(collector.calls).isEmpty()
    assertThat(store.calls).isEmpty()
    assertThat(records).isEmpty()
  }

  @Test
  fun `record goes only to the subscribers that record`() {
    val notRecording = FakeListener(request = null)
    manager.subscribe(notRecording)
    startInForeground()
    openHangInTick(300)

    reportIdle()

    assertThat(recordedValues().single()).containsExactly("s1")
    assertThat(notRecording.records).isEmpty()
    assertThat(notRecording.started).isEqualTo(1)
  }

  @Test
  fun `record still goes to a subscriber that left during the hang`() {
    val leaving = FakeListener()
    manager.subscribe(leaving)
    startInForeground()
    openHangInTick(300)

    manager.unsubscribe(leaving)
    executor.runPending()
    reportIdle()
    sdkExecutor.runAll()

    assertThat(records).hasSize(1)
    assertThat(leaving.records).hasSize(1)
  }

  @Test
  fun `record still goes to a subscriber that left after the hang end and before the delivery`() {
    val other = FakeListener()
    manager.subscribe(other)
    startInForeground()
    openHangInTick(300)
    reportIdle()

    manager.unsubscribe(other)
    executor.runPending()
    sdkExecutor.runAll()

    assertThat(records).hasSize(1)
    assertThat(other.records).hasSize(1)
  }

  @Test
  fun `no sample after idle`() {
    startInForeground()
    openHangInTick(300)
    reportIdle()
    collector.calls.clear()

    executor.runTick()

    assertThat(collector.calls).isEmpty()
  }

  @Test
  fun `a second suspicious during an unrecorded hang does not ask the subscribers again`() {
    listener.request = null
    startInForeground()
    openHangInTick(300)
    assertThat(listener.started).isEqualTo(1)

    reportSuspicious()
    assertThat(listener.started).isEqualTo(1)

    reportIdle()
    reportSuspicious()
    sdkExecutor.runAll()
    assertThat(listener.started).isEqualTo(2)
    assertThat(records).isEmpty()
  }

  @Test
  fun `idle without an open hang is ignored`() {
    startInForeground()

    reportIdle()
    executor.runTick()
    sdkExecutor.runAll()

    assertThat(collector.calls).isEmpty()
    assertThat(records).isEmpty()
  }

  @Test
  fun `a second suspicious during an open hang keeps the first start`() {
    startInForeground()
    openHangInTick(300)
    advance(100)

    reportSuspicious()
    advance(100)
    reportIdle()
    sdkExecutor.runAll()

    assertThat(listener.started).isEqualTo(1)
    assertThat(records.single().durationMs).isEqualTo(500)
  }

  @Test
  fun `default executor factory runs the manager on a daemon thread`() {
    val executor = HangManager.DEFAULT_EXECUTOR_FACTORY.create()
    try {
      val thread = executor.submit<Thread> { Thread.currentThread() }.get(10, TimeUnit.SECONDS)

      assertThat(thread.name).isEqualTo("SentryHangManager")
      assertThat(thread.isDaemon).isTrue()
    } finally {
      executor.shutdown()
    }
  }

  @Test
  fun `after maxRecordingTime there is no sample and no record until idle`() {
    startInForeground()
    openHangInTick(0)
    tickPastMaxRecordingTime()
    val samplesAtMax = collector.calls.size

    tickEvery66Ms(3)
    sdkExecutor.runAll()

    assertThat(collector.calls).hasSize(samplesAtMax)
    assertThat(records).isEmpty()
  }

  @Test
  fun `signal that throws on start is not checked and starts again at the next foreground`() {
    signal.throwOnStart = true
    startInForeground()
    executor.runTick()

    assertTaskFailuresLogged(1)
    assertThat(executor.activePeriodicTasks).isEmpty()
    assertThat(signal.checksMs).isEmpty()

    signal.throwOnStart = false
    appStateProvider.foreground()
    executor.runPending()

    assertThat(signal.startCount).isEqualTo(2)
    assertThat(signal.isStarted).isTrue()
    assertThat(executor.activePeriodicTasks).hasSize(1)
  }

  @Test
  fun `a task that throws is logged and the next task still runs`() {
    signal.throwOnStart = true
    manager.subscribe(listener)
    executor.runPending()

    appStateProvider.foreground()
    manager.unsubscribe(listener)
    executor.runPending()

    assertTaskFailuresLogged(1)
    assertThat(signal.closeCount).isEqualTo(1)
    assertThat(executor.isShutdown).isTrue()
  }

  @Test
  fun `signal that throws on check does not stop the tick`() {
    startInForeground()
    signal.throwOnCheck = true
    executor.runTick()
    signal.throwOnCheck = false

    openHangInTick(300)

    assertThat(executor.activePeriodicTasks).hasSize(1)
    assertThat(listener.started).isEqualTo(1)
    verify(logger).log(eq(SentryLevel.ERROR), eq("HangManager tick failed"), any<Throwable>())
  }

  @Test
  fun `after maxRecordingTime no hang starts until idle`() {
    startInForeground()
    openHangInTick(0)
    advance(DEFAULT_MAX_RECORDING_TIME_MS)
    executor.runTick()
    listener.started = 0

    reportSuspicious()
    assertThat(listener.started).isEqualTo(0)

    reportIdle()
    reportSuspicious()
    assertThat(listener.started).isEqualTo(1)
  }

  @Test
  fun `background ends the open hang and cancels tick`() {
    startInForeground()
    openHangInTick(300)
    advance(500)

    appStateProvider.background()
    executor.runPending()
    sdkExecutor.runAll()

    assertThat(records.single().durationMs).isEqualTo(800)
    assertThat(signal.isStarted).isFalse()
    assertThat(executor.activePeriodicTasks).isEmpty()
  }

  @Test
  fun `foreground after background starts the signals and the tick again`() {
    startInForeground()
    appStateProvider.background()
    executor.runPending()

    appStateProvider.foreground()
    executor.runPending()

    assertThat(signal.startCount).isEqualTo(2)
    assertThat(signal.isStarted).isTrue()
    assertThat(executor.activePeriodicTasks).hasSize(1)
  }

  @Test
  fun `signal cancel cancels the recording and sends no record`() {
    startInForeground()
    openHangInTick(300)
    collector.calls.clear()

    reportCanceled()
    sdkExecutor.runAll()

    assertThat(collector.calls).isEmpty()
    assertThat(records).isEmpty()
  }

  @Test
  fun `no subscription starts no thread`() {
    appStateProvider.foreground()

    assertThat(executors).isEmpty()
    assertThat(appStateProvider.listeners).isEmpty()
    assertThat(signal.startCount).isEqualTo(0)
  }

  @Test
  fun `signals start only at foreground`() {
    manager.subscribe(listener)
    executor.runPending()

    assertThat(executors).hasSize(1)
    assertThat(signal.startCount).isEqualTo(0)
    assertThat(executor.activePeriodicTasks).isEmpty()
  }

  @Test
  fun `subscribe and unsubscribe from one thread keep their order`() {
    appStateProvider.foreground()

    manager.subscribe(listener)
    manager.unsubscribe(listener)
    executor.runPending()

    assertThat(signal.isStarted).isFalse()
    assertThat(appStateProvider.listeners).isEmpty()
  }

  @Test
  fun `last unsubscribe stops signals and the tick and shuts down the executor`() {
    val otherListener = FakeListener()
    manager.subscribe(otherListener)
    startInForeground()

    manager.unsubscribe(otherListener)
    executor.runPending()
    assertThat(signal.isStarted).isTrue()
    assertThat(executor.isShutdown).isFalse()

    manager.unsubscribe(listener)
    executor.runPending()
    assertThat(signal.isStarted).isFalse()
    assertThat(executor.activePeriodicTasks).isEmpty()
    assertThat(executor.isShutdown).isTrue()
    assertThat(appStateProvider.listeners).isEmpty()
  }

  @Test
  fun `subscribers share one app state listener`() {
    manager.subscribe(listener)
    manager.subscribe(FakeListener())
    executor.runPending()

    assertThat(appStateProvider.listeners).hasSize(1)
  }

  @Test
  fun `last unsubscribe drops the open hang without a record`() {
    startInForeground()
    openHangInTick(300)

    manager.unsubscribe(listener)
    executor.runPending()
    sdkExecutor.runAll()

    assertThat(records).isEmpty()
  }

  @Test
  fun `last unsubscribe closes signals and stores once on the manager thread`() {
    startInForeground()

    manager.unsubscribe(listener)
    assertThat(signal.closeCount).isEqualTo(0)
    assertThat(store.calls).doesNotContain("close")
    executor.runPending()
    manager.unsubscribe(listener)
    executor.runPending()

    assertThat(signal.closeCount).isEqualTo(1)
    assertThat(store.calls).containsExactly("close")
  }

  @Test
  fun `subscribe after the last unsubscribe does nothing`() {
    startInForeground()
    manager.unsubscribe(listener)
    executor.runPending()

    startInForeground()

    assertThat(executors).hasSize(1)
    assertThat(signal.isStarted).isFalse()
    assertThat(appStateProvider.listeners).isEmpty()
    assertTaskFailuresLogged(0)
  }

  @Test
  fun `subscribe queued behind the last unsubscribe does nothing`() {
    val late = FakeListener()
    startInForeground()

    manager.unsubscribe(listener)
    manager.subscribe(late)
    executor.runPending()

    assertThat(appStateProvider.listeners).isEmpty()
    assertThat(signal.isStarted).isFalse()
    assertThat(signal.closeCount).isEqualTo(1)
    assertTaskFailuresLogged(0)
  }

  @Test
  fun `signal that throws on stop leaves no second tick loop`() {
    signal.throwOnStop = true
    startInForeground()
    openHangInTick(300)

    appStateProvider.background()
    executor.runPending()
    sdkExecutor.runAll()
    appStateProvider.foreground()
    executor.runPending()

    assertTaskFailuresLogged(1)
    assertThat(executor.activePeriodicTasks).hasSize(1)
    assertThat(records).hasSize(1)
  }

  @Test
  fun `exception in collector does not stop the tick loop`() {
    startInForeground()
    collector.throwOnSample = true
    openHangInTick(300)
    collector.throwOnSample = false

    executor.runTick()

    assertThat(collector.calls).hasSize(2)
    verify(logger).log(eq(SentryLevel.ERROR), any<String>(), any<Throwable>())
  }

  @Test
  fun `store that fails to close is logged and the next stores are closed`() {
    val secondStore = FakeStore()
    store.throwOnClose = true
    createRecorder(
      collectors = listOf(setup(collector, store), setup(FakeCollector("t"), secondStore)),
    )
    startInForeground()

    manager.unsubscribe(listener)
    executor.runPending()

    assertThat(secondStore.calls).containsExactly("close")
    verify(logger)
      .log(eq(SentryLevel.WARNING), eq("Failed to close a hang sample store"), any<Throwable>())
  }

  @Test
  fun `signal that throws on close does not skip closing the stores`() {
    signal.throwOnClose = true
    startInForeground()

    manager.unsubscribe(listener)
    executor.runPending()

    assertThat(store.calls).containsExactly("close")
    assertTaskFailuresLogged(1)
    assertThat(executor.isShutdown).isTrue()
  }

  @Test
  fun `last unsubscribe stops ticks and later calls do nothing`() {
    startInForeground()

    manager.unsubscribe(listener)
    executor.runPending()
    executor.runTick()
    assertThat(signal.checksMs).isEmpty()

    manager.subscribe(listener)
    manager.unsubscribe(listener)
    appStateProvider.foreground()
    reportSuspicious()
    executor.runTick()

    assertThat(signal.checksMs).isEmpty()
    assertThat(listener.started).isEqualTo(0)
    assertThat(executors).hasSize(1)
    assertTaskFailuresLogged(0)
    assertThat(signal.isStarted).isFalse()
    assertThat(store.calls).containsExactly("close")
  }

  @Test
  fun `record dropped by a full sdk executor queue is logged`() {
    createRecorder(executorService = NonOverridableNoOpSentryExecutorService())
    startInForeground()
    openHangInTick(300)

    reportIdle()

    verify(logger)
      .log(eq(SentryLevel.WARNING), eq("Dropped a hang record, the SDK executor queue is full"))
  }

  @Test
  fun `unsubscribe without subscription starts no thread`() {
    manager.unsubscribe(listener)

    assertThat(executors).isEmpty()
    assertThat(signal.closeCount).isEqualTo(0)
  }

  @Test
  fun `a tick gap longer than the process freeze threshold drops the open hang`() {
    startInForeground()
    openHangInTick(300)

    advance(PROCESS_FREEZE_THRESHOLD_MS + 1, mimicFreeze = true)
    executor.runTick()
    reportIdle()

    assertThat(recordedValues()).isEmpty()
  }

  @Test
  fun `a process freeze restarts the signal from its end without a check`() {
    startInForeground()
    executor.runTick()
    val checks = signal.checksMs.size

    advance(PROCESS_FREEZE_THRESHOLD_MS + 1, mimicFreeze = true)
    executor.runTick()

    assertThat(signal.startTimesMs.last()).isEqualTo(nowMs())
    assertThat(signal.startCount).isEqualTo(2)
    assertThat(signal.isStarted).isTrue()
    assertThat(signal.checksMs).hasSize(checks)
    verify(logger)
      .log(
        eq(SentryLevel.DEBUG),
        eq(
          "The hang manager thread did not tick for at least %d ms, so the process was frozen." +
            " Hang detection starts again.",
        ),
        eq(PROCESS_FREEZE_THRESHOLD_MS),
      )
  }

  @Test
  fun `a hang that the signal reports after a process freeze is recorded`() {
    startInForeground()
    advance(PROCESS_FREEZE_THRESHOLD_MS + 1, mimicFreeze = true)
    executor.runTick()

    advance(DEFAULT_POLLING_INTERVAL_MS)
    openHangInTick(0)
    advance(100)
    reportIdle()

    sdkExecutor.runAll()
    assertThat(records.single().durationMs).isEqualTo(100)
  }

  @Test
  fun `ticks at the polling interval keep the open hang`() {
    startInForeground()
    openHangInTick(300)

    tickEvery66Ms(10)
    reportIdle()

    sdkExecutor.runAll()
    assertThat(records).hasSize(1)
    assertThat(signal.startCount).isEqualTo(1)
  }

  @Test
  fun `a tick gap just below the process freeze threshold is not a freeze`() {
    startInForeground()
    openHangInTick(300)

    advance(PROCESS_FREEZE_THRESHOLD_MS - 1, mimicFreeze = true)
    reportIdle()

    sdkExecutor.runAll()
    assertThat(records).hasSize(1)
    assertThat(signal.startCount).isEqualTo(1)
  }

  @Test
  fun `a tick gap of exactly the process freeze threshold is a freeze`() {
    startInForeground()
    openHangInTick(300)

    advance(PROCESS_FREEZE_THRESHOLD_MS, mimicFreeze = true)
    executor.runTick()
    reportIdle()

    sdkExecutor.runAll()
    assertThat(records).isEmpty()
    assertThat(signal.startCount).isEqualTo(2)
  }

  @Test
  fun `the first tick after foreground counts its gap from the start of the signal`() {
    startInForeground()
    executor.runTick()
    appStateProvider.background()
    executor.runPending()
    advance(10_000)

    appStateProvider.foreground()
    executor.runPending()
    executor.runTick()

    assertThat(signal.startCount).isEqualTo(2)
  }

  @Test
  fun `manager on the default executor records the stack of the watched thread`() {
    val parked = Thread { while (!Thread.currentThread().isInterrupted) LockSupport.park() }
    parked.isDaemon = true
    parked.start()
    // The probe runs only at the 5th tick after a hang started. A slow machine can delay a tick
    // long enough to read as a process freeze, which drops the hang; the next hang then starts the
    // count again. Only the manager thread uses this count.
    var postsSinceHangStarted = -1
    val poster =
      object : ThreadPoster {
        override fun post(runnable: Runnable) {
          if (postsSinceHangStarted >= 0 && ++postsSinceHangStarted == 5) {
            runnable.run()
          }
        }

        override fun remove(runnable: Runnable) = Unit
      }
    val ticker = JavaMonotonicTicker.getInstance()
    val recorded = CountDownLatch(1)
    var record: HangRecord? = null
    appStateProvider.foreground()
    val created =
      HangManager(
        SentryOptions(),
        ImmediateExecutorService(),
        appStateProvider,
        ticker,
        epochClock,
        DEFAULT_POLLING_INTERVAL_MS,
        DEFAULT_MAX_RECORDING_TIME_MS,
        HangManager.DEFAULT_EXECUTOR_FACTORY,
        ThreadHangSignal(
          ticker,
          { false },
          poster,
          HangManager.DEFAULT_SUSPICIOUS_THRESHOLD_MS,
        ),
        listOf(
          HangCollectorSetup(
            ThreadSampleCollector(parked),
            { stackTrace, builder -> builder.addStackTrace(stackTrace) },
            null,
          ),
        ),
      )

    val recordingListener =
      object : HangRecordingListener {
        override fun onHangStarted(): HangRecordingRequest {
          postsSinceHangStarted = 0
          return HangRecordingRequest(true, false)
        }

        override fun onHangRecorded(hangRecord: HangRecord) {
          record = hangRecord
          recorded.countDown()
        }
      }

    created.subscribe(recordingListener)

    try {
      assertThat(recorded.await(10, TimeUnit.SECONDS)).isTrue()
    } finally {
      created.unsubscribe(recordingListener)
      parked.interrupt()
      parked.join()
    }
    assertThat(record!!.stackTraces).isNotEmpty()
    assertThat(record!!.stackTraces.first().stack.map { it.methodName }).contains("park")
  }

  private class FakeAppStateProvider : AppStateProvider {
    val listeners = mutableListOf<AppState.AppStateListener>()
    private var inBackground: Boolean? = null

    override fun addAppStateListener(listener: AppState.AppStateListener) {
      listeners.add(listener)
      when (inBackground) {
        false -> listener.onForeground()
        true -> listener.onBackground()
        null -> Unit
      }
    }

    override fun removeAppStateListener(listener: AppState.AppStateListener) {
      listeners.remove(listener)
    }

    fun foreground() {
      inBackground = false
      listeners.toList().forEach { it.onForeground() }
    }

    fun background() {
      inBackground = true
      listeners.toList().forEach { it.onBackground() }
    }
  }

  /** Returns the queued [changes] one per check, and null when the queue is empty. */
  private class FakeSignal : HangSignal {
    val changes = ArrayDeque<HangSignal.Change>()
    val startTimesMs = mutableListOf<Long>()
    val checksMs = mutableListOf<Long>()
    var onCheck: () -> Unit = {}
    var isStarted = false
    var closeCount = 0
    var throwOnStart = false
    var throwOnCheck = false
    var throwOnStop = false
    var throwOnClose = false

    val startCount: Int
      get() = startTimesMs.size

    override fun start(nowMs: Long) {
      startTimesMs.add(nowMs)
      if (throwOnStart) {
        throw IllegalStateException("start failed")
      }
      isStarted = true
    }

    override fun stop() {
      isStarted = false
      if (throwOnStop) {
        throw IllegalStateException("stop failed")
      }
    }

    override fun close() {
      closeCount++
      if (throwOnClose) {
        throw IllegalStateException("close failed")
      }
    }

    override fun check(nowMs: Long): HangSignal.Change? {
      checksMs.add(nowMs)
      onCheck()
      if (throwOnCheck) {
        throw IllegalStateException("check failed")
      }
      return changes.removeFirstOrNull()
    }
  }

  private class FakeListener(
    val records: MutableList<HangRecord> = mutableListOf(),
    var request: HangRecordingRequest? = HangRecordingRequest(true, false),
  ) : HangRecordingListener {
    var started = 0

    override fun onHangStarted(): HangRecordingRequest? {
      started++
      return request
    }

    override fun onHangRecorded(record: HangRecord) {
      records.add(record)
    }
  }

  /**
   * Returns the values "s1", "s2", ..., counting every sample call, also those that return null.
   */
  private class FakeCollector(private val prefix: String = "s") : HangDataCollector<String> {
    val calls = mutableListOf<String>()
    val timestampsMs = mutableListOf<Long>()
    private var sampleCount = 0
    var returnNull = false
    var throwOnSample = false

    override fun sample(timestamp: Timestamp): String? {
      calls.add("sample")
      timestampsMs.add(NANOSECONDS.toMillis(timestamp.epochNanos()))
      sampleCount++
      if (throwOnSample) {
        throw IllegalStateException("collector failed")
      }
      return if (returnNull) null else "$prefix$sampleCount"
    }
  }

  private class FakeStore : HangSampleStore<String> {
    val calls = mutableListOf<String>()
    var throwOnClear = false
    var throwOnAdd = false
    var throwOnClose = false

    override fun clear() {
      calls.add("clear")
      if (throwOnClear) {
        throw IOException("clear failed")
      }
    }

    override fun add(sample: String) {
      calls.add("add $sample")
      if (throwOnAdd) {
        throw IOException("add failed")
      }
    }

    override fun close() {
      calls.add("close")
      if (throwOnClose) {
        throw IOException("close failed")
      }
    }
  }

  private companion object {
    // The value of the private constant in HangManager.
    const val PROCESS_FREEZE_THRESHOLD_MS = 500L

    /**
     * Puts each value into the record as the method of a stack frame, so a test can read it back.
     */
    val writer =
      HangRecordWriter<String> { value, record ->
        record.addStackTrace(AnrStackTrace(0, arrayOf(StackTraceElement("Fake", value, null, 0))))
      }
  }
}
