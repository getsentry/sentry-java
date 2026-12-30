package io.sentry.vendor.otel.sql

import com.google.common.truth.Truth.assertThat
import kotlin.test.Test
import kotlin.test.assertFailsWith
import org.mockito.Mockito
import org.mockito.kotlin.any

/** The boundary to the generated lexer: a grammar failure fails closed, an [Error] does not. */
class OtelSqlSanitizerTest {

  @Test
  fun `runtime exception from the grammar gives no text, summary or stored procedure`() {
    Mockito.mockStatic(AutoSqlSanitizer::class.java).use { lexer ->
      lexer
        .`when`<Any> { AutoSqlSanitizer.sanitize(any(), any()) }
        .thenThrow(IllegalStateException("lexer bug"))

      val query = OtelSqlSanitizer.sanitize("SELECT 'Zq9xK7'", SqlDialect.UNKNOWN)

      assertThat(listOf(query.queryText, query.querySummary, query.storedProcedureName))
        .containsExactly(null, null, null)
    }
  }

  @Test
  fun `error from the grammar propagates`() {
    Mockito.mockStatic(AutoSqlSanitizer::class.java).use { lexer ->
      lexer.`when`<Any> { AutoSqlSanitizer.sanitize(any(), any()) }.thenThrow(StackOverflowError())

      assertFailsWith<StackOverflowError> {
        OtelSqlSanitizer.sanitize("SELECT 1", SqlDialect.UNKNOWN)
      }
    }
  }
}
