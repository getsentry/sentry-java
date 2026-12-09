package io.sentry.compose.navigation3.internal.backstack.kotlinx

import com.google.common.truth.Truth.assertThat
import io.sentry.compose.navigation3.internal.backstack.kotlinx.KotlinxPropertiesEncoder.SensitiveKeyFilter
import io.sentry.compose.navigation3.internal.common.ArgumentBudget
import io.sentry.compose.navigation3.internal.common.ArgumentProtocolException
import io.sentry.compose.navigation3.internal.common.DropArgumentsException
import io.sentry.compose.navigation3.internal.common.TreeArgumentSink
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason
import io.sentry.util.UrlUtils.SENSITIVE_DATA_SUBSTITUTE
import kotlin.test.assertFailsWith
import org.junit.Test

class SensitiveKeyFilterTest {

  private val sink = TreeArgumentSink(ArgumentBudget())
  private val filter = SensitiveKeyFilter(sink)

  // Keys, values, maps, and lists under non-sensitive keys

  @Test
  fun `passes keys, scalars, maps, and lists under non-sensitive keys to the sink`() {
    filter.key("query")
    filter.scalar("shoes")
    filter.key("filters")
    filter.beginMap()
    filter.key("brands")
    filter.beginList()
    filter.scalar("a")
    filter.end()
    filter.end()

    val arguments = sink.argumentsOrThrow()

    assertThat(arguments)
      .isEqualTo(mapOf("query" to "shoes", "filters" to mapOf("brands" to listOf("a"))))
  }

  // Next value sensitivity

  @Test
  fun `isNextValueSensitive - is true after a sensitive key`() {
    filter.key("authToken")

    assertThat(filter.isNextValueSensitive).isTrue()
  }

  @Test
  fun `isNextValueSensitive - is false after a non-sensitive key`() {
    filter.key("query")

    assertThat(filter.isNextValueSensitive).isFalse()
  }

  @Test
  fun `isNextValueSensitive - is false once the sensitive key's value is written`() {
    filter.key("authToken")
    filter.scalar("secret")

    assertThat(filter.isNextValueSensitive).isFalse()
  }

  // Scalars

  @Test
  fun `scalar() - writes the substitute in place of a scalar under a sensitive key`() {
    filter.key("password")
    filter.scalar("hunter2")

    val arguments = sink.argumentsOrThrow()

    assertThat(arguments).isEqualTo(mapOf("password" to SENSITIVE_DATA_SUBSTITUTE))
  }

  @Test
  fun `scalar() - writes a scalar under a non-sensitive key that follows a sensitive key`() {
    filter.key("password")
    filter.scalar("hunter2")
    filter.key("page")
    filter.scalar(2)

    val arguments = sink.argumentsOrThrow()

    assertThat(arguments).isEqualTo(mapOf("password" to SENSITIVE_DATA_SUBSTITUTE, "page" to 2))
  }

  @Test
  fun `scalar() - writes list elements under a non-sensitive key, even if they look like sensitive keys`() {
    filter.key("tags")
    filter.beginList()
    filter.scalar("password")
    filter.scalar("token")
    filter.end()

    val arguments = sink.argumentsOrThrow()

    assertThat(arguments).isEqualTo(mapOf("tags" to listOf("password", "token")))
  }

  @Test
  fun `scalar() - writes the substitute under the sensitive keys of maps in a list`() {
    filter.key("rows")
    filter.beginList()
    filter.beginMap()
    filter.key("jwt")
    filter.scalar("t-1")
    filter.key("note")
    filter.scalar("visible")
    filter.end()
    filter.scalar("plain")
    filter.end()

    val arguments = sink.argumentsOrThrow()

    assertThat(arguments)
      .isEqualTo(
        mapOf(
          "rows" to listOf(mapOf("jwt" to SENSITIVE_DATA_SUBSTITUTE, "note" to "visible"), "plain"),
        ),
      )
  }

  @Test
  fun `beginMap() - throws without writing when a map starts under a sensitive key`() {
    filter.key("credentials")

    assertFailsWith<ArgumentProtocolException> { filter.beginMap() }
    sink.scalar(null)

    assertThat(sink.argumentsOrThrow()).isEqualTo(mapOf("credentials" to null))
  }

  @Test
  fun `beginList() - throws without writing when a list starts under a sensitive key`() {
    filter.key("refreshTokens")

    assertFailsWith<ArgumentProtocolException> { filter.beginList() }
    sink.scalar(null)

    assertThat(sink.argumentsOrThrow()).isEqualTo(mapOf("refreshTokens" to null))
  }

  @Test
  fun `beginMap() - writes a map under a non-sensitive key that follows a filtered scalar`() {
    filter.key("password")
    filter.scalar("hunter2")
    filter.key("filters")
    filter.beginMap()
    filter.key("color")
    filter.scalar("red")
    filter.end()

    val arguments = sink.argumentsOrThrow()

    assertThat(arguments)
      .isEqualTo(
        mapOf("password" to SENSITIVE_DATA_SUBSTITUTE, "filters" to mapOf("color" to "red")),
      )
  }

  // Rejected limits

  @Test
  fun `reject() - rejects the limit on the sink`() {
    val drop =
      assertFailsWith<DropArgumentsException> {
        filter.reject(
          ArgumentDropReason.INVALID_STRUCTURE,
          DropArgumentsException.STRUCTURE_WARNING,
        )
      }

    assertThat(drop.reason).isEqualTo(ArgumentDropReason.INVALID_STRUCTURE)
    assertThat(assertFailsWith<DropArgumentsException> { sink.checkNotDropped() })
      .isSameInstanceAs(drop)
  }

  // Recorded drop

  @Test
  fun `checkNotDropped() - doesn't throw while the sink has no drop`() {
    filter.key("query")
    filter.scalar("shoes")

    filter.checkNotDropped()
  }

  @Test
  fun `checkNotDropped() - throws the sink's drop`() {
    val drop =
      assertFailsWith<DropArgumentsException> {
        sink.reject(ArgumentDropReason.INVALID_STRUCTURE, DropArgumentsException.STRUCTURE_WARNING)
      }

    val thrown = assertFailsWith<DropArgumentsException> { filter.checkNotDropped() }

    assertThat(thrown).isSameInstanceAs(drop)
  }
}
