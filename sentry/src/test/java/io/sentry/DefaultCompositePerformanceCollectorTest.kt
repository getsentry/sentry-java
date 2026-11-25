package io.sentry

import com.google.common.truth.Truth.assertThat
import io.sentry.test.getCtor
import io.sentry.test.getProperty
import io.sentry.time.MonotonicTicker
import io.sentry.time.TestMonotonicTicker
import io.sentry.util.thread.ThreadChecker
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.mockito.kotlin.any
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class DefaultCompositePerformanceCollectorTest {
  private val className = "io.sentry.DefaultCompositePerformanceCollector"
  private val ctorTypes: Array<Class<*>> = arrayOf(SentryOptions::class.java)
  private val fixture = Fixture()
  private val threadChecker = ThreadChecker.getInstance()

  private class Fixture {
    lateinit var transaction1: ITransaction
    lateinit var transaction2: ITransaction
    val id1 = "id1"
    val scopes: IScopes = mock()
    val ticker = TestMonotonicTicker()
    // SentryOptions has no ticker setter.
    val options =
      object : SentryOptions() {
        override fun getMonotonicTicker(): MonotonicTicker = ticker
      }
    // a real executor so scheduled collection tasks actually run, recording schedule delays
    val executorService = RecordingExecutorService(SentryExecutorService(options))

    val mockCpuCollector: IPerformanceSnapshotCollector =
      object : IPerformanceSnapshotCollector {
        override fun setup() {}

        override fun collect(performanceCollectionData: PerformanceCollectionData) {
          performanceCollectionData.cpuUsagePercentage = 1.0
        }
      }

    init {
      whenever(scopes.options).thenReturn(options)
      options.setTimerExecutorService(executorService)
    }

    fun getSut(
      memoryCollector: IPerformanceSnapshotCollector? = JavaMemoryCollector(),
      cpuCollector: IPerformanceSnapshotCollector? = mockCpuCollector,
      optionsConfiguration: Sentry.OptionsConfiguration<SentryOptions> =
        Sentry.OptionsConfiguration {},
    ): CompositePerformanceCollector {
      options.dsn = "https://key@sentry.io/proj"
      if (cpuCollector != null) {
        options.addPerformanceCollector(cpuCollector)
      }
      if (memoryCollector != null) {
        options.addPerformanceCollector(memoryCollector)
      }
      optionsConfiguration.configure(options)
      transaction1 = SentryTracer(TransactionContext("", ""), scopes)
      transaction2 = SentryTracer(TransactionContext("", ""), scopes)
      return DefaultCompositePerformanceCollector(options)
    }
  }

  private class RecordingExecutorService(private val delegate: ISentryExecutorService) :
    ISentryExecutorService by delegate {
    val scheduledDelays = CopyOnWriteArrayList<Long>()

    override fun schedule(runnable: Runnable, delayMillis: Long): Future<*> {
      scheduledDelays.add(delayMillis)
      return delegate.schedule(runnable, delayMillis)
    }
  }

  private fun CompositePerformanceCollector.collectFuture(): Future<*>? =
    getProperty<Future<*>?>("collectFuture")

  @Test
  fun `when null param is provided, invalid argument is thrown`() {
    val ctor = className.getCtor(ctorTypes)

    assertFailsWith<IllegalArgumentException> { ctor.newInstance(arrayOf<Any?>(null)) }
  }

  @Test
  fun `when no collectors are set in options, collect is ignored`() {
    val collector = fixture.getSut(null, null)
    assertTrue(fixture.options.performanceCollectors.isEmpty())
    collector.start(fixture.transaction1)
    assertTrue(fixture.executorService.scheduledDelays.isEmpty())
  }

  @Test
  fun `collect calls collectors setup`() {
    val memoryCollector = mock<IPerformanceSnapshotCollector>()
    val cpuCollector = mock<IPerformanceSnapshotCollector>()
    val collector = fixture.getSut(memoryCollector, cpuCollector)
    collector.start(fixture.transaction1)
    Thread.sleep(300)
    verify(memoryCollector).setup()
    verify(cpuCollector).setup()
  }

  @Test
  fun `when start, collection is scheduled every 100 milliseconds`() {
    val collector = fixture.getSut()
    collector.start(fixture.transaction1)
    Thread.sleep(300)
    assertTrue(fixture.executorService.scheduledDelays.contains(100L))
  }

  @Test
  fun `when start with a string, collection is scheduled every 100 milliseconds`() {
    val collector = fixture.getSut()
    collector.start(fixture.id1)
    Thread.sleep(300)
    assertTrue(fixture.executorService.scheduledDelays.contains(100L))
  }

  @Test
  fun `when stop, collection is stopped`() {
    val collector = fixture.getSut()
    collector.start(fixture.transaction1)
    assertNotNull(collector.collectFuture())
    collector.stop(fixture.transaction1)
    assertNull(collector.collectFuture())
  }

  @Test
  fun `when stop with a string, collection is stopped`() {
    val collector = fixture.getSut()
    collector.start(fixture.id1)
    assertNotNull(collector.collectFuture())
    collector.stop(fixture.id1)
    assertNull(collector.collectFuture())
  }

  @Test
  fun `stopping a not collected transaction return null`() {
    val collector = fixture.getSut()
    val data = collector.stop(fixture.transaction1)
    assertTrue(fixture.executorService.scheduledDelays.isEmpty())
    assertNull(collector.collectFuture())
    assertNull(data)
  }

  @Test
  fun `stopping a not collected id return null`() {
    val collector = fixture.getSut()
    val data = collector.stop(fixture.id1)
    assertTrue(fixture.executorService.scheduledDelays.isEmpty())
    assertNull(collector.collectFuture())
    assertNull(data)
  }

  @Test
  fun `collector collect memory for multiple transactions`() {
    val collector = fixture.getSut()
    collector.start(fixture.transaction1)
    collector.start(fixture.transaction2)
    collector.start(fixture.id1)
    // Let's sleep to make the collector get values
    Thread.sleep(300)

    val data1 = collector.stop(fixture.transaction1)
    // There is still a transaction and an id running: the collection shouldn't stop now
    assertNotNull(collector.collectFuture())

    val data2 = collector.stop(fixture.transaction2)
    // There is still an id running: the collection shouldn't stop now
    assertNotNull(collector.collectFuture())

    val data3 = collector.stop(fixture.id1)
    // There are no more transactions or ids running: the collection should stop now
    assertNull(collector.collectFuture())

    assertNotNull(data1)
    assertNotNull(data2)
    assertNotNull(data3)
    assertTrue(data1.any { it.hasUsedHeapMemory() })
    assertTrue(data1.any { it.hasCpuUsagePercentage() })
    assertTrue(data2.any { it.hasUsedHeapMemory() })
    assertTrue(data2.any { it.hasCpuUsagePercentage() })
    assertTrue(data3.any { it.hasUsedHeapMemory() })
    assertTrue(data3.any { it.hasCpuUsagePercentage() })
  }

  @Test
  fun `collector times out after 30 seconds`() {
    val mockCollector = mock<IPerformanceContinuousCollector>()
    val collector = fixture.getSut { it.addPerformanceCollector(mockCollector) }
    collector.start(fixture.transaction1)
    assertNotNull(collector.collectFuture())

    fixture.ticker.advance(30, TimeUnit.SECONDS)
    // Let's sleep to make the collector get values
    Thread.sleep(300)

    assertNull(collector.collectFuture())

    // When the collector times out, the data collection for spans is stopped, too
    verify(mockCollector).onSpanFinished(eq(fixture.transaction1))

    // Data is deleted after the collector times out
    val data1 = collector.stop(fixture.transaction1)
    assertNull(data1)
  }

  @Test
  fun `collector collects for 30 seconds`() {
    val collector = fixture.getSut()
    collector.start(fixture.transaction1)
    assertNotNull(collector.collectFuture())

    fixture.ticker.advance(TimeUnit.SECONDS.toNanos(30) - 1, TimeUnit.NANOSECONDS)
    // Let's sleep to make the collector get values
    Thread.sleep(300)

    assertNotNull(collector.collectFuture())

    val data1 = collector.stop(fixture.transaction1)
    assertNotNull(data1)
  }

  @Test
  fun `collector keeps collecting when the wall clock steps forward`() {
    val wallClock = AtomicReference<SentryDate>(wallClockAt(TimeUnit.HOURS.toSeconds(2)))
    val collector = fixture.getSut { it.dateProvider = SentryDateProvider { wallClock.get() } }
    collector.start(fixture.transaction1)

    wallClock.set(wallClockAt(TimeUnit.HOURS.toSeconds(3)))
    // Let's sleep to make the collector get values
    Thread.sleep(300)

    assertNotNull(collector.collectFuture())
    assertNotNull(collector.stop(fixture.transaction1))
  }

  @Test
  fun `collector times out when the wall clock steps backward`() {
    val wallClock = AtomicReference<SentryDate>(wallClockAt(TimeUnit.HOURS.toSeconds(2)))
    val collector = fixture.getSut { it.dateProvider = SentryDateProvider { wallClock.get() } }
    collector.start(fixture.transaction1)

    wallClock.set(wallClockAt(TimeUnit.HOURS.toSeconds(1)))
    fixture.ticker.advance(30, TimeUnit.SECONDS)
    // Let's sleep to make the collector get values
    Thread.sleep(300)

    assertNull(collector.collectFuture())
    assertNull(collector.stop(fixture.transaction1))
  }

  private fun wallClockAt(seconds: Long) =
    SentryNanotimeDate(TimeUnit.SECONDS.toMillis(seconds), TimeUnit.SECONDS.toNanos(seconds))

  @Test
  fun `collector has no IPerformanceCollector by default`() {
    val collector = fixture.getSut(null, null)
    assertNotNull(collector.getProperty<List<IPerformanceSnapshotCollector>>("snapshotCollectors"))
    assertTrue(
      collector.getProperty<List<IPerformanceSnapshotCollector>>("snapshotCollectors").isEmpty(),
    )

    assertNotNull(
      collector.getProperty<List<IPerformanceContinuousCollector>>("continuousCollectors"),
    )
    assertTrue(
      collector
        .getProperty<List<IPerformanceContinuousCollector>>("continuousCollectors")
        .isEmpty(),
    )
  }

  @Test
  fun `only one of multiple same collectors are collected`() {
    fixture.options.addPerformanceCollector(JavaMemoryCollector())
    val collector = fixture.getSut()
    // We have 2 memory collectors and 1 cpu collector
    assertEquals(3, fixture.options.performanceCollectors.size)

    collector.start(fixture.transaction1)
    // Let's sleep to make the collector get values
    Thread.sleep(300)
    val data1 = collector.stop(fixture.transaction1)
    assertNotNull(data1)
    val memoryData = data1.filter { it.hasUsedHeapMemory() }
    val cpuData = data1.filter { it.hasCpuUsagePercentage() }

    // The data returned by the collector is not empty
    assertFalse(memoryData.isEmpty())
    assertFalse(cpuData.isEmpty())

    // We have the same number of memory and cpu data, even if we have 2 memory collectors and 1 cpu
    // collector
    assertEquals(memoryData.size, cpuData.size)
  }

  @Test
  fun `first collect runs a full interval after setup even when the timer thread was busy`() {
    val setupNanos = AtomicLong()
    val firstCollectNanos = AtomicLong()
    val collected = CountDownLatch(1)
    val timingCollector =
      object : IPerformanceSnapshotCollector {
        override fun setup() {
          setupNanos.set(System.nanoTime())
        }

        override fun collect(performanceCollectionData: PerformanceCollectionData) {
          if (firstCollectNanos.compareAndSet(0, System.nanoTime())) {
            collected.countDown()
          }
        }
      }
    val collector = fixture.getSut(memoryCollector = null, cpuCollector = timingCollector)
    val timerThreadBusy = CountDownLatch(1)
    fixture.executorService.schedule({ timerThreadBusy.await() }, 0L)

    collector.start(fixture.transaction1)
    // keep the timer thread busy past the collection interval
    Thread.sleep(200)
    timerThreadBusy.countDown()

    assertTrue(collected.await(1, TimeUnit.SECONDS))
    assertThat(firstCollectNanos.get() - setupNanos.get())
      .isAtLeast(TimeUnit.MILLISECONDS.toNanos(100))
    collector.stop(fixture.transaction1)
  }

  @Test
  fun `setup and collect happen on background thread`() {
    val threadCheckerCollector = spy(ThreadCheckerCollector())
    fixture.options.addPerformanceCollector(threadCheckerCollector)
    val collector = fixture.getSut()
    // We have the ThreadCheckerCollector in the collectors
    assertTrue(fixture.options.performanceCollectors.any { it is ThreadCheckerCollector })

    collector.start(fixture.transaction1)
    // Let's sleep to make the collector get values
    Thread.sleep(300)
    collector.stop(fixture.transaction1)

    verify(threadCheckerCollector).setup()
    verify(threadCheckerCollector, atLeast(1)).collect(any())
  }

  @Test
  fun `when close, collection is stopped and data is cleared`() {
    val collector = fixture.getSut()
    collector.start(fixture.transaction1)
    collector.close()

    // Collection was canceled
    assertTrue(fixture.executorService.scheduledDelays.isNotEmpty())
    assertNull(collector.collectFuture())

    // Data was cleared
    assertNull(collector.stop(fixture.transaction1))
  }

  @Test
  fun `Continuous collectors are notified properly`() {
    val collector = mock<IPerformanceContinuousCollector>()
    fixture.options.performanceCollectors.add(collector)
    val sut = fixture.getSut(memoryCollector = null, cpuCollector = null)

    // when a transaction is started
    sut.start(fixture.transaction1)

    // collector should be notified
    verify(collector).onSpanStarted(fixture.transaction1)

    // when a transaction is stopped
    sut.stop(fixture.transaction1)

    // collector should be notified
    verify(collector).onSpanFinished(fixture.transaction1)
    // and clear should be called, as there's no more running txn
    verify(collector).clear()
  }

  @Test
  fun `Continuous collectors are not called when collecting using a string id`() {
    val collector = mock<IPerformanceContinuousCollector>()
    fixture.options.performanceCollectors.add(collector)
    val sut = fixture.getSut(memoryCollector = null, cpuCollector = null)

    // when a collection is started with an id
    sut.start(fixture.id1)

    // collector should not be notified
    verify(collector, never()).onSpanStarted(fixture.transaction1)

    // when the id collection is stopped
    sut.stop(fixture.id1)

    // collector should not be notified
    verify(collector, never()).onSpanFinished(fixture.transaction1)

    verify(collector).clear()
  }

  @Test
  fun `Continuous collectors are notified properly even when multiple txn are running`() {
    val collector = mock<IPerformanceContinuousCollector>()
    fixture.options.performanceCollectors.add(collector)
    val sut = fixture.getSut(memoryCollector = null, cpuCollector = null)

    // when a transaction is started
    sut.start(fixture.transaction1)

    // collector should be notified
    verify(collector).onSpanStarted(fixture.transaction1)

    // when a second transaction is started
    sut.start(fixture.transaction2)

    // collector should be notified again
    verify(collector).onSpanStarted(fixture.transaction2)

    // when the first transaction is stopped
    sut.stop(fixture.transaction1)

    // collector should be notified
    verify(collector).onSpanFinished(fixture.transaction1)

    // but clear should not be called, as there's still txn 2 running
    verify(collector, never()).clear()

    // unless the txn finishes as well
    sut.stop(fixture.transaction2)

    verify(collector).onSpanFinished(fixture.transaction2)
    verify(collector).clear()
  }

  @Test
  fun `span start and finishes are propagated as well`() {
    val collector = mock<IPerformanceContinuousCollector>()
    fixture.options.performanceCollectors.add(collector)
    val sut = fixture.getSut(memoryCollector = null, cpuCollector = null)

    val span = mock<ISpan>()

    // when a transaction is started
    sut.start(fixture.transaction1)
    sut.onSpanStarted(span)
    sut.onSpanFinished(span)
    sut.stop(fixture.transaction1)

    verify(collector).onSpanStarted(fixture.transaction1)
    verify(collector).onSpanStarted(span)
    verify(collector).onSpanFinished(span)
    verify(collector).onSpanFinished(fixture.transaction1)
    verify(collector).clear()
  }

  inner class ThreadCheckerCollector : IPerformanceSnapshotCollector {
    override fun setup() {
      if (threadChecker.isMainThread) {
        throw AssertionError("setup() was called in the main thread")
      }
    }

    override fun collect(performanceCollectionData: PerformanceCollectionData) {
      if (threadChecker.isMainThread) {
        throw AssertionError("collect() was called in the main thread")
      }
    }
  }
}
