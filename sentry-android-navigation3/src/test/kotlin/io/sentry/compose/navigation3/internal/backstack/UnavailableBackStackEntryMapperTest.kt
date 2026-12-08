package io.sentry.compose.navigation3.internal.backstack

import com.google.common.truth.Truth.assertThat
import io.sentry.ILogger
import io.sentry.SentryLevel
import io.sentry.compose.navigation3.UnknownEntryException
import io.sentry.compose.navigation3.internal.contract.UnknownEntryReason
import kotlin.test.assertFailsWith
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions

class UnavailableBackStackEntryMapperTest {

  private data object Home

  private data class Detail(val id: String)

  private val logger = mock<ILogger>()
  private val mapper = UnavailableBackStackEntryMapper(logger = { logger })

  @Test
  fun `map() - throws the kotlinx serialization version reason for every back stack entry`() {
    val reasons =
      listOf(Home, Detail("1"), Home).map { entry ->
        assertFailsWith<UnknownEntryException> { mapper.map(entry) }.reason
      }

    assertThat(reasons)
      .containsExactly(
        UnknownEntryReason.KOTLINX_SERIALIZATION_VERSION,
        UnknownEntryReason.KOTLINX_SERIALIZATION_VERSION,
        UnknownEntryReason.KOTLINX_SERIALIZATION_VERSION,
      )
  }

  @Test
  fun `map() - logs a warning once per back stack entry type`() {
    repeat(3) {
      assertFailsWith<UnknownEntryException> { mapper.map(Home) }
      assertFailsWith<UnknownEntryException> { mapper.map(Detail("$it")) }
    }

    verify(logger, times(1)).log(eq(SentryLevel.WARNING), any<String>(), eq(Home::class.java.name))
    verify(logger, times(1))
      .log(eq(SentryLevel.WARNING), any<String>(), eq(Detail::class.java.name))
    verifyNoMoreInteractions(logger)
  }
}
