package io.sentry.asyncprofiler

import com.google.common.truth.Truth.assertThat
import io.sentry.ProfileLifecycle
import io.sentry.Sentry
import io.sentry.SentryOptions
import io.sentry.test.MockSentryServer
import io.sentry.test.initForTest
import io.sentry.test.profileChunk
import io.sentry.test.transaction
import kotlin.test.AfterTest
import kotlin.test.Test

/** Profiles a transaction with the async profiler and sends both over the real HTTP transport. */
class ContinuousProfilerEndToEndTest {
  private val server = MockSentryServer()

  @AfterTest
  fun teardown() {
    Sentry.close()
    server.close()
  }

  @Test
  fun `a transaction starts a profile whose chunk reaches Sentry`() {
    initForTest { configure(it) }

    assertProfileChunkReachesSentry()
  }

  @Test
  fun `a profile chunk reaches Sentry after re-init with the same options`() {
    val options = SentryOptions().also { configure(it) }
    initForTest(options)
    Sentry.close()
    initForTest(options)

    assertProfileChunkReachesSentry()
  }

  private fun configure(options: SentryOptions) {
    options.dsn = server.dsn
    options.tracesSampleRate = 1.0
    options.profileSessionSampleRate = 1.0
    options.profileLifecycle = ProfileLifecycle.TRACE
    // The profiler rejects a traces path with a dot anywhere in it, which the module's absolute
    // path can have.
    options.profilingTracesDirPath =
      "${System.getProperty("java.io.tmpdir")}/sentry-profiler-end-to-end-test"
  }

  private fun assertProfileChunkReachesSentry() {
    val transaction = Sentry.startTransaction("transaction name", "op")
    val span = transaction.startChild("child")
    Thread.sleep(100)
    span.finish()
    transaction.finish()

    val sent =
      server.awaitEnvelope { it.transaction()?.transaction == "transaction name" }.transaction()!!
    val profilerId = sent.contexts.profile?.profilerId
    assertThat(profilerId).isNotNull()
    server.awaitEnvelope(timeoutMillis = 30_000) { it.profileChunk()?.profilerId == profilerId }
  }
}
