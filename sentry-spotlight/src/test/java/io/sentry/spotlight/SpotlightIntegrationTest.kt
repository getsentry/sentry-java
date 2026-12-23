package io.sentry.spotlight

import com.google.common.truth.Truth.assertThat
import com.sun.net.httpserver.HttpServer
import io.sentry.IScopes
import io.sentry.SentryEnvelope
import io.sentry.SentryEvent
import io.sentry.SentryOptions
import io.sentry.SentryOptions.BeforeEnvelopeCallback
import io.sentry.util.SpotlightPlatformTestManipulator
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.mockito.kotlin.mock

class SpotlightIntegrationTest {
  @Test
  fun `Integration does not register before-envelope callback when disabled`() {
    val options = SentryOptions().apply { isEnableSpotlight = false }

    val spotlight = SpotlightIntegration()
    spotlight.register(mock<IScopes>(), options)

    assertNull(options.beforeEnvelopeCallback)
  }

  @Test
  fun `Integration does not register before-envelope callback when before-envelope is already set`() {
    val envelopeCallback = mock<BeforeEnvelopeCallback>()
    val options =
      SentryOptions().apply {
        isEnableSpotlight = true
        beforeEnvelopeCallback = envelopeCallback
      }

    val spotlight = SpotlightIntegration()
    spotlight.register(mock<IScopes>(), options)

    assertEquals(envelopeCallback, options.beforeEnvelopeCallback)
  }

  @Test
  fun `Integration does register and un-register before-envelope callback`() {
    val options = SentryOptions().apply { isEnableSpotlight = true }

    val spotlight = SpotlightIntegration()
    spotlight.register(mock<IScopes>(), options)

    assertEquals(options.beforeEnvelopeCallback, spotlight)
    spotlight.close()
    assertNull(options.beforeEnvelopeCallback)
  }

  @Test
  fun `spotlight connection url falls back to platform defaults`() {
    val spotlight = SpotlightIntegration()

    SpotlightPlatformTestManipulator.pretendIsAndroid(true)
    assertEquals("http://10.0.2.2:8969/stream", spotlight.spotlightConnectionUrl)

    SpotlightPlatformTestManipulator.pretendIsAndroid(false)
    assertEquals("http://localhost:8969/stream", spotlight.spotlightConnectionUrl)
  }

  @Test
  fun `respects spotlight connection url set via options`() {
    val options =
      SentryOptions().apply {
        isEnableSpotlight = true
        spotlightConnectionUrl = "http://example.com:1234/stream"
      }

    val spotlight = SpotlightIntegration()
    spotlight.register(mock<IScopes>(), options)

    assertEquals("http://example.com:1234/stream", spotlight.spotlightConnectionUrl)
  }

  @Test
  fun `close sends pending envelopes`() {
    val received = AtomicInteger()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { exchange ->
      Thread.sleep(100)
      received.incrementAndGet()
      exchange.sendResponseHeaders(200, -1)
      exchange.close()
    }
    server.start()

    try {
      val spotlight = registerSpotlight("http://127.0.0.1:${server.address.port}/stream")
      repeat(3) { spotlight.execute(createEnvelope(), null) }
      spotlight.close()
    } finally {
      server.stop(0)
    }

    assertThat(received.get()).isEqualTo(3)
  }

  @Test
  fun `writes only the first failure to stderr when debug is off`() {
    val originalErr = System.err
    val err = ByteArrayOutputStream()
    System.setErr(PrintStream(err, true))

    try {
      val spotlight = registerSpotlight("http://127.0.0.1:1/stream")
      repeat(3) { spotlight.execute(createEnvelope(), null) }
      spotlight.close()
    } finally {
      System.setErr(originalErr)
    }

    assertThat(err.toString().trim().lines()).hasSize(1)
    assertThat(err.toString())
      .startsWith("[Sentry] Failed to send an envelope to Spotlight at http://127.0.0.1:1/stream: ")
  }

  private fun registerSpotlight(url: String): SpotlightIntegration {
    val options =
      SentryOptions().apply {
        isEnableSpotlight = true
        spotlightConnectionUrl = url
      }
    return SpotlightIntegration().apply { register(mock<IScopes>(), options) }
  }

  private fun createEnvelope(): SentryEnvelope =
    SentryEnvelope.from(SentryOptions().serializer, SentryEvent(), null)
}
