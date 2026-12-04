package io.sentry.compose.navigation3.internal.common

import com.google.common.truth.Truth.assertThat
import io.sentry.compose.navigation3.internal.contract.ArgumentConstraints.MAX_ARGUMENT_CHARACTERS
import io.sentry.compose.navigation3.internal.contract.ArgumentConstraints.MAX_ARGUMENT_DEPTH
import io.sentry.compose.navigation3.internal.contract.ArgumentConstraints.MAX_ARGUMENT_VALUES
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason
import io.sentry.util.UrlUtils
import kotlin.test.assertFailsWith
import org.junit.Test

class TreeArgumentSinkTest {

  private val sink = TreeArgumentSink(ArgumentBudget())

  private val characterLimitDrop =
    ArgumentDropReason.CHARACTER_LIMIT to DropArgumentsException.MAX_CHARACTER_WARNING
  private val duplicateKeyDrop =
    ArgumentDropReason.DUPLICATE_KEY to DropArgumentsException.DUPLICATE_KEY_WARNING
  private val maxCountDrop =
    ArgumentDropReason.MAX_COUNT to DropArgumentsException.MAX_COUNT_WARNING
  private val structureDrop =
    ArgumentDropReason.INVALID_STRUCTURE to DropArgumentsException.STRUCTURE_WARNING

  private val DropArgumentsException.signal: Pair<ArgumentDropReason?, String?>
    get() = reason to warning

  private companion object {
    const val SUBSTITUTE = UrlUtils.SENSITIVE_DATA_SUBSTITUTE
  }

  // Building the tree

  @Test
  fun `argumentsOrThrow() - returns the arguments written as maps and lists`() {
    sink.key("id")
    sink.scalar("123")
    sink.key("filters")
    sink.beginMap()
    sink.key("tags")
    sink.beginList()
    sink.scalar("a")
    sink.scalar(true)
    sink.end()
    sink.key("limit")
    sink.scalar(null)
    sink.end()
    sink.key("page")
    sink.scalar(2)

    val arguments = sink.argumentsOrThrow()

    assertThat(arguments)
      .isEqualTo(
        mapOf(
          "id" to "123",
          "filters" to mapOf("tags" to listOf("a", true), "limit" to null),
          "page" to 2,
        ),
      )
  }

  @Test
  fun `argumentsOrThrow() - keeps arguments in the order they were written`() {
    sink.key("b")
    sink.scalar(1)
    sink.key("a")
    sink.scalar(2)

    val arguments = sink.argumentsOrThrow()

    assertThat(arguments.keys).containsExactly("b", "a").inOrder()
  }

  @Test
  fun `argumentsOrThrow() - returns an empty map when nothing was written`() {
    val arguments = sink.argumentsOrThrow()

    assertThat(arguments).isEmpty()
  }

  // Scalars

  @Test
  fun `scalar() - records CharSequence and Char values as Strings`() {
    sink.key("text")
    sink.scalar(StringBuilder("hello"))
    sink.key("char")
    sink.scalar('x')

    val arguments = sink.argumentsOrThrow()

    assertThat(arguments).isEqualTo(mapOf("text" to "hello", "char" to "x"))
    assertThat(arguments["text"]).isInstanceOf(String::class.java)
    assertThat(arguments["char"]).isInstanceOf(String::class.java)
  }

  @Test
  fun `scalar() - spends one value`() {
    val limitedSink = TreeArgumentSink(budgetWithValuesRemaining(0))
    limitedSink.key("id")

    val drop = assertFailsWith<DropArgumentsException> { limitedSink.scalar(1) }

    assertThat(drop.signal).isEqualTo(maxCountDrop)
  }

  @Test
  fun `scalar() - spends characters for a CharSequence value`() {
    val limitedSink = TreeArgumentSink(budgetWithCharactersRemaining(1))
    limitedSink.key("")

    val drop = assertFailsWith<DropArgumentsException> { limitedSink.scalar(StringBuilder("ab")) }

    assertThat(drop.signal).isEqualTo(characterLimitDrop)
  }

  @Test
  fun `scalar() - spends characters for a Char value`() {
    val limitedSink = TreeArgumentSink(budgetWithCharactersRemaining(0))
    limitedSink.key("")

    val drop = assertFailsWith<DropArgumentsException> { limitedSink.scalar('x') }

    assertThat(drop.signal).isEqualTo(characterLimitDrop)
  }

  @Test
  fun `scalar() - records non-finite Double and Float values as strings`() {
    sink.key("double")
    sink.scalar(Double.NEGATIVE_INFINITY)
    sink.key("float")
    sink.scalar(Float.NaN)

    val arguments = sink.argumentsOrThrow()

    assertThat(arguments).isEqualTo(mapOf("double" to "-Infinity", "float" to "NaN"))
  }

  @Test
  fun `scalar() - spends characters for a non-finite number string`() {
    val limitedSink = TreeArgumentSink(budgetWithCharactersRemaining("NaN".length - 1))
    limitedSink.key("")

    val drop = assertFailsWith<DropArgumentsException> { limitedSink.scalar(Double.NaN) }

    assertThat(drop.signal).isEqualTo(characterLimitDrop)
  }

  @Test
  fun `scalar() - doesn't spend characters for a finite number`() {
    val limitedSink = TreeArgumentSink(budgetWithCharactersRemaining(0))
    limitedSink.key("")

    limitedSink.scalar(123.456)

    assertThat(limitedSink.argumentsOrThrow()).isEqualTo(mapOf("" to 123.456))
  }

  @Test
  fun `scalar() - doesn't spend characters for a boolean or null`() {
    val limitedSink = TreeArgumentSink(budgetWithCharactersRemaining(0))
    limitedSink.key("")
    limitedSink.beginList()

    limitedSink.scalar(true)
    limitedSink.scalar(null)
    limitedSink.end()

    assertThat(limitedSink.argumentsOrThrow()).isEqualTo(mapOf("" to listOf(true, null)))
  }

  @Test
  fun `scalar() - throws ArgumentProtocolException for an unsupported type`() {
    sink.key("opaque")

    assertFailsWith<ArgumentProtocolException> { sink.scalar(Any()) }
  }

  @Test
  fun `scalar() - throws ArgumentProtocolException for a map value written without a key`() {
    assertFailsWith<ArgumentProtocolException> { sink.scalar(1) }
  }

  // Incomplete writes

  @Test
  fun `key() - throws ArgumentProtocolException in a list`() {
    sink.key("list")
    sink.beginList()

    assertFailsWith<ArgumentProtocolException> { sink.key("id") }
  }

  @Test
  fun `key() - throws ArgumentProtocolException when the previous key has no value`() {
    sink.key("first")

    assertFailsWith<ArgumentProtocolException> { sink.key("second") }
  }

  @Test
  fun `argumentsOrThrow() - throws ArgumentProtocolException while a map or list is open`() {
    sink.key("list")
    sink.beginList()
    sink.scalar(1)

    assertFailsWith<ArgumentProtocolException> { sink.argumentsOrThrow() }
  }

  @Test
  fun `argumentsOrThrow() - throws ArgumentProtocolException when the last key has no value`() {
    sink.key("id")

    assertFailsWith<ArgumentProtocolException> { sink.argumentsOrThrow() }
  }

  // Computed scalars

  @Test
  fun `computedScalar() - writes the computed value as scalar() would`() {
    sink.key("text")
    sink.computedScalar { StringBuilder("hello") }
    sink.key("page")
    sink.computedScalar { 2 }

    val arguments = sink.argumentsOrThrow()

    assertThat(arguments).isEqualTo(mapOf("text" to "hello", "page" to 2))
    assertThat(arguments["text"]).isInstanceOf(String::class.java)
  }

  @Test
  fun `computedScalar() - spends characters for computed text`() {
    val limitedSink = TreeArgumentSink(budgetWithCharactersRemaining(1))
    limitedSink.key("")

    val drop = assertFailsWith<DropArgumentsException> { limitedSink.computedScalar { "ab" } }

    assertThat(drop.signal).isEqualTo(characterLimitDrop)
  }

  @Test
  fun `computedScalar() - drops the arguments without computing the value when the value budget is spent`() {
    val limitedSink = TreeArgumentSink(budgetWithValuesRemaining(0))
    limitedSink.key("a")
    var computations = 0

    val drop =
      assertFailsWith<DropArgumentsException> { limitedSink.computedScalar { computations++ } }

    assertThat(drop.signal).isEqualTo(maxCountDrop)
    assertThat(computations).isEqualTo(0)
  }

  @Test
  fun `computedScalar() - drops the arguments for invalid structure without computing a value nested too deeply`() {
    sink.key("nested")
    openLists(MAX_ARGUMENT_DEPTH)
    var computations = 0

    val drop = assertFailsWith<DropArgumentsException> { sink.computedScalar { computations++ } }

    assertThat(drop.signal).isEqualTo(structureDrop)
    assertThat(computations).isEqualTo(0)
  }

  @Test
  fun `computedScalar() - rethrows an earlier drop without computing the value`() {
    val drop = exhaustValues()
    var computations = 0

    val thrown = assertFailsWith<DropArgumentsException> { sink.computedScalar { computations++ } }

    assertThat(thrown).isSameInstanceAs(drop)
    assertThat(computations).isEqualTo(0)
  }

  // Keys

  @Test
  fun `key() - spends the characters of the key`() {
    val limitedSink = TreeArgumentSink(budgetWithCharactersRemaining(1))

    val drop = assertFailsWith<DropArgumentsException> { limitedSink.key("ab") }

    assertThat(drop.signal).isEqualTo(characterLimitDrop)
  }

  @Test
  fun `key() - doesn't spend a value`() {
    val limitedSink = TreeArgumentSink(budgetWithValuesRemaining(0))

    limitedSink.key("a")

    val drop = assertFailsWith<DropArgumentsException> { limitedSink.scalar(1) }
    assertThat(drop.signal).isEqualTo(maxCountDrop)
  }

  // Duplicate keys

  @Test
  fun `key() - drops the arguments for a key already in its map before its value is written`() {
    sink.key("id")
    sink.scalar(1)

    val drop = assertFailsWith<DropArgumentsException> { sink.key("id") }

    assertThat(drop.signal).isEqualTo(duplicateKeyDrop)
  }

  @Test
  fun `key() - drops the arguments for a key already in its map with the warning describeDuplicate returns`() {
    sink.key("id")
    sink.scalar(1)

    val drop = assertFailsWith<DropArgumentsException> { sink.key("id") { "described" } }

    assertThat(drop.signal).isEqualTo(ArgumentDropReason.DUPLICATE_KEY to "described")
  }

  @Test
  fun `key() - doesn't describe a key that isn't already in its map`() {
    sink.key("id") { error("described a unique key") }

    sink.scalar(1)

    assertThat(sink.argumentsOrThrow()).isEqualTo(mapOf("id" to 1))
  }

  @Test
  fun `key() - drops the arguments for a duplicate key, not the value limit, with no values left`() {
    val limitedSink = TreeArgumentSink(budgetWithValuesRemaining(1))
    limitedSink.key("id")
    limitedSink.scalar(1)

    val drop = assertFailsWith<DropArgumentsException> { limitedSink.key("id") }

    assertThat(drop.signal).isEqualTo(duplicateKeyDrop)
  }

  @Test
  fun `the same key in a nested map and its parent map is written to both`() {
    sink.key("id")
    sink.beginMap()
    sink.key("id")
    sink.scalar(1)
    sink.end()

    val arguments = sink.argumentsOrThrow()

    assertThat(arguments).isEqualTo(mapOf("id" to mapOf("id" to 1)))
  }

  @Test
  fun `the same key in sibling maps is written to both`() {
    sink.key("first")
    sink.beginMap()
    sink.key("id")
    sink.scalar(1)
    sink.end()
    sink.key("second")
    sink.beginMap()
    sink.key("id")
    sink.scalar(2)
    sink.end()

    val arguments = sink.argumentsOrThrow()

    assertThat(arguments)
      .isEqualTo(mapOf("first" to mapOf("id" to 1), "second" to mapOf("id" to 2)))
  }

  @Test
  fun `key() - drops the arguments for a duplicate substitute key, even when both values are the substitute`() {
    sink.key(SUBSTITUTE)
    sink.scalar(SUBSTITUTE)

    val drop = assertFailsWith<DropArgumentsException> { sink.key(SUBSTITUTE) }

    assertThat(drop.signal).isEqualTo(duplicateKeyDrop)
  }

  @Test
  fun `another key holding the substitute drops the arguments for a duplicate key`() {
    sink.key("token")
    sink.scalar(SUBSTITUTE)

    val drop = assertFailsWith<DropArgumentsException> { sink.key("token") }

    assertThat(drop.signal).isEqualTo(duplicateKeyDrop)
  }

  // Containers

  @Test
  fun `beginMap() - spends one value`() {
    val limitedSink = TreeArgumentSink(budgetWithValuesRemaining(0))
    limitedSink.key("map")

    val drop = assertFailsWith<DropArgumentsException> { limitedSink.beginMap() }

    assertThat(drop.signal).isEqualTo(maxCountDrop)
  }

  @Test
  fun `beginList() - spends one value`() {
    val limitedSink = TreeArgumentSink(budgetWithValuesRemaining(0))
    limitedSink.key("list")

    val drop = assertFailsWith<DropArgumentsException> { limitedSink.beginList() }

    assertThat(drop.signal).isEqualTo(maxCountDrop)
  }

  @Test
  fun `the root map doesn't spend a value`() {
    val limitedSink = TreeArgumentSink(budgetWithValuesRemaining(1))
    limitedSink.key("id")

    limitedSink.scalar(1)

    assertThat(limitedSink.argumentsOrThrow()).isEqualTo(mapOf("id" to 1))
  }

  @Test
  fun `end() - throws ArgumentProtocolException when no map or list is open`() {
    assertFailsWith<ArgumentProtocolException> { sink.end() }
  }

  @Test
  fun `end() - throws ArgumentProtocolException after every opened map and list was ended`() {
    sink.key("list")
    sink.beginList()
    sink.end()

    assertFailsWith<ArgumentProtocolException> { sink.end() }
  }

  // Depth

  @Test
  fun `a scalar at the maximum depth is written`() {
    sink.key("nested")
    openLists(MAX_ARGUMENT_DEPTH - 1)

    sink.scalar("leaf")
    repeat(MAX_ARGUMENT_DEPTH - 1) { sink.end() }

    assertThat(sink.argumentsOrThrow())
      .isEqualTo(mapOf("nested" to nestedInLists(MAX_ARGUMENT_DEPTH - 1, "leaf")))
  }

  @Test
  fun `a scalar past the maximum depth drops the arguments for invalid structure`() {
    sink.key("nested")
    openLists(MAX_ARGUMENT_DEPTH)

    val drop = assertFailsWith<DropArgumentsException> { sink.scalar("leaf") }

    assertThat(drop.signal).isEqualTo(structureDrop)
  }

  @Test
  fun `a container at the maximum depth is written`() {
    sink.key("nested")
    openLists(MAX_ARGUMENT_DEPTH - 1)

    sink.beginMap()
    sink.end()
    repeat(MAX_ARGUMENT_DEPTH - 1) { sink.end() }

    assertThat(sink.argumentsOrThrow())
      .isEqualTo(mapOf("nested" to nestedInLists(MAX_ARGUMENT_DEPTH - 1, emptyMap<String, Any?>())))
  }

  @Test
  fun `a container past the maximum depth drops the arguments for invalid structure`() {
    sink.key("nested")
    openLists(MAX_ARGUMENT_DEPTH)

    val drop = assertFailsWith<DropArgumentsException> { sink.beginMap() }

    assertThat(drop.signal).isEqualTo(structureDrop)
  }

  @Test
  fun `depth counts only containers that are still open`() {
    sink.key("closed")
    openLists(MAX_ARGUMENT_DEPTH - 1)
    repeat(MAX_ARGUMENT_DEPTH - 1) { sink.end() }
    sink.key("nested")
    openLists(MAX_ARGUMENT_DEPTH - 1)

    sink.scalar("leaf")
    repeat(MAX_ARGUMENT_DEPTH - 1) { sink.end() }

    assertThat(sink.argumentsOrThrow()["nested"])
      .isEqualTo(nestedInLists(MAX_ARGUMENT_DEPTH - 1, "leaf"))
  }

  // Sticky failure

  @Test
  fun `every write after the arguments are dropped rethrows the same DropArgumentsException`() {
    val drop = exhaustValues()

    assertThat(assertFailsWith<DropArgumentsException> { sink.key("a") }).isSameInstanceAs(drop)
    assertThat(assertFailsWith<DropArgumentsException> { sink.scalar(1) }).isSameInstanceAs(drop)
    assertThat(assertFailsWith<DropArgumentsException> { sink.beginMap() }).isSameInstanceAs(drop)
    assertThat(assertFailsWith<DropArgumentsException> { sink.beginList() }).isSameInstanceAs(drop)
    assertThat(assertFailsWith<DropArgumentsException> { sink.end() }).isSameInstanceAs(drop)
  }

  @Test
  fun `argumentsOrThrow() - rethrows the DropArgumentsException a source caught and swallowed`() {
    val caught = exhaustValues()

    val drop = assertFailsWith<DropArgumentsException> { sink.argumentsOrThrow() }

    assertThat(drop).isSameInstanceAs(caught)
  }

  // Recorded drop

  @Test
  fun `checkNotDropped() - doesn't throw while every write is within the limits`() {
    sink.key("id")
    sink.scalar("123")

    sink.checkNotDropped()
  }

  @Test
  fun `checkNotDropped() - throws the DropArgumentsException thrown by the write that broke a limit`() {
    val drop = exhaustValues()

    assertThat(recordedDrop()).isSameInstanceAs(drop)
  }

  @Test
  fun `checkNotDropped() - throws the first DropArgumentsException after later writes throw`() {
    val drop = exhaustValues()
    assertFailsWith<DropArgumentsException> { sink.key("after") }
    assertFailsWith<DropArgumentsException> { sink.scalar("x".repeat(MAX_ARGUMENT_CHARACTERS)) }

    val recorded = recordedDrop()

    assertThat(recorded).isSameInstanceAs(drop)
  }

  @Test
  fun `checkNotDropped() - doesn't throw after a write throws for an unsupported value`() {
    sink.key("opaque")
    assertFailsWith<ArgumentProtocolException> { sink.scalar(Any()) }

    sink.checkNotDropped()
  }

  // Limits a source enforces itself

  @Test
  fun `reject() - throws DropArgumentsException with the given reason and warning`() {
    val drop = rejectStructure()

    assertThat(drop.signal).isEqualTo(structureDrop)
  }

  @Test
  fun `reject() - records the DropArgumentsException it throws as the failure`() {
    val drop = rejectStructure()

    assertThat(recordedDrop()).isSameInstanceAs(drop)
  }

  @Test
  fun `reject() - throws and keeps the earlier DropArgumentsException when a write already broke a limit`() {
    val writeDrop = exhaustValues()

    val drop = rejectStructure()

    assertThat(drop).isSameInstanceAs(writeDrop)
    assertThat(recordedDrop()).isSameInstanceAs(writeDrop)
  }

  @Test
  fun `reject() - throws and keeps the earlier DropArgumentsException when a limit was already rejected`() {
    val firstDrop = rejectStructure()

    val drop =
      assertFailsWith<DropArgumentsException> {
        sink.reject(ArgumentDropReason.MAX_COUNT, DropArgumentsException.MAX_COUNT_WARNING)
      }

    assertThat(drop).isSameInstanceAs(firstDrop)
    assertThat(recordedDrop()).isSameInstanceAs(firstDrop)
  }

  @Test
  fun `every write after a rejected limit rethrows the rejected DropArgumentsException`() {
    val drop = rejectStructure()

    assertThat(assertFailsWith<DropArgumentsException> { sink.key("a") }).isSameInstanceAs(drop)
    assertThat(assertFailsWith<DropArgumentsException> { sink.scalar(1) }).isSameInstanceAs(drop)
    assertThat(assertFailsWith<DropArgumentsException> { sink.beginMap() }).isSameInstanceAs(drop)
    assertThat(recordedDrop()).isSameInstanceAs(drop)
  }

  @Test
  fun `argumentsOrThrow() - rethrows the rejected DropArgumentsException a source caught and swallowed`() {
    sink.key("id")
    sink.scalar("123")
    val rejected = rejectStructure()

    val drop = assertFailsWith<DropArgumentsException> { sink.argumentsOrThrow() }

    assertThat(drop).isSameInstanceAs(rejected)
  }

  // Running a source

  @Test
  fun `write() - returns the arguments the source wrote`() {
    val result =
      sink.write(
        source {
          it.key("id")
          it.scalar("123")
        },
      )

    assertThat(written(result)).isEqualTo(mapOf("id" to "123"))
  }

  @Test
  fun `write() - returns the drop the source threw`() {
    val result =
      sink.write(
        source {
          it.reject(ArgumentDropReason.INVALID_STRUCTURE, DropArgumentsException.STRUCTURE_WARNING)
        },
      )

    assertThat(dropped(result).signal).isEqualTo(structureDrop)
  }

  @Test
  fun `write() - returns the first drop when the source catches it and throws another drop`() {
    var caught: DropArgumentsException? = null

    val result =
      sink.write(
        source {
          caught =
            assertFailsWith<DropArgumentsException> { writeScalars(it, MAX_ARGUMENT_VALUES + 1) }
          throw DropArgumentsException(ArgumentDropReason.MAX_COUNT, "replaced")
        },
      )

    assertThat(dropped(result)).isSameInstanceAs(caught)
  }

  @Test
  fun `write() - returns the first drop when the source catches it and throws something else`() {
    var caught: DropArgumentsException? = null

    val result =
      sink.write(
        source {
          caught =
            assertFailsWith<DropArgumentsException> { writeScalars(it, MAX_ARGUMENT_VALUES + 1) }
          throw IllegalArgumentException("replaced")
        },
      )

    assertThat(dropped(result)).isSameInstanceAs(caught)
  }

  @Test
  fun `write() - returns the first drop when the source catches it and returns`() {
    var caught: DropArgumentsException? = null

    val result =
      sink.write(
        source {
          caught =
            assertFailsWith<DropArgumentsException> { writeScalars(it, MAX_ARGUMENT_VALUES + 1) }
        },
      )

    assertThat(dropped(result)).isSameInstanceAs(caught)
  }

  @Test
  fun `write() - returns the failure the source threw without breaking a limit`() {
    val error = IllegalArgumentException("boom")

    val result = sink.write(source { throw error })

    assertThat(failed(result)).isSameInstanceAs(error)
  }

  @Test
  fun `write() - returns a failure when the source leaves a map open`() {
    val result = sink.write(source { it.beginMap() })

    assertThat(failed(result)).isInstanceOf(ArgumentProtocolException::class.java)
  }

  @Test
  fun `write() - rethrows a fatal error the source threw`() {
    val error = StackOverflowError()

    val thrown = assertFailsWith<StackOverflowError> { sink.write(source { throw error }) }

    assertThat(thrown).isSameInstanceAs(error)
  }

  // DropArgumentsException

  @Test
  fun `DropArgumentsException - has no stack trace`() {
    val drop = exhaustValues()

    assertThat(drop.stackTrace).isEmpty()
  }

  /** Returns the drop the sink recorded, which [ArgumentSink.checkNotDropped] throws. */
  private fun recordedDrop(): DropArgumentsException =
    assertFailsWith<DropArgumentsException> { sink.checkNotDropped() }

  private fun source(write: (ArgumentSink) -> Unit): ArgumentSource =
    object : ArgumentSource {
      override fun writeTo(sink: ArgumentSink) = write(sink)
    }

  private fun written(result: ArgumentWriteResult): Map<String, Any?> {
    assertThat(result).isInstanceOf(ArgumentWriteResult.Written::class.java)
    return (result as ArgumentWriteResult.Written).arguments
  }

  private fun dropped(result: ArgumentWriteResult): DropArgumentsException {
    assertThat(result).isInstanceOf(ArgumentWriteResult.Dropped::class.java)
    return (result as ArgumentWriteResult.Dropped).drop
  }

  private fun failed(result: ArgumentWriteResult): Throwable {
    assertThat(result).isInstanceOf(ArgumentWriteResult.Failed::class.java)
    return (result as ArgumentWriteResult.Failed).cause
  }

  /** Opens [count] nested lists, so the next value has a depth of `count + 1`. */
  private fun openLists(count: Int) {
    repeat(count) { sink.beginList() }
  }

  private fun writeScalars(target: ArgumentSink, count: Int) {
    repeat(count) {
      target.key("k$it")
      target.scalar(it)
    }
  }

  /** Writes one value more than the value budget allows and returns the resulting drop. */
  private fun exhaustValues(): DropArgumentsException =
    assertFailsWith<DropArgumentsException> { writeScalars(sink, count = MAX_ARGUMENT_VALUES + 1) }

  /** Rejects the entry for invalid structure, as a source would, and returns the resulting drop. */
  private fun rejectStructure(): DropArgumentsException =
    assertFailsWith<DropArgumentsException> {
      sink.reject(ArgumentDropReason.INVALID_STRUCTURE, DropArgumentsException.STRUCTURE_WARNING)
    }

  private fun nestedInLists(levels: Int, leaf: Any?): Any? {
    var nested = leaf
    repeat(levels) { nested = listOf(nested) }
    return nested
  }
}
