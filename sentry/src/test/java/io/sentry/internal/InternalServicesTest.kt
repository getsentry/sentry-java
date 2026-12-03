package io.sentry.internal

import com.google.common.truth.Truth.assertThat
import io.sentry.ISentryExecutorService
import io.sentry.ISerializer
import io.sentry.NoOpLogger
import io.sentry.SentryOptions
import io.sentry.cache.EnvelopeCache
import io.sentry.cache.IEnvelopeCache
import io.sentry.test.ImmediateExecutorService
import io.sentry.transport.NoOpEnvelopeCache
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFailsWith
import org.mockito.kotlin.any
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.spy
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class InternalServicesTest {

  @Test
  fun `build creates a disk cache when a cache dir is set`() {
    val options =
      SentryOptions().apply { cacheDirPath = Files.createTempDirectory("sentry").toString() }

    val services = InternalServices.builder().build(options)

    assertThat(services.envelopeDiskCache).isInstanceOf(EnvelopeCache::class.java)
  }

  @Test
  fun `build uses a no-op disk cache without a cache dir`() {
    val services = InternalServices.builder().build(SentryOptions())

    assertThat(services.envelopeDiskCache).isSameInstanceAs(NoOpEnvelopeCache.getInstance())
  }

  @Test
  fun `the serializer is created on first use, not when it's read`() {
    var created = 0
    val services =
      InternalServices.builder()
        .lazySerializer {
          created++
          mock<ISerializer>()
        }
        .buildForTest()

    val serializer = services.serializer
    assertThat(created).isEqualTo(0)

    serializer.serialize(mapOf<String, Any>("a" to 1))
    serializer.serialize(mapOf<String, Any>("b" to 2))
    assertThat(created).isEqualTo(1)
  }

  @Test
  fun `close shuts the executor down`() {
    val executor = mock<ISentryExecutorService>()
    val services = InternalServices.builder().executorService(executor).buildForTest()

    services.close(false, 123, NoOpLogger.getInstance())

    verify(executor).close(123)
  }

  @Test
  fun `close on restart lets the executor finish its queued work first`() {
    val executor = ImmediateExecutorService()
    val closing = spy(executor)
    val services = InternalServices.builder().executorService(closing).buildForTest()

    services.close(true, 123, NoOpLogger.getInstance())

    inOrder(closing) {
      verify(closing).submit(any<Runnable>())
      verify(closing).close(123)
    }
  }

  @Test
  fun `buildForTest fails on an internal service the test didn't set`() {
    val services = InternalServices.builder().envelopeDiskCache(mock()).buildForTest()

    val error = assertFailsWith<IllegalStateException> { services.executorService }
    assertThat(error).hasMessageThat().contains("executorService")
  }

  @Test
  fun `a cache set through the options setter wins over the platform's`() {
    val customerCache = mock<IEnvelopeCache>()
    val options = SentryOptions().apply { setEnvelopeDiskCache(customerCache) }

    val services =
      LegacyOptionsBridge.buildServices(
        InternalServices.builder().envelopeDiskCache(mock()),
        options,
      )

    assertThat(services.envelopeDiskCache).isSameInstanceAs(customerCache)
  }

  @Test
  fun `the options getters see the same internal services`() {
    val platformCache = mock<IEnvelopeCache>()
    val options = SentryOptions()

    val services =
      LegacyOptionsBridge.buildServices(
        InternalServices.builder().envelopeDiskCache(platformCache),
        options,
      )

    assertThat(options.envelopeDiskCache).isSameInstanceAs(platformCache)
    assertThat(options.executorService).isSameInstanceAs(services.executorService)
  }

  @Test
  fun `a closed executor from a previous init is replaced`() {
    val closed = mock<ISentryExecutorService>()
    whenever(closed.isClosed).thenReturn(true)
    val options = SentryOptions().apply { executorService = closed }

    val services = LegacyOptionsBridge.buildServices(InternalServices.builder(), options)

    assertThat(services.executorService).isNotSameInstanceAs(closed)
    services.executorService.close(0)
  }

  @Test
  fun `servicesOf reuses the internal services on the options`() {
    val executor = mock<ISentryExecutorService>()
    val cache = mock<IEnvelopeCache>()
    val options =
      SentryOptions().apply {
        executorService = executor
        setEnvelopeDiskCache(cache)
      }

    val services = LegacyOptionsBridge.servicesOf(options)

    assertThat(services.executorService).isSameInstanceAs(executor)
    assertThat(services.envelopeDiskCache).isSameInstanceAs(cache)
  }
}
