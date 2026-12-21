package io.sentry.compose.navigation3.internal.backstack.kotlinx

import com.google.common.truth.Truth.assertThat
import io.sentry.compose.navigation3.internal.common.ArgumentBudget
import io.sentry.compose.navigation3.internal.common.TreeArgumentSink
import kotlin.test.assertFailsWith
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import org.junit.Test
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock

/**
 * Runs the default check against the kotlinx.serialization version on the test classpath, which the
 * `kotlinxSerializationTest` task sets to each version in
 * `gradle/kotlinx-serialization-versions.json`.
 */
class KotlinxCompatibilityCheckTest {

  @Test
  fun `checkKotlinxCompatibility() - succeeds for the kotlinx serialization version on the classpath`() {
    checkKotlinxCompatibility()
  }

  @Test
  fun `checkKotlinxCompatibility() - looks up only the built-in String serializer`() {
    val lookedUpTypes = mutableListOf<Class<*>>()

    checkKotlinxCompatibility { type ->
      lookedUpTypes += type
      String.serializer()
    }

    assertThat(lookedUpTypes).containsExactly(String::class.java)
  }

  @Test
  fun `checkKotlinxCompatibility() - throws the LinkageError the serializer lookup throws`() {
    val error = NoSuchMethodError("serializerOrNull")

    val thrown = assertFailsWith<NoSuchMethodError> { checkKotlinxCompatibility { throw error } }

    assertThat(thrown).isSameInstanceAs(error)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `checkKotlinxCompatibility() - throws the LinkageError reading the serial name throws`() {
    val error = NoSuchMethodError("getSerialName")
    val descriptor = mock<SerialDescriptor> { on { serialName } doThrow error }
    val serializer =
      object : NamingOnlySerializer<String>() {
        override val descriptor = descriptor
      }

    val thrown = assertFailsWith<NoSuchMethodError> { checkKotlinxCompatibility { serializer } }

    assertThat(thrown).isSameInstanceAs(error)
  }

  @Test
  fun `checkKotlinxCompatibility() - succeeds without reading a serial name when no serializer is found`() {
    checkKotlinxCompatibility { null }
  }

  // kotlinxEncoderIncompatibility()

  @Test
  fun `kotlinxEncoderIncompatibility() - returns null for the kotlinx serialization version on the classpath`() {
    val error = kotlinxEncoderIncompatibility()

    assertThat(error).isNull()
  }

  @Test
  fun `encodeCompatibilityCheckValue() - encodes a null and an unsigned value beyond the signed range`() {
    val sink = TreeArgumentSink(ArgumentBudget())

    encodeCompatibilityCheckValue(sink)

    assertThat(sink.argumentsOrThrow())
      .isEqualTo(
        mapOf(
          "first" to "check",
          "second" to listOf(1, null),
          "third" to mapOf("count" to 4_294_967_295L),
        ),
      )
  }

  @Test
  fun `kotlinxEncoderIncompatibility() - returns EncoderProducedUnexpectedOutput when the encoding differs`() {
    val error = kotlinxEncoderIncompatibility { sink ->
      sink.key("first")
      sink.scalar("other")
    }

    assertThat(error).isInstanceOf(EncoderProducedUnexpectedOutput::class.java)
  }

  @Test
  fun `kotlinxEncoderIncompatibility() - returns a LinkageError the encoder throws instead of rethrowing it`() {
    // Rethrown, the error would fail the mapper's creation and disable names too.
    val errors = listOf(NoSuchMethodError(), NoClassDefFoundError(), VerifyError())

    val failures = errors.map { error -> kotlinxEncoderIncompatibility { throw error } }

    assertThat(failures).containsExactlyElementsIn(errors).inOrder()
  }

  @Test
  fun `kotlinxEncoderIncompatibility() - returns a non-fatal exception the encoder throws`() {
    val error = NullPointerException()

    val failure = kotlinxEncoderIncompatibility { throw error }

    assertThat(failure).isSameInstanceAs(error)
  }

  @Test
  fun `kotlinxEncoderIncompatibility() - rethrows a fatal error the encoder throws that isn't a LinkageError`() {
    val error = OutOfMemoryError()

    val thrown = assertFailsWith<OutOfMemoryError> { kotlinxEncoderIncompatibility { throw error } }

    assertThat(thrown).isSameInstanceAs(error)
  }

  @Test
  fun `EncoderProducedUnexpectedOutput is a RuntimeException with a fixed message`() {
    val error = EncoderProducedUnexpectedOutput()

    assertThat(error).isInstanceOf(RuntimeException::class.java)
    assertThat(error)
      .hasMessageThat()
      .isEqualTo("The kotlinx.serialization properties encoder produced unexpected output.")
  }
}
