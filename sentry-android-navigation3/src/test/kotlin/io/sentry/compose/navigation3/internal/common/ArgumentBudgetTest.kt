package io.sentry.compose.navigation3.internal.common

import com.google.common.truth.Truth.assertThat
import io.sentry.compose.navigation3.internal.contract.ArgumentConstraints.MAX_ARGUMENT_CHARACTERS
import io.sentry.compose.navigation3.internal.contract.ArgumentConstraints.MAX_ARGUMENT_VALUES
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason
import kotlin.test.assertFailsWith
import org.junit.Test

class ArgumentBudgetTest {

  /** Text whose reported [length] may differ from its text, counting its conversions. */
  private class MisreportedText(override val length: Int, private val text: String) : CharSequence {
    var toStringCalls = 0

    override fun get(index: Int): Char = text[index]

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
      text.subSequence(startIndex, endIndex)

    override fun toString(): String {
      toStringCalls++
      return text
    }
  }

  private val budget = ArgumentBudget()

  // spendValue()

  @Test
  fun `spendValue() - drops the arguments for the value limit once every value is spent`() {
    repeat(MAX_ARGUMENT_VALUES) { budget.spendValue() }

    val drop = assertFailsWith<DropArgumentsException> { budget.spendValue() }

    assertThat(drop.reason).isEqualTo(ArgumentDropReason.MAX_COUNT)
    assertThat(drop.warning).isEqualTo(DropArgumentsException.MAX_COUNT_WARNING)
  }

  @Test
  fun `spendValue() - doesn't spend characters`() {
    repeat(MAX_ARGUMENT_VALUES) { budget.spendValue() }

    val text = budget.spendText("x".repeat(MAX_ARGUMENT_CHARACTERS))

    assertThat(text).hasLength(MAX_ARGUMENT_CHARACTERS)
  }

  // spendText()

  @Test
  fun `spendText() - returns the text as a String`() {
    val text = budget.spendText(StringBuilder("hello"))

    assertThat(text).isEqualTo("hello")
  }

  @Test
  fun `spendText() - spends text exactly as long as the remaining characters`() {
    val limited = budgetWithCharactersRemaining(2)

    val text = limited.spendText("ab")

    assertThat(text).isEqualTo("ab")
  }

  @Test
  fun `spendText() - drops the arguments for the character limit when text is longer than the remaining characters`() {
    val limited = budgetWithCharactersRemaining(1)

    val drop = assertFailsWith<DropArgumentsException> { limited.spendText("ab") }

    assertThat(drop.reason).isEqualTo(ArgumentDropReason.CHARACTER_LIMIT)
    assertThat(drop.warning).isEqualTo(DropArgumentsException.MAX_CHARACTER_WARNING)
  }

  @Test
  fun `spendText() - spends the characters of earlier text`() {
    budget.spendText("x".repeat(MAX_ARGUMENT_CHARACTERS - 1))

    val drop = assertFailsWith<DropArgumentsException> { budget.spendText("ab") }

    assertThat(drop.reason).isEqualTo(ArgumentDropReason.CHARACTER_LIMIT)
  }

  @Test
  fun `spendText() - doesn't convert text whose reported length doesn't fit`() {
    val limited = budgetWithCharactersRemaining(1)
    val text = MisreportedText(length = 2, text = "ab")

    assertFailsWith<DropArgumentsException> { limited.spendText(text) }

    assertThat(text.toStringCalls).isEqualTo(0)
  }

  @Test
  fun `spendText() - drops the arguments for text longer than its reported length when its text doesn't fit`() {
    val limited = budgetWithCharactersRemaining(1)

    val drop =
      assertFailsWith<DropArgumentsException> {
        limited.spendText(MisreportedText(length = 1, text = "ab"))
      }

    assertThat(drop.reason).isEqualTo(ArgumentDropReason.CHARACTER_LIMIT)
  }

  @Test
  fun `spendText() - spends the characters of the text rather than its reported length`() {
    val limited = budgetWithCharactersRemaining(2)
    limited.spendText(MisreportedText(length = 0, text = "ab"))

    val drop = assertFailsWith<DropArgumentsException> { limited.spendText("c") }

    assertThat(drop.reason).isEqualTo(ArgumentDropReason.CHARACTER_LIMIT)
  }

  @Test
  fun `spendText() - doesn't spend values`() {
    budget.spendText("x".repeat(MAX_ARGUMENT_CHARACTERS))

    repeat(MAX_ARGUMENT_VALUES) { budget.spendValue() }
  }
}
