package io.sentry.compose.navigation3.internal.lifecycle

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class TraceNameTest {

  @Test
  fun `traceName - starts with the receiver's debug name`() {
    val traced = Traced()

    val traceName = traced.traceName

    assertThat(traceName).startsWith("Traced@")
  }

  @Test
  fun `traceName - stays the same for one instance`() {
    val traced = Traced()

    assertThat(traced.traceName).isEqualTo(traced.traceName)
  }

  @Test
  fun `traceName - differs between two instances of the same class`() {
    val first = Traced()
    val second = Traced()

    assertThat(first.traceName).isNotEqualTo(second.traceName)
  }

  private class Traced
}
