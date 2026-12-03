package io.sentry.internal

import com.google.common.truth.Truth.assertThat
import io.sentry.ISentryExecutorService
import io.sentry.ISerializer
import io.sentry.SentryOptions
import io.sentry.cache.EnvelopeCache
import io.sentry.cache.IEnvelopeCache
import io.sentry.transport.NoOpEnvelopeCache
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFailsWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class SentryRuntimeTest {

  @Test
  fun `build creates a disk cache when a cache dir is set`() {
    val options =
      SentryOptions().apply { cacheDirPath = Files.createTempDirectory("sentry").toString() }

    val runtime = SentryRuntime.builder().build(options)

    assertThat(runtime.envelopeDiskCache).isInstanceOf(EnvelopeCache::class.java)
  }

  @Test
  fun `build uses a no-op disk cache without a cache dir`() {
    val runtime = SentryRuntime.builder().build(SentryOptions())

    assertThat(runtime.envelopeDiskCache).isSameInstanceAs(NoOpEnvelopeCache.getInstance())
  }

  @Test
  fun `the serializer is created on first use, not when it's read`() {
    var created = 0
    val runtime =
      SentryRuntime.builder()
        .lazySerializer {
          created++
          mock<ISerializer>()
        }
        .buildForTest()

    val serializer = runtime.serializer
    assertThat(created).isEqualTo(0)

    serializer.serialize(mapOf<String, Any>("a" to 1))
    serializer.serialize(mapOf<String, Any>("b" to 2))
    assertThat(created).isEqualTo(1)
  }

  @Test
  fun `a test runtime fails on an internal service the test didn't set`() {
    val runtime = SentryRuntime.builder().envelopeDiskCache(mock()).buildForTest()

    val error = assertFailsWith<IllegalStateException> { runtime.executorService }
    assertThat(error).hasMessageThat().contains("executorService")
  }

  @Test
  fun `a cache set through the options setter wins over the platform's`() {
    val customerCache = mock<IEnvelopeCache>()
    val options = SentryOptions().apply { setEnvelopeDiskCache(customerCache) }

    val runtime =
      LegacyOptionsBridge.buildRuntime(
        SentryRuntime.builder().envelopeDiskCache(mock()),
        options,
      )

    assertThat(runtime.envelopeDiskCache).isSameInstanceAs(customerCache)
  }

  @Test
  fun `the options getters see the runtime's internal services`() {
    val platformCache = mock<IEnvelopeCache>()
    val options = SentryOptions()

    val runtime =
      LegacyOptionsBridge.buildRuntime(
        SentryRuntime.builder().envelopeDiskCache(platformCache),
        options,
      )

    assertThat(options.envelopeDiskCache).isSameInstanceAs(platformCache)
    assertThat(options.executorService).isSameInstanceAs(runtime.executorService)
  }

  @Test
  fun `a closed executor from a previous init is replaced`() {
    val closed = mock<ISentryExecutorService>()
    whenever(closed.isClosed).thenReturn(true)
    val options = SentryOptions().apply { executorService = closed }

    val runtime = LegacyOptionsBridge.buildRuntime(SentryRuntime.builder(), options)

    assertThat(runtime.executorService).isNotSameInstanceAs(closed)
    runtime.executorService.close(0)
  }

  @Test
  fun `runtimeOf reuses the internal services on the options`() {
    val executor = mock<ISentryExecutorService>()
    val cache = mock<IEnvelopeCache>()
    val options =
      SentryOptions().apply {
        executorService = executor
        setEnvelopeDiskCache(cache)
      }

    val runtime = LegacyOptionsBridge.runtimeOf(options)

    assertThat(runtime.executorService).isSameInstanceAs(executor)
    assertThat(runtime.envelopeDiskCache).isSameInstanceAs(cache)
  }
}
