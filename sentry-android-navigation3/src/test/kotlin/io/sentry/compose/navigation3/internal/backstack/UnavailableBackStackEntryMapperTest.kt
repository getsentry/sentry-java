package io.sentry.compose.navigation3.internal.backstack

import com.google.common.truth.Truth.assertThat
import io.sentry.ILogger
import io.sentry.SentryLevel
import io.sentry.compose.navigation3.internal.contract.UnknownEntryReason
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.verifyNoMoreInteractions

class UnavailableBackStackEntryMapperTest {

  private data object Home

  private data class Detail(val id: String)

  private val logger = mock<ILogger>()
  private val mapper = UnavailableBackStackEntryMapper(logger = { logger })

  // map()

  @Test
  fun `map() - returns null for every back stack entry`() {
    val mapped = listOf(Home, Detail("1"), Home).map(mapper::map)

    assertThat(mapped).containsExactly(null, null, null)
  }

  @Test
  fun `map() - logs a warning once per back stack entry type`() {
    repeat(3) {
      mapper.map(Home)
      mapper.map(Detail("$it"))
    }

    verify(logger, times(1)).log(eq(SentryLevel.WARNING), any<String>(), eq(Home::class.java.name))
    verify(logger, times(1))
      .log(eq(SentryLevel.WARNING), any<String>(), eq(Detail::class.java.name))
    verifyNoMoreInteractions(logger)
  }

  // unknownEntryReason()

  @Test
  fun `unknownEntryReason() - returns the kotlinx serialization version reason for an entry passed to map()`() {
    mapper.map(Home)

    val reason = mapper.unknownEntryReason(Home)

    assertThat(reason).isEqualTo(UnknownEntryReason.KOTLINX_SERIALIZATION_VERSION)
  }

  @Test
  fun `unknownEntryReason() - returns a type's reason for another entry of that type`() {
    mapper.map(Detail("1"))

    val reason = mapper.unknownEntryReason(Detail("2"))

    assertThat(reason).isEqualTo(UnknownEntryReason.KOTLINX_SERIALIZATION_VERSION)
  }

  @Test
  fun `unknownEntryReason() - returns null for an entry type the mapper hasn't been asked to map`() {
    mapper.map(Home)

    val reason = mapper.unknownEntryReason(Detail("1"))

    assertThat(reason).isNull()
  }

  @Test
  fun `unknownEntryReason() - doesn't count as a request to map the entry's type`() {
    mapper.unknownEntryReason(Home)

    val reason = mapper.unknownEntryReason(Home)

    assertThat(reason).isNull()
    verifyNoInteractions(logger)
  }
}
